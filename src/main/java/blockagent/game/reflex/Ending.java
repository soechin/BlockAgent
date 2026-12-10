package blockagent.game.reflex;

import blockagent.core.result.ErrorCode;

/**
 * 反射結束時的交代：做了什麼({@code action})、要附在事件後面的說明({@code note})、被暫停的任務怎麼辦，
 * 是不是從怪身邊逃開的({@code fled}，要記住那群怪的位置)，以及要不要順手停下導航。
 */
record Ending(String action, String note, Fate fate, ErrorCode code, String reason, String hint, boolean fled, boolean stopNav) {
	enum Fate {
		/** 任務接著做。 */
		RESUME,
		/** 任務取消，原因是 {@code reason}(填進「interrupted by the … reflex」)。 */
		CANCEL,
		/** 任務以 {@code code}、{@code reason}、{@code hint} 失敗，不先恢復。 */
		FAIL,
		/** 先恢復任務再以 {@code code}、{@code reason} 失敗。 */
		FAIL_RESUMED
	}

	static Ending resume(String action) {
		return new Ending(action, "", Fate.RESUME, null, null, null, false, true);
	}

	Ending note(String text) {
		return new Ending(action, note + text, fate, code, reason, hint, fled, stopNav);
	}

	Ending cancel(String why) {
		return new Ending(action, note, Fate.CANCEL, null, why, null, fled, stopNav);
	}

	Ending fail(ErrorCode failCode, String why, String next) {
		return new Ending(action, note, Fate.FAIL, failCode, why, next, fled, stopNav);
	}

	Ending failResumed(ErrorCode failCode, String why) {
		return new Ending(action, note, Fate.FAIL_RESUMED, failCode, why, null, fled, stopNav);
	}

	Ending fled(boolean ran) {
		return new Ending(action, note, fate, code, reason, hint, ran, stopNav);
	}

	/** 結束時不停導航(自衛由戰鬥自己收尾；進食沒有用到導航)。 */
	Ending keepNav() {
		return new Ending(action, note, fate, code, reason, hint, fled, false);
	}
}
