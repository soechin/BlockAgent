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
	/** 結案原因分類(docs/KNOWN_ISSUES.md R93)。 */
	public enum Reason {
		ARRIVED,
		NO_PATH,
		BUDGET_EXHAUSTED,
		/** 搜尋算不完、先靠近的部分路徑又回到選過的停點，而且沒有更接近目的地、也沒看到新地形(見 {@link SegmentTracker})。 */
		PARTIAL_LOOP,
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
			// 目標端預檢(Pathfinder.GoalPrecheck)證明目的地本身進不去：岩漿、不能挖的方塊、四面封死
			// 開路排不下去(RoadPlanner)：停在哪、被什麼擋住
			case NO_PATH -> res.phase1StopReason() != null && RoadPlanner.isStop(res.phase1StopReason()) ? res.phase1StopReason()
				: "goal_precheck".equals(res.phase1StopReason())
				? "the destination itself cannot be stood in (lava, an unbreakable or protected block, or sealed in)"
				: res.undiagnosed()
				? "no reachable path (could not tell whether a missing move or more scaffold would help: that check ran out of budget)"
				: "no reachable path";
			default -> r.name().toLowerCase(java.util.Locale.ROOT);
		};
		if (r == Reason.NO_PATH || r == Reason.BUDGET_EXHAUSTED) detail += rejectedNote(res.stats());
		return new NavOutcome(goalVersion, r, "pathfinder", res.stats().expandedNodes(), res.phase(),
			firstMissing, null, 0, 0, 0, detail);
	}

	/**
	 * 龍息團最久持續幾秒(26.3 javap：火球落地的 {@code DragonFireball.onHit} 是 {@code setDuration(600)}，
	 * 趴著噴火的 {@code DragonSittingFlamingPhase} 是 200；取長的 600 tick)。
	 */
	public static final int BREATH_CLOUD_SECONDS = 30;

	/**
	 * 次數的意思寫在回報裡，用得到的工具(goto、make_path、mine…)都看得到：每次試一步被擋就加 1，同一格可以被試很多次，
	 * 所以會遠大於搜尋的節點數。{@code danger} 也包含要墊方塊的格子已經被佔住(不可替換)，不只是岩漿與傷害方塊；
	 * {@code missing_tool} 是擋路的方塊要有身上沒有的工具才挖得動。
	 */
	public static final String REJECTED_MOVES_MEANING = "(how often the search turned a candidate step down, by reason; counts tries, "
		+ "not blocks; missing_tool means a block in the way needs a tool you do not carry; danger also counts spots already "
		+ "filled where a block would be placed)";

	/**
	 * 算不出路時附上搜尋擋下了哪些移動、各幾次(沒有就不附)。只列次數、不說是哪一種害的：被擋下的方向不一定在唯一的路上，
	 * 遠處無關的一團龍息也會擋到搜尋試的方向。龍息會自己散掉，附上多久，由走路的一方決定要不要等一下再算。
	 */
	static String rejectedNote(SearchResult.SearchStats st) {
		Kv kv = Kv.of();
		if (st.rejectedProtected() > 0) kv.put("protected", st.rejectedProtected());
		if (st.rejectedMissingTool() > 0) kv.put("missing_tool", st.rejectedMissingTool());
		if (st.rejectedNoScaffold() > 0) kv.put("no_scaffold", st.rejectedNoScaffold());
		if (st.rejectedMissingMaterial() > 0) kv.put("missing_material", st.rejectedMissingMaterial());
		if (st.rejectedDanger() > 0) kv.put("danger", st.rejectedDanger());
		if (st.rejectedBreath() > 0) kv.put("dragon_breath", st.rejectedBreath());
		if (st.rejectedFallLimit() > 0) kv.put("fall_limit", st.rejectedFallLimit());
		if (st.rejectedUnloaded() > 0) kv.put("unloaded", st.rejectedUnloaded());
		String counts = kv.toString();
		if (counts.isEmpty()) return "";
		String note = "; rejected_moves " + REJECTED_MOVES_MEANING + " " + counts;
		return st.rejectedBreath() > 0 ? note + " (dragon breath fades within " + BREATH_CLOUD_SECONDS + "s: wait somewhere safe and retry)" : note;
	}

	/** 分段循環停下時的說明：部分路徑回到選過的停點、沒有更接近；附上這次搜尋展開了多少與擋下的移動。 */
	public static String partialLoopDetail(SearchResult.SearchStats st) {
		return "partial_segment_loop: the partial routes came back to a stop already tried without getting closer (search budget "
			+ st.expandedNodes() + "/" + st.budget() + ")" + rejectedNote(st);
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
