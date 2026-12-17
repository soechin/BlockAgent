package blockagent.core.nav;

import blockagent.core.nav.DoorClosing.Facts;
import blockagent.core.nav.DoorClosing.Verdict;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 導航穿過自己點開的門後要不要關({@link DoorClosing#decide})：從「該關」出發，一次改一個事實。 */
class DoorClosingTest {
	/** 任務走的、准關門、門還開著、搆得到、門口沒人、站穩了、路線不再穿過。 */
	private static final Facts DUE = new Facts(true, true, false, true, true, false, false, false, true, false);

	private static Facts with(boolean rulesClose, boolean taskWalk, boolean leading, boolean stillOpen, boolean inReach,
							  boolean self, boolean others, boolean reenters, boolean steady, boolean arriving) {
		return new Facts(rulesClose, taskWalk, leading, stillOpen, inReach, self, others, reenters, steady, arriving);
	}

	private static Verdict verdict(Facts f) {
		return DoorClosing.decide(f).verdict();
	}

	@Test
	void closesWhenJustPassedAndNothingInTheWay() {
		assertEquals(Verdict.CLOSE, verdict(DUE));
		assertEquals("", DoorClosing.decide(DUE).why());
	}

	@Test
	void closesOnArrivalWhenPossible() {
		assertEquals(Verdict.CLOSE, verdict(with(true, true, false, true, true, false, false, false, true, true)));
	}

	@Test
	void taskThatManagesItsOwnDoorsKeepsThemOpen() {
		assertEquals(Verdict.DROP, verdict(with(false, true, false, true, true, false, false, false, true, false)));
	}

	@Test
	void reflexWalkDoesNotClose() {
		assertEquals(Verdict.DROP, verdict(with(true, false, false, true, true, false, false, false, true, false)));
	}

	@Test
	void doesNotCloseWhileLeadingAnimal() {
		assertEquals(Verdict.DROP, verdict(with(true, true, true, true, true, false, false, false, true, false)));
	}

	@Test
	void leavesDoorAloneWhenSomeoneElseClosedIt() {
		assertEquals(Verdict.DROP, verdict(with(true, true, false, false, true, false, false, false, true, false)));
	}

	@Test
	void givesUpOnceOutOfReachRatherThanWalkingBack() {
		assertEquals(Verdict.DROP, verdict(with(true, true, false, true, false, false, false, false, true, false)));
	}

	@Test
	void waitsUntilOwnBodyIsClearOfTheLeaf() {
		Facts inside = with(true, true, false, true, true, true, false, false, true, false);
		assertEquals(Verdict.WAIT, verdict(inside));
		assertEquals("self_in_doorway", DoorClosing.decide(inside).why());
	}

	@Test
	void waitsWhileSomeoneStandsInTheDoorway() {
		assertEquals(Verdict.WAIT, verdict(with(true, true, false, true, true, false, true, false, true, false)));
	}

	@Test
	void waitsWhileTheRouteStillGoesThroughTheDoor() {
		assertEquals(Verdict.WAIT, verdict(with(true, true, false, true, true, false, false, true, true, false)));
	}

	@Test
	void waitsWhileAirborneOrHandsBusy() {
		assertEquals(Verdict.WAIT, verdict(with(true, true, false, true, true, false, false, false, false, false)));
	}

	@Test
	void arrivalDoesNotWaitForADoorItCannotCloseNow() {
		assertEquals(Verdict.DROP, verdict(with(true, true, false, true, true, true, false, false, true, true)));
		assertEquals(Verdict.DROP, verdict(with(true, true, false, true, true, false, true, false, true, true)));
		assertEquals(Verdict.DROP, verdict(with(true, true, false, true, true, false, false, false, false, true)));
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
