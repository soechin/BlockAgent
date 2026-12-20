package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 走到一半重算又選回還沒走到的那一段終點是接著走({@link SegmentTracker#stillHeadingTo})；
 * 走到過又離開、途中換過別的終點，或重新開始一趟之後，就不算接著走，照 {@link SegmentTracker#acceptSegment} 判斷。
 */
class SegmentTrackerTest {
	@Test
	void theSegmentBeingWalkedIsStillHeadedTo() {
		SegmentTracker t = new SegmentTracker();
		assertFalse(t.stillHeadingTo(20, 64, 0), "還沒選過任何一段");
		assertTrue(t.acceptSegment(20, 64, 0, 35, false));
		assertTrue(t.stillHeadingTo(20, 64, 0));
		assertFalse(t.stillHeadingTo(21, 64, 0), "別的停點不是接著走");
	}

	@Test
	void aSegmentWalkedToIsNoLongerHeadedTo() {
		SegmentTracker t = new SegmentTracker();
		assertTrue(t.acceptSegment(20, 64, 0, 35, false));
		t.leaveSegment();
		assertFalse(t.stillHeadingTo(20, 64, 0));
		assertFalse(t.acceptSegment(20, 64, 0, 35, false), "走到過、沒有更近也沒有新地形");
	}

	@Test
	void switchingToAnotherStopMidwayLeavesTheFirst() {
		SegmentTracker t = new SegmentTracker();
		assertTrue(t.acceptSegment(20, 64, 0, 35, false));
		assertTrue(t.acceptSegment(25, 64, 3, 36, false));
		assertFalse(t.stillHeadingTo(20, 64, 0), "途中換到別的停點再換回來");
		assertFalse(t.acceptSegment(20, 64, 0, 35, false));
	}

	@Test
	void aRejectedStopDoesNotBecomeTheOneBeingWalked() {
		SegmentTracker t = new SegmentTracker();
		assertTrue(t.acceptSegment(20, 64, 0, 35, false));
		assertTrue(t.acceptSegment(25, 64, 3, 36, false));
		assertFalse(t.acceptSegment(20, 64, 0, 35, false));
		assertTrue(t.stillHeadingTo(25, 64, 3));
		assertFalse(t.stillHeadingTo(20, 64, 0));
	}

	@Test
	void resetForgetsTheSegmentBeingWalked() {
		SegmentTracker t = new SegmentTracker();
		assertTrue(t.acceptSegment(20, 64, 0, 35, false));
		t.reset();
		assertFalse(t.stillHeadingTo(20, 64, 0));
	}
}
