package blockagent.core.combat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RangedStanceTest {
	private static Fighter fist(float hp, int armor) {
		return new Fighter(hp, 1, 0.25, armor, false, false, true, true);
	}

	private static Fighter stoneSword(float hp, int armor, boolean shield) {
		return new Fighter(hp, 5, 0.625, armor, shield, false, true, true);
	}

	@Test
	void rangedStanceDependsOnGear() {
		assertEquals(RangedStance.COVER, RangedStance.of(fist(20, 0), 12, true, false, 20, 0, 1), "空手無盾不衝骷髏");
		assertEquals(RangedStance.COVER, RangedStance.of(fist(20, 0), 10, true, false, 20, 0, 1),
			"空手 10 格也不衝(遊戲測試：每一拳都把骷髏擊退，實際 1 秒多才打得到下一拳)");
		assertEquals(RangedStance.GUARD_ADVANCE, RangedStance.of(stoneSword(20, 15, true), 12, true, false, 20, 0, 0));
		assertEquals(RangedStance.CHARGE, RangedStance.of(stoneSword(20, 0, false), 12, true, false, 20, 0, 1));
		assertEquals(RangedStance.COVER, RangedStance.of(stoneSword(12, 0, false), 12, true, false, 20, 0, 1));
		var archer = new Fighter(20, 5, 0.625, 0, false, true, true, true);
		assertEquals(RangedStance.SHOOT, RangedStance.of(archer, 10, true, false, 20, 0, 1));
		assertEquals(RangedStance.CHARGE, RangedStance.of(archer, 6, true, false, 20, 0, 1));
		assertEquals(RangedStance.SHOOT, RangedStance.of(archer, 6, true, true, 20, 0, 1), "走不近就對射");
		assertEquals(RangedStance.AMBUSH, RangedStance.of(stoneSword(20, 15, true), 12, true, true, 20, 0, 0),
			"打得贏但走不近、沒弓：躲起來埋伏，不是脫身");
		assertEquals(RangedStance.COVER, RangedStance.of(fist(20, 0), 12, true, true, 20, 0, 1), "打不贏又走不近：脫身");
	}

	@Test
	void considersBowDamageAndChecksThreatsBeforeShooting() {
		var bowOnly = new Fighter(20, 1, 0.25, 0, false, true, true, true);
		var injured = new Fighter(11, 1, 0.25, 0, false, true, true, true);
		assertEquals(RangedStance.SHOOT, RangedStance.of(bowOnly, 12, true, false, 20, 0, 1));
		assertEquals(RangedStance.SHOOT, RangedStance.of(bowOnly, 6, true, false, 20, 0, 1));
		assertEquals(RangedStance.COVER, RangedStance.of(bowOnly, 12, true, false, 20, 1, 1));
		assertEquals(RangedStance.COVER, RangedStance.of(injured, 12, true, false, 20, 0, 2));
		assertEquals(RangedStance.COVER, RangedStance.of(bowOnly, 12, false, false, 20, 0, 1));
		assertTrue(Tactics.canContinueDraw(5.5, 5, 8));
		assertTrue(Tactics.canContinueDraw(4, 5, 14));
		assertFalse(Tactics.canContinueDraw(4, 5, 13));
		assertFalse(Tactics.canContinueDraw(3.5, 5, 20));
	}
}
