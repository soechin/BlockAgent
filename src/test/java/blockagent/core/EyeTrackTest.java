package blockagent.core;

import blockagent.core.EyeTrack.Throw;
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
		int[] est = EyeTrack.intersect(a, b);
		assertNotNull(est);
		assertEquals(sx, est[0], 2);
		assertEquals(sz, est[1], 2);
	}

	@Test
	void farStrongholdStillMeets() {
		// 2026-11-30 試玩：要塞約 1850 格外，側移 150 格只差 4.6°，舊的 5° 門檻擋掉了
		int sx = 160 + 1150, sz = -500 - 1450;
		Throw a = new Throw(160, -500, EyeTrack.bearing(160, -500, sx, sz));
		int[] side = EyeTrack.side(a, EyeTrack.SIDE_DIST);
		Throw b = new Throw(side[0], side[1], EyeTrack.bearing(side[0], side[1], sx, sz));
		assertTrue(Math.abs(a.bearing() - b.bearing()) < 5);
		int[] est = EyeTrack.intersect(a, b);
		assertNotNull(est, "夾角不到 5° 也要交叉出 est");
		assertEquals(sx, est[0], 2);
		assertEquals(sz, est[1], 2);
	}

	@Test
	void underOneDegreeGivesNoEstimate() {
		Throw a = new Throw(0, 0, 0);
		Throw b = new Throw(150, 0, 359.5);
		assertNull(EyeTrack.intersect(a, b), "夾角 0.5° 不交叉");
	}

	@Test
	void sameLineGivesNoEstimate() {
		Throw a = new Throw(0, 0, 45);
		Throw b = new Throw(200, -200, 45);
		assertNull(EyeTrack.intersect(a, b), "沿同一條線走過去再丟，交叉不出來");
	}

	@Test
	void closeStartsGiveNoEstimate() {
		Throw a = new Throw(0, 0, 0);
		Throw b = new Throw(30, 0, 350);
		assertNull(EyeTrack.intersect(a, b), "起點不到 64 格");
	}

	@Test
	void crossingBehindAStartIsRejected() {
		// 兩條線往外岔開：交點在兩個起點的背後
		Throw a = new Throw(0, 0, 340);
		Throw b = new Throw(200, 0, 20);
		assertNull(EyeTrack.intersect(a, b));
	}
}
