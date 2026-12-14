package blockagent.core.nav;

import blockagent.core.result.Kv;

/**
 * 單趟導航的結案結果與診斷原因(純邏輯資料，不引用 Minecraft)。
 * 綁定 {@code goalVersion}，避免換目標後誤收到上一趟的失敗。
 */
public record NavOutcome(
	long goalVersion,
	Reason reason,
	String decidedBy,
	int expandedNodes,
	int phase,
	MoveKind missingDriver,
	MoveKind failedMove,
	int failedX,
	int failedY,
	int failedZ,
	String detail
) {
	/** 結案原因分類(REVIEW.md R93)。 */
	public enum Reason {
		ARRIVED,
		NO_PATH,
		BUDGET_EXHAUSTED,
		UNLOADED_CHUNK,
		MISSING_MATERIALS,
		MISSING_DRIVER,
		PATH_INVALIDATED,
		EXECUTION_BLOCKED
	}

	public boolean isFailure() {
		return reason != Reason.ARRIVED;
	}

	public static NavOutcome arrived(long goalVersion, int expandedNodes, int phase) {
		return new NavOutcome(goalVersion, Reason.ARRIVED, "executor", expandedNodes, phase, null, null, 0, 0, 0, "arrived");
	}

	public static NavOutcome fromSearch(long goalVersion, SearchResult res) {
		Reason r = switch (res.status()) {
			case REACHED -> Reason.ARRIVED;
			case NO_PATH -> Reason.NO_PATH;
			case BUDGET_EXHAUSTED -> Reason.BUDGET_EXHAUSTED;
			case CHUNK_UNLOADED -> Reason.UNLOADED_CHUNK;
			case MISSING_MATERIALS -> Reason.MISSING_MATERIALS;
			case MISSING_DRIVER -> Reason.MISSING_DRIVER;
			case PATH_INVALID -> Reason.PATH_INVALIDATED;
			case EXECUTION_BLOCKED -> Reason.EXECUTION_BLOCKED;
			case PARTIAL -> Reason.BUDGET_EXHAUSTED;
		};
		MoveKind firstMissing = res.missingDrivers().isEmpty() ? null : res.missingDrivers().iterator().next();
		String detail = switch (r) {
			case MISSING_DRIVER -> "missing driver " + res.missingDrivers();
			case MISSING_MATERIALS -> "insufficient scaffold materials";
			case BUDGET_EXHAUSTED -> "search budget exhausted (" + res.stats().expandedNodes() + "/" + res.stats().budget() + ")";
			case UNLOADED_CHUNK -> "path blocked by unloaded chunk";
			case NO_PATH -> res.undiagnosed()
				? "no reachable path (could not tell whether a missing move or more scaffold would help: that check ran out of budget)"
				: "no reachable path";
			default -> r.name().toLowerCase(java.util.Locale.ROOT);
		};
		return new NavOutcome(goalVersion, r, "pathfinder", res.stats().expandedNodes(), res.phase(),
			firstMissing, null, 0, 0, 0, detail);
	}

	public static NavOutcome executionBlocked(long goalVersion, MoveKind move, int x, int y, int z, String detail) {
		return new NavOutcome(goalVersion, Reason.EXECUTION_BLOCKED, "executor", 0, 0, null, move, x, y, z, detail);
	}

	public static NavOutcome pathInvalidated(long goalVersion, int x, int y, int z, String detail) {
		return new NavOutcome(goalVersion, Reason.PATH_INVALIDATED, "executor", 0, 0, null, null, x, y, z, detail);
	}

	/** 供行動記錄與測試核對的結構化摘要(含 decided_by、reason、expanded)。 */
	public String summary() {
		Kv kv = Kv.of()
			.put("decided_by", decidedBy)
			.put("reason", reason.name().toLowerCase(java.util.Locale.ROOT))
			.put("expanded", expandedNodes);
		if (phase > 0) kv.put("phase", phase);
		if (missingDriver != null) kv.put("missing_driver", missingDriver.name());
		if (failedMove != null) {
			kv.put("failed_move", failedMove.name());
			kv.put("failed_at", failedX + "," + failedY + "," + failedZ);
		}
		if (detail != null && !detail.isBlank()) kv.put("detail", detail);
		return kv.toString();
	}
}
