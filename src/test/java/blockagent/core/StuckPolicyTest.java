package blockagent.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 卡住偵測統一規則、軌跡繞圈/折返辨識與三類門檻(docs/SPEC.md §8)。 */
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
		var still = new StuckPolicy.MotionSummary(200, 0.1, 0.1);
		var straight = new StuckPolicy.MotionSummary(200, 30.0, 30.0);
		var shortHist = new StuckPolicy.MotionSummary(199, 0.0, 0.0);

		// 走路類未破塊：200 tick 觸發
		assertNull(StuckPolicy.unstuckTriggerReason(199, still, null, StuckPolicy.Category.WALK, false));
		assertEquals("stuck_10s", StuckPolicy.unstuckTriggerReason(200, still, null, StuckPolicy.Category.WALK, false));
		// 直線正常趕路不算卡住
		assertNull(StuckPolicy.unstuckTriggerReason(200, straight, null, StuckPolicy.Category.WALK, false));
		// 施工/挖掘類即使沒在破塊，也用 400 tick 門檻
		assertNull(StuckPolicy.unstuckTriggerReason(200, still, null, StuckPolicy.Category.WORK, false));
		assertEquals("stuck_work_20s", StuckPolicy.unstuckTriggerReason(400, still, null, StuckPolicy.Category.WORK, false));
		// 走路類正在破塊時提升至 400 tick
		assertNull(StuckPolicy.unstuckTriggerReason(399, still, null, StuckPolicy.Category.WALK, true));
		assertEquals("stuck_breaking_20s", StuckPolicy.unstuckTriggerReason(400, still, null, StuckPolicy.Category.WALK, true));
		// 歷史樣本數不足時不觸發
		assertNull(StuckPolicy.unstuckTriggerReason(200, shortHist, null, StuckPolicy.Category.WALK, false));
	}

	@Test
	void confinementAndLoopingUseStrictThresholds() {
		double span = StuckPolicy.CONFINED_SPAN;
		assertTrue(StuckPolicy.isConfinedOrLooping(Math.nextDown(span), span));
		assertFalse(StuckPolicy.isConfinedOrLooping(span, span));
		// 路長取二的冪，乘除後比例能精確回到門檻，且跨度超過侷限範圍。
		double path = 16;
		double boundary = path * StuckPolicy.LOOP_SPAN_RATIO;
		assertTrue(StuckPolicy.isConfinedOrLooping(Math.nextDown(boundary), path));
		assertFalse(StuckPolicy.isConfinedOrLooping(boundary, path));
	}

	@Test
	void detectsOscillationAndPacingBackAndForth() {
		// 在 1.6 格區間內反覆來回走動(即使 10 秒前後端點相距 1.6 格 >= 0.5，仍須觸發脫困)
		var smallOsc = new StuckPolicy.PositionHistory();
		for (int i = 0; i < 200; i++) {
			int phase = i % 32;
			double x = phase < 16 ? phase * 0.1 : (32 - phase) * 0.1;
			smallOsc.add(x, 64, 0);
		}
		assertEquals("stuck_10s", StuckPolicy.unstuckTriggerReason(200, smallOsc, StuckPolicy.Category.WALK, false));

		// 在 6 格長的走廊來回踱步(單點距離可達 6 格，但活動直徑/路徑長極小，須觸發脫困)
		var pacing = new StuckPolicy.PositionHistory();
		for (int i = 0; i < 200; i++) {
			int phase = i % 60;
			double x = phase < 30 ? phase * 0.2 : (60 - phase) * 0.2;
			pacing.add(x, 64, 0);
		}
		assertEquals("stuck_10s", StuckPolicy.unstuckTriggerReason(200, pacing, StuckPolicy.Category.WALK, false));
	}

	@Test
	void detectsSmallAndLargeCirclingWithoutProgress() {
		// 直徑 6 格圓圈(10 秒約繞 2 圈，即使端點落在圓的對側距離 6 格，仍須在 10 秒觸發)
		var smallCircle = new StuckPolicy.PositionHistory();
		double r1 = 3.0;
		for (int i = 0; i < 200; i++) {
			double angle = 2.0 * Math.PI * i / 90.0;
			smallCircle.add(r1 * Math.cos(angle), 64, r1 * Math.sin(angle));
		}
		assertEquals("stuck_10s", StuckPolicy.unstuckTriggerReason(200, smallCircle, StuckPolicy.Category.WALK, false));

		// 直徑 24 格大圓圈(10 秒走不到 1 圈，20 秒無進展繞滿 1 圈後由 20 秒視窗抓出)
		var bigCircle = new StuckPolicy.PositionHistory();
		double r2 = 12.0;
		for (int i = 0; i < 400; i++) {
			double angle = 2.0 * Math.PI * i / 350.0;
			bigCircle.add(r2 * Math.cos(angle), 64, r2 * Math.sin(angle));
		}
		assertNull(StuckPolicy.unstuckTriggerReason(200, bigCircle, StuckPolicy.Category.WALK, false));
		assertEquals("stuck_10s", StuckPolicy.unstuckTriggerReason(400, bigCircle, StuckPolicy.Category.WALK, false));
	}

	@Test
	void detectsSkewedBurstInsideConfinedSpan() {
		// 站著不動 199 tick 後突然挪動 1.4 格：活動直徑仍為 1.4 < CONFINED_SPAN，不可因質心偏移被高估
		var skewed = new StuckPolicy.PositionHistory();
		for (int i = 0; i < 199; i++) skewed.add(0, 64, 0);
		skewed.add(1.4, 64, 0);
		assertEquals(1.4, skewed.summarize(200).span(), 1e-6);
		assertEquals("stuck_10s", StuckPolicy.unstuckTriggerReason(200, skewed, StuckPolicy.Category.WALK, false));
	}

	@Test
	void allowsGenuineDetoursAndClimbing() {
		// 直線趕路(每 tick 0.2 格 = 40 格)
		var straight = new StuckPolicy.PositionHistory();
		for (int i = 0; i < 200; i++) straight.add(i * 0.2, 64, 0);
		assertNull(StuckPolicy.unstuckTriggerReason(200, straight, StuckPolicy.Category.WALK, false));

		// 90 度繞山繞路
		var turn90 = new StuckPolicy.PositionHistory();
		for (int i = 0; i < 100; i++) turn90.add(i * 0.2, 64, 0);
		for (int i = 0; i < 100; i++) turn90.add(20.0, 64, i * 0.2);
		assertNull(StuckPolicy.unstuckTriggerReason(200, turn90, StuckPolicy.Category.WALK, false));

		// 單次 180 度折彎繞過半島(span/path = 0.50 >= LOOP_SPAN_RATIO)
		var uTurn = new StuckPolicy.PositionHistory();
		for (int i = 0; i < 100; i++) uTurn.add(i * 0.2, 64, 0);
		for (int i = 0; i < 100; i++) uTurn.add(20.0 - i * 0.2, 64, 2.0);
		assertNull(StuckPolicy.unstuckTriggerReason(200, uTurn, StuckPolicy.Category.WALK, false));

		// 2x2 螺旋梯向上爬 15 格
		var spiral = new StuckPolicy.PositionHistory();
		for (int i = 0; i < 200; i++) {
			double angle = i * 0.15;
			spiral.add(Math.cos(angle), 64 + i * 0.08, Math.sin(angle));
		}
		assertNull(StuckPolicy.unstuckTriggerReason(200, spiral, StuckPolicy.Category.WALK, false));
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
