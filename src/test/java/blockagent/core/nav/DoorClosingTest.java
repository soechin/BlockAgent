package blockagent.core.nav;

import blockagent.core.nav.DoorClosing.Facts;
import blockagent.core.nav.DoorClosing.Verdict;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 導航穿過自己點開的門後要不要關({@link DoorClosing#decide})：從「該關」出發，一次改一個事實。 */
class DoorClosingTest {
	private enum Condition {
		CLEAR, KEEP_OPEN, REFLEX, LEADING, CLOSED, OUT_OF_REACH,
		SELF_IN_DOORWAY, OCCUPIED, REENTERS, NOT_STEADY
	}

	private static Facts facts(Condition c, boolean arriving) {
		return new Facts(c != Condition.KEEP_OPEN, c != Condition.REFLEX, c == Condition.LEADING,
			c != Condition.CLOSED, c != Condition.OUT_OF_REACH, c == Condition.SELF_IN_DOORWAY,
			c == Condition.OCCUPIED, c == Condition.REENTERS, c != Condition.NOT_STEADY, arriving);
	}

	@ParameterizedTest(name = "{0}，途中 {1}，抵達 {2}")
	@CsvSource({
		"CLEAR,           CLOSE, CLOSE",
		"KEEP_OPEN,       DROP,  DROP",
		"REFLEX,          DROP,  DROP",
		"LEADING,         DROP,  DROP",
		"CLOSED,          DROP,  DROP",
		"OUT_OF_REACH,    DROP,  DROP",
		"SELF_IN_DOORWAY, WAIT,  DROP",
		"OCCUPIED,        WAIT,  DROP",
		"REENTERS,        WAIT,  DROP",
		"NOT_STEADY,      WAIT,  DROP"
	})
	void closingDependsOnConditionAndArrival(Condition condition, Verdict walking, Verdict arriving) {
		var decision = DoorClosing.decide(facts(condition, false));
		assertEquals(walking, decision.verdict(), "途中");
		assertEquals(arriving, DoorClosing.decide(facts(condition, true)).verdict(), "抵達");
		if (condition == Condition.CLEAR) assertEquals("", decision.why());
		if (condition == Condition.SELF_IN_DOORWAY) assertEquals("self_in_doorway", decision.why());
	}

	@Test
	void walkersCloseDoorsUnlessTheySayOtherwise() {
		assertTrue(PathRules.FREE.closesDoors());
		assertTrue(PathRules.FREE.walkOnly().noSprint().fallAtMost(3).places(false).closesDoors());
		PathRules keep = PathRules.FREE.closesDoors(false);
		assertFalse(keep.closesDoors());
		assertFalse(keep.walkOnly().noSprint().approach(true).portals(true).cheapScaffold(true).fallUpTo(4).closesDoors());
	}
}
