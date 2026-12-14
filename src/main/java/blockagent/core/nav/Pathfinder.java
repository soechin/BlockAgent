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
 *   <li>第二階段：第一階段在上限內徹底搜完無路且規則允許挖/放時，才開放開闢新通道。</li>
 *   <li>狀態為 {@code (x, y, z, scaffoldUsed)}，同一格依 Pareto 支配保留不輸彼此的候選。</li>
 *   <li>支援每次呼叫推進固定節點數({@link Session#step(int)})，也可一口氣跑到結束({@link Session#runToCompletion()})。</li>
 * </ul>
 */
public final class Pathfinder {
	private static final double EPS = 1e-9;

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
		private final Goal goal;
		private final PathRules rules;
		private final int availableScaffold;
		private final SearchConfig config;
		private final boolean zeroHeuristic;
		private final boolean singlePhaseNewPassage;
		private final Heuristic.Prepared heuristic;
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

		Session(NavGrid grid, int startX, int startY, int startZ, Goal goal,
				PathRules rules, int availableScaffold, SearchConfig config,
				boolean zeroHeuristic, boolean singlePhaseNewPassage) {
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

			initStart();
		}

		private void initStart() {
			if (goal.reached(startX, startY, startZ)) {
				finished = buildResult(SearchResult.Status.REACHED, 1, null, List.of(), 0.0, Set.of());
				return;
			}
			// 目標端預檢：僅做能嚴格證明的排除
			if (!singlePhaseNewPassage && !zeroHeuristic && GoalPrecheck.isProvablyUnreachable(grid, startX, startY, startZ, goal, rules, availableScaffold)) {
				finished = concludeNoPath(1);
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

				// 第一階段繞路上限檢查(優先佇列按 f 遞增，超過上限後剩餘節點全部超過)
				if (phase == 1 && !singlePhaseNewPassage && cur.f > phase1Cap + EPS) {
					phase1PrunedByCap = true;
					open.clear();
					handlePhaseExhausted();
					continue;
				}

				if (goal.reached(cur.x, cur.y, cur.z)) {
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

					boolean solidLand = landsOnSolid(st.kind());
					open.add(new Node(st.toX(), st.toY(), st.toZ(), nextUsed, ng, nh, nextSeq(), cur, st, solidLand));
				}
			}
			return finished;
		}

		private void handlePhaseExhausted() {
			// 未載入邊界：先走部分路徑或回報 CHUNK_UNLOADED，絕不因此升級第二階段
			if (touchedUnloadedInPhase) {
				if (config.allowBoundaryPartial() && bestBoundaryNode != null) {
					List<PathStep> path = reconstruct(bestBoundaryNode);
					finished = buildResult(SearchResult.Status.PARTIAL, phase, phase1StopReason, path, bestBoundaryNode.g, Set.of());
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

			finished = concludeNoPath(phase);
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
			return buildResult(SearchResult.Status.BUDGET_EXHAUSTED, phase, phase1StopReason, List.of(), 0.0, Set.of());
		}

		private SearchResult concludeNoPath(int endedPhase) {
			// 若驅動清單未啟用全部動作，且未因預算/未載入中止，才放寬驅動跑診斷搜尋(結果不執行)
			if (config.enableDiagnosticRelaxation() && config.enabledDrivers().size() < MoveKind.values().length) {
				SearchConfig diagCfg = config
					.withDrivers(EnumSet.allOf(MoveKind.class))
					.withDiagnosticRelaxation(false)
					.withPartial(false, false, null);
				SearchResult diag = find(grid, startX, startY, startZ, goal, rules, availableScaffold, diagCfg);
				if (diag.status() == SearchResult.Status.REACHED) {
					EnumSet<MoveKind> missing = EnumSet.noneOf(MoveKind.class);
					for (PathStep st : diag.steps()) {
						if (!config.enabledDrivers().contains(st.kind())) missing.add(st.kind());
					}
					if (!missing.isEmpty()) {
						return buildResult(SearchResult.Status.MISSING_DRIVER, endedPhase, phase1StopReason, List.of(), 0.0, missing);
					}
				}
			}
			if (rej.missingMaterial > 0 && config.enableDiagnosticRelaxation()) {
				SearchConfig matCfg = config.withDiagnosticRelaxation(false).withPartial(false, false, null);
				SearchResult withMat = find(grid, startX, startY, startZ, goal, rules, Math.max(availableScaffold + 64, 64), matCfg);
				if (withMat.status() == SearchResult.Status.REACHED) {
					return buildResult(SearchResult.Status.MISSING_MATERIALS, endedPhase, phase1StopReason, List.of(), 0.0, Set.of());
				}
			}
			return buildResult(SearchResult.Status.NO_PATH, endedPhase, phase1StopReason, List.of(), 0.0, Set.of());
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

		private boolean isValidPartialStop(Node node) {
			// 必須站得住(或可浮水/攀爬)且符合上層(如反射)的安全條件
			Cell feet = grid.cell(node.x, node.y, node.z);
			boolean stable = !Double.isNaN(ActionRules.standSurfaceY(grid, node.x, node.y, node.z))
				|| feet.isWater() || feet.isClimbable() || node.arrivedOnSolid;
			if (!stable) return false;
			if (config.partialFilter() != null && !config.partialFilter().test(node.x, node.y, node.z)) return false;
			return true;
		}

		/** 部分路徑候選排序：先比「已走成本加估計值」(f)最小，再比估計值(h)最小，最後比展開序號(固定順序)。 */
		private static boolean betterPartial(Node a, Node b) {
			int c = Double.compare(a.f, b.f);
			if (c != 0) return c < 0;
			c = Double.compare(a.h, b.h);
			if (c != 0) return c < 0;
			return a.seq < b.seq;
		}

		private static boolean landsOnSolid(MoveKind kind) {
			return switch (kind) {
				case SHAVE_AND_STEP, DIG_HORIZONTAL, DIG_ASCEND, DIG_DESCEND, DIG_DOWN, PILLAR_UP, BRIDGE -> true;
				default -> false;
			};
		}

		private double evalH(int x, int y, int z) {
			return zeroHeuristic ? 0.0 : heuristic.estimate(x, y, z);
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
		private static final int MAX_ENUMERATED_TARGETS = 64;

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
					if (n.range() > 2) yield false;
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
			if (!feet.isWater() && !feet.isClimbable() && !(feet.solidSupport() && feet.maxY() <= 0.5 + 1e-6)) {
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
