package blockagent.core.combat;

import blockagent.core.combat.Incoming.Hit;
import blockagent.core.combat.Incoming.Kind;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class IncomingTest {
	@Test
	void emptyTableNeverHitsAndAdmitsEverything() {
		assertEquals(Incoming.NEVER, Incoming.NONE.nextRanged());
		assertEquals(Incoming.NEVER, Incoming.NONE.nextMelee());
		assertEquals(Incoming.NEVER, Incoming.NONE.from(7));
		assertTrue(Incoming.NONE.rangedClearFor(1000));
	}

	@Test
	void nextPicksTheEarliestMatchingHit() {
		Incoming in = Incoming.of(List.of(new Hit(1, Kind.MELEE, 12, false), new Hit(2, Kind.ARROW, 9, false),
			new Hit(3, Kind.MELEE, 4, false), new Hit(2, Kind.ARROW, 30, false), new Hit(4, Kind.DIVE, 2, false)));
		assertEquals(4, in.nextMelee(), "飛過來的不算走過來的近戰怪");
		assertEquals(12, in.from(1));
		assertEquals(9, in.from(2));
		assertEquals(2, in.from(4));
		assertEquals(9, in.nextRanged());
		assertEquals(12, in.next(h -> h.kind() == Kind.MELEE && h.source() != 3), "排除目標後看其他近戰怪");
	}

	@Test
	void creeperCountsAsWalkingMelee() {
		Incoming in = Incoming.of(List.of(new Hit(1, Kind.BLAST, 5, false), new Hit(2, Kind.MELEE, 8, false)));
		assertEquals(5, in.nextMelee());
	}

	@Test
	void admissionCountsTicksFromZero() {
		Incoming in = Incoming.of(List.of(new Hit(2, Kind.ARROW, 6, false)));
		// 第 6 tick 才到：佔用 6 tick(第 0–5 tick)的動作來得及，佔用 7 tick 的來不及
		assertTrue(in.rangedClearFor(Busy.SHOT_THEN_GUARD));
		assertFalse(in.rangedClearFor(Busy.STRIKE_THEN_GUARD));
		assertTrue(in.clearFor(100, h -> h.kind() == Kind.MELEE), "只看近戰時箭不算");
	}

	@Test
	void volleyBlocksEveryActionButDoesNotFakeAnEta() {
		Incoming unknown = Incoming.of(List.of(new Hit(5, Kind.FIREBALL, Incoming.NEVER, true)));
		assertFalse(unknown.rangedClearFor(1), "連射中、下一發時間未知：隨時會到");
		assertEquals(Incoming.NEVER, unknown.nextRanged(), "看不出何時來的不拿來估還有多久");
		Incoming known = Incoming.of(List.of(new Hit(5, Kind.FIREBALL, 30, true)));
		assertFalse(known.rangedClearFor(Busy.STRIKE_THEN_GUARD), "下一發還早，但連射中不放盾");
		assertEquals(30, known.nextRanged());
	}

	@Test
	void busyTicksFollowTheShieldWarmup() {
		assertEquals(5, Busy.SHIELD_WARMUP);
		assertEquals(6, Busy.SHOT_THEN_GUARD);
		assertEquals(7, Busy.STRIKE_THEN_GUARD);
	}

	@Test
	void soonestGivesTheHitItself() {
		Hit charge = new Hit(1, Kind.DIVE, 20, false).blockable(false).dodgeable(true);
		Hit fireball = new Hit(2, Kind.FIREBALL, 8, false).blockable(false).dodgeable(true);
		Hit arrow = new Hit(3, Kind.ARROW, 4, false);
		Incoming table = Incoming.of(List.of(charge, fireball, arrow));
		assertEquals(fireball, table.soonest(h -> !h.blockable()), "擋不住的裡面最快到的是火球，不是更早到但擋得住的箭");
		assertEquals(arrow, table.soonest(h -> true));
		assertNull(table.soonest(h -> h.kind() == Kind.BLAST), "沒有符合的");
		assertEquals(charge, Incoming.of(List.of(charge, new Hit(2, Kind.FIREBALL, 20, false))).soonest(h -> true), "同時到取先登記的");
	}
}
