package blockagent.core.nav;

import blockagent.core.world.DoorwayPolicy;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 合成地形測試：涵蓋尋路器的 6 組反例、三類動作、材料狀態、
 * 決定性分次推進、傾印重播、目標端預檢、規則零違反與 Dijkstra 精確對照。
 */
class PathfinderTest {
	private static final Set<MoveKind> WALK_AND_DOOR_DRIVERS = EnumSet.of(
		MoveKind.WALK, MoveKind.DIAGONAL, MoveKind.STEP_UP, MoveKind.STEP_DOWN, MoveKind.FALL,
		MoveKind.SWIM, MoveKind.EXIT_WATER, MoveKind.CLIMB_UP, MoveKind.CLIMB_DOWN,
		MoveKind.PASS_DOOR, MoveKind.PASS_IRON_DOOR);

	// ---- 反例 1 & 2：有繞路時保牆；封死走廊後有驅動就挖牆、無驅動回報缺驅動且不執行 ----

	@Test
	void prefersDetourOverWallEvenWhenBreakingAllowedWithAndWithoutDigDriver() {
		// 起點 (0,1,0)，終點 (4,1,0)，中間 x=2 是可破壞的天然 2 格高牆(z=-1..10)，z=-2 有敞開走廊繞過去
		SyntheticGrid g = new SyntheticGrid().floor(-2, -6, 8, 12, 0);
		g.fill(2, 1, -1, 2, 2, 10, Cell.solid(10.0, true, true));

		Goal goal = new Goal.Block(4, 1, 0);
		SearchConfig withDig = SearchConfig.defaults();
		SearchConfig withoutDig = SearchConfig.defaults().withDrivers(WALK_AND_DOOR_DRIVERS);

		SearchResult r1 = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE, 16, withDig);
		SearchResult r2 = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE, 16, withoutDig);

		assertEquals(SearchResult.Status.REACHED, r1.status());
		assertEquals(0, r1.breakCount(), "有繞路時牆應保持完整");
		assertEquals(0, r1.placeCount());

		assertEquals(SearchResult.Status.REACHED, r2.status());
		assertEquals(0, r2.breakCount());
	}

	@Test
	void sealedCorridorDigsInPhase2OrReportsMissingDriverWithoutExecuting() {
		// 封閉房間：只有挖穿 x=2 的 2 格高牆才到得了 (4,1,0)
		SyntheticGrid g = new SyntheticGrid().floor(-2, -3, 6, 3, 0);
		// 四周基岩封頂與外牆
		g.fill(-2, 1, -3, 6, 3, -3, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		g.fill(-2, 1, 3, 6, 3, 3, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		g.fill(-2, 1, -3, -2, 3, 3, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		g.fill(6, 1, -3, 6, 3, 3, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		g.fill(-2, 3, -3, 6, 3, 3, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		// 中間 x=2 是 2 格高天然可挖石牆
		g.fill(2, 1, -2, 2, 2, 2, Cell.solid(15.0, true, false));

		Goal goal = new Goal.Block(4, 1, 0);
		SearchResult withDig = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE, 16, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, withDig.status());
		assertEquals(2, withDig.breakCount(), "應挖開 2 格高的牆");
		assertTrue(PathValidator.isValid(g, withDig.steps(), PathRules.FREE, SearchConfig.defaults(), 16));

		// 沒有挖掘驅動：只在診斷搜尋放寬驅動，回報 MISSING_DRIVER 且不產出可執行步驟
		SearchConfig noDig = SearchConfig.defaults().withDrivers(WALK_AND_DOOR_DRIVERS);
		SearchResult withoutDig = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE, 16, noDig);
		assertEquals(SearchResult.Status.MISSING_DRIVER, withoutDig.status());
		assertTrue(withoutDig.steps().isEmpty(), "診斷路線不得交給執行器");
		assertTrue(withoutDig.missingDrivers().contains(MoveKind.DIG_HORIZONTAL),
			"應指明缺少挖掘驅動：" + withoutDig.missingDrivers());
	}

	// ---- 反例 3：三格橋採用前重查(原始支撐存在通過，支撐被拆時失敗重算) ----

	@Test
	void threeBlockBridgePreAdoptionValidationDependsOnAnchorSupport() {
		SyntheticGrid g = new SyntheticGrid();
		// 起點平台 x=0、終點平台 x=4，中間 x=1..3 為 3 格虛空
		g.stone(0, 0, 0);
		g.stone(4, 0, 0);

		SearchConfig cfg = SearchConfig.defaults();
		SearchResult res = Pathfinder.find(g, 0, 1, 0, new Goal.Block(4, 1, 0), PathRules.FREE, 5, cfg);
		assertEquals(SearchResult.Status.REACHED, res.status());
		assertEquals(2, res.phase());
		assertEquals(3, res.placeCount(), "三格虛空應搭三格橋");
		assertTrue(PathValidator.isValid(g, res.steps(), PathRules.FREE, cfg, 5),
			"原始支撐仍在時，後一步靠前一步放的方塊支撐應通過採用前重查");

		// 算路途中原始支撐 (0,0,0) 被拆掉 -> 採用前重查必須失敗
		g.air(0, 0, 0);
		assertEquals(0, PathValidator.firstInvalidStep(g, res.steps(), PathRules.FREE, cfg, 5),
			"原始支撐被拆掉時應在第 0 步重查失敗");
	}

	// ---- 反例 4：U 型圍牆(預算夠繞出；預算不夠報耗盡且不走死角；未載入分段載入/持續未載入/折返) ----

	@Test
	void uWallBudgetEnoughVsExhaustedAndUnloadedSegmentTracking() {
		SyntheticGrid g = new SyntheticGrid().floor(-15, -10, 15, 10, 0);
		// U 型牆(3 格高)包住起點 (0,1,0)，目標在東邊 (10,1,0)，出口背對目標在西邊 x=-8
		g.fill(3, 1, -4, 3, 3, 4, Cell.solid(15.0, true, true));     // 東牆
		g.fill(-7, 1, -4, 3, 3, -4, Cell.solid(15.0, true, true));   // 北牆
		g.fill(-7, 1, 4, 3, 3, 4, Cell.solid(15.0, true, true));     // 南牆

		PathRules walkOnly = PathRules.FREE.walkOnly();
		Goal goal = new Goal.Block(10, 1, 0);

		SearchResult enough = Pathfinder.find(g, 0, 1, 0, goal, walkOnly, 0, SearchConfig.defaults().withBudget(5000, 500));
		assertEquals(SearchResult.Status.REACHED, enough.status());
		assertEquals(0, enough.breakCount());

		SearchResult tiny = Pathfinder.find(g, 0, 1, 0, goal, walkOnly, 0, SearchConfig.defaults().withBudget(40, 40));
		assertEquals(SearchResult.Status.BUDGET_EXHAUSTED, tiny.status());
		assertTrue(tiny.steps().isEmpty(), "已載入地形預算用完應回報預算耗盡，不得往死角走部分路徑");

		// 預算不足即使開啟允許挖放，也不得因此去挖牆
		SearchResult tinyFree = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE, 10, SearchConfig.defaults().withBudget(40, 40));
		assertEquals(SearchResult.Status.BUDGET_EXHAUSTED, tinyFree.status());
		assertEquals(0, tinyFree.breakCount());

		// 未載入邊界版本：x <= -5 尚未載入
		for (int z = -10; z <= 10; z++) g.unloadColumn(-5, z, -1, 4);
		SearchResult partial = Pathfinder.find(g, 0, 1, 0, goal, walkOnly, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.PARTIAL, partial.status(), "未載入邊界應走部分路徑");
		assertEquals(0, partial.breakCount());
		PathStep last = partial.steps().get(partial.steps().size() - 1);

		// 已到段尾後又選中同一個終點，沒有新地形與進展時要停止。
		SegmentTracker tracker = new SegmentTracker();
		boolean fresh = tracker.recordChunk(last.toX() >> 4, last.toZ() >> 4);
		assertTrue(fresh);
		assertTrue(tracker.acceptSegment(last.toX(), last.toY(), last.toZ(), goal.distance(last.toX(), last.toY(), last.toZ()), fresh));
		// 未載入新區塊、同一個分段終點重訪 -> 應停止
		assertFalse(tracker.acceptSegment(last.toX(), last.toY(), last.toZ(), goal.distance(last.toX(), last.toY(), last.toZ()), tracker.recordChunk(last.toX() >> 4, last.toZ() >> 4)));

		// 模擬邊界載入後重搜 -> 成功抵達
		for (int z = -10; z <= 10; z++) {
			g.stone(-5, 0, z);
			g.air(-5, 1, z);
			g.air(-5, 2, z);
		}
		SearchResult afterLoad = Pathfinder.find(g, last.toX(), last.toY(), last.toZ(), goal, walkOnly, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, afterLoad.status());
	}

	@Test
	void repeatedEndpointNeedsNewTerrainOrProgressBeyondHalfABlock() {
		SegmentTracker tracker = new SegmentTracker();
		// 固定終點，分開改變呼叫端回報的地形與距離。0.5 是追蹤器現有的嚴格改善邊界。
		assertTrue(tracker.acceptSegment(4, 1, 0, 8, false));
		assertFalse(tracker.acceptSegment(4, 1, 0, 7.5, false));
		assertTrue(tracker.acceptSegment(4, 1, 0, 7, false));
		assertFalse(tracker.acceptSegment(4, 1, 0, 7, false));
		assertTrue(tracker.acceptSegment(4, 1, 0, 7, true));
	}

	@Test
	void returningToAnEarlierEndpointDoesNotUndoTheBestProgress() {
		SegmentTracker tracker = new SegmentTracker();
		// A → B → A → B，後兩次都沒有比第一次到 B 更近。換趟後同一個 B 才是新終點。
		assertTrue(tracker.acceptSegment(1, 1, 0, 9, tracker.recordChunk(0, 0)));
		assertTrue(tracker.acceptSegment(2, 1, 0, 8, tracker.recordChunk(0, 0)));
		assertFalse(tracker.acceptSegment(1, 1, 0, 9, tracker.recordChunk(0, 0)));
		assertFalse(tracker.acceptSegment(2, 1, 0, 8, tracker.recordChunk(0, 0)));
		tracker.reset();
		assertTrue(tracker.recordChunk(0, 0));
		assertTrue(tracker.acceptSegment(2, 1, 0, 8, false));
	}

	// ---- 反例 5：材料感知與 Pareto 候選取捨 ----

	@Test
	void materialAwareAvoidsThreeBlockBridgeWhenOnlyTwoBlocksAndPreservesSlowerRouteWithMoreMaterial() {
		// 情境 A：只有 2 塊材料，直走需搭 3 格橋，旁邊有繞路 -> 放第一塊前就選繞路
		SyntheticGrid g1 = new SyntheticGrid();
		g1.stone(0, 0, 0);
		g1.stone(4, 0, 0);
		// 旁邊繞路 z=1..2，全部有地板(但路比較長)
		for (int z = 0; z <= 3; z++) {
			g1.stone(0, 0, z);
			g1.stone(4, 0, z);
		}
		for (int x = 0; x <= 4; x++) g1.stone(x, 0, 3);

		SearchResult r1 = Pathfinder.find(g1, 0, 1, 0, new Goal.Block(4, 1, 0), PathRules.FREE, 2, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, r1.status());
		assertEquals(0, r1.placeCount(), "只有兩塊料過不了三格橋，應直接走繞路一塊都不放");

		// 情境 B：兩條路在 (3,1,0) 會合後都必須再搭 3 格橋(x=4,5,6)才能到 (7,1,0)。
		// 快路：從 (0,1,0) 補 1 格缺口(x=1,2)直達 (3,1,0)，耗 1 塊料(剩 2 塊，過不了後段 3 格橋)；
		// 慢路：繞 10 格遠路到 (3,1,0)，耗 0 塊料(剩 3 塊，過得了後段 3 格橋)。
		SyntheticGrid g2 = new SyntheticGrid();
		g2.stone(0, 0, 0);
		// 快路：x=1 缺一格(耗 1 料可過)，x=2,3 有地
		g2.stone(2, 0, 0);
		g2.stone(3, 0, 0);
		// 慢路：z=1..6 的 U 型實地繞路(完全不耗料)接到 (3,0,0)
		for (int z = 0; z <= 6; z++) {
			g2.stone(0, 0, z);
			g2.stone(3, 0, z);
		}
		for (int x = 0; x <= 3; x++) g2.stone(x, 0, 6);
		// 會合點 (3,1,0) 往東三格虛空 x=4,5,6，終點 (7,1,0)
		g2.stone(7, 0, 0);

		PathRules cheap = PathRules.FREE.cheapScaffold(true);
		SearchResult r2 = Pathfinder.find(g2, 0, 1, 0, new Goal.Block(7, 1, 0), cheap, 3, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, r2.status(), "慢路剩餘材料夠過三格橋，不得被快路淘汰");
		assertEquals(3, r2.placeCount(), "總共只應在後段三格橋放 3 塊料");
		assertTrue(r2.stats().maxFrontierPerCell() >= 2, "會合點應保留多個材料候選");

		// 只有 2 塊料時完全過不了三格橋 -> 應明確回報 MISSING_MATERIALS
		SearchResult rMissing = Pathfinder.find(g2, 0, 1, 0, new Goal.Block(7, 1, 0), cheap, 2, SearchConfig.defaults());
		assertEquals(SearchResult.Status.MISSING_MATERIALS, rMissing.status());

		// 若材料候選上限設為 1 造成截斷且因此找不到路 -> 降級成 BUDGET_EXHAUSTED 而非 NO_PATH
		SearchResult truncated = Pathfinder.find(g2, 0, 1, 0, new Goal.Block(7, 1, 0), cheap, 3,
			SearchConfig.defaults().withMaxCandidates(1));
		if (truncated.stats().frontierTruncated() && !truncated.isReached()) {
			assertEquals(SearchResult.Status.BUDGET_EXHAUSTED, truncated.status());
		}
	}

	// ---- 反例 6：分次推進決定性、遠處改方塊不失效、路徑下拆地板立即失效 ----

	@Test
	void incrementalStepDeterminismAndLocalVsDistantMutationValidation() {
		SyntheticGrid g = new SyntheticGrid().floor(0, 0, 12, 4, 0);
		g.fill(6, 1, 0, 6, 2, 2, Cell.solid(15.0, true, true));

		Goal goal = new Goal.Block(11, 1, 0);
		SearchConfig cfg = SearchConfig.defaults().withGoalVersion(42L);
		SearchResult full = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE.walkOnly(), 0, cfg);

		Pathfinder.Session session = Pathfinder.start(g, 0, 1, 0, goal, PathRules.FREE.walkOnly(), 0, cfg);
		SearchResult stepped = null;
		int ticks = 0;
		while (stepped == null) {
			stepped = session.step(3);
			ticks++;
		}
		assertTrue(ticks > 1);
		assertEquals(full.status(), stepped.status());
		assertEquals(full.steps(), stepped.steps());
		assertEquals(full.totalCost(), stepped.totalCost(), 1e-9);
		assertEquals(full.stats().expandedNodes(), stepped.stats().expandedNodes());
		assertEquals(42L, stepped.stats().goalVersion());

		// 遠處改一格：路徑重查仍合法
		g.stone(12, 1, 4);
		assertTrue(PathValidator.isValid(g, full.steps(), PathRules.FREE.walkOnly(), cfg, 0));

		// 拆掉路徑正下方的地板：重查必須失效
		PathStep mid = full.steps().get(full.steps().size() / 2);
		g.air(mid.toX(), mid.toY() - 1, mid.toZ());
		assertFalse(PathValidator.isValid(g, full.steps(), PathRules.FREE.walkOnly(), cfg, 0));
	}

	// ---- 全部動作規則(水、梯、門、鐵門、斜走不擠縫、局部修整、下挖、墊高) ----

	@Test
	void coversAllMovementTypesAndIronDoorSwitchContract() {
		// 1. 斜走寬敞可走，放柵欄縮窄轉角則改繞路不擠縫
		SyntheticGrid diag = new SyntheticGrid().floor(0, 0, 3, 3, 0);
		SearchResult wide = Pathfinder.find(diag, 0, 1, 0, new Goal.Block(1, 1, 1), PathRules.FREE.walkOnly(), 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, wide.status());
		assertEquals(MoveKind.DIAGONAL, wide.steps().get(0).kind());

		diag.fence(1, 1, 0);
		SearchResult narrow = Pathfinder.find(diag, 0, 1, 0, new Goal.Block(1, 1, 1), PathRules.FREE.walkOnly(), 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, narrow.status());
		assertTrue(narrow.steps().stream().noneMatch(s -> s.kind() == MoveKind.DIAGONAL), "轉角有柵欄時不得斜走擠縫");

		// 2. 鐵門(封閉房間)：無開關不通且不挖；有開關可通過
		SyntheticGrid iron = new SyntheticGrid().floor(0, -1, 5, 1, 0);
		iron.fill(2, 1, -2, 2, 3, 2, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		iron.fill(5, 1, -2, 5, 3, 2, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		iron.fill(2, 1, -2, 5, 3, -2, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		iron.fill(2, 1, 2, 5, 3, 2, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		iron.fill(2, 3, -2, 5, 3, 2, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		iron.fill(2, 0, -2, 5, 0, 2, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		iron.ironDoor(2, 1, 0, DoorwayPolicy.Dir.EAST, false);
		SearchResult locked = Pathfinder.find(iron, 0, 1, 0, new Goal.Block(4, 1, 0), PathRules.FREE, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.NO_PATH, locked.status());
		assertEquals(0, locked.breakCount());

		iron.ironSwitch(1, 1, 0, 2, 1, 0);
		SearchResult unlocked = Pathfinder.find(iron, 0, 1, 0, new Goal.Block(4, 1, 0), PathRules.FREE, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, unlocked.status());
		assertTrue(unlocked.steps().stream().anyMatch(s -> s.kind() == MoveKind.PASS_IRON_DOOR));

		// 3. 游泳 + 上岸
		SyntheticGrid water = new SyntheticGrid().floor(0, 0, 5, 0, 0);
		water.water(1, 1, 0).water(2, 1, 0).water(3, 1, 0);
		water.stone(4, 1, 0).stone(5, 1, 0);
		SearchResult swimRes = Pathfinder.find(water, 0, 1, 0, new Goal.Block(5, 2, 0), PathRules.FREE.walkOnly(), 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, swimRes.status());
		assertTrue(swimRes.steps().stream().anyMatch(s -> s.kind() == MoveKind.SWIM));
		assertTrue(swimRes.steps().stream().anyMatch(s -> s.kind() == MoveKind.EXIT_WATER));

		// 4. 梯子攀爬
		SyntheticGrid ladder = new SyntheticGrid().floor(0, 0, 3, 0, 0);
		ladder.ladder(1, 1, 0).ladder(1, 2, 0).ladder(1, 3, 0);
		ladder.stone(2, 3, 0);
		SearchResult climbRes = Pathfinder.find(ladder, 0, 1, 0, new Goal.Block(2, 4, 0), PathRules.FREE.walkOnly(), 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, climbRes.status());
		assertTrue(climbRes.steps().stream().anyMatch(s -> s.kind() == MoveKind.CLIMB_UP));

		// 5. 局部修整：自然階梯在 80 格外(來回比挖一格的加價貴)時削 1 格；多走 3 格的自然階梯不修整
		SyntheticGrid hill = new SyntheticGrid().floor(0, -1, 6, 85, 0);
		// 北側 z=-1 封死，高台在 x=3..5, y=1，x=2 處 y=3 有一格突出岩石擋住跨上 (3,2,0)
		hill.fill(0, 1, -1, 6, 3, -1, Cell.solid(Double.POSITIVE_INFINITY, false, true));
		hill.fill(3, 1, 0, 5, 1, 85, Cell.solid(Double.POSITIVE_INFINITY, false, true));
		hill.stone(2, 3, 0); // 頭頂突出一格
		// 把 z=1..79 的 x=2 都用不可破壁擋住，僅 z=80 留自然階梯
		hill.fill(2, 1, 1, 2, 3, 79, Cell.solid(Double.POSITIVE_INFINITY, false, true));
		SearchResult shave = Pathfinder.find(hill, 2, 1, 0, new Goal.Block(4, 2, 0), PathRules.FREE, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, shave.status());
		assertTrue(shave.steps().stream().anyMatch(s -> s.kind() == MoveKind.SHAVE_AND_STEP));

		// 若僅多走 3 格(z=2)就有自然階梯 -> 不修整
		hill.air(2, 1, 2).air(2, 2, 2).air(2, 3, 2);
		SearchResult natural = Pathfinder.find(hill, 2, 1, 0, new Goal.Block(4, 2, 0), PathRules.FREE, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, natural.status());
		assertEquals(0, natural.breakCount(), "僅多走幾格就有自然階梯時不得削塊");

		// 6. 連續墊高 3 格
		SyntheticGrid tower = new SyntheticGrid().stone(0, 0, 0).stone(1, 3, 0);
		SearchResult pillar = Pathfinder.find(tower, 0, 1, 0, new Goal.Block(1, 4, 0), PathRules.FREE.cheapScaffold(true), 4, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, pillar.status());
		assertEquals(2, pillar.phase());
		assertTrue(pillar.steps().stream().anyMatch(s -> s.kind() == MoveKind.PILLAR_UP));
		assertTrue(PathValidator.isValid(tower, pillar.steps(), PathRules.FREE.cheapScaffold(true), SearchConfig.defaults(), 4));
	}

	// ---- 目標端預檢 ----

	@Test
	void goalPrecheckProvesSealedRoomWithZeroExpansionsButSkipsUnknownAndInfiniteGoals() {
		SyntheticGrid g = new SyntheticGrid().floor(0, 0, 10, 10, 0);
		// 把 (8,1,8) 用不可破基岩完全封死
		g.fill(7, 1, 7, 9, 3, 9, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		g.air(8, 1, 8).air(8, 2, 8);

		SearchResult sealed = Pathfinder.find(g, 1, 1, 1, new Goal.Block(8, 1, 8), PathRules.FREE, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.NO_PATH, sealed.status());
		assertEquals(0, sealed.stats().expandedNodes(), "完全已知且封死時目標端預檢應 0 展開直接排除");
		assertEquals("goal_precheck", sealed.phase1StopReason(), "預檢判定無路要在結果裡看得出來");

		// 拿掉一面牆換成未載入 -> 預檢不能誤判，必須交回正常搜尋
		g.unload(7, 1, 8);
		SearchResult withUnknown = Pathfinder.find(g, 1, 1, 1, new Goal.Block(8, 1, 8), PathRules.FREE, 0, SearchConfig.defaults());
		assertTrue(withUnknown.stats().expandedNodes() > 0, "目標旁有未知格時預檢不得誤排除");
	}

	/**
	 * 12-19 trip 1313：目標那一格的頭被石頭佔著，石頭旁邊貼著岩漿。挖它會讓岩漿流進來，搜尋不挖(ActionRules.canBreakSafely)，
	 * 所以目標永遠站不進去：預檢照同一個規則直接判定無路，不把 15,000 個節點的預算用完才說。旁邊沒有岩漿時照挖。
	 */
	@Test
	void goalPrecheckRefusesAHeadCellThatWouldLetLavaIn() {
		for (boolean lava : new boolean[]{true, false}) {
			SyntheticGrid g = new SyntheticGrid().ground(0, -10);
			g.fill(-5, 1, -5, 5, 4, 5, Cell.solid(15.0, true, false));
			g.air(1, 1, 0).air(1, 2, 0).air(0, 1, 0);
			if (lava) g.lava(-1, 2, 0);
			SearchResult r = Pathfinder.find(g, 1, 1, 0, new Goal.Near(0, 1, 0, 0), PathRules.FREE, 64, SearchConfig.defaults());
			if (lava) {
				assertEquals(SearchResult.Status.NO_PATH, r.status());
				assertEquals(0, r.stats().expandedNodes(), "目標的頭那一格挖不得，預檢直接判定");
				assertEquals("goal_precheck", r.phase1StopReason());
			} else {
				assertEquals(SearchResult.Status.REACHED, r.status());
				assertEquals(1, r.breakCount(), "挖掉目標頭上那一格走進去");
			}
		}
	}

	// ---- 傾印與重播 ----

	@Test
	void dumpAndReplayMatchStatusExpandedCountCostAndSteps() {
		SyntheticGrid g = new SyntheticGrid().floor(0, 0, 8, 4, 0);
		g.fill(4, 1, 0, 4, 2, 2, Cell.solid(15.0, true, true));
		g.protect(4, 1, 1);
		g.transientPenalty(4, 1, 3, 50.0);

		Goal goal = new Goal.Block(7, 1, 0);
		SearchConfig cfg = SearchConfig.defaults().withGoalVersion(77L);
		SearchResult orig = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE.walkOnly(), 0, cfg);

		SearchDump.RecordedGrid recorded = new SearchDump.RecordedGrid();
		for (int x = -1; x <= 9; x++) {
			for (int y = -1; y <= 4; y++) {
				for (int z = -1; z <= 5; z++) {
					recorded.put(x, y, z, g.cell(x, y, z), g.canBreak(x, y, z), g.canPlace(x, y, z),
						g.dangerMultiplier(x, y, z), g.transientPenalty(x, y, z));
				}
			}
		}
		String json = SearchDump.toJson(new SearchDump.Snapshot(cfg.goalVersion(), 0, 1, 0, goal,
			PathRules.FREE.walkOnly(), 0, cfg, recorded, orig.status().name(), orig.stats().expandedNodes()));
		SearchDump.Snapshot snap = SearchDump.fromJson(json);
		SearchResult replayed = snap.replay();

		assertNotNull(replayed);
		assertEquals(orig.status(), replayed.status());
		assertEquals(orig.stats().expandedNodes(), replayed.stats().expandedNodes());
		assertEquals(orig.totalCost(), replayed.totalCost(), 1e-9);
		assertEquals(orig.steps(), replayed.steps());
	}

	@Test
	void failuresListRejectedMovesWithBreathCountedApart() {
		// 一條一格寬的走道，龍息擋在中間：搜尋失敗，原因照舊，後面列出擋下的移動，龍息另外記
		SyntheticGrid g = new SyntheticGrid().floor(0, 0, 10, 0, 0);
		g.breathAcross(5, 1, 0, 6, 1, 0);
		Goal goal = new Goal.Block(10, 1, 0);
		SearchResult blocked = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE.walkOnly(), 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.NO_PATH, blocked.status());
		assertTrue(blocked.stats().rejectedBreath() > 0, blocked.stats().toString());
		assertEquals(0, blocked.stats().rejectedDanger(), "龍息擋下的不算進一般的危險");
		NavOutcome why = NavOutcome.fromSearch(1L, blocked);
		assertEquals(NavOutcome.Reason.NO_PATH, why.reason());
		assertTrue(why.detail().startsWith("no reachable path; rejected_moves "), why.detail());
		assertTrue(why.detail().contains(" dragon_breath=" + blocked.stats().rejectedBreath()) && why.detail().contains("fades within 30s"), why.detail());

		SyntheticGrid open = new SyntheticGrid().floor(0, 0, 4, 0, 0);
		SearchResult unreachable = Pathfinder.find(open, 0, 1, 0, goal, PathRules.FREE.walkOnly(), 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.NO_PATH, unreachable.status());
		String plain = NavOutcome.fromSearch(1L, unreachable).detail();
		assertFalse(plain.contains("dragon_breath") || plain.contains("fades"), "沒有龍息就不提：" + plain);
	}

	@Test
	void dumpKeepsPartialStopRuleAndBreathBlockedMoves() {
		// 反射的小預算：部分路徑不准停在 x < 3；直線上 (5→6) 被龍息擋住，要從旁邊繞
		SyntheticGrid g = new SyntheticGrid().floor(0, -2, 30, 2, 0).partialStop(c -> c[0] >= 3);
		g.breathAcross(5, 1, 0, 6, 1, 0);
		Goal goal = new Goal.Block(30, 1, 0);
		SearchConfig cfg = SearchConfig.forReflex(5L).withBudget(12, 12);
		SearchResult orig = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE.walkOnly(), 0, cfg);
		assertEquals(SearchResult.Status.PARTIAL, orig.status());

		SearchDump.RecordedGrid recorded = new SearchDump.RecordedGrid();
		for (int x = -1; x <= 31; x++) {
			for (int y = -1; y <= 3; y++) {
				for (int z = -3; z <= 3; z++) {
					recorded.put(x, y, z, g.cell(x, y, z), g.canBreak(x, y, z), g.canPlace(x, y, z), 1.0, 0.0);
					if (!g.partialStopAllowed(x, y, z)) recorded.forbidPartialStop(x, y, z);
				}
			}
		}
		recorded.addBreathBlocked(5, 1, 0, 6, 1, 0);
		SearchDump.Snapshot snap = SearchDump.fromJson(SearchDump.toJson(new SearchDump.Snapshot(cfg.goalVersion(),
			0, 1, 0, goal, PathRules.FREE.walkOnly(), 0, cfg, recorded, orig.status().name(), orig.stats().expandedNodes())));

		assertFalse(snap.grid().partialStopAllowed(2, 1, 0));
		assertTrue(snap.grid().partialStopAllowed(3, 1, 0));
		assertTrue(snap.grid().breathBlocked(5, 1, 0, 6, 1, 0));
		assertFalse(snap.grid().breathBlocked(6, 1, 0, 5, 1, 0));
		SearchResult replayed = snap.replay();
		assertEquals(orig.status(), replayed.status());
		assertEquals(orig.stats().expandedNodes(), replayed.stats().expandedNodes());
		assertEquals(orig.steps(), replayed.steps());
		for (PathStep step : replayed.steps()) {
			assertFalse(step.fromX() == 5 && step.fromZ() == 0 && step.toX() == 6 && step.toZ() == 0, "不走被龍息擋住的那一步");
		}
	}

	// ---- 隨機合成地形：規則零違反 + 與精確 Dijkstra 對照可達性與最低成本 ----

	@Test
	void randomTerrainsMatchDijkstraOptimalityAndNeverViolateRules() {
		Random rng = new Random(20261214L);
		Goal[] goalKinds = {
			new Goal.Block(7, 1, 7),
			new Goal.Near(7, 1, 7, 1),
			new Goal.Beside(7, 1, 7),
			new Goal.Column(7, 7),
			new Goal.NearColumn(7, 7, 1),
			new Goal.Away(List.of(new Goal.Spot(0, 0)), 6.0),
			new Goal.AnyOf(List.of(new Goal.Block(7, 1, 1), new Goal.Block(1, 1, 7)))
		};

		for (int trial = 0; trial < 40; trial++) {
			SyntheticGrid g = new SyntheticGrid().floor(0, 0, 8, 8, 0);
			// 隨機高度變化、牆、水、岩漿、半磚、受保護格與禁墊腳格
			for (int x = 0; x <= 8; x++) {
				for (int z = 0; z <= 8; z++) {
					if ((x == 0 && z == 0) || (x == 7 && z == 7)) continue;
					int roll = rng.nextInt(100);
					if (roll < 15) {
						g.stone(x, 1, z).stone(x, 2, z);
						if (rng.nextBoolean()) g.protect(x, 1, z);
					} else if (roll < 25) {
						g.stone(x, 1, z); // 1 格台階
					} else if (roll < 32) {
						g.bottomSlab(x, 1, z);
					} else if (roll < 37) {
						g.air(x, 0, z); // 1 格坑
						g.stone(x, -1, z);
					} else if (roll < 41) {
						g.lava(x, 0, z);
					} else if (roll < 45) {
						g.water(x, 0, z);
					}
					if (rng.nextInt(10) == 0) g.noScaffold(x, 0, z);
				}
			}
			Goal goal = goalKinds[trial % goalKinds.length];
			boolean allowEdit = (trial % 2 == 0);
			PathRules rules = allowEdit ? PathRules.FREE : PathRules.FREE.walkOnly();
			int scaffold = allowEdit ? 3 : 0;
			// 關閉繞路上限，對照 Dijkstra(確保兩邊圖完全一致)
			SearchConfig cfg = SearchConfig.defaults()
				.withDetourCap(false, 1.0, Double.POSITIVE_INFINITY)
				.withBudget(10_000, 10_000)
				.withDiagnosticRelaxation(false);
			// 准不准開闢新通道照 A* 那一次的設定
			SearchResult astar = Pathfinder.find(g, 0, 1, 0, goal, rules, scaffold, cfg);
			boolean useNew = (astar.phase() == 2);
			SearchResult dijk = Pathfinder.dijkstra(g, 0, 1, 0, goal, rules, scaffold, cfg, useNew);

			// 可達性一致
			if (!allowEdit) {
				assertEquals(dijk.isReached(), astar.isReached(), "trial=" + trial + " goal=" + goal);
			}
			if (astar.isReached() && dijk.isReached()) {
				assertEquals(dijk.totalCost(), astar.totalCost(), 1e-6,
					"A* 啟發式必須可容許，成本不得大於 Dijkstra (trial=" + trial + " goal=" + goal + ")");
			}
			// 規則零違反檢查
			int used = 0;
			for (PathStep step : astar.steps()) {
				used += step.scaffoldUsed();
				assertTrue(used <= scaffold, "不得超用墊腳材料");
				assertFalse(g.cell(step.toX(), step.toY(), step.toZ()).isLava(), "不得踏入岩漿");
				assertFalse(g.cell(step.toX(), step.toY() - 1, step.toZ()).isLava(), "不得踩在岩漿上");
				for (PathStep.BlockChange ch : step.changes()) {
					if (ch.kind() == PathStep.BlockChange.ChangeKind.BREAK) {
						assertTrue(rules.breaks(), "禁挖規則下不得挖方塊");
						assertTrue(g.canBreak(ch.x(), ch.y(), ch.z()), "不得挖受保護方塊");
					} else {
						assertTrue(rules.places(), "禁放規則下不得放方塊");
						assertTrue(g.canPlace(ch.x(), ch.y(), ch.z()), "不得在禁墊腳格放方塊");
					}
				}
			}
		}
	}

	// ---- 反射小預算部分路徑 + 安全條件過濾 ----

	@Test
	void reflexBudgetPartialHonorsSafetyFilter() {
		SyntheticGrid g = new SyntheticGrid().floor(0, 0, 30, 0, 0).partialStop(c -> c[0] >= 3);
		Goal goal = new Goal.Block(30, 1, 0);

		// 預算只夠展開 5 格，安全條件只認 x >= 3
		SearchConfig cfg = SearchConfig.forReflex(1L).withBudget(5, 5);
		SearchResult partial = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE.walkOnly(), 0, cfg);
		assertEquals(SearchResult.Status.PARTIAL, partial.status());
		PathStep last = partial.steps().get(partial.steps().size() - 1);
		assertTrue(last.toX() >= 3, "部分路徑終點必須符合反射安全條件");

		// 沒有任何安全候選 -> 交還上層(BUDGET_EXHAUSTED)
		g.partialStop(c -> c[0] >= 25);
		SearchConfig impossible = SearchConfig.forReflex(2L).withBudget(5, 5);
		SearchResult none = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE.walkOnly(), 0, impossible);
		assertEquals(SearchResult.Status.BUDGET_EXHAUSTED, none.status());
		assertTrue(none.steps().isEmpty());
	}
	// ---- 目標在未載入範圍：走到載入邊界，不因預算用完而放棄 ----

	@Test
	void farGoalBeyondLoadedAreaWalksToBoundaryInsteadOfExhaustingBudget() {
		// 已載入 61×61 的平地，其餘全部未載入；目標在東邊 300 格外
		SyntheticGrid g = new SyntheticGrid().defaultCell(Cell.UNLOADED);
		g.fill(-30, -3, -30, 30, 0, 30, Cell.solid(15.0, true, true));
		g.fill(-30, 1, -30, 30, 4, 30, Cell.AIR);
		Goal goal = new Goal.Block(300, 1, 0);
		PathRules walkOnly = PathRules.FREE.walkOnly();

		// 預算比已載入的範圍小：要回走到邊界的部分路徑
		SearchResult tight = Pathfinder.find(g, 0, 1, 0, goal, walkOnly, 0, SearchConfig.defaults().withBudget(400, 400));
		assertEquals(SearchResult.Status.PARTIAL, tight.status(), "碰過未載入邊界後預算用完，應走到邊界再接著算");
		PathStep tightLast = tight.steps().get(tight.steps().size() - 1);
		assertTrue(tightLast.toX() >= 29, "部分路徑應朝目標走到東邊的載入邊界：" + tightLast);

		// 預算充足：邊界候選確定之後就收斂，不把整片已載入的地形搜完
		SearchResult roomy = Pathfinder.find(g, 0, 1, 0, goal, walkOnly, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.PARTIAL, roomy.status());
		PathStep roomyLast = roomy.steps().get(roomy.steps().size() - 1);
		assertEquals(30, roomyLast.toX());
		assertTrue(roomy.stats().expandedNodes() < 200,
			"目標整個在未載入範圍時不該搜完 3,721 格平地，expanded=" + roomy.stats().expandedNodes());
	}

	@Test
	void budgetExhaustedDoesNotWalkToBoundaryFartherFromGoal() {
		// U 型牆包住起點，目標在東邊(已載入)；未載入的邊界在背對目標的西邊
		SyntheticGrid g = new SyntheticGrid().floor(-15, -10, 15, 10, 0);
		g.fill(3, 1, -4, 3, 3, 4, Cell.solid(15.0, true, true));
		g.fill(-7, 1, -4, 3, 3, -4, Cell.solid(15.0, true, true));
		g.fill(-7, 1, 4, 3, 3, 4, Cell.solid(15.0, true, true));
		for (int z = -10; z <= 10; z++) g.unloadColumn(-5, z, -1, 4);

		SearchResult tiny = Pathfinder.find(g, 0, 1, 0, new Goal.Block(10, 1, 0), PathRules.FREE.walkOnly(), 0,
			SearchConfig.defaults().withBudget(45, 45));
		assertEquals(SearchResult.Status.BUDGET_EXHAUSTED, tiny.status(),
			"預算用完時，比起點離目標更遠的邊界不值得走過去");
		assertTrue(tiny.steps().isEmpty());
	}

	// ---- 無路之後的診斷搜尋照每次呼叫的配額分次推進 ----

	@Test
	void noPathDiagnosticsAdvanceWithinPerCallQuota() {
		SyntheticGrid g = new SyntheticGrid().floor(-2, -3, 6, 3, 0);
		Cell bedrock = Cell.solid(Double.POSITIVE_INFINITY, false, false);
		g.fill(-2, 1, -3, 6, 3, -3, bedrock);
		g.fill(-2, 1, 3, 6, 3, 3, bedrock);
		g.fill(-2, 1, -3, -2, 3, 3, bedrock);
		g.fill(6, 1, -3, 6, 3, 3, bedrock);
		g.fill(-2, 3, -3, 6, 3, 3, bedrock);
		g.fill(2, 1, -2, 2, 2, 2, Cell.solid(15.0, true, false));
		Goal goal = new Goal.Block(4, 1, 0);
		SearchConfig noDig = SearchConfig.defaults().withDrivers(WALK_AND_DOOR_DRIVERS);

		SearchResult oneShot = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE, 16, noDig);
		assertEquals(SearchResult.Status.MISSING_DRIVER, oneShot.status());
		int mainNodes = oneShot.stats().expandedNodes();
		int diagnosticNodes = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE, 16,
			noDig.withDrivers(EnumSet.allOf(MoveKind.class)).withDiagnosticRelaxation(false).withPartial(false, false))
			.stats().expandedNodes();
		assertTrue(diagnosticNodes > 0);

		int quota = 3;
		Pathfinder.Session session = Pathfinder.start(g, 0, 1, 0, goal, PathRules.FREE, 16, noDig);
		int calls = 0;
		while (!session.isDone()) {
			session.step(quota);
			calls++;
			assertTrue(calls < 10_000, "搜尋沒有收斂");
		}
		assertEquals(SearchResult.Status.MISSING_DRIVER, session.result().status());
		assertEquals(oneShot.missingDrivers(), session.result().missingDrivers());
		assertTrue(calls * quota >= mainNodes + diagnosticNodes,
			"診斷搜尋的節點也要算在每次呼叫的配額裡：calls=" + calls + " main=" + mainNodes + " diagnostic=" + diagnosticNodes);
	}

	// ---- 往下挖：腳下那格底下是空腔時，終點是實際落到的那一格 ----

	@Test
	void digDownOverCavityEndsAtActualLandingCell() {
		// 站在單一方塊上，四周兩格高的基岩擋住；腳下方塊底下懸空 2 格才是地板
		SyntheticGrid g = new SyntheticGrid();
		g.stone(0, 0, 0);
		for (int[] d : ActionRules.CARDINALS) {
			g.bedrock(d[0], 1, d[1]).bedrock(d[0], 2, d[1]);
		}
		g.floor(-2, -2, 2, 2, -3);

		SearchConfig cfg = SearchConfig.defaults();
		SearchResult res = Pathfinder.find(g, 0, 1, 0, new Goal.Block(0, -2, 0), PathRules.FREE, 0, cfg);
		assertEquals(SearchResult.Status.REACHED, res.status());
		assertEquals(1, res.steps().size());
		PathStep dig = res.steps().get(0);
		assertEquals(MoveKind.DIG_DOWN, dig.kind());
		assertEquals(List.of(0, -2, 0), List.of(dig.toX(), dig.toY(), dig.toZ()), "終點應是挖穿後落到的地板上一格");
		assertTrue(PathValidator.isValid(g, res.steps(), PathRules.FREE, cfg, 0), "採用前重查應接受這一步");

		// 底下的落差超過摔落上限(3 格)就不往下挖
		SyntheticGrid deep = new SyntheticGrid();
		deep.stone(0, 0, 0);
		for (int[] d : ActionRules.CARDINALS) {
			deep.bedrock(d[0], 1, d[1]).bedrock(d[0], 2, d[1]);
		}
		deep.floor(-2, -2, 2, 2, -6);
		SearchResult tooDeep = Pathfinder.find(deep, 0, 1, 0, new Goal.Block(0, -5, 0), PathRules.FREE, 0, cfg);
		assertFalse(tooDeep.isReached(), "落差 6 格超過摔落上限，不得往下挖");
	}

	// ---- 啟發式在下坡不得高估：階梯逐階走下比自由落體便宜 ----

	@Test
	void heuristicStaysAdmissibleOnDescendingStairsWithSideDrops() {
		PathRules walkOnly = PathRules.FREE.walkOnly();
		SearchConfig cfg = SearchConfig.defaults()
			.withDetourCap(false, 1.0, Double.POSITIVE_INFINITY)
			.withDiagnosticRelaxation(false);
		for (int depth = 1; depth <= 8; depth++) {
			// 沿 +x 逐階往下的階梯(每階一格)，階梯兩側是 y=-1 的平地，可以從階梯側邊跳下去
			SyntheticGrid g = new SyntheticGrid().floor(-2, -3, depth + 3, 3, -1);
			for (int i = 0; i < depth; i++) {
				for (int y = 0; y <= depth - i - 1; y++) g.stone(i, y, 0);
			}
			Goal goal = new Goal.Block(depth, 0, 1);
			SearchResult astar = Pathfinder.find(g, 0, depth, 0, goal, walkOnly, 0, cfg);
			SearchResult exact = Pathfinder.dijkstra(g, 0, depth, 0, goal, walkOnly, 0, cfg, false);
			assertTrue(astar.isReached() && exact.isReached(), "depth=" + depth);
			assertEquals(exact.totalCost(), astar.totalCost(), 1e-6, "下坡不得因估計值高估而選到較貴的路(depth=" + depth + ")");
			assertTrue(Heuristic.estimate(goal, 0, depth, 0, true) <= exact.totalCost() + 1e-9,
				"起點的估計值不得高於實際最低成本(depth=" + depth + ")");
		}
	}

	// ---- 低地板：站位只有低地板那一格，目標寫它上面那格也算到了 ----

	@Test
	void lowFloorIsOneStandingNodeAndSatisfiesGoalWrittenAboveIt() {
		SyntheticGrid g = new SyntheticGrid().floor(0, 0, 6, 0, 0);
		g.bottomSlab(5, 1, 0);
		assertEquals(1.5, ActionRules.standSurfaceY(g, 5, 1, 0), 1e-9);
		assertTrue(Double.isNaN(ActionRules.standSurfaceY(g, 5, 2, 0)), "半磚上面那一格本身不是站位");

		PathRules walkOnly = PathRules.FREE.walkOnly();
		SearchResult above = Pathfinder.find(g, 0, 1, 0, new Goal.Block(5, 2, 0), walkOnly, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, above.status(), "目標寫在半磚上面那格時，站上半磚就算到了");
		PathStep last = above.steps().get(above.steps().size() - 1);
		assertEquals(List.of(5, 1, 0), List.of(last.toX(), last.toY(), last.toZ()));

		SearchResult inside = Pathfinder.find(g, 0, 1, 0, new Goal.Block(5, 1, 0), walkOnly, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, inside.status());
		assertEquals(above.totalCost(), inside.totalCost(), 1e-9);

		// 從高處落在半磚上：落點是半磚那一格
		SyntheticGrid drop = new SyntheticGrid().floor(-1, -1, 3, 1, -1);
		for (int y = 0; y <= 2; y++) drop.stone(0, y, 0);
		drop.bottomSlab(1, 0, 0);
		SearchResult fall = Pathfinder.find(drop, 0, 3, 0, new Goal.Block(1, 0, 0), walkOnly, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, fall.status());
		assertEquals(1, fall.steps().size());
		assertEquals(MoveKind.FALL, fall.steps().get(0).kind());
	}

	/**
	 * 旁邊有岩漿塊的落腳格和貼著岩漿一樣加價(危險倍數 ×10，遊戲端由 {@code BurnEdges} 照 {@code Hazards.pathContact} 標)：
	 * 轉角腳下是岩漿塊時，有別的走法就不斜走擦過它的角；只有那條路時照樣走得過去(不再一律禁止斜走)。
	 */
	@Test
	void aMagmaCornerIsAvoidedByCostNotForbidden() {
		Cell magma = new Cell(Cell.StateKind.KNOWN, 0.0, 1.0, List.of(Box3.FULL), false, false, false, Cell.FluidKind.NONE,
			Cell.ClimbKind.NONE, Cell.DoorKind.NONE, null, false, false, false, Cell.HazardKind.CONTACT_DAMAGE, false, true, true, 10.0);
		SyntheticGrid g = new SyntheticGrid().floor(-3, -3, 6, 6, 0).set(1, 0, 0, magma);
		List<PathStep> out = new java.util.ArrayList<>();
		ActionRules.expand(g, PathRules.FREE.walkOnly(), SearchConfig.defaults(), 0, 1, 0, 0, 0, false, true, SearchConfig.defaults().enabledDrivers(),
			new ActionRules.Rejections(), out);
		assertTrue(out.stream().anyMatch(s -> s.kind() == MoveKind.DIAGONAL && s.toX() == 1 && s.toZ() == 1), "轉角是岩漿塊也排得出斜走：" + out);

		for (int x = 0; x <= 2; x++) {
			for (int z = -1; z <= 1; z++) g.danger(x, 1, z, blockagent.core.world.Hazards.BURN_COST);
		}
		SearchResult r = Pathfinder.find(g, -2, 1, 0, new Goal.Block(4, 1, 0), PathRules.FREE.walkOnly(), 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		for (PathStep s : r.steps()) {
			assertFalse(s.toX() >= 0 && s.toX() <= 2 && Math.abs(s.toZ()) <= 1, "有別的走法就不貼著岩漿塊：" + r.steps());
		}
	}
}
