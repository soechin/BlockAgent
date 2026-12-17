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
		return CorridorPlanner.plan(new Query(t, line, from, h0, 0, null, null, filler));
	}

	@Test
	void flatGroundGoesStraightAtTheSameHeight() {
		Plan p = plan(new Terrain(), Line.between(0, 0, 30, 0), 0, GROUND, true);
		assertEquals(Status.OK, p.status());
		assertEquals(CorridorPlanner.LOOKAHEAD, p.stops().size());
		for (Stop s : p.stops()) {
			assertEquals(GROUND, s.h());
			assertEquals(0, s.shift());
		}
	}

	@Test
	void diagonalLineAdvancesTheMinorAxisEvenly() {
		Line line = Line.between(0, 0, 10, 5);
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
		Line line = Line.between(0, 0, 30, 0);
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
		Plan p = plan(t, Line.between(0, 0, 30, 0), 0, GROUND, true);
		for (Stop s : p.stops()) {
			assertEquals(0, s.shift());
			assertEquals(GROUND, s.h());
		}
		Work w = CorridorPlanner.work(t, Line.between(0, 0, 30, 0), new Stop(4, GROUND, 0), new Stop(5, GROUND, 0), null, true);
		assertEquals(3, w.lanes().size());
		assertEquals(List.of(GROUND + 1, GROUND), w.lanes().getFirst().dig(), "dug top-down");
	}

	@Test
	void someoneElsesWallIsWalkedAroundAndThePathReaimsAfterwards() {
		Terrain t = new Terrain().set(6, 6, GROUND, GROUND + 3, -2, 2, OTHERS);
		Plan p = plan(t, Line.between(0, 0, 30, 0), 0, GROUND, true);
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
		Line line = Line.between(0, 0, 30, 0);
		Plan p = plan(t, line, 0, GROUND, true);
		assertEquals(Status.OK, p.status());
		assertEquals(2, p.stops().size(), "walks up to the wall");
		assertEquals(Status.BLOCKED, plan(t, line, 2, GROUND, true).status());
	}

	@Test
	void shallowDitchIsFilledAndWithoutFillerTheRoadGoesDownAndUp() {
		Terrain t = new Terrain().set(5, 6, GROUND - 1, GROUND - 1, -5, 5, Cell.OPEN);
		Line line = Line.between(0, 0, 30, 0);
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
		Line line = Line.between(0, 0, 30, 0);
		Plan p = plan(t, line, 0, GROUND, true);
		for (Stop s : p.stops()) assertEquals(GROUND, s.h(), s.toString());
		assertTrue(CorridorPlanner.lane(t, 6, 0, GROUND, GROUND + 1, true).bridge());
		var lava = CorridorPlanner.lane(t, 10, 0, GROUND, GROUND + 1, true);
		assertTrue(lava.surfacePlace());
	}

	/** 深溝對岸高一格：搭橋的段不能同時升高(新路面和上一段只在斜對角相接，放不上去)，要先過溝再上坡。 */
	@Test
	void aBridgedStepKeepsTheHeightOfTheStepBefore() {
		Terrain t = new Terrain().set(5, 8, GROUND - 10, GROUND - 1, -5, 5, Cell.OPEN).set(9, 40, GROUND, GROUND, -5, 5, STONE);
		Line line = Line.between(0, 0, 30, 0);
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
		Plan p = plan(t, Line.between(0, 0, 40, 0), 0, GROUND + 5, true);
		assertEquals(Status.BLOCKED, p.status(), p.stops().toString());
	}

	/** 缺口比 {@link CorridorPlanner#MAX_BRIDGE} 寬：不搭橋。 */
	@Test
	void aGapWiderThanTheBridgeLimitIsNotBridged() {
		Terrain t = new Terrain().set(3, 3 + CorridorPlanner.MAX_BRIDGE, GROUND - 10, GROUND - 1, -20, 20, Cell.OPEN);
		Plan p = plan(t, Line.between(0, 0, 40, 0), 0, GROUND, true);
		assertTrue(p.stops().size() < 3, "stops before the gap: " + p.stops());
	}

	/** 終點的路面是別人的方塊、比地面高一格(門框底)：提早一段升高，不在換不成樓梯的路面上留要跳的台階。 */
	@Test
	void theClimbOntoAFixedSurfaceHappensOneStepEarlier() {
		Terrain t = new Terrain().set(10, 10, GROUND, GROUND, 0, 0, OTHERS);
		Line line = Line.between(0, 0, 10, 0);
		Plan p = CorridorPlanner.plan(new Query(t, line, 0, GROUND, 0, null, GROUND + 1, true));
		assertEquals(Status.OK, p.status());
		Stop beforeLast = p.stops().get(p.stops().size() - 2);
		assertEquals(GROUND + 1, beforeLast.h(), "up one step before the fixed surface: " + p.stops());
	}

	@Test
	void plateauIsClimbedOneBlockPerStepWithStairsAndHeadroom() {
		Terrain t = new Terrain().set(6, 60, GROUND, GROUND + 2, -20, 20, STONE);
		Line line = Line.between(0, 0, 60, 0);
		Plan p = plan(t, line, 0, GROUND, true);
		int prev = GROUND;
		for (Stop s : p.stops()) {
			assertTrue(Math.abs(s.h() - prev) <= 1, s.toString());
			prev = s.h();
		}
		assertEquals(GROUND + 3, p.stops().getLast().h(), "on top of the plateau by the end of the window");
		Stop first = p.stops().stream().filter(s -> s.h() > GROUND).findFirst().orElseThrow();
		Stop before = p.stops().get(p.stops().indexOf(first) - 1);
		Work w = CorridorPlanner.work(t, line, before, first, null, true);
		assertEquals(1, w.stairDir());
	}

	@Test
	void descentStairGoesOnTheHigherStepFacingBack() {
		Terrain t = new Terrain().set(3, 3, GROUND + 1, GROUND + 1, -1, 1, STONE);
		Line line = Line.between(0, 0, 30, 0);
		Work w = CorridorPlanner.work(t, line, new Stop(3, GROUND, 0), new Stop(4, GROUND, 0), new Stop(5, GROUND - 1, 0), true);
		assertEquals(-1, w.stairDir());
		Work up = CorridorPlanner.work(t, line, new Stop(3, GROUND - 1, 0), new Stop(4, GROUND, 0), new Stop(5, GROUND - 1, 0), true);
		assertEquals(1, up.stairDir(), "a one-step peak keeps the climbing stair");
		assertEquals(3, up.prevExtra().size(), "headroom above the lower step");
	}

	@Test
	void gravelAboveTheWalkersHeadIsNotDugAndWaterIsNotLetIn() {
		Terrain t = new Terrain().set(4, 4, GROUND + 2, GROUND + 2, -1, 1, STONE).set(4, 4, GROUND + 3, GROUND + 3, -1, 1, GRAVEL);
		Line line = Line.between(0, 0, 30, 0);
		assertNull(CorridorPlanner.work(t, line, new Stop(4, GROUND, 0), new Stop(5, GROUND + 1, 0), null, true));
		Terrain wet = new Terrain().set(5, 5, GROUND, GROUND + 1, -1, 1, STONE).set(5, 5, GROUND, GROUND + 1, 2, 2, WATER);
		assertNull(CorridorPlanner.lane(wet, 5, 1, GROUND, GROUND + 1, true));
	}

	@Test
	void unloadedAheadShortensTheWindowAndStopsAtTheEdge() {
		Terrain t = new Terrain();
		t.unloadedFromX = 4;
		Line line = Line.between(0, 0, 100, 0);
		assertEquals(3, plan(t, line, 0, GROUND, true).stops().size());
		assertEquals(Status.UNLOADED, plan(t, line, 3, GROUND, true).status());
		assertEquals(Status.DONE, plan(t, line, 100, GROUND, true).status());
	}

	@Test
	void forcedDescentIsHonored() {
		Plan p = CorridorPlanner.plan(new Query(new Terrain(), Line.between(0, 0, 30, 0), 0, GROUND, 0, -1, null, true));
		assertEquals(GROUND - 1, p.first().h());
	}
}
