package blockagent.core.nav;

import java.util.List;
import java.util.Set;

/**
 * 單次搜尋的結構化結果與診斷統計。
 *
 * @param undiagnosed {@link Status#NO_PATH} 時才會是 true：現有驅動與材料下無路已經確定，
 *                    但補上驅動或材料到不到得了，診斷搜尋沒有查完(預算用完或碰到未載入)
 */
public record SearchResult(
	Status status,
	int phase,
	String phase1StopReason,
	List<PathStep> steps,
	double totalCost,
	Set<MoveKind> missingDrivers,
	boolean undiagnosed,
	SearchStats stats
) {
	public enum Status {
		/** 找到抵達目標的完整路線。 */
		REACHED,
		/** 未載入邊界(或反射/戰鬥小預算)先走一段的部分路線。 */
		PARTIAL,
		/** 在搜尋範圍與規則下證明無路可達。 */
		NO_PATH,
		/** 展開節點數達整趟預算上限(或材料候選截斷導致無法證明無路)。 */
		BUDGET_EXHAUSTED,
		/** 前方碰到未載入區塊且沒有可安全前進的分段候選。 */
		CHUNK_UNLOADED,
		/** 僅因可用墊腳材料不足而無路可達。 */
		MISSING_MATERIALS,
		/** 現有驅動下無路，但放寬驅動(規則、材料與保護不變)可達；結果不執行，僅回報缺哪些驅動。 */
		MISSING_DRIVER,
		/** 採用前重查或中途方塊更新使路徑失效。 */
		PATH_INVALID,
		/** 執行階段因實體阻擋、逾時或伺服器拒絕而受阻。 */
		EXECUTION_BLOCKED
	}

	public SearchResult {
		steps = steps == null ? List.of() : List.copyOf(steps);
		missingDrivers = missingDrivers == null ? Set.of() : Set.copyOf(missingDrivers);
	}

	public boolean hasPath() {
		return (status == Status.REACHED || status == Status.PARTIAL) && !steps.isEmpty();
	}

	public boolean isReached() {
		return status == Status.REACHED;
	}

	/** 統計沿用這一次的(展開數、擋下次數)，換上 {@code path} 這條路線(長度、挖放數與價錢重算)、狀態與停下原因。 */
	public SearchResult withSteps(Status newStatus, String reason, List<PathStep> path) {
		double cost = 0.0;
		int breaks = 0, places = 0;
		for (PathStep s : path) {
			cost += s.costTicks();
			breaks += s.breakCount();
			places += s.placeCount();
		}
		SearchStats b = stats;
		SearchStats with = new SearchStats(b.goalVersion(), b.startX(), b.startY(), b.startZ(),
			b.expandedNodes(), b.phase1Expanded(), b.phase2Expanded(), b.budget(), b.maxFrontierPerCell(), b.frontierTruncated(),
			b.rejectedProtected(), b.rejectedNoScaffold(), b.rejectedDanger(), b.rejectedBreath(), b.rejectedUnloaded(), b.rejectedFallLimit(),
			b.rejectedMissingMaterial(), b.rejectedMissingTool(), path.size(), breaks, places);
		return new SearchResult(newStatus, phase, reason, path, cost, Set.of(), false, with);
	}

	public int breakCount() {
		int total = 0;
		for (PathStep s : steps) total += s.breakCount();
		return total;
	}

	public int placeCount() {
		int total = 0;
		for (PathStep s : steps) total += s.placeCount();
		return total;
	}

	/** 每次搜尋的結構化診斷統計(供日誌、基準對照與傾印驗證)。 */
	public record SearchStats(
		long goalVersion,
		int startX, int startY, int startZ,
		int expandedNodes,
		int phase1Expanded,
		int phase2Expanded,
		int budget,
		int maxFrontierPerCell,
		boolean frontierTruncated,
		int rejectedProtected,
		int rejectedNoScaffold,
		int rejectedDanger,
		int rejectedBreath,
		int rejectedUnloaded,
		int rejectedFallLimit,
		int rejectedMissingMaterial,
		/** 身上沒有對的工具、徒手挖太慢而沒挖的次數({@link ActionRules.Rejections#missingTool})。 */
		int rejectedMissingTool,
		int pathLength,
		int breaksInPath,
		int placesInPath
	) {
	}
}
