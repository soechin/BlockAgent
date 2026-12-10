package blockagent.core.reflex;

import blockagent.core.Event;

/** 反射結束時的純邏輯判斷：被暫停的任務怎麼辦、結束事件用什麼等級送。 */
public final class ReflexPolicy {
	private ReflexPolicy() {
	}

	public enum RetreatOutcome {
		/** 回血了：接著做原本的任務。 */
		RESUME,
		/** 同一個任務第二次撤退：這裡太危險，取消任務交給 AI。 */
		CANCEL_REPEAT,
		/** 回不了血(沒食物、一直被追)：取消任務交給 AI。 */
		CANCEL_CANNOT_HEAL
	}

	/**
	 * 撤退結束後原本的任務怎麼辦。
	 *
	 * @param how              撤退的結束原因(recovered、cannot_heal、gave_up_after_60s、turned_off、preempted_by_…)
	 * @param retreatsThisTask 這個任務(包含這次)撤退了幾次
	 */
	public static RetreatOutcome retreatOutcome(String how, int retreatsThisTask) {
		if ("cannot_heal".equals(how) || how.startsWith("gave_up")) return RetreatOutcome.CANCEL_CANNOT_HEAL;
		if (retreatsThisTask >= 2 && "recovered".equals(how)) return RetreatOutcome.CANCEL_REPEAT;
		return RetreatOutcome.RESUME;
	}

	/**
	 * 反射結束時 {@code reflex} 事件的等級(docs/SPEC.md §5)。保命與撤退一律立刻送；其他反射結束時沒有任務接著做，
	 * 等於把控制權交回 AI：AI 在反射期間被 {@code BUSY} 擋下、正等這則事件才能動，合併等 15 秒會原地發呆，
	 * 怪又靠近就再觸發反射，所以也立刻送。有任務接著做時 AI 不必動手，照常合併。
	 *
	 * @param survivalOrRetreat 保命或撤退類反射
	 * @param taskContinues     反射結束後有任務繼續執行
	 */
	public static Event.Level reflexEndLevel(boolean survivalOrRetreat, boolean taskContinues) {
		return survivalOrRetreat || !taskContinues ? Event.Level.URGENT : Event.Level.BATCH;
	}
}
