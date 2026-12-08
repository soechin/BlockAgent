package blockagent.core.combat;


import blockagent.core.world.Hazards;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 終界龍戰的純邏輯(docs/SPEC.md S4.2o，T22(a))。 */
class DragonPolicyTest {
	private static DragonPolicy.Box box(double cx, double y, double cz, double w, double h) {
		return new DragonPolicy.Box(cx - w / 2, y, cz - w / 2, cx + w / 2, y + h, cz + w / 2);
	}

	/** 停在噴泉上(0,64,0)、頭朝 +x 的龍：頭 1×1、脖子 3×3、翅膀 4×2。 */
	private static DragonPolicy.Parts perched() {
		return new DragonPolicy.Parts(box(6.5, 65, 0, 1, 1), box(4.5, 64.5, 0, 3, 3), box(0, 66, 4.5, 4, 2), box(0, 66, -4.5, 4, 2));
	}

	@Test
	void stances() {
		assertEquals(DragonPolicy.Stance.PERCHED, DragonPolicy.stance(DragonPolicy.SITTING_SCANNING));
		assertEquals(DragonPolicy.Stance.PERCHED, DragonPolicy.stance(DragonPolicy.SITTING_ATTACKING));
		assertEquals(DragonPolicy.Stance.PERCHED, DragonPolicy.stance(DragonPolicy.SITTING_FLAMING));
		assertEquals(DragonPolicy.Stance.FLYING, DragonPolicy.stance(DragonPolicy.HOLDING_PATTERN));
		assertEquals(DragonPolicy.Stance.FLYING, DragonPolicy.stance(DragonPolicy.LANDING));
		assertEquals(DragonPolicy.Stance.DYING, DragonPolicy.stance(DragonPolicy.DYING));
		assertEquals("sitting_scanning", DragonPolicy.phaseName(6));
		assertTrue(DragonPolicy.flameSoon(DragonPolicy.SITTING_ATTACKING));
		assertFalse(DragonPolicy.flameSoon(DragonPolicy.SITTING_SCANNING));
	}

	@Test
	void charging() {
		assertTrue(DragonPolicy.charging(DragonPolicy.CHARGING_PLAYER, 80, false));
		assertTrue(DragonPolicy.charging(DragonPolicy.STRAFE_PLAYER, 20, true));
		assertFalse(DragonPolicy.charging(DragonPolicy.STRAFE_PLAYER, 30, true), "還遠");
		assertFalse(DragonPolicy.charging(DragonPolicy.STRAFE_PLAYER, 20, false), "沒朝自己飛");
		assertFalse(DragonPolicy.charging(DragonPolicy.HOLDING_PATTERN, 5, true));
	}

	@Test
	void meleeSpotGeometry() {
		var d = perched();
		// 頭前方 2.5 格、地面 y=64：眼睛 65.62 到頭(65–66)水平 2 格，打得到，又在咬人範圍外
		assertTrue(DragonPolicy.canHit(9.5, 64, 0, d));
		assertFalse(DragonPolicy.touches(9.5, 64, 0, d, true));
		assertTrue(DragonPolicy.meleeSpot(9.5, 64, 0, d, List.of()));
		// 貼著頭：咬得到
		assertTrue(DragonPolicy.touches(7.5, 64, 0, d, false));
		// 太遠打不到
		assertFalse(DragonPolicy.canHit(13, 64, 0, d));
		// 翅膀旁邊：翅膀範圍水平擴 4、往下移 2，站在地上也碰得到；龍停著時推不動玩家，不算
		assertTrue(DragonPolicy.touches(0, 64, 9, d, true));
		assertFalse(DragonPolicy.touches(0, 64, 12, d, true));
		assertFalse(DragonPolicy.touches(0, 64, 9, d, false));
		// 停著吼叫時預測的噴火圓蓋住頭前方，脖子側面還是打得到：(3,64,4) 離預測中心 (9,0) 7.21，離雲邊 2.21 ≥ 1.5(挑落腳點)
		double[] c = DragonPolicy.flameCenter(6.5, 0, 0, 0);
		var flame = List.of(new DragonPolicy.Cloud(c[0], Double.NaN, c[1], DragonPolicy.FLAME_RADIUS));
		assertTrue(DragonPolicy.meleeSpot(3, 64, 4, d, flame));
		// (4.5,64,3.5) 離雲邊只有 0.70：以前多算 0.5 格就站，現在照 ARCHITECTURE §4.2 要 1.5 格才站(R44)
		assertFalse(DragonPolicy.meleeSpot(4.5, 64, 3.5, d, flame));
	}

	@Test
	void predictedFlame() {
		var d = perched();
		double[] c = DragonPolicy.flameCenter(6.5, 0, 0, 0);
		assertEquals(9.0, c[0], 1e-9);
		assertEquals(0.0, c[1], 1e-9);
		var flame = new DragonPolicy.Cloud(c[0], Double.NaN, c[1], DragonPolicy.FLAME_RADIUS);
		// 頭正前方的格子在預測噴火裡，不站
		assertFalse(DragonPolicy.meleeSpot(9.5, 64, 0, d, List.of(flame)));
		// (5,64,4.8) 離 (9,0) 約 6.25：離雲邊 1.25，算離開(≥ 1)但不能當落腳點(< 1.5)
		assertTrue(Hazards.breathClear(5, 64, 4.8, List.of(flame)));
		assertFalse(Hazards.breathFoothold(5, 64, 4.8, List.of(flame)));
		// 頭在身體正上方(水平方向是 0)：中心就在頭底下
		double[] same = DragonPolicy.flameCenter(1, 2, 1, 2);
		assertEquals(1, same[0], 1e-9);
		assertEquals(2, same[1], 1e-9);
	}

	@Test
	void breathCloud() {
		// 碰不碰到雲、離雲邊多遠在 HazardsTest；這裡只測直走會不會穿過雲：
		// 從雲的一邊走到另一邊會；平行走過、離雲邊超過 1 格不會；終點在雲外但線段擦過也算
		var cloud = new DragonPolicy.Cloud(0, 64, 0, 3);
		assertTrue(DragonPolicy.crossesCloud(-10, 0, 10, 0, cloud, 0));
		assertFalse(DragonPolicy.crossesCloud(-10, 4.5, 10, 4.5, cloud, Hazards.BREATH_CLEAR));
		assertTrue(DragonPolicy.crossesCloud(-10, 3.5, 10, 3.5, cloud, Hazards.BREATH_CLEAR));
		assertFalse(DragonPolicy.crossesCloud(-10, 0, -6, 0, cloud, Hazards.BREATH_CLEAR), "還沒走到雲");
	}

	@Test
	void cage() {
		// 柱頂 (0,80,0)，水晶在 (0,81,0)：外殼是水平差 2、y=81..84，頂蓋 y=84
		Set<Long> bars = new HashSet<>();
		for (int dx = -2; dx <= 2; dx++) {
			for (int dz = -2; dz <= 2; dz++) {
				for (int dy = 0; dy <= 3; dy++) {
					if (Math.abs(dx) == 2 || Math.abs(dz) == 2 || dy == 3) bars.add(key(dx, 81 + dy, dz));
				}
			}
		}
		assertTrue(DragonPolicy.caged(0, 81, 0, (x, y, z) -> bars.contains(key(x, y, z))));
		// 拆掉朝 +x 那一面還是算被圍住(其他面還在)，全拆才不算
		assertTrue(DragonPolicy.caged(0, 81, 0, (x, y, z) -> x != 2 && bars.contains(key(x, y, z))));
		assertFalse(DragonPolicy.caged(0, 81, 0, (x, y, z) -> false));
		// 旁邊 3 格外的鐵柵欄不算
		assertFalse(DragonPolicy.caged(0, 81, 0, (x, y, z) -> x == 3));
	}

	private static long key(int x, int y, int z) {
		return ((long) x & 0xFFFF) << 32 | ((long) y & 0xFFFF) << 16 | (z & 0xFFFF);
	}

	@Test
	void voidAndRing() {
		assertEquals(0, Hazards.voidPenalty(24), 1e-9);
		assertEquals(1, Hazards.voidPenalty(0), 1e-9);
		assertTrue(Hazards.voidPenalty(4) > Hazards.voidPenalty(12), "越近扣越多");
		// 5×5 的格子，只有 x=0 那一排是虛空：距離就是 x
		boolean[] voids = new boolean[25];
		for (int z = 0; z < 5; z++) voids[z] = true;
		double[] d = Hazards.voidDistances(voids, 5, 5);
		assertEquals(0, d[2], 1e-9);
		assertEquals(3, d[3 * 5 + 2], 1e-9);
		assertEquals(Hazards.VOID_MARGIN, Hazards.voidDistances(new boolean[4], 2, 2)[3], 1e-9, "沒有虛空");
		assertEquals(3, DragonPolicy.outsideWaitRing(5), 1e-9);
		assertEquals(0, DragonPolicy.outsideWaitRing(14), 1e-9);
		assertEquals(5, DragonPolicy.outsideWaitRing(25), 1e-9);
	}

	@Test
	void offLine() {
		assertEquals(3, DragonPolicy.offLine(0, 3, -10, 0, 1, 0), 1e-9);
		assertEquals(0, DragonPolicy.offLine(5, 0, -10, 0, 1, 0), 1e-9);
	}

	@Test
	void dragonStepPrefersSafeGroundAndClearanceFromAnIncomingAttack() {
		assertTrue(DragonPolicy.stepCost(false, 20, 6) < DragonPolicy.stepCost(true, 20, 0));
		assertTrue(DragonPolicy.stepCost(false, 1, 0) > DragonPolicy.stepCost(false, 20, 0));
		assertEquals(0.0, DragonPolicy.dodgeExposureCost(4, 4));
		assertTrue(DragonPolicy.dodgeExposureCost(4, 1) > DragonPolicy.dodgeExposureCost(4, 2));
	}
}
