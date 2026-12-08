package blockagent.core.portal;


import blockagent.core.combat.Ballistics;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 丟珍珠穿進終界折躍門(docs/SPEC.md §4)：門的形狀、穿門判斷、出手偏差下的機率、冷卻與出口落點。 */
class GatewayShotTest {
	/** 門格放在原點；世界裡只有門的基岩，加上一片可有可無的地面(groundTop 以下是實心)。 */
	private record Ideal(double groundTop) implements GatewayShot.World {
		@Override
		public GatewayShot.Hit clip(double ax, double ay, double az, double bx, double by, double bz) {
			GatewayShot.Hit best = null;
			double bestT = Double.MAX_VALUE;
			for (int[] c : bedrockCells()) {
				double t = enter(ax, ay, az, bx, by, bz, c[0], c[1], c[2]);
				if (t >= 0 && t < bestT) {
					bestT = t;
					best = new GatewayShot.Hit(c[0], c[1], c[2], 1, ax + (bx - ax) * t, ay + (by - ay) * t, az + (bz - az) * t);
				}
			}
			if (!Double.isNaN(groundTop) && ay >= groundTop && by < groundTop) {
				double t = (ay - groundTop) / (ay - by);
				if (t < bestT) {
					double hx = ax + (bx - ax) * t, hz = az + (bz - az) * t;
					best = new GatewayShot.Hit((int) Math.floor(hx), (int) Math.floor(groundTop) - 1, (int) Math.floor(hz), 1, hx, groundTop, hz);
				}
			}
			return best;
		}

		@Override
		public boolean safeLanding(GatewayShot.Hit hit) {
			return true;
		}

		@Override
		public double floor() {
			return -64;
		}
	}

	private static List<int[]> bedrockCells() {
		List<int[]> out = new ArrayList<>();
		for (int x = -1; x <= 1; x++) for (int y = -2; y <= 2; y++) for (int z = -1; z <= 1; z++) if (GatewayShot.bedrock(x, y, z)) out.add(new int[]{x, y, z});
		return out;
	}

	/** 射線碰到方塊 (x,y,z) 的比例 t；沒碰到回 -1。 */
	private static double enter(double ax, double ay, double az, double bx, double by, double bz, int x, int y, int z) {
		double[] a = {ax, ay, az}, d = {bx - ax, by - ay, bz - az}, lo = {x, y, z}, hi = {x + 1, y + 1, z + 1};
		double t0 = 0, t1 = 1;
		for (int i = 0; i < 3; i++) {
			if (Math.abs(d[i]) < 1e-12) {
				if (a[i] < lo[i] || a[i] > hi[i]) return -1;
				continue;
			}
			double ta = (lo[i] - a[i]) / d[i], tb = (hi[i] - a[i]) / d[i];
			t0 = Math.max(t0, Math.min(ta, tb));
			t1 = Math.min(t1, Math.max(ta, tb));
			if (t0 > t1) return -1;
		}
		return t0;
	}

	private static final Ideal VOID = new Ideal(Double.NaN);

	/** 出手點：門格中心水平 d 格外、比門格中心低 below 格(負的是高)。 */
	private static GatewayShot.Plan planFrom(double d, double below) {
		return GatewayShot.plan(0.5 + d, 0.5 - below, 0.8, 0, 0, 0, VOID, Ballistics.Water.NONE);
	}

	@Test
	void bedrockMatchesVanillaGatewayShape() {
		assertEquals(12, bedrockCells().size(), "上下各 5 格十字 + 上下各 1 格頂");
		assertTrue(GatewayShot.bedrock(0, 1, 0) && GatewayShot.bedrock(1, 1, 0) && GatewayShot.bedrock(0, -1, -1));
		assertTrue(GatewayShot.bedrock(0, 2, 0) && GatewayShot.bedrock(0, -2, 0));
		assertFalse(GatewayShot.bedrock(1, 1, 1), "上下 1 格的角落是空氣");
		assertFalse(GatewayShot.bedrock(1, 0, 0), "門格那一層四周是空氣");
		assertFalse(GatewayShot.bedrock(1, 2, 0), "上下 2 格只有正中");
	}

	@Test
	void sweepCountsTheBoxEdgeNotJustTheRay() {
		// 射線離門格 0.1 格(碰撞箱半寬 0.125)：碰撞箱擦到就算
		assertTrue(GatewayShot.sweeps(3, 0.5, 1.1, -3, 0.5, 1.1, 0, 0, 0));
		assertFalse(GatewayShot.sweeps(3, 0.5, 1.2, -3, 0.5, 1.2, 0, 0, 0));
		// 位置是碰撞箱底部：底部在門格下 0.2 格時箱頂已進門格
		assertTrue(GatewayShot.sweeps(3, -0.2, 0.5, -3, -0.2, 0.5, 0, 0, 0));
		assertFalse(GatewayShot.sweeps(3, 1.0, 0.5, -3, 1.0, 0.5, 0, 0, 0));
	}

	@Test
	void flatThrowFromGatewayLevelEntersEveryTime() {
		for (double d : new double[]{3, 6, 10, 15, 20}) {
			var p = planFrom(d, 0);
			assertNotNull(p, "與門同高、" + d + " 格外應該丟得進");
			assertTrue(p.chance() > 0.99, d + " 格外進門機率 " + p.chance());
			assertTrue(p.danger() <= GatewayShot.MAX_DANGER);
			assertEquals(GatewayShot.Outcome.ENTER, GatewayShot.fly(0.5 + d, 0.5, 0.8, GatewayShot.launch(p.yRot(), -p.xRot(), 0, 0, 0), 0, 0, 0, VOID,
				Ballistics.Water.NONE));
			assertTrue(p.ticks() > 0 && p.ticks() < 40, "飛行 tick 不合理：" + p.ticks());
		}
	}

	@Test
	void reachesFromUpToFiveBelowAndThreeAbove() {
		assertNotNull(planFrom(10, 5), "低 5 格、10 格外丟得進");
		assertNotNull(planFrom(15, 5), "低 5 格、15 格外丟得進");
		assertNotNull(planFrom(6, -3), "高 3 格、6 格外丟得進");
	}

	@Test
	void refusesWhenEveryAngleRisksTheBedrock() {
		// 低 8 格：側面的縫只有 1 格高，往上斜飛進去的弧線偏一點就打到上下的基岩十字
		for (double d : new double[]{6, 10, 15, 20}) assertNull(planFrom(d, 8), "低 8 格、" + d + " 格外不該丟");
		assertNull(planFrom(0.3, 0), "正上方或正下方沒有側面可以進");
		assertNull(planFrom(30, 0), "30 格外偏差太大");
	}

	@Test
	void hittingTheCapIsDangerAndOvershootIsLostOrLanding() {
		// 從上面直直往下丟：先打到門頂的基岩
		double[] down = {0, -1.5, 0};
		assertEquals(GatewayShot.Outcome.DANGER, GatewayShot.fly(0.5, 6, 0.5, down, 0, 0, 0, VOID, Ballistics.Water.NONE));
		// 從旁邊高處往外丟：掉進虛空
		assertEquals(GatewayShot.Outcome.LOST, GatewayShot.fly(5.5, 6, 0.5, new double[]{1.5, 0, 0}, 0, 0, 0, VOID, Ballistics.Water.NONE));
		// 有地面時落在地上
		assertEquals(GatewayShot.Outcome.LAND, GatewayShot.fly(5.5, 6, 0.5, new double[]{1.5, 0, 0}, 0, 0, 0, new Ideal(-10), Ballistics.Water.NONE));
	}

	@Test
	void gatewayMustStayOpenUntilThePearlArrives() {
		assertFalse(GatewayShot.openFor(100, 5, 20, 20), "冷卻中");
		assertTrue(GatewayShot.openFor(100, 0, 20, 20));
		assertFalse(GatewayShot.openFor(2400 * 3 - 30, 0, 20, 20), "30 tick 後就到 2400 的冷卻");
		assertTrue(GatewayShot.openFor(2400 * 3 + 1, 0, 20, 20), "剛冷卻完");
	}

	@Test
	void exitPositionPicksTallestNonBedrockBlockAroundTheGateway() {
		// 沒有任何方塊：站在門頂基岩上(門格上 3 格)，底下就是虛空
		GatewayShot.Column empty = new GatewayShot.Column() {
			public boolean fullBlock(int x, int y, int z) {
				return false;
			}

			public boolean bedrock(int x, int y, int z) {
				return false;
			}
		};
		assertArrayEquals(new int[]{100, 78, 0}, GatewayShot.exitPosition(100, 75, 0, 255, 0, empty));
		// 門的基岩不算；門東邊 3 格有一根到 y=64 的終界石柱、西邊 5 格是 y=60 的地面
		GatewayShot.Column island = new GatewayShot.Column() {
			public boolean fullBlock(int x, int y, int z) {
				if (Math.abs(x - 100) <= 1 && Math.abs(z) <= 1 && GatewayShot.bedrock(x - 100, y - 75, z)) return true;
				if (x == 103 && z == 0) return y <= 64;
				return x == 95 && y <= 60;
			}

			public boolean bedrock(int x, int y, int z) {
				return Math.abs(x - 100) <= 1 && Math.abs(z) <= 1 && GatewayShot.bedrock(x - 100, y - 75, z);
			}
		};
		assertArrayEquals(new int[]{103, 65, 0}, GatewayShot.exitPosition(100, 75, 0, 255, 0, island));
	}
}
