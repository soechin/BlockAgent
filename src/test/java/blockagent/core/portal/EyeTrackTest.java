package blockagent.core.portal;

import blockagent.core.portal.EyeTrack.Throw;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EyeTrackTest {
	@Test
	void bearingIsClockwiseFromNorth() {
		assertEquals(0, EyeTrack.bearing(0, 0, 0, -10), 1e-9);
		assertEquals(90, EyeTrack.bearing(0, 0, 10, 0), 1e-9);
		assertEquals(180, EyeTrack.bearing(0, 0, 0, 10), 1e-9);
		assertEquals(270, EyeTrack.bearing(0, 0, -10, 0), 1e-9);
		assertEquals(45, EyeTrack.bearing(5, 5, 15, -5), 1e-9);
	}

	@Test
	void bearingNeedsSomeHorizontalTravel() {
		assertTrue(Double.isNaN(EyeTrack.bearing(3, 3, 3.2, 3.1)), "幾乎沒有水平移動時方向不可靠");
	}

	@Test
	void compassRoundsToEightPoints() {
		assertEquals("N", EyeTrack.compass(10));
		assertEquals("NE", EyeTrack.compass(37));
		assertEquals("E", EyeTrack.compass(89));
		assertEquals("N", EyeTrack.compass(350));
		assertEquals("NW", EyeTrack.compass(320));
	}

	@Test
	void doveMeansEndedBelowStart() {
		assertTrue(EyeTrack.dove(70.5, 64));
		assertFalse(EyeTrack.dove(70.5, 78.5), "遠的時候眼睛往上飄 8 格");
		assertFalse(EyeTrack.dove(70.5, 70.3));
	}

	@Test
	void sideIsPerpendicularToTheRight() {
		assertArrayEquals(new int[]{150, 0}, EyeTrack.side(new Throw(0, 0, 0), 150), "往北丟，右手邊是東");
		assertArrayEquals(new int[]{100, 250}, EyeTrack.side(new Throw(100, 100, 90), 150), "往東丟，右手邊是南");
	}

	@Test
	void twoThrowsMeetAtTheStronghold() {
		int sx = 1200, sz = -800;
		Throw a = new Throw(0, 0, EyeTrack.bearing(0, 0, sx, sz));
		int[] side = EyeTrack.side(a, EyeTrack.SIDE_DIST);
		Throw b = new Throw(side[0], side[1], EyeTrack.bearing(side[0], side[1], sx, sz));
		var est = EyeTrack.intersect(a, b);
		assertNull(est.rejection());
		assertEquals(sx, est.x(), 2);
		assertEquals(sz, est.z(), 2);
	}

	@Test
	void farStrongholdStillMeets() {
		int sx = 160 + 1150, sz = -500 - 1450;
		Throw a = new Throw(160, -500, EyeTrack.bearing(160, -500, sx, sz));
		int[] side = EyeTrack.side(a, EyeTrack.SIDE_DIST);
		Throw b = new Throw(side[0], side[1], EyeTrack.bearing(side[0], side[1], sx, sz));
		assertTrue(Math.abs(a.bearing() - b.bearing()) < 5);
		var est = EyeTrack.intersect(a, b);
		assertNull(est.rejection());
		assertEquals(sx, est.x(), 2);
		assertEquals(sz, est.z(), 2);
	}

	@Test
	void underOneDegreeGivesNoEstimate() {
		Throw a = new Throw(0, 0, 0);
		Throw b = new Throw(150, 0, 359.5);
		assertEquals(EyeTrack.Rejection.SMALL_ANGLE, EyeTrack.intersect(a, b).rejection());
		assertTrue(Math.abs(EyeTrack.longerSide(a, b)[0] - b.x()) > EyeTrack.SIDE_DIST);
	}

	@Test
	void sameLineGivesNoEstimate() {
		Throw a = new Throw(0, 0, 45);
		Throw b = new Throw(200, -200, 45);
		assertEquals(EyeTrack.Rejection.SMALL_ANGLE, EyeTrack.intersect(a, b).rejection());
	}

	@Test
	void closeStartsGiveNoEstimate() {
		Throw a = new Throw(0, 0, 0);
		Throw b = new Throw(30, 0, 350);
		assertEquals(EyeTrack.Rejection.SHORT_BASELINE, EyeTrack.intersect(a, b).rejection());
	}

	@Test
	void crossingBehindAStartIsRejected() {
		// 兩條線往外岔開：交點在兩個起點的背後
		Throw a = new Throw(0, 0, 340);
		Throw b = new Throw(200, 0, 20);
		assertEquals(EyeTrack.Rejection.BEHIND_START, EyeTrack.intersect(a, b).rejection());
	}

	@Test
	void crossingRecoversAfterNearestStrongholdChanges() {
		Throw first = new Throw(0, 0, EyeTrack.bearing(0, 0, -800, -1200));
		Throw switched = new Throw(500, 0, EyeTrack.bearing(500, 0, 1300, -1200));
		assertEquals(EyeTrack.Rejection.BEHIND_START, EyeTrack.intersect(first, switched).rejection());

		Throw fresh = new Throw(600, -150, EyeTrack.bearing(600, -150, 1300, -1200));
		int[] side = EyeTrack.side(fresh, EyeTrack.SIDE_DIST);
		Throw confirm = new Throw(side[0], side[1], EyeTrack.bearing(side[0], side[1], 1300, -1200));
		var estimate = EyeTrack.intersect(fresh, confirm);
		assertNull(estimate.rejection());
		assertEquals(1300, estimate.x());
		assertEquals(-1200, estimate.z());
	}
}
