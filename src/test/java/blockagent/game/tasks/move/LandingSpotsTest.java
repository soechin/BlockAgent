package blockagent.game.tasks.move;

import blockagent.core.nav.Goal;
import blockagent.core.world.Hazards;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** goto 省略 y、走近目標後的落腳格目標({@link LandingSpots})。 */
class LandingSpotsTest {
	private static final int MIN_Y = -64;
	private static final int FLOOR = 71;
	private static final int FEET = FLOOR + 1;

	/** 測試用世界：列出的格子有碰撞或是水，其他是空氣；x ≥ 100 的欄沒載入。 */
	private static final class World implements Hazards.Terrain {
		final Set<List<Integer>> solid = new HashSet<>();
		final Set<List<Integer>> water = new HashSet<>();
		final Set<List<Integer>> lava = new HashSet<>();
		final Set<List<Integer>> thin = new HashSet<>();

		/** 從 MIN_Y 到 top(含)都是實心。 */
		World ground(int x0, int x1, int z0, int z1, int top) {
			for (int x = x0; x <= x1; x++) {
				for (int z = z0; z <= z1; z++) {
					for (int y = MIN_Y; y <= top; y++) solid.add(List.of(x, y, z));
				}
			}
			return this;
		}

		World block(int x, int y, int z) {
			solid.add(List.of(x, y, z));
			return this;
		}

		World air(int x, int y, int z) {
			solid.remove(List.of(x, y, z));
			return this;
		}

		@Override
		public boolean loaded(int x, int y, int z) {
			return x < 100;
		}

		@Override
		public boolean solid(int x, int y, int z) {
			return solid.contains(List.of(x, y, z));
		}

		@Override
		public boolean fluid(int x, int y, int z) {
			return water.contains(List.of(x, y, z)) || lava.contains(List.of(x, y, z));
		}

		@Override
		public boolean water(int x, int y, int z) {
			return water.contains(List.of(x, y, z));
		}

		LandingSpots.Probe probe() {
			World w = this;
			return new LandingSpots.Probe() {
				@Override
				public GotoTask.Column column(int x, int z) {
					if (x >= 100) return GotoTask.Column.UNLOADED;
					return top(x, z) <= MIN_Y ? GotoTask.Column.EMPTY : GotoTask.Column.SOLID;
				}

				@Override
				public int top(int x, int z) {
					int top = MIN_Y;
					for (List<Integer> b : w.solid) if (b.get(0) == x && b.get(2) == z) top = Math.max(top, b.get(1) + 1);
					for (List<Integer> b : w.water) if (b.get(0) == x && b.get(2) == z) top = Math.max(top, b.get(1) + 1);
					for (List<Integer> b : w.lava) if (b.get(0) == x && b.get(2) == z) top = Math.max(top, b.get(1) + 1);
					return top;
				}

				@Override
				public boolean landing(int x, int y, int z) {
					return Hazards.standable(w, x, y, z) || Hazards.waterSurface(w, x, y, z);
				}

				@Override
				public boolean thinFloor(int x, int y, int z) {
					return w.thin.contains(List.of(x, y, z));
				}
			};
		}
	}

	private static Goal.Landing resolve(World w, int x, int z, int range, int playerY) {
		return LandingSpots.resolve(x, z, range, playerY, MIN_Y, w.probe());
	}

	/** 門口走廊夾在兩道 2 格高的牆中間，目標是走廊，人站在牆外同高的地面。 */
	@Test
	void corridorBetweenWallsRejectsWallTopsAndDugHoles() {
		World w = new World().ground(30, 50, -500, -485, FLOOR);
		for (int z = -498; z <= -492; z++) {
			for (int y = FEET; y <= FEET + 1; y++) w.block(38, y, z).block(40, y, z);
		}
		Goal.Landing goal = resolve(w, 39, -492, 1, FEET);
		assertEquals(FEET, goal.layerY());
		assertTrue(goal.reached(39, FEET, -492), "走廊裡站得住");
		assertTrue(goal.reached(39, FEET, -493));
		assertFalse(goal.reached(40, FEET + 2, -492), "牆頂高出 2 格，不算到");
		assertFalse(goal.reached(38, FEET + 2, -492));
		assertFalse(goal.reached(40, FEET - 2, -492), "在牆底下挖出來的洞不算到");
	}

	/** 目標是放在地上的箱子：參考層是旁邊同高的地板，箱子頂只高 1 格也收，但不會只剩箱子頂。 */
	@Test
	void containerTargetKeepsFloorAroundIt() {
		World w = new World().ground(0, 10, 0, 10, FLOOR).block(5, FEET, 5);
		Goal.Landing goal = resolve(w, 5, 5, 1, FEET);
		assertEquals(FEET, goal.layerY(), "參考層是跟自己同高的地板，不是箱子頂");
		assertTrue(goal.reached(4, FEET, 5));
		assertTrue(goal.reached(5, FEET, 6));
		assertTrue(goal.reached(5, FEET + 1, 5), "箱子頂只高 1 格");
		assertFalse(goal.reached(5, FEET, 5), "箱子那格本身站不住");
	}

	/** 目標正好是一道 2 格高的牆：參考層挑牆邊的地面，牆頂不收。 */
	@Test
	void wallTargetUsesGroundBesideIt() {
		World w = new World().ground(0, 10, 0, 10, FLOOR).block(5, FEET, 5).block(5, FEET + 1, 5);
		Goal.Landing goal = resolve(w, 5, 5, 1, FEET);
		assertEquals(FEET, goal.layerY());
		assertTrue(goal.reached(6, FEET, 5));
		assertFalse(goal.reached(5, FEET + 2, 5), "牆頂高出 2 格");
	}

	/** 地底有洞穴：參考層挑離自己高度近的那層。 */
	@Test
	void picksLayerClosestToPlayerHeight() {
		World w = new World().ground(0, 10, 0, 10, FLOOR);
		for (int x = 0; x <= 10; x++) {
			for (int z = 0; z <= 10; z++) w.air(x, 40, z).air(x, 41, z);
		}
		Goal.Landing surface = resolve(w, 5, 5, 1, FEET + 3);
		assertEquals(FEET, surface.layerY());
		assertFalse(surface.reached(5, 40, 5), "洞穴層差太多，不算到");
		Goal.Landing cave = resolve(w, 5, 5, 1, 42);
		assertEquals(40, cave.layerY());
		assertTrue(cave.reached(5, 40, 5));
		assertFalse(cave.reached(5, FEET, 5), "人在洞穴層時不收地表");
	}

	/** 坡地：每離參考欄 1 格可以多差 1 格高；Chebyshev 距離，斜角也只算 1 格。 */
	@Test
	void slopeAllowanceGrowsWithHorizontalDistance() {
		World w = new World().ground(0, 20, 0, 20, FLOOR);
		w.block(12, FEET, 10);
		w.block(13, FEET, 10).block(13, FEET + 1, 10);
		w.block(11, FEET, 11).block(11, FEET + 1, 11);
		Goal.Landing goal = resolve(w, 10, 10, 3, FEET);
		assertEquals(FEET, goal.layerY());
		assertTrue(goal.reached(12, FEET + 1, 10), "離 2 格、高 1 格");
		assertTrue(goal.reached(13, FEET + 2, 10), "離 3 格、高 2 格");
		assertFalse(goal.reached(11, FEET + 2, 11), "斜角只離 1 格，高 2 格太多");
	}

	@Test
	void waterSurfaceCountsAsLanding() {
		World w = new World().ground(0, 10, 0, 10, 60);
		for (int x = 0; x <= 10; x++) {
			for (int z = 0; z <= 10; z++) {
				for (int y = 61; y <= 70; y++) w.water.add(List.of(x, y, z));
			}
		}
		Goal.Landing goal = resolve(w, 5, 5, 1, 70);
		assertEquals(70, goal.layerY());
		assertTrue(goal.reached(5, 70, 5), "浮在最上層的水");
		assertFalse(goal.reached(5, 65, 5), "水中間不算");
		assertFalse(goal.reached(5, 61, 5), "水底不算");
	}

	@Test
	void thinFloorAlsoAcceptsFloorCell() {
		World w = new World().ground(0, 10, 0, 10, FLOOR).block(5, FEET, 5);
		w.thin.add(List.of(5, FEET, 5));
		Goal.Landing goal = resolve(w, 5, 5, 0, FEET + 1);
		assertTrue(goal.reached(5, FEET + 1, 5));
		assertTrue(goal.reached(5, FEET, 5), "站在地毯這類薄地板上時導航算腳在地板那格");
	}

	@Test
	void unloadedCenterWaitsAndNoSpotIsEmpty() {
		World w = new World().ground(90, 110, 0, 10, FLOOR);
		assertNull(resolve(w, 100, 5, 1, FEET), "中心那欄沒載入，先照水平目標走");
		World lavaLake = new World().ground(0, 10, 0, 10, 60);
		for (int x = 0; x <= 10; x++) {
			for (int z = 0; z <= 10; z++) {
				for (int y = 61; y <= 70; y++) lavaLake.lava.add(List.of(x, y, z));
			}
		}
		assertTrue(resolve(lavaLake, 5, 5, 1, FEET).isEmpty(), "岩漿湖上沒有落腳格");
	}

	@Test
	void switchesToLandingOnlyNearTarget() {
		var target = new Goal.NearColumn(0, 0, 2);
		int reach = 2 + GotoTask.LANDING_RESOLVE_MARGIN;
		assertTrue(GotoTask.withinLandingReach(reach, 0, target));
		assertFalse(GotoTask.withinLandingReach(reach + 1, 0, target));
		assertFalse(GotoTask.withinLandingReach(reach, reach, target), "斜向超出半徑");
	}
}
