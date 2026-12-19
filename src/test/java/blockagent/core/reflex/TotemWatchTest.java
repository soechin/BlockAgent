package blockagent.core.reflex;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TotemWatchTest {
	private static final TotemWatch.Step NOTHING = new TotemWatch.Step(false, false);

	@Test
	void activationCannotBridgeAnObservationGap() {
		for (int previous : new int[]{1, 199}) {
			TotemWatch w = new TotemWatch();
			assertEquals(NOTHING, w.tick(previous, true, false, true));
			w.activated(199);
			assertEquals(previous == 199 ? new TotemWatch.Step(true, true) : NOTHING,
				w.tick(200, false, true, true), "previous=" + previous);
			w.reset();
			assertEquals(NOTHING, w.tick(201, false, true, true));
		}
	}

	@Test
	void activationAndEmptyHandMustCoincideWithinTwoTicks() {
		// TotemWatch 的兩個封包允許相差兩個 tick，兩種順序都要驗。
		final int window = 2;
		for (boolean eventFirst : new boolean[]{true, false}) {
			for (int delay : new int[]{window, window + 1}) {
				TotemWatch w = new TotemWatch();
				w.tick(0, true, false, true);
				for (int tick = 1; tick <= 1 + delay; tick++) {
					boolean last = tick == 1 + delay;
					if (eventFirst ? tick == 1 : last) w.activated(tick);
					boolean empty = !eventFirst || last;
					assertEquals(last && delay == window ? new TotemWatch.Step(true, true) : NOTHING,
						w.tick(tick, !empty, empty, true), "eventFirst=" + eventFirst + " delay=" + delay + " tick=" + tick);
				}
			}
		}
	}

	@Test
	void usedTotemWithSpareRefills() {
		TotemWatch w = new TotemWatch();
		assertEquals(NOTHING, w.tick(1, true, false, true));
		w.activated(1);
		assertEquals(new TotemWatch.Step(true, true), w.tick(2, false, true, true));
		// 換上去了：副手又有圖騰，不再補
		assertEquals(NOTHING, w.tick(3, true, false, false));
	}

	@Test
	void failedSwapRetriesNextTickWithoutReportingAgain() {
		TotemWatch w = new TotemWatch();
		w.tick(1, true, false, true);
		w.activated(1);
		w.tick(2, false, true, true);
		assertEquals(new TotemWatch.Step(false, true), w.tick(3, false, true, true));
	}

	@Test
	void lastTotemUsedReportsButCannotRefill() {
		TotemWatch w = new TotemWatch();
		w.tick(1, true, false, false);
		w.activated(1);
		assertEquals(new TotemWatch.Step(true, false), w.tick(2, false, true, false));
		assertEquals(NOTHING, w.tick(3, false, true, false));
	}

	@Test
	void offhandSwappedForAnotherItemIsNotUse() {
		TotemWatch w = new TotemWatch();
		w.tick(1, true, false, true);
		assertEquals(NOTHING, w.tick(2, false, false, true));
	}

	@Test
	void gapInTicksIsNotUse() {
		// 工作階段暫停期間使用者把圖騰拿下來：恢復時不算用掉，也不換回去
		TotemWatch w = new TotemWatch();
		w.tick(1, true, false, true);
		assertEquals(NOTHING, w.tick(200, false, true, true));
		assertEquals(NOTHING, w.tick(201, false, true, true));
	}

	@Test
	void removingTotemWithoutActivationLeavesOffhandAlone() {
		TotemWatch w = new TotemWatch();
		w.tick(1, true, false, true);
		assertEquals(NOTHING, w.tick(2, false, true, true));
		assertEquals(NOTHING, w.tick(3, false, true, true));
	}

	@Test
	void activationMayFollowSlotUpdateWithoutReportingTwice() {
		TotemWatch w = new TotemWatch();
		w.tick(1, true, false, true);
		assertEquals(NOTHING, w.tick(2, false, true, true));
		w.activated(2);
		assertEquals(new TotemWatch.Step(true, true), w.tick(3, false, true, true));
		assertEquals(NOTHING, w.tick(4, true, false, true));
	}

	@Test
	void emptyOffhandFromStartIsLeftAlone() {
		TotemWatch w = new TotemWatch();
		assertEquals(NOTHING, w.tick(1, false, true, true));
		assertEquals(NOTHING, w.tick(2, false, true, true));
	}
}
