package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 開路停下的原因({@link RoadPlanner#STOP_FORMAT})：一條原因只說一件事，是哪一種、在哪一格、那一格是什麼方塊。
 * 每一種擋法各一個佈置，比對 AI 看到的那一段({@link RoadPlanner#stopReason}，不含擋下次數)。地面頂在 y=0，人站在 y=1，
 * 從 4,1,0 往 +x 開到第 12 欄；擋路的東西在第 5 或 6 欄。合成地形答不出確切方塊，方塊欄是格子的分類({@link ActionRules#describeCell})。
 */
class RoadStopReasonTest {
	private static final PathRules ROAD = PathRules.FREE.builds(true).fallAtMost(1);
	private static final Cell ROCK = Cell.solid(15.0, true, true);

	private static String stop(SyntheticGrid g) {
		SearchResult r = RouteSearch.find(g, 4, 1, 0, new Goal.Road(4, 1, 0, 12, null, 0), ROAD, 0, SearchConfig.defaults());
		assertNotNull(r.phase1StopReason(), r.toString());
		return RoadPlanner.stopReason(r.phase1StopReason());
	}

	/** 第 6 欄一整面牆(上下夠高，翻不過、鑽不下)。 */
	private static SyntheticGrid wall(Cell c) {
		return new SyntheticGrid().ground(0, -10).fill(6, -10, -3, 6, 12, 3, c);
	}

	/** 挖不動(硬度是負的，基岩這類)：說挖不動，不說成受保護或缺工具。 */
	@Test
	void anUnbreakableWallSaysItCannotBeBrokenAtAll() {
		assertEquals("blocked at 6,1,0: DIG_HORIZONTAL to 6,1,0: " + ActionRules.RULE_UNBREAKABLE + " at 6,2,0 = solid block",
			stop(wall(Cell.solid(Double.POSITIVE_INFINITY, false, true))));
	}

	/** 挖得動但身上沒有對的工具：說缺工具。 */
	@Test
	void aWallTooSlowByHandSaysItNeedsATool() {
		assertEquals("blocked at 6,1,0: DIG_HORIZONTAL to 6,1,0: " + ActionRules.RULE_NEEDS_TOOL + " at 6,2,0 = solid block",
			stop(wall(Cell.solid(Double.POSITIVE_INFINITY, true, true))));
	}

	/** 規則不准挖：字頭後面接網格答得出的那一種保護；答不出時只有字頭，不猜。 */
	@Test
	void aProtectedWallSaysWhichKindOfProtection() {
		SyntheticGrid named = wall(ROCK);
		for (int y = -10; y <= 12; y++) {
			for (int z = -3; z <= 3; z++) named.protect(6, y, z, "the current task keeps it: test");
		}
		assertEquals("blocked at 6,1,0: DIG_HORIZONTAL to 6,1,0: " + ActionRules.RULE_NOT_ALLOWED_TO_BREAK
			+ ": the current task keeps it: test at 6,2,0 = solid block", stop(named));

		SyntheticGrid unnamed = wall(ROCK).protectBox(6, -10, -3, 6, 12, 3);
		assertEquals("blocked at 6,1,0: DIG_HORIZONTAL to 6,1,0: " + ActionRules.RULE_NOT_ALLOWED_TO_BREAK + " at 6,2,0 = solid block",
			stop(unnamed));
	}

	/** 牆後面是一整面水：挖開牆會讓水流進來。說是挖哪一格、會流進什麼，擋下的那一格是水的那一格。 */
	@Test
	void waterBehindAWallSaysDiggingWouldLetItFlowIn() {
		SyntheticGrid g = wall(ROCK);
		for (int y = -10; y <= 12; y++) {
			for (int z = -3; z <= 3; z++) g.water(7, y, z);
		}
		assertEquals("blocked at 6,1,0: DIG_HORIZONTAL to 6,1,0: digging 6,2,0 would let water beside it flow in at 7,2,0 = water", stop(g));
	}

	/** 前面是深坑、坑裡整片不准放方塊：說是任務不准放，放的是什麼(踩空會出事的路邊)，在哪一格。 */
	@Test
	void aPitWhereNothingMayBePlacedSaysTheTaskForbidsIt() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10).fill(6, -10, -3, 6, 0, 3, Cell.AIR);
		for (int y = -12; y <= 12; y++) {
			for (int z = -3; z <= 3; z++) g.noScaffold(6, y, z);
		}
		assertEquals("blocked at 5,1,0: WALK to 5,1,0: " + ActionRules.RULE_NO_PLACE + " (the guard rail where stepping off would hurt) at 6,0,0 = air",
			stop(g));
	}

	/** 不准進的傳送門擋在唯一能過的地方：說是傳送門、在要清開的格子裡。 */
	@Test
	void aPortalInTheWayIsNamed() {
		Cell portal = new Cell(Cell.StateKind.KNOWN, 0.0, 0.0, List.of(), false, true, false, Cell.FluidKind.NONE,
			Cell.ClimbKind.NONE, Cell.DoorKind.NONE, null, false, false, false, Cell.HazardKind.PORTAL, false, true, true, 0.0);
		SyntheticGrid g = wall(Cell.solid(Double.POSITIVE_INFINITY, false, true)).fill(6, 1, -1, 6, 3, 1, portal);
		assertEquals("blocked at 6,1,0: DIG_HORIZONTAL to 6,1,0: a portal in a cell to clear at 6,1,0 = portal", stop(g));
	}

	/**
	 * 實機(2026-12-20 堡壘開路第 1 條)的佈置：路旁一欄岩漿從上面一路流下來(第 5 欄、z=1，y=3 到 12)，頭上一層要封的那一格本身是岩漿、六個鄰格都是空氣或岩漿，沒有面可貼。
	 * 回報說得出擋路的是流下來的岩漿、是哪一欄、岩漿從多高到多高，擋下的那一格是岩漿。
	 */
	@Test
	void aLavaFallBesideTheRoadSaysWhichColumnAndHowHigh() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int y = 3; y <= 12; y++) g.lava(5, y, 1);
		assertEquals("blocked at 5,1,0: WALK to 5,1,0: the seal over head height against lava coming down the column 5,1 (lava from y=3 up to y=12) "
			+ ActionRules.RULE_NOTHING_TO_ATTACH + " at 5,3,1 = lava", stop(g));
	}

	/**
	 * 實機(2026-12-21 堡壘開路第 1、4 條)的佈置：三格寬的橋懸在空中(第 5 欄 z=1 的橋面缺一格)，旁邊 z=2 那一欄岩漿從 y=12 一路往下流到
	 * y=-10。路旁要填的岩漿格(5,1,2)本身是瀑布的一段，上下都是岩漿，沒有面可貼。回報說得出它在一道流下來的岩漿裡、哪一欄、從多高到多低。
	 */
	@Test
	void lavaToFillThatIsPartOfAFallSaysWhichColumnAndHowHigh() {
		SyntheticGrid g = new SyntheticGrid().floor(-5, -1, 20, 1, 0).air(5, 0, 1);
		for (int y = -10; y <= 12; y++) g.lava(5, y, 2);
		assertEquals("blocked at 5,1,0: WALK to 5,1,0: the block filling lava beside the road, in lava coming down the column 5,2 (lava from y=-10 up to y=12), "
			+ ActionRules.RULE_NOTHING_TO_ATTACH + " at 5,1,2 = lava", stop(g));
	}

	/** 流下來的岩漿往上超過回報的上限：寫「或更高」，不寫到世界頂。 */
	@Test
	void aVeryTallLavaFallSaysOrHigher() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int y = 3; y <= 60; y++) g.lava(5, y, 1);
		assertEquals("blocked at 5,1,0: WALK to 5,1,0: the seal over head height against lava coming down the column 5,1 (lava from y=3 up to y=35 or higher) "
			+ ActionRules.RULE_NOTHING_TO_ATTACH + " at 5,3,1 = lava", stop(g));
	}
}
