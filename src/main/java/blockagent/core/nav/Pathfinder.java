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
 * 任務的算路走 {@link RouteSearch}：它在這個搜尋之外另排沿障礙物的搜尋、目標端反查與修整或繞路的比較。
 */
public final class Pathfinder {
	private static final double EPS = 1e-9;
	/**
	 * 缺材料診斷多給的墊腳數(設計取捨：一組方塊的數量；路上要墊的格數超過一組時仍回報無路，代價是原因少了「缺材料」)。
	 */
	private static final int DIAGNOSTIC_EXTRA_SCAFFOLD = 64;

	/**
	 * 第二階段第二次嘗試的估計值倍數(實測調校：{@code RouteSearchTest} 的墊高與山邊搭橋場景，
	 * 原估計值乘 5 在 3,000 個節點內找得到比「照施工估計」更省材料的路；乘 1 時搜不完)。
	 */
	static final double SECOND_PASS_WEIGHT = 5.0;
	/** 第二階段第二次嘗試最多多展開幾個節點(實測調校，同上一項：等於最多多等 6 tick)。 */
	static final int SECOND_PASS_NODES = 3_000;

	/**
	 * 第二階段先照下界版的估計值展開幾個節點，還沒找到才換成施工估計(實測調校：{@code NavExperimentsTest} 的坍塌礦道，
	 * 落石 1、2、4 格時下界版在第二階段不到 350 個節點就找到「只清落石、接回礦道」的最便宜路線，
	 * 直接用施工估計則會鑿穿正上方儲藏室的地板；取 1,000 個留餘裕，代價是純垂直施工多等 2 tick)。
	 */
	static final int PHASE_TWO_EXACT_NODES = 1_000;

	/** 主搜尋之外接著跑的附屬搜尋種類。 */
	private enum Side {
		/** 無路之後放寬成全部驅動，看是不是缺驅動。 */
		DRIVERS,
		/** 無路之後多給墊腳材料，看是不是缺材料。 */
		MATERIALS,
		/** 往上蓋的路找到之後，換一種估計值再找一次，看有沒有更便宜的。 */
		SECOND_PASS
	}

	/** 這一次搜尋的做法。 */
	enum Mode {
		/** 兩階段：先只用既有通道與局部修整，上限內搜完無路才開闢新通道。 */
		STANDARD,
		/** 同 {@link #STANDARD}，結果不執行、只看到不到得了，所以找到路之後不再找更便宜的。 */
		DIAGNOSTIC,
		/** 估計值一律為 0 的兩階段搜尋(離線對照用)。 */
		EXACT,
		/** 估計值一律為 0、一開始就開放開闢新通道(離線對照用)。 */
		EXACT_NEW_PASSAGE,
		/** 只做第一階段，沿著障礙物的移動提前展開；只用來找完整路線，它的排序不能拿來判定無路或選停點。 */
		FOLLOW_OBSTACLES,
		/** 第一階段已由目標端反查證明走不到：直接看能不能開闢新通道。 */
		PHASE_ONE_CLOSED,
		/** 同 {@link #PHASE_ONE_CLOSED}，結果不執行、只看到不到得了。 */
		DIAGNOSTIC_CLOSED,
		/** 一開始就開放開闢新通道，估計值乘 {@link #SECOND_PASS_WEIGHT}。 */
		SECOND_PASS
	}

	private Pathfinder() {
	}

	/** 建立可分次推進的搜尋工作階段。 */
	public static Session start(NavGrid grid, int startX, int startY, int startZ,
								Goal goal, PathRules rules, int availableScaffold, SearchConfig config) {
		return new Session(grid, startX, startY, startZ, goal, rules, Math.max(0, availableScaffold), config, Mode.STANDARD);
	}

	/** 照 {@code mode} 的做法建立搜尋({@link RouteSearch} 排程用)。 */
	static Session start(NavGrid grid, int startX, int startY, int startZ,
						 Goal goal, PathRules rules, int availableScaffold, SearchConfig config, Mode mode) {
		return new Session(grid, startX, startY, startZ, goal, rules, Math.max(0, availableScaffold), config, mode);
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
		Session s = new Session(grid, startX, startY, startZ, goal, rules, Math.max(0, availableScaffold), noCap,
			allowNewPassage ? Mode.EXACT_NEW_PASSAGE : Mode.EXACT);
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
		/** 排序時從 f 扣掉的量({@link Mode#FOLLOW_OBSTACLES} 沿路累計)，不影響路線成本。 */
		final double bias;

		Node(int x, int y, int z, int scaffoldUsed, double g, double h, long seq,
			 Node parent, PathStep via, boolean arrivedOnSolid, double bias) {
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
			this.bias = bias;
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

	/**
	 * (x, y, z) 這個站位旁邊有沒有障礙物：四個正方向裡有一格的腳與頭兩格都被擋住。
	 * 矮坎、半磚這些一步跨得上去的不算。
	 */
	static boolean besideObstacle(NavGrid grid, int x, int y, int z) {
		return blocksBody(grid, x + 1, y, z) || blocksBody(grid, x - 1, y, z)
			|| blocksBody(grid, x, y, z + 1) || blocksBody(grid, x, y, z - 1);
	}

	private static boolean blocksBody(NavGrid grid, int x, int y, int z) {
		Cell feet = grid.cell(x, y, z);
		Cell head = grid.cell(x, y + 1, z);
		return feet.isKnown() && head.isKnown() && !feet.passable() && !head.passable();
	}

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
		private final boolean singlePhaseNewPassage;
		/** 第一階段已經另外證明走不到，從第二階段找起。 */
		private final boolean phaseOneClosed;
		/** 無路之後的診斷搜尋有一次沒查完。 */
		private boolean undiagnosed;
		private final Heuristic.Prepared heuristic;
		/** 第二階段的施工估計；知道終點高度、進了第二階段才有。 */
		private ConstructionEstimate construction;
		/** 第二階段已經換成施工估計(先照下界版展開 {@link #PHASE_TWO_EXACT_NODES} 個節點還沒找到)。 */
		private boolean constructionActive;
		/** 起點到目標的估計值(第一階段的下界版)。 */
		private final double startH;
		/** 這個階段根節點的估計值(第二階段用施工估計時和 {@link #startH} 不同)。 */
		private double phaseStartH;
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
			this.availableScaffold = availableScaffold;
			this.config = config;
			this.zeroHeuristic = mode == Mode.EXACT || mode == Mode.EXACT_NEW_PASSAGE;
			this.singlePhaseNewPassage = mode == Mode.EXACT_NEW_PASSAGE || mode == Mode.SECOND_PASS;
			this.phaseOneClosed = mode == Mode.PHASE_ONE_CLOSED || mode == Mode.DIAGNOSTIC_CLOSED;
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
			if (phaseOneClosed) {
				phase1StopReason = "reverse_closed";
				if (canEscalateToPhase2()) beginPhase(2);
				else concludeNoPath(1);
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
			if (targetPhase == 2 && construction == null && (mode == Mode.STANDARD || mode == Mode.DIAGNOSTIC || phaseOneClosed)) {
				construction = ConstructionEstimate.prepare(grid, goal, rules, startY);
			}
			phaseStartH = evalH(startX, startY, startZ);
			Node root = new Node(startX, startY, startZ, 0, 0.0, phaseStartH, nextSeq(), null, null, false, 0.0);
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

		/**
		 * 先安全靠近可以走的那一段：路上不挖放、沒有超過一格的墜落，停點站得住、准許停下，而且比出發時更靠近目標。
		 * 規則沒有准許先靠近({@link PathRules#approach})或沒有這種停點時是空的。
		 */
		List<PathStep> approachPath() {
			return bestApproachNode == null ? List.of() : reconstruct(bestApproachNode);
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

				// 第一階段繞路上限檢查(優先佇列按 f 遞增，超過上限後剩餘節點全部超過)
				if (phase == 1 && !singlePhaseNewPassage && cur.f > phase1Cap + EPS) {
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

				// 下界版在這麼多節點內沒有找到路：換成施工估計，第二階段從起點重新展開
				if (phase == 2 && construction != null && !constructionActive && phase2Expanded >= PHASE_TWO_EXACT_NODES) {
					constructionActive = true;
					beginPhase(2);
					continue;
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
				// 第一階段在上限內搜完才會進第二階段，不挖放走得到的停點那時都看過了
				if (rules.approach() && phase == 1 && mode == Mode.STANDARD) {
					considerApproachCandidate(cur);
				}
				boolean curBeside = mode == Mode.FOLLOW_OBSTACLES && besideObstacle(grid, cur.x, cur.y, cur.z);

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
					if (phase == 1 && !singlePhaseNewPassage && ng + nh > phase1Cap + EPS) {
						phase1PrunedByCap = true;
						continue;
					}
					if (!insertFrontier(nKey, nextUsed, ng)) continue;

					// 挖放類動作的終點靠這一步改出來的地形支撐；落進水裡的終點照水裡的規則展開
					boolean solidLand = landsOnSolid(st.kind()) && !grid.cell(st.toX(), st.toY(), st.toZ()).isWater();
					// 沿著障礙物、不改地形的一步：排序時免計這一步與它遠離目標的代價
					double bias = cur.bias;
					if (curBeside && st.changes().isEmpty() && besideObstacle(grid, st.toX(), st.toY(), st.toZ())) {
						bias += st.costTicks() + Math.max(0.0, nh - cur.h);
					}
					open.add(new Node(st.toX(), st.toY(), st.toZ(), nextUsed, ng, nh, nextSeq(), cur, st, solidLand, bias));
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
			// 材料候選數上限截斷過：這個階段沒有真的搜完，不能說無路，也不能據此開闢新通道
			if (frontierTruncated) {
				if (phase == 1 && !singlePhaseNewPassage) phase1StopReason = "candidates_truncated";
				finished = buildResult(SearchResult.Status.BUDGET_EXHAUSTED, phase, phase1StopReason, List.of(), 0.0, Set.of());
				return;
			}

			if (phase == 1 && !singlePhaseNewPassage) {
				phase1StopReason = phase1PrunedByCap ? "detour_cap" : "no_existing_path";
				if (mode != Mode.FOLLOW_OBSTACLES && canEscalateToPhase2()) {
					beginPhase(2);
					return;
				}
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
				beginSide(Side.DRIVERS, diagnosticMode(), relaxed, availableScaffold);
				return;
			}
			afterDriverDiagnostic();
		}

		private void afterDriverDiagnostic() {
			if (rej.missingMaterial > 0 && config.enableDiagnosticRelaxation()) {
				SearchConfig sameDrivers = config.withDiagnosticRelaxation(false).withPartial(false, false);
				beginSide(Side.MATERIALS, diagnosticMode(), sameDrivers, availableScaffold + DIAGNOSTIC_EXTRA_SCAFFOLD);
				return;
			}
			finished = buildResult(SearchResult.Status.NO_PATH, noPathPhase, phase1StopReason, List.of(), 0.0, Set.of());
		}

		/** 診斷搜尋沿用主搜尋對第一階段的結論：反查已經證明走不到時，不再從第一階段找起。 */
		private Mode diagnosticMode() {
			return phaseOneClosed ? Mode.DIAGNOSTIC_CLOSED : Mode.DIAGNOSTIC;
		}

		/** 診斷搜尋是不是沒查完：預算用完、碰到未載入而停下時，不能拿它的「沒找到」當成「補上也沒用」。 */
		private static boolean inconclusive(SearchResult diagnosis) {
			return diagnosis.status() == SearchResult.Status.BUDGET_EXHAUSTED || diagnosis.status() == SearchResult.Status.CHUNK_UNLOADED;
		}

		/**
		 * 往上蓋的路找到之後再找一次：施工估計找得快，但會沿著目標那一柱直直墊上去；
		 * 換成原估計值乘 {@link #SECOND_PASS_WEIGHT}、在剩餘預算內最多 {@link #SECOND_PASS_NODES} 個節點，有更便宜的才換。
		 * 回傳有沒有開始找。
		 */
		private boolean beginSecondPass(SearchResult found) {
			if (phase != 2 || !constructionActive || !construction.buildsUpFrom(startY)) return false;
			if (mode != Mode.STANDARD && mode != Mode.PHASE_ONE_CLOSED) return false;
			int nodes = Math.min(SECOND_PASS_NODES, config.totalNodeBudget() - totalExpanded);
			if (nodes <= 0) return false;
			firstPass = found;
			SearchConfig cfg = config.withBudget(nodes, config.perTickNodeQuota())
				.withDiagnosticRelaxation(false).withPartial(false, false);
			beginSide(Side.SECOND_PASS, Mode.SECOND_PASS, cfg, availableScaffold);
			return true;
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
			if (bestBudgetNode == null || betterPartial(node, bestBudgetNode)) {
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

		static boolean landsOnSolid(MoveKind kind) {
			return switch (kind) {
				case SHAVE_AND_STEP, DIG_HORIZONTAL, DIG_ASCEND, DIG_DESCEND, DIG_DOWN, PILLAR_UP, BRIDGE -> true;
				default -> false;
			};
		}

		private double evalH(int x, int y, int z) {
			if (zeroHeuristic) return 0.0;
			double base = heuristic.estimate(x, y, z);
			if (mode == Mode.SECOND_PASS) return base * SECOND_PASS_WEIGHT;
			return phase == 2 && constructionActive ? construction.estimate(x, y, z, base) : base;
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
