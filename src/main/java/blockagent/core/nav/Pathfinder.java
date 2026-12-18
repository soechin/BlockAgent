package blockagent.core.nav;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * 正向 A* 尋路器(純邏輯，不引用 Minecraft 類別，不讀系統時鐘)。走、挖、放在同一次搜尋裡由成本決定。
 * <ul>
 *   <li>一次搜尋只有一種做法，記在結果的 {@code phase}：規則與驅動准許開闢新通道(挖、放)時是 2，所有動作從一開始就開放；
 *       不准時是 1，只用既有通道與局部修整，而且只展開 {@code f <= phase1Cap} 的節點(繞太遠就回報無路)。</li>
 *   <li>未載入邊界：碰過邊界後，open 清空、預算用完，或目標整個在未載入範圍而剩下的節點都不可能比邊界候選好時，
 *       回傳走到邊界候選的部分路徑。</li>
 *   <li>狀態為 {@code (x, y, z, scaffoldUsed)}，同一格依 Pareto 支配保留不輸彼此的候選。</li>
 *   <li>支援每次呼叫推進固定節點數({@link Session#step(int)})，也可一口氣跑到結束({@link Session#runToCompletion()})。</li>
 * </ul>
 * 任務的算路走 {@link RouteSearch}：它在這個搜尋之外另做先安全靠近與回程的確認。
 */
public final class Pathfinder {
	private static final double EPS = 1e-9;
	/**
	 * 缺材料診斷多給的墊腳數(設計取捨：一組方塊的數量；路上要墊的格數超過一組時仍回報無路，代價是原因少了「缺材料」)。
	 */
	private static final int DIAGNOSTIC_EXTRA_SCAFFOLD = 64;

	/**
	 * 往上蓋的路找到之後再找一次時的估計值倍數(實測調校：{@code RouteSearchTest} 的墊高與山邊搭橋場景，
	 * 原估計值乘 5 在 3,000 個節點內找得到比「照施工估計」更省材料的路；乘 1 時搜不完)。
	 */
	static final double SECOND_PASS_WEIGHT = 5.0;
	/** 往上蓋的路再找一次最多多展開幾個節點(實測調校，同上一項：等於最多多等 6 tick)。 */
	static final int SECOND_PASS_NODES = 3_000;

	/**
	 * 開放挖放的搜尋先照下界版的估計值展開幾個節點，還沒找到才換成施工估計(實測調校：{@code NavExperimentsTest} 的坍塌礦道，
	 * 落石 1、2、4 格時下界版不到 350 個節點就找到「只清落石、接回礦道」的最便宜路線，
	 * 直接用施工估計則會鑿穿正上方儲藏室的地板；取 1,000 個留餘裕，代價是純垂直施工多等 2 tick)。
	 */
	static final int PHASE_TWO_EXACT_NODES = 1_000;


	/**
	 * 開路時路的長度要乘上的預期趟數：路是要走很多趟的，開路的價錢 = 動工的時間(付一次) + 走這條路的時間 × 趟數，
	 * 所以搜尋時走的水平距離乘上這個倍率，挖與放不乘；障礙便宜就直直開過去，貴到很多趟都回不了本才繞。
	 * 設計取捨，以圓形岩漿湖為例(路線切過去的弦長 c、沿岸的弧長 a)：鋪過去每前進一格是站在路上放好前面的路面與兩側、
	 * 走一格(不蹲)，搜尋算 {@link NavCosts#SPRINT_ONE_BLOCK_TICKS} + 3 × {@link NavCosts#PLACE_ACTION_TICKS} ≈ 21.6 tick；
	 * 遊戲裡量到的 {@code PAVE} 一步中位數 14–16 tick(驗收情境 {@code nether_fortress_roads} 四條路共 325 步，每步平均放 2.9 格，
	 * {@code nav_step} 的 {@code ticks})，沿岸每一格衝刺 3.56 tick。倍率 R 時 a/c 超過 1 + (每格鋪路的 tick / 3.56 − 1) / R 才鋪：
	 * R = 20 照搜尋的估計是 1.25(路線切進湖裡約半徑的六成才鋪)，照實測 15 tick 是 1.16；只擦到湖邊就沿岸走。
	 * R = 50 時照估計 1.10(切進三成就鋪，旁邊明明有路還在岩漿上鋪 3 格寬，太兇)，R = 10 時 1.51(切進九成還繞，太保守)。
	 * 山壁同理：挖穿一格石頭比繞一格省得多，照樣直直開。
	 */
	static final double ROAD_TRIPS = 20.0;

	/**
	 * 開路時同樣長、同樣要動工的幾條路裡挑貼著直線的：每一步的終點離出發點到目的地那條直線每遠一格，多算這麼多 tick(設計取捨：
	 * 只用來在等價的路之間挑，一百步每步偏五格也不到 1 tick，比任何真正的時間差都小)。趟數倍率分不出來的是這種情形：
	 * 開闊的平地上斜走與直走的先後順序不同的路，長度一樣，沒有它會先斜走到底再直走，離直線最遠可到距離的四成。
	 */
	static final double OFF_LINE_TIEBREAK_TICKS = 0.001;

	/**
	 * 開路在岩石裡同樣貴的走法裡挑方向不變的：這一步的水平方向和走到這裡那一步不一樣就多算這麼多 tick(設計取捨，使用者要求路不要一直轉彎：
	 * 不是 45 度的斜線，「直一格、斜一格」交替和「先斜一段再直一段」一樣長、一樣要挖，靠它挑後者)。
	 * 比 {@link #OFF_LINE_TIEBREAK_TICKS} 在一段路上累積的偏離加價(16 步、每步偏幾格，不到 0.1 tick)大，
	 * 遠小於開路平走一格多算的往後幾趟(約 90 tick)與挖一格方塊的時間，不改變真正的比價。
	 */
	static final double TURN_TIEBREAK_TICKS = 1.0;

	/** 主搜尋之外接著跑的附屬搜尋種類。 */
	private enum Side {
		/** 無路之後放寬成全部驅動，看是不是缺驅動。 */
		DRIVERS,
		/** 無路之後多給墊腳材料，看是不是缺材料。 */
		MATERIALS,
		/** 施工估計找到路之後，換一種估計值再找一次，看有沒有更便宜的。 */
		SECOND_PASS
	}

	/** 這一次搜尋的做法。 */
	enum Mode {
		/** 正式的搜尋：找到路之後視情況再找更便宜的，並記下可以先安全靠近的停點。 */
		SEARCH,
		/** 同 {@link #SEARCH}，結果不執行、只看到不到得了，所以找到路之後不再找更便宜的。 */
		DIAGNOSTIC,
		/** 估計值一律為 0、只用既有通道(離線對照用)。 */
		EXACT_EXISTING,
		/** 估計值一律為 0、開放開闢新通道(離線對照用)。 */
		EXACT,
		/** 開放開闢新通道，估計值乘 {@link #SECOND_PASS_WEIGHT}。 */
		SECOND_PASS,
		/** 開放開闢新通道，估計值是下界：找到的就是最便宜的路。 */
		CHEAPEST
	}

	private Pathfinder() {
	}

	/** 建立可分次推進的搜尋工作階段。 */
	public static Session start(NavGrid grid, int startX, int startY, int startZ,
								Goal goal, PathRules rules, int availableScaffold, SearchConfig config) {
		return new Session(grid, startX, startY, startZ, goal, rules, Math.max(0, availableScaffold), config, Mode.SEARCH);
	}

	/** 照規則與啟用的驅動，這次搜尋有沒有任何開闢新通道的移動可用。 */
	private static boolean opensNewPassage(PathRules rules, SearchConfig config) {
		if (!rules.breaks() && !rules.places()) return false;
		for (MoveKind k : config.enabledDrivers()) {
			if (k.category() == MoveKind.Category.NEW_PASSAGE) {
				if (k.requiresBreak() && rules.breaks()) return true;
				if (k.requiresPlace() && rules.places()) return true;
			}
		}
		return false;
	}

	/** 目的地是單一一欄(一欄或一格)時的 {x, z}，否則 null。 */
	private static int[] goalColumn(Goal goal) {
		if (goal instanceof Goal.Column c) return new int[]{c.x(), c.z()};
		if (goal instanceof Goal.Block b) return new int[]{b.x(), b.z()};
		return null;
	}

	/** 水平距離，斜走一格算 1.41 格(和 {@link Goal} 的水平距離同一把尺)。 */
	private static double octile(int dx, int dz) {
		int ax = Math.abs(dx), az = Math.abs(dz);
		return Math.max(ax, az) + (Math.sqrt(2) - 1) * Math.min(ax, az);
	}

	/**
	 * 開路貼著走的直線：起點(格心)與單位方向 {x0, z0, ux, uz}。沿直線推進的目標({@link Goal.Ahead})用它自己的直線(這次開路的起點到目的地，
	 * 各段之間不變)；單一一欄的目的地用出發點到那一欄；其他目標或目的地就在腳下時是 null。
	 */
	private static double[] line(int startX, int startZ, Goal goal) {
		if (goal instanceof Goal.Ahead a) {
			return new double[]{a.fromX() + 0.5, a.fromZ() + 0.5, (a.toX() - a.fromX()) / a.length(), (a.toZ() - a.fromZ()) / a.length()};
		}
		int[] goalColumn = goalColumn(goal);
		if (goalColumn == null) return null;
		double dx = goalColumn[0] - startX, dz = goalColumn[1] - startZ;
		double len = Math.hypot(dx, dz);
		if (len < 1.0) return null;
		return new double[]{startX + 0.5, startZ + 0.5, dx / len, dz / len};
	}

	/** 一次性搜尋(離線測試便利方法)。 */
	public static SearchResult find(NavGrid grid, int startX, int startY, int startZ,
									Goal goal, PathRules rules, int availableScaffold, SearchConfig config) {
		return start(grid, startX, startY, startZ, goal, rules, availableScaffold, config).runToCompletion();
	}

	/**
	 * 以相同動作規則與成本跑完全精確的 Dijkstra(h = 0)，供離線單元測試核對 A* 的可達性與最低成本。
	 * {@code allowNewPassage} 是 false 時只用既有通道。
	 */
	public static SearchResult dijkstra(NavGrid grid, int startX, int startY, int startZ,
										Goal goal, PathRules rules, int availableScaffold,
										SearchConfig config, boolean allowNewPassage) {
		SearchConfig noCap = config.withDetourCap(false, 1.0, Double.POSITIVE_INFINITY)
			.withDiagnosticRelaxation(false);
		Session s = new Session(grid, startX, startY, startZ, goal, rules, Math.max(0, availableScaffold), noCap,
			allowNewPassage ? Mode.EXACT : Mode.EXACT_EXISTING);
		return s.runToCompletion();
	}

	private record FrontierEntry(int used, double g) {
	}

	/** 來向的種類數(水平方向各取正負號 3×3，見 {@code Session.heading})。 */
	private static final int HEADINGS = 9;
	/** 沒有水平移動(起點、純上下)與不開路時的來向編號：(0+1)*3+(0+1)。 */
	private static final int NO_HEADING = 4;

	private static final class Node {
		final int x, y, z;
		final int scaffoldUsed;
		final double g;
		final double h;
		final double f;
		final long seq;
		final Node parent;
		final PathStep via;
		/** 搜尋狀態裡的來向(見 {@code Session.heading})。 */
		final int heading;
		final boolean arrivedOnSolid;
		/** 走到這裡的路上有沒有挖放或超過一格的墜落：有的話走過去不一定回得來。 */
		final boolean committed;
		Node(int x, int y, int z, int scaffoldUsed, double g, double h, long seq,
			 Node parent, PathStep via, int heading, boolean arrivedOnSolid) {
			this.x = x;
			this.y = y;
			this.z = z;
			this.scaffoldUsed = scaffoldUsed;
			this.g = g;
			this.h = h;
			this.f = g + h;
			this.seq = seq;
			this.parent = parent;
			this.via = via;
			this.heading = heading;
			this.arrivedOnSolid = arrivedOnSolid;
			this.committed = parent != null && (parent.committed || !via.changes().isEmpty() || via.fromY() - via.toY() > 1);
		}
	}

	private static final Comparator<Node> NODE_ORDER = (a, b) -> {
		int c = Double.compare(a.f, b.f);
		if (c != 0) return c;
		c = Double.compare(a.h, b.h);
		if (c != 0) return c;
		return Long.compare(a.seq, b.seq);
	};

	/** 可分次推進的單次搜尋工作階段。 */
	public static final class Session {
		private final NavGrid grid;
		private final int startX, startY, startZ;
		/** 開路接著的前一步(見 {@link SearchConfig.Arrival})，只拿來判斷方向與有沒有挖；不開路、沒有或不是走到起點的是 null。 */
		private final PathStep arrival;
		private final Goal goal;
		private final PathRules rules;
		private final int availableScaffold;
		private final SearchConfig config;
		private final Mode mode;
		private final boolean zeroHeuristic;
		/** 無路之後的診斷搜尋有一次沒查完。 */
		private boolean undiagnosed;
		private final Heuristic.Prepared heuristic;
		/** 施工估計；開放挖放、知道終點高度時才有。 */
		private ConstructionEstimate construction;
		/** 已經換成施工估計(先照下界版展開 {@link #PHASE_TWO_EXACT_NODES} 個節點還沒找到)。 */
		private boolean constructionActive;
		/** 起點到目標的估計值(下界版)。 */
		private final double startH;
		/** 根節點的估計值(換成施工估計之後和 {@link #startH} 不同)。 */
		private double phaseStartH;
		private final double phase1Cap;

		private final ActionRules.Rejections rej = new ActionRules.Rejections();
		/** 開路：每一步做完都要走得回去(見 {@link #oneWay})。 */
		private final boolean buildsRoad;
		private final List<PathStep> backScratch = new ArrayList<>(32);
		/** 目的地那一欄(見 {@link Pathfinder#goalColumn})。 */
		private final int[] goalColumn;
		/** 開路的直線(見 {@link Pathfinder#line})；不開路時沒有。 */
		private final double[] line;
		private final List<PathStep> scratch = new ArrayList<>(32);
		private final PriorityQueue<Node> open = new PriorityQueue<>(NODE_ORDER);
		/**
		 * 每個狀態的 Pareto 前緣，依來向分開(見 {@link #heading})：開路時同一格從不同方向走到是不同的狀態(岩石裡不准急轉彎，
		 * 見 {@link #zigzagInRock}，下一步能怎麼走看來向)；不開路時都在第 0 張。
		 */
		private final List<Map<Long, List<FrontierEntry>>> frontiers = new ArrayList<>(HEADINGS);

		{
			for (int i = 0; i < HEADINGS; i++) frontiers.add(new HashMap<>());
		}

		private int phase;
		private String phase1StopReason;
		private boolean phase1PrunedByCap;
		private boolean touchedUnloadedInPhase;
		private int totalExpanded;
		private int phase1Expanded;
		private int phase2Expanded;
		private int maxFrontierPerCell;
		private boolean frontierTruncated;
		private long seqCounter;

		private Node bestBoundaryNode;
		private Node bestBudgetNode;
		/** 先安全靠近的停點：路上不挖放、沒有超過一格的墜落、比出發時更靠近目標，其中離目標最近的。 */
		private Node bestApproachNode;
		private SearchResult finished;
		/** 目標的每一格都在未載入範圍：已載入的地形裡不可能到，只剩走到邊界這一種結果。 */
		private final boolean goalBeyondLoaded;
		/** 正在分次推進的附屬搜尋：無路之後的診斷(不執行它的路徑，只用來分辨原因)，或往上蓋的第二次嘗試。 */
		private Session side;
		private Side sideKind;
		private int noPathPhase;
		/** 第二次嘗試還在找時，先找到的那條路。 */
		private SearchResult firstPass;

		Session(NavGrid grid, int startX, int startY, int startZ, Goal goal,
				PathRules rules, int availableScaffold, SearchConfig config, Mode mode) {
			this.mode = mode;
			this.grid = grid;
			this.startX = startX;
			this.startY = startY;
			this.startZ = startZ;
			this.goal = goal;
			this.rules = rules;
			this.buildsRoad = rules.builds() && (rules.breaks() || rules.places());
			this.arrival = buildsRoad ? arrivalStep(config.arrival(), startX, startY, startZ) : null;
			this.goalColumn = goalColumn(goal);
			this.line = buildsRoad ? line(startX, startZ, goal) : null;
			this.availableScaffold = availableScaffold;
			this.config = config;
			this.zeroHeuristic = mode == Mode.EXACT || mode == Mode.EXACT_EXISTING;
			this.heuristic = Heuristic.prepare(goal, rules.sprints());
			this.startH = evalH(startX, startY, startZ);
			this.phase1Cap = config.phase1DetourCapEnabled()
				? startH * config.phase1DetourMultiplier() + config.phase1DetourSlackTicks()
				: Double.POSITIVE_INFINITY;
			this.goalBeyondLoaded = config.allowBoundaryPartial() && GoalPrecheck.isBeyondLoaded(grid, startY, goal);

			initStart();
		}

		private void initStart() {
			if (ActionRules.reaches(goal, grid.cell(startX, startY, startZ), startX, startY, startZ)) {
				finished = buildResult(SearchResult.Status.REACHED, 1, null, List.of(), 0.0, Set.of());
				return;
			}
			// 目標端預檢：僅做能嚴格證明的排除
			boolean full = mode == Mode.SEARCH || mode == Mode.DIAGNOSTIC;
			if (full && GoalPrecheck.isProvablyUnreachable(grid, startX, startY, startZ, goal, rules, availableScaffold)) {
				phase1StopReason = "goal_precheck";
				concludeNoPath(1);
				return;
			}
			phase = mode == Mode.EXACT_EXISTING || full && !opensNewPassage(rules, config) ? 1 : 2;
			if (phase == 2 && full) construction = ConstructionEstimate.prepare(grid, goal, rules, startY);
			restart();
		}

		/** 從起點(重新)展開：一開始，以及換成施工估計的時候。 */
		private void restart() {
			open.clear();
			for (Map<Long, List<FrontierEntry>> m : frontiers) m.clear();
			touchedUnloadedInPhase = false;
			bestBoundaryNode = null;
			bestBudgetNode = null;
			phaseStartH = evalH(startX, startY, startZ);
			int rootHeading = arrival != null && digs(arrival) && horizontal(arrival) ? heading(arrival) : NO_HEADING;
			Node root = new Node(startX, startY, startZ, 0, 0.0, phaseStartH, nextSeq(), null, null, rootHeading, false);
			insertFrontier(rootHeading, Goal.key(startX, startY, startZ), 0, 0.0);
			open.add(root);
		}

		public boolean isDone() {
			return finished != null;
		}

		public SearchResult result() {
			return finished;
		}

		public int expandedNodes() {
			return totalExpanded;
		}

		/**
		 * 先安全靠近可以走的那一段：路上不挖放、沒有超過一格的墜落，停點站得住、准許停下，而且比出發時更靠近目標。
		 * 規則沒有准許先靠近({@link PathRules#approach})或沒有這種停點時是空的。
		 */
		List<PathStep> approachPath() {
			return bestApproachNode == null ? List.of() : reconstruct(bestApproachNode);
		}

		public SearchResult runToCompletion() {
			int stepSize = Math.max(1, config.totalNodeBudget());
			while (!isDone()) {
				step(stepSize);
			}
			return finished;
		}

		/** 最多展開 {@code maxExpansions} 個節點；結束時回傳結果，尚未結束回傳 null。 */
		public SearchResult step(int maxExpansions) {
			if (finished != null) return finished;
			int quota = Math.max(1, maxExpansions);
			int doneThisStep = 0;

			while (doneThisStep < quota && finished == null) {
				if (side != null) {
					doneThisStep += advanceSide(quota - doneThisStep);
					continue;
				}
				if (totalExpanded >= config.totalNodeBudget()) {
					finished = concludeBudgetExhausted();
					break;
				}
				Node cur = open.poll();
				if (cur == null) {
					handlePhaseExhausted();
					continue;
				}
				if (isStale(cur)) continue;

				// 目標整個在未載入範圍：優先佇列按 f 遞增，輪到的節點已經比邊界候選差，候選不會再被換掉
				if (goalBeyondLoaded && bestBoundaryNode != null && cur.f > bestBoundaryNode.f + EPS) {
					finished = boundaryPartial();
					break;
				}

				// 只用既有通道時的繞路上限(優先佇列按 f 遞增，超過上限後剩餘節點全部超過)
				if (phase == 1 && cur.f > phase1Cap + EPS) {
					phase1PrunedByCap = true;
					open.clear();
					handlePhaseExhausted();
					continue;
				}

				if (ActionRules.reaches(goal, grid.cell(cur.x, cur.y, cur.z), cur.x, cur.y, cur.z)) {
					List<PathStep> path = reconstruct(cur);
					SearchResult found = buildResult(SearchResult.Status.REACHED, phase, phase1StopReason, path, cur.g, Set.of());
					if (!beginSecondPass(found)) finished = found;
					continue;
				}

				// 下界版在這麼多節點內沒有找到路：換成施工估計，從起點重新展開
				if (construction != null && !constructionActive && phase2Expanded >= PHASE_TWO_EXACT_NODES) {
					constructionActive = true;
					restart();
					continue;
				}

				totalExpanded++;
				doneThisStep++;
				if (phase == 1) phase1Expanded++;
				else phase2Expanded++;

				int unloadedBefore = rej.unloaded;
				scratch.clear();
				boolean allowNew = phase == 2;
				NavGrid here = buildsRoad ? builtAlong(cur) : grid;
				// 開路的兩頭補落腳處：起點只在這次搜尋從這條路的起點出發時(PathRules.padsStart)，終點只在目標是整條路的目的地時(不是一段)
				boolean padHere = buildsRoad && rules.padsStart() && cur.parent == null;
				Goal padGoal = buildsRoad && !(goal instanceof Goal.Ahead) ? goal : null;
				ActionRules.expand(here, rules, config, cur.x, cur.y, cur.z,
					cur.scaffoldUsed, availableScaffold, allowNew, cur.arrivedOnSolid,
					config.enabledDrivers(), padHere, padGoal, rej, scratch);

				boolean hitUnloadedHere = rej.unloaded > unloadedBefore;
				if (hitUnloadedHere) {
					touchedUnloadedInPhase = true;
					considerBoundaryCandidate(cur);
				}
				if (config.allowBudgetPartial()) {
					considerBudgetCandidate(cur);
				}
				if (rules.approach() && mode == Mode.SEARCH) {
					considerApproachCandidate(cur);
				}

				for (int i = 0; i < scratch.size(); i++) {
					PathStep st = scratch.get(i);
					int nextUsed = cur.scaffoldUsed + st.scaffoldUsed();
					if (nextUsed > availableScaffold) {
						rej.missingMaterial++;
						continue;
					}
					if (oneWay(cur, here, st)) {
						rej.oneWay++;
						continue;
					}
					if (zigzagInRock(cur, here, st) || fillsGoal(st)) continue;
					double ng = cur.g + st.costTicks() + roadExtra(st) + offLine(st.toX(), st.toZ()) + turnTiebreak(cur, st);
					long nKey = Goal.key(st.toX(), st.toY(), st.toZ());
					int nHeading = digs(st) || dugByRoad(here, st.toX(), st.toY(), st.toZ()) ? heading(st) : NO_HEADING;
					if (isDominated(nHeading, nKey, nextUsed, ng)) continue;

					double nh = evalH(st.toX(), st.toY(), st.toZ());
					if (phase == 1 && ng + nh > phase1Cap + EPS) {
						phase1PrunedByCap = true;
						continue;
					}
					if (!insertFrontier(nHeading, nKey, nextUsed, ng)) continue;

					// 挖放類動作的終點靠這一步改出來的地形支撐；落進水裡的終點照水裡的規則展開
					boolean solidLand = landsOnSolid(st.kind()) && !grid.cell(st.toX(), st.toY(), st.toZ()).isWater();
					open.add(new Node(st.toX(), st.toY(), st.toZ(), nextUsed, ng, nh, nextSeq(), cur, st, nHeading, solidLand));
				}
			}
			return finished;
		}

		/**
		 * 開路時這一步是單向的：疊上走到 {@code cur} 整條路({@code here}，見 {@link #builtAlong})與這一步的挖放之後，
		 * 從這一步的終點只用走的(摔落照同一份上限)一步回不到起點。要助跑跳過的缺口、往下超過一格、墊高後原地被方塊佔住，
		 * 都是這樣排掉的；挖掉這條路先前站過的地板也算(見 {@link #digsOutEarlierFloor})。不挖不放的平走與斜走反過來一定走得回去，不必問。
		 */
		private boolean oneWay(Node cur, NavGrid here, PathStep st) {
			if (!buildsRoad) return false;
			if (digsOutEarlierFloor(cur, st)) return true;
			if (st.changes().isEmpty() && st.fromY() == st.toY()
				&& (st.kind() == MoveKind.WALK || st.kind() == MoveKind.DIAGONAL)) return false;
			OverlayGrid built = new OverlayGrid(here);
			built.apply(st);
			backScratch.clear();
			ActionRules.expand(built, rules.walkOnly(), config, st.toX(), st.toY(), st.toZ(), 0, 0, false, false,
				config.enabledDrivers(), new ActionRules.Rejections(), backScratch);
			for (PathStep back : backScratch) {
				if (back.toX() == st.fromX() && back.toY() == st.fromY() && back.toZ() == st.fromZ()) return false;
			}
			return true;
		}

		/**
		 * 開路時這一步多算的往後幾趟的走路時間(見 {@link #ROAD_TRIPS})：這一步的水平長度(斜走 1.41 格)乘上平走一格的時間，
		 * 再乘上這一趟之外的趟數。上下不算長度：爬一格台階、走下坡的時間已經在這一步的價錢裡，
		 * 算進長度會為了少爬一格去挖一整條溝、為了不下坡去搭懸空的橋。
		 */
		private double roadExtra(PathStep st) {
			if (!buildsRoad) return 0.0;
			return roadTripTicks() * octile(st.toX() - st.fromX(), st.toZ() - st.fromZ());
		}

		/**
		 * 走到這一步終點時的來向，當成搜尋狀態的一部分(前緣分開記)：開路時是水平方向 (dx, dz) 各取正負號的編號 (dx+1)*3+(dz+1)，
		 * 沒有水平移動與不開路都是 {@link #NO_HEADING}(不開路時狀態只看位置與用掉的材料)。
		 */
		private int heading(PathStep st) {
			if (!buildsRoad) return NO_HEADING;
			return (Integer.signum(st.toX() - st.fromX()) + 1) * 3 + Integer.signum(st.toZ() - st.fromZ()) + 1;
		}

		/**
		 * 開路在岩石裡這一步的水平方向和走到 {@code cur} 那一步不一樣時的平手加價(見 {@link #TURN_TIEBREAK_TICKS})：兩步都有挖才算。
		 * 走既有地面不加：那裡兩旁沒有牆，照 {@link #OFF_LINE_TIEBREAK_TICKS} 貼著直線走，人自己會走直線。
		 */
		private double turnTiebreak(Node cur, PathStep st) {
			PathStep prev = cameBy(cur);
			if (!buildsRoad || prev == null || !digs(st) || !digs(prev) || !horizontal(st) || !horizontal(prev)) return 0.0;
			return sameDirection(prev, st) ? 0.0 : TURN_TIEBREAK_TICKS;
		}

		/**
		 * 開路這一步把方塊放進目的地要站的那兩格(腳、頭)：目的地就再也站不進去(遊戲測試：堡壘第 2 條額度用完時停在最接近的一點，
		 * 那一步正是在目的地鋪了一格路面、站在它上面，下一次搜尋只能回報目的地站不進去)。
		 */
		private boolean fillsGoal(PathStep st) {
			if (!buildsRoad || !(goal instanceof Goal.Block b)) return false;
			for (PathStep.BlockChange c : st.changes()) {
				if (c.kind() == PathStep.BlockChange.ChangeKind.PLACE && c.x() == b.x() && c.z() == b.z() && (c.y() == b.y() || c.y() == b.y() + 1)) {
					return true;
				}
			}
			return false;
		}

		/** 走到 {@code cur} 的那一步；起點是開路接著的前一步({@link #arrival})。 */
		private PathStep cameBy(Node cur) {
			return cur.via != null ? cur.via : cur.parent == null ? arrival : null;
		}

		/** 前一段走到起點的那一步，換成只帶方向與「有沒有挖」的步驟(挖的那一格記在起點)。 */
		private static PathStep arrivalStep(SearchConfig.Arrival a, int x, int y, int z) {
			if (a == null || a.toX() != x || a.toY() != y || a.toZ() != z) return null;
			List<PathStep.BlockChange> changes = a.dug() ? List.of(PathStep.BlockChange.breakBlock(x, y, z)) : List.of();
			return new PathStep(MoveKind.WALK, a.fromX(), a.fromY(), a.fromZ(), x, y, z, changes, 0, 0.0, 0, false, true);
		}

		/**
		 * 開路在岩石裡急轉彎(使用者定的路的規格：路是給玩家走的，不能一直轉彎)：走到 {@code cur} 那一步與這一步都有水平移動、
		 * 方向轉了 90 度以上(東接北的鋸齒、東接回頭往西、東北接東南)，而且轉彎牽涉到這條路自己開的路段(兩步之一有挖，
		 * 或轉彎處、這一步的終點是這條路挖開的；在自己挖的隧道裡回頭也算)。岩石裡轉彎只能一次 45 度，90 度的彎用一步斜挖
		 * (兩個轉角一起挖開，見 {@code ActionRules.tryDigDiagonal})接起來。東南西北互相垂直時，另一個轉角已經是空的
		 * (人自己會斜切過去)或挖不了(不准挖、挖不動、或有水或岩漿)就放行。走既有地面的轉彎不管。
		 * 來向是搜尋狀態的一部分(見 {@link #heading})，所以挑得到最便宜的不急轉路線。
		 */
		private boolean zigzagInRock(Node cur, NavGrid here, PathStep st) {
			PathStep prev = cameBy(cur);
			if (!buildsRoad || prev == null) return false;
			if (!horizontal(prev) || !horizontal(st)) return false;
			int px = Integer.signum(prev.toX() - prev.fromX()), pz = Integer.signum(prev.toZ() - prev.fromZ());
			int sx = Integer.signum(st.toX() - st.fromX()), sz = Integer.signum(st.toZ() - st.fromZ());
			if (px * sx + pz * sz > 0) return false;
			if (!digs(prev) && !digs(st) && !dugByRoad(here, cur.x, cur.y, cur.z) && !dugByRoad(here, st.toX(), st.toY(), st.toZ())) return false;
			if (!cardinal(prev) || !cardinal(st) || px * sx + pz * sz != 0) return true;
			// 另一個轉角：從上一步的起點往這一步的方向一格
			int cx = prev.fromX() + sx, cz = prev.fromZ() + sz;
			int low = Math.min(prev.fromY(), st.toY()), high = Math.max(prev.fromY(), st.toY()) + 1;
			boolean open = true;
			for (int y = low; y <= high; y++) {
				Cell c = here.cell(cx, y, cz);
				if (!c.isKnown() || c.isLava() || c.isWater()) return false;
				if (!c.passable() && (!c.breakable() || !here.canBreak(cx, y, cz))) return false;
				open &= c.passable();
			}
			return !open;
		}

		/** 腳或頭那一格本來擋路，是這條路到這裡為止挖開的({@code here} 疊上了這條路的挖放)。 */
		private boolean dugByRoad(NavGrid here, int x, int y, int z) {
			for (int by = y; by <= y + 1; by++) {
				if (!grid.cell(x, by, z).passable() && here.cell(x, by, z).passable()) return true;
			}
			return false;
		}

		private static boolean digs(PathStep st) {
			for (PathStep.BlockChange ch : st.changes()) {
				if (ch.kind() == PathStep.BlockChange.ChangeKind.BREAK) return true;
			}
			return false;
		}

		private static boolean horizontal(PathStep st) {
			return st.toX() != st.fromX() || st.toZ() != st.fromZ();
		}

		private static boolean cardinal(PathStep st) {
			return Math.abs(st.toX() - st.fromX()) + Math.abs(st.toZ() - st.fromZ()) == 1;
		}

		private static boolean sameDirection(PathStep a, PathStep b) {
			return Integer.signum(a.toX() - a.fromX()) == Integer.signum(b.toX() - b.fromX())
				&& Integer.signum(a.toZ() - a.fromZ()) == Integer.signum(b.toZ() - b.fromZ());
		}

		/** 這一趟之外的趟數走一格的時間。 */
		private double roadTripTicks() {
			return (ROAD_TRIPS - 1) * NavCosts.flatOneBlockTicks(rules.sprints());
		}

		/**
		 * 這一步挖掉了這條路先前站過的某一格的地板：那一段就再也走不回去(遊戲測試：地獄開路的台階來回折，
		 * 往下挖到上一層台階站的那一格，回程的 goto 只好墊方塊爬上去)。
		 */
		private static boolean digsOutEarlierFloor(Node cur, PathStep st) {
			for (PathStep.BlockChange ch : st.changes()) {
				if (ch.kind() != PathStep.BlockChange.ChangeKind.BREAK) continue;
				for (Node n = cur; n != null; n = n.parent) {
					if (n.x == ch.x() && n.y - 1 == ch.y() && n.z == ch.z()) return true;
				}
			}
			return false;
		}

		/**
		 * 開路時從 {@code cur} 往下展開用的地形：疊上走到這裡的每一步的挖放。開路一路都在改地形，不疊的話會把自己剛鋪好的
		 * 路面當成岩漿再鋪一次(轉彎時前一步補的側邊正是下一步的落腳面)，和採用前照整條路疊上去重查的結果對不起來
		 * (遊戲測試：地獄岩漿海上轉彎的鋪路被重查擋下)。沒有挖放的路段直接用原本的地形。
		 */
		private NavGrid builtAlong(Node cur) {
			List<PathStep> built = null;
			for (Node n = cur; n != null && n.via != null; n = n.parent) {
				if (n.via.changes().isEmpty()) continue;
				if (built == null) built = new ArrayList<>();
				built.add(n.via);
			}
			if (built == null) return grid;
			OverlayGrid overlay = new OverlayGrid(grid);
			for (int i = built.size() - 1; i >= 0; i--) overlay.apply(built.get(i));
			return overlay;
		}

		/** (x, z) 離開路直線的平手加價(見 {@link #OFF_LINE_TIEBREAK_TICKS})。 */
		private double offLine(int x, int z) {
			if (line == null) return 0.0;
			double px = x + 0.5 - line[0], pz = z + 0.5 - line[1];
			return OFF_LINE_TIEBREAK_TICKS * Math.abs(px * line[3] - pz * line[2]);
		}

		private void handlePhaseExhausted() {
			// 未載入邊界：先走部分路徑或回報 CHUNK_UNLOADED，不能說無路
			if (touchedUnloadedInPhase) {
				if (config.allowBoundaryPartial() && bestBoundaryNode != null) {
					finished = boundaryPartial();
				} else {
					finished = buildResult(SearchResult.Status.CHUNK_UNLOADED, phase, phase1StopReason, List.of(), 0.0, Set.of());
				}
				return;
			}

			// 材料候選數上限截斷過：沒有真的搜完，不能說無路
			if (frontierTruncated) {
				if (phase == 1) phase1StopReason = "candidates_truncated";
				finished = buildResult(SearchResult.Status.BUDGET_EXHAUSTED, phase, phase1StopReason, List.of(), 0.0, Set.of());
				return;
			}

			if (phase == 1) phase1StopReason = phase1PrunedByCap ? "detour_cap" : "no_existing_path";

			concludeNoPath(phase);
		}

		private SearchResult boundaryPartial() {
			List<PathStep> path = reconstruct(bestBoundaryNode);
			return buildResult(SearchResult.Status.PARTIAL, phase, phase1StopReason, path, bestBoundaryNode.g, Set.of());
		}

		private SearchResult concludeBudgetExhausted() {
			if (config.allowBudgetPartial() && bestBudgetNode != null) {
				List<PathStep> path = reconstruct(bestBudgetNode);
				return buildResult(SearchResult.Status.PARTIAL, phase, phase1StopReason, path, bestBudgetNode.g, Set.of());
			}
			// 碰過未載入邊界：已載入的範圍通常遠大於預算，搜不完不代表沒有路，先走到邊界候選再接著算。
			// 候選比起點離目標更遠時不走(未載入的那一側背對目標，走過去多半白走)
			if (config.allowBoundaryPartial() && bestBoundaryNode != null && bestBoundaryNode.h < phaseStartH - EPS) {
				return boundaryPartial();
			}
			return buildResult(SearchResult.Status.BUDGET_EXHAUSTED, phase, phase1StopReason, List.of(), 0.0, Set.of());
		}

		/**
		 * 現有驅動與材料下無路：先分辨是不是缺驅動、缺材料，都不是才回報無路。
		 * 診斷搜尋跟主搜尋一樣由 {@link #step(int)} 分次推進，不在一次呼叫裡跑完。
		 */
		private void concludeNoPath(int endedPhase) {
			noPathPhase = endedPhase;
			// 驅動清單沒有啟用全部動作時，放寬驅動再搜一次(規則、材料與保護不變；結果不執行)
			if (config.enableDiagnosticRelaxation() && config.enabledDrivers().size() < MoveKind.values().length) {
				SearchConfig relaxed = config
					.withDrivers(EnumSet.allOf(MoveKind.class))
					.withDiagnosticRelaxation(false)
					.withPartial(false, false);
				beginSide(Side.DRIVERS, Mode.DIAGNOSTIC, relaxed, availableScaffold);
				return;
			}
			afterDriverDiagnostic();
		}

		private void afterDriverDiagnostic() {
			if (rej.missingMaterial > 0 && config.enableDiagnosticRelaxation()) {
				SearchConfig sameDrivers = config.withDiagnosticRelaxation(false).withPartial(false, false);
				beginSide(Side.MATERIALS, Mode.DIAGNOSTIC, sameDrivers, availableScaffold + DIAGNOSTIC_EXTRA_SCAFFOLD);
				return;
			}
			finished = buildResult(SearchResult.Status.NO_PATH, noPathPhase, phase1StopReason, List.of(), 0.0, Set.of());
		}

		/** 診斷搜尋是不是沒查完：預算用完、碰到未載入而停下時，不能拿它的「沒找到」當成「補上也沒用」。 */
		private static boolean inconclusive(SearchResult diagnosis) {
			return diagnosis.status() == SearchResult.Status.BUDGET_EXHAUSTED || diagnosis.status() == SearchResult.Status.CHUNK_UNLOADED;
		}

		/**
		 * 施工估計找到路之後再找一次：施工估計找得快，但不是下界，找到的不一定最便宜。回傳有沒有開始找。
		 * <ul>
		 *   <li>路上要挖：動手前把剩下的額度都拿來照下界版找最便宜的路(挖一格的代價遠高於多等一秒)。</li>
		 *   <li>只是往上蓋(會沿著目標那一柱直直墊上去)：換成原估計值乘 {@link #SECOND_PASS_WEIGHT}、
		 *       在剩餘預算內最多 {@link #SECOND_PASS_NODES} 個節點。</li>
		 * </ul>
		 * 有更便宜的才換。
		 */
		private boolean beginSecondPass(SearchResult found) {
			if (mode != Mode.SEARCH || !constructionActive) return false;
			boolean digs = digs(found);
			if (!digs && !construction.buildsUpFrom(startY)) return false;
			int left = config.totalNodeBudget() - totalExpanded;
			int nodes = digs ? left : Math.min(SECOND_PASS_NODES, left);
			if (nodes <= 0) return false;
			firstPass = found;
			SearchConfig cfg = config.withBudget(nodes, config.perTickNodeQuota())
				.withDiagnosticRelaxation(false).withPartial(false, false);
			beginSide(Side.SECOND_PASS, digs ? Mode.CHEAPEST : Mode.SECOND_PASS, cfg, availableScaffold);
			return true;
		}

		private static boolean digs(SearchResult found) {
			for (PathStep st : found.steps()) {
				if (st.breakCount() > 0) return true;
			}
			return false;
		}

		private void beginSide(Side kind, Mode sideMode, SearchConfig cfg, int scaffold) {
			sideKind = kind;
			side = new Session(grid, startX, startY, startZ, goal, rules, scaffold, cfg, sideMode);
			if (side.isDone()) finishSide();
		}

		/** 推進附屬搜尋最多 {@code quota} 個節點，回傳這次用掉幾個(至少算 1，免得外層空轉)。 */
		private int advanceSide(int quota) {
			Session running = side;
			int before = running.expandedNodes();
			running.step(quota);
			int used = running.expandedNodes() - before;
			if (running.isDone()) finishSide();
			return Math.max(1, used);
		}

		private void finishSide() {
			SearchResult found = side.result();
			Side kind = sideKind;
			side = null;
			sideKind = null;
			boolean reached = found.status() == SearchResult.Status.REACHED;
			if (kind == Side.SECOND_PASS) {
				// 第二次嘗試的節點併進這次搜尋的統計
				totalExpanded += found.stats().expandedNodes();
				phase2Expanded += found.stats().expandedNodes();
				boolean cheaper = reached && found.totalCost() < firstPass.totalCost() - EPS;
				SearchResult taken = cheaper ? found : firstPass;
				firstPass = null;
				finished = buildResult(SearchResult.Status.REACHED, 2, phase1StopReason, taken.steps(), taken.totalCost(), Set.of());
				return;
			}
			// 診斷沒查完：現有驅動與材料下無路是確定的，但缺的是不是驅動或材料沒有答案，結果要帶著這個記號
			if (inconclusive(found)) undiagnosed = true;
			if (kind == Side.MATERIALS) {
				finished = buildResult(reached ? SearchResult.Status.MISSING_MATERIALS : SearchResult.Status.NO_PATH,
					noPathPhase, phase1StopReason, List.of(), 0.0, Set.of());
				return;
			}
			if (reached) {
				EnumSet<MoveKind> missing = EnumSet.noneOf(MoveKind.class);
				for (PathStep st : found.steps()) {
					if (!config.enabledDrivers().contains(st.kind())) missing.add(st.kind());
				}
				if (!missing.isEmpty()) {
					finished = buildResult(SearchResult.Status.MISSING_DRIVER, noPathPhase, phase1StopReason, List.of(), 0.0, missing);
					return;
				}
			}
			afterDriverDiagnostic();
		}

		private void considerBoundaryCandidate(Node node) {
			if (node.parent == null) return;
			if (!isValidPartialStop(node)) return;
			if (bestBoundaryNode == null || betterPartial(node, bestBoundaryNode)) {
				bestBoundaryNode = node;
			}
		}

		private void considerBudgetCandidate(Node node) {
			if (node.parent == null) return;
			if (!isValidPartialStop(node)) return;
			if (bestBudgetNode == null || (buildsRoad ? closerPartial(node, bestBudgetNode) : betterPartial(node, bestBudgetNode))) {
				bestBudgetNode = node;
			}
		}

		private void considerApproachCandidate(Node node) {
			if (node.parent == null || node.committed || node.h >= startH - EPS) return;
			Node best = bestApproachNode;
			if (best != null && (node.h > best.h || (node.h == best.h && node.g >= best.g))) return;
			if (!isValidPartialStop(node)) return;
			bestApproachNode = node;
		}

		private boolean isValidPartialStop(Node node) {
			// 必須站得住(或可浮水/攀爬)且符合上層(如反射)的安全條件
			Cell feet = grid.cell(node.x, node.y, node.z);
			boolean stable = !Double.isNaN(ActionRules.standSurfaceY(grid, node.x, node.y, node.z))
				|| feet.isWater() || feet.isClimbable() || node.arrivedOnSolid;
			if (!stable) return false;
			return grid.partialStopAllowed(node.x, node.y, node.z);
		}

		/** 部分路徑候選排序：先比「已走成本加估計值」(f)最小，再比估計值(h)最小，最後比展開序號(固定順序)。 */
		private static boolean betterPartial(Node a, Node b) {
			int c = Double.compare(a.f, b.f);
			if (c != 0) return c < 0;
			c = Double.compare(a.h, b.h);
			if (c != 0) return c < 0;
			return a.seq < b.seq;
		}

		/**
		 * 開路時預算用完的停點：離目標最近的(估計值 h 最小)，同樣近取已走成本小的，最後比展開序號。
		 * 開路的施工(鋪岩漿、挖階梯)讓 f 沿路一直上升，照 f 挑只會停在出發後一兩步；每一步都走得回來，往前停不會困住。
		 */
		private static boolean closerPartial(Node a, Node b) {
			int c = Double.compare(a.h, b.h);
			if (c != 0) return c < 0;
			c = Double.compare(a.g, b.g);
			if (c != 0) return c < 0;
			return a.seq < b.seq;
		}

		static boolean landsOnSolid(MoveKind kind) {
			return switch (kind) {
				case SHAVE_AND_STEP, DIG_HORIZONTAL, DIG_ASCEND, DIG_DESCEND, DIG_DOWN, PILLAR_UP, BRIDGE, PAVE -> true;
				default -> false;
			};
		}

		private double evalH(int x, int y, int z) {
			if (zeroHeuristic) return 0.0;
			double base = heuristic.estimate(x, y, z);
			if (mode == Mode.SECOND_PASS) return base * SECOND_PASS_WEIGHT;
			double one = phase == 2 && constructionActive ? construction.estimate(x, y, z, base) : base;
			// 開路：往後幾趟至少還要走的水平距離(和 roadExtra 同一把尺，不會高估)：到目的地那一欄，或沿直線還要推進的格數
			if (line != null) {
				one += roadTripTicks() * (goal instanceof Goal.Ahead a ? a.distance(x, y, z) : octile(goalColumn[0] - x, goalColumn[1] - z));
			}
			return one;
		}

		private long nextSeq() {
			return seqCounter++;
		}

		/** 檢查 (key, used, g) 是否已被既有 Pareto 候選支配(材料 <= 且成本 <=)。 */
		private boolean isDominated(int heading, long key, int used, double g) {
			List<FrontierEntry> list = frontiers.get(heading).get(key);
			if (list == null) return false;
			for (int i = 0; i < list.size(); i++) {
				FrontierEntry e = list.get(i);
				if (e.used() > used) break; // 按 used 遞增排序
				if (e.g() <= g + EPS) return true;
			}
			return false;
		}

		/** 檢查剛從 open 彈出的節點是否已被後續更好的候選淘汰。 */
		private boolean isStale(Node n) {
			List<FrontierEntry> list = frontiers.get(n.heading).get(Goal.key(n.x, n.y, n.z));
			if (list == null) return true;
			for (int i = 0; i < list.size(); i++) {
				FrontierEntry e = list.get(i);
				if (e.used() == n.scaffoldUsed) return n.g > e.g() + EPS;
				if (e.used() < n.scaffoldUsed && e.g() <= n.g + EPS) return true;
			}
			return true;
		}

		/** 將 (used, g) 插入 Pareto 前緣並移除被其支配的舊項目；超過上限時淘汰最大 used 並記截斷。 */
		private boolean insertFrontier(int heading, long key, int used, double g) {
			List<FrontierEntry> list = frontiers.get(heading).computeIfAbsent(key, _ -> new ArrayList<>(2));
			int insertAt = list.size();
			for (int i = 0; i < list.size(); i++) {
				FrontierEntry e = list.get(i);
				if (e.used() <= used && e.g() <= g + EPS) return false;
				if (e.used() >= used && insertAt == list.size()) insertAt = i;
			}
			// 移除所有被新候選嚴格支配的(used >= newUsed 且 g >= newG)
			for (int i = list.size() - 1; i >= insertAt; i--) {
				FrontierEntry e = list.get(i);
				if (e.used() >= used && e.g() >= g - EPS) {
					list.remove(i);
				}
			}
			list.add(insertAt, new FrontierEntry(used, g));
			int maxAllowed = Math.max(1, config.maxCandidatesPerCell());
			if (list.size() > maxAllowed) {
				list.remove(list.size() - 1);
				frontierTruncated = true;
			}
			if (list.size() > maxFrontierPerCell) maxFrontierPerCell = list.size();
			return true;
		}

		private List<PathStep> reconstruct(Node end) {
			List<PathStep> out = new ArrayList<>();
			for (Node cur = end; cur.parent != null; cur = cur.parent) {
				out.add(cur.via);
			}
			Collections.reverse(out);
			return out;
		}

		private SearchResult buildResult(SearchResult.Status status, int endedPhase, String p1Reason,
										 List<PathStep> steps, double cost, Set<MoveKind> missing) {
			int breaks = 0, places = 0;
			for (PathStep s : steps) {
				breaks += s.breakCount();
				places += s.placeCount();
			}
			SearchResult.SearchStats stats = new SearchResult.SearchStats(
				config.goalVersion(), startX, startY, startZ,
				totalExpanded, phase1Expanded, phase2Expanded, config.totalNodeBudget(),
				maxFrontierPerCell, frontierTruncated,
				rej.protectedBlock, rej.noScaffold, rej.danger, rej.breath, rej.unloaded,
				rej.fallLimit, rej.missingMaterial, rej.oneWay,
				steps.size(), breaks, places);
			return new SearchResult(status, endedPhase, p1Reason, steps, cost, missing,
				undiagnosed && status == SearchResult.Status.NO_PATH, stats);
		}
	}

	/** 目標端預檢：只對列舉得完的有限目標做嚴格可證明的不可達排除；有任何未知格或無法列舉時交回正常搜尋。 */
	static final class GoalPrecheck {
		/** 逐格列舉的目標格數上限(設計取捨：預檢每格要查周圍十幾格，超過就交回正常搜尋，代價是那種目標沒有預檢)。 */
		private static final int MAX_ENUMERATED_TARGETS = 64;
		/** {@link Goal.Near} 逐格列舉的半徑上限(半徑 2 的球是 33 格，在 {@link #MAX_ENUMERATED_TARGETS} 內；半徑 3 是 123 格)。 */
		private static final int MAX_ENUMERATED_RANGE = 2;
		/** 逐欄查未載入的半徑上限(設計取捨：半徑 16 是 33×33 = 1,089 欄，一次搜尋只查一次；更大的範圍當成不確定)。 */
		private static final int MAX_PROBED_RANGE = 16;

		private GoalPrecheck() {
		}

		static boolean isProvablyUnreachable(NavGrid grid, int startX, int startY, int startZ,
											 Goal goal, PathRules rules, int availableScaffold) {
			List<int[]> targets = new ArrayList<>();
			if (!enumerateTargets(goal, targets)) return false;
			if (targets.isEmpty()) return true;

			for (int[] t : targets) {
				int x = t[0], y = t[1], z = t[2];
				if (x == startX && y == startY && z == startZ) return false;
				if (!isTargetCellImpossible(grid, x, y, z, rules, availableScaffold)) return false;
			}
			return true;
		}

		/**
		 * 目標的每一格是不是都在未載入範圍。只回答確定的情況：列舉得完的目標逐格看，
		 * 整欄的目標在 {@code probeY} 這一層看那一欄(未載入的欄每一層都未載入)；範圍太大或列舉不完時回 false。
		 */
		static boolean isBeyondLoaded(NavGrid grid, int probeY, Goal goal) {
			return switch (goal) {
				case Goal.Column c -> grid.cell(c.x(), probeY, c.z()).isUnloaded();
				case Goal.NearColumn nc -> columnsUnloaded(grid, probeY, nc.x(), nc.z(), nc.range());
				case Goal.Near n when n.range() > MAX_ENUMERATED_RANGE -> columnsUnloaded(grid, n.y(), n.x(), n.z(), n.range());
				case Goal.AnyOf any -> {
					for (Goal part : any.goals()) if (!isBeyondLoaded(grid, probeY, part)) yield false;
					yield true;
				}
				case Goal.Within w -> isBeyondLoaded(grid, probeY, w.goal());
				case Goal.Away _, Goal.Ahead _ -> false;
				case Goal.Block _, Goal.Beside _, Goal.Near _, Goal.Landing _ -> {
					List<int[]> targets = new ArrayList<>();
					if (!enumerateTargets(goal, targets) || targets.isEmpty()) yield false;
					for (int[] t : targets) {
						if (!grid.cell(t[0], t[1], t[2]).isUnloaded()) yield false;
					}
					yield true;
				}
			};
		}

		/** 以 (cx, cz) 為中心、半徑 {@code range} 的方形範圍內，每一欄在 {@code y} 這一層是不是都未載入。 */
		private static boolean columnsUnloaded(NavGrid grid, int y, int cx, int cz, int range) {
			if (range > MAX_PROBED_RANGE) return false;
			for (int x = cx - range; x <= cx + range; x++) {
				for (int z = cz - range; z <= cz + range; z++) {
					if (!grid.cell(x, y, z).isUnloaded()) return false;
				}
			}
			return true;
		}

		static boolean enumerateTargets(Goal goal, List<int[]> out) {
			return switch (goal) {
				case Goal.Block b -> add(out, b.x(), b.y(), b.z());
				case Goal.Beside b -> {
					int gx = b.x(), gy = b.y(), gz = b.z();
					int[][] pts = {
						{gx, gy, gz}, {gx, gy - 1, gz}, {gx, gy + 1, gz}, {gx, gy - 2, gz},
						{gx + 1, gy, gz}, {gx - 1, gy, gz}, {gx, gy, gz + 1}, {gx, gy, gz - 1},
						{gx + 1, gy - 1, gz}, {gx - 1, gy - 1, gz}, {gx, gy - 1, gz + 1}, {gx, gy - 1, gz - 1}
					};
					for (int[] p : pts) if (!add(out, p[0], p[1], p[2])) yield false;
					yield true;
				}
				case Goal.Near n -> {
					if (n.range() > MAX_ENUMERATED_RANGE) yield false;
					int r = n.range();
					for (int dx = -r; dx <= r; dx++) {
						for (int dy = -r; dy <= r; dy++) {
							for (int dz = -r; dz <= r; dz++) {
								if (dx * dx + dy * dy + dz * dz <= r * r) {
									if (!add(out, n.x() + dx, n.y() + dy, n.z() + dz)) yield false;
								}
							}
						}
					}
					yield true;
				}
				case Goal.Landing l -> {
					if (l.cells().size() > MAX_ENUMERATED_TARGETS) yield false;
					for (long k : l.cells()) {
						if (!add(out, (int) (k >> 38), (int) (k << 52 >> 52), (int) (k << 26 >> 38))) yield false;
					}
					yield true;
				}
				case Goal.AnyOf any -> {
					for (Goal part : any.goals()) if (!enumerateTargets(part, out)) yield false;
					yield true;
				}
				case Goal.Within w -> {
					List<int[]> inner = new ArrayList<>();
					if (!enumerateTargets(w.goal(), inner)) yield false;
					for (int[] p : inner) {
						if (w.region().contains(p[0], p[1], p[2]) && !add(out, p[0], p[1], p[2])) yield false;
					}
					yield true;
				}
				// Column、NearColumn、Away、Ahead 列舉不完，直接交回正常搜尋
				case Goal.Column _, Goal.NearColumn _, Goal.Away _, Goal.Ahead _ -> false;
			};
		}

		private static boolean add(List<int[]> out, int x, int y, int z) {
			if (out.size() >= MAX_ENUMERATED_TARGETS) return false;
			out.add(new int[]{x, y, z});
			return true;
		}

		private static boolean isTargetCellImpossible(NavGrid grid, int x, int y, int z,
													  PathRules rules, int availableScaffold) {
			Cell feet = grid.cell(x, y, z);
			Cell head = grid.cell(x, y + 1, z);
			Cell below = grid.cell(x, y - 1, z);
			if (!feet.isKnown() || !head.isKnown() || !below.isKnown()) return false;
			// 腳或頭本身不可通行、不可破壞、非水非門非梯，則無法站進此格
			if (!canBecomePassable(grid, x, y, z, feet, rules)) return true;
			if (!canBecomePassable(grid, x, y + 1, z, head, rules)) return true;
			// 腳下無支撐、不能墊腳、且本身非水非梯，則無法落腳
			if (!feet.isWater() && !feet.isClimbable() && !feet.lowFloor()) {
				boolean floorOk = below.solidSupport() && !below.isHarmful() && !below.isLava();
				boolean canBuildFloor = rules.places() && availableScaffold > 0 && below.replaceable() && grid.canPlace(x, y - 1, z);
				// 開路會把岩漿或會傷人的地板換成路面(見 ActionRules 的 PAVE)
				boolean canPave = rules.builds() && availableScaffold > 0 && (below.isLava() || below.isHarmful()) && grid.canPlace(x, y - 1, z);
				if (!floorOk && !canBuildFloor && !canPave) return true;
			}
			// 若目標格本身可站，檢查是否被完全密封(六個方向全部已知且不可進入)
			for (int[] d : ActionRules.CARDINALS) {
				int nx = x + d[0], nz = z + d[1];
				for (int dy = -1; dy <= 1; dy++) {
					Cell nf = grid.cell(nx, y + dy, nz);
					Cell nh = grid.cell(nx, y + dy + 1, nz);
					if (!nf.isKnown() || !nh.isKnown()) return false;
					if (canBecomePassable(grid, nx, y + dy, nz, nf, rules)
						&& canBecomePassable(grid, nx, y + dy + 1, nz, nh, rules)) {
						return false;
					}
				}
			}
			// 也檢查正上方(墜落/下挖進入)與正下方(墊高/攀爬進入)
			Cell above = grid.cell(x, y + 2, z);
			if (!above.isKnown() || canBecomePassable(grid, x, y + 2, z, above, rules)) return false;
			if (below.isWater() || below.isClimbable() || (rules.places() && availableScaffold > 0)) return false;
			return true;
		}

		private static boolean canBecomePassable(NavGrid grid, int x, int y, int z, Cell c, PathRules rules) {
			if (!c.isKnown()) return true;
			if (c.isHarmful() || c.isLava()) return false;
			if (!rules.portals() && c.hazard() == Cell.HazardKind.PORTAL) return false;
			if (c.passable() || c.isWater() || c.isClimbable()) return true;
			if (c.door() == Cell.DoorKind.WOOD_DOOR || c.door() == Cell.DoorKind.FENCE_GATE) return true;
			if (c.door() == Cell.DoorKind.IRON_DOOR) {
				for (int[] d : ActionRules.CARDINALS) {
					if (grid.hasIronDoorSwitch(x + d[0], y, z + d[1], x, y, z)) return true;
				}
				return false;
			}
			return rules.breaks() && c.breakable() && Double.isFinite(c.breakTicks()) && grid.canBreak(x, y, z);
		}
	}
}
