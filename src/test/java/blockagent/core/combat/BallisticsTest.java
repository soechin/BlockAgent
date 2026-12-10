package blockagent.core.combat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 投射物彈道與瞄準(docs/SPEC.md S4.2n、S9.1b)。 */
class BallisticsTest {
	private static final Ballistics.Model[] ALL = {Ballistics.ARROW, Ballistics.CROSSBOW_ARROW, Ballistics.TRIDENT,
		Ballistics.THROWN, Ballistics.POTION, Ballistics.XP_BOTTLE};

	/** 照解出的視角飛，水平到目標距離時離目標多遠。 */
	private static double miss(Ballistics.Model m, Ballistics.Aim a, double tx, double ty, double tz, Ballistics.Vel s, Ballistics.Water w) {
		double[] c = Ballistics.crossing(m, 0, 0, 0, a.yRot(), a.xRot(), s, Math.hypot(tx, tz), ty - 100, w);
		assertNotNull(c, "照解出的視角應該飛得到");
		return Math.sqrt((c[0] - tx) * (c[0] - tx) + (c[1] - ty) * (c[1] - ty) + (c[2] - tz) * (c[2] - tz));
	}

	@Test
	void bowHitsTargetsAtVariousDistancesAndHeights() {
		double[][] cases = {{5, 0}, {12, 0}, {20, 0}, {30, 0}, {15, 5}, {15, -6}, {8, 3}, {40, -10}};
		for (double[] c : cases) {
			var a = Ballistics.aim(Ballistics.ARROW, 0, 0, 0, c[0], c[1], 0, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE);
			assertNotNull(a, "應該打得到 " + c[0] + "," + c[1]);
			assertTrue(miss(Ballistics.ARROW, a, c[0], c[1], 0, Ballistics.Vel.ZERO, Ballistics.Water.NONE) < 0.2, "落點誤差太大：" + c[0] + "," + c[1]);
			assertTrue(a.ticks() > 0 && a.ticks() < 40, "飛行時間不合理：" + a.ticks());
		}
	}

	@Test
	void everyProjectileHitsAFlatTargetFifteenBlocksAway() {
		for (var m : ALL) {
			// 藥水初速 0.5、經驗瓶 0.7，平地只丟得到 4–6 格
			double d = Math.min(15, Ballistics.maxRange(m, 0) * 0.7);
			var a = Ballistics.aim(m, 0, 0, 0, 0, 0, d, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE);
			assertNotNull(a, m + " 應該打得到");
			assertTrue(miss(m, a, 0, 0, d, Ballistics.Vel.ZERO, Ballistics.Water.NONE) < 0.2, m + " 落點誤差太大");
		}
	}

	@Test
	void aimsAboveTargetBecauseOfGravity() {
		var near = Ballistics.aim(Ballistics.ARROW, 0, 0, 0, 10, 0, 0, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE);
		var far = Ballistics.aim(Ballistics.ARROW, 0, 0, 0, 30, 0, 0, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE);
		assertTrue(near.elevation() > 0, "平地也要稍微往上");
		assertTrue(far.elevation() > near.elevation(), "越遠要抬越高");
	}

	@Test
	void potionsLaunchTwentyDegreesAboveTheLook() {
		// 原版偏移只加在垂直分量：視線水平時出手方向是 (0, sin20°, 1) 正規化
		double[] v = Ballistics.launch(Ballistics.POTION, 0, 0, Ballistics.Vel.ZERO);
		assertEquals(Math.toDegrees(Math.atan2(v[1], v[2])), Math.toDegrees(Math.atan2(Math.sin(Math.toRadians(20)), 1)), 1e-6);
		assertEquals(0.5, Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]), 1e-9);
		var potion = Ballistics.aim(Ballistics.POTION, 0, 0, 0, 0, -1.5, 3, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE);
		var ball = Ballistics.aim(Ballistics.THROWN, 0, 0, 0, 0, -1.5, 3, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE);
		assertTrue(potion.elevation() < ball.elevation(), "藥水自己會往上 20°，視線要比雪球低：" + potion.elevation() + " vs " + ball.elevation());
	}

	@Test
	void throwablesApplyGravityBeforeMoving() {
		// 雪球第一步就扣重力再走：水平丟出，第一 tick 後已經往下 0.03×0.99
		var f = new Ballistics.Flight(Ballistics.THROWN, 0, 0, 0, Ballistics.launch(Ballistics.THROWN, 0, 0, Ballistics.Vel.ZERO), Ballistics.Water.NONE);
		f.step();
		assertEquals(-0.03 * 0.99, f.y, 1e-9);
		// 箭先走再扣：第一 tick 後還在同一個高度
		var g = new Ballistics.Flight(Ballistics.ARROW, 0, 0, 0, Ballistics.launch(Ballistics.ARROW, 0, 0, Ballistics.Vel.ZERO), Ballistics.Water.NONE);
		g.step();
		assertEquals(0, g.y, 1e-9);
	}

	@Test
	void compensatesForTheShootersOwnMovement() {
		// 側移衝刺 0.28 格/tick 時往前射 20 格：不補償會偏，補償後打得到
		var run = new Ballistics.Vel(0.28, 0, 0);
		var still = Ballistics.aim(Ballistics.ARROW, 0, 0, 0, 0, 0, 20, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE);
		assertTrue(miss(Ballistics.ARROW, still, 0, 0, 20, run, Ballistics.Water.NONE) > 1, "沒補償應該打偏");
		var moving = Ballistics.aim(Ballistics.ARROW, 0, 0, 0, 0, 0, 20, run, false, Ballistics.Water.NONE);
		assertTrue(miss(Ballistics.ARROW, moving, 0, 0, 20, run, Ballistics.Water.NONE) < 0.1, "補償後落點偏差要小於 0.1 格");
		// 弩不加射手速度：補不補都一樣
		var bolt = Ballistics.aim(Ballistics.CROSSBOW_ARROW, 0, 0, 0, 0, 0, 20, run, false, Ballistics.Water.NONE);
		var boltStill = Ballistics.aim(Ballistics.CROSSBOW_ARROW, 0, 0, 0, 0, 0, 20, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE);
		assertEquals(boltStill.yRot(), bolt.yRot(), 1e-3);
	}

	@Test
	void onGroundTheShooterAddsNoVerticalVelocity() {
		assertEquals(0, Ballistics.Vel.ofShooter(0.1, 0.4, 0, true).y());
		assertEquals(0.4, Ballistics.Vel.ofShooter(0.1, 0.4, 0, false).y());
	}

	@Test
	void waterSlowsTheShotDown() {
		// 從岸上往水裡丟(z ≥ 6 是水)：丟擲物在水裡阻力 0.8，要抬更高才丟得到
		Ballistics.Water pond = (x, y, z) -> z >= 6;
		var dry = Ballistics.aim(Ballistics.THROWN, 0, 0, 0, 0, -2, 10, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE);
		var wet = Ballistics.aim(Ballistics.THROWN, 0, 0, 0, 0, -2, 10, Ballistics.Vel.ZERO, false, pond);
		assertNotNull(wet);
		assertTrue(wet.elevation() > dry.elevation(), "水裡會慢下來：" + wet.elevation() + " vs " + dry.elevation());
		assertTrue(miss(Ballistics.THROWN, wet, 0, -2, 10, Ballistics.Vel.ZERO, pond) < 0.2);
	}

	@Test
	void highArcLobsOverWalls() {
		var low = Ballistics.aim(Ballistics.THROWN, 0, 0, 0, 0, 0, 12, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE);
		var high = Ballistics.aim(Ballistics.THROWN, 0, 0, 0, 0, 0, 12, Ballistics.Vel.ZERO, true, Ballistics.Water.NONE);
		assertNotNull(high);
		assertTrue(high.elevation() > 45 && low.elevation() < 45, "高弧線仰角要比低弧線高");
		assertTrue(high.ticks() > low.ticks());
		assertTrue(miss(Ballistics.THROWN, high, 0, 0, 12, Ballistics.Vel.ZERO, Ballistics.Water.NONE) < 0.2);
	}

	@Test
	void tooFarReturnsNullAndReportsMaxRange() {
		assertNull(Ballistics.aim(Ballistics.ARROW, 0, 0, 0, 400, 0, 0, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE));
		assertNull(Ballistics.aim(Ballistics.ARROW, 0, 0, 0, 10, 200, 0, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE));
		double snowball = Ballistics.maxRange(Ballistics.THROWN, 0);
		double bow = Ballistics.maxRange(Ballistics.ARROW, 0);
		assertTrue(snowball > 20 && snowball < bow, "雪球射程要比弓短：" + snowball + " / " + bow);
		assertNull(Ballistics.aim(Ballistics.THROWN, 0, 0, 0, snowball + 5, 0, 0, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE));
		assertNotNull(Ballistics.aim(Ballistics.THROWN, 0, 0, 0, snowball - 2, 0, 0, Ballistics.Vel.ZERO, false, Ballistics.Water.NONE));
	}

	@Test
	void deflectedFireballSpeedsUpFromOneBlockPerTick() {
		assertEquals(0, Ballistics.deflectedFlightTicks(0));
		assertEquals(1, Ballistics.deflectedFlightTicks(1));
		// 前 3 tick 走 1 + 1.045 + 1.08775 = 3.13 格
		assertEquals(3, Ballistics.deflectedFlightTicks(3.1));
		assertEquals(4, Ballistics.deflectedFlightTicks(3.2));
		// 20 格外的地獄幽靈：比等速 1 格/tick 的 20 tick 快
		int ticks = Ballistics.deflectedFlightTicks(20);
		assertTrue(ticks >= 13 && ticks <= 16, "20 格應該飛 13–16 tick：" + ticks);
	}

	@Test
	void deflectLeadAimsWhereAMovingTargetWillBe() {
		double[] from = {0, 0, 0};
		// 不動的目標瞄原地
		assertArrayEquals(new double[] {20, 3, 0}, Ballistics.deflectLead(from, new double[] {20, 3, 0}, new double[] {0, 0, 0}), 1e-9);
		// 橫著飄的目標：瞄的點在前面，而且火球飛到那裡的時間剛好是目標飄到那裡的時間
		double[] aim = Ballistics.deflectLead(from, new double[] {20, 3, 0}, new double[] {0, 0, 0.3});
		assertEquals(20, aim[0], 1e-9);
		assertEquals(3, aim[1], 1e-9);
		int ticks = Ballistics.deflectedFlightTicks(Math.sqrt(aim[0] * aim[0] + aim[1] * aim[1] + aim[2] * aim[2]));
		// 地獄幽靈的碰撞箱 4×4×4：誤差在半格內就打得到
		assertEquals(0.3 * ticks, aim[2], 0.5);
		assertTrue(aim[2] > 3, "0.3 格/tick 飄十幾 tick 應該提前 3 格以上：" + aim[2]);
	}
}
