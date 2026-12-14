package blockagent.core.nav;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 算路入口的幾道防線：未載入邊界前的那一段要回得來才走、第一階段的候選被截斷時不開闢新通道、
 * 缺驅動的診斷不把「沒查完」說成無路。
 */
class RouteSearchGuardsTest {
	private static final Cell STONE = Cell.solid(15.0, true, true);

	private static SearchResult route(NavGrid g, Goal goal, PathRules rules, int scaffold, SearchConfig cfg, RouteSearch.Tally[] tally) {
		RouteSearch search = RouteSearch.start(g, 0, 1, 0, goal, rules, scaffold, cfg);
		SearchResult res = search.runToCompletion();
		if (tally != null) tally[0] = search.tally();
		return res;
	}

	private static boolean dropsMoreThanOne(SearchResult res) {
		return res.steps().stream().anyMatch(s -> s.fromY() - s.toY() > 1);
	}

	/** 懸空的一小塊站台，唯一的走法是往下跳三格進坑；坑的另一頭是未載入。 */
	private static SyntheticGrid platformAbovePit() {
		SyntheticGrid g = new SyntheticGrid();
		g.fill(0, -3, 0, 0, 0, 0, STONE);
		g.fill(1, -3, 0, 3, -3, 0, STONE);
		for (int x = 4; x <= 6; x++) {
			for (int z = -1; z <= 1; z++) g.unloadColumn(x, z, -6, 6);
		}
		return g;
	}

	/** 平地上一個三格深的坑擋在正前方，坑的另一頭與坑兩側前方都是未載入；繞過坑走地面一樣到得了邊界。 */
	private static SyntheticGrid pitBeforeTheBoundary() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -40);
		g.fill(3, -2, -3, 7, 0, 3, Cell.AIR);
		for (int x = 8; x <= 10; x++) {
			for (int z = -60; z <= 60; z++) g.unloadColumn(x, z, -40, 10);
		}
		return g;
	}

	/** 只能走路的人不跳進出不來的坑：沒有別的走法就照實回報未載入，不交出往下跳的那一段。 */
	@Test
	void doesNotJumpIntoAPitItCannotLeave() {
		PathRules walker = PathRules.FREE.walkOnly().approach(true);
		RouteSearch.Tally[] tally = new RouteSearch.Tally[1];
		SearchResult res = route(platformAbovePit(), new Goal.Block(5, -2, 0), walker, 0, SearchConfig.defaults(), tally);
		System.out.printf(Locale.ROOT, "[pit-only] status=%s steps=%d return_nodes=%d%n", res.status(), res.steps().size(), tally[0].returnTrip());

		assertEquals(SearchResult.Status.CHUNK_UNLOADED, res.status());
		assertTrue(res.steps().isEmpty(), "回不來就不走：" + res.steps());
		assertTrue(tally[0].returnTrip() > 0, "要找過回程");
	}

	/** 坑旁邊有地面可以走到邊界：改走地面，路上沒有超過一格的落差。 */
	@Test
	void walksAroundThePitToTheBoundary() {
		PathRules walker = PathRules.FREE.walkOnly().approach(true);
		RouteSearch.Tally[] tally = new RouteSearch.Tally[1];
		SearchResult res = route(pitBeforeTheBoundary(), new Goal.Block(9, -2, 0), walker, 0, SearchConfig.defaults(), tally);
		PathStep last = res.steps().isEmpty() ? null : res.steps().get(res.steps().size() - 1);
		System.out.printf(Locale.ROOT, "[pit-around] status=%s steps=%d last=%s return_nodes=%d source=%s%n",
			res.status(), res.steps().size(), last == null ? "-" : last.toX() + "," + last.toY() + "," + last.toZ(),
			tally[0].returnTrip(), tally[0].source());

		assertEquals(SearchResult.Status.PARTIAL, res.status());
		assertFalse(dropsMoreThanOne(res), "不該跳進坑裡");
		assertEquals(7, last.toX(), "走到未載入的邊上");
		assertEquals(1, last.toY(), "留在地面");
	}

	/** 往下跳之後另有階梯走得回來：照原本的路走，不必繞。 */
	@Test
	void takesTheDropWhenStairsLeadBack() {
		SyntheticGrid g = pitBeforeTheBoundary();
		// 坑的南側一道階梯回到地面
		g.fill(3, -1, 3, 3, 0, 3, Cell.AIR);
		g.set(3, -2, 4, Cell.AIR).set(3, -1, 4, Cell.AIR).set(3, 0, 4, Cell.AIR);
		g.set(3, -2, 4, STONE);
		g.set(3, -1, 5, STONE);
		g.fill(3, 0, 4, 3, 0, 5, Cell.AIR);
		PathRules walker = PathRules.FREE.walkOnly().approach(true);
		RouteSearch.Tally[] tally = new RouteSearch.Tally[1];
		SearchResult res = route(g, new Goal.Block(9, -2, 0), walker, 0, SearchConfig.defaults(), tally);
		System.out.printf(Locale.ROOT, "[pit-stairs] status=%s steps=%d return_nodes=%d%n", res.status(), res.steps().size(), tally[0].returnTrip());

		assertEquals(SearchResult.Status.PARTIAL, res.status());
		assertTrue(dropsMoreThanOne(res), "走得回來就可以往下跳");
		assertTrue(tally[0].returnTrip() > 0, "回程是另外找出來的");
	}

	/**
	 * 一道三格高、沿 z 延伸的崖，崖下一路通到未載入的邊界。{@code rampAt} 是崖上那道一格一階的坡離正前方幾格；
	 * 負數就沒有坡。
	 */
	private static SyntheticGrid cliffBeforeTheBoundary(int rampAt) {
		SyntheticGrid g = new SyntheticGrid().ground(0, -40);
		g.fill(10, -2, -90, 29, 0, 90, Cell.AIR);
		if (rampAt >= 0) {
			g.set(10, -2, rampAt, STONE).set(10, -1, rampAt, STONE);
			g.set(11, -2, rampAt, STONE);
		}
		for (int x = 30; x <= 32; x++) {
			for (int z = -90; z <= 90; z++) g.unloadColumn(x, z, -40, 10);
		}
		return g;
	}

	/**
	 * 往未載入的遠方走、路上要跳下一道三格高的崖：8 格外有坡走得回來(回程 415 個節點)就照跳；
	 * 坡在 60 格外時先走到崖邊，從崖邊再算就找到那道坡、繞下去；完全沒有坡就停在崖上，從崖邊再算回報未載入。
	 */
	@Test
	void oneWayDropTowardTheBoundary() {
		PathRules walker = PathRules.FREE.walkOnly().approach(true);
		Goal goal = new Goal.Block(31, -2, 0);
		for (int rampAt : new int[]{8, 60, -1}) {
			RouteSearch.Tally[] tally = new RouteSearch.Tally[1];
			SearchResult res = route(cliffBeforeTheBoundary(rampAt), goal, walker, 0, SearchConfig.defaults(), tally);
			PathStep last = res.steps().get(res.steps().size() - 1);
			System.out.printf(Locale.ROOT, "[cliff] ramp=%d status=%s source=%s steps=%d last=%d,%d,%d drop=%s return_nodes=%d detour_nodes=%d%n",
				rampAt, res.status(), tally[0].source(), res.steps().size(), last.toX(), last.toY(), last.toZ(),
				dropsMoreThanOne(res), tally[0].returnTrip(), tally[0].plainDetour());
			assertEquals(SearchResult.Status.PARTIAL, res.status(), "ramp=" + rampAt);
			if (rampAt == 8) {
				assertTrue(dropsMoreThanOne(res), "走得回來就照跳");
				assertEquals(29, last.toX());
				continue;
			}
			assertFalse(dropsMoreThanOne(res), "回程找不到就不跳：ramp=" + rampAt);
			assertEquals(1, last.toY(), "停在崖上");
			SearchResult again = RouteSearch.find(cliffBeforeTheBoundary(rampAt), last.toX(), last.toY(), last.toZ(), goal, walker, 0,
				SearchConfig.defaults());
			PathStep then = again.steps().isEmpty() ? null : again.steps().get(again.steps().size() - 1);
			System.out.printf(Locale.ROOT, "[cliff] ramp=%d from the edge: status=%s steps=%d last=%s%n", rampAt, again.status(),
				again.steps().size(), then == null ? "-" : then.toX() + "," + then.toY() + "," + then.toZ());
			assertFalse(dropsMoreThanOne(again), "從崖邊再算也不跳：ramp=" + rampAt);
			if (rampAt < 0) {
				assertEquals(SearchResult.Status.CHUNK_UNLOADED, again.status());
				assertTrue(again.steps().isEmpty());
			}
		}
	}

	/** 反射與戰鬥身分的部分路徑不檢查回程(逃命不必回得來)。 */
	@Test
	void reflexPartialSkipsTheReturnCheck() {
		SearchResult res = route(platformAbovePit(), new Goal.Block(5, -2, 0), PathRules.FREE.walkOnly(), 0, SearchConfig.forReflex(1L), null);
		assertEquals(SearchResult.Status.PARTIAL, res.status());
		assertTrue(dropsMoreThanOne(res));
	}

	/**
	 * 起點旁一道兩格高的長石台，階梯在 30 格外的另一頭，目標在沒有門的石屋裡。每格只留一個候選時，
	 * 石台上「墊一格上去」與「繞去走階梯上來」的候選會互相擠掉。
	 */
	private static SyntheticGrid tableAndSealedHut() {
		SyntheticGrid g = new SyntheticGrid().floor(-3, -5, 15, 35, 0);
		g.fill(2, 1, -1, 4, 2, 30, STONE);
		g.set(3, 1, 31, STONE);
		g.fill(8, 1, -2, 12, 3, 2, STONE);
		g.fill(9, 1, -1, 11, 2, 1, Cell.AIR_INDOOR);
		return g;
	}

	/** 第一階段的候選被截斷過，就不能說「沒有現成的路」而開挖：正向搜尋回報沒查完，一格都不挖。 */
	@Test
	void truncatedCandidatesDoNotOpenANewPassage() {
		SearchConfig one = SearchConfig.defaults().withMaxCandidates(1);
		Goal goal = new Goal.Block(10, 1, 0);
		SearchResult forward = Pathfinder.find(tableAndSealedHut(), 0, 1, 0, goal, PathRules.FREE, 8, one);
		System.out.printf(Locale.ROOT, "[truncated] forward status=%s phase=%d p1stop=%s truncated=%s brk=%d plc=%d%n", forward.status(),
			forward.phase(), forward.phase1StopReason(), forward.stats().frontierTruncated(), forward.breakCount(), forward.placeCount());
		assertTrue(forward.stats().frontierTruncated(), "這個佈置要真的截斷過候選");
		assertEquals(SearchResult.Status.BUDGET_EXHAUSTED, forward.status());
		assertEquals(1, forward.phase());
		assertEquals(0, forward.breakCount() + forward.placeCount());

		// 反查另外證明石屋走不進去之後，才照原本的規則開挖
		RouteSearch.Tally[] tally = new RouteSearch.Tally[1];
		SearchResult whole = route(tableAndSealedHut(), goal, PathRules.FREE, 8, one, tally);
		assertEquals(SearchResult.Status.REACHED, whole.status());
		assertEquals(RouteSearch.Source.AFTER_CLOSED, tally[0].source());

		// 沒有截斷時照舊：第一階段搜完就進第二階段
		SearchResult plain = Pathfinder.find(tableAndSealedHut(), 0, 1, 0, goal, PathRules.FREE, 8, SearchConfig.defaults());
		assertFalse(plain.stats().frontierTruncated());
		assertEquals(SearchResult.Status.REACHED, plain.status());
		assertEquals(2, plain.phase());
	}

	private static Set<MoveKind> withoutNewPassageDrivers() {
		EnumSet<MoveKind> kinds = EnumSet.noneOf(MoveKind.class);
		for (MoveKind k : MoveKind.values()) {
			if (k.category() != MoveKind.Category.NEW_PASSAGE) kinds.add(k);
		}
		return kinds;
	}

	/** 開闊平地上往正上方五格：墊高的驅動還沒有時要說缺驅動，不是無路。 */
	@Test
	void missingDriverIsNamedOnOpenGround() {
		SyntheticGrid g = new SyntheticGrid().ground(0, 0);
		Goal goal = new Goal.Block(0, 6, 0);
		RouteSearch.Tally[] tally = new RouteSearch.Tally[1];
		SearchResult res = route(g, goal, PathRules.FREE, 16, SearchConfig.defaults().withDrivers(withoutNewPassageDrivers()), tally);
		System.out.printf(Locale.ROOT, "[diagnose] status=%s missing=%s source=%s%n", res.status(), res.missingDrivers(), tally[0].source());

		assertEquals(SearchResult.Status.MISSING_DRIVER, res.status());
		assertTrue(res.missingDrivers().contains(MoveKind.PILLAR_UP), res.missingDrivers().toString());

		SearchResult all = route(g, goal, PathRules.FREE, 16, SearchConfig.defaults(), null);
		assertEquals(SearchResult.Status.REACHED, all.status());
		assertEquals(5, all.placeCount());
	}

	/**
	 * 一小片地板上一間挖不動、沒有門的房間。不准挖放時無路是查完的結論；准放但沒有材料時，
	 * 「多給材料到不到得了」在預算內查不完(可以一直往外搭)，照樣回報無路，但要帶著沒查完的記號。
	 */
	@Test
	void noPathSaysWhenTheFollowUpCheckDidNotFinish() {
		Cell bedrock = Cell.solid(Double.POSITIVE_INFINITY, false, false);
		SyntheticGrid g = new SyntheticGrid().floor(-3, -5, 15, 5, 0);
		g.fill(8, 0, -2, 12, 3, 2, bedrock);
		g.fill(9, 1, -1, 11, 2, 1, Cell.AIR_INDOOR);
		Goal goal = new Goal.Block(10, 1, 0);

		SearchResult walker = route(g, goal, PathRules.FREE.walkOnly(), 0, SearchConfig.defaults(), null);
		assertEquals(SearchResult.Status.NO_PATH, walker.status());
		assertFalse(walker.undiagnosed(), "只能走路時沒有什麼可以再補");

		SearchResult builder = route(g, goal, PathRules.FREE, 0, SearchConfig.defaults(), null);
		assertEquals(SearchResult.Status.NO_PATH, builder.status());
		assertTrue(builder.undiagnosed(), "多給材料的檢查沒查完要說出來");
		assertTrue(NavOutcome.fromSearch(1L, builder).detail().contains("could not tell"), NavOutcome.fromSearch(1L, builder).detail());
	}

	/**
	 * 量測：帶著鎬、允許挖掘({@code PathRules.FREE.places(false).approach(true)})走向未載入邊界前遇到單向落差時，
	 * 現行「回程一律用不挖不放({@code walkOnly})」與「改照任務自己的挖掘規則算回程」的差異(數據帶給使用者決定，不更動現行規則)。
	 */
	@Test
	void pickaxeApproachAtUnloadedBoundaryDropMeasurement() {
		PathRules withPickaxe = PathRules.FREE.places(false).approach(true);
		Goal pitGoal = new Goal.Block(5, -2, 0);
		Goal cliffGoal = new Goal.Block(31, -2, 0);

		// 1) 平台下三格深坑，坑底往東未載入：現行回程 walkOnly 不跳；若照任務規則允許挖掘，坑壁只有一格寬沒有階梯空間仍須墊腳或挖不出
		RouteSearch.Tally[] pitTally = new RouteSearch.Tally[1];
		SearchResult pitNow = route(platformAbovePit(), pitGoal, withPickaxe, 0, SearchConfig.defaults(), pitTally);
		SearchResult pitDigReturn = Pathfinder.find(platformAbovePit(), 3, -2, 0, new Goal.Block(0, 1, 0),
			withPickaxe.approach(false), 0, SearchConfig.defaults().withBudget(SearchConfig.DEFAULT_RETURN_BUDGET, 500));
		System.out.printf(Locale.ROOT,
			"[pickaxe-boundary] pit-only: now=%s steps=%d return_walk=%d | if-dig-return=%s nodes=%d brk=%d%n",
			pitNow.status(), pitNow.steps().size(), pitTally[0].returnTrip(),
			pitDigReturn.status(), pitDigReturn.stats().expandedNodes(), pitDigReturn.breakCount());
		assertEquals(SearchResult.Status.CHUNK_UNLOADED, pitNow.status());
		assertTrue(pitNow.steps().isEmpty());

		// 2) 三格高石崖(無坡)通往未載入邊界：現行 walkOnly 回程會讓帶鎬玩家停在崖上；改照挖掘規則算回程則可靠 DIG_ASCEND 挖階梯回崖上
		for (int rampAt : new int[]{60, -1}) {
			SyntheticGrid g = cliffBeforeTheBoundary(rampAt);
			RouteSearch.Tally[] cliffTally = new RouteSearch.Tally[1];
			SearchResult cliffNow = route(g, cliffGoal, withPickaxe, 0, SearchConfig.defaults(), cliffTally);
			PathStep lastNow = cliffNow.steps().isEmpty() ? null : cliffNow.steps().get(cliffNow.steps().size() - 1);
			// 若改照任務規則(允許挖掘、不允許放置)從崖底邊界 (29, -2, 0) 算回起點 (0, 1, 0)
			SearchResult digReturn = Pathfinder.find(g, 29, -2, 0, new Goal.Block(0, 1, 0),
				withPickaxe.approach(false), 0, SearchConfig.defaults().withBudget(SearchConfig.DEFAULT_RETURN_BUDGET, 500));
			System.out.printf(Locale.ROOT,
				"[pickaxe-boundary] cliff ramp=%d: now=%s steps=%d last=%s drop=%s return_walk=%d | if-dig-return=%s nodes=%d brk=%d phase=%d%n",
				rampAt, cliffNow.status(), cliffNow.steps().size(),
				lastNow == null ? "-" : lastNow.toX() + "," + lastNow.toY() + "," + lastNow.toZ(),
				dropsMoreThanOne(cliffNow), cliffTally[0].returnTrip(),
				digReturn.status(), digReturn.stats().expandedNodes(), digReturn.breakCount(), digReturn.phase());
			assertEquals(SearchResult.Status.PARTIAL, cliffNow.status());
			assertFalse(dropsMoreThanOne(cliffNow), "現行回程一律 walkOnly，帶鎬仍停在崖上");
			assertEquals(1, lastNow.toY());
		}
	}
}
