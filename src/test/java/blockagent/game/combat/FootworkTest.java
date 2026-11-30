package blockagent.game.combat;

import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 站位：所有怪的方向落在多大的角度內(多隻時要在盾擋得到的 160 度內)。 */
class FootworkTest {
	private static Vec3 deg(double d) {
		double r = Math.toRadians(d);
		return new Vec3(Math.cos(r), 0, Math.sin(r));
	}

	@Test
	void arcCoversAllDirections() {
		assertEquals(0, Footwork.arc(List.of(deg(30), deg(30))), 1e-6);
		assertEquals(90, Footwork.arc(List.of(deg(0), deg(90))), 1e-6);
		// 一前一後：180 度
		assertEquals(180, Footwork.arc(List.of(deg(0), deg(180))), 1e-6);
		// 跨過 ±180 度的接縫：170 和 -170 只差 20 度
		assertEquals(20, Footwork.arc(List.of(deg(170), deg(-170))), 1e-6);
		// 三面包圍：最大空隙 120 度，要 240 度才包得住
		assertEquals(240, Footwork.arc(List.of(deg(0), deg(120), deg(240))), 1e-6);
	}

	@Test
	void offLineIsHorizontalDistanceToArrowLine() {
		Vec3 east = new Vec3(1, 0, 0);
		// 箭往東飛：在線上是 0，往北或往南 1 格都是 1，高度不算
		assertEquals(0, Footwork.offLine(new Vec3(5, 3, 0), Vec3.ZERO, east), 1e-6);
		assertEquals(1, Footwork.offLine(new Vec3(5, 0, 1), Vec3.ZERO, east), 1e-6);
		assertEquals(1, Footwork.offLine(new Vec3(-2, 0, -1), Vec3.ZERO, east), 1e-6);
		Vec3 diag = new Vec3(1, 0, 1).normalize();
		assertEquals(Math.sqrt(2), Footwork.offLine(new Vec3(2, 0, 0), Vec3.ZERO, diag), 1e-6);
	}

	/** 拉弓時只能按方向鍵走：考慮的 8 個方向照 Combat.press 的拆法，都剛好按得出來(前後、左右分量是 0 或超過 0.38 門檻)。 */
	@Test
	void keyDirectionsAreExactlyWhatTheKeysWalk() {
		for (float yaw : new float[]{0, 17.5f, -73f, 133.3f}) {
			double y = Math.toRadians(yaw);
			for (Vec3 d : Footwork.keyDirections(yaw)) {
				double forward = d.x * -Math.sin(y) + d.z * Math.cos(y);
				double left = d.x * Math.cos(y) + d.z * Math.sin(y);
				for (double c : new double[]{forward, left}) {
					double a = Math.abs(c);
					org.junit.jupiter.api.Assertions.assertTrue(a < 1e-9 || a > 0.7, "yaw=" + yaw + " 分量 " + c + " 按不出來");
				}
				assertEquals(1, d.length(), 1e-9);
			}
		}
	}

	/** 面向目標的 yaw：原版 yaw 0 朝 +z(南)、90 朝 -x(西)，前方向量要指向目標。 */
	@Test
	void faceTowardPointsTheForwardVectorAtTheTarget() {
		Vec3 from = new Vec3(3, 64, -2);
		for (Vec3 to : new Vec3[]{new Vec3(3, 64, 5), new Vec3(-4, 64, -2), new Vec3(8, 70, 9)}) {
			double y = Math.toRadians(Footwork.faceToward(from, to));
			Vec3 forward = new Vec3(-Math.sin(y), 0, Math.cos(y));
			Vec3 want = new Vec3(to.x - from.x, 0, to.z - from.z).normalize();
			assertEquals(1, forward.dot(want), 1e-6);
		}
	}
}

