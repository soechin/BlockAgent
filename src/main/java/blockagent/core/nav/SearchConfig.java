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
	long goalVersion,
	int returnNodeBudget,
	Arrival arrival
) {
	/**
	 * 開路接著前一段(或重算前)走到起點的那一步：從哪一格來、有沒有挖。搜尋的第一步照它判斷岩石裡的急轉彎與轉彎平手價，
	 * 否則每一段、每次重算的第一步都不受「一次只轉 45 度」管(離線重放：堡壘第 3 條在分段的接口挖出一個直角)。沒有就是 null。
	 */
	public record Arrival(int fromX, int fromY, int fromZ, int toX, int toY, int toZ, boolean dug) {
		/** {@code step} 走完時的來向。 */
		public static Arrival of(PathStep step) {
			boolean dug = step.changes().stream().anyMatch(c -> c.kind() == PathStep.BlockChange.ChangeKind.BREAK);
			return new Arrival(step.fromX(), step.fromY(), step.fromZ(), step.toX(), step.toY(), step.toZ(), dug);
		}
	}

	/** 預設整趟展開節點預算(設計取捨：500/tick × 30 tick = 15,000，最多等 30 tick，遠小於 StuckPolicy 判定卡住的時間)。 */
	public static final int DEFAULT_TOTAL_BUDGET = 15_000;
	/**
	 * 開路一段搜尋的整趟展開節點預算(實測：搜尋狀態帶著來向之後，堡壘第 3 條最陡的兩段(16 格內下 16 格)要 20,232 與 22,058 個節點，
	 * 取約兩倍餘量；每 tick 配額照 {@link #DEFAULT_PER_TICK_QUOTA}，最多等 90 tick，開路一段本來就要動工幾十秒)。只給開路用。
	 */
	public static final int ROAD_TOTAL_BUDGET = 45_000;
	/** 預設每 tick 展開節點配額(實測調校：{@code NavExperimentsTest} 單執行緒約 85 節點/ms，500 節點 P50 ≈ 4.6ms、P95 &lt; 10ms，留在主執行緒算)。 */
	public static final int DEFAULT_PER_TICK_QUOTA = 500;
	/** 只用既有通道的搜尋(不准開闢新通道時)的繞路上限：直線估計倍率(實測調校：{@code NavExperimentsTest} 用 4x+1500 時 350 格暢通礦道仍走得到)。 */
	public static final double DEFAULT_DETOUR_MULTIPLIER = 4.0;
	/** 只用既有通道的搜尋的繞路上限：固定寬容值(tick；實測調校，同上一項，約等同 350–400 格暢通礦道)。 */
	public static final double DEFAULT_DETOUR_SLACK_TICKS = 1500.0;
	/** 局部修整限於露天(設計取捨：以保住室內矮牆與建築結構為先，避免室內誤拆；樹冠下也算露天，因為高度圖用 MOTION_BLOCKING_NO_LEAVES)。 */
	public static final boolean DEFAULT_LOCAL_SHAPING_OPEN_SKY = true;
	/** 同一座標最多保留的 Pareto 材料候選數(防高材料數造成記憶體膨脹)。 */
	public static final int DEFAULT_MAX_CANDIDATES_PER_CELL = 16;

	/** 反射與戰鬥使用的較小預算(快速先走一段安全路線)。 */
	public static final int REFLEX_TOTAL_BUDGET = 2_000;
	/**
	 * 一趟導航驗證回程可用的節點數(實測調校：{@code RouteSearchTest} 的遠方台地、長屋、深坑與半磚高台，
	 * 多數停點沿原路逐步驗證就走得回去、不必搜尋；要搜尋的半磚高台在 2,000 個節點內找到繞回去的路，等於多等 4 tick)。
	 */
	public static final int DEFAULT_RETURN_BUDGET = 2_000;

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
			1L,
			DEFAULT_RETURN_BUDGET,
			null
		);
	}

	/** 反射與戰鬥用：預算用完時先走一段({@link NavGrid#partialStopAllowed} 准許停下的地方)，不做診斷搜尋。 */
	public static SearchConfig forReflex(long goalVersion) {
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
			goalVersion,
			0,
			null
		);
	}

	public SearchConfig withBudget(int totalBudget, int perTick) {
		return new SearchConfig(totalBudget, perTick, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidatesPerCell, allowBudgetPartial,
			allowBoundaryPartial, enableDiagnosticRelaxation, enabledDrivers, goalVersion, returnNodeBudget, arrival);
	}

	public SearchConfig withDetourCap(boolean enabled, double multiplier, double slackTicks) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, multiplier, slackTicks, enabled,
			localShapingRequiresOpenSky, maxCandidatesPerCell, allowBudgetPartial, allowBoundaryPartial,
			enableDiagnosticRelaxation, enabledDrivers, goalVersion, returnNodeBudget, arrival);
	}

	public SearchConfig withLocalShapingOpenSky(boolean openSkyOnly) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, openSkyOnly, maxCandidatesPerCell, allowBudgetPartial, allowBoundaryPartial,
			enableDiagnosticRelaxation, enabledDrivers, goalVersion, returnNodeBudget, arrival);
	}

	public SearchConfig withDrivers(Set<MoveKind> drivers) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidatesPerCell, allowBudgetPartial,
			allowBoundaryPartial, enableDiagnosticRelaxation, drivers, goalVersion, returnNodeBudget, arrival);
	}

	public SearchConfig withGoalVersion(long version) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidatesPerCell, allowBudgetPartial,
			allowBoundaryPartial, enableDiagnosticRelaxation, enabledDrivers, version, returnNodeBudget, arrival);
	}

	public SearchConfig withMaxCandidates(int maxCandidates) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidates, allowBudgetPartial,
			allowBoundaryPartial, enableDiagnosticRelaxation, enabledDrivers, goalVersion, returnNodeBudget, arrival);
	}

	public SearchConfig withPartial(boolean budgetPartial, boolean boundaryPartial) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidatesPerCell, budgetPartial,
			boundaryPartial, enableDiagnosticRelaxation, enabledDrivers, goalVersion, returnNodeBudget, arrival);
	}

	/** 這次搜尋驗證回程還能用幾個節點(同一趟導航共用一份，由導航扣掉用過的)。 */
	public SearchConfig withReturnBudget(int nodes) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidatesPerCell, allowBudgetPartial,
			allowBoundaryPartial, enableDiagnosticRelaxation, enabledDrivers, goalVersion, Math.max(0, nodes), arrival);
	}

	public SearchConfig withDiagnosticRelaxation(boolean enabled) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidatesPerCell, allowBudgetPartial,
			allowBoundaryPartial, enabled, enabledDrivers, goalVersion, returnNodeBudget, arrival);
	}

	/** 開路的這次搜尋接著哪一步(見 {@link Arrival})；null 是不接。 */
	public SearchConfig withArrival(Arrival from) {
		return new SearchConfig(totalNodeBudget, perTickNodeQuota, phase1DetourMultiplier, phase1DetourSlackTicks,
			phase1DetourCapEnabled, localShapingRequiresOpenSky, maxCandidatesPerCell, allowBudgetPartial,
			allowBoundaryPartial, enableDiagnosticRelaxation, enabledDrivers, goalVersion, returnNodeBudget, from);
	}
}
