package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 開路({@link PathRules#builds})的搜尋：只照時間計價、每一步做完都走得回去、腳下是岩漿就鋪三格寬、
 * 不挖會進水的格子、同樣快時貼著直線。地面頂在 y=0，人站在 y=1。
 */
class RoadSearchTest {
	private static final PathRules ROAD = PathRules.FREE.builds(true).fallAtMost(1);

	private static SearchResult road(SyntheticGrid g, int sx, int sy, int sz, Goal goal, int scaffold) {
		return Pathfinder.find(g, sx, sy, sz, goal, ROAD, scaffold, SearchConfig.defaults().withBudget(60_000, 60_000));
	}

	/** 這一步做完之後(疊上整條路到這一步的挖放)，能不能從終點只用走的回到起點。 */
	private static void assertWalkableBothWays(NavGrid g, List<PathStep> steps) {
		OverlayGrid built = new OverlayGrid(g);
		for (PathStep step : steps) built.apply(step);
		for (PathStep step : steps) {
			List<PathStep> back = new ArrayList<>();
			ActionRules.expand(built, ROAD.walkOnly(), SearchConfig.defaults(), step.toX(), step.toY(), step.toZ(), 0, 0,
				false, false, SearchConfig.defaults().enabledDrivers(), new ActionRules.Rejections(), back);
			assertTrue(back.stream().anyMatch(b -> b.toX() == step.fromX() && b.toY() == step.fromY() && b.toZ() == step.fromZ()),
				"走不回去：" + step);
		}
	}

	@Test
	void roadPricesDigAndPlaceByTimeOnlyWhileGotoKeepsItsPenalties() {
		assertEquals(NavCosts.PLACE_ACTION_TICKS, NavCosts.placeTicks(ROAD));
		assertEquals(NavCosts.PLACE_ACTION_TICKS + NavCosts.PLACE_PENALTY_TICKS, NavCosts.placeTicks(PathRules.FREE));
		assertEquals(0.0, NavCosts.breakPenalty(ROAD, NavCosts.BREAK_PENALTY_TICKS));
		assertEquals(0.0, NavCosts.breakPenalty(ROAD, NavCosts.OWN_SCAFFOLD_BREAK_PENALTY_TICKS));
		assertEquals(NavCosts.BESIDE_PROTECTED_BREAK_PENALTY_TICKS - NavCosts.BREAK_PENALTY_TICKS,
			NavCosts.breakPenalty(ROAD, NavCosts.BESIDE_PROTECTED_BREAK_PENALTY_TICKS), "離受保護方塊遠一點的差額留著");
		assertEquals(NavCosts.BREAK_PENALTY_TICKS, NavCosts.breakPenalty(PathRules.FREE, NavCosts.BREAK_PENALTY_TICKS));
	}

	/** 從 3 格高的高台往下：不跳下去(單向)，在高台裡一格一格往下挖成台階。 */
	@Test
	void fromAPlateauTheRoadStepsDownOneBlockAtATime() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10).fill(-3, 1, -3, 5, 3, 3, Cell.solid(15.0, true, true));
		SearchResult r = road(g, 0, 4, 0, new Goal.Column(12, 0), 64);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		for (PathStep s : r.steps()) {
			assertTrue(Math.abs(s.toY() - s.fromY()) <= 1, "一步最多升降一格：" + s);
			assertFalse(s.kind() == MoveKind.FALL, "不跳下去：" + s);
		}
		assertWalkableBothWays(g, r.steps());
	}

	/** 上 3 格高的山壁：不原地墊高(墊完原地被方塊佔住，走不回去)，挖進山壁一格一格往上。 */
	@Test
	void upACliffTheRoadDigsStepsInsteadOfPillaring() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10).fill(5, 1, -3, 15, 3, 3, Cell.solid(15.0, true, true));
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(10, 0), 64);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().noneMatch(s -> s.kind() == MoveKind.PILLAR_UP), "沒有原地墊高：" + r.steps());
		assertTrue(r.stats().rejectedOneWay() > 0, "單向的走法被排掉：" + r.stats());
		assertWalkableBothWays(g, r.steps());
	}

	/** 繞不過的寬岩漿池：每一步放中線加兩側三格，價錢是三次放置的時間。 */
	@Test
	void lavaIsPavedThreeWideAndPricedAsThreePlacements() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = 3; x <= 8; x++) {
			for (int z = -60; z <= 60; z++) {
				g.lava(x, 0, z);
				g.lava(x, -1, z);
			}
		}
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(12, 0), 64);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		List<PathStep> paved = r.steps().stream().filter(s -> s.kind() == MoveKind.PAVE).toList();
		assertEquals(6, paved.size(), "岩漿上每一格都鋪：" + r.steps());
		for (PathStep s : paved) {
			assertEquals(3, s.placeCount(), "中線加兩側：" + s);
			assertEquals(NavCosts.SNEAK_ONE_BLOCK_TICKS + 3 * NavCosts.PLACE_ACTION_TICKS, s.costTicks(), 1e-6, "只算時間：" + s);
		}
		assertWalkableBothWays(g, r.steps());

		SearchResult tooFew = road(g, 0, 1, 0, new Goal.Column(12, 0), 10);
		assertTrue(tooFew.steps().stream().noneMatch(s -> s.kind() == MoveKind.PAVE && s.placeCount() < 3), "材料不夠時不鋪成一格寬");
	}

	/** 兩層厚的岩漿塊當地板(挖不出底下站得住的溝)：挖掉換成實心方塊再走上去，不站在岩漿塊上。 */
	@Test
	void aMagmaFloorIsReplaced() {
		Cell magma = new Cell(Cell.StateKind.KNOWN, 0.0, 1.0, List.of(Box3.FULL), false, false, false, Cell.FluidKind.NONE,
			Cell.ClimbKind.NONE, Cell.DoorKind.NONE, null, false, false, false, Cell.HazardKind.CONTACT_DAMAGE, false, true, true, 10.0);
		SyntheticGrid g = new SyntheticGrid().ground(0, -10).fill(3, -1, -60, 6, 0, 60, magma);
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(10, 0), 64);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		List<PathStep> paved = r.steps().stream().filter(s -> s.kind() == MoveKind.PAVE).toList();
		assertEquals(4, paved.size(), r.steps().toString());
		for (PathStep s : paved) {
			assertEquals(1, s.breakCount(), "挖掉岩漿塊：" + s);
			assertEquals(1, s.placeCount(), "換成實心方塊：" + s);
		}
	}

	/**
	 * 一條岩漿塊堤道，兩側地面是岩漿、身體高度是基岩牆(只能走堤道)：岩漿塊挖掉換成填料，旁邊是岩漿也照換
	 * (挖掉後同一步馬上放回)，兩側的岩漿一起補成實心。
	 */
	@Test
	void aMagmaCausewayBesideLavaIsReplacedToo() {
		Cell magma = new Cell(Cell.StateKind.KNOWN, 0.0, 1.0, List.of(Box3.FULL), false, false, false, Cell.FluidKind.NONE,
			Cell.ClimbKind.NONE, Cell.DoorKind.NONE, null, false, false, false, Cell.HazardKind.CONTACT_DAMAGE, false, true, true, 10.0);
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = 3; x <= 8; x++) {
			for (int z = -60; z <= 60; z++) {
				g.lava(x, -1, z);
				if (z == 0) g.set(x, 0, z, magma);
				else g.lava(x, 0, z);
			}
		}
		g.fill(3, 1, -60, 8, 3, -1, Cell.solid(Double.POSITIVE_INFINITY, false, true));
		g.fill(3, 1, 1, 8, 3, 60, Cell.solid(Double.POSITIVE_INFINITY, false, true));
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(12, 0), 64);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		List<PathStep> onMagma = r.steps().stream().filter(s -> s.kind() == MoveKind.PAVE && s.breakCount() == 1).toList();
		assertEquals(6, onMagma.size(), "堤道每一格都換掉：" + r.steps());
		for (PathStep s : onMagma) assertEquals(3, s.placeCount(), "換掉的落腳面加兩側：" + s);
	}

	/** 牆裡有水：開路不挖貼著水的格子(水會把路淹掉)，goto 照舊會挖。 */
	@Test
	void theRoadDoesNotDigBesideWaterButGotoStillDoes() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10).fill(5, 1, -2, 5, 3, 2, Cell.solid(15.0, true, true));
		for (int z = -2; z <= 2; z++) if (z != 0) g.water(6, 1, z);
		g.water(6, 2, 0);
		for (int z = -40; z <= 40; z++) {
			if (Math.abs(z) > 2) g.fill(5, 1, z, 5, 3, z, Cell.solid(Double.POSITIVE_INFINITY, false, true));
		}
		SearchResult roadResult = road(g, 0, 1, 0, new Goal.Column(10, 0), 64);
		for (PathStep s : roadResult.steps()) {
			for (PathStep.BlockChange ch : s.changes()) {
				if (ch.kind() != PathStep.BlockChange.ChangeKind.BREAK) continue;
				for (int[] d : ActionRules.CARDINALS) assertFalse(g.cell(ch.x() + d[0], ch.y(), ch.z() + d[1]).isWater(), "挖了貼著水的格子：" + ch);
				assertFalse(g.cell(ch.x(), ch.y() + 1, ch.z()).isWater(), "挖了水底下的格子：" + ch);
			}
		}
		SearchResult gotoResult = Pathfinder.find(g, 0, 1, 0, new Goal.Column(10, 0), PathRules.FREE, 64, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, gotoResult.status(), gotoResult.toString());
	}

	/**
	 * 在岩漿湖上鋪路途中轉彎(目的地偏向一側)：前一步補的側邊就是下一步的落腳面，搜尋看得到自己鋪好的路面，
	 * 不再鋪一次，整條路通過採用前的重查。
	 */
	@Test
	void aRoadTurningOnLavaPassesTheAdoptionRecheck() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = 3; x <= 20; x++) {
			for (int z = -30; z <= 30; z++) {
				g.lava(x, 0, z);
				g.lava(x, -1, z);
			}
		}
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(24, 12), 256);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().anyMatch(st -> st.kind() == MoveKind.PAVE), r.steps().toString());
		assertEquals(-1, PathValidator.firstInvalidStep(g, r.steps(), ROAD, SearchConfig.defaults(), 256), r.steps().toString());
	}

	/** 圓心 (cx, cz)、半徑 r 的兩層深岩漿湖(湖面在地面那一層)；邊界取 r² + r，免得上下左右各凸出孤零零的一格。 */
	private static SyntheticGrid roundLavaLake(int cx, int cz, int r) {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = cx - r; x <= cx + r; x++) {
			for (int z = cz - r; z <= cz + r; z++) {
				if ((x - cx) * (x - cx) + (z - cz) * (z - cz) > r * r + r) continue;
				g.lava(x, 0, z);
				g.lava(x, -1, z);
			}
		}
		return g;
	}

	/** 路線穿過半徑 12 的圓形岩漿湖正中間：沿岸要多走半圈(弧長是弦長的 1.57 倍)，路要走很多趟，鋪過去(見 {@link Pathfinder#ROAD_TRIPS})。 */
	@Test
	void aRoadThroughTheMiddleOfARoundLavaLakeIsPavedAcross() {
		SearchResult r = road(roundLavaLake(20, 0, 12), 0, 1, 0, new Goal.Column(40, 0), 256);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().filter(st -> st.kind() == MoveKind.PAVE).count() >= 20, "直直鋪過湖：" + r.steps());
	}

	/** 路線只擦到半徑 12 的圓形岩漿湖的邊(切進 2 格，不到半徑的兩成)：沿岸多走的一點路回本不了鋪岩漿的工，沿岸走、不放方塊。 */
	@Test
	void aRoadThatOnlyGrazesARoundLavaLakeWalksAlongTheShore() {
		SearchResult r = road(roundLavaLake(20, 10, 12), 0, 1, 0, new Goal.Column(40, 0), 256);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertEquals(0, r.placeCount(), "沿岸走：" + r.steps());
	}

	/**
	 * 岩漿海比路面低一格(地獄常見：岸比岩漿面高一格)：路面放在岩漿正上方的空格，一腳踩空就落進岩漿，
	 * 和鋪在岩漿面上一樣鋪成 3 格寬，不搭一格寬的橋。
	 */
	@Test
	void aRoadJustAboveLavaIsPavedThreeWideNotBridged() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = 3; x <= 8; x++) {
			for (int z = -60; z <= 60; z++) {
				g.set(x, 0, z, Cell.AIR);
				g.lava(x, -1, z);
			}
		}
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(12, 0), 64);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().noneMatch(st -> st.kind() == MoveKind.BRIDGE || st.kind() == MoveKind.FILL_GAP_AND_CROSS),
			"不搭一格寬的橋：" + r.steps());
		List<PathStep> paved = r.steps().stream().filter(st -> st.kind() == MoveKind.PAVE).toList();
		assertEquals(6, paved.size(), "岩漿上方每一格都鋪：" + r.steps());
		for (PathStep st : paved) assertEquals(3, st.placeCount(), "落腳面加兩側：" + st);
	}

	/** 平地上斜著走：同樣快的走法很多，挑貼著直線的，不先把斜走用完再直走。 */
	@Test
	void onEqualTimeTheRoadKeepsToTheStraightLine() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(20, 6), 64);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		double len = Math.hypot(20, 6);
		for (PathStep s : r.steps()) {
			double off = Math.abs(s.toX() * 6.0 / len - s.toZ() * 20.0 / len);
			assertTrue(off <= 1.0, "離直線不到一格：" + s + " off=" + off + " steps=" + r.steps());
		}
	}

	/**
	 * 遊戲端的 {@code canPlace} 對岩漿格也說可以(原版岩漿可以直接放方塊取代，開路的鋪岩漿要用)，合成地形同樣如此。
	 * goto(不開路)的每一個放置動作仍然不往岩漿裡放：搭橋、墊高、補缺口都自己擋掉岩漿格，只有開路的鋪岩漿會放進去。
	 */
	@Test
	void gotoNeverPlacesIntoLavaEvenThoughLavaCellsArePlaceable() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = 3; x <= 8; x++) {
			for (int z = -60; z <= 60; z++) {
				g.lava(x, 0, z);
				g.lava(x, -1, z);
				if (x == 5) g.lava(x, 1, z);
			}
		}
		assertTrue(g.canPlace(5, 0, 0), "岩漿格准許放置(和遊戲端同一個語意)");
		for (Goal goal : List.of(new Goal.Column(12, 0), new Goal.Block(12, 1, 0))) {
			SearchResult r = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE, 256, SearchConfig.defaults().withBudget(60_000, 60_000));
			for (PathStep st : r.steps()) {
				for (PathStep.BlockChange ch : st.changes()) {
					if (ch.kind() == PathStep.BlockChange.ChangeKind.PLACE) {
						assertFalse(g.cell(ch.x(), ch.y(), ch.z()).isLava(), "goto 往岩漿裡放了：" + st);
					}
				}
				assertFalse(st.kind() == MoveKind.PAVE, "goto 不鋪岩漿：" + st);
			}
		}
	}

	/** 分段停點連續幾段都沒有更靠近目標時，分段追蹤數得出來；一段更近了就從頭算。 */
	@Test
	void stalledSegmentsCountConsecutiveSegmentsThatGetNoCloser() {
		SegmentTracker t = new SegmentTracker();
		t.acceptSegment(0, 1, 0, 20.0, false);
		assertEquals(0, t.stalledSegments());
		t.acceptSegment(1, 1, 0, 20.0, false);
		t.acceptSegment(2, 1, 0, 19.8, false);
		assertEquals(2, t.stalledSegments(), "沒有更近 0.5 格以上就算沒更近");
		t.acceptSegment(3, 1, 0, 15.0, false);
		assertEquals(0, t.stalledSegments());
	}
}
