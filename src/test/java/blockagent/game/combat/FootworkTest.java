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
}
