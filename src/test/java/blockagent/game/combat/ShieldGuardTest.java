package blockagent.game.combat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 火球加速飛行估算與閃箭延遲的純邏輯單元測試。 */
class ShieldGuardTest {
	@Test
	void fireballTravelTicksMatchesAcceleratingPhysics() {
		// 初速 0.1、每 tick 加速度 0.1、空氣阻力 0.95：5.6 格約需 10–11 tick，不會被誤判成 14 tick 外飛不到
		int t = ShieldGuard.fireballTravelTicks(5.6, 0.1, ShieldGuard.FIREBALL_ACCEL, ShieldGuard.FIREBALL_INERTIA, 14);
		assertTrue(t >= 9 && t <= 12, "5.6 格加速小火球應約 10–11 tick 抵達，實得 " + t);
		// 已加速到 0.5 格/tick，3.5 格約 5 tick 抵達
		int tMid = ShieldGuard.fireballTravelTicks(3.5, 0.5, ShieldGuard.FIREBALL_ACCEL, ShieldGuard.FIREBALL_INERTIA, 14);
		assertTrue(tMid >= 4 && tMid <= 6, "中段 3.5 格應約 5 tick 抵達，實得 " + tMid);
		assertEquals(-1, ShieldGuard.fireballTravelTicks(30.0, 0.1, ShieldGuard.FIREBALL_ACCEL, ShieldGuard.FIREBALL_INERTIA, 14));
	}

	@Test
	void footworkDodgeLagPenalizesShieldingStandstill() {
		assertEquals(0, Footwork.dodgeLag(true, false));
		assertEquals(2, Footwork.dodgeLag(false, false));
		assertEquals(3, Footwork.dodgeLag(false, true));
		assertEquals(3, Footwork.dodgeLag(true, true));
	}
}
