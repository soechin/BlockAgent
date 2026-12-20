package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 算路正式入口({@link RouteSearch})的離線回歸：開闊地的長牆與城牆、長屋遠門、迷宮、封死的房間與洞穴、垂直施工、
 * 山坡與圍牆的成對場景、先安全靠近。
 * 每個場景的起點都在一片沒有邊界的平地上({@link SyntheticGrid#ground})，任何做法都碰不到邊。
 * 表格印在標準輸出，是 {@link RouteSearch} 各項額度的量測紀錄：「輪」是一個 tick 的運算量。
 */
class RouteSearchTest {
	private static final int ROUND = SearchConfig.DEFAULT_PER_TICK_QUOTA;
	/**
	 * 從設目標到有結果最多等幾輪：正向 15,000 個節點(每輪 500 個，30 輪)、另找落差小的走法 5,000 個節點(10 輪)、
	 * 回程 2,000 個節點(4 輪)，各自進位後不到 50 輪。
	 */
	private static final int LONGEST_WAIT_ROUNDS = 50;

	private record Run(SearchResult result, RouteSearch.Tally tally, int rounds) {
		int changes() {
			return result.breakCount() + result.placeCount();
		}

		SearchResult.Status status() {
			return result.status();
		}

		RouteSearch.Source source() {
			return tally.source();
		}
	}

	/** 照每 tick 的配額分次推進到結束。 */
	private static Run run(NavGrid g, int sx, int sy, int sz, Goal goal, PathRules rules, int scaffold, SearchConfig cfg, int quota) {
		RouteSearch search = RouteSearch.start(g, sx, sy, sz, goal, rules, scaffold, cfg);
		int rounds = 0;
		while (!search.isDone()) {
			search.step(quota);
			rounds++;
		}
		return new Run(search.result(), search.tally(), rounds);
	}

	private static Run run(Scenario s) {
		return run(s.grid().get(), 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults(), ROUND);
	}

	private static int rounds(int nodes) {
		return Math.max(1, (nodes + ROUND - 1) / ROUND);
	}

	static List<Scenario> openTerrain() {
		PathRules free = PathRules.FREE;
		Goal.Block behind = new Goal.Block(7, 1, 0);
		List<Scenario> all = new ArrayList<>(scenarios().values());
		all.add(new Scenario("wall3_gate_-100", () -> wallWithGate(3, -100), behind, free, 0, true));
		all.add(new Scenario("wall3_gate_40", () -> wallWithGate(3, 40), behind, free, 0, true));
		all.add(new Scenario("wall2_gate_40", () -> wallWithGate(2, 40), behind, free, 64, true));
		all.add(new Scenario("wall2_gate_150", () -> wallWithGate(2, 150), behind, free, 64, true));
		all.add(new Scenario("castle6x4_gate_100", () -> castleWall(6, 4, 100), new Goal.Block(12, 1, 0), free, 64, true));
		all.add(new Scenario("compound_corner", RouteSearchTest::compoundWithSideGate, behind, free, 0, true));
		all.add(new Scenario("gate_unloaded", RouteSearchTest::wallWithUnloadedGate, behind, free, 0, true));
		all.add(new Scenario("parallel_wall", RouteSearchTest::wallBesideTheWay, new Goal.Block(60, 1, 0), free, 0, true));
		all.add(new Scenario("plain_60", RouteSearchTest::field, new Goal.Block(60, 1, 20), free, 0, true));
		all.add(new Scenario("forest_60", RouteSearchTest::forest, new Goal.Block(60, 1, 20), free, 0, true));
		all.add(new Scenario("maze_41", () -> maze(41, 11), new Goal.Block(80, 1, 80), free, 0, true));
		all.add(new Scenario("maze_41_b", () -> maze(41, 23), new Goal.Block(80, 1, 40), free, 0, true));
		all.add(new Scenario("maze_81", () -> maze(81, 7), new Goal.Block(160, 1, 160), free, 0, true));
		all.add(new Scenario("maze_81_b", () -> maze(81, 19), new Goal.Block(160, 1, 80), free, 0, true));
		all.add(new Scenario("stones_at_25", () -> wallWithSteppingStones(25), new Goal.Block(12, 1, 0), free, 64, false));
		all.add(new Scenario("terrace_gate_25", () -> terraceOnTheWayToTheGate(25), new Goal.Block(12, 1, 0), free, 64, true));
		all.add(new Scenario("wall_halfway_30", () -> wallHalfway(30), new Goal.Block(100, 1, 0), free, 64, true));
		return all;
	}

	/**
	 * 沒有准許先靠近的規則下，正式入口交出來的就是正向搜尋的結果。不遠的現成通道走得到而且不挖不放；
	 * 預算內找不到的(門在一百格外、大迷宮、封死的長屋)照實回報預算用完，一格都不動，不說成無路。
	 * 封死的小屋非挖不可，挖開牆上一個人高的洞進去。
	 */
	@Test
	void handsOverTheForwardSearchAndLeavesTerrainAloneWhenTheBudgetRunsOut() {
		System.out.printf(Locale.ROOT, "%-19s %-17s %-8s %4s %6s %3s %3s%n", "scenario", "status", "source", "wait", "fwd", "brk", "plc");
		Map<String, Run> runs = new LinkedHashMap<>();
		for (Scenario s : openTerrain()) {
			SearchResult alone = Pathfinder.find(s.grid().get(), 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults());
			Run r = run(s);
			runs.put(s.name(), r);
			System.out.printf(Locale.ROOT, "%-19s %-17s %-8s %4d %6d %3d %3d%n", s.name(), r.status(), r.source(), r.rounds(),
				r.tally().forward(), r.result().breakCount(), r.result().placeCount());

			assertTrue(r.rounds() <= LONGEST_WAIT_ROUNDS, s.name() + " 等太久：" + r.rounds());
			assertEquals(RouteSearch.Source.FORWARD, r.source(), s.name());
			assertEquals(alone.status(), r.status(), s.name());
			assertEquals(alone.steps(), r.result().steps(), s.name());
			assertTrue(r.rounds() <= rounds(alone.stats().expandedNodes()) + 1, s.name() + " 不比只做正向搜尋多等");
			if (r.status() == SearchResult.Status.REACHED) {
				assertTrue(PathValidator.isValid(s.grid().get(), r.result().steps(), s.rules(), SearchConfig.defaults(), s.scaffold()),
					s.name() + " 交出來的路要通過重查");
			}
			if (r.status() == SearchResult.Status.BUDGET_EXHAUSTED) {
				assertTrue(r.result().steps().isEmpty(), s.name() + " 預算用完時不交半截的路");
			}
		}

		// 有現成通道、走過去不遠的不挖放
		for (String name : List.of("house_door_30", "house_door_50", "house_in_lane", "wall3_gate_40", "compound_corner",
			"parallel_wall", "plain_60", "forest_60", "maze_41", "wall_halfway_30")) {
			Run r = runs.get(name);
			assertEquals(SearchResult.Status.REACHED, r.status(), name);
			assertEquals(0, r.changes(), name);
		}
		// 手上沒有墊腳材料、門在一百格外或根本沒有門：預算內找不到，不能說成無路，也不動地形
		for (String name : List.of("house_door_100", "house_door_150", "wall3_gate_100", "wall3_gate_-100", "castle6x4_gate_100",
			"gate_unloaded", "house_unloaded", "cave_large", "house_sealed")) {
			Run r = runs.get(name);
			assertFalse(r.status() == SearchResult.Status.NO_PATH, name);
			assertEquals(0, r.changes(), name);
		}
		// 封死的小屋：沒有門，挖開牆上腳與頭兩格進去，不墊
		Run hut = runs.get("sealed_hut");
		assertEquals(SearchResult.Status.REACHED, hut.status());
		assertEquals(2, hut.result().breakCount());
		assertEquals(0, hut.result().placeCount());
	}

	/** 分幾次推進都得到同一個結果、同樣的各路展開數。 */
	@Test
	void sameResultHoweverItIsSliced() {
		Map<String, Scenario> all = new LinkedHashMap<>();
		for (Scenario s : openTerrain()) all.put(s.name(), s);
		for (String name : List.of("wall3_gate_100", "house_sealed", "house_door_150", "wall2_gate_150", "maze_41", "plateau_large",
			"gate_unloaded", "pillar_10")) {
			Scenario s = all.get(name);
			Run whole = run(s.grid().get(), 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults(), Integer.MAX_VALUE);
			for (int quota : new int[]{ROUND, 137, 1}) {
				Run sliced = run(s.grid().get(), 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults(), quota);
				assertEquals(whole.status(), sliced.status(), name + " quota=" + quota);
				assertEquals(whole.result().steps(), sliced.result().steps(), name + " quota=" + quota);
				assertEquals(whole.tally(), sliced.tally(), name + " quota=" + quota);
			}
		}
	}

	/** 反射與戰鬥的小預算只做正向搜尋：用完先走一段，不排其他搜尋。 */
	@Test
	void smallBudgetIdentitiesOnlySearchForward() {
		Scenario s = scenarios().get("wall3_gate_100");
		SearchConfig reflex = SearchConfig.forReflex(1L);
		SearchResult alone = Pathfinder.find(s.grid().get(), 0, 1, 0, s.goal(), s.rules(), s.scaffold(), reflex);
		Run r = run(s.grid().get(), 0, 1, 0, s.goal(), s.rules(), s.scaffold(), reflex, reflex.perTickNodeQuota());
		assertEquals(SearchResult.Status.PARTIAL, r.status());
		assertEquals(alone.steps(), r.result().steps());
		assertEquals(RouteSearch.Source.FORWARD, r.source());
		assertEquals(0, r.tally().gentlerRoute() + r.tally().returnTrip());
	}

	/** 目標在未載入的那一側：走到邊界的停點由正向搜尋選。 */
	@Test
	void boundaryStopComesFromTheForwardSearch() {
		Goal goal = new Goal.Column(160, -150);
		SearchResult alone = Pathfinder.find(twoWaysToTheBoundary(), 0, 1, 0, goal, PathRules.FREE, 0, SearchConfig.defaults());
		Run r = run(twoWaysToTheBoundary(), 0, 1, 0, goal, PathRules.FREE, 0, SearchConfig.defaults(), ROUND);
		assertEquals(SearchResult.Status.PARTIAL, alone.status());
		assertEquals(SearchResult.Status.PARTIAL, r.status());
		assertEquals(alone.steps(), r.result().steps());
		assertEquals(RouteSearch.Source.FORWARD, r.source());
	}

	/**
	 * 兩格高的直壁、圍牆與台階：有現成台階而且就在旁邊時走台階；其餘墊腳翻過去，一格都不挖。
	 * 每個場景各跑一次指定高度的目標與只給水平位置的目標。墊腳數是現行成本下的量測值：
	 * 門或缺口離 13 格以上時，墊一格比走過去便宜({@link DigRulesTest} 量門距)。
	 */
	@Test
	void stepsOverLowObstaclesWithoutDigging() {
		List<Pair> pairs = List.of(
			new Pair("slope_stairs_2", () -> slopeWithNaturalStairs(2), new Goal.Block(12, 3, 0), 0),
			new Pair("slope_stairs_17", () -> slopeWithNaturalStairs(17), new Goal.Block(12, 3, 0), 1),
			new Pair("slope_no_stairs", () -> slopeWithNaturalStairs(-1), new Goal.Block(12, 3, 0), 1),
			new Pair("three_terraces", RouteSearchTest::threeTerraces, new Goal.Block(30, 7, 0), 3),
			new Pair("goal_on_wall", () -> thickWall(1, 30), new Goal.Block(5, 3, 0), 1),
			new Pair("plateau2_top", RouteSearchTest::lowPlateau, new Goal.Block(12, 3, 0), 1),
			new Pair("wall2_gate_30", () -> thickWall(1, 30), new Goal.Block(12, 1, 0), 1),
			new Pair("thick12_gate_30", () -> thickWall(12, 30), new Goal.Block(20, 1, 0), 1),
			new Pair("zigzag2_gate_30", () -> zigzagWall(30), new Goal.Block(12, 1, 0), 1),
			new Pair("wall2_gate_100", () -> thickWall(1, 100), new Goal.Block(12, 1, 0), 1),
			new Pair("hill_around_15", () -> hillInTheWay(15), new Goal.Block(30, 1, 0), 1),
			new Pair("hill_around_60", () -> hillInTheWay(60), new Goal.Block(30, 1, 0), 1),
			new Pair("raised_yard_gate_30", () -> raisedYard(30), new Goal.Block(12, 2, 0), 1),
			new Pair("sunken_yard_gate_30", () -> sunkenYard(30), new Goal.Block(12, 0, 0), 1),
			new Pair("rolling_slope", RouteSearchTest::rollingSlope, new Goal.Block(40, 9, 0), 4),
			new Pair("valley_far_behind", RouteSearchTest::valleyFarBehindTheRidge, new Goal.Block(90, 1, 0), 1));

		System.out.printf(Locale.ROOT, "%-20s %-4s | %-12s %5s %7s %3s %3s %6s %6s | %s%n",
			"scenario", "goal", "source", "wait", "cost", "brk", "plc", "fwd", "gentle", "places");
		for (Pair pair : pairs) {
			for (boolean knowsHeight : new boolean[]{true, false}) {
				Goal goal = knowsHeight ? pair.goal() : new Goal.Column(pair.goal().x(), pair.goal().z());
				Run r = run(pair.grid().get(), 0, 1, 0, goal, PathRules.FREE, 64, SearchConfig.defaults(), ROUND);
				String label = pair.name() + (knowsHeight ? " XYZ" : " XZ");
				System.out.printf(Locale.ROOT, "%-20s %-4s | %-12s %5d %7.1f %3d %3d %6d %6d | %d%n", pair.name(),
					knowsHeight ? "XYZ" : "XZ", r.source(), r.rounds(), r.result().totalCost(), r.result().breakCount(),
					r.result().placeCount(), r.tally().forward(), r.tally().gentlerRoute(), pair.places());
				assertEquals(SearchResult.Status.REACHED, r.status(), label);
				assertEquals(0, r.result().breakCount(), label + " 不挖");
				assertEquals(pair.places(), r.result().placeCount(), label + " 墊腳數");
			}
		}
	}

	/**
	 * 同一個水平位置有地表也有地下室：指定高度的目標要走階梯下到地下室那一層，只給水平位置的目標走到地表就算到。
	 * 兩種都不挖。
	 */
	@Test
	void sameColumnWithAndWithoutHeight() {
		Run cellar = run(cellarUnderTheSurface(), 0, 1, 0, new Goal.Block(30, -4, 0), PathRules.FREE, 64, SearchConfig.defaults(), ROUND);
		assertEquals(SearchResult.Status.REACHED, cellar.status());
		assertEquals(0, cellar.changes(), "有階梯就不往下挖");
		PathStep lastDown = cellar.result().steps().get(cellar.result().steps().size() - 1);
		assertEquals(-4, lastDown.toY(), "要到地下室那一層");

		Run surface = run(cellarUnderTheSurface(), 0, 1, 0, new Goal.Column(30, 0), PathRules.FREE, 64, SearchConfig.defaults(), ROUND);
		assertEquals(SearchResult.Status.REACHED, surface.status());
		assertEquals(0, surface.changes());
		assertTrue(surface.result().steps().stream().allMatch(st -> st.toY() == 1), "只給水平位置時留在地表");
		System.out.printf(Locale.ROOT, "[same-column] cellar: wait=%d steps=%d | surface: wait=%d steps=%d%n",
			cellar.rounds(), cellar.result().steps().size(), surface.rounds(), surface.result().steps().size());
	}

	/** 地表下面一間地下室(站位在 y=-4)，入口是起點旁一道往下的階梯，接一條走道通到地下室。 */
	private static SyntheticGrid cellarUnderTheSurface() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -30);
		for (int i = 1; i <= 5; i++) {
			g.fill(3 + i, 1 - i, 0, 3 + i, 0, 0, Cell.AIR);
		}
		g.fill(9, -4, 0, 27, -3, 0, Cell.AIR_INDOOR);
		g.fill(28, -4, -2, 32, -2, 2, Cell.AIR_INDOOR);
		return g;
	}

	/** 河谷：指定高度時走下谷底再爬上對岸、不搭橋橫越；只給水平位置時，谷中央那一欄走到谷底就算到。 */
	@Test
	void valleyWithAndWithoutHeight() {
		Run farRim = run(valley(), 0, 1, 0, new Goal.Block(40, 1, 0), PathRules.FREE, 64, SearchConfig.defaults(), ROUND);
		assertEquals(SearchResult.Status.REACHED, farRim.status());
		assertEquals(0, farRim.changes(), "有坡可走就不搭橋");
		assertTrue(farRim.result().steps().stream().anyMatch(st -> st.toY() == VALLEY_FLOOR), "走谷底過去");

		Run column = run(valley(), 0, 1, 0, new Goal.Column(20, 0), PathRules.FREE, 64, SearchConfig.defaults(), ROUND);
		assertEquals(SearchResult.Status.REACHED, column.status());
		assertEquals(0, column.changes());
		assertEquals(VALLEY_FLOOR, lastStep(column).toY(), "只給水平位置時走到谷底那一欄");

		Run floor = run(valley(), 0, 1, 0, new Goal.Block(20, VALLEY_FLOOR, 0), PathRules.FREE, 64, SearchConfig.defaults(), ROUND);
		assertEquals(SearchResult.Status.REACHED, floor.status());
		assertEquals(0, floor.changes());
		assertEquals(VALLEY_FLOOR, lastStep(floor).toY(), "指定高度就到那個高度");

		// 指定谷中央、和兩岸同高的懸空位置(離谷底 6 格、離岸 10 格)：要自己搭過去，預算內找不到時不能說成無路
		Run midAir = run(valley(), 0, 1, 0, new Goal.Block(20, 1, 0), PathRules.FREE, 64, SearchConfig.defaults(), ROUND);
		assertTrue(midAir.status() == SearchResult.Status.REACHED || midAir.status() == SearchResult.Status.BUDGET_EXHAUSTED,
			midAir.status().toString());
		System.out.printf(Locale.ROOT, "[valley] far_rim wait=%d steps=%d | column wait=%d steps=%d | mid_air %s wait=%d p2=%d plc=%d%n",
			farRim.rounds(), farRim.result().steps().size(), column.rounds(), column.result().steps().size(), midAir.status(),
			midAir.rounds(), midAir.result().stats().phase2Expanded(), midAir.result().placeCount());
	}

	private static final int VALLEY_FLOOR = -5;

	private static PathStep lastStep(Run r) {
		return r.result().steps().get(r.result().steps().size() - 1);
	}

	/** x=10–30 一道沿 z 延伸 80 格的河谷：兩岸一格一階往下，谷底比兩岸低 6 格。 */
	private static SyntheticGrid valley() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -40);
		for (int x = 10; x <= 30; x++) {
			int depth = Math.min(6, Math.min(x - 9, 31 - x));
			g.fill(x, 1 - depth, -40, x, 0, 40, Cell.AIR);
		}
		return g;
	}

	/**
	 * 終界的兩座島中間隔著虛空。對岸已載入、材料夠：指定高度或只給水平位置都搭橋過去；材料不夠就說缺材料。
	 * 對岸還沒載入：固定目的地的走法不往看不到的地方搭橋，照實回報未載入。
	 */
	@Test
	void voidGapWithAndWithoutHeight() {
		for (Goal goal : List.of(new Goal.Block(25, 1, 0), new Goal.Column(25, 0))) {
			Run enough = run(twoIslands(false), 0, 1, 0, goal, PathRules.FREE, 64, SearchConfig.defaults(), ROUND);
			assertEquals(SearchResult.Status.REACHED, enough.status(), goal.toString());
			assertEquals(9, enough.result().placeCount(), goal + " 只補缺口那 9 格");

			Run tooFew = run(twoIslands(false), 0, 1, 0, goal, PathRules.FREE, 3, SearchConfig.defaults(), ROUND);
			assertEquals(SearchResult.Status.MISSING_MATERIALS, tooFew.status(), goal.toString());
			assertTrue(tooFew.result().steps().isEmpty(), "材料不夠就不搭半截");

			Run unseen = run(twoIslands(true), 0, 1, 0, goal, PathRules.FREE.approach(true), 64, SearchConfig.defaults(), ROUND);
			// 走到這一側的島邊為止(那幾步回得來)，之後從島邊再算就照實回報未載入
			assertEquals(SearchResult.Status.PARTIAL, unseen.status(), goal.toString());
			assertEquals(0, unseen.changes(), goal + " 不往沒載入的虛空搭橋");
			PathStep edge = lastStep(unseen);
			assertTrue(edge.toX() <= 10 && edge.toY() == 1, "停在這一側的島上：" + edge);
			Run atEdge = run(twoIslands(true), edge.toX(), edge.toY(), edge.toZ(), goal, PathRules.FREE.approach(true), 64,
				SearchConfig.defaults(), ROUND);
			assertEquals(SearchResult.Status.CHUNK_UNLOADED, atEdge.status(), goal.toString());
			assertTrue(atEdge.result().steps().isEmpty(), goal + " 島邊再算也不搭橋");
			System.out.printf(Locale.ROOT, "[void-gap] %s enough wait=%d | too_few wait=%d | unseen wait=%d steps=%d then wait=%d%n", goal,
				enough.rounds(), tooFew.rounds(), unseen.rounds(), unseen.result().steps().size(), atEdge.rounds());
		}
	}

	/** 兩座懸空的島(x=-5–10 與 x=20–30)，中間 9 格虛空；{@code farUnloaded} 時 x ≥ 16 都還沒載入。 */
	private static SyntheticGrid twoIslands(boolean farUnloaded) {
		SyntheticGrid g = new SyntheticGrid().floor(-5, -5, 10, 5, 0).floor(20, -5, 30, 5, 0);
		if (farUnloaded) {
			for (int x = 16; x <= 32; x++) {
				for (int z = -8; z <= 8; z++) g.unloadColumn(x, z, -8, 8);
			}
		}
		return g;
	}

	/** 圍牆裡的地板比外面高一格：兩格高的圍牆(從外面算)，門在沿牆 {@code gateAt} 格外，門口有一階台階。 */
	private static SyntheticGrid raisedYard(int gateAt) {
		SyntheticGrid g = field();
		g.fill(6, 1, -190, 190, 1, 190, Cell.solid(15.0, true, true));
		g.fill(5, 1, -190, 5, 2, 190, Cell.solid(15.0, true, true));
		g.set(5, 2, gateAt, Cell.AIR);
		return g;
	}

	/** 圍牆裡的地板比外面低一格：兩格高的圍牆，門在沿牆 {@code gateAt} 格外，門後有一階往下的台階。 */
	private static SyntheticGrid sunkenYard(int gateAt) {
		SyntheticGrid g = field();
		g.fill(5, 1, -190, 5, 2, 190, Cell.solid(15.0, true, true));
		g.fill(5, 1, gateAt, 5, 2, gateAt, Cell.AIR);
		g.fill(7, 0, -190, 190, 0, 190, Cell.AIR);
		g.fill(7, -1, -190, 190, -1, 190, Cell.solid(15.0, true, true));
		return g;
	}

	/**
	 * 連續起伏的山坡：整體往 +x 升高，每 8 格一道兩格高的直壁，直壁之間的坡面有一格深的淺溝。
	 * 上到一層之後會先下一格再往上，但都比墊腳的那一步高。
	 */
	private static SyntheticGrid rollingSlope() {
		SyntheticGrid g = field();
		for (int i = 1; i <= 4; i++) {
			g.fill(8 * i, 1, -190, 190, 2 * i, 190, Cell.solid(15.0, true, true));
		}
		for (int i = 1; i <= 3; i++) {
			g.fill(8 * i + 4, 2 * i, -190, 8 * i + 5, 2 * i, 190, Cell.AIR);
		}
		return g;
	}

	/** 墊一步上兩格高的台地之後，在台地上走 60 格才從緩坡下到另一邊的谷地；繞過台地要沿著它走 150 格。 */
	private static SyntheticGrid valleyFarBehindTheRidge() {
		SyntheticGrid g = field();
		g.fill(5, 1, -150, 65, 2, 150, Cell.solid(15.0, true, true));
		g.fill(64, 2, -150, 65, 2, 150, Cell.AIR);
		g.fill(65, 1, -150, 65, 1, 150, Cell.AIR);
		g.fill(64, 1, -150, 64, 1, 150, Cell.solid(15.0, true, true));
		return g;
	}

	/**
	 * 垂直施工：往上墊、往下挖、挖進有空腔的地下室、山邊搭橋。量展開節點數、等待輪數與挖放量。
	 * 交出來的路都要通過重查，挖放量不超過垂直距離的合理倍數。
	 */
	@Test
	void buildsUpAndDigsDownWithinBudget() {
		PathRules free = PathRules.FREE;
		PathRules deepFall = free.fallUpTo(5);
		Map<String, Scenario> all = scenarios();
		List<Scenario> picked = new ArrayList<>();
		for (String name : List.of("pillar_5", "pillar_10", "dig_down_5", "dig_down_10", "plateau_small")) {
			picked.add(all.get(name));
		}
		picked.add(new Scenario("pillar_20", RouteSearchTest::field, new Goal.Block(0, 21, 0), free, 64, false));
		picked.add(new Scenario("dig_down_20", () -> thickGround(40), new Goal.Block(0, -19, 0), free, 0, false));
		picked.add(new Scenario("dig_diag_20", () -> thickGround(60), new Goal.Block(30, -19, 10), free, 0, false));
		picked.add(new Scenario("dig_soft_top", () -> layered(5.0, 15.0), new Goal.Block(0, -29, 0), free, 0, false));
		for (int height : new int[]{2, 3, 4, 6}) {
			picked.add(new Scenario("room_h" + height, () -> buriedHut(height), new Goal.Block(0, -9, 0), free, 0, false));
		}
		picked.add(new Scenario("room_h3_fall5", () -> buriedHut(3), new Goal.Block(0, -9, 0), deepFall, 0, false));
		picked.add(new Scenario("room_h3_corner", () -> buriedHut(3), new Goal.Block(2, -9, 2), free, 0, false));
		picked.add(new Scenario("hill_bridge_2", () -> hillBesideTarget(6), new Goal.Block(1, 7, 0), free, 64, false));
		picked.add(new Scenario("hill_bridge_4", () -> hillBesideTarget(6), new Goal.Block(3, 7, 0), free, 64, false));
		picked.add(new Scenario("hill_bridge_6", () -> hillBesideTarget(6), new Goal.Block(5, 7, 0), free, 64, false));
		picked.add(new Scenario("hill12_bridge2", () -> hillBesideTarget(12), new Goal.Block(1, 13, 0), free, 64, false));

		System.out.printf(Locale.ROOT, "%-15s %-17s %-12s %5s %6s %6s %8s %4s %4s%n",
			"scenario", "status", "source", "wait", "p1", "p2", "cost", "brk", "plc");
		for (Scenario s : picked) {
			Run r = run(s);
			SearchResult.SearchStats st = r.result().stats();
			System.out.printf(Locale.ROOT, "%-15s %-17s %-12s %5d %6d %6d %8.1f %4d %4d%n", s.name(), r.status(), r.source(),
				r.rounds(), st.phase1Expanded(), st.phase2Expanded(), r.result().totalCost(), r.result().breakCount(),
				r.result().placeCount());
			assertEquals(SearchResult.Status.REACHED, r.status(), s.name());
			assertTrue(PathValidator.isValid(s.grid().get(), r.result().steps(), s.rules(), SearchConfig.defaults(), s.scaffold()),
				s.name());
			assertTrue(r.rounds() <= LONGEST_WAIT_ROUNDS, s.name() + " 等太久：" + r.rounds());
			Goal.Block goal = (Goal.Block) s.goal();
			int vertical = Math.abs(goal.y() - 1);
			int horizontal = Math.abs(goal.x()) + Math.abs(goal.z());
			assertTrue(r.changes() <= 2 * vertical + horizontal + 4, s.name() + " 挖放太多：" + r.changes());
		}
	}

	/**
	 * 目標埋在地下或被方塊蓋住、非挖不可(實玩的挖礦與撿掉落物)：起點腳下 2、5、8 格深的礦、牆上一格深的凹槽、樹冠底下，
	 * 以及實玩一次預算用完的傾印({@code buried-ore-1283}：礦在腳下兩格外，原本 15,000 個節點用完)。
	 * 挖一格的加價進了估計值，地表不必全部展開一遍：都在預算內找到，交出來的路要通過重查，只挖必要的格子。
	 */
	@Test
	void digsToBuriedTargetsWithinBudget() throws IOException {
		PathRules free = PathRules.FREE;
		List<Scenario> picked = new ArrayList<>();
		for (int depth : new int[]{2, 5, 8}) {
			picked.add(new Scenario("ore_below_" + depth, () -> thickGround(30), new Goal.Beside(0, -depth, 0), free, 64, false));
		}
		picked.add(new Scenario("notch", RouteSearchTest::notchInAWall, new Goal.Near(3, 1, 0, 0), free, 64, false));
		picked.add(new Scenario("under_canopy", () -> canopy(10), new Goal.Near(10, 1, 0, 0), free, 64, false));
		picked.add(new Scenario("near_canopy", () -> canopy(10), new Goal.Near(10, 1, 0, 1), free, 64, false));

		System.out.printf(Locale.ROOT, "%-15s %-17s %5s %6s %8s %4s %4s%n", "scenario", "status", "wait", "fwd", "cost", "brk", "plc");
		for (Scenario s : picked) {
			Run r = run(s);
			System.out.printf(Locale.ROOT, "%-15s %-17s %5d %6d %8.1f %4d %4d%n", s.name(), r.status(), r.rounds(), r.tally().forward(),
				r.result().totalCost(), r.result().breakCount(), r.result().placeCount());
			assertEquals(SearchResult.Status.REACHED, r.status(), s.name());
			assertTrue(PathValidator.isValid(s.grid().get(), r.result().steps(), s.rules(), SearchConfig.defaults(), s.scaffold()),
				s.name());
		}
		// 腳下的礦：正下方一路挖下去，挖的格數就是深度，不墊
		for (int depth : new int[]{2, 5, 8}) {
			Run r = run(picked.get(List.of(2, 5, 8).indexOf(depth)));
			assertEquals(depth, r.result().breakCount(), "ore_below_" + depth);
			assertEquals(0, r.result().placeCount(), "ore_below_" + depth);
		}

		SearchDump.Snapshot dump = SearchDump.fromJson(readDump("buried-ore-1283"));
		RouteSearch search = RouteSearch.start(dump.grid(), dump.startX(), dump.startY(), dump.startZ(), dump.goal(), dump.rules(),
			dump.availableScaffold(), dump.config());
		int rounds = 0;
		while (!search.isDone()) {
			search.step(ROUND);
			rounds++;
		}
		SearchResult r = search.result();
		System.out.printf(Locale.ROOT, "%-15s %-17s %5d %6d %8.1f %4d %4d%n", "buried-ore-1283", r.status(), rounds, search.tally().forward(),
			r.totalCost(), r.breakCount(), r.placeCount());
		assertEquals(SearchResult.Status.REACHED, r.status(), "buried-ore-1283");
		assertTrue(PathValidator.isValid(dump.grid(), r.steps(), dump.rules(), dump.config(), dump.availableScaffold()), "buried-ore-1283");
	}

	/**
	 * 開闊地上的路不必挖：目標附近不挖就走得到一大片地方時，挖掘下界場到處都是 0，不改變估計值。
	 * 繞牆走到門(門在 5、15、30 格外)的路與精確的 Dijkstra 一樣便宜。
	 */
	@Test
	void openGroundRoutesStayTheCheapest() {
		SearchConfig exactCfg = SearchConfig.defaults().withBudget(2_000_000, 2_000_000);
		for (int gateAt : new int[]{5, 15, 30}) {
			Scenario s = new Scenario("wall_gate_" + gateAt, () -> wallWithGate(3, gateAt), new Goal.Beside(7, 1, 0), PathRules.FREE, 64, true);
			Run r = run(s);
			SearchResult exact = Pathfinder.dijkstra(s.grid().get(), 0, 1, 0, s.goal(), s.rules(), s.scaffold(), exactCfg, true);
			System.out.printf(Locale.ROOT, "[open-ground] %s status=%s fwd=%d cost=%.1f exact=%.1f brk=%d plc=%d%n", s.name(), r.status(),
				r.tally().forward(), r.result().totalCost(), exact.totalCost(), r.result().breakCount(), r.result().placeCount());
			assertEquals(SearchResult.Status.REACHED, r.status(), s.name());
			assertEquals(SearchResult.Status.REACHED, exact.status(), s.name());
			assertEquals(exact.totalCost(), r.result().totalCost(), 1e-6, s.name());
		}
	}

	private static String readDump(String name) throws IOException {
		String path = "/blockagent/nav/dumps/" + name + ".search.json.gz";
		try (InputStream in = RouteSearchTest.class.getResourceAsStream(path)) {
			assertNotNull(in, "找不到 " + path);
			return new String(new GZIPInputStream(in).readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	/** 厚地層上一道三格厚、兩格高的石牆，牆面正中挖進去一格深的凹槽(在 x=3)。 */
	private static SyntheticGrid notchInAWall() {
		SyntheticGrid g = thickGround(30);
		g.fill(2, 1, -2, 4, 2, 2, Cell.solid(15.0, true, true));
		g.air(3, 1, 0);
		return g;
	}

	/** 厚地層上一片 5×5、離地一格的樹冠(兩層樹葉)，中心在 x={@code at}：樹冠底下只有一格高，站不進去。 */
	private static SyntheticGrid canopy(int at) {
		SyntheticGrid g = thickGround(30);
		g.fill(at - 2, 2, -2, at + 2, 3, 2, Cell.solid(4.0, true, true));
		return g;
	}

	/**
	 * 先安全靠近：規則准許時，預算用完先走一段不挖放、沒有超過一格的墜落、確認回得來而且更靠近的路，
	 * 走到後從那裡重新找；回程額度整趟共用。找得到完整路線時不先靠近；沒有准許的任務預算用完就停。
	 */
	@Test
	void approachesOnlyWhereItCanReturn() {
		List<Approach> cases = List.of(
			new Approach("plateau_far", () -> plateau(120), -60, 1, 0, new Goal.Block(8, 4, 0)),
			new Approach("house_door_30", () -> longHouse(30), 0, 1, 0, new Goal.Block(7, 1, 0)),
			new Approach("house_door_100", () -> longHouse(100), 0, 1, 0, new Goal.Block(7, 1, 0)),
			new Approach("house_back_100", () -> houseWithBackDoor(100), 0, 1, 0, new Goal.Block(7, 1, 0)),
			new Approach("pit_on_the_way", RouteSearchTest::pitOnTheWay, 0, 1, 0, new Goal.Block(12, -2, 0)),
			new Approach("mine_below", RouteSearchTest::mineBelowStoreroom, 0, -5, 0, new Goal.Block(0, 1, 0)),
			new Approach("ledge_no_way_back", () -> slabLedgeFacingPlateau(false), 0, 2, 0, new Goal.Block(62, 4, 0)),
			new Approach("ledge_stairs", () -> slabLedgeFacingPlateau(true), 0, 2, 0, new Goal.Block(62, 4, 0)));
		PathRules walker = PathRules.FREE.places(false).approach(true);
		System.out.printf(Locale.ROOT, "%-18s %5s %-17s %-16s %5s %-14s %6s %5s %6s %6s%n",
			"scenario", "round", "status", "source", "wait", "stop", "h_left", "steps", "return", "left");
		Map<String, List<Run>> trips = new LinkedHashMap<>();
		for (Approach a : cases) {
			SyntheticGrid g = a.grid().get();
			int x = a.sx(), y = a.sy(), z = a.sz();
			double h0 = Heuristic.estimate(a.goal(), x, y, z, true);
			int returnLeft = SearchConfig.DEFAULT_RETURN_BUDGET;
			List<Run> trip = new ArrayList<>();
			trips.put(a.name(), trip);
			for (int round = 1; round <= 8; round++) {
				Run r = run(g, x, y, z, a.goal(), walker, 0, SearchConfig.defaults().withReturnBudget(returnLeft), ROUND);
				trip.add(r);
				returnLeft -= r.tally().returnTrip();
				List<PathStep> steps = r.result().steps();
				PathStep last = steps.isEmpty() ? null : steps.get(steps.size() - 1);
				double before = Heuristic.estimate(a.goal(), x, y, z, true);
				double after = last == null ? before : Heuristic.estimate(a.goal(), last.toX(), last.toY(), last.toZ(), true);
				System.out.printf(Locale.ROOT, "%-18s %5d %-17s %-16s %5d %-14s %5.0f%% %5d %6d %6d%n", a.name(), round, r.status(),
					r.source(), r.rounds(), last == null ? "-" : last.toX() + "," + last.toY() + "," + last.toZ(), 100.0 * after / h0,
					steps.size(), r.tally().returnTrip(), returnLeft);
				assertTrue(returnLeft >= 0, a.name() + " 回程額度不能超用");
				assertTrue(r.rounds() <= LONGEST_WAIT_ROUNDS, a.name() + " 等太久：" + r.rounds());
				if (r.status() != SearchResult.Status.PARTIAL) break;
				// 靠近的那一段：不挖放、沒有超過一格的墜落、停在更靠近的地方，而且真的走得回這一輪的起點
				assertEquals(RouteSearch.Source.APPROACH, r.source(), a.name());
				assertEquals(0, r.changes(), a.name());
				assertTrue(steps.stream().noneMatch(st -> st.fromY() - st.toY() > 1), a.name() + " 不能有超過一格的墜落");
				assertTrue(after < before, a.name() + " 要更靠近");
				SearchResult back = Pathfinder.find(g, last.toX(), last.toY(), last.toZ(), new Goal.Block(x, y, z),
					walker.walkOnly().approach(false), 0, SearchConfig.defaults().withBudget(200_000, 200_000));
				assertEquals(SearchResult.Status.REACHED, back.status(), a.name() + " 停點要走得回去");
				x = last.toX();
				y = last.toY();
				z = last.toZ();
			}
			Run end = trip.get(trip.size() - 1);
			assertFalse(end.status() == SearchResult.Status.PARTIAL, a.name() + " 不能一直來回走");
		}

		// 繞不完的台地：先走到台地腳下，之後照實回報預算用完，不當成抵達
		List<Run> plateau = trips.get("plateau_far");
		assertEquals(SearchResult.Status.PARTIAL, plateau.get(0).status());
		assertEquals(SearchResult.Status.BUDGET_EXHAUSTED, plateau.get(plateau.size() - 1).status());
		// 找得到完整路線的不先靠近
		assertEquals(SearchResult.Status.REACHED, trips.get("house_door_30").get(0).status());
		// 半磚高台：走下去那一步反過來走不通。沒有回頭路時不走下去；繞得回去的由搜尋確認後才走
		List<Run> stuck = trips.get("ledge_no_way_back");
		assertTrue(stuck.stream().anyMatch(r -> r.tally().returnTrip() > 0), "要找過回程");
		assertTrue(stuck.stream().flatMap(r -> r.result().steps().stream()).noneMatch(st -> st.toY() < 2), "沒有回頭路時不走下高台");
		Run down = trips.get("ledge_stairs").get(0);
		assertTrue(down.tally().returnTrip() > 0, "繞得回去的要靠搜尋確認");
		assertTrue(down.result().steps().stream().anyMatch(st -> st.toY() < 2), "確認回得來就走下高台");

		// 沒有准許先靠近的任務：預算用完就停
		Approach far = cases.get(0);
		Run plain = run(far.grid().get(), far.sx(), far.sy(), far.sz(), far.goal(), PathRules.FREE.places(false), 0,
			SearchConfig.defaults(), ROUND);
		assertEquals(SearchResult.Status.BUDGET_EXHAUSTED, plain.status());
		assertTrue(plain.result().steps().isEmpty());
	}

	/**
	 * 目標在深水湖中央一根石柱的頂上，不挖不放上不去：先安全靠近停在岸上，不停在石柱旁邊的深水裡(深水裡停不住，結案時人泡在水裡)。
	 * 湖有一格淺灘時可以停在淺灘上(腳在水裡、頭在空氣裡、腳下有地板)。
	 */
	@Test
	void approachStopsOnGroundOrShallowsNotDeepWater() {
		PathRules walker = PathRules.FREE.walkOnly().approach(true);
		Goal top = new Goal.Block(12, 5, 0);
		for (boolean shallows : new boolean[]{false, true}) {
			SyntheticGrid g = field();
			for (int x = 4; x <= 20; x++) {
				for (int z = -8; z <= 8; z++) {
					for (int y = -3; y <= 0; y++) g.water(x, y, z);
				}
			}
			if (shallows) {
				for (int z = -8; z <= 8; z++) g.stone(10, -1, z).stone(10, -2, z).stone(10, -3, z);
			}
			g.fill(12, -3, 0, 12, 4, 0, Cell.solid(15.0, true, true));
			Run r = run(g, 0, 1, 0, top, walker, 0, SearchConfig.defaults(), ROUND);
			List<PathStep> steps = r.result().steps();
			assertEquals(SearchResult.Status.PARTIAL, r.status(), "shallows=" + shallows);
			assertEquals(RouteSearch.Source.APPROACH, r.source(), "shallows=" + shallows);
			PathStep last = steps.get(steps.size() - 1);
			String stop = last.toX() + "," + last.toY() + "," + last.toZ();
			System.out.printf(Locale.ROOT, "[approach-water] shallows=%s stop=%s steps=%d%n", shallows, stop, steps.size());
			Cell feet = g.cell(last.toX(), last.toY(), last.toZ());
			if (shallows) {
				assertEquals(10, last.toX(), "淺灘比岸邊靠近石柱，停在淺灘上：" + stop);
			} else {
				assertFalse(feet.isWater(), "沒有淺灘時停在岸上：" + stop);
			}
		}
	}

	/** 回程額度用完之後：只走已經逐步驗證過、反過來走得回去的那幾步。 */
	@Test
	void withoutReturnBudgetOnlyTakesVerifiedSteps() {
		PathRules walker = PathRules.FREE.places(false).approach(true);
		Goal.Block goal = new Goal.Block(62, 4, 0);
		Run verified = run(slabLedgeFacingPlateau(true), 0, 2, 0, goal, walker, 0, SearchConfig.defaults().withReturnBudget(0), ROUND);
		assertEquals(SearchResult.Status.PARTIAL, verified.status());
		assertEquals(0, verified.tally().returnTrip());
		for (PathStep st : verified.result().steps()) {
			assertTrue(st.toY() >= 2, "沒有驗證過回程時不走下高台：" + st);
		}
	}

	/**
	 * 起點在一片鋪了半磚的高台上(站面比地面高一格半)，目標在 60 格外一片三格高、繞不完的台地上：預算內找不到完整路線，
	 * 要靠近就得走下高台。走下去只差一格，但一格半跳不回去：只擋「超過一格的墜落」擋不住，要靠回程檢查。
	 * {@code stairs} 為真時高台邊多一塊墊腳的方塊，走下去之後繞三格就上得來。
	 */
	private static SyntheticGrid slabLedgeFacingPlateau(boolean stairs) {
		SyntheticGrid g = field();
		g.fill(-20, 1, -20, 5, 1, 20, Cell.solid(15.0, true, false));
		for (int x = -20; x <= 5; x++) {
			for (int z = -20; z <= 20; z++) g.bottomSlab(x, 2, z);
		}
		if (stairs) g.set(6, 1, 3, Cell.solid(15.0, true, true));
		g.fill(60, 1, -150, 360, 3, 150, Cell.solid(15.0, true, true));
		return g;
	}

	record Scenario(String name, Supplier<SyntheticGrid> grid, Goal goal, PathRules rules, int scaffold,
							boolean hasPassage, int[] via) {
		Scenario(String name, Supplier<SyntheticGrid> grid, Goal goal, PathRules rules, int scaffold, boolean hasPassage) {
			this(name, grid, goal, rules, scaffold, hasPassage, null);
		}
	}

	private static SyntheticGrid field() {
		return new SyntheticGrid().ground(0, 0);
	}

	/**
	 * 12-19 實玩預算用完的兩趟，地形照存檔補齊(傾印只記到搜尋讀過的格子；存檔裡這一趟之後的挖放撤銷掉)，再記下搜尋讀到的格子：
	 * trip 1263 在 -29,64,22 要到 -29,52,23 一格內，原本 15,000 個節點用完只交出一段游進深水的路，其實走一段再挖 3 格就到；
	 * trip 1276 原本就找得到(挖 6 格)，留著防退步。兩趟都要在預算內找到，交出來的路要通過重查。
	 */
	@Test
	void findsRealTerrainTripsThatRanOutOfBudget() throws IOException {
		for (String trip : new String[]{"1263", "1276"}) {
			SearchDump.Snapshot d = SearchDump.fromJson(readDump("budget-trip-" + trip));
			Run r = run(d.grid(), d.startX(), d.startY(), d.startZ(), d.goal(), d.rules(), d.availableScaffold(), d.config(), ROUND);
			System.out.printf(Locale.ROOT, "[real-terrain] trip=%s status=%s fwd=%d rounds=%d cost=%.1f brk=%d plc=%d%n", trip, r.status(),
				r.tally().forward(), r.rounds(), r.result().totalCost(), r.result().breakCount(), r.result().placeCount());
			assertEquals(SearchResult.Status.REACHED, r.status(), "trip " + trip);
			assertTrue(PathValidator.isValid(d.grid(), r.result().steps(), d.rules(), d.config(), d.availableScaffold()), "trip " + trip);
		}
	}

	/** 平地下面再鋪 {@code depth} 層可挖的地層。 */
	private static SyntheticGrid thickGround(int depth) {
		return new SyntheticGrid().ground(0, -depth);
	}

	/** 兩種材質的地層：最上面三層(含地表)每格挖 {@code topTicks}，再往下每格挖 {@code deepTicks}。 */
	private static SyntheticGrid layered(double topTicks, double deepTicks) {
		SyntheticGrid g = new SyntheticGrid().ground(0, -60);
		g.fill(-70, -59, -70, 70, -3, 70, Cell.solid(deepTicks, true, false));
		g.fill(-70, -2, -70, 70, -1, 70, Cell.solid(topTicks, true, false));
		g.fill(-70, 0, -70, 70, 0, 70, Cell.solid(topTicks, true, true));
		return g;
	}

	/** 地下 10 格一間 5×5、{@code height} 格高的空房間，目標在房間地板上；正上方往下挖會從天花板掉進去。 */
	private static SyntheticGrid buriedHut(int height) {
		SyntheticGrid g = new SyntheticGrid().ground(0, -40);
		g.fill(-2, -9, -2, 2, -10 + height, 2, Cell.AIR_INDOOR);
		return g;
	}

	/** 7 格外一間 3×3 的密室，四面與屋頂都是可挖的石頭。 */
	private static SyntheticGrid sealedHut() {
		SyntheticGrid g = field();
		g.fill(5, 1, -2, 9, 3, 2, Cell.solid(15.0, true, true));
		g.fill(6, 1, -1, 8, 2, 1, Cell.AIR_INDOOR);
		return g;
	}

	/**
	 * 一棟長屋：屋內是 3 格寬、沿 z 軸延伸的走道，牆與屋頂是可挖的天然石頭。起點正對著牆，目標就在牆後。
	 * 唯一的門(一格寬、兩格高的缺口)開在面向起點的那面牆上、沿牆走 {@code doorAt} 格的地方；傳負數就不開門。
	 */
	private static SyntheticGrid longHouse(int doorAt) {
		int half = 190;
		SyntheticGrid g = field();
		g.fill(5, 1, -half, 9, 3, half, Cell.solid(15.0, true, true));
		g.fill(5, 4, -half, 9, 4, half, Cell.solid(15.0, true, true));
		g.fill(6, 1, -half + 1, 8, 3, half - 1, Cell.AIR_INDOOR);
		if (doorAt >= 0) {
			g.set(5, 1, doorAt, Cell.AIR_INDOOR);
			g.set(5, 2, doorAt, Cell.AIR_INDOOR);
		}
		return g;
	}

	/** 門在 100 格外的長屋，但門口那一帶還沒讀到。 */
	private static SyntheticGrid houseWithUnloadedDoor(int doorAt) {
		SyntheticGrid g = longHouse(doorAt);
		for (int x = 3; x <= 6; x++) {
			for (int z = doorAt - 2; z <= doorAt + 2; z++) {
				for (int y = 0; y <= 3; y++) g.unload(x, y, z);
			}
		}
		return g;
	}

	/** 長屋外面再一道平行的高牆，起點在兩道牆之間 7 格寬的巷子裡：正向搜尋也被限制住。 */
	private static SyntheticGrid houseInLane(int doorAt) {
		SyntheticGrid g = longHouse(doorAt);
		g.fill(-3, 1, -190, -3, 4, 190, Cell.solid(15.0, true, true));
		return g;
	}

	/**
	 * 起點正下方 10 格的洞穴，目標在洞穴地板上。洞穴往 +x 接一條一格寬、三格高的礦道，走 {@code tunnel} 格後沿階梯上到地面。
	 * {@code halfWidth} 是洞穴的半邊長。
	 */
	private static SyntheticGrid cave(int halfWidth, int tunnel) {
		SyntheticGrid g = new SyntheticGrid().ground(0, -30);
		g.fill(-halfWidth, -10, -halfWidth, halfWidth, -8, halfWidth, Cell.AIR_INDOOR);
		g.fill(halfWidth + 1, -10, 0, halfWidth + tunnel, -8, 0, Cell.AIR_INDOOR);
		for (int i = 1; i <= 10; i++) {
			g.fill(halfWidth + tunnel + i, -10 + i, 0, halfWidth + tunnel + i, -8 + i, 0, Cell.AIR_INDOOR);
		}
		return g;
	}

	/** 兩層各高兩格的台階地形，目標在第二層上：每上一層要墊一格，共要兩格材料。 */
	private static SyntheticGrid twoTerraces() {
		SyntheticGrid g = field();
		g.fill(5, 1, -60, 80, 2, 60, Cell.solid(15.0, true, true));
		g.fill(10, 3, -60, 80, 4, 60, Cell.solid(15.0, true, true));
		return g;
	}

	/** 3 格高的台地：x ≥ 6 的整片地面墊高 3 格，邊緣是直壁，沒有坡道。{@code halfWidth} 是台地沿 z 軸的半寬。 */
	private static SyntheticGrid plateau(int halfWidth) {
		SyntheticGrid g = field();
		g.fill(6, 1, -halfWidth, 6 + 2 * halfWidth, 3, halfWidth, Cell.solid(15.0, true, false));
		g.fill(6, 3, -halfWidth, 6 + 2 * halfWidth, 3, halfWidth, Cell.solid(15.0, true, true));
		return g;
	}

	private static Map<String, Scenario> scenarios() {
		Map<String, Scenario> m = new LinkedHashMap<>();
		PathRules free = PathRules.FREE;
		add(m, new Scenario("pillar_5", RouteSearchTest::field, new Goal.Block(3, 6, 0), free, 64, false));
		add(m, new Scenario("pillar_10", RouteSearchTest::field, new Goal.Block(0, 11, 0), free, 64, false));
		add(m, new Scenario("sealed_hut", RouteSearchTest::sealedHut, new Goal.Block(7, 1, 0), free, 0, false));
		add(m, new Scenario("dig_down_5", () -> thickGround(30), new Goal.Block(0, -4, 0), free, 0, false));
		add(m, new Scenario("dig_down_10", () -> thickGround(30), new Goal.Block(0, -9, 0), free, 0, false));
		for (int d : new int[]{30, 50, 100, 150}) {
			add(m, new Scenario("house_door_" + d, () -> longHouse(d), new Goal.Block(7, 1, 0), free, 0, true, new int[]{5, 1, d}));
		}
		add(m, new Scenario("house_unloaded", () -> houseWithUnloadedDoor(100), new Goal.Block(7, 1, 0), free, 0, true));
		add(m, new Scenario("house_in_lane", () -> houseInLane(100), new Goal.Block(7, 1, 0), free, 0, true, new int[]{5, 1, 100}));
		add(m, new Scenario("cave_small", () -> cave(2, 100), new Goal.Block(0, -10, 0), free, 0, true, new int[]{50, -10, 0}));
		add(m, new Scenario("cave_large", () -> cave(40, 100), new Goal.Block(0, -10, 0), free, 0, true, new int[]{50, -10, 0}));
		add(m, new Scenario("wall3_gate_100", () -> wallWithGate(3, 100), new Goal.Block(7, 1, 0), free, 0, true, new int[]{5, 1, 100}));
		add(m, new Scenario("terraces_mat_1", RouteSearchTest::twoTerraces, new Goal.Block(12, 5, 0), free, 1, false));
		add(m, new Scenario("terraces_mat_2", RouteSearchTest::twoTerraces, new Goal.Block(12, 5, 0), free, 2, false));
		add(m, new Scenario("house_sealed", () -> longHouse(-1), new Goal.Block(7, 1, 0), free, 0, false));
		add(m, new Scenario("plateau_small", () -> plateau(4), new Goal.Block(8, 4, 0), free, 64, false));
		add(m, new Scenario("plateau_large", () -> plateau(120), new Goal.Block(8, 4, 0), free, 64, false));
		return m;
	}

	private static void add(Map<String, Scenario> m, Scenario s) {
		m.put(s.name(), s);
	}

	/**
	 * 起點旁一座現成的天然階梯，頂端站位高 {@code top} 格、緊鄰 x=0 這一排。目標懸在階梯頂往外幾格的地方：
	 * 繞去爬階梯再搭橋，比原地墊高便宜。垂直距離照施工算時會高估的反例。
	 */
	private static SyntheticGrid hillBesideTarget(int top) {
		SyntheticGrid g = field();
		for (int i = 1; i <= top; i++) {
			g.fill(-1 - top + i, 1, -1, -1, i, 1, Cell.solid(15.0, true, true));
		}
		return g;
	}

	private record Approach(String name, Supplier<SyntheticGrid> grid, int sx, int sy, int sz, Goal.Block goal) {
	}

	/** 長屋唯一的門開在背對起點的那面牆上。 */
	private static SyntheticGrid houseWithBackDoor(int doorAt) {
		SyntheticGrid g = longHouse(-1);
		g.set(9, 1, doorAt, Cell.AIR_INDOOR);
		g.set(9, 2, doorAt, Cell.AIR_INDOOR);
		return g;
	}

	/** 目標在地下的密室裡，直線上有一個三格深、跳下去就爬不出來的坑，坑底比地面更靠近目標。 */
	private static SyntheticGrid pitOnTheWay() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -8);
		g.fill(7, -2, -1, 9, 0, 1, Cell.AIR);
		g.set(12, -2, 0, Cell.AIR_INDOOR);
		g.set(12, -1, 0, Cell.AIR_INDOOR);
		return g;
	}

	/**
	 * 起點在礦道裡，儲藏室就在正上方 6 格的地面上、門朝 +x。礦道往 +x 走 60 格後沿階梯上到地面。
	 * 完整路線要先背對目標走。
	 */
	private static SyntheticGrid mineBelowStoreroom() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -30);
		g.fill(-3, 1, -3, 3, 4, 3, Cell.solid(15.0, true, true));
		g.fill(-2, 1, -2, 2, 3, 2, Cell.AIR_INDOOR);
		g.set(3, 1, 0, Cell.AIR_INDOOR);
		g.set(3, 2, 0, Cell.AIR_INDOOR);
		g.fill(0, -5, 0, 60, -3, 0, Cell.AIR_INDOOR);
		for (int i = 1; i <= 6; i++) {
			g.fill(60 + i, -5 + i, 0, 60 + i, -3 + i, 0, Cell.AIR_INDOOR);
		}
		return g;
	}

	/** 一道很長的天然材質圍牆，高 {@code height} 格，缺口(門)開在沿牆 {@code gateAt} 格的地方。目標就在牆後。 */
	private static SyntheticGrid wallWithGate(int height, int gateAt) {
		SyntheticGrid g = field();
		g.fill(5, 1, -190, 5, height, 190, Cell.solid(15.0, true, true));
		for (int y = 1; y <= height; y++) g.set(5, y, gateAt, Cell.AIR);
		return g;
	}

	/** 四面三格高圍牆圍起來的院子(x 5–45、z -60–60)，唯一的門在北牆、過了轉角才看得到。 */
	private static SyntheticGrid compoundWithSideGate() {
		SyntheticGrid g = field();
		Cell wall = Cell.solid(15.0, true, true);
		g.fill(5, 1, -60, 5, 3, 60, wall);
		g.fill(45, 1, -60, 45, 3, 60, wall);
		g.fill(5, 1, -60, 45, 3, -60, wall);
		g.fill(5, 1, 60, 45, 3, 60, wall);
		for (int y = 1; y <= 3; y++) g.set(30, y, 60, Cell.AIR);
		return g;
	}

	/** 門在 100 格外的三格圍牆，門口那一帶還沒讀到。 */
	private static SyntheticGrid wallWithUnloadedGate() {
		SyntheticGrid g = wallWithGate(3, 100);
		for (int x = 3; x <= 7; x++) {
			for (int z = 97; z <= 103; z++) {
				for (int y = 0; y <= 4; y++) g.unload(x, y, z);
			}
		}
		return g;
	}

	/** 平地上零星的五格高樹幹(約 6%)：到處都是障礙物，但沒有一個擋路。 */
	private static SyntheticGrid forest() {
		SyntheticGrid g = field();
		java.util.Random rnd = new java.util.Random(7);
		for (int x = -40; x <= 100; x++) {
			for (int z = -60; z <= 60; z++) {
				if (rnd.nextInt(100) >= 6) continue;
				if (Math.abs(x) <= 1 && Math.abs(z) <= 1) continue;
				if (Math.abs(x - 60) <= 1 && Math.abs(z - 20) <= 1) continue;
				g.fill(x, 1, z, x, 5, z, Cell.solid(40.0, true, true));
			}
		}
		return g;
	}

	/** 一道和去路平行的長牆，緊貼著起點到目標的直線，但不擋路。 */
	private static SyntheticGrid wallBesideTheWay() {
		SyntheticGrid g = field();
		g.fill(-190, 1, 2, 190, 3, 2, Cell.solid(15.0, true, true));
		return g;
	}

	/**
	 * 隨機迷宮：{@code cells}×{@code cells} 個房格，走道一格寬、牆三格高，起點在 (0,1,0) 那一格。
	 * 每個站位都貼著牆，到處都是岔路與死巷。
	 */
	private static SyntheticGrid maze(int cells, long seed) {
		SyntheticGrid g = field();
		int size = 2 * cells - 1;
		g.fill(-1, 1, -1, size, 3, size, Cell.solid(15.0, true, true));
		java.util.Random rnd = new java.util.Random(seed);
		boolean[][] seen = new boolean[cells][cells];
		java.util.ArrayDeque<int[]> stack = new java.util.ArrayDeque<>();
		stack.push(new int[]{0, 0});
		seen[0][0] = true;
		carve(g, 0, 0);
		int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		while (!stack.isEmpty()) {
			int[] cur = stack.peek();
			List<int[]> options = new ArrayList<>();
			for (int[] d : dirs) {
				int nx = cur[0] + d[0], nz = cur[1] + d[1];
				if (nx >= 0 && nz >= 0 && nx < cells && nz < cells && !seen[nx][nz]) options.add(d);
			}
			if (options.isEmpty()) {
				stack.pop();
				continue;
			}
			int[] d = options.get(rnd.nextInt(options.size()));
			carve(g, 2 * cur[0] + d[0], 2 * cur[1] + d[1]);
			carve(g, 2 * (cur[0] + d[0]), 2 * (cur[1] + d[1]));
			seen[cur[0] + d[0]][cur[1] + d[1]] = true;
			stack.push(new int[]{cur[0] + d[0], cur[1] + d[1]});
		}
		// 多打通一些牆，讓迷宮有不只一條路
		for (int i = 0; i < cells * 3; i++) {
			int x = 1 + 2 * rnd.nextInt(cells - 1), z = 2 * rnd.nextInt(cells);
			carve(g, x, z);
		}
		return g;
	}

	private static void carve(SyntheticGrid g, int x, int z) {
		for (int y = 1; y <= 3; y++) g.set(x, y, z, Cell.AIR);
	}

	/** 兩格高、{@code thick} 格厚的長牆，門在沿牆 {@code gateAt} 格外(負數表示沒有門)。 */
	private static SyntheticGrid thickWall(int thick, int gateAt) {
		SyntheticGrid g = field();
		g.fill(5, 1, -190, 4 + thick, 2, 190, Cell.solid(15.0, true, true));
		if (gateAt >= 0) g.fill(5, 1, gateAt, 4 + thick, 2, gateAt, Cell.AIR);
		return g;
	}

	/** 兩格高的台地：x ≥ 5 整片墊高，上去之後一路都在高處。 */
	private static SyntheticGrid lowPlateau() {
		SyntheticGrid g = field();
		g.fill(5, 1, -190, 200, 2, 190, Cell.solid(15.0, true, true));
		return g;
	}

	/**
	 * 兩格高的圍牆，門在沿牆 {@code gateAt} 格外；但 z ≥ 20 整片是高兩格的台階，去門口一定要墊腳上台階。
	 * 圍牆在台階上一樣比地面高兩格，門開在台階那一層。
	 */
	private static SyntheticGrid terraceOnTheWayToTheGate(int gateAt) {
		SyntheticGrid g = field();
		g.fill(-190, 1, 20, 190, 2, 190, Cell.solid(15.0, true, true));
		g.fill(5, 1, -190, 5, 2, 19, Cell.solid(15.0, true, true));
		g.fill(5, 3, 20, 5, 4, 190, Cell.solid(15.0, true, true));
		g.fill(5, 3, gateAt, 5, 4, gateAt, Cell.AIR);
		return g;
	}

	/**
	 * x ≥ 60 還沒載入，目標在更遠的東南方。起點北側貼著一道東西向的長牆，南側是一道一格高的矮坎。
	 * 照成本算，該先跨過矮坎往東南斜走，到邊界時離目標最近；沿著牆往東也到得了邊界，但那裡離目標遠得多。
	 */
	private static SyntheticGrid twoWaysToTheBoundary() {
		SyntheticGrid g = field();
		g.fill(-190, 1, 1, 58, 3, 1, Cell.solid(15.0, true, true));
		g.fill(-190, 1, -1, 58, 1, -1, Cell.solid(15.0, true, true));
		for (int x = 60; x <= 61; x++) {
			for (int z = -200; z <= 200; z++) {
				for (int y = -1; y <= 5; y++) g.unload(x, y, z);
			}
		}
		for (int y = -1; y <= 5; y++) g.unload(160, y, -150);
		return g;
	}

	/** {@code height} 格高、{@code thick} 格厚的城牆，門在沿牆 {@code gateAt} 格外，兩邊開闊。 */
	private static SyntheticGrid castleWall(int height, int thick, int gateAt) {
		SyntheticGrid g = field();
		g.fill(5, 1, -190, 4 + thick, height, 190, Cell.solid(15.0, true, true));
		g.fill(5, 1, gateAt, 4 + thick, 2, gateAt, Cell.AIR);
		return g;
	}

	/** 兩格高的圍牆，沿牆每三格前後錯開一格(鋸齒狀)，門在 {@code gateAt} 格外。 */
	private static SyntheticGrid zigzagWall(int gateAt) {
		SyntheticGrid g = field();
		for (int z = -190; z <= 190; z++) {
			int x = 5 + (Math.floorDiv(z, 3) & 1);
			g.fill(x, 1, z, x, 2, z, Cell.solid(15.0, true, true));
			if (Math.floorMod(z, 3) == 0) g.fill(5, 1, z, 6, 2, z, Cell.solid(15.0, true, true));
		}
		g.fill(5, 1, gateAt, 6, 2, gateAt, Cell.AIR);
		return g;
	}

	/** 兩格高的圍牆沒有門，但 {@code stairsAt} 格外兩側各有一塊一格高的墊腳石，跳兩下就能翻過去。 */
	private static SyntheticGrid wallWithSteppingStones(int stairsAt) {
		SyntheticGrid g = thickWall(1, -1);
		g.set(4, 1, stairsAt, Cell.solid(15.0, true, true));
		g.set(6, 1, stairsAt, Cell.solid(15.0, true, true));
		return g;
	}

	/** 兩格高的圍牆橫在去遠處目標的半路上(x=50)，門在沿牆 {@code gateAt} 格外(負數表示沒有門)。 */
	private static SyntheticGrid wallHalfway(int gateAt) {
		SyntheticGrid g = field();
		g.fill(50, 1, -190, 50, 2, 190, Cell.solid(15.0, true, true));
		if (gateAt >= 0) g.fill(50, 1, gateAt, 50, 2, gateAt, Cell.AIR);
		return g;
	}

	/** 兩格高的山坡(x ≥ 5 整片墊高)。{@code stairsAt} 格外的坡腳有一塊一格高的天然台階，負數表示沒有。 */
	private static SyntheticGrid slopeWithNaturalStairs(int stairsAt) {
		SyntheticGrid g = lowPlateau();
		if (stairsAt >= 0) g.set(4, 1, stairsAt, Cell.solid(15.0, true, true));
		return g;
	}

	/** 三層梯田，每層高兩格、深十格，沒有天然台階。 */
	private static SyntheticGrid threeTerraces() {
		SyntheticGrid g = field();
		g.fill(5, 1, -190, 200, 2, 190, Cell.solid(15.0, true, true));
		g.fill(15, 3, -190, 200, 4, 190, Cell.solid(15.0, true, true));
		g.fill(25, 5, -190, 200, 6, 190, Cell.solid(15.0, true, true));
		return g;
	}

	/** 兩格高、二十格寬的小丘橫在路上，南北各延伸 {@code halfLength} 格，目標在小丘後面的平地。 */
	private static SyntheticGrid hillInTheWay(int halfLength) {
		SyntheticGrid g = field();
		g.fill(5, 1, -halfLength, 24, 2, halfLength, Cell.solid(15.0, true, true));
		return g;
	}

	private record Pair(String name, Supplier<SyntheticGrid> grid, Goal.Block goal, int places) {
	}}
