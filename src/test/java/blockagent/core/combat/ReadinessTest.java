package blockagent.core.combat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReadinessTest {
	private static Fighter fist(float hp, int armor) {
		return new Fighter(hp, 1, 0.25, armor, false, false, true, true);
	}

	private static Fighter stoneSword(float hp, int armor, boolean shield) {
		return new Fighter(hp, 5, 0.625, armor, shield, false, true, true);
	}

	@Test
	void readinessAndMissingGear() {
		var bare = Readiness.of(fist(20, 0));
		assertEquals(Readiness.Gear.WEAK, bare.gear());
		assertEquals(java.util.List.of("sword", "shield", "armor", "bow"), bare.missing());
		assertEquals(Readiness.Gear.STRONG, Readiness.of(stoneSword(20, 15, true)).gear());
		assertEquals(Readiness.Gear.OK, Readiness.of(stoneSword(20, 0, true)).gear());
		assertEquals(Readiness.Gear.WEAK, Readiness.of(stoneSword(20, 0, false)).gear(), "沒甲沒盾");
	}
}
