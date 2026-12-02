package blockagent.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 卡住偵測統一規則與三類門檻(docs/ARCHITECTURE.md §5)。 */
class StuckPolicyTest {
	@Test
	void threeCategoryThresholds() {
		assertEquals(60, StuckPolicy.Category.COMBAT.ticks());
		assertEquals(200, StuckPolicy.Category.WALK.ticks());
		assertEquals(400, StuckPolicy.Category.WORK.ticks());

		assertFalse(StuckPolicy.isStalled(StuckPolicy.Category.COMBAT, 59));
		assertTrue(StuckPolicy.isStalled(StuckPolicy.Category.COMBAT, 60));
		assertFalse(StuckPolicy.isStalled(StuckPolicy.Category.WALK, 199));
		assertTrue(StuckPolicy.isStalled(StuckPolicy.Category.WALK, 200));
		assertFalse(StuckPolicy.isStalled(StuckPolicy.Category.WORK, 399));
		assertTrue(StuckPolicy.isStalled(StuckPolicy.Category.WORK, 400));
	}

	@Test
	void unstuckTriggerRespectsCategoryAndBreaking() {
		// 走路類未破塊：200 tick 觸發
		assertNull(StuckPolicy.unstuckTriggerReason(199, 200, 0.1, StuckPolicy.Category.WALK, false));
		assertEquals("stuck_10s", StuckPolicy.unstuckTriggerReason(200, 200, 0.1, StuckPolicy.Category.WALK, false));
		// 位移超過 0.5 格不算卡住
		assertNull(StuckPolicy.unstuckTriggerReason(200, 200, 0.5, StuckPolicy.Category.WALK, false));
		// 施工／挖掘類即使沒在破塊，也用 400 tick 門檻
		assertNull(StuckPolicy.unstuckTriggerReason(200, 200, 0.1, StuckPolicy.Category.WORK, false));
		assertEquals("stuck_work_20s", StuckPolicy.unstuckTriggerReason(400, 200, 0.1, StuckPolicy.Category.WORK, false));
		// 走路類正在破塊時提升至 400 tick
		assertNull(StuckPolicy.unstuckTriggerReason(399, 200, 0.1, StuckPolicy.Category.WALK, true));
		assertEquals("stuck_breaking_20s", StuckPolicy.unstuckTriggerReason(400, 200, 0.1, StuckPolicy.Category.WALK, true));
		// 歷史樣本數不足時不觸發
		assertNull(StuckPolicy.unstuckTriggerReason(200, 199, 0.0, StuckPolicy.Category.WALK, false));
	}

	@Test
	void cancelsAfterThreeCumulativeAttempts() {
		assertFalse(StuckPolicy.isExhausted(0));
		assertFalse(StuckPolicy.isExhausted(2));
		assertTrue(StuckPolicy.isExhausted(3));
		assertTrue(StuckPolicy.shouldCancelAfterUnstuck("still_stuck", 3));
		assertTrue(StuckPolicy.shouldCancelAfterUnstuck("done", 3));
		assertFalse(StuckPolicy.shouldCancelAfterUnstuck("still_stuck", 2));
		assertFalse(StuckPolicy.shouldCancelAfterUnstuck("task_replaced", 3));
		assertFalse(StuckPolicy.shouldCancelAfterUnstuck("task_cancelled", 3));
		assertFalse(StuckPolicy.shouldCancelAfterUnstuck("turned_off", 3));
	}

	@Test
	void escapeWindowTimeout() {
		assertFalse(StuckPolicy.unstuckEscapeTimedOut(60, -1));
		assertFalse(StuckPolicy.unstuckEscapeTimedOut(70, 10));
		assertTrue(StuckPolicy.unstuckEscapeTimedOut(71, 10));
	}
}
