package blockagent.core.nav;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntUnaryOperator;

/**
 * 算路的正式入口：在正向的兩階段搜尋({@link Pathfinder})之外，照固定順序排進其他幾種搜尋，各有自己的節點額度。
 * <ol>
 *   <li>正向搜尋先獨跑 {@link #SOLO_ROUNDS} 輪。還在找時，沿障礙物的搜尋每輪分到 {@link #FOLLOW_NODES_PER_ROUND} 個節點，
 *       其餘給正向；先結束的一方把份額交還。沿障礙物的搜尋只交完整路線。</li>
 *   <li>兩者都沒有完整路線、正向還停在第一階段時，對候選站位列得完的目標做反查({@link ReverseProbe})：
 *       接回起點就還原路線、用實際材料重查後採用；證明第一階段走不到就直接看能不能開闢新通道；其餘都當成沒有結論。</li>
 *   <li>選出的路線有挖放、而且動手之後又往下走(或那一步本身沒有升高)時，另找一條完全不挖不放的路，
 *       成本不超過原路加上平地跑 {@link #DETOUR_ALLOWANCE_BLOCKS} 格的時間就改走它。</li>
 *   <li>預算用完而規則准許先靠近({@link PathRules#approach})時，交出一段確認回得來的部分路徑。</li>
 *   <li>規則准許先靠近時，正向搜尋交出的部分路徑(走向未載入邊界的那一段)也要確認回得來才走：
 *       先一步一步反著問，有一步不行就從停點另找不挖不放的回程；還是回不來就另找一條不挖不放、落差不超過一格的走法，
 *       再不行退到已經確認的位置，一步都不能走就照未載入或預算用完回報。</li>
 * </ol>
 * 「一輪」是 {@link #ROUND_NODES} 個節點的運算量，也就是預設的每 tick 配額；排程只數節點、不讀時鐘，
 * 所以分幾次推進結果都一樣。預算用完先走一段的身分(反射與戰鬥，{@link SearchConfig#allowBudgetPartial})只做正向搜尋。
 * <p>
 * 以下額度都是實測調校：{@code RouteSearchTest} 用開闊地的長牆與城牆、長屋遠門、迷宮、封死的房間與洞穴對照，
 * 取「原本 6 輪內找得到的路不變慢、原本找得到的不弄丟」之下等待最短的一組。
 */
public final class RouteSearch {
	/** 一輪的運算量(節點)：和預設的每 tick 配額相同。 */
	static final int ROUND_NODES = SearchConfig.DEFAULT_PER_TICK_QUOTA;
	/** 正向搜尋先獨跑幾輪(原本找得到的路多半在這之內找到，不受其他搜尋拖慢)。 */
	static final int SOLO_ROUNDS = 6;
	/** 並行時沿障礙物的搜尋每輪分到的節點數。 */
	static final int FOLLOW_NODES_PER_ROUND = 200;
	/** 沿障礙物的搜尋總共最多展開幾個節點(門在沿牆 100 格外的長牆約 1,200 個找到)。 */
	static final int FOLLOW_TOTAL_NODES = 2_500;
	/** 反查每輪做幾次展開(反查一次展開的運算時間約是正向一個節點的 3 倍，166 次約等於一輪)。 */
	static final int REVERSE_WORK_PER_ROUND = 166;
	/** 反查總共最多做幾次展開。 */
	static final int REVERSE_TOTAL_WORK = 3_000;
	/** 反查證明第一階段走不到之後，開闢新通道的搜尋換成施工估計後至少有幾個節點可用。 */
	static final int PHASE_TWO_RESERVE_NODES = 5_000;
	/** 另找不挖不放的路最多展開幾個節點。 */
	static final int PLAIN_DETOUR_NODES = 5_000;
	/** 不挖不放的路比原路多花的時間在平地跑這麼多格以內就改走它。 */
	static final int DETOUR_ALLOWANCE_BLOCKS = 60;

	/** 最後的結果出自哪一種搜尋。 */
	public enum Source {
		FORWARD,
		FOLLOW_OBSTACLES,
		REVERSE,
		AFTER_CLOSED,
		PLAIN_DETOUR,
		APPROACH
	}

	/**
	 * 各種搜尋各做了多少(供紀錄核對)。
	 *
	 * @param source      結果出自哪一種搜尋
	 * @param forward     正向搜尋展開的節點數
	 * @param follow      沿障礙物的搜尋展開的節點數
	 * @param reverse     反查做的展開次數
	 * @param afterClosed 反查證明走不到之後，開闢新通道的搜尋展開的節點數
	 * @param plainDetour 另找不挖不放的路展開的節點數
	 * @param returnTrip  驗證回程用掉的節點數
	 */
	public record Tally(Source source, int forward, int follow, int reverse, int afterClosed, int plainDetour, int returnTrip) {
	}

	private final NavGrid grid;
	private final int startX, startY, startZ;
	private final Goal goal;
	private final PathRules rules;
	private final int availableScaffold;
	private final SearchConfig config;
	/** 除了正向搜尋還排其他搜尋。 */
	private final boolean staged;

	private final Pathfinder.Session forward;
	private Pathfinder.Session follow;
	private ReverseProbe probe;
	private ReverseProbe.Verdict verdict = ReverseProbe.Verdict.UNDECIDED;
	private Pathfinder.Session afterClosed;
	private Pathfinder.Session plain;
	private Pathfinder.Session returnTrip;

	/** 現在輪到哪一種搜尋：給它最多幾個節點的運算量，回傳用掉多少。 */
	private IntUnaryOperator advance = this::advanceForward;
	/** 現在這一種搜尋已經用掉的運算量；正向(含沿障礙物)與反查照它分輪。 */
	private int units;
	/** 這一輪有沒有分給沿障礙物的搜尋、正向搜尋。 */
	private boolean roundFollows, roundForwards;
	/** 等著和不挖不放的路比較的路線。 */
	private SearchResult candidate;
	private Source candidateSource;
	/** 沒有完整路線時要回報的結果(先靠近不成就照它)。 */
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
		this.availableScaffold = Math.max(0, availableScaffold);
		this.config = config;
		this.staged = !config.allowBudgetPartial();
		this.forward = Pathfinder.start(grid, startX, startY, startZ, goal, rules, availableScaffold, config);
		if (forward.isDone()) settleForward();
	}

	/** 建立可分次推進的搜尋。 */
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
		return new Tally(source, forward.expandedNodes(), follow == null ? 0 : follow.expandedNodes(),
			probe == null ? 0 : probe.work(), afterClosed == null ? 0 : afterClosed.expandedNodes(),
			plain == null ? 0 : plain.expandedNodes(), returnNodesSpent + (returnTrip == null ? 0 : returnTrip.expandedNodes()));
	}

	/** 最多做 {@code maxNodes} 個節點的運算量；結束時回傳結果，還沒結束回傳 null。 */
	public SearchResult step(int maxNodes) {
		int left = Math.max(1, maxNodes);
		while (left > 0 && finished == null) {
			left -= advance.applyAsInt(left);
		}
		return finished;
	}

	// ---- 正向與沿障礙物 ----

	private int advanceForward(int left) {
		int pos = units % ROUND_NODES;
		// 這一輪怎麼分在輪初就定下來：中途有一方結束，剩下的份額到下一輪才交還，分幾次推進結果才會一樣
		if (pos == 0) {
			roundFollows = follow != null && !follow.isDone();
			roundForwards = !forward.isDone();
		}
		boolean followTurn = roundFollows && (!roundForwards || pos < FOLLOW_NODES_PER_ROUND);
		int chunkEnd = followTurn && roundForwards ? FOLLOW_NODES_PER_ROUND : ROUND_NODES;
		int n = Math.min(left, chunkEnd - pos);
		if (followTurn) follow.step(n);
		else if (roundForwards) forward.step(n);
		units += n;
		if (units % ROUND_NODES == 0) endForwardRound();
		return n;
	}

	/** 每輪結束時看結果：同一輪裡兩邊都找到路時用正向的。 */
	private void endForwardRound() {
		if (forward.isDone() && settleForward()) return;
		boolean followDone = follow != null && follow.isDone();
		if (followDone && follow.result().status() == SearchResult.Status.REACHED) {
			consider(follow.result(), Source.FOLLOW_OBSTACLES);
			return;
		}
		// 正向已經進了第二階段：第一階段有結論了，只走既有通道的搜尋不必再找
		if (follow != null && !followDone && forward.currentPhase() != 1) {
			follow = null;
		}
		if (forward.isDone()) {
			if (follow == null || followDone) afterForwardRanOut();
			return;
		}
		if (staged && follow == null && units == SOLO_ROUNDS * ROUND_NODES && forward.currentPhase() == 1) {
			SearchConfig cfg = config.withBudget(FOLLOW_TOTAL_NODES, config.perTickNodeQuota())
				.withPartial(false, false).withDiagnosticRelaxation(false);
			follow = Pathfinder.start(grid, startX, startY, startZ, goal, rules.approach(false), availableScaffold, cfg,
				Pathfinder.Mode.FOLLOW_OBSTACLES);
		}
	}

	/** 正向搜尋結束了：有結論就照它收尾並回傳 true；只是預算用完、還有別的搜尋可等時回傳 false。 */
	private boolean settleForward() {
		SearchResult r = forward.result();
		if (r.status() == SearchResult.Status.REACHED) {
			consider(r, Source.FORWARD);
			return true;
		}
		if (r.status() == SearchResult.Status.PARTIAL && staged && rules.approach()) {
			// 走向未載入邊界的那一段也要回得來才走；一步都不能走時照「未載入」或「預算用完」回報
			boolean ranOut = r.stats().expandedNodes() >= r.stats().budget();
			SearchResult none = withPath(r, ranOut ? SearchResult.Status.BUDGET_EXHAUSTED : SearchResult.Status.CHUNK_UNLOADED, List.of());
			source = Source.FORWARD;
			verifyReturn(r.steps(), none, Source.FORWARD, true);
			return true;
		}
		if (r.status() != SearchResult.Status.BUDGET_EXHAUSTED || !staged) {
			finish(r, Source.FORWARD);
			return true;
		}
		return false;
	}

	/** 正向預算用完，沿障礙物也沒有找到路。 */
	private void afterForwardRanOut() {
		SearchResult r = forward.result();
		List<int[]> targets = new ArrayList<>();
		// 正向停在第二階段表示第一階段已經有結論，不必反查
		if (r.phase() != 1 || !Pathfinder.GoalPrecheck.enumerateTargets(goal, targets) || targets.isEmpty()) {
			giveUp(r, Source.FORWARD);
			return;
		}
		probe = new ReverseProbe(grid, rules, config, startX, startY, startZ).guidedTowardStart();
		for (int[] t : targets) probe.addTarget(goal, t[0], t[1], t[2]);
		advance = this::advanceReverse;
		units = 0;
	}

	// ---- 反查 ----

	private int advanceReverse(int left) {
		int pos = units % ROUND_NODES;
		if (pos == 0) {
			verdict = probe.run(Math.min(REVERSE_WORK_PER_ROUND, REVERSE_TOTAL_WORK - probe.work()));
		}
		int n = Math.min(left, ROUND_NODES - pos);
		units += n;
		if (units % ROUND_NODES == 0) endReverseRound();
		return n;
	}

	private void endReverseRound() {
		SearchResult ranOut = forward.result();
		if (verdict == ReverseProbe.Verdict.REACHES_START) {
			// 反查把材料當成夠用：還原出來的路要用實際材料整條重查，不過就當成沒有結論
			List<PathStep> path = probe.pathFromStart();
			if (PathValidator.isValid(grid, path, rules, config, availableScaffold)) {
				consider(withPath(ranOut, SearchResult.Status.REACHED, path), Source.REVERSE);
			} else {
				giveUp(ranOut, Source.REVERSE);
			}
			return;
		}
		if (verdict == ReverseProbe.Verdict.CLOSED) {
			// 開闢新通道的搜尋會先照下界版找一小段，那一段不佔保留的額度
			int nodes = Math.max(PHASE_TWO_RESERVE_NODES + Pathfinder.PHASE_TWO_EXACT_NODES,
				config.totalNodeBudget() - forward.expandedNodes());
			afterClosed = Pathfinder.start(grid, startX, startY, startZ, goal, rules.approach(false), availableScaffold,
				config.withBudget(nodes, config.perTickNodeQuota()), Pathfinder.Mode.PHASE_ONE_CLOSED);
			advance = this::advanceAfterClosed;
			return;
		}
		if (probe.exhausted() || probe.work() >= REVERSE_TOTAL_WORK) giveUp(ranOut, Source.REVERSE);
	}

	private int advanceAfterClosed(int left) {
		afterClosed.step(left);
		if (afterClosed.isDone()) {
			SearchResult r = afterClosed.result();
			if (r.status() == SearchResult.Status.BUDGET_EXHAUSTED) giveUp(r, Source.AFTER_CLOSED);
			else finish(r, Source.AFTER_CLOSED);
		}
		return left;
	}

	// ---- 修整或繞路 ----

	/** 找到完整路線：該和不挖不放的路比就先比，否則直接採用。 */
	private void consider(SearchResult found, Source from) {
		if (!staged || found.phase() != 1 || !givesBackHeight(found.steps())) {
			finish(found, from);
			return;
		}
		double limit = found.totalCost() + DETOUR_ALLOWANCE_BLOCKS * NavCosts.flatOneBlockTicks(rules.sprints());
		double startEstimate = Heuristic.estimate(goal, startX, startY, startZ, rules.sprints());
		SearchConfig cfg = config.withDetourCap(true, 1.0, limit - startEstimate)
			.withBudget(PLAIN_DETOUR_NODES, config.perTickNodeQuota())
			.withPartial(false, false).withDiagnosticRelaxation(false);
		plain = Pathfinder.start(grid, startX, startY, startZ, goal, rules.walkOnly().approach(false), 0, cfg);
		candidate = found;
		candidateSource = from;
		advance = this::advancePlainDetour;
	}

	/**
	 * 路線動了地形之後有沒有把高度還回去：動手那一步本身沒有升高(平走、下行)，或之後又走到比那一步終點低的地方。
	 * 翻過牆再下到另一邊(牆內的地板比牆外高或低都一樣)、削掉一格後平著走過去都算；
	 * 削一格或墊一步上坡後一路留在高處的不算。只看路線本身，不猜這裡是不是建築。
	 */
	static boolean givesBackHeight(List<PathStep> steps) {
		for (int i = 0; i < steps.size(); i++) {
			PathStep changed = steps.get(i);
			if (changed.changes().isEmpty()) continue;
			if (changed.toY() <= changed.fromY()) return true;
			for (int k = i + 1; k < steps.size(); k++) {
				if (steps.get(k).toY() < changed.toY()) return true;
			}
		}
		return false;
	}

	private int advancePlainDetour(int left) {
		plain.step(left);
		if (plain.isDone()) {
			SearchResult r = plain.result();
			if (r.status() == SearchResult.Status.REACHED) finish(r, Source.PLAIN_DETOUR);
			else finish(candidate, candidateSource);
		}
		return left;
	}

	// ---- 先安全靠近 ----

	/** 沒有完整路線、也證明不了無路：規則准許就先安全靠近，否則照 {@code result} 回報。 */
	private void giveUp(SearchResult result, Source from) {
		List<PathStep> closer = rules.approach() ? forward.approachPath() : List.of();
		if (closer.isEmpty()) {
			finish(result, from);
			return;
		}
		source = from;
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
	 * (額度同 {@link #PLAIN_DETOUR_NODES})；其餘退到已經確認的位置。
	 */
	private void noWayBack() {
		int verified = verifiedStop();
		if (!mayFindGentlerRoute) {
			finishApproach(verified);
			return;
		}
		mayFindGentlerRoute = false;
		verifiedPrefix = List.copyOf(approach.subList(0, verified));
		SearchConfig cfg = config.withBudget(PLAIN_DETOUR_NODES, config.perTickNodeQuota())
			.withPartial(false, true).withDiagnosticRelaxation(false);
		plain = Pathfinder.start(grid, startX, startY, startZ, goal, rules.walkOnly().fallAtMost(1).approach(false), 0, cfg);
		advance = this::advanceGentlerRoute;
	}

	private int advanceGentlerRoute(int left) {
		plain.step(left);
		if (plain.isDone()) {
			SearchResult r = plain.result();
			if (r.status() == SearchResult.Status.REACHED) {
				finish(r, Source.PLAIN_DETOUR);
			} else if (r.status() == SearchResult.Status.PARTIAL) {
				approach = r.steps();
				approachSource = Source.PLAIN_DETOUR;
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
			b.rejectedProtected(), b.rejectedNoScaffold(), b.rejectedDanger(), b.rejectedUnloaded(), b.rejectedFallLimit(),
			b.rejectedMissingMaterial(), steps.size(), breaks, places);
		return new SearchResult(status, base.phase(), base.phase1StopReason(), steps, cost, Set.of(), false, stats);
	}
}
