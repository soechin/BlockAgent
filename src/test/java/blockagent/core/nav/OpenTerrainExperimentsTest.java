package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 空曠地形的離線實驗：同一批合成地圖，比較幾種搜尋做法的結果與代價。
 * 每個場景的起點都在一片沒有邊界的平地上({@link SyntheticGrid#ground})，任何做法都碰不到邊。
 * 表格印在標準輸出，斷言只守「有現成通道時不挖放」與各做法已知成立的結果。
 */
class OpenTerrainExperimentsTest {
	/** 對照組「第一階段固定份額」的份額：整趟預算的一半。只在這裡當對照，不是產品行為。 */
	private static final int SHARE = SearchConfig.DEFAULT_TOTAL_BUDGET / 2;
	/** 反查最多做幾次正向展開。實驗參數，先給整趟預算的一半(正反各半)。 */
	private static final int REVERSE_BUDGET = SearchConfig.DEFAULT_TOTAL_BUDGET / 2;
	/** 往上兩段式的第二段最多展開幾個節點。實驗參數：6 個 tick 的配額。 */
	/** 回程搜尋(從停點不挖不放走回這一輪的起點)整趟最多展開幾個節點。實驗參數：4 個 tick 的配額。 */
	private static final int RETURN_BUDGET = 4 * SearchConfig.DEFAULT_PER_TICK_QUOTA;
	private static final int SECOND_PASS_BUDGET = 6 * SearchConfig.DEFAULT_PER_TICK_QUOTA;

	private record Scenario(String name, Supplier<SyntheticGrid> grid, Goal goal, PathRules rules, int scaffold,
							boolean hasPassage, int[] via) {
		Scenario(String name, Supplier<SyntheticGrid> grid, Goal goal, PathRules rules, int scaffold, boolean hasPassage) {
			this(name, grid, goal, rules, scaffold, hasPassage, null);
		}
	}

	private record Row(String status, int phase, int p1, int p2, int rev, int breaks, int places, int steps) {
		int total() {
			return p1 + p2 + rev;
		}

		int waitTicks() {
			return (total() + SearchConfig.DEFAULT_PER_TICK_QUOTA - 1) / SearchConfig.DEFAULT_PER_TICK_QUOTA;
		}

		static Row of(SearchResult r) {
			return new Row(r.status().name(), r.phase(), r.stats().phase1Expanded(), r.stats().phase2Expanded(), 0,
				r.breakCount(), r.placeCount(), r.steps().size());
		}
	}

	private static SyntheticGrid field() {
		return new SyntheticGrid().ground(0, 0);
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

	/** 地下 10 格一間 5×5、三格高的空房間，目標在房間地板上；正上方往下挖會從天花板掉進去。 */
	private static SyntheticGrid buriedHut() {
		return buriedHut(3);
	}

	/** 同上，房間高 {@code height} 格(地板都在同一層)。 */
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
		add(m, new Scenario("pillar_5", OpenTerrainExperimentsTest::field, new Goal.Block(3, 6, 0), free, 64, false));
		add(m, new Scenario("pillar_10", OpenTerrainExperimentsTest::field, new Goal.Block(0, 11, 0), free, 64, false));
		add(m, new Scenario("sealed_hut", OpenTerrainExperimentsTest::sealedHut, new Goal.Block(7, 1, 0), free, 0, false));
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
		add(m, new Scenario("terraces_mat_1", OpenTerrainExperimentsTest::twoTerraces, new Goal.Block(12, 5, 0), free, 1, false));
		add(m, new Scenario("terraces_mat_2", OpenTerrainExperimentsTest::twoTerraces, new Goal.Block(12, 5, 0), free, 2, false));
		add(m, new Scenario("house_sealed", () -> longHouse(-1), new Goal.Block(7, 1, 0), free, 0, false));
		add(m, new Scenario("plateau_small", () -> plateau(4), new Goal.Block(8, 4, 0), free, 64, false));
		add(m, new Scenario("plateau_large", () -> plateau(120), new Goal.Block(8, 4, 0), free, 64, false));
		return m;
	}

	private static void add(Map<String, Scenario> m, Scenario s) {
		m.put(s.name(), s);
	}

	// ---- 做法 ----

	/** 現行做法：預設設定。 */
	private static Row current(Scenario s, SyntheticGrid g) {
		return Row.of(Pathfinder.find(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults()));
	}

	/**
	 * 對照組：第一階段展開超過份額還沒結論，就改用剩下的預算直接做第二階段。
	 * 第一階段在份額內有結論(找到路、或搜完自己升級)時和現行做法相同。
	 */
	private static Row fixedShare(Scenario s, SyntheticGrid g, Row cur) {
		if (cur.p1() <= SHARE) return cur;
		SearchConfig rest = SearchConfig.defaults().withBudget(SearchConfig.DEFAULT_TOTAL_BUDGET - SHARE,
			SearchConfig.DEFAULT_PER_TICK_QUOTA);
		SearchResult r = new Pathfinder.Session(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), rest, false, true)
			.runToCompletion();
		return new Row(r.status().name(), 2, SHARE, r.stats().expandedNodes(), 0, r.breakCount(), r.placeCount(),
			r.steps().size());
	}

	/**
	 * 目標端反查加正向搜尋：正向先算一個 tick 的配額，還沒結論就從目標朝起點反查(最多 {@link #REVERSE_BUDGET} 次展開，
	 * 每次展開當成一個節點計入預算)。
	 * <ul>
	 * <li>反查證明不開闢新通道走不到：用剩下的預算直接做第二階段。</li>
	 * <li>反查走到起點：把反查串起來的正向移動從起點整條重查，過了就採用，狀態記成 {@code REACHED(rev)}；
	 * 沒過(例如材料不夠)就當成沒有結論，狀態後面加 {@code /X}。</li>
	 * <li>反查沒有結論：正向用剩下的預算照現行做法算，狀態後面加 {@code /U}。</li>
	 * </ul>
	 */
	private static Row reverseProbe(Scenario s, SyntheticGrid g, Row cur) {
		int firstTick = SearchConfig.DEFAULT_PER_TICK_QUOTA;
		if (cur.status().equals("REACHED") && cur.p1() <= firstTick) return cur;
		Goal.Block target = (Goal.Block) s.goal();
		ReverseProbe probe = new ReverseProbe(g, s.rules(), SearchConfig.defaults(), 0, 1, 0).guidedTowardStart();
		probe.addTarget(target, target.x(), target.y(), target.z());
		ReverseProbe.Verdict verdict = probe.run(REVERSE_BUDGET);
		int rest = SearchConfig.DEFAULT_TOTAL_BUDGET - firstTick - probe.work();
		SearchConfig restCfg = SearchConfig.defaults().withBudget(rest, SearchConfig.DEFAULT_PER_TICK_QUOTA);
		boolean rejected = false;
		if (verdict == ReverseProbe.Verdict.REACHES_START) {
			// 反查把材料當成夠用：路線從起點整條重查，過了才採用，不過就當成沒有結論
			List<PathStep> path = probe.pathFromStart();
			if (PathValidator.isValid(g, path, s.rules(), SearchConfig.defaults(), s.scaffold())) {
				PathStep last = path.get(path.size() - 1);
				assertTrue(ActionRules.reaches(s.goal(), g.cell(last.toX(), last.toY(), last.toZ()), last.toX(), last.toY(), last.toZ()),
					s.name() + "：反查的路線要停在目標");
				if (s.via() != null) {
					assertTrue(path.stream().anyMatch(st -> st.toX() == s.via()[0] && st.toY() == s.via()[1] && st.toZ() == s.via()[2]),
						s.name() + "：反查的路線要穿過門口");
				}
				int breaks = path.stream().mapToInt(PathStep::breakCount).sum();
				int places = path.stream().mapToInt(PathStep::placeCount).sum();
				return new Row("REACHED(rev)", 1, firstTick, 0, probe.work(), breaks, places, path.size());
			}
			rejected = true;
		}
		if (rejected || verdict == ReverseProbe.Verdict.UNDECIDED) {
			SearchResult r = Pathfinder.find(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(),
				SearchConfig.defaults().withBudget(SearchConfig.DEFAULT_TOTAL_BUDGET - probe.work(), SearchConfig.DEFAULT_PER_TICK_QUOTA));
			return new Row(r.status().name() + (rejected ? "/X" : "/U"), r.phase(), r.stats().phase1Expanded(), r.stats().phase2Expanded(),
				probe.work(), r.breakCount(), r.placeCount(), r.steps().size());
		}
		SearchResult r = new Pathfinder.Session(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), restCfg, false, true)
			.runToCompletion();
		return new Row(r.status().name(), 2, firstTick, r.stats().expandedNodes(), probe.work(), r.breakCount(),
			r.placeCount(), r.steps().size());
	}

	@Test
	void compareSearchStrategiesOnOpenTerrain() {
		List<String> lines = new ArrayList<>();
		lines.add(String.format(Locale.ROOT, "%-16s %-12s %-18s %5s %7s %7s %6s %5s %4s %4s",
			"scenario", "arm", "status", "phase", "p1", "p2", "rev", "wait", "brk", "plc"));
		for (Scenario s : scenarios().values()) {
			SyntheticGrid g = s.grid().get();
			Row cur = current(s, g);
			Row share = fixedShare(s, g, cur);
			lines.add(line(s, "current", cur));
			lines.add(line(s, "fixed_share", share));
			Row reverse = reverseProbe(s, g, cur);
			lines.add(line(s, "reverse", reverse));

			if (s.hasPassage()) {
				assertEquals(0, cur.breaks() + cur.places(), s.name() + "：現行做法有門時不該挖放");
				assertEquals(0, reverse.breaks() + reverse.places(), s.name() + "：反查有門時不該挖放");
			}
		}
		lines.forEach(System.out::println);
		assertTrue(lines.size() > 1);
	}

	// ---- 第二階段的估計值 ----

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

	/**
	 * 垂直距離照施工算：往上每格算一次原地墊高，往下每格算一次往下挖。
	 * {@code breakTicks} 是往下挖每格另外加的挖掘時間：給 0 就是不含挖掘時間(那要看材質)。
	 */
	private static Pathfinder.HeuristicOverride constructionVertical(Goal.Block goal, PathRules rules, double breakTicks) {
		double up = NavCosts.JUMP_UP_EXTRA_TICKS + NavCosts.placeExtraTicks(rules.cheapScaffold());
		double down = NavCosts.STEP_DOWN_EXTRA_TICKS + NavCosts.BREAK_PENALTY_TICKS + breakTicks;
		double flat = NavCosts.flatOneBlockTicks(rules.sprints());
		return (x, y, z, base) -> {
			int ax = Math.abs(goal.x() - x), az = Math.abs(goal.z() - z);
			double horizontal = (Math.max(ax, az) + (NavCosts.DIAGONAL_FACTOR - 1.0) * Math.min(ax, az)) * flat;
			int dy = goal.y() - y;
			return horizontal + (dy > 0 ? dy * up : -dy * down);
		};
	}

	/**
	 * 垂直距離照施工算，往下挖的時間照目標那一柱的實際材質累計：地層通常是水平的，目標那一柱每一層的材質可以代表附近。
	 * 那一層本來就是空的就只算走下一階。{@code downWeight} 大於 1 時往下的部分刻意高估，換取少展開。
	 */
	private static Pathfinder.HeuristicOverride constructionByGoalColumn(NavGrid g, Goal.Block goal, PathRules rules, int topY,
																	   double downWeight) {
		double up = NavCosts.JUMP_UP_EXTRA_TICKS + NavCosts.placeExtraTicks(rules.cheapScaffold());
		double flat = NavCosts.flatOneBlockTicks(rules.sprints());
		// downTo[i]：從站位高度 goal.y + i 往下挖到 goal.y 的成本
		double[] downTo = new double[Math.max(1, topY - goal.y() + 1)];
		for (int i = 1; i < downTo.length; i++) {
			Cell c = g.cell(goal.x(), goal.y() + i - 1, goal.z());
			double step = NavCosts.STEP_DOWN_EXTRA_TICKS;
			if (c.isKnown() && !c.passable()) step += NavCosts.BREAK_PENALTY_TICKS + c.breakTicks();
			downTo[i] = downTo[i - 1] + step;
		}
		return (x, y, z, base) -> {
			int ax = Math.abs(goal.x() - x), az = Math.abs(goal.z() - z);
			double horizontal = (Math.max(ax, az) + (NavCosts.DIAGONAL_FACTOR - 1.0) * Math.min(ax, az)) * flat;
			int dy = goal.y() - y;
			if (dy >= 0) return horizontal + dy * up;
			return horizontal + downWeight * downTo[Math.min(-dy, downTo.length - 1)];
		};
	}

	private static SearchResult phaseTwo(Scenario s, SyntheticGrid g, int budget, Pathfinder.HeuristicOverride h) {
		SearchConfig cfg = SearchConfig.defaults().withBudget(budget, budget);
		return new Pathfinder.Session(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), cfg, false, true, h).runToCompletion();
	}

	@Test
	void comparePhaseTwoHeuristics() {
		Map<String, Scenario> all = scenarios();
		List<Scenario> picked = new ArrayList<>();
		for (String name : List.of("pillar_5", "pillar_10", "dig_down_5", "dig_down_10", "sealed_hut", "house_sealed",
			"plateau_small", "plateau_large")) {
			picked.add(all.get(name));
		}
		picked.add(new Scenario("dig_down_20", () -> thickGround(40), new Goal.Block(0, -19, 0), PathRules.FREE, 0, false));
		picked.add(new Scenario("pillar_20", OpenTerrainExperimentsTest::field, new Goal.Block(0, 21, 0), PathRules.FREE, 64, false));
		picked.add(new Scenario("dig_down_40", () -> thickGround(60), new Goal.Block(0, -39, 0), PathRules.FREE, 0, false));
		picked.add(new Scenario("dig_down_100", () -> thickGround(120), new Goal.Block(0, -99, 0), PathRules.FREE, 0, false));
		picked.add(new Scenario("dig_soft_top", () -> layered(5.0, 15.0), new Goal.Block(0, -29, 0), PathRules.FREE, 0, false));
		picked.add(new Scenario("dig_hard_top", () -> layered(30.0, 15.0), new Goal.Block(0, -29, 0), PathRules.FREE, 0, false));
		picked.add(new Scenario("dig_hard_deep", () -> layered(5.0, 30.0), new Goal.Block(0, -29, 0), PathRules.FREE, 0, false));
		picked.add(new Scenario("dig_into_hut", OpenTerrainExperimentsTest::buriedHut, new Goal.Block(0, -9, 0), PathRules.FREE, 0, false));
		picked.add(new Scenario("dig_diag_20", () -> thickGround(60), new Goal.Block(30, -19, 10), PathRules.FREE, 0, false));
		picked.add(new Scenario("hill_bridge_2", () -> hillBesideTarget(6), new Goal.Block(1, 7, 0), PathRules.FREE, 64, false));
		picked.add(new Scenario("hill_bridge_4", () -> hillBesideTarget(6), new Goal.Block(3, 7, 0), PathRules.FREE, 64, false));

		int budget = SearchConfig.DEFAULT_TOTAL_BUDGET;
		// 完整搜尋的對照預算：再大記憶體會不夠，算不完的場景就沒有最佳成本可比
		int huge = 200_000;
		System.out.printf(Locale.ROOT, "%-14s %-13s %-17s %8s %9s %6s %4s %4s%n",
			"scenario", "heuristic", "status", "nodes", "cost", "ratio", "brk", "plc");
		for (Scenario s : picked) {
			SyntheticGrid g = s.grid().get();
			SearchResult best = phaseTwo(s, g, huge, null);
			double optimum = best.status() == SearchResult.Status.REACHED ? best.totalCost() : Double.NaN;
			printPhaseTwo(s, "full_search", best, optimum);
			Goal.Block goal = (Goal.Block) s.goal();
			Map<String, Pathfinder.HeuristicOverride> arms = new LinkedHashMap<>();
			arms.put("current", null);
			arms.put("construction", constructionVertical(goal, s.rules(), 0.0));
			// 挖掘時間用起點腳下那一塊的當代表
			Cell underStart = g.cell(0, 0, 0);
			arms.put("constr_floor", constructionVertical(goal, s.rules(), underStart.passable() ? 0.0 : underStart.breakTicks()));
			arms.put("constr_column", constructionByGoalColumn(g, goal, s.rules(), 8, 1.0));
			arms.put("column_dn1.5", constructionByGoalColumn(g, goal, s.rules(), 8, 1.5));
			Pathfinder.HeuristicOverride construction = constructionVertical(goal, s.rules(), 0.0);
			arms.put("constr_x1.5", (x, y, z, base) -> construction.estimate(x, y, z, base) * 1.5);
			arms.put("weight_5", (x, y, z, base) -> base * 5.0);
			for (Map.Entry<String, Pathfinder.HeuristicOverride> arm : arms.entrySet()) {
				printPhaseTwo(s, arm.getKey(), phaseTwo(s, g, budget, arm.getValue()), optimum);
			}
		}
	}

	private static void printPhaseTwo(Scenario s, String arm, SearchResult r, double optimum) {
		boolean reached = r.status() == SearchResult.Status.REACHED;
		System.out.printf(Locale.ROOT, "%-14s %-13s %-17s %8d %9.1f %6.2f %4d %4d%n",
			s.name(), arm, r.status(), r.stats().expandedNodes(), reached ? r.totalCost() : Double.NaN,
			reached ? r.totalCost() / optimum : Double.NaN, r.breakCount(), r.placeCount());
	}

	// ---- 預算用完時先走近 ----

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
	 * 起點在一片鋪了半磚的高台上(站面比地面高一格半)，目標在地面一道沒有門的三格圍牆後面。
	 * 走下高台只差一格，但一格半跳不回去：只擋「超過一格的墜落」擋不住，要靠回程檢查。
	 */
	private static SyntheticGrid slabLedge() {
		SyntheticGrid g = field();
		g.fill(-20, 1, -20, 5, 1, 20, Cell.solid(15.0, true, false));
		for (int x = -20; x <= 5; x++) {
			for (int z = -20; z <= 20; z++) g.bottomSlab(x, 2, z);
		}
		g.fill(10, 1, -190, 10, 3, 190, Cell.solid(15.0, true, true));
		return g;
	}

	/** 同 {@link #slabLedge()}，高台邊多一塊墊腳的方塊：走下去的那一步反走不通，但繞三格就上得來。 */
	private static SyntheticGrid slabLedgeWithStairs() {
		SyntheticGrid g = slabLedge();
		g.set(6, 1, 3, Cell.solid(15.0, true, true));
		return g;
	}

	/** 從這一步的終點，不挖不放能不能一步走回它的起點。 */
	private static boolean canStepBack(NavGrid g, PathStep step) {
		List<PathStep> out = new ArrayList<>();
		ActionRules.expand(g, PathRules.FREE.walkOnly(), SearchConfig.defaults(), step.toX(), step.toY(), step.toZ(), 0, 0,
			false, false, SearchConfig.defaults().enabledDrivers(), new ActionRules.Rejections(), out);
		for (PathStep back : out) {
			if (back.toX() == step.fromX() && back.toY() == step.fromY() && back.toZ() == step.fromZ()) return true;
		}
		return false;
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

	/**
	 * 預算用完時挑一段路先走近，走到後從那裡重新找路，直到抵達、沒有部分路徑或沒有更靠近為止。
	 * 每一輪記下停在哪裡、估計值剩幾成、這段路挖放了幾格、有沒有超過一格的墜落，以及從停點走不走得回這一輪的起點。
	 */
	@Test
	void approachWhenBudgetRunsOut() {
		List<Approach> cases = List.of(
			new Approach("plateau_far", () -> plateau(120), -60, 1, 0, new Goal.Block(8, 4, 0)),
			new Approach("house_door_100", () -> longHouse(100), 0, 1, 0, new Goal.Block(7, 1, 0)),
			new Approach("house_back_100", () -> houseWithBackDoor(100), 0, 1, 0, new Goal.Block(7, 1, 0)),
			new Approach("pit_on_the_way", OpenTerrainExperimentsTest::pitOnTheWay, 0, 1, 0, new Goal.Block(12, -2, 0)),
			new Approach("mine_below", OpenTerrainExperimentsTest::mineBelowStoreroom, 0, -5, 0, new Goal.Block(0, 1, 0)),
			new Approach("slab_ledge", OpenTerrainExperimentsTest::slabLedge, 0, 2, 0, new Goal.Block(12, 1, 0)),
			new Approach("slab_ledge_stairs", OpenTerrainExperimentsTest::slabLedgeWithStairs, 0, 2, 0, new Goal.Block(12, 1, 0)));
		for (boolean safe : new boolean[]{false, true}) {
			System.out.println(safe ? "== 停點：不挖放、不墜落、比出發時更近，挑離目標最近的 ==" : "== 停點：現行規則 ==");
			approachRounds(cases, safe);
		}
	}

	private static void approachRounds(List<Approach> cases, boolean safe) {
		SearchConfig cfg = SearchConfig.defaults().withPartial(true, false);
		SearchConfig back = SearchConfig.defaults().withDiagnosticRelaxation(false);
		System.out.printf(Locale.ROOT, "%-18s %5s %-17s %6s %-14s %6s %5s %4s %4s %5s %6s %6s %6s %-9s %-12s%n",
			"scenario", "round", "status", "nodes", "stop", "h_left", "steps", "brk", "plc", "falls", "revOK", "checks", "search", "how",
			"adopted");
		for (Approach a : cases) {
			SyntheticGrid g = a.grid().get();
			int x = a.sx(), y = a.sy(), z = a.sz();
			double h0 = Heuristic.estimate(a.goal(), x, y, z, true);
			int returnLeft = RETURN_BUDGET;
			for (int round = 1; round <= 5; round++) {
				Pathfinder.Session session = Pathfinder.start(g, x, y, z, a.goal(), PathRules.FREE, 64, cfg);
				session.safeApproachStops = safe;
				SearchResult r = session.runToCompletion();
				List<PathStep> steps = r.steps();
				if (steps.isEmpty()) {
					System.out.printf(Locale.ROOT, "%-18s %5d %-17s %6d %-14s%n", a.name(), round, r.status(),
						r.stats().expandedNodes(), "-");
					break;
				}
				PathStep last = steps.get(steps.size() - 1);
				double before = Heuristic.estimate(a.goal(), x, y, z, true);
				double after = Heuristic.estimate(a.goal(), last.toX(), last.toY(), last.toZ(), true);
				long falls = steps.stream().filter(st -> st.fromY() - st.toY() > 1).count();
				// 先沿這段路一步一步問：從下一個站位能不能不挖不放走回上一個站位
				int reversible = 0;
				while (reversible < steps.size() && canStepBack(g, steps.get(reversible))) reversible++;
				int checks = Math.min(steps.size(), reversible + 1);
				int searched = 0;
				String how = "-";
				int keep = steps.size();
				if (safe && r.status() == SearchResult.Status.PARTIAL) {
					if (reversible == steps.size()) {
						how = "walk-back";
					} else {
						// 有一步反走不通：從停點另找回程，額度整趟共用；找不到就停在已經驗證過的地方
						boolean found = false;
						if (returnLeft > 0) {
							SearchResult ret = Pathfinder.find(g, last.toX(), last.toY(), last.toZ(), new Goal.Block(x, y, z),
								PathRules.FREE.walkOnly(), 0, back.withBudget(returnLeft, returnLeft));
							searched = ret.stats().expandedNodes();
							returnLeft -= searched;
							found = ret.status() == SearchResult.Status.REACHED;
						}
						how = found ? "search" : "verified";
						if (!found) keep = reversible;
					}
				}
				PathStep stop = keep == 0 ? null : steps.get(keep - 1);
				double adopted = stop == null ? before : Heuristic.estimate(a.goal(), stop.toX(), stop.toY(), stop.toZ(), true);
				System.out.printf(Locale.ROOT, "%-18s %5d %-17s %6d %-14s %5.0f%% %5d %4d %4d %5d %6d %6d %6d %-9s %-12s%n",
					a.name(), round, r.status(), r.stats().expandedNodes(),
					last.toX() + "," + last.toY() + "," + last.toZ(), 100.0 * after / h0, steps.size(),
					r.breakCount(), r.placeCount(), falls, reversible, checks, searched, how,
					stop == null ? "stay" : stop.toX() + "," + stop.toY() + "," + stop.toZ());
				if (r.status() != SearchResult.Status.PARTIAL || stop == null || adopted >= before) break;
				x = stop.toX();
				y = stop.toY();
				z = stop.toZ();
			}
		}
	}

	/** 反查照每 tick 的配額分次做：每一次不超過配額、結論和一次做完相同，並量每 tick 實際花多久。 */
	@Test
	void reverseProbeRunsInTickSizedSlices() {
		Scenario s = scenarios().get("house_door_150");
		SyntheticGrid g = s.grid().get();
		Goal.Block target = (Goal.Block) s.goal();
		ReverseProbe whole = new ReverseProbe(g, s.rules(), SearchConfig.defaults(), 0, 1, 0).guidedTowardStart();
		whole.addTarget(target, target.x(), target.y(), target.z());
		assertEquals(ReverseProbe.Verdict.REACHES_START, whole.run(REVERSE_BUDGET));

		for (int quota : new int[]{SearchConfig.DEFAULT_PER_TICK_QUOTA, 250, 150}) {
			double worstMs = 0.0, totalMs = 0.0;
			int ticks = 0;
			ReverseProbe sliced = null;
			// 第一輪讓 JIT 暖機，只記第二輪
			for (int pass = 0; pass < 2; pass++) {
				sliced = new ReverseProbe(g, s.rules(), SearchConfig.defaults(), 0, 1, 0).guidedTowardStart();
				sliced.addTarget(target, target.x(), target.y(), target.z());
				worstMs = 0.0;
				totalMs = 0.0;
				ticks = 0;
				ReverseProbe.Verdict verdict = ReverseProbe.Verdict.UNDECIDED;
				while (verdict == ReverseProbe.Verdict.UNDECIDED && sliced.work() < REVERSE_BUDGET) {
					int before = sliced.work();
					long t0 = System.nanoTime();
					verdict = sliced.run(quota);
					double ms = (System.nanoTime() - t0) / 1_000_000.0;
					assertTrue(sliced.work() - before <= quota + 1, "一次不能超過配額：" + (sliced.work() - before));
					worstMs = Math.max(worstMs, ms);
					totalMs += ms;
					ticks++;
				}
				assertEquals(ReverseProbe.Verdict.REACHES_START, verdict);
			}
			assertEquals(whole.work(), sliced.work());
			assertEquals(whole.costFromStart(), sliced.costFromStart(), 1e-9);
			System.out.printf(Locale.ROOT, "[slices] reverse quota=%d ticks=%d avg=%.2fms worst=%.2fms%n",
				quota, ticks, totalMs / ticks, worstMs);
		}

		// 對照：正向搜尋同一張圖每 tick 花多久
		Pathfinder.Session forward = Pathfinder.start(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults());
		double forwardWorst = 0.0, forwardTotal = 0.0;
		int forwardTicks = 0;
		while (!forward.isDone()) {
			long t0 = System.nanoTime();
			forward.step(SearchConfig.DEFAULT_PER_TICK_QUOTA);
			double ms = (System.nanoTime() - t0) / 1_000_000.0;
			forwardWorst = Math.max(forwardWorst, ms);
			forwardTotal += ms;
			forwardTicks++;
		}
		System.out.printf(Locale.ROOT, "[slices] forward quota=%d ticks=%d avg=%.2fms worst=%.2fms%n",
			SearchConfig.DEFAULT_PER_TICK_QUOTA, forwardTicks, forwardTotal / forwardTicks, forwardWorst);
	}

	/**
	 * 「目標那一柱」再補上空腔的落地判斷：鑿開頂板會掉進空腔，落差超過摔落上限時不能直接掉下去，
	 * 要在旁邊多挖才下得去。超過上限的那幾層，每層算兩次破壞(挖階梯下一層要挖兩格)。
	 */
	private static Pathfinder.HeuristicOverride columnWithCavities(NavGrid g, Goal.Block goal, PathRules rules, int topY) {
		double up = NavCosts.JUMP_UP_EXTRA_TICKS + NavCosts.placeExtraTicks(rules.cheapScaffold());
		double flat = NavCosts.flatOneBlockTicks(rules.sprints());
		int maxFall = rules.maxFall() > 0 ? rules.maxFall() : NavCosts.DEFAULT_MAX_FALL;
		int levels = Math.max(1, topY - goal.y() + 1);
		double[] step = new double[levels];
		int airRun = 0;
		for (int i = 1; i < levels; i++) {
			// 第 i 層：從站位高度 goal.y + i 下到 goal.y + i - 1，要處理的是腳下 goal.y + i - 1 那一格
			Cell c = g.cell(goal.x(), goal.y() + i - 1, goal.z());
			boolean solid = c.isKnown() && !c.passable();
			if (!solid) {
				airRun++;
				step[i] = NavCosts.STEP_DOWN_EXTRA_TICKS;
				continue;
			}
			double dig = NavCosts.BREAK_PENALTY_TICKS + c.breakTicks();
			step[i] = NavCosts.STEP_DOWN_EXTRA_TICKS + dig;
			// 這一格是空腔的頂板：鑿開後的落差是空腔高度加一
			int over = airRun + 1 - maxFall;
			for (int k = 1; k <= over && i - k >= 1; k++) step[i - k] += 2.0 * dig;
			airRun = 0;
		}
		double[] downTo = new double[levels];
		for (int i = 1; i < levels; i++) downTo[i] = downTo[i - 1] + step[i];
		return (x, y, z, base) -> {
			int ax = Math.abs(goal.x() - x), az = Math.abs(goal.z() - z);
			double horizontal = (Math.max(ax, az) + (NavCosts.DIAGONAL_FACTOR - 1.0) * Math.min(ax, az)) * flat;
			int dy = goal.y() - y;
			if (dy >= 0) return horizontal + dy * up;
			return horizontal + downTo[Math.min(-dy, downTo.length - 1)];
		};
	}

	@Test
	void digIntoCavities() {
		PathRules free = PathRules.FREE;
		PathRules deepFall = new PathRules(true, true, true, 5, false, false);
		List<Scenario> picked = new ArrayList<>();
		for (int height : new int[]{2, 3, 4, 6}) {
			picked.add(new Scenario("room_h" + height, () -> buriedHut(height), new Goal.Block(0, -9, 0), free, 0, false));
		}
		picked.add(new Scenario("room_h3_fall5", () -> buriedHut(3), new Goal.Block(0, -9, 0), deepFall, 0, false));
		picked.add(new Scenario("room_h3_corner", () -> buriedHut(3), new Goal.Block(2, -9, 2), free, 0, false));
		picked.add(new Scenario("dig_diag_20", () -> thickGround(60), new Goal.Block(30, -19, 10), free, 0, false));
		picked.add(new Scenario("dig_soft_top", () -> layered(5.0, 15.0), new Goal.Block(0, -29, 0), free, 0, false));
		picked.add(new Scenario("dig_hard_deep", () -> layered(5.0, 30.0), new Goal.Block(0, -29, 0), free, 0, false));
		picked.add(new Scenario("dig_down_100", () -> thickGround(120), new Goal.Block(0, -99, 0), free, 0, false));

		System.out.printf(Locale.ROOT, "%-14s %-13s %-17s %8s %9s %6s %4s %4s%n",
			"scenario", "heuristic", "status", "nodes", "cost", "ratio", "brk", "plc");
		for (Scenario s : picked) {
			SyntheticGrid g = s.grid().get();
			SearchResult best = phaseTwo(s, g, 200_000, null);
			double optimum = best.status() == SearchResult.Status.REACHED ? best.totalCost() : Double.NaN;
			printPhaseTwo(s, "full_search", best, optimum);
			Goal.Block goal = (Goal.Block) s.goal();
			printPhaseTwo(s, "constr_column", phaseTwo(s, g, SearchConfig.DEFAULT_TOTAL_BUDGET,
				constructionByGoalColumn(g, goal, s.rules(), 8, 1.0)), optimum);
			printPhaseTwo(s, "with_cavity", phaseTwo(s, g, SearchConfig.DEFAULT_TOTAL_BUDGET,
				columnWithCavities(g, goal, s.rules(), 8)), optimum);
		}
	}

	/**
	 * 往上兩段式：先照施工算找到第一條路，再用現行估計值乘 5、最多 {@link #SECOND_PASS_BUDGET} 個節點找一次，
	 * 找到更便宜的就換。量多等幾個 tick、省下幾格材料。
	 */
	@Test
	void twoPassWhenBuildingUp() {
		Map<String, Scenario> all = scenarios();
		List<Scenario> picked = new ArrayList<>();
		for (String name : List.of("pillar_5", "pillar_10", "plateau_small", "plateau_large")) picked.add(all.get(name));
		PathRules free = PathRules.FREE;
		picked.add(new Scenario("pillar_20", OpenTerrainExperimentsTest::field, new Goal.Block(0, 21, 0), free, 64, false));
		picked.add(new Scenario("hill_bridge_2", () -> hillBesideTarget(6), new Goal.Block(1, 7, 0), free, 64, false));
		picked.add(new Scenario("hill_bridge_4", () -> hillBesideTarget(6), new Goal.Block(3, 7, 0), free, 64, false));
		picked.add(new Scenario("hill_bridge_6", () -> hillBesideTarget(6), new Goal.Block(5, 7, 0), free, 64, false));
		picked.add(new Scenario("hill12_bridge2", () -> hillBesideTarget(12), new Goal.Block(1, 13, 0), free, 64, false));

		System.out.printf(Locale.ROOT, "%-15s | %6s %7s %4s %4s | %-17s %6s %7s %4s %4s | %-6s %5s%n",
			"scenario", "nodes1", "cost1", "brk", "plc", "pass2", "nodes2", "cost2", "brk", "plc", "taken", "ticks");
		for (Scenario s : picked) {
			SyntheticGrid g = s.grid().get();
			Goal.Block goal = (Goal.Block) s.goal();
			SearchResult first = phaseTwo(s, g, SearchConfig.DEFAULT_TOTAL_BUDGET, constructionVertical(goal, s.rules(), 0.0));
			SearchResult second = phaseTwo(s, g, SECOND_PASS_BUDGET, (x, y, z, base) -> base * 5.0);
			boolean secondWins = second.status() == SearchResult.Status.REACHED
				&& (first.status() != SearchResult.Status.REACHED || second.totalCost() < first.totalCost() - 1e-6);
			int extraTicks = (second.stats().expandedNodes() + SearchConfig.DEFAULT_PER_TICK_QUOTA - 1) / SearchConfig.DEFAULT_PER_TICK_QUOTA;
			System.out.printf(Locale.ROOT, "%-15s | %6d %7.1f %4d %4d | %-17s %6d %7.1f %4d %4d | %-6s %5d%n",
				s.name(), first.stats().expandedNodes(), first.totalCost(), first.breakCount(), first.placeCount(),
				second.status(), second.stats().expandedNodes(),
				second.status() == SearchResult.Status.REACHED ? second.totalCost() : Double.NaN,
				second.breakCount(), second.placeCount(), secondWins ? "second" : "first", extraTicks);
		}
	}

	/** 一道很長的天然材質圍牆，高 {@code height} 格，缺口(門)開在沿牆 {@code gateAt} 格的地方。目標就在牆後。 */
	private static SyntheticGrid wallWithGate(int height, int gateAt) {
		SyntheticGrid g = field();
		g.fill(5, 1, -190, 5, height, 190, Cell.solid(15.0, true, true));
		for (int y = 1; y <= height; y++) g.set(5, y, gateAt, Cell.AIR);
		return g;
	}

	/** 現況：圍牆有門時，搜尋走門還是翻牆、拆牆。 */
	@Test
	void wallsWithAGateFarAway() {
		System.out.printf(Locale.ROOT, "%-16s %-17s %5s %6s %6s %5s %4s %4s %-5s%n",
			"scenario", "status", "phase", "p1", "p2", "steps", "brk", "plc", "gate");
		for (int height : new int[]{2, 3}) {
			for (int gate : new int[]{5, 10, 20, 40, 100}) {
				SyntheticGrid g = wallWithGate(height, gate);
				SearchResult r = Pathfinder.find(g, 0, 1, 0, new Goal.Block(7, 1, 0), PathRules.FREE, 64, SearchConfig.defaults());
				boolean throughGate = r.steps().stream().anyMatch(st -> st.toX() == 5 && st.toZ() == gate);
				System.out.printf(Locale.ROOT, "%-16s %-17s %5d %6d %6d %5d %4d %4d %-5s%n",
					"wall" + height + "_gate_" + gate, r.status(), r.phase(), r.stats().phase1Expanded(),
					r.stats().phase2Expanded(), r.steps().size(), r.breakCount(), r.placeCount(), throughGate ? "yes" : "no");
			}
		}
	}

	// ---- 沿障礙物優先 ----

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
	 * 每個站位都貼著牆，用來看「沿障礙物優先」在到處都是牆的地方會不會亂走。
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

	/** 站位旁邊有沒有兩格高都擋住的東西(牆、樹幹、崖壁)。 */
	private static boolean besideObstacle(NavGrid g, int x, int y, int z) {
		int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		for (int[] d : dirs) {
			Cell feet = g.cell(x + d[0], y, z + d[1]);
			Cell head = g.cell(x + d[0], y + 1, z + d[1]);
			if (feet.isKnown() && head.isKnown() && !feet.passable() && !head.passable()) return true;
		}
		return false;
	}

	/**
	 * 沿著障礙物走的步驟提前展開。{@code keep} 是這種步驟的成本在排序上還算幾成；
	 * 給 0 時連「離目標變遠」也不算，沿牆走在排序上完全免費。
	 */
	private static Pathfinder.StepBias followObstacles(NavGrid g, double keep) {
		return (st, hFrom, hTo) -> {
			if (!st.changes().isEmpty()) return 0.0;
			if (!besideObstacle(g, st.fromX(), st.fromY(), st.fromZ()) || !besideObstacle(g, st.toX(), st.toY(), st.toZ())) return 0.0;
			double advance = (1.0 - keep) * st.costTicks();
			if (keep == 0.0) advance += Math.max(0.0, hTo - hFrom);
			return advance;
		};
	}

	@Test
	void followObstaclesFirst() {
		PathRules free = PathRules.FREE;
		Goal.Block behind = new Goal.Block(7, 1, 0);
		List<Scenario> picked = new ArrayList<>();
		picked.add(new Scenario("wall3_gate_100", () -> wallWithGate(3, 100), behind, free, 0, true, new int[]{5, 1, 100}));
		picked.add(new Scenario("wall3_gate_-100", () -> wallWithGate(3, -100), behind, free, 0, true, new int[]{5, 1, -100}));
		picked.add(new Scenario("wall3_gate_40", () -> wallWithGate(3, 40), behind, free, 0, true, new int[]{5, 1, 40}));
		picked.add(new Scenario("wall2_gate_40", () -> wallWithGate(2, 40), behind, free, 64, true, new int[]{5, 1, 40}));
		picked.add(new Scenario("compound_corner", OpenTerrainExperimentsTest::compoundWithSideGate, behind, free, 0, true, new int[]{30, 1, 60}));
		picked.add(new Scenario("gate_unloaded", OpenTerrainExperimentsTest::wallWithUnloadedGate, behind, free, 0, true));
		picked.add(new Scenario("house_door_100", () -> longHouse(100), behind, free, 0, true, new int[]{5, 1, 100}));
		picked.add(new Scenario("plain_60", OpenTerrainExperimentsTest::field, new Goal.Block(60, 1, 20), free, 0, true));
		picked.add(new Scenario("forest_60", OpenTerrainExperimentsTest::forest, new Goal.Block(60, 1, 20), free, 0, true));
		picked.add(new Scenario("plateau_large", () -> plateau(120), new Goal.Block(8, 4, 0), free, 64, false));
		picked.add(new Scenario("wall2_gate_150", () -> wallWithGate(2, 150), behind, free, 64, true, new int[]{5, 1, 150}));
		picked.add(new Scenario("parallel_wall", OpenTerrainExperimentsTest::wallBesideTheWay, new Goal.Block(60, 1, 0), free, 0, true));
		picked.add(new Scenario("maze_41", () -> maze(41, 11), new Goal.Block(80, 1, 80), free, 0, true));
		picked.add(new Scenario("maze_41_b", () -> maze(41, 23), new Goal.Block(80, 1, 40), free, 0, true));

		System.out.printf(Locale.ROOT, "%-16s %-11s %-17s %5s %6s %5s %5s %8s %6s %4s %4s %-4s%n",
			"scenario", "arm", "status", "phase", "nodes", "wait", "steps", "cost", "ratio", "brk", "plc", "gate");
		for (Scenario s : picked) {
			SyntheticGrid g = s.grid().get();
			SearchResult best = Pathfinder.find(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(),
				SearchConfig.defaults().withBudget(150_000, 150_000));
			double optimum = best.status() == SearchResult.Status.REACHED ? best.totalCost() : Double.NaN;
			Map<String, Pathfinder.StepBias> arms = new LinkedHashMap<>();
			arms.put("current", null);
			arms.put("follow_0.25", followObstacles(g, 0.25));
			arms.put("follow_free", followObstacles(g, 0.0));
			for (Map.Entry<String, Pathfinder.StepBias> arm : arms.entrySet()) {
				Pathfinder.Session session = Pathfinder.start(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults());
				session.stepBias = arm.getValue();
				SearchResult r = session.runToCompletion();
				boolean reached = r.status() == SearchResult.Status.REACHED;
				boolean gate = s.via() != null && r.steps().stream()
					.anyMatch(st -> st.toX() == s.via()[0] && st.toY() == s.via()[1] && st.toZ() == s.via()[2]);
				int nodes = r.stats().expandedNodes();
				System.out.printf(Locale.ROOT, "%-16s %-11s %-17s %5d %6d %5d %5d %8.1f %6.2f %4d %4d %-4s%n",
					s.name(), arm.getKey(), r.status(), r.phase(), nodes,
					(nodes + SearchConfig.DEFAULT_PER_TICK_QUOTA - 1) / SearchConfig.DEFAULT_PER_TICK_QUOTA, r.steps().size(),
					reached ? r.totalCost() : Double.NaN, reached ? r.totalCost() / optimum : Double.NaN,
					r.breakCount(), r.placeCount(), s.via() == null ? "-" : gate ? "yes" : "no");
			}
		}
	}

	// ---- 翻過去還是爬上去 ----

	/** 墊腳跨上去之後，幾步之內又落回原來的高度，就算是「翻過去」而不是「爬上去」。實驗參數。 */
	private static final int CROSSING_LOOKAHEAD = 8;

	/** 路線裡有沒有「墊一格跨上去、沒幾步又下到原來的高度」的一段。 */
	private static boolean crossesOver(List<PathStep> steps) {
		for (int i = 0; i < steps.size(); i++) {
			PathStep up = steps.get(i);
			if (up.scaffoldUsed() == 0 || up.toY() <= up.fromY()) continue;
			for (int k = i + 1; k < steps.size() && k <= i + CROSSING_LOOKAHEAD; k++) {
				if (steps.get(k).toY() <= up.fromY()) return true;
			}
		}
		return false;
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

	// ---- 三種搜尋合用 ----

	/** 沿障礙物先找到路之後，至少再等幾個 tick 看有沒有更好的。實驗參數。 */
	private static final int EXTRA_WAIT_TICKS = 10;
	/** 候選路線的成本不超過「最佳路線成本下界」的這個倍數就直接採用。實驗參數。 */
	private static final double GOOD_ENOUGH_RATIO = 1.25;

	private record Combined(String status, String firstFrom, int firstTick, String takenFrom, int stepTick, int nodes,
							double cost, int breaks, int places, double avgMs, double worstMs) {
	}

	/**
	 * 三種搜尋合用。前 {@code solo} 個 tick 全給正向；沒結果再加上目標端反查與沿障礙物優先。
	 * <ul>
	 * <li>依序：反查每 tick 250、最多 {@link #REVERSE_BUDGET}；沒結論換沿障礙物每 tick 500；再沒有就正向每 tick 500。</li>
	 * <li>交錯：每 tick 三種各做 {@link Mix} 指定的份額(合起來約等於正向 500 個節點的運算時間)。</li>
	 * </ul>
	 * 三者共用整趟節點預算。正向與反查找到的路照成本是最佳的，立刻採用。沿障礙物找到的路成本不超過下界的
	 * {@link #GOOD_ENOUGH_RATIO} 倍就採用，否則再等到 max(兩倍已等的 tick, 多等 {@link #EXTRA_WAIT_TICKS} 個 tick)。
	 */
	private record Mix(String name, boolean interleaved, int solo, int forward, int follow, int reverse) {
	}

	private static Combined combined(Scenario s, SyntheticGrid g, Mix mix) {
		boolean interleaved = mix.interleaved();
		int total = SearchConfig.DEFAULT_TOTAL_BUDGET;
		Pathfinder.Session forward = Pathfinder.start(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults());
		Pathfinder.Session follow = Pathfinder.start(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults());
		follow.stepBias = followObstacles(g, 0.0);
		Goal.Block target = (Goal.Block) s.goal();
		ReverseProbe probe = new ReverseProbe(g, s.rules(), SearchConfig.defaults(), 0, 1, 0).guidedTowardStart();
		probe.addTarget(target, target.x(), target.y(), target.z());

		boolean probeLive = true, followLive = true;
		List<PathStep> candidate = null;
		double candidateCost = Double.NaN;
		String firstFrom = "-";
		int firstTick = 0, deadline = Integer.MAX_VALUE;
		double totalMs = 0.0, worstMs = 0.0;
		int tick = 0;
		while (true) {
			tick++;
			long t0 = System.nanoTime();
			int used = forward.expandedNodes() + follow.expandedNodes() + probe.work();
			int left = total - used;
			ReverseProbe.Verdict verdict = ReverseProbe.Verdict.UNDECIDED;
			if (tick <= mix.solo()) {
				forward.step(Math.min(left, SearchConfig.DEFAULT_PER_TICK_QUOTA));
			} else if (interleaved) {
				if (!forward.isDone()) forward.step(Math.min(left, mix.forward()));
				if (followLive && candidate == null) follow.step(Math.max(1, Math.min(left - mix.forward(), mix.follow())));
				if (probeLive) verdict = probe.run(mix.reverse());
			} else if (probeLive) {
				verdict = probe.run(250);
			} else if (followLive && candidate == null) {
				follow.step(Math.min(left, SearchConfig.DEFAULT_PER_TICK_QUOTA));
			} else if (!forward.isDone()) {
				forward.step(Math.min(left, SearchConfig.DEFAULT_PER_TICK_QUOTA));
			}
			double ms = (System.nanoTime() - t0) / 1_000_000.0;
			totalMs += ms;
			worstMs = Math.max(worstMs, ms);
			used = forward.expandedNodes() + follow.expandedNodes() + probe.work();

			if (forward.isDone() && forward.result().status() == SearchResult.Status.REACHED) {
				SearchResult r = forward.result();
				return new Combined("REACHED", firstTick == 0 ? "forward" : firstFrom, firstTick == 0 ? tick : firstTick, "forward",
					tick, used, r.totalCost(), r.breakCount(), r.placeCount(), totalMs / tick, worstMs);
			}
			if (probeLive) {
				if (verdict == ReverseProbe.Verdict.REACHES_START) {
					probeLive = false;
					List<PathStep> path = probe.pathFromStart();
					if (PathValidator.isValid(g, path, s.rules(), SearchConfig.defaults(), s.scaffold())) {
						return new Combined("REACHED", firstTick == 0 ? "reverse" : firstFrom, firstTick == 0 ? tick : firstTick, "reverse",
							tick, used, probe.costFromStart(), path.stream().mapToInt(PathStep::breakCount).sum(),
							path.stream().mapToInt(PathStep::placeCount).sum(), totalMs / tick, worstMs);
					}
				} else if (verdict == ReverseProbe.Verdict.CLOSED) {
					// 證明不開闢新通道走不到：剩下的預算直接做第二階段
					SearchConfig rest = SearchConfig.defaults().withBudget(Math.max(1, total - used), SearchConfig.DEFAULT_PER_TICK_QUOTA);
					SearchResult r = new Pathfinder.Session(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), rest, false, true)
						.runToCompletion();
					int p2Ticks = (r.stats().expandedNodes() + SearchConfig.DEFAULT_PER_TICK_QUOTA - 1) / SearchConfig.DEFAULT_PER_TICK_QUOTA;
					return new Combined(r.status().name(), "closed", tick, "phase2", tick + p2Ticks, used + r.stats().expandedNodes(),
						r.totalCost(), r.breakCount(), r.placeCount(), totalMs / tick, worstMs);
				} else if (probe.exhausted() || probe.work() >= REVERSE_BUDGET) {
					probeLive = false;
				}
			}
			if (followLive && candidate == null && follow.isDone()) {
				followLive = false;
				if (follow.result().status() == SearchResult.Status.REACHED) {
					candidate = follow.result().steps();
					candidateCost = follow.result().totalCost();
					firstFrom = "follow";
					firstTick = tick;
					deadline = Math.max(2 * tick, tick + EXTRA_WAIT_TICKS);
				}
			}
			if (candidate != null) {
				boolean goodEnough = !forward.isDone() && candidateCost <= GOOD_ENOUGH_RATIO * forward.frontierMinF();
				if (goodEnough || tick >= deadline || forward.isDone() || used >= total) {
					return new Combined("REACHED", firstFrom, firstTick, goodEnough ? "follow(ok)" : "follow", tick, used, candidateCost,
						candidate.stream().mapToInt(PathStep::breakCount).sum(),
						candidate.stream().mapToInt(PathStep::placeCount).sum(), totalMs / tick, worstMs);
				}
			}
			boolean nothingLeft = forward.isDone() && !followLive && !probeLive;
			if (used >= total || nothingLeft) {
				String status = forward.isDone() ? forward.result().status().name() : "BUDGET_EXHAUSTED";
				return new Combined(status, "-", 0, "-", tick, used, Double.NaN, 0, 0, totalMs / tick, worstMs);
			}
		}
	}

	@Test
	void threeSearchesTogether() {
		PathRules free = PathRules.FREE;
		Goal.Block behind = new Goal.Block(7, 1, 0);
		Map<String, Scenario> all = scenarios();
		List<Scenario> picked = new ArrayList<>();
		picked.add(new Scenario("wall3_gate_100", () -> wallWithGate(3, 100), behind, free, 0, true));
		picked.add(new Scenario("wall3_gate_40", () -> wallWithGate(3, 40), behind, free, 0, true));
		picked.add(new Scenario("wall2_gate_150", () -> wallWithGate(2, 150), behind, free, 64, true));
		picked.add(new Scenario("gate_unloaded", OpenTerrainExperimentsTest::wallWithUnloadedGate, behind, free, 0, true));
		picked.add(new Scenario("compound_corner", OpenTerrainExperimentsTest::compoundWithSideGate, behind, free, 0, true));
		for (String name : List.of("house_in_lane", "house_door_30", "house_door_100", "house_door_150", "house_sealed", "sealed_hut",
			"cave_small", "cave_large", "plateau_large")) {
			picked.add(all.get(name));
		}
		picked.add(new Scenario("maze_41", () -> maze(41, 11), new Goal.Block(80, 1, 80), free, 0, true));
		picked.add(new Scenario("maze_41_b", () -> maze(41, 23), new Goal.Block(80, 1, 40), free, 0, true));
		picked.add(new Scenario("forest_60", OpenTerrainExperimentsTest::forest, new Goal.Block(60, 1, 20), free, 0, true));
		picked.add(new Scenario("plain_60", OpenTerrainExperimentsTest::field, new Goal.Block(60, 1, 20), free, 0, true));

		System.out.printf(Locale.ROOT, "%-16s %-17s %-17s %-8s %5s %-10s %5s %6s %8s %6s %3s %3s %6s %6s%n",
			"scenario", "arm", "status", "first", "at", "taken", "walk", "nodes", "cost", "ratio", "brk", "plc", "avgMs", "maxMs");
		for (Scenario s : picked) {
			SyntheticGrid g = s.grid().get();
			SearchResult best = Pathfinder.find(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(),
				SearchConfig.defaults().withBudget(150_000, 150_000));
			double optimum = best.status() == SearchResult.Status.REACHED ? best.totalCost() : Double.NaN;
			SearchResult cur = Pathfinder.find(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults());
			int curTicks = (cur.stats().expandedNodes() + SearchConfig.DEFAULT_PER_TICK_QUOTA - 1) / SearchConfig.DEFAULT_PER_TICK_QUOTA;
			boolean curReached = cur.status() == SearchResult.Status.REACHED;
			System.out.printf(Locale.ROOT, "%-16s %-17s %-17s %-8s %5s %-10s %5d %6d %8.1f %6.2f %3d %3d%n",
				s.name(), "current", cur.status(), "-", "-", curReached ? "forward" : "-", Math.max(1, curTicks),
				cur.stats().expandedNodes(), curReached ? cur.totalCost() : Double.NaN,
				curReached ? cur.totalCost() / optimum : Double.NaN, cur.breakCount(), cur.placeCount());
			for (Mix mix : List.of(new Mix("sequential", false, 1, 0, 0, 0), new Mix("mix_170_170_50", true, 1, 170, 170, 50),
				new Mix("mix_200_80_80", true, 1, 200, 80, 80), new Mix("mix_150_60_110", true, 1, 150, 60, 110),
				new Mix("solo6_100_200_80", true, 6, 100, 200, 80), new Mix("solo6_100_150_100", true, 6, 100, 150, 100))) {
				combined(s, g, mix);
				Combined c = combined(s, g, mix);
				System.out.printf(Locale.ROOT, "%-16s %-17s %-17s %-8s %5d %-10s %5d %6d %8.1f %6.2f %3d %3d %6.2f %6.2f%n",
					s.name(), mix.name(), c.status(), c.firstFrom(), c.firstTick(), c.takenFrom(),
					c.stepTick(), c.nodes(), c.cost(), c.cost() / optimum, c.breaks(), c.places(), c.avgMs(), c.worstMs());
			}
		}
	}

	// ---- 只避開「翻過去」的那一步 ----

	/** 墊腳跨上去的地方，往前 {@link #CROSSING_LOOKAHEAD} 格之內就有回到原高度的空地：這一步是翻過去。 */
	private static boolean stepsOverSomethingThin(NavGrid g, PathStep st) {
		if (st.kind() != MoveKind.STEP_PILLAR_TO_LEDGE) return false;
		int dx = Integer.signum(st.toX() - st.fromX()), dz = Integer.signum(st.toZ() - st.fromZ());
		for (int k = 1; k <= CROSSING_LOOKAHEAD; k++) {
			int px = st.toX() + k * dx, pz = st.toZ() + k * dz;
			if (g.cell(px, st.fromY(), pz).passable() && g.cell(px, st.fromY() + 1, pz).passable()) return true;
		}
		return false;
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

	/** 照一般順序找繞路時最多展開幾個節點。實驗參數：10 個 tick 的配額。 */
	private static final int PLAIN_DETOUR_BUDGET = 10 * SearchConfig.DEFAULT_PER_TICK_QUOTA;
	/** 平地跑這麼多格的時間以內，寧可繞路也不翻過去。實驗參數(§38.2 的初值)。 */
	private static final int DETOUR_ALLOWANCE_BLOCKS = 60;

	@Test
	void avoidOnlyTheCrossingStep() {
		PathRules free = PathRules.FREE;
		Goal.Block behind = new Goal.Block(12, 1, 0);
		List<Scenario> picked = new ArrayList<>();
		for (int gate : new int[]{20, 40, 100}) {
			picked.add(new Scenario("wall2_gate_" + gate, () -> thickWall(1, gate), behind, free, 64, true));
		}
		picked.add(new Scenario("ridge_no_gate", () -> thickWall(1, -1), behind, free, 64, false));
		picked.add(new Scenario("thick5_gate_40", () -> thickWall(5, 40), behind, free, 64, true));
		picked.add(new Scenario("thick12_gate_40", () -> thickWall(12, 40), new Goal.Block(20, 1, 0), free, 64, true));
		picked.add(new Scenario("goal_on_wall", () -> thickWall(1, 40), new Goal.Block(5, 3, 0), free, 64, true));
		picked.add(new Scenario("plateau2_top", OpenTerrainExperimentsTest::lowPlateau, new Goal.Block(12, 3, 0), free, 64, false));
		picked.add(new Scenario("terrace_then_gate", () -> terraceOnTheWayToTheGate(40), behind, free, 64, true));
		picked.add(new Scenario("terrace_gate_25", () -> terraceOnTheWayToTheGate(25), behind, free, 64, true));

		java.util.EnumSet<MoveKind> noLedge = java.util.EnumSet.allOf(MoveKind.class);
		noLedge.remove(MoveKind.STEP_PILLAR_TO_LEDGE);
		SearchConfig base = SearchConfig.defaults().withDetourCap(false, 1.0, 0.0).withDiagnosticRelaxation(false)
			.withBudget(SECOND_PASS_BUDGET, SECOND_PASS_BUDGET);
		double flat = NavCosts.flatOneBlockTicks(true);
		System.out.printf(Locale.ROOT, "%-18s | %5s %7s %3s %-5s | %-17s %5s | %-17s %5s %7s %3s | %-17s %5s %7s %3s | %7s %-6s%n",
			"scenario", "nodes", "cost", "plc", "cross", "ban_all", "nodes", "veto+follow", "nodes", "cost", "plc",
			"veto+plain", "nodes", "cost", "plc", "extra", "decide");
		for (Scenario s : picked) {
			SyntheticGrid g = s.grid().get();
			SearchResult first = Pathfinder.find(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults());
			boolean cross = crossesOver(first.steps());
			if (!cross) {
				System.out.printf(Locale.ROOT, "%-18s | %5d %7.1f %3d %-5s | %-17s %5s | %-17s%n", s.name(),
					first.stats().expandedNodes(), first.totalCost(), first.placeCount(), "no", "-", "-", "-");
				continue;
			}
			Pathfinder.Session banAll = Pathfinder.start(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), base.withDrivers(noLedge));
			banAll.stepBias = followObstacles(g, 0.0);
			SearchResult all = banAll.runToCompletion();

			// 只否決「翻過去」的那一步：一次沿障礙物優先，一次照一般順序
			Pathfinder.Session followed = Pathfinder.start(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), base);
			followed.stepBias = followObstacles(g, 0.0);
			followed.stepVeto = st -> stepsOverSomethingThin(g, st);
			SearchResult byWall = followed.runToCompletion();
			Pathfinder.Session plain = Pathfinder.start(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(),
				base.withBudget(PLAIN_DETOUR_BUDGET, PLAIN_DETOUR_BUDGET));
			plain.stepVeto = st -> stepsOverSomethingThin(g, st);
			SearchResult byCost = plain.runToCompletion();

			SearchResult alt = null;
			for (SearchResult r : List.of(byWall, byCost)) {
				if (r.status() != SearchResult.Status.REACHED) continue;
				assertTrue(PathValidator.isValid(g, r.steps(), s.rules(), SearchConfig.defaults(), s.scaffold()), s.name());
				assertFalse(crossesOver(r.steps()), s.name());
				if (alt == null || r.totalCost() < alt.totalCost()) alt = r;
			}
			double extra = alt == null ? Double.NaN : (alt.totalCost() - first.totalCost()) / flat;
			String decision = alt != null && extra <= DETOUR_ALLOWANCE_BLOCKS ? "繞路" : "翻過去";
			System.out.printf(Locale.ROOT, "%-18s | %5d %7.1f %3d %-5s | %-17s %5d | %-17s %5d %7.1f %3d | %-17s %5d %7.1f %3d | %6.0f格 %-6s%n",
				s.name(), first.stats().expandedNodes(), first.totalCost(), first.placeCount(), "yes",
				all.status(), all.stats().expandedNodes(),
				byWall.status(), byWall.stats().expandedNodes(), byWall.totalCost(), byWall.placeCount(),
				byCost.status(), byCost.stats().expandedNodes(), byCost.totalCost(), byCost.placeCount(), extra, decision);
		}
	}

	// ---- 目標在未載入範圍：沿障礙物優先時的提前結束 ----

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

	@Test
	void boundaryStopWhenFollowingObstacles() {
		Goal goal = new Goal.Column(160, -150);
		SearchConfig cfg = SearchConfig.defaults();
		double flat = NavCosts.flatOneBlockTicks(true);
		System.out.printf(Locale.ROOT, "%-22s %-17s %6s %-12s %6s %8s %8s %8s%n", "arm", "status", "nodes", "stop", "steps", "cost",
			"h_left", "total");
		for (String arm : List.of("current", "follow", "follow_no_early_exit")) {
			SyntheticGrid g = twoWaysToTheBoundary();
			Pathfinder.Session session = Pathfinder.start(g, 0, 1, 0, goal, PathRules.FREE, 0, cfg);
			if (!arm.equals("current")) session.stepBias = followObstacles(g, 0.0);
			session.noEarlyBoundaryExit = arm.equals("follow_no_early_exit");
			SearchResult r = session.runToCompletion();
			PathStep last = r.steps().isEmpty() ? null : r.steps().get(r.steps().size() - 1);
			double left = last == null ? Double.NaN : Heuristic.estimate(goal, last.toX(), last.toY(), last.toZ(), true) / flat;
			System.out.printf(Locale.ROOT, "%-22s %-17s %6d %-12s %6d %7.0f格 %7.0f格 %7.0f格%n", arm, r.status(),
				r.stats().expandedNodes(), last == null ? "-" : last.toX() + "," + last.toY() + "," + last.toZ(), r.steps().size(),
				r.totalCost() / flat, left, r.totalCost() / flat + left);
		}
	}

	// ---- 三種搜尋各自有預算 ----

	/** 反查證明封閉之後，第二階段至少有這麼多節點可用(正向已經把自己的預算用完時)。實驗參數。 */
	private static final int PHASE_TWO_RESERVE = 5000;
	/** 反查一個節點的運算時間約是正向的幾倍(§37.4 量到 4.2 對 1.4 毫秒)。 */
	private static final int REVERSE_NODE_WEIGHT = 3;

	/**
	 * 正向先獨跑 {@code solo} 個 tick。之後每 tick 的運算時間仍以正向 500 個節點為準：沿障礙物做 {@code follow} 個、
	 * 反查做 {@code reverse} 個，剩下的給正向；哪一種結束了，它的份額還給正向。
	 * 三種各有自己的預算：正向照舊 15,000，沿障礙物 {@code followCap}，反查 {@code reverseCap}。
	 * {@code reverse} 給 0 而 {@code reverseCap} 大於 0 時，反查等正向與沿障礙物都結束才開始。
	 */
	private record Plan(String name, int solo, int follow, int reverse, int followCap, int reverseCap) {
	}

	private static Combined separate(Scenario s, SyntheticGrid g, Plan plan) {
		int quota = SearchConfig.DEFAULT_PER_TICK_QUOTA;
		Pathfinder.Session forward = Pathfinder.start(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults());
		Pathfinder.Session follow = Pathfinder.start(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(),
			SearchConfig.defaults().withBudget(Math.max(1, plan.followCap()), quota).withPartial(false, false).withDiagnosticRelaxation(false));
		follow.stepBias = followObstacles(g, 0.0);
		Goal.Block target = (Goal.Block) s.goal();
		ReverseProbe probe = new ReverseProbe(g, s.rules(), SearchConfig.defaults(), 0, 1, 0).guidedTowardStart();
		probe.addTarget(target, target.x(), target.y(), target.z());

		boolean probeLive = true;
		double totalMs = 0.0, worstMs = 0.0;
		int tick = 0;
		while (true) {
			tick++;
			long t0 = System.nanoTime();
			ReverseProbe.Verdict verdict = ReverseProbe.Verdict.UNDECIDED;
			if (tick <= plan.solo()) {
				forward.step(quota);
			} else {
				int left = quota;
				if (probeLive) {
					int n = forward.isDone() && follow.isDone() ? quota / REVERSE_NODE_WEIGHT : plan.reverse();
					verdict = probe.run(Math.min(n, plan.reverseCap() - probe.work()));
					left -= n * REVERSE_NODE_WEIGHT;
				}
				if (!follow.isDone()) {
					int n = forward.isDone() ? Math.max(1, left) : Math.min(left, plan.follow());
					follow.step(n);
					left -= n;
				}
				if (!forward.isDone() && left > 0) forward.step(left);
			}
			double ms = (System.nanoTime() - t0) / 1_000_000.0;
			totalMs += ms;
			worstMs = Math.max(worstMs, ms);
			int used = forward.expandedNodes() + follow.expandedNodes() + probe.work();

			if (forward.isDone() && forward.result().status() == SearchResult.Status.REACHED) {
				SearchResult r = forward.result();
				return new Combined("REACHED", "forward", tick, "forward", tick, used, r.totalCost(), r.breakCount(), r.placeCount(),
					totalMs / tick, worstMs);
			}
			if (probeLive && verdict == ReverseProbe.Verdict.REACHES_START) {
				probeLive = false;
				List<PathStep> path = probe.pathFromStart();
				if (PathValidator.isValid(g, path, s.rules(), SearchConfig.defaults(), s.scaffold())) {
					return new Combined("REACHED", "reverse", tick, "reverse", tick, used, probe.costFromStart(),
						path.stream().mapToInt(PathStep::breakCount).sum(), path.stream().mapToInt(PathStep::placeCount).sum(),
						totalMs / tick, worstMs);
				}
			} else if (probeLive && verdict == ReverseProbe.Verdict.CLOSED) {
				// 證明不開闢新通道走不到：正向剩下的預算直接做第二階段
				SearchConfig rest = SearchConfig.defaults()
					.withBudget(Math.max(PHASE_TWO_RESERVE, SearchConfig.DEFAULT_TOTAL_BUDGET - forward.expandedNodes()), quota);
				SearchResult r = new Pathfinder.Session(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), rest, false, true).runToCompletion();
				int p2Ticks = (r.stats().expandedNodes() + quota - 1) / quota;
				return new Combined(r.status().name(), "closed", tick, "phase2", tick + p2Ticks, used + r.stats().expandedNodes(),
					r.totalCost(), r.breakCount(), r.placeCount(), totalMs / tick, worstMs);
			} else if (probeLive && (probe.exhausted() || probe.work() >= plan.reverseCap())) {
				probeLive = false;
			}
			if (follow.isDone() && follow.result().status() == SearchResult.Status.REACHED) {
				SearchResult r = follow.result();
				return new Combined("REACHED", "follow", tick, "follow", tick, used, r.totalCost(), r.breakCount(), r.placeCount(),
					totalMs / tick, worstMs);
			}
			if (forward.isDone() && follow.isDone() && !probeLive) {
				return new Combined(forward.result().status().name(), "-", 0, "-", tick, used, Double.NaN, 0, 0, totalMs / tick, worstMs);
			}
		}
	}

	/** {@code height} 格高、{@code thick} 格厚的城牆，門在沿牆 {@code gateAt} 格外，兩邊開闊。 */
	private static SyntheticGrid castleWall(int height, int thick, int gateAt) {
		SyntheticGrid g = field();
		g.fill(5, 1, -190, 4 + thick, height, 190, Cell.solid(15.0, true, true));
		g.fill(5, 1, gateAt, 4 + thick, 2, gateAt, Cell.AIR);
		return g;
	}

	@Test
	void threeSearchesWithTheirOwnBudgets() {
		PathRules free = PathRules.FREE;
		Goal.Block behind = new Goal.Block(7, 1, 0);
		Map<String, Scenario> all = scenarios();
		List<Scenario> picked = new ArrayList<>();
		picked.add(new Scenario("wall3_gate_100", () -> wallWithGate(3, 100), behind, free, 0, true));
		picked.add(new Scenario("wall3_gate_40", () -> wallWithGate(3, 40), behind, free, 0, true));
		picked.add(new Scenario("wall2_gate_150", () -> wallWithGate(2, 150), behind, free, 64, true));
		picked.add(new Scenario("castle6x4_gate_100", () -> castleWall(6, 4, 100), new Goal.Block(12, 1, 0), free, 64, true));
		picked.add(new Scenario("gate_unloaded", OpenTerrainExperimentsTest::wallWithUnloadedGate, behind, free, 0, true));
		picked.add(new Scenario("compound_corner", OpenTerrainExperimentsTest::compoundWithSideGate, behind, free, 0, true));
		for (String name : List.of("house_in_lane", "house_door_30", "house_door_100", "house_door_150", "house_sealed", "sealed_hut",
			"cave_small", "cave_large", "plateau_large")) {
			picked.add(all.get(name));
		}
		picked.add(new Scenario("maze_41", () -> maze(41, 11), new Goal.Block(80, 1, 80), free, 0, true));
		picked.add(new Scenario("maze_41_b", () -> maze(41, 23), new Goal.Block(80, 1, 40), free, 0, true));
		picked.add(new Scenario("maze_81", () -> maze(81, 7), new Goal.Block(160, 1, 160), free, 0, true));
		picked.add(new Scenario("maze_81_b", () -> maze(81, 19), new Goal.Block(160, 1, 80), free, 0, true));
		picked.add(new Scenario("forest_60", OpenTerrainExperimentsTest::forest, new Goal.Block(60, 1, 20), free, 0, true));
		picked.add(new Scenario("plain_60", OpenTerrainExperimentsTest::field, new Goal.Block(60, 1, 20), free, 0, true));

		List<Plan> plans = List.of(new Plan("all_tight", 6, 150, 100, 1500, 3000), new Plan("forward+reverse", 6, 0, 100, 0, 3000),
			new Plan("forward+follow", 6, 200, 0, 2500, 0), new Plan("follow_then_reverse", 6, 200, 0, 2500, 3000));
		System.out.printf(Locale.ROOT, "%-19s %-21s %-17s %-8s %5s %6s %8s %6s %3s %3s %6s %6s%n",
			"scenario", "arm", "status", "taken", "walk", "nodes", "cost", "ratio", "brk", "plc", "avgMs", "maxMs");
		for (Scenario s : picked) {
			SyntheticGrid g = s.grid().get();
			SearchResult best = Pathfinder.find(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(),
				SearchConfig.defaults().withBudget(300_000, 300_000));
			double optimum = best.status() == SearchResult.Status.REACHED ? best.totalCost() : Double.NaN;
			SearchResult cur = Pathfinder.find(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults());
			int curTicks = (cur.stats().expandedNodes() + SearchConfig.DEFAULT_PER_TICK_QUOTA - 1) / SearchConfig.DEFAULT_PER_TICK_QUOTA;
			boolean curReached = cur.status() == SearchResult.Status.REACHED;
			System.out.printf(Locale.ROOT, "%-19s %-21s %-17s %-8s %5d %6d %8.1f %6.2f %3d %3d%n",
				s.name(), "current", cur.status(), curReached ? "forward" : "-", Math.max(1, curTicks), cur.stats().expandedNodes(),
				curReached ? cur.totalCost() : Double.NaN, curReached ? cur.totalCost() / optimum : Double.NaN, cur.breakCount(),
				cur.placeCount());
			for (Plan plan : plans) {
				separate(s, g, plan);
				Combined c = separate(s, g, plan);
				System.out.printf(Locale.ROOT, "%-19s %-21s %-17s %-8s %5d %6d %8.1f %6.2f %3d %3d %6.2f %6.2f%n",
					s.name(), plan.name(), c.status(), c.takenFrom(), c.stepTick(), c.nodes(), c.cost(), c.cost() / optimum, c.breaks(),
					c.places(), c.avgMs(), c.worstMs());
			}
		}
	}

	// ---- 不看形狀：有不動地形的路就走那一條 ----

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

	/**
	 * 不判斷障礙物是什麼形狀。現行找到的路只要動到地形(挖或放)，就再找一條完全不動地形的路，
	 * 只在「成本不超過原路加上平地跑 {@link #DETOUR_ALLOWANCE_BLOCKS} 格」的範圍裡找；找得到就走它。
	 */
	@Test
	void preferRouteThatChangesNothing() {
		PathRules free = PathRules.FREE;
		Goal.Block behind = new Goal.Block(12, 1, 0);
		Goal.Block far = new Goal.Block(100, 1, 0);
		List<Scenario> picked = new ArrayList<>();
		for (int gate : new int[]{20, 40, 100}) {
			picked.add(new Scenario("wall2_gate_" + gate, () -> thickWall(1, gate), behind, free, 64, true));
		}
		picked.add(new Scenario("ridge_no_gate", () -> thickWall(1, -1), behind, free, 64, false));
		picked.add(new Scenario("thick5_gate_40", () -> thickWall(5, 40), behind, free, 64, true));
		picked.add(new Scenario("thick12_gate_40", () -> thickWall(12, 40), new Goal.Block(20, 1, 0), free, 64, true));
		picked.add(new Scenario("zigzag2_gate_30", () -> zigzagWall(30), behind, free, 64, true));
		picked.add(new Scenario("stones_at_25", () -> wallWithSteppingStones(25), behind, free, 64, false));
		picked.add(new Scenario("terrace_gate_25", () -> terraceOnTheWayToTheGate(25), behind, free, 64, true));
		picked.add(new Scenario("terrace_gate_40", () -> terraceOnTheWayToTheGate(40), behind, free, 64, true));
		picked.add(new Scenario("goal_on_wall", () -> thickWall(1, 40), new Goal.Block(5, 3, 0), free, 64, true));
		picked.add(new Scenario("plateau2_top", OpenTerrainExperimentsTest::lowPlateau, new Goal.Block(12, 3, 0), free, 64, false));
		picked.add(new Scenario("far_wall_gate_30", () -> wallHalfway(30), far, free, 64, true));
		picked.add(new Scenario("far_wall_no_gate", () -> wallHalfway(-1), far, free, 64, false));

		double flat = NavCosts.flatOneBlockTicks(true);
		System.out.printf(Locale.ROOT, "%-18s | %5s %7s %3s %3s | %-17s %5s %7s %7s | %-8s%n",
			"scenario", "nodes", "cost", "brk", "plc", "untouched", "nodes", "cost", "extra", "decide");
		for (Scenario s : picked) {
			SyntheticGrid g = s.grid().get();
			SearchResult first = Pathfinder.find(g, 0, 1, 0, s.goal(), s.rules(), s.scaffold(), SearchConfig.defaults());
			if (first.breakCount() + first.placeCount() == 0) {
				System.out.printf(Locale.ROOT, "%-18s | %5d %7.1f %3d %3d | %-17s%n", s.name(), first.stats().expandedNodes(),
					first.totalCost(), 0, 0, "-");
				continue;
			}
			double limit = first.totalCost() + DETOUR_ALLOWANCE_BLOCKS * flat;
			double slack = limit - Heuristic.estimate(s.goal(), 0, 1, 0, true);
			SearchConfig within = SearchConfig.defaults().withDetourCap(true, 1.0, slack).withDiagnosticRelaxation(false)
				.withPartial(false, false).withBudget(PLAIN_DETOUR_BUDGET, PLAIN_DETOUR_BUDGET);
			SearchResult alt = Pathfinder.find(g, 0, 1, 0, s.goal(), s.rules().walkOnly(), 0, within);
			boolean reached = alt.status() == SearchResult.Status.REACHED;
			if (reached) {
				assertTrue(PathValidator.isValid(g, alt.steps(), s.rules().walkOnly(), SearchConfig.defaults(), 0), s.name());
				assertTrue(alt.totalCost() <= limit + 1e-6, s.name());
			}
			System.out.printf(Locale.ROOT, "%-18s | %5d %7.1f %3d %3d | %-17s %5d %7.1f %6.0f格 | %-8s%n", s.name(),
				first.stats().expandedNodes(), first.totalCost(), first.breakCount(), first.placeCount(), alt.status(),
				alt.stats().expandedNodes(), reached ? alt.totalCost() : Double.NaN,
				reached ? (alt.totalCost() - first.totalCost()) / flat : Double.NaN, reached ? "不動地形" : "照原路");
		}
	}

	// ---- 山坡就地修整、圍牆走門：看墊上去的高度後來有沒有還回去 ----

	/**
	 * 路線裡有沒有「動了地形，後來又回到動手前的高度或更低」的一段。
	 * 上坡之後留在高處的不算；翻過去、穿過去、補缺口走過去的都算。只看路線自己的高低，不用終點的高度。
	 */
	private static boolean givesBackHeight(List<PathStep> steps) {
		for (int i = 0; i < steps.size(); i++) {
			PathStep changed = steps.get(i);
			if (changed.changes().isEmpty()) continue;
			for (int k = i; k < steps.size(); k++) {
				if (steps.get(k).toY() <= changed.fromY()) return true;
			}
		}
		return false;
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

	private record Pair(String name, Supplier<SyntheticGrid> grid, Goal.Block goal, String expected) {
	}

	/**
	 * 成對場景：山坡上修整一格能少繞三十格時就地修整，圍牆的門多走三十格時走門。
	 * 每個場景各跑一次指定高度的目標與只給水平位置的目標。
	 */
	@Test
	void shapeOnSlopesButWalkAroundWalls() {
		List<Pair> pairs = List.of(
			new Pair("slope_stairs_2", () -> slopeWithNaturalStairs(2), new Goal.Block(12, 3, 0), "走台階"),
			new Pair("slope_stairs_17", () -> slopeWithNaturalStairs(17), new Goal.Block(12, 3, 0), "修整"),
			new Pair("slope_no_stairs", () -> slopeWithNaturalStairs(-1), new Goal.Block(12, 3, 0), "修整"),
			new Pair("three_terraces", OpenTerrainExperimentsTest::threeTerraces, new Goal.Block(30, 7, 0), "修整"),
			new Pair("goal_on_wall", () -> thickWall(1, 30), new Goal.Block(5, 3, 0), "修整"),
			new Pair("wall2_gate_30", () -> thickWall(1, 30), new Goal.Block(12, 1, 0), "不動地形"),
			new Pair("thick12_gate_30", () -> thickWall(12, 30), new Goal.Block(20, 1, 0), "不動地形"),
			new Pair("zigzag2_gate_30", () -> zigzagWall(30), new Goal.Block(12, 1, 0), "不動地形"),
			new Pair("wall2_gate_100", () -> thickWall(1, 100), new Goal.Block(12, 1, 0), "修整"),
			new Pair("hill_around_15", () -> hillInTheWay(15), new Goal.Block(30, 1, 0), "不動地形"),
			new Pair("hill_around_60", () -> hillInTheWay(60), new Goal.Block(30, 1, 0), "修整"));

		double flat = NavCosts.flatOneBlockTicks(true);
		System.out.printf(Locale.ROOT, "%-16s %-4s | %5s %7s %3s %3s %-5s | %-17s %5s %7s | %-8s %-8s %-8s%n",
			"scenario", "goal", "nodes", "cost", "brk", "plc", "back", "untouched", "nodes", "extra", "rule40.3", "new", "expected");
		for (Pair pair : pairs) {
			for (boolean knowsHeight : new boolean[]{true, false}) {
				SyntheticGrid g = pair.grid().get();
				Goal goal = knowsHeight ? pair.goal() : new Goal.Column(pair.goal().x(), pair.goal().z());
				SearchResult first = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE, 64, SearchConfig.defaults());
				assertEquals(SearchResult.Status.REACHED, first.status(), pair.name());
				int changes = first.breakCount() + first.placeCount();
				String label = pair.name(), kind = knowsHeight ? "XYZ" : "XZ";
				if (changes == 0) {
					System.out.printf(Locale.ROOT, "%-16s %-4s | %5d %7.1f %3d %3d %-5s | %-17s %5s %7s | %-8s %-8s %-8s%n", label, kind,
						first.stats().expandedNodes(), first.totalCost(), 0, 0, "-", "-", "-", "-", "走台階", "走台階", pair.expected());
					assertEquals(pair.expected(), "走台階", label + " " + kind);
					continue;
				}
				boolean back = givesBackHeight(first.steps());
				double limit = first.totalCost() + DETOUR_ALLOWANCE_BLOCKS * flat;
				SearchConfig within = SearchConfig.defaults().withDetourCap(true, 1.0, limit - Heuristic.estimate(goal, 0, 1, 0, true))
					.withDiagnosticRelaxation(false).withPartial(false, false).withBudget(PLAIN_DETOUR_BUDGET, PLAIN_DETOUR_BUDGET);
				SearchResult alt = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE.walkOnly(), 0, within);
				boolean reached = alt.status() == SearchResult.Status.REACHED;
				String always = reached ? "不動地形" : "修整";
				String decided = back && reached ? "不動地形" : "修整";
				System.out.printf(Locale.ROOT, "%-16s %-4s | %5d %7.1f %3d %3d %-5s | %-17s %5d %6.0f格 | %-8s %-8s %-8s%n", label, kind,
					first.stats().expandedNodes(), first.totalCost(), first.breakCount(), first.placeCount(), back ? "yes" : "no",
					alt.status(), alt.stats().expandedNodes(), reached ? (alt.totalCost() - first.totalCost()) / flat : Double.NaN,
					always, decided, pair.expected());
				assertEquals(pair.expected(), decided, label + " " + kind);
			}
		}
	}

	private static String line(Scenario s, String arm, Row r) {
		return String.format(Locale.ROOT, "%-16s %-12s %-18s %5d %7d %7d %6d %5d %4d %4d",
			s.name(), arm, r.status(), r.phase(), r.p1(), r.p2(), r.rev(), r.waitTicks(), r.breaks(), r.places());
	}
}
