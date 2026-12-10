package blockagent.game.step;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 畫面與伺服器對齊的判定(純邏輯)。 */
class MenuSettleTest {
	@Test
	void settlesAfterConsecutiveQuietTicksWithEmptyCursor() {
		MenuSettle.Progress t1 = MenuSettle.advance(10, 10, true, 0);
		assertEquals(10, t1.lastStateId());
		assertEquals(1, t1.quietTicks());
		assertFalse(t1.settled());

		MenuSettle.Progress t2 = MenuSettle.advance(t1.lastStateId(), 10, true, t1.quietTicks());
		assertEquals(10, t2.lastStateId());
		assertEquals(2, t2.quietTicks());
		assertTrue(t2.settled());
	}

	@Test
	void waitsThroughIntermediateStateIdAndCarriedSnapshot() {
		// 模擬放木板觸發中繼配方：先收到游標非空的中途內容(狀態編號 10 -> 12)，再收到歸還後的內容(12 -> 13)
		MenuSettle.Progress mid = MenuSettle.advance(10, 12, false, 1);
		assertEquals(12, mid.lastStateId());
		assertEquals(0, mid.quietTicks());
		assertFalse(mid.settled());

		// 即使狀態編號沒變，只要游標還沒清空也不能視為穩定
		MenuSettle.Progress stillCarried = MenuSettle.advance(mid.lastStateId(), 12, false, mid.quietTicks());
		assertEquals(0, stillCarried.quietTicks());
		assertFalse(stillCarried.settled());

		// 最後的內容抵達：游標清空但狀態編號剛變，先把安靜的 tick 數歸零
		MenuSettle.Progress finalPacket = MenuSettle.advance(stillCarried.lastStateId(), 13, true, stillCarried.quietTicks());
		assertEquals(13, finalPacket.lastStateId());
		assertEquals(0, finalPacket.quietTicks());
		assertFalse(finalPacket.settled());

		// 接著連續兩個安靜的 tick 才算對齊
		MenuSettle.Progress q1 = MenuSettle.advance(finalPacket.lastStateId(), 13, true, finalPacket.quietTicks());
		assertFalse(q1.settled());
		MenuSettle.Progress q2 = MenuSettle.advance(q1.lastStateId(), 13, true, q1.quietTicks());
		assertTrue(q2.settled());
	}
}
