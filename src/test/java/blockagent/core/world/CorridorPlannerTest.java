package blockagent.core.world;

import blockagent.core.world.CorridorPlanner.Cell;
import blockagent.core.world.CorridorPlanner.Kind;
import blockagent.core.world.CorridorPlanner.Line;
import blockagent.core.world.CorridorPlanner.Plan;
import blockagent.core.world.CorridorPlanner.Query;
import blockagent.core.world.CorridorPlanner.Status;
import blockagent.core.world.CorridorPlanner.Stop;
import blockagent.core.world.CorridorPlanner.Work;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static blockagent.core.world.CorridorPlanner.NARROW;
import static blockagent.core.world.CorridorPlanner.WIDE;
import static org.junit.jupiter.api.Assertions.*;

/** 開路逐段決策：一塊 y=63 以下是天然石頭、上面是空氣的平地，再照案例放上牆、溝、岩漿、高台與沒載入的區域。 */
class CorridorPlannerTest {
	private static final Cell STONE = new Cell(Kind.SOLID, true, false);
	private static final Cell OTHERS = new Cell(Kind.FIXED, true, false);
	private static final Cell GRAVEL = new Cell(Kind.SOLID, true, true);
	private static final Cell LAVA = new Cell(Kind.LAVA, false, false);
	private static final Cell WATER = new Cell(Kind.WATER, false, false);
	/** 人站在 y=64(腳下 63 是地面)。 */
	private static final int GROUND = 64;

	private static final class Terrain implements CorridorPlanner.World {
		final Map<List<Integer>, Cell> cells = new HashMap<>();
		int unloadedFromX = Integer.MAX_VALUE;

		@Override
		public Cell at(int x, int y, int z) {
			if (x >= unloadedFromX) return Cell.UNKNOWN;
			Cell c = cells.get(List.of(x, y, z));
			if (c != null) return c;
			return y < GROUND ? STONE : Cell.OPEN;
		}

		Terrain set(int x0, int x1, int y0, int y1, int z0, int z1, Cell c) {
			for (int x = x0; x <= x1; x++) for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++) cells.put(List.of(x, y, z), c);
			return this;
		}
	}

	private static Plan plan(Terrain t, Line line, int from, int h0, boolean filler) {
		return CorridorPlanner.plan(new Query(t, line, from, h0, 0, null, filler));
	}

	@Test
	void flatGroundGoesStraightAtTheSameHeight() {
		Plan p = plan(new Terrain(), Line.between(0, 0, 30, 0, NARROW), 0, GROUND, true);
		assertEquals(Status.OK, p.status());
		assertEquals(CorridorPlanner.LOOKAHEAD, p.stops().size());
		for (Stop s : p.stops()) {
			assertEquals(GROUND, s.h());
			assertEquals(0, s.shift());
		}
	}

	@Test
	void diagonalLineAdvancesTheMinorAxisEvenly() {
		Line line = Line.between(0, 0, 10, 5, WIDE);
		int prevZ = 0;
		for (int i = 1; i <= 10; i++) {
			int z = line.column(i, 0, 0)[1];
			assertTrue(z - prevZ == 0 || z - prevZ == 1, "step " + i);
			assertEquals(i, line.column(i, 0, 0)[0]);
			prevZ = z;
		}
		assertArrayEquals(new int[]{10, 5}, line.column(10, 0, 0));
		assertEquals(3, line.lanes(8).length);
		assertEquals(1, line.lanes(9).length, "last two steps are one lane wide");
	}

	@Test
	void theFirstTwoStepsFromTheDepartureAreOneLaneButNotAfterReaiming() {
		Line line = Line.between(0, 0, 30, 0, WIDE);
		assertEquals(1, line.lanes(1).length, "out of the doorway");
		assertEquals(1, line.lanes(2).length);
		assertEquals(3, line.lanes(3).length);
		Line reaimed = line.from(10, 4);
		assertEquals(3, reaimed.lanes(1).length, "a detour is not a departure");
		assertEquals(3, reaimed.lanes(2).length);
		assertEquals(1, reaimed.lanes(reaimed.length() - 1).length, "the arrival still narrows");
	}

	@Test
	void naturalWallIsDugThroughInsteadOfDetoured() {
		Terrain t = new Terrain().set(5, 5, GROUND, GROUND + 3, -20, 20, STONE);
		Plan p = plan(t, Line.between(0, 0, 30, 0, WIDE), 0, GROUND, true);
		for (Stop s : p.stops()) {
			assertEquals(0, s.shift());
			assertEquals(GROUND, s.h());
		}
		Work w = CorridorPlanner.work(t, Line.between(0, 0, 30, 0, WIDE), new Stop(4, GROUND, 0), new Stop(5, GROUND, 0), true);
		assertEquals(3, w.lanes().size());
		assertEquals(List.of(GROUND + 1, GROUND), w.lanes().getFirst().dig(), "dug top-down");
	}

	@Test
	void someoneElsesWallIsWalkedAroundAndThePathReaimsAfterwards() {
		Terrain t = new Terrain().set(6, 6, GROUND, GROUND + 3, -2, 2, OTHERS);
		Plan p = plan(t, Line.between(0, 0, 30, 0, WIDE), 0, GROUND, true);
		Stop at6 = p.stops().get(5);
		assertEquals(6, at6.index());
		assertTrue(Math.abs(at6.shift()) >= 4, "all three lanes clear of the 5-wide wall: " + at6);
		for (int i = 1; i < p.stops().size(); i++) {
			assertTrue(Math.abs(p.stops().get(i).shift() - p.stops().get(i - 1).shift()) <= 1);
		}
	}

	@Test
	void wallTooWideToWalkAroundBlocksTheNextStep() {
		Terrain t = new Terrain().set(3, 3, GROUND - 1, GROUND + 3, -30, 30, OTHERS);
		Line line = Line.between(0, 0, 30, 0, NARROW);
		Plan p = plan(t, line, 0, GROUND, true);
		assertEquals(Status.OK, p.status());
		assertEquals(2, p.stops().size(), "walks up to the wall");
		assertEquals(Status.BLOCKED, plan(t, line, 2, GROUND, true).status());
	}

	@Test
	void shallowDitchIsFilledAndWithoutFillerTheRoadGoesDownAndUp() {
		Terrain t = new Terrain().set(5, 6, GROUND - 1, GROUND - 1, -5, 5, Cell.OPEN);
		Line line = Line.between(0, 0, 30, 0, NARROW);
		for (Stop s : plan(t, line, 0, GROUND, true).stops()) assertEquals(GROUND, s.h(), "filled level: " + s);
		Plan dry = plan(t, line, 0, GROUND, false);
		assertEquals(GROUND - 1, dry.stops().get(4).h());
		assertEquals(GROUND, dry.stops().get(7).h());
		var lane = CorridorPlanner.lane(t, 5, 0, GROUND, GROUND + 1, true);
		assertTrue(lane.surfacePlace());
		assertFalse(lane.bridge());
	}

	@Test
	void deepGapIsBridgedAndLavaOnTheRoadIsCovered() {
		Terrain t = new Terrain().set(5, 7, GROUND - 10, GROUND - 1, -5, 5, Cell.OPEN)
			.set(10, 10, GROUND - 1, GROUND - 1, -5, 5, LAVA);
		Line line = Line.between(0, 0, 30, 0, NARROW);
		Plan p = plan(t, line, 0, GROUND, true);
		for (Stop s : p.stops()) assertEquals(GROUND, s.h(), s.toString());
		assertTrue(CorridorPlanner.lane(t, 6, 0, GROUND, GROUND + 1, true).bridge());
		var lava = CorridorPlanner.lane(t, 10, 0, GROUND, GROUND + 1, true);
		assertTrue(lava.surfacePlace());
	}

	/** 3 格寬，深溝對岸高一格：搭橋的段不能同時升高(新路面和上一段只在斜對角相接，放不上去)，要先過溝再上坡。 */
	@Test
	void aBridgedStepKeepsTheHeightOfTheStepBefore() {
		Terrain t = new Terrain().set(5, 8, GROUND - 10, GROUND - 1, -5, 5, Cell.OPEN).set(9, 40, GROUND, GROUND, -5, 5, STONE);
		Line line = Line.between(0, 0, 30, 0, WIDE);
		Plan p = plan(t, line, 0, GROUND, true);
		assertEquals(Status.OK, p.status());
		int prev = GROUND;
		boolean bridged = false;
		for (Stop s : p.stops()) {
			int[] c = line.column(s.index(), s.shift(), 0);
			var center = CorridorPlanner.lane(t, c[0], c[1], s.h(), s.h() + 1, true);
			if (center != null && center.bridge()) {
				bridged = true;
				assertEquals(prev, s.h(), "bridge keeps the height: " + s);
			}
			prev = s.h();
		}
		assertTrue(bridged, "the gap is bridged: " + p.stops());
		assertEquals(GROUND + 1, p.stops().getLast().h(), "up on the far side");
	}

	/** 從 5 格高、挖不動(別人的)高台邊緣出發：下不去也不平著搭橋到地面上空，停在原地回報。 */
	@Test
	void aDropThatCannotBeCutDownIsNotBridgedOver() {
		Terrain t = new Terrain().set(-5, 0, GROUND, GROUND + 4, -20, 20, OTHERS);
		Plan p = plan(t, Line.between(0, 0, 40, 0, NARROW), 0, GROUND + 5, true);
		assertEquals(Status.BLOCKED, p.status(), p.stops().toString());
	}

	/** 缺口比 {@link CorridorPlanner#MAX_BRIDGE} 寬：不搭橋。 */
	@Test
	void aGapWiderThanTheBridgeLimitIsNotBridged() {
		Terrain t = new Terrain().set(3, 3 + CorridorPlanner.MAX_BRIDGE, GROUND - 10, GROUND - 1, -20, 20, Cell.OPEN);
		Plan p = plan(t, Line.between(0, 0, 40, 0, NARROW), 0, GROUND, true);
		assertTrue(p.stops().size() < 3, "stops before the gap: " + p.stops());
	}

	/** 3 格寬的路遇到整片高台：一格一格爬上去(挖穿 3 格寬、3 格高比較貴)。 */
	@Test
	void plateauIsClimbedOneBlockPerStepWithHeadroom() {
		Terrain t = new Terrain().set(6, 60, GROUND, GROUND + 2, -20, 20, STONE);
		Line line = Line.between(0, 0, 60, 0, WIDE);
		Plan p = plan(t, line, 0, GROUND, true);
		int prev = GROUND;
		for (Stop s : p.stops()) {
			assertTrue(Math.abs(s.h() - prev) <= 1, s.toString());
			prev = s.h();
		}
		assertEquals(GROUND + 3, p.stops().getLast().h(), "on top of the plateau by the end of the window");
		Stop first = p.stops().stream().filter(s -> s.h() > GROUND).findFirst().orElseThrow();
		Stop before = p.stops().get(p.stops().indexOf(first) - 1);
		assertNotNull(CorridorPlanner.work(t, line, before, first, true));
	}

	@Test
	void gravelAboveTheWalkersHeadIsNotDugAndWaterIsNotLetIn() {
		Terrain t = new Terrain().set(4, 4, GROUND + 2, GROUND + 2, -1, 1, STONE).set(4, 4, GROUND + 3, GROUND + 3, -1, 1, GRAVEL);
		Line line = Line.between(0, 0, 30, 0, NARROW);
		assertNull(CorridorPlanner.work(t, line, new Stop(4, GROUND, 0), new Stop(5, GROUND + 1, 0), true));
		Terrain wet = new Terrain().set(5, 5, GROUND, GROUND + 1, -1, 1, STONE).set(5, 5, GROUND, GROUND + 1, 2, 2, WATER);
		assertNull(CorridorPlanner.lane(wet, 5, 1, GROUND, GROUND + 1, true));
	}

	@Test
	void unloadedAheadShortensTheWindowAndStopsAtTheEdge() {
		Terrain t = new Terrain();
		t.unloadedFromX = 4;
		Line line = Line.between(0, 0, 100, 0, NARROW);
		assertEquals(3, plan(t, line, 0, GROUND, true).stops().size());
		assertEquals(Status.UNLOADED, plan(t, line, 3, GROUND, true).status());
		assertEquals(Status.DONE, plan(t, line, 100, GROUND, true).status());
	}

	@Test
	void aNarrowPathIsOneLaneAllTheWay() {
		Line line = Line.between(0, 0, 30, 0, NARROW);
		for (int i = 1; i <= 30; i++) assertEquals(1, line.lanes(i).length, "step " + i);
		assertEquals(1, line.from(10, 4).lanes(5).length, "re-aiming keeps the width");
	}

	/**
	 * 1 格寬的路側移一格時前後兩段只在斜角相連：這一段多開上一段那一列的轉角，從上一段直走進來再橫走過去。
	 * 斜線換列也一樣；3 格寬中段有共用的列，不用轉角。
	 */
	@Test
	void aOneLanePathOpensTheCornerWhenItShiftsSideways() {
		Line straight = Line.between(0, 0, 30, 0, NARROW);
		assertArrayEquals(new int[]{-1}, straight.corner(5, 0, 1), "shift +1: the corner is in the previous row");
		assertArrayEquals(new int[]{1}, straight.corner(5, 0, -1));
		assertArrayEquals(new int[0], straight.corner(5, 1, 1), "same row, no corner");
		Line diagonal = Line.between(0, 0, 20, 20, NARROW);
		assertArrayEquals(new int[]{-1}, diagonal.corner(5, 0, 0), "a diagonal line changes row every step");
		Line wide = Line.between(0, 0, 30, 0, WIDE);
		assertArrayEquals(new int[0], wide.corner(10, 0, 1), "three lanes overlap the previous step");

		// 整片實心石頭裡挖一條路：側移的那一段的工作清單包含轉角那一格的淨空
		Terrain t = new Terrain().set(0, 30, GROUND, GROUND + 4, -5, 5, STONE);
		Work w = CorridorPlanner.work(t, straight, new Stop(4, GROUND, 0), new Stop(5, GROUND, 1), true);
		assertNotNull(w);
		assertEquals(2, w.lanes().size());
		var corner = w.lanes().get(1);
		assertEquals(5, corner.x());
		assertEquals(0, corner.z());
		assertEquals(List.of(GROUND + 1, GROUND), corner.dig());
	}

	/** 1 格寬的路面旁邊同高是岩漿就補實心：岩漿面上兩側都補，貼著池邊只補那一側；3 格寬兩側本來就是車道；沒有填料就不走。 */
	@Test
	void lavaBesideAOneLanePathIsFilledSolid() {
		Terrain t = new Terrain().set(5, 40, GROUND - 10, GROUND - 1, -30, 30, LAVA).set(0, 30, GROUND - 1, GROUND - 1, -3, 3, LAVA)
			.set(0, 30, GROUND - 1, GROUND - 1, 0, 0, STONE).set(0, 4, GROUND - 1, GROUND - 1, -30, 30, STONE)
			.set(0, 4, GROUND - 1, GROUND - 1, 1, 1, LAVA);
		Line narrow = Line.between(0, 0, 40, 0, NARROW);
		assertTrue(CorridorPlanner.guards(t, narrow, 2, GROUND, -5).isEmpty(), "旁邊不是岩漿");
		var side = CorridorPlanner.guards(t, narrow, 2, GROUND, 0);
		assertEquals(1, side.size(), "貼著池邊只補那一側");
		assertArrayEquals(new int[]{2, GROUND - 1, 1}, side.getFirst());
		assertEquals(2, CorridorPlanner.guards(t, narrow, 10, GROUND, 0).size(), "岩漿面上兩側都補");
		assertTrue(CorridorPlanner.guards(t, Line.between(0, 0, 40, 0, WIDE), 10, GROUND, 0).isEmpty(), "3 格寬兩側本來就是車道");
		Work w = CorridorPlanner.work(t, narrow, new Stop(9, GROUND, 0), new Stop(10, GROUND, 0), true);
		assertNotNull(w);
		assertEquals(2, w.guards().size());
	}

	/** 岩漿湖比橋長、也寬到側移繞不過：路面直接鋪在岩漿面上，高度不變，不算搭橋。 */
	@Test
	void aLavaLakeTooWideToWalkAroundIsCrossedOnItsSurface() {
		Terrain t = new Terrain().set(5, 40, GROUND - 10, GROUND - 1, -30, 30, LAVA);
		Line line = Line.between(0, 0, 40, 0, NARROW);
		Plan p = plan(t, line, 0, GROUND, true);
		assertEquals(CorridorPlanner.LOOKAHEAD, p.stops().size(), p.stops().toString());
		for (Stop s : p.stops()) assertEquals(GROUND, s.h(), s.toString());
		var lane = CorridorPlanner.lane(t, 10, 0, GROUND, GROUND + 1, true);
		assertTrue(lane.onLava());
		assertFalse(lane.bridge());
		assertEquals(List.of(), lane.below(), "nothing is filled under the surface");
		assertEquals(Status.BLOCKED, plan(t, line, 4, GROUND, false).status(), "no fill blocks, no way over the lava");
	}

	/** 鋪在岩漿面上的段和搭橋一樣，要和上一段同高：從高一格的岸邊要先在岸上降下來，不在岩漿上空同時下降。 */
	@Test
	void theStepOntoTheLavaSurfaceKeepsTheHeightOfTheShore() {
		Terrain t = new Terrain().set(0, 4, GROUND, GROUND, -30, 30, STONE).set(5, 40, GROUND - 10, GROUND - 1, -30, 30, LAVA);
		Line line = Line.between(0, 0, 40, 0, NARROW);
		Plan p = plan(t, line, 0, GROUND + 1, true);
		assertEquals(Status.OK, p.status());
		int prev = GROUND + 1;
		for (Stop s : p.stops()) {
			int[] c = line.column(s.index(), s.shift(), 0);
			var center = CorridorPlanner.lane(t, c[0], c[1], s.h(), s.h() + 1, true);
			if (center != null && center.onLava()) assertEquals(prev, s.h(), "same height as the step before: " + p.stops());
			prev = s.h();
		}
		assertEquals(GROUND, p.stops().getLast().h(), "down at the lava surface: " + p.stops());
	}

	/** 腳邊同一高度有岩漿(流動的岩漿邊緣)：那一格不站進去。 */
	@Test
	void anOpenCellNextToLavaIsNotStoodIn() {
		Terrain t = new Terrain().set(5, 5, GROUND, GROUND, 1, 1, LAVA);
		assertNull(CorridorPlanner.lane(t, 5, 0, GROUND, GROUND + 1, true));
		Terrain above = new Terrain().set(5, 5, GROUND + 2, GROUND + 2, 0, 0, LAVA);
		assertNull(CorridorPlanner.lane(above, 5, 0, GROUND, GROUND + 1, true), "lava right above the head");
	}
}
