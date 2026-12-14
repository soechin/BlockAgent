package blockagent.core.nav;

import java.util.EnumSet;
import java.util.Set;

/**
 * 單次尋路搜尋的參數設定(不可變)。整趟節點預算與每 tick 配額分開設，不讀系統時鐘。
 */
public record SearchConfig(
	int totalNodeBudget,
	int perTickNodeQuota,
	double phase1DetourMultiplier,
	double phase1DetourSlackTicks,
	boolean phase1DetourCapEnabled,
	boolean localShapingRequiresOpenSky,
	int maxCandidatesPerCell,
	boolean allowBudgetPartial,
	boolean allowBoundaryPartial,
	boolean enableDiagnosticRelaxation,
	Set<MoveKind> enabledDrivers,
	CellPredicate partialFilter,
	long goalVersion
) {
	/** 預設整趟展開節點預算(設計取捨：500/tick × 30 tick = 15,000，最多等 30 tick，遠小於 StuckPolicy 判定卡住的時間)。 */
	public static final int DEFAULT_TOTAL_BUDGET = 15_000;
	/** 預設每 tick 展開節點配額(實測調校：{@code NavExperimentsTest} 單執行緒約 85 節點/ms，500 節點 P50 ≈ 4.6ms、P95 &lt; 10ms，留在主執行緒算)。 */
	public static final int DEFAULT_PER_TICK_QUOTA = 500;
	/** 第一階段繞路上限：直線估計倍率(實測調校：{@code NavExperimentsTest} 用 4x+1500 時 350 格暢通礦道仍走既有通道，封閉洞穴 130 節點就切第二階段)。 */
	public static final double DEFAULT_DETOUR_MULTIPLIER = 4.0;
	/** 第一階段繞路上限：固定寬容值(tick；實測調校，同上一項，約等同 350–400 格暢通礦道)。 */
	public static final double DEFAULT_DETOUR_SLACK_TICKS = 1500.0;
	/** 局部修整限於露天(設計取捨：以保住室內矮牆與建築結構為先，避免室內誤拆；樹冠下也算露天，因為高度圖用 MOTION_BLOCKING_NO_LEAVES)。 */
	public static final boolean DEFAULT_LOCAL_SHAPING_OPEN_SKY = true;
	/** 同一座標最多保留的 Pareto 材料候選數(防高材料數造成記憶體膨脹)。 */
	public static final int DEFAULT_MAX_CANDIDATES_PER_CELL = 16;

	/** 反射與戰鬥使用的較小預算(快速先走一段安全路線)。 */
	public static final int REFLEX_TOTAL_BUDGET = 2_000;

	@FunctionalInterface
	public interface CellPredicate {
		boolean test(int x, int y, int z);
	}

	public SearchConfig {
		enabledDrivers = enabledDrivers == null ? EnumSet.allOf(MoveKind.class) : Set.copyOf(enabledDrivers);
	}

	public static SearchConfig defaults() {
		return new SearchConfig(
			DEFAULT_TOTAL_BUDGET,
			DEFAULT_PER_TICK_QUOTA,
			DEFAULT_DETOUR_MULTIPLIER,
			DEFAULT_DETOUR_SLACK_TICKS,
			true,
			DEFAULT_LOCAL_SHAPING_OPEN_SKY,
			DEFAULT_MAX_CANDIDATES_PER_CELL,
			false,
			true,
			true,
			EnumSet.allOf(MoveKind.class),
			null,
			1L
		);
	}

	public static SearchConfig forReflex(CellPredicate safeFilter, long goalVersion) {
		return new SearchConfig(
			REFLEX_TOTAL_BUDGET,
			REFLEX_TOTAL_BUDGET,
			DEFAULT_DETOUR_MULTIPLIER,
			DEFAULT_DETOUR_SLACK_TICKS,
			true,
			false,
			DEFAULT_MAX_CANDIDATES_PER_CELL,
			true,
			true,
			false,
			EnumSet.allOf(MoveKind.class),
			safeFilter,
			goalVersion
		);
	}

	public SearchConfig withBudget(int totalBudget, int perTick) {
		return new SearchConfig(totalBudget, perTick, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidatesPerCell, allowBudgetPartial,
			allowBoundaryPartial, enableDiagnosticRelaxation, enabledDrivers, partialFilter, goalVersion);
	}

	public SearchConfig withDetourCap(boolean enabled, double multiplier, double slackTicks) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, multiplier, slackTicks, enabled,
			localShapingRequiresOpenSky, maxCandidatesPerCell, allowBudgetPartial, allowBoundaryPartial,
			enableDiagnosticRelaxation, enabledDrivers, partialFilter, goalVersion);
	}

	public SearchConfig withLocalShapingOpenSky(boolean openSkyOnly) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, openSkyOnly, maxCandidatesPerCell, allowBudgetPartial, allowBoundaryPartial,
			enableDiagnosticRelaxation, enabledDrivers, partialFilter, goalVersion);
	}

	public SearchConfig withDrivers(Set<MoveKind> drivers) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidatesPerCell, allowBudgetPartial,
			allowBoundaryPartial, enableDiagnosticRelaxation, drivers, partialFilter, goalVersion);
	}

	public SearchConfig withGoalVersion(long version) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidatesPerCell, allowBudgetPartial,
			allowBoundaryPartial, enableDiagnosticRelaxation, enabledDrivers, partialFilter, version);
	}

	public SearchConfig withMaxCandidates(int maxCandidates) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidates, allowBudgetPartial,
			allowBoundaryPartial, enableDiagnosticRelaxation, enabledDrivers, partialFilter, goalVersion);
	}

	public SearchConfig withPartial(boolean budgetPartial, boolean boundaryPartial, CellPredicate filter) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidatesPerCell, budgetPartial,
			boundaryPartial, enableDiagnosticRelaxation, enabledDrivers, filter, goalVersion);
	}

	public SearchConfig withDiagnosticRelaxation(boolean enabled) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidatesPerCell, allowBudgetPartial,
			allowBoundaryPartial, enabled, enabledDrivers, partialFilter, goalVersion);
	}
}
