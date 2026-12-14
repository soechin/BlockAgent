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
 * 兩階段正向 A* 尋路器(純邏輯，不引用 Minecraft 類別，不讀系統時鐘)。
 * <ul>
 *   <li>第一階段：只用既有通道與局部修整，只展開 {@code f <= phase1Cap} 的節點；預算用完或遇未載入邊界都不升級第二階段。</li>
 *   <li>未載入邊界：碰過邊界後，open 清空、預算用完，或目標整個在未載入範圍而剩下的節點都不可能比邊界候選好時，
 *       回傳走到邊界候選的部分路徑。</li>
 *   <li>第二階段：第一階段在上限內徹底搜完無路且規則允許挖/放時，才開放開闢新通道。</li>
 *   <li>狀態為 {@code (x, y, z, scaffoldUsed)}，同一格依 Pareto 支配保留不輸彼此的候選。</li>
 *   <li>支援每次呼叫推進固定節點數({@link Session#step(int)})，也可一口氣跑到結束({@link Session#runToCompletion()})。</li>
 * </ul>
 */
public final class Pathfinder {
	private static final double EPS = 1e-9;
	/**
	 * 缺材料診斷多給的墊腳數(設計取捨：一組方塊的數量；路上要墊的格數超過一組時仍回報無路，代價是原因少了「缺材料」)。
	 */
	private static final int DIAGNOSTIC_EXTRA_SCAFFOLD = 64;

	/** 無路之後接著跑的診斷搜尋種類。 */
	private enum Diagnostic {
		/** 放寬成全部驅動，看是不是缺驅動。 */
		DRIVERS,
		/** 多給墊腳材料，看是不是缺材料。 */
		MATERIALS
	}

	private Pathfinder() {
	}

	/** 建立可分次推進的搜尋工作階段。 */
	public static Session start(NavGrid grid, int startX, int startY, int startZ,
								Goal goal, PathRules rules, int availableScaffold, SearchConfig config) {
		return new Session(grid, startX, startY, startZ, goal, rules, Math.max(0, availableScaffold), config, false, false);
	}

	/** 一次性搜尋(離線測試便利方法)。 */
	public static SearchResult find(NavGrid grid, int startX, int startY, int startZ,
									Goal goal, PathRules rules, int availableScaffold, SearchConfig config) {
		return start(grid, startX, startY, startZ, goal, rules, availableScaffold, config).runToCompletion();
	}

	/**
	 * 以相同動作規則與成本跑完全精確的 Dijkstra(h = 0)，供離線單元測試核對 A* 的可達性與最低成本。
	 */
	public static SearchResult dijkstra(NavGrid grid, int startX, int startY, int startZ,
										Goal goal, PathRules rules, int availableScaffold,
										SearchConfig config, boolean allowNewPassage) {
		SearchConfig noCap = config.withDetourCap(false, 1.0, Double.POSITIVE_INFINITY)
			.withDiagnosticRelaxation(false);
		Session s = new Session(grid, startX, startY, startZ, goal, rules, Math.max(0, availableScaffold), noCap, true, allowNewPassage);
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
		final long seq;
		final Node parent;
		final PathStep via;
		final boolean arrivedOnSolid;
		/** 走到這裡的路上有沒有挖放或超過一格的墜落：有的話走過去不一定回得來。 */
		final boolean committed;
		/** 離線實驗用：排序時從 f 扣掉的量({@link StepBias} 沿路累計)，不影響路線成本。 */
		double bias;

		Node(int x, int y, int z, int scaffoldUsed, double g, double h, long seq,
			 Node parent, PathStep via, boolean arrivedOnSolid) {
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
			this.arrivedOnSolid = arrivedOnSolid;
			this.committed = parent != null && (parent.committed || !via.changes().isEmpty() || via.fromY() - via.toY() > 1);
		}
	}

	private static final Comparator<Node> NODE_ORDER = (a, b) -> {
		int c = Double.compare(a.f - a.bias, b.f - b.bias);
		if (c != 0) return c;
		c = Double.compare(a.h, b.h);
		if (c != 0) return c;
		return Long.compare(a.seq, b.seq);
	};

	/** 可分次推進的單次搜尋工作階段。 */
	/** 離線實驗用的估計值替換：{@code base} 是原本的估計值。 */
	interface HeuristicOverride {
		double estimate(int x, int y, int z, double base);
	}

	/** 離線實驗用：這一步在展開順序上要提前多少(tick)。只改先查哪裡，路線成本照實際算。 */
	interface StepBias {
		double advance(PathStep step, double hFrom, double hTo);
	}

	public static final class Session {
		private final NavGrid grid;
		private final int startX, startY, startZ;
		private final Goal goal;
		private final PathRules rules;
		private final int availableScaffold;
		private final SearchConfig config;
		private final boolean zeroHeuristic;
		private final boolean singlePhaseNewPassage;
		private final Heuristic.Prepared heuristic;
		private final HeuristicOverride heuristicOverride;
		private final double startH;
		private final double phase1Cap;

		private final ActionRules.Rejections rej = new ActionRules.Rejections();
		private final List<PathStep> scratch = new ArrayList<>(32);
		private final PriorityQueue<Node> open = new PriorityQueue<>(NODE_ORDER);
		private final Map<Long, List<FrontierEntry>> frontiers = new HashMap<>();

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
		private SearchResult finished;
		/** 目標的每一格都在未載入範圍：已載入的地形裡不可能到，只剩走到邊界這一種結果。 */
		private final boolean goalBeyondLoaded;
		/** 無路之後正在分次推進的診斷搜尋(不執行它的路徑，只用來分辨原因)。 */
		private Session diagnostic;
		private Diagnostic diagnosticKind;
		private int noPathPhase;
		/**
		 * 離線實驗用：預算用完時的停點改成只挑路上不挖放、沒有超過一格墜落、比出發時更靠近目標的候選，
		 * 再從裡面挑離目標最近的。
		 */
		boolean safeApproachStops;
		/** 離線實驗用：不是 null 時，每一步照它的回傳值提前展開。 */
		StepBias stepBias;
		/** 離線實驗用：目標在未載入範圍時，不因為「輪到的節點比邊界候選差」就提前結束。 */
		boolean noEarlyBoundaryExit;
		/** 離線實驗用：回傳 true 的步驟不展開。 */
		java.util.function.Predicate<PathStep> stepVeto;

		Session(NavGrid grid, int startX, int startY, int startZ, Goal goal,
				PathRules rules, int availableScaffold, SearchConfig config,
				boolean zeroHeuristic, boolean singlePhaseNewPassage) {
			this(grid, startX, startY, startZ, goal, rules, availableScaffold, config, zeroHeuristic, singlePhaseNewPassage, null);
		}

		/** 離線實驗用：{@code heuristicOverride} 不是 null 時，節點的估計值改由它決定。 */
		Session(NavGrid grid, int startX, int startY, int startZ, Goal goal,
				PathRules rules, int availableScaffold, SearchConfig config,
				boolean zeroHeuristic, boolean singlePhaseNewPassage, HeuristicOverride heuristicOverride) {
			this.heuristicOverride = heuristicOverride;
			this.grid = grid;
			this.startX = startX;
			this.startY = startY;
			this.startZ = startZ;
			this.goal = goal;
			this.rules = rules;
			this.availableScaffold = availableScaffold;
			this.config = config;
			this.zeroHeuristic = zeroHeuristic;
			this.singlePhaseNewPassage = singlePhaseNewPassage;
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
			if (!singlePhaseNewPassage && !zeroHeuristic && GoalPrecheck.isProvablyUnreachable(grid, startX, startY, startZ, goal, rules, availableScaffold)) {
				concludeNoPath(1);
				return;
			}
			beginPhase(singlePhaseNewPassage ? 2 : 1);
		}

		private void beginPhase(int targetPhase) {
			phase = targetPhase;
			open.clear();
			frontiers.clear();
			touchedUnloadedInPhase = false;
			bestBoundaryNode = null;
			bestBudgetNode = null;
			Node root = new Node(startX, startY, startZ, 0, 0.0, startH, nextSeq(), null, null, false);
			insertFrontier(Goal.key(startX, startY, startZ), 0, 0.0);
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

		/** 離線實驗用：還沒展開的候選裡最小的 f，也就是最佳路線成本的下界(只在照 f 排序時成立)。 */
		double frontierMinF() {
			Node head = open.peek();
			return head == null ? Double.POSITIVE_INFINITY : head.f;
		}

		public int currentPhase() {
			return phase;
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
				if (diagnostic != null) {
					doneThisStep += advanceDiagnostic(quota - doneThisStep);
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
				if (!noEarlyBoundaryExit && goalBeyondLoaded && bestBoundaryNode != null && cur.f > bestBoundaryNode.f + EPS) {
					finished = boundaryPartial();
					break;
				}

				// 第一階段繞路上限檢查(優先佇列按 f 遞增，超過上限後剩餘節點全部超過)
				if (phase == 1 && !singlePhaseNewPassage && cur.f > phase1Cap + EPS) {
					phase1PrunedByCap = true;
					open.clear();
					handlePhaseExhausted();
					continue;
				}

				if (ActionRules.reaches(goal, grid.cell(cur.x, cur.y, cur.z), cur.x, cur.y, cur.z)) {
					List<PathStep> path = reconstruct(cur);
					finished = buildResult(SearchResult.Status.REACHED, phase, phase1StopReason, path, cur.g, Set.of());
					break;
				}

				totalExpanded++;
				doneThisStep++;
				if (phase == 1) phase1Expanded++;
				else phase2Expanded++;

				int unloadedBefore = rej.unloaded;
				scratch.clear();
				boolean allowNew = phase == 2;
				ActionRules.expand(grid, rules, config, cur.x, cur.y, cur.z,
					cur.scaffoldUsed, availableScaffold, allowNew, cur.arrivedOnSolid,
					config.enabledDrivers(), rej, scratch);

				boolean hitUnloadedHere = rej.unloaded > unloadedBefore;
				if (hitUnloadedHere) {
					touchedUnloadedInPhase = true;
					considerBoundaryCandidate(cur);
				}
				if (config.allowBudgetPartial()) {
					considerBudgetCandidate(cur);
				}

				for (int i = 0; i < scratch.size(); i++) {
					PathStep st = scratch.get(i);
					if (stepVeto != null && stepVeto.test(st)) continue;
					int nextUsed = cur.scaffoldUsed + st.scaffoldUsed();
					if (nextUsed > availableScaffold) {
						rej.missingMaterial++;
						continue;
					}
					double ng = cur.g + st.costTicks();
					long nKey = Goal.key(st.toX(), st.toY(), st.toZ());
					if (isDominated(nKey, nextUsed, ng)) continue;

					double nh = evalH(st.toX(), st.toY(), st.toZ());
					if (phase == 1 && !singlePhaseNewPassage && ng + nh > phase1Cap + EPS) {
						phase1PrunedByCap = true;
						continue;
					}
					if (!insertFrontier(nKey, nextUsed, ng)) continue;

					// 挖放類動作的終點靠這一步改出來的地形支撐；落進水裡的終點照水裡的規則展開
					boolean solidLand = landsOnSolid(st.kind()) && !grid.cell(st.toX(), st.toY(), st.toZ()).isWater();
					Node next = new Node(st.toX(), st.toY(), st.toZ(), nextUsed, ng, nh, nextSeq(), cur, st, solidLand);
					if (stepBias != null) next.bias = cur.bias + stepBias.advance(st, cur.h, nh);
					open.add(next);
				}
			}
			return finished;
		}

		private void handlePhaseExhausted() {
			// 未載入邊界：先走部分路徑或回報 CHUNK_UNLOADED，絕不因此升級第二階段
			if (touchedUnloadedInPhase) {
				if (config.allowBoundaryPartial() && bestBoundaryNode != null) {
					finished = boundaryPartial();
				} else {
					finished = buildResult(SearchResult.Status.CHUNK_UNLOADED, phase, phase1StopReason, List.of(), 0.0, Set.of());
				}
				return;
			}

			// 第一階段完整搜完且沒碰到未載入邊界：看能不能升級第二階段
			if (phase == 1 && !singlePhaseNewPassage) {
				phase1StopReason = phase1PrunedByCap ? "detour_cap" : "no_existing_path";
				if (canEscalateToPhase2()) {
					beginPhase(2);
					return;
				}
			}

			// 若因材料候選數上限截斷，不能宣稱證明無路，降級成預算耗盡
			if (frontierTruncated) {
				finished = buildResult(SearchResult.Status.BUDGET_EXHAUSTED, phase, phase1StopReason, List.of(), 0.0, Set.of());
				return;
			}

			concludeNoPath(phase);
		}

		private SearchResult boundaryPartial() {
			List<PathStep> path = reconstruct(bestBoundaryNode);
			return buildResult(SearchResult.Status.PARTIAL, phase, phase1StopReason, path, bestBoundaryNode.g, Set.of());
		}

		private boolean canEscalateToPhase2() {
			if (!rules.breaks() && !rules.places()) return false;
			for (MoveKind k : config.enabledDrivers()) {
				if (k.category() == MoveKind.Category.NEW_PASSAGE) {
					if (k.requiresBreak() && rules.breaks()) return true;
					if (k.requiresPlace() && rules.places()) return true;
				}
			}
			return false;
		}

		private SearchResult concludeBudgetExhausted() {
			if (config.allowBudgetPartial() && bestBudgetNode != null) {
				List<PathStep> path = reconstruct(bestBudgetNode);
				return buildResult(SearchResult.Status.PARTIAL, phase, phase1StopReason, path, bestBudgetNode.g, Set.of());
			}
			// 碰過未載入邊界：已載入的範圍通常遠大於預算，搜不完不代表沒有路，先走到邊界候選再接著算。
			// 候選比起點離目標更遠時不走(未載入的那一側背對目標，走過去多半白走)
			if (config.allowBoundaryPartial() && bestBoundaryNode != null && bestBoundaryNode.h < startH - EPS) {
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
				beginDiagnostic(Diagnostic.DRIVERS, relaxed, availableScaffold);
				return;
			}
			afterDriverDiagnostic();
		}

		private void afterDriverDiagnostic() {
			if (rej.missingMaterial > 0 && config.enableDiagnosticRelaxation()) {
				SearchConfig sameDrivers = config.withDiagnosticRelaxation(false).withPartial(false, false);
				beginDiagnostic(Diagnostic.MATERIALS, sameDrivers, availableScaffold + DIAGNOSTIC_EXTRA_SCAFFOLD);
				return;
			}
			finished = buildResult(SearchResult.Status.NO_PATH, noPathPhase, phase1StopReason, List.of(), 0.0, Set.of());
		}

		private void beginDiagnostic(Diagnostic kind, SearchConfig cfg, int scaffold) {
			diagnosticKind = kind;
			diagnostic = new Session(grid, startX, startY, startZ, goal, rules, scaffold, cfg, false, false);
			if (diagnostic.isDone()) finishDiagnostic();
		}

		/** 推進診斷搜尋最多 {@code quota} 個節點，回傳這次用掉幾個(至少算 1，免得外層空轉)。 */
		private int advanceDiagnostic(int quota) {
			Session running = diagnostic;
			int before = running.expandedNodes();
			running.step(quota);
			int used = running.expandedNodes() - before;
			if (running.isDone()) finishDiagnostic();
			return Math.max(1, used);
		}

		private void finishDiagnostic() {
			SearchResult found = diagnostic.result();
			Diagnostic kind = diagnosticKind;
			diagnostic = null;
			diagnosticKind = null;
			boolean reached = found.status() == SearchResult.Status.REACHED;
			if (kind == Diagnostic.MATERIALS) {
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
			if (safeApproachStops) {
				if (node.committed || node.h >= startH) return;
				if (bestBudgetNode == null || node.h < bestBudgetNode.h
					|| (node.h == bestBudgetNode.h && node.g < bestBudgetNode.g)) {
					bestBudgetNode = node;
				}
				return;
			}
			if (bestBudgetNode == null || betterPartial(node, bestBudgetNode)) {
				bestBudgetNode = node;
			}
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

		static boolean landsOnSolid(MoveKind kind) {
			return switch (kind) {
				case SHAVE_AND_STEP, DIG_HORIZONTAL, DIG_ASCEND, DIG_DESCEND, DIG_DOWN, PILLAR_UP, BRIDGE -> true;
				default -> false;
			};
		}

		private double evalH(int x, int y, int z) {
			if (zeroHeuristic) return 0.0;
			double base = heuristic.estimate(x, y, z);
			return heuristicOverride == null ? base : heuristicOverride.estimate(x, y, z, base);
		}

		private long nextSeq() {
			return seqCounter++;
		}

		/** 檢查 (key, used, g) 是否已被既有 Pareto 候選支配(材料 <= 且成本 <=)。 */
		private boolean isDominated(long key, int used, double g) {
			List<FrontierEntry> list = frontiers.get(key);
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
			List<FrontierEntry> list = frontiers.get(Goal.key(n.x, n.y, n.z));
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
			List<FrontierEntry> list = frontiers.computeIfAbsent(key, _ -> new ArrayList<>(2));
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
				rej.protectedBlock, rej.noScaffold, rej.danger, rej.unloaded,
				rej.fallLimit, rej.missingMaterial,
				steps.size(), breaks, places);
			return new SearchResult(status, endedPhase, p1Reason, steps, cost, missing, stats);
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
				case Goal.Away _ -> false;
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

		private static boolean enumerateTargets(Goal goal, List<int[]> out) {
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
				// Column、NearColumn、Away 列舉不完，直接交回正常搜尋
				case Goal.Column _, Goal.NearColumn _, Goal.Away _ -> false;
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
				if (!floorOk && !canBuildFloor) return true;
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
