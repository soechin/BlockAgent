package blockagent.core.nav;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntUnaryOperator;

/**
 * 算路的正式入口：正向搜尋({@link Pathfinder})找完整路線，找不到時照規則先安全靠近，要走的部分路徑先確認回得來。
 * <ol>
 *   <li>正向搜尋找到完整路線就採用。</li>
 *   <li>預算用完而規則准許先靠近({@link PathRules#approach})時，交出一段確認回得來的部分路徑。</li>
 *   <li>規則准許先靠近時，正向搜尋交出的部分路徑(走向未載入邊界的那一段)也要確認回得來才走：
 *       先一步一步反著問，有一步不行就從停點另找不挖不放的回程；還是回不來就另找一條不挖不放、落差不超過一格的走法，
 *       再不行退到已經確認的位置，一步都不能走就照未載入或預算用完回報。</li>
 * </ol>
 * 排程只數節點、不讀時鐘，所以分幾次推進結果都一樣。
 * 預算用完先走一段的身分(反射與戰鬥，{@link SearchConfig#allowBudgetPartial})只做正向搜尋。
 */
public final class RouteSearch {
	/** 一輪的運算量(節點)：和預設的每 tick 配額相同。 */
	static final int ROUND_NODES = SearchConfig.DEFAULT_PER_TICK_QUOTA;
	/**
	 * 另找落差不超過一格的走法最多展開幾個節點(實測調校：{@code RouteSearchTest} 的遠方台地與深坑，
	 * 找得到的都在這個數量內；等於最多多等 10 tick)。
	 */
	static final int GENTLER_ROUTE_NODES = 5_000;

	/** 最後的結果出自哪一種搜尋。 */
	public enum Source {
		FORWARD,
		APPROACH,
		GENTLER_ROUTE
	}

	/**
	 * 各種搜尋各做了多少(供紀錄核對)。
	 *
	 * @param source       結果出自哪一種搜尋
	 * @param forward      正向搜尋展開的節點數
	 * @param gentlerRoute 另找落差不超過一格的走法展開的節點數
	 * @param returnTrip   驗證回程用掉的節點數
	 */
	public record Tally(Source source, int forward, int gentlerRoute, int returnTrip) {
	}

	private final NavGrid grid;
	private final int startX, startY, startZ;
	private final Goal goal;
	private final PathRules rules;
	private final SearchConfig config;
	/** 除了正向搜尋還做先安全靠近與回程確認。 */
	private final boolean staged;

	private final Pathfinder.Session forward;
	private Pathfinder.Session gentler;
	private Pathfinder.Session returnTrip;

	/** 現在輪到哪一種搜尋：給它最多幾個節點的運算量，回傳用掉多少。 */
	private IntUnaryOperator advance = this::advanceForward;
	/** 要確認回得來才走的那一段路，以及一步都不能走時照什麼回報。 */
	private List<PathStep> approach = List.of();
	private SearchResult shortfall;
	/** {@link #approach} 的前幾步已經確認反過來走得回去。 */
	private int steppedBack;
	/** 採用 {@link #approach} 時記成哪一種來源。 */
	private Source approachSource = Source.APPROACH;
	/** 這段路是走向未載入邊界的那一段：回不來時還可以另找一次落差不超過一格的走法。 */
	private boolean mayFindGentlerRoute;
	/** 另找的走法也不能走時，退而求其次走原路已經確認的這幾步。 */
	private List<PathStep> verifiedPrefix = List.of();
	/** 已經結束的回程搜尋用掉的節點數。 */
	private int returnNodesSpent;

	private SearchResult finished;
	private Source source = Source.FORWARD;

	private RouteSearch(NavGrid grid, int startX, int startY, int startZ, Goal goal, PathRules rules,
						int availableScaffold, SearchConfig config) {
		this.grid = grid;
		this.startX = startX;
		this.startY = startY;
		this.startZ = startZ;
		this.goal = goal;
		this.rules = rules;
		this.config = config;
		if (goal instanceof Goal.Road road) {
			// 開路不搜尋：沿直線一欄一欄排(RoadPlanner)，照節點配額分次推進
			this.staged = false;
			this.forward = null;
			this.road = RoadPlanner.start(grid, startX, startY, startZ, road, rules, config);
			this.advance = this::advanceRoad;
			if (this.road.isDone()) finish(this.road.result(), Source.FORWARD);
			return;
		}
		this.staged = !config.allowBudgetPartial();
		this.forward = Pathfinder.start(grid, startX, startY, startZ, goal, rules, availableScaffold, config);
		if (forward.isDone()) settleForward();
	}

	/** 開路的排路({@link Goal.Road} 時取代正向搜尋；展開的狀態數記在 {@link Tally#forward})。 */
	private RoadPlanner.Session road;

	/** 建立可分次推進的搜尋；目標是 {@link Goal.Road} 時沿直線排路({@link RoadPlanner})。 */
	public static RouteSearch start(NavGrid grid, int startX, int startY, int startZ,
									Goal goal, PathRules rules, int availableScaffold, SearchConfig config) {
		return new RouteSearch(grid, startX, startY, startZ, goal, rules, availableScaffold, config);
	}

	/** 一次算完(離線測試與傾印重播用)。 */
	public static SearchResult find(NavGrid grid, int startX, int startY, int startZ,
									Goal goal, PathRules rules, int availableScaffold, SearchConfig config) {
		return start(grid, startX, startY, startZ, goal, rules, availableScaffold, config).runToCompletion();
	}

	public boolean isDone() {
		return finished != null;
	}

	public SearchResult result() {
		return finished;
	}

	public SearchResult runToCompletion() {
		while (finished == null) step(ROUND_NODES);
		return finished;
	}

	/** 各種搜尋各做了多少。 */
	public Tally tally() {
		return new Tally(source, forward == null ? road.expanded() : forward.expandedNodes(), gentler == null ? 0 : gentler.expandedNodes(),
			returnNodesSpent + (returnTrip == null ? 0 : returnTrip.expandedNodes()));
	}

	/** 最多做 {@code maxNodes} 個節點的運算量；結束時回傳結果，還沒結束回傳 null。 */
	public SearchResult step(int maxNodes) {
		int left = Math.max(1, maxNodes);
		while (left > 0 && finished == null) {
			left -= advance.applyAsInt(left);
		}
		return finished;
	}

	// ---- 開路 ----

	private int advanceRoad(int left) {
		road.step(left);
		if (road.isDone()) finish(road.result(), Source.FORWARD);
		return left;
	}

	// ---- 正向 ----

	private int advanceForward(int left) {
		forward.step(left);
		if (forward.isDone()) settleForward();
		return left;
	}

	/** 正向搜尋結束了：照它的結果收尾，或接著先安全靠近。 */
	private void settleForward() {
		SearchResult r = forward.result();
		if (r.status() == SearchResult.Status.PARTIAL && staged && rules.approach()) {
			// 走向未載入邊界的那一段也要回得來才走；一步都不能走時照「未載入」或「預算用完」回報
			boolean ranOut = r.stats().expandedNodes() >= r.stats().budget();
			SearchResult none = withPath(r, ranOut ? SearchResult.Status.BUDGET_EXHAUSTED : SearchResult.Status.CHUNK_UNLOADED, List.of());
			verifyReturn(r.steps(), none, Source.FORWARD, true);
			return;
		}
		if (r.status() == SearchResult.Status.BUDGET_EXHAUSTED && staged) {
			giveUp(r);
			return;
		}
		finish(r, Source.FORWARD);
	}

	// ---- 先安全靠近 ----

	/** 沒有完整路線、也證明不了無路：規則准許就先安全靠近，否則照 {@code result} 回報。 */
	private void giveUp(SearchResult result) {
		List<PathStep> closer = rules.approach() ? forward.approachPath() : List.of();
		if (closer.isEmpty()) {
			finish(result, Source.FORWARD);
			return;
		}
		verifyReturn(closer, result, Source.APPROACH, false);
	}

	/**
	 * 確認 {@code path} 回得來才走：先一步一步反著問，有一步不行就從停點另找不挖不放的回程。
	 *
	 * @param ifNone       一步都不能走時照它回報
	 * @param takenAs      走了(整段或前幾步)時記成哪一種來源
	 * @param gentlerRoute 回不來時要不要另找一次落差不超過一格的走法
	 */
	private void verifyReturn(List<PathStep> path, SearchResult ifNone, Source takenAs, boolean gentlerRoute) {
		approach = path;
		shortfall = ifNone;
		approachSource = takenAs;
		mayFindGentlerRoute = gentlerRoute;
		steppedBack = 0;
		advance = this::advanceStepBack;
	}

	/** 沿這段路一步一步問：從下一個站位能不能不挖不放走回上一個站位。一步算一個節點的運算量。 */
	private int advanceStepBack(int left) {
		int used = 0;
		while (used < left && steppedBack < approach.size() && canStepBack(approach.get(steppedBack))) {
			steppedBack++;
			used++;
		}
		if (steppedBack == approach.size()) {
			finishApproach(approach.size());
			return Math.max(1, used);
		}
		if (used == left) return used;
		// 有一步反過來走不通：從停點另找不挖不放的回程，額度整趟導航共用
		int budget = config.returnNodeBudget() - returnNodesSpent;
		if (budget <= 0) {
			noWayBack();
			return used + 1;
		}
		PathStep last = approach.get(approach.size() - 1);
		SearchConfig cfg = config.withBudget(budget, config.perTickNodeQuota())
			.withPartial(false, false).withDiagnosticRelaxation(false);
		returnTrip = Pathfinder.start(grid, last.toX(), last.toY(), last.toZ(), new Goal.Block(startX, startY, startZ),
			rules.walkOnly().approach(false), 0, cfg);
		advance = this::advanceReturnTrip;
		return used + 1;
	}

	private boolean canStepBack(PathStep step) {
		List<PathStep> out = new ArrayList<>();
		ActionRules.expand(grid, rules.walkOnly(), config, step.toX(), step.toY(), step.toZ(), 0, 0, false, false,
			config.enabledDrivers(), new ActionRules.Rejections(), out);
		for (PathStep back : out) {
			if (back.toX() == step.fromX() && back.toY() == step.fromY() && back.toZ() == step.fromZ()) return true;
		}
		return false;
	}

	private int advanceReturnTrip(int left) {
		returnTrip.step(left);
		if (returnTrip.isDone()) {
			boolean returns = returnTrip.result().status() == SearchResult.Status.REACHED;
			returnNodesSpent += returnTrip.expandedNodes();
			returnTrip = null;
			if (returns) finishApproach(approach.size());
			else noWayBack();
		}
		return left;
	}

	/**
	 * 整段路確認不了回程。走向未載入邊界的那一段先另找一次不挖不放、落差不超過一格的走法
	 * (最多 {@link #GENTLER_ROUTE_NODES} 個節點)；其餘退到已經確認的位置。
	 */
	private void noWayBack() {
		int verified = verifiedStop();
		if (!mayFindGentlerRoute) {
			finishApproach(verified);
			return;
		}
		mayFindGentlerRoute = false;
		verifiedPrefix = List.copyOf(approach.subList(0, verified));
		SearchConfig cfg = config.withBudget(GENTLER_ROUTE_NODES, config.perTickNodeQuota())
			.withPartial(false, true).withDiagnosticRelaxation(false);
		gentler = Pathfinder.start(grid, startX, startY, startZ, goal, rules.walkOnly().fallAtMost(1).approach(false), 0, cfg);
		advance = this::advanceGentlerRoute;
	}

	private int advanceGentlerRoute(int left) {
		gentler.step(left);
		if (gentler.isDone()) {
			SearchResult r = gentler.result();
			if (r.status() == SearchResult.Status.REACHED) {
				finish(r, Source.GENTLER_ROUTE);
			} else if (r.status() == SearchResult.Status.PARTIAL) {
				approach = r.steps();
				approachSource = Source.GENTLER_ROUTE;
				steppedBack = 0;
				advance = this::advanceStepBack;
			} else {
				finishApproach(0);
			}
		}
		return left;
	}

	/**
	 * 回程沒有確認時退到哪裡：已經逐步驗證過的那幾步裡，最後一個准許停下、而且比出發時更靠近目標的站位。
	 * 回傳要走幾步；0 表示沒有這種站位。
	 */
	private int verifiedStop() {
		double startEstimate = Heuristic.estimate(goal, startX, startY, startZ, rules.sprints());
		for (int n = steppedBack; n > 0; n--) {
			PathStep s = approach.get(n - 1);
			if (grid.partialStopAllowed(s.toX(), s.toY(), s.toZ())
				&& Heuristic.estimate(goal, s.toX(), s.toY(), s.toZ(), rules.sprints()) < startEstimate) {
				return n;
			}
		}
		return 0;
	}

	/** 走 {@link #approach} 的前 {@code steps} 步；0 步就走原路確認過的那幾步，也沒有就照 {@link #shortfall} 回報。 */
	private void finishApproach(int steps) {
		if (steps > 0) {
			finish(withPath(shortfall, SearchResult.Status.PARTIAL, approach.subList(0, steps)), approachSource);
		} else if (!verifiedPrefix.isEmpty()) {
			finish(withPath(shortfall, SearchResult.Status.PARTIAL, verifiedPrefix), Source.FORWARD);
		} else {
			finish(shortfall, source);
		}
	}

	// ---- 收尾 ----

	private void finish(SearchResult result, Source from) {
		finished = result;
		source = from;
	}

	/** 以 {@code base} 的統計為底、換上 {@code steps} 這條路線的結果。 */
	private static SearchResult withPath(SearchResult base, SearchResult.Status status, List<PathStep> steps) {
		double cost = 0.0;
		int breaks = 0, places = 0;
		for (PathStep s : steps) {
			cost += s.costTicks();
			breaks += s.breakCount();
			places += s.placeCount();
		}
		SearchResult.SearchStats b = base.stats();
		SearchResult.SearchStats stats = new SearchResult.SearchStats(b.goalVersion(), b.startX(), b.startY(), b.startZ(),
			b.expandedNodes(), b.phase1Expanded(), b.phase2Expanded(), b.budget(), b.maxFrontierPerCell(), b.frontierTruncated(),
			b.rejectedProtected(), b.rejectedNoScaffold(), b.rejectedDanger(), b.rejectedBreath(), b.rejectedUnloaded(), b.rejectedFallLimit(),
			b.rejectedMissingMaterial(), steps.size(), breaks, places);
		return new SearchResult(status, base.phase(), base.phase1StopReason(), steps, cost, Set.of(), false, stats);
	}
}
