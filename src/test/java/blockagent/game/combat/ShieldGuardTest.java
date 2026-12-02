package blockagent.game.combat;

import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 盾牌多方向取捨、火球加速飛行估算與舉盾／閃箭切換防抖的純邏輯單元測試。 */
class ShieldGuardTest {
	private static Vec3 deg(double degrees) {
		double rad = Math.toRadians(degrees);
		return new Vec3(Math.cos(rad), 0, Math.sin(rad));
	}

	@Test
	void chooseFacingCoversAllWithinSafeArc() {
		// 兩隻骷髏夾角 100 度(≤ 120 度安全角)：應取中線同時擋下
		var choice = ShieldGuard.chooseFacing(List.of(
			ShieldGuard.GuardThreat.of(deg(0), 4, ShieldGuard.SEVERITY_ARROW),
			ShieldGuard.GuardThreat.of(deg(100), 5, ShieldGuard.SEVERITY_ARROW)
		));
		assertNotNull(choice);
		assertTrue(choice.coversAll());
		assertEquals(1.0, choice.dir().dot(deg(50)), 1e-3);
	}

	@Test
	void chooseFacingHandlesAsymmetricFireballAndArrowPair() {
		// 火球(安全半角 30 度)在 0 度，箭(安全半角 60 度)在 80 度：中線 40 度會超過火球 30 度上限，
		// 應偏向火球(約 25–30 度)同時安全涵蓋兩者
		var choice = ShieldGuard.chooseFacing(List.of(
			ShieldGuard.GuardThreat.of(deg(0), 3, ShieldGuard.SEVERITY_FIREBALL),
			ShieldGuard.GuardThreat.of(deg(80), 4, ShieldGuard.SEVERITY_ARROW)
		));
		assertNotNull(choice);
		assertTrue(choice.coversAll(), "不對稱安全角 30+60=90 度應能涵蓋 80 度夾角");
		assertTrue(choice.dir().dot(deg(0)) >= ShieldGuard.FIREBALL_BLOCK_COS - 1e-4, "火球必須落在 30 度內");
		assertTrue(choice.dir().dot(deg(80)) >= ShieldGuard.DEFAULT_BLOCK_COS - 1e-4, "箭必須落在 60 度內");
	}

	@Test
	void chooseFacingPrioritizesImminentFireballOverOppositeMelee() {
		// 火球在 0 度(eta=2)、殭屍在 170 度(eta=3)：無法同時擋下，應優先面向火球而非轉背吃火球
		var choice = ShieldGuard.chooseFacing(List.of(
			ShieldGuard.GuardThreat.of(deg(0), 2, ShieldGuard.SEVERITY_FIREBALL),
			ShieldGuard.GuardThreat.of(deg(170), 3, ShieldGuard.SEVERITY_MELEE)
		));
		assertNotNull(choice);
		assertFalse(choice.coversAll());
		assertTrue(choice.dir().dot(deg(0)) >= ShieldGuard.FIREBALL_BLOCK_COS, "兩邊擋不住時應優先對準迫近火球");
	}

	@Test
	void chooseFacingCoversBestSubsetWhenThreeSidesSurround() {
		// 火球(0 度, eta=3) + 骷髏(40 度, eta=8) + 殭屍(175 度, eta=4)：
		// 應涵蓋 {火球, 骷髏} 子集，而不是只擋殭屍
		var choice = ShieldGuard.chooseFacing(List.of(
			ShieldGuard.GuardThreat.of(deg(0), 3, ShieldGuard.SEVERITY_FIREBALL),
			ShieldGuard.GuardThreat.of(deg(40), 8, ShieldGuard.SEVERITY_ARROW),
			ShieldGuard.GuardThreat.of(deg(175), 4, ShieldGuard.SEVERITY_MELEE)
		));
		assertNotNull(choice);
		assertFalse(choice.coversAll());
		assertTrue(choice.dir().dot(deg(0)) >= ShieldGuard.FIREBALL_BLOCK_COS);
		assertTrue(choice.dir().dot(deg(40)) >= ShieldGuard.DEFAULT_BLOCK_COS);
	}

	@Test
	void chooseFacingBlocksImminentMeleeBeforeDistantDrawingSkeleton() {
		// 殭屍 1 tick 後打到(170 度)，骷髏還要 10 tick 才放箭(0 度)：先擋馬上打到的殭屍，再轉身擋箭
		var choice = ShieldGuard.chooseFacing(List.of(
			ShieldGuard.GuardThreat.of(deg(0), 10, ShieldGuard.SEVERITY_ARROW),
			ShieldGuard.GuardThreat.of(deg(170), 1, ShieldGuard.SEVERITY_MELEE)
		));
		assertNotNull(choice);
		assertFalse(choice.coversAll());
		assertTrue(choice.dir().dot(deg(170)) >= ShieldGuard.DEFAULT_BLOCK_COS);
	}

	@Test
	void bisectorRejectsWideAnglesThatRiskCornerGraze() {
		assertNotNull(ShieldGuard.bisector(List.of(deg(0), deg(110))));
		// 150 度時中線離兩邊各 75 度，擦邊容易超過原版 90 度
		assertNull(ShieldGuard.bisector(List.of(deg(0), deg(150))));
	}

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
	void combatDoesNotDropRaisedShieldDuringImminentShotOrMinHold() {
		// 尚未舉盾、閃得開箭 → 允許側移閃箭
		assertTrue(Combat.shouldDodgeInsteadOfShield(true, true, false, true, true, true, false, false, true, 100, 12));
		// 已舉盾且攻擊迫近(arrowImminent) → 不放盾，避免重置 5 tick 預熱
		assertFalse(Combat.shouldDodgeInsteadOfShield(true, true, false, true, true, true, false, true, true, 20, 12));
		// 已舉盾但剛舉起未滿 SHIELD_MIN_HOLD → 不放盾防抖
		assertFalse(Combat.shouldDodgeInsteadOfShield(true, true, false, true, true, true, false, true, false, 4, 12));
		// 已舉盾、僅靠 holdUntil 撐著(!threatNow)但 shotClear=false → 不因短暫空檔放盾
		assertFalse(Combat.shouldDodgeInsteadOfShield(true, true, false, false, true, false, false, true, false, 20, 12));
		// 已舉盾、已滿 minHold、非迫近且明確閃得開 → 可以放盾側移
		assertTrue(Combat.shouldDodgeInsteadOfShield(true, true, false, true, true, true, false, true, false, 20, 12));
		// 火球等不可閃威脅(dodgeable=false) → 永遠不放盾閃避
		assertFalse(Combat.shouldDodgeInsteadOfShield(true, false, false, true, true, true, false, false, false, 20, 12));
	}

	@Test
	void footworkDodgeLagPenalizesShieldingStandstill() {
		assertEquals(0, Footwork.dodgeLag(true, false));
		assertEquals(2, Footwork.dodgeLag(false, false));
		assertEquals(3, Footwork.dodgeLag(false, true));
		assertEquals(3, Footwork.dodgeLag(true, true));
	}
}
