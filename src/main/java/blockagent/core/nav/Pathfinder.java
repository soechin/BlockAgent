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
 *   <li>每個節點看到的世界是原始世界疊上走到它的這條路自己挖放過的方塊({@link Session#viewAt})：後面的步驟站得上前面挖開、墊好的格子，
 *       也不會站上前面挖掉的地板，排出的路和採用前重查({@link PathValidator})看到的是同一個世界。去重仍只看位置：
 *       同一格只留走到那裡最便宜的路，另一條路挖開的格子不會因此在這裡看得到。</li>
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
	 * 要挖的路再找一次最便宜的路最多多展開幾個節點(實測調校：全部離線測試裡，這一輪找到更便宜的路只有一次，
	 * 用了 4,795 個節點(OwnNavDigTest 的鐵門屋)；其餘不是證明先找到的就是最便宜，就是用完剩下的額度也沒找到。
	 * 取 5,000，等於最多多等 10 tick；原本是把剩下的額度用完，最多多等約 28 tick)。
	 */
	static final int DIG_SECOND_PASS_NODES = 5_000;

	/**
	 * 開放挖放的搜尋先照下界版的估計值展開幾個節點，還沒找到才換成施工估計(實測調校：{@code NavExperimentsTest} 的坍塌礦道，
	 * 儲藏室有箱子時落石 1、2、4 格下界版不到 300 個節點就找到「只清落石、接回礦道」的最便宜路線；
	 * 取 1,000 個留餘裕，代價是純垂直施工多等 2 tick)。
	 */
	static final int PHASE_TWO_EXACT_NODES = 1_000;
	/**
	 * 展開一個節點時疊上離它水平(東南西北各自)幾欄內的挖放(幾何推導：不開路的動作讀到的格子最遠在兩欄外：補缺口走到對岸，
	 * 以及挖隔壁那一格時看它再隔壁有沒有岩漿；上下不限，墜落與往下挖會一路往下看)。更遠的挖放這次展開讀不到，不疊，
	 * 附近沒有挖放時直接讀原始世界。開路({@link PathRules#builds})補路邊、封岩漿看得更遠，整條路的挖放都疊。
	 */
	static final int OVERLAY_REACH = 2;

	/**
	 * 換成施工估計之後，每展開幾個節點有一個改從下界版的佇列拿(多佇列 A*，兩個佇列共用前緣)。施工估計照垂直施工估，不是下界：
	 * 實際地形比它估的好走時(trip 1263：走一段再挖 3 格就到)，只照它排會把整個預算花在別處；下界版的佇列照走路與挖掘的下界往外擴，
	 * 輪流拿就不會整個預算押在一邊。
	 * 實測調校(離線全套、12-19 trip 1263 與 1276 的實際地形)：每 2 個拿 1 個時 1263 用 10,201 個節點找到路，但走路情境
	 * {@code road_to_far_gate} 等待輪數加倍、路線變長；每 3 個拿 1 個時 1263 用 13,152 個(原本 15,000 個用完沒找到)，
	 * 其他情境的路線都沒變，全套展開總數少 0.7%，最多的 {@code rolling_slope} 多 33%；每 4 個拿 1 個時 1263 要用滿 15,000 個。
	 */
	static final int LOWER_BOUND_TURN = 3;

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
		/**
		 * 開放開闢新通道，估計值照下界版(走路的下界加挖掘下界場)：多半找到的就是最便宜的路；剩下的路要經過自己先前挖開的格子時
		 * 挖掘下界場會多算({@link DigField})，這時不保證。
		 */
		CHEAPEST
	}

	private Pathfinder() {
	}

	/** 建立可分次推進的搜尋工作階段。 */
	public static Session start(NavGrid grid, int startX, int startY, int startZ,
								Goal goal, PathRules rules, int availableScaffold, SearchConfig config) {
		return new Session(grid, startX, startY, startZ, goal, rules, Math.max(0, availableScaffold), config, Mode.SEARCH, null,
			Double.POSITIVE_INFINITY);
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
			allowNewPassage ? Mode.EXACT : Mode.EXACT_EXISTING, null, Double.POSITIVE_INFINITY);
		return s.runToCompletion();
	}

	private record FrontierEntry(int used, double g) {
	}

	private static final class Node {
		final int x, y, z;
		final int scaffoldUsed;
		final double g;
		final double h;
		final double f;
		/** 下界版的估計值(走路的下界加挖掘下界場，不含施工估計)；換成施工估計之後，另一個佇列照 g 加它排。 */
		final double hLow;
		/** 已經展開過(同一個節點同時在兩個佇列裡，從其中一個拿出來展開後，另一個裡的跳過)。 */
		boolean expanded;
		final long seq;
		final Node parent;
		final PathStep via;
		/** 走到這裡的路上有沒有挖放或超過一格的墜落：有的話走過去不一定回得來。 */
		final boolean committed;
		/** 走到這裡的路上最後一個有挖放的步驟走到的節點(可能是自己)；沒有挖放是 null。往前接著問它的父節點，串起整條路的挖放。 */
		final Node lastChange;
		Node(int x, int y, int z, int scaffoldUsed, double g, double h, double hLow, long seq,
			 Node parent, PathStep via) {
			this.x = x;
			this.y = y;
			this.z = z;
			this.scaffoldUsed = scaffoldUsed;
			this.g = g;
			this.h = h;
			this.f = g + h;
			this.hLow = hLow;
			this.seq = seq;
			this.parent = parent;
			this.via = via;
			this.committed = parent != null && (parent.committed || !via.changes().isEmpty() || via.fromY() - via.toY() > 1);
			this.lastChange = via != null && !via.changes().isEmpty() ? this : parent == null ? null : parent.lastChange;
		}
	}

	private static final Comparator<Node> NODE_ORDER = (a, b) -> {
		int c = Double.compare(a.f, b.f);
		if (c != 0) return c;
		c = Double.compare(a.h, b.h);
		if (c != 0) return c;
		return Long.compare(a.seq, b.seq);
	};

	private static final Comparator<Node> LOWER_BOUND_ORDER = (a, b) -> {
		int c = Double.compare(a.g + a.hLow, b.g + b.hLow);
		if (c != 0) return c;
		c = Double.compare(a.hLow, b.hLow);
		if (c != 0) return c;
		return Long.compare(a.seq, b.seq);
	};

	/** 可分次推進的單次搜尋工作階段。 */
	public static final class Session {
		private final NavGrid grid;
		private final int startX, startY, startZ;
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
		/** 挖掘下界場；開放挖放的搜尋先照下界版展開 {@link #PHASE_TWO_EXACT_NODES} 個節點還沒找到才建，附屬搜尋沿用主搜尋建好的。 */
		private DigField digField;
		/** 估計值加上 {@link #digField}(建好、而且不是到處都是 0)。 */
		private boolean digFieldOn;
		/** 正在分次建 {@link #digField}。 */
		private boolean buildingField;
		/** 已經做過「下界版展開夠多還沒找到」的切換。 */
		private boolean lateSwitched;
		/**
		 * 只找比這更便宜的路(再找一次最便宜的路時是先找到的那條的成本)：f 不比它小的節點不展開(估計值照下界版，
		 * 只在剩下的路要經過自己先前挖開的格子時多算，見 {@link DigField})。
		 */
		private final double costBound;
		/** 起點到目標的估計值(下界版)。 */
		private final double startH;
		/** 根節點的估計值(換成施工估計之後和 {@link #startH} 不同)。 */
		private double phaseStartH;
		private final double phase1Cap;

		private final ActionRules.Rejections rej = new ActionRules.Rejections();
		private final List<PathStep> scratch = new ArrayList<>(32);
		private final PriorityQueue<Node> open = new PriorityQueue<>(NODE_ORDER);
		/** 換成施工估計之後的第二個佇列：照下界版的估計值排，和 {@link #open} 輪流展開，共用前緣(同一格的成本)。 */
		private final PriorityQueue<Node> lowerOpen = new PriorityQueue<>(LOWER_BOUND_ORDER);
		/** 換成施工估計之後從佇列拿過幾次(決定下一個從哪個佇列拿)。 */
		private int pops;
		/** 每個狀態(位置)的 Pareto 前緣：用掉的材料與成本。 */
		private final Map<Long, List<FrontierEntry>> frontier = new HashMap<>();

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
				PathRules rules, int availableScaffold, SearchConfig config, Mode mode, DigField field, double costBound) {
			this.mode = mode;
			this.costBound = costBound;
			this.digField = field;
			// 找最便宜的路一開始就用主搜尋建好的場(照下界版算，見 Mode.CHEAPEST)
			this.digFieldOn = mode == Mode.CHEAPEST && field != null && field.done() && !field.trivial();
			this.grid = grid;
			this.startX = startX;
			this.startY = startY;
			this.startZ = startZ;
			this.goal = goal;
			this.rules = rules;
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
			lowerOpen.clear();
			frontier.clear();
			touchedUnloadedInPhase = false;
			bestBoundaryNode = null;
			bestBudgetNode = null;
			phaseStartH = evalH(startX, startY, startZ);
			Node root = new Node(startX, startY, startZ, 0, 0.0, phaseStartH, lowerBoundH(startX, startY, startZ), nextSeq(), null, null);
			insertFrontier(Goal.key(startX, startY, startZ), 0, 0.0);
			push(root);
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
				if (buildingField) {
					int used = digField.advance(Math.min(quota - doneThisStep, config.totalNodeBudget() - totalExpanded));
					doneThisStep += used;
					totalExpanded += used;
					phase2Expanded += used;
					if (digField.done()) {
						buildingField = false;
						switchLate();
					}
					continue;
				}
				boolean fromLower = twoQueues() && ++pops % LOWER_BOUND_TURN == 0;
				Node cur = poll(fromLower ? lowerOpen : open);
				if (cur == null) cur = poll(fromLower ? open : lowerOpen);
				if (cur == null) {
					handlePhaseExhausted();
					continue;
				}
				if (isStale(cur)) continue;

				// 目標整個在未載入範圍：優先佇列按 f 遞增，輪到的節點已經比邊界候選差，候選不會再被換掉
				if (!fromLower && goalBeyondLoaded && bestBoundaryNode != null && cur.f > bestBoundaryNode.f + EPS) {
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

				NavGrid view = viewAt(cur);
				if (ActionRules.reaches(goal, view.cell(cur.x, cur.y, cur.z), cur.x, cur.y, cur.z)) {
					List<PathStep> path = reconstruct(cur);
					SearchResult found = buildResult(SearchResult.Status.REACHED, phase, phase1StopReason, path, cur.g, Set.of());
					if (!beginSecondPass(found)) finished = found;
					continue;
				}

				// 下界版在這麼多節點內沒有找到路：建挖掘下界場、換上施工估計，從起點重新展開
				if (!lateSwitched && phase == 2 && phase2Expanded >= PHASE_TWO_EXACT_NODES && (mode == Mode.SEARCH || mode == Mode.DIAGNOSTIC)) {
					lateSwitched = true;
					if (digField == null && !config.allowBudgetPartial()) {
						digField = DigField.prepare(grid, goal, rules);
					}
					if (digField != null && !digField.done()) {
						// 建好之後才決定要不要重來：沒有改變任何估計值時這個節點照常展開
						push(cur);
						buildingField = true;
						continue;
					}
					if (switchLate()) continue;
				}

				cur.expanded = true;
				totalExpanded++;
				doneThisStep++;
				if (phase == 1) phase1Expanded++;
				else phase2Expanded++;

				int unloadedBefore = rej.unloaded;
				scratch.clear();
				boolean allowNew = phase == 2;
				// 站不站得住照這一格在 view 裡的樣子判斷(挖放出來的地板 view 裡看得到)，和採用前重查、從這裡重搜一樣
				ActionRules.expand(view, rules, config, cur.x, cur.y, cur.z,
					cur.scaffoldUsed, availableScaffold, allowNew, false,
					config.enabledDrivers(), rej, scratch);

				boolean hitUnloadedHere = rej.unloaded > unloadedBefore;
				if (hitUnloadedHere) {
					touchedUnloadedInPhase = true;
					considerBoundaryCandidate(cur, view);
				}
				if (config.allowBudgetPartial()) {
					considerBudgetCandidate(cur, view);
				}
				if (rules.approach() && mode == Mode.SEARCH) {
					considerApproachCandidate(cur, view);
				}

				for (int i = 0; i < scratch.size(); i++) {
					PathStep st = scratch.get(i);
					int nextUsed = cur.scaffoldUsed + st.scaffoldUsed();
					if (nextUsed > availableScaffold) {
						rej.missingMaterial++;
						continue;
					}
					double ng = cur.g + st.costTicks();
					long nKey = Goal.key(st.toX(), st.toY(), st.toZ());
					if (isDominated(nKey, nextUsed, ng)) continue;

					double nh = evalH(st.toX(), st.toY(), st.toZ());
					// 挖掘下界場是無限大：不挖穿挖不動的方塊就到不了，不必展開
					if (digFieldOn && nh == Double.POSITIVE_INFINITY) continue;
					if (ng + nh >= costBound - EPS) continue;
					if (phase == 1 && ng + nh > phase1Cap + EPS) {
						phase1PrunedByCap = true;
						continue;
					}
					if (!insertFrontier(nKey, nextUsed, ng)) continue;

					double nLow = twoQueues() ? lowerBoundH(st.toX(), st.toY(), st.toZ()) : nh;
					push(new Node(st.toX(), st.toY(), st.toZ(), nextUsed, ng, nh, nLow, nextSeq(), cur, st));
				}
			}
			return finished;
		}

		/**
		 * 下界版展開夠多還沒找到之後換估計值：挖掘下界場建好而且不是到處都是 0 就加上，有施工估計就換上；有任何改變時從起點重來。
		 * 回傳有沒有重來。
		 */
		private boolean switchLate() {
			boolean changed = false;
			if (digField != null && digField.done() && !digField.trivial()) {
				digFieldOn = true;
				changed = true;
			}
			if (construction != null) {
				constructionActive = true;
				changed = true;
			}
			if (changed) restart();
			return changed;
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
				beginSide(Side.DRIVERS, Mode.DIAGNOSTIC, relaxed, availableScaffold, Double.POSITIVE_INFINITY);
				return;
			}
			afterDriverDiagnostic();
		}

		private void afterDriverDiagnostic() {
			if (rej.missingMaterial > 0 && config.enableDiagnosticRelaxation()) {
				SearchConfig sameDrivers = config.withDiagnosticRelaxation(false).withPartial(false, false);
				beginSide(Side.MATERIALS, Mode.DIAGNOSTIC, sameDrivers, availableScaffold + DIAGNOSTIC_EXTRA_SCAFFOLD, Double.POSITIVE_INFINITY);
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
		 *   <li>路上要挖：動手前照下界版找最便宜的路(挖一格的代價遠高於多等一秒)，最多 {@link #DIG_SECOND_PASS_NODES} 個節點；
		 *       只找比先找到的更便宜的路，估計值也加上主搜尋建好的挖掘下界場，所以多半很快就排除掉其他的路(場在剩下的路要經過
		 *       自己先前挖開的格子時會多算，這種路可能被排除掉，見 {@link DigField})。</li>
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
			int nodes = Math.min(digs ? DIG_SECOND_PASS_NODES : SECOND_PASS_NODES, left);
			if (nodes <= 0) return false;
			firstPass = found;
			SearchConfig cfg = config.withBudget(nodes, config.perTickNodeQuota())
				.withDiagnosticRelaxation(false).withPartial(false, false);
			beginSide(Side.SECOND_PASS, digs ? Mode.CHEAPEST : Mode.SECOND_PASS, cfg, availableScaffold,
				digs ? found.totalCost() : Double.POSITIVE_INFINITY);
			return true;
		}

		private static boolean digs(SearchResult found) {
			for (PathStep st : found.steps()) {
				if (st.breakCount() > 0) return true;
			}
			return false;
		}

		private void beginSide(Side kind, Mode sideMode, SearchConfig cfg, int scaffold, double bound) {
			sideKind = kind;
			DigField shared = digField != null && digField.done() ? digField : null;
			side = new Session(grid, startX, startY, startZ, goal, rules, scaffold, cfg, sideMode, shared, bound);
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

		private void considerBoundaryCandidate(Node node, NavGrid view) {
			if (node.parent == null) return;
			if (!isValidPartialStop(node, view)) return;
			if (bestBoundaryNode == null || betterPartial(node, bestBoundaryNode)) {
				bestBoundaryNode = node;
			}
		}

		private void considerBudgetCandidate(Node node, NavGrid view) {
			if (node.parent == null) return;
			if (!isValidPartialStop(node, view)) return;
			if (bestBudgetNode == null || betterPartial(node, bestBudgetNode)) {
				bestBudgetNode = node;
			}
		}

		private void considerApproachCandidate(Node node, NavGrid view) {
			if (node.parent == null || node.committed || approachH(node) >= startH - EPS) return;
			Node best = bestApproachNode;
			if (best != null && (approachH(node) > approachH(best) || (approachH(node) == approachH(best) && node.g >= best.g))) return;
			if (!canWaitAt(view, node.x, node.y, node.z) || !view.partialStopAllowed(node.x, node.y, node.z)) return;
			bestApproachNode = node;
		}

		/**
		 * 先安全靠近停下來的地方要待得住：站在地上、攀在梯子上，或是一格深的淺水(腳在水裡、頭上是空氣、腳下有地板；
		 * 和遊戲層 {@code ShoreExit} 的淺水、{@code WaterFloat.hasShallowFooting} 同一個意思)。深水裡停不住，只能一直游，
		 * 走不到目標時人就泡在水裡結案。邊界與預算用完的部分路徑走完會接著找路，不受這條限制(跨大片水域時停點就在水上)。
		 */
		static boolean canWaitAt(NavGrid view, int x, int y, int z) {
			if (!Double.isNaN(ActionRules.standSurfaceY(view, x, y, z))) return true;
			Cell feet = view.cell(x, y, z);
			if (feet.isClimbable()) return true;
			if (!feet.isWater()) return false;
			Cell head = view.cell(x, y + 1, z);
			Cell below = view.cell(x, y - 1, z);
			return head.isKnown() && head.passable() && !head.isWater() && !head.isHarmful()
				&& below.isKnown() && below.floorBelowFeet() && !below.isHarmful();
		}

		/**
		 * 先安全靠近比的「離目標多近」：挖掘下界場加上去之後，地表上的格子多半都多了差不多的挖掘成本，和出發時(沒有加)的估計值比不出遠近，
		 * 所以這時只比走路的下界。
		 */
		private double approachH(Node node) {
			return digFieldOn ? heuristic.estimate(node.x, node.y, node.z) : node.h;
		}

		private boolean isValidPartialStop(Node node, NavGrid view) {
			// 必須站得住(或可浮水/攀爬)且符合上層(如反射)的安全條件
			Cell feet = view.cell(node.x, node.y, node.z);
			boolean stable = !Double.isNaN(ActionRules.standSurfaceY(view, node.x, node.y, node.z))
				|| feet.isWater() || feet.isClimbable();
			if (!stable) return false;
			return view.partialStopAllowed(node.x, node.y, node.z);
		}

		/**
		 * 節點 {@code n} 看到的世界：原始世界疊上走到它的這條路上、離它水平 {@link #OVERLAY_REACH} 欄內的挖放(開路是整條路的)，
		 * 同一格以最後一次為準；附近沒有挖放時就是原始世界。
		 */
		private NavGrid viewAt(Node n) {
			int reach = rules.builds() ? Integer.MAX_VALUE : OVERLAY_REACH;
			OverlayGrid view = null;
			for (Node c = n.lastChange; c != null; c = c.parent.lastChange) {
				List<PathStep.BlockChange> changes = c.via.changes();
				for (int i = changes.size() - 1; i >= 0; i--) {
					PathStep.BlockChange b = changes.get(i);
					if (Math.abs(b.x() - n.x) > reach || Math.abs(b.z() - n.z) > reach) continue;
					if (view == null) view = new OverlayGrid(grid);
					view.applyIfUnchanged(b);
				}
			}
			return view == null ? grid : view;
		}

		/** 部分路徑候選排序：先比「已走成本加估計值」(f)最小，再比估計值(h)最小，最後比展開序號(固定順序)。 */
		private static boolean betterPartial(Node a, Node b) {
			int c = Double.compare(a.f, b.f);
			if (c != 0) return c < 0;
			c = Double.compare(a.h, b.h);
			if (c != 0) return c < 0;
			return a.seq < b.seq;
		}

		static boolean landsOnSolid(MoveKind kind) {
			return switch (kind) {
				case SHAVE_AND_STEP, DIG_HORIZONTAL, DIG_ASCEND, DIG_DESCEND, DIG_DOWN, PILLAR_UP, BRIDGE, PAVE -> true;
				default -> false;
			};
		}

		/** 換成施工估計之後兩個佇列輪流展開(見 {@link #LOWER_BOUND_TURN})。 */
		private boolean twoQueues() {
			return constructionActive;
		}

		private void push(Node n) {
			open.add(n);
			if (twoQueues()) lowerOpen.add(n);
		}

		private static Node poll(PriorityQueue<Node> q) {
			for (Node n = q.poll(); n != null; n = q.poll()) {
				if (!n.expanded) return n;
			}
			return null;
		}

		/** 下界版的估計值：走路的下界加挖掘下界場(建好時)。 */
		private double lowerBoundH(int x, int y, int z) {
			if (zeroHeuristic) return 0.0;
			double base = heuristic.estimate(x, y, z);
			return digFieldOn ? base + digField.at(x, y, z) : base;
		}

		private double evalH(int x, int y, int z) {
			if (zeroHeuristic) return 0.0;
			double base = heuristic.estimate(x, y, z);
			if (mode == Mode.SECOND_PASS) return base * SECOND_PASS_WEIGHT;
			double h = digFieldOn ? base + digField.at(x, y, z) : base;
			if (phase != 2 || !constructionActive) return h;
			// 施工估計照垂直施工估，深過場的範圍的目標靠它；兩者取大
			double c = construction.estimate(x, y, z, base);
			return digFieldOn ? Math.max(c, h) : c;
		}

		private long nextSeq() {
			return seqCounter++;
		}

		/** 檢查 (key, used, g) 是否已被既有 Pareto 候選支配(材料 <= 且成本 <=)。 */
		private boolean isDominated(long key, int used, double g) {
			List<FrontierEntry> list = frontier.get(key);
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
			List<FrontierEntry> list = frontier.get(Goal.key(n.x, n.y, n.z));
			if (list == null) return true;
			for (int i = 0; i < list.size(); i++) {
				FrontierEntry e = list.get(i);
				if (e.used() == n.scaffoldUsed) return n.g > e.g() + EPS;
				if (e.used() < n.scaffoldUsed && e.g() <= n.g + EPS) return true;
			}
			return true;
		}

		/** 將 (used, g) 插入 Pareto 前緣並移除被其支配的舊項目；超過上限時淘汰最大 used 並記截斷。 */
		private boolean insertFrontier(long key, int used, double g) {
			List<FrontierEntry> list = frontier.computeIfAbsent(key, _ -> new ArrayList<>(2));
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
				rej.fallLimit, rej.missingMaterial, rej.missingTool,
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
				case Goal.Away _, Goal.Road _ -> false;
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
				// Column、NearColumn、Away、Road 列舉不完，直接交回正常搜尋
				case Goal.Column _, Goal.NearColumn _, Goal.Away _, Goal.Road _ -> false;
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
			if (!rules.breaks() || !c.breakable() || !Double.isFinite(c.breakTicks()) || !grid.canBreak(x, y, z)) return false;
			// 挖了會讓岩漿流進來的格子搜尋不會挖(ActionRules.canBreakSafely)，岩漿搜尋也移不走，所以永遠過不去。
			// 開路會把岩漿地面換成路面、也避開水，旁邊的液體可能被它改掉，交給搜尋
			return rules.builds() || ActionRules.floodSource(grid, rules, x, y, z, false) == null;
		}
	}
}
