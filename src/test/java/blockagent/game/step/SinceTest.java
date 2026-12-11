package blockagent.game.step;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SinceTest {
	private long tick = 100;

	@Test
	void unmarkedAnswersNothingHappened() {
		Since since = new Since(() -> tick);
		assertFalse(since.marked());
		assertEquals(0, since.ticks());
		assertFalse(since.past(0));
		assertThrows(IllegalStateException.class, since::at);
	}

	@Test
	void countsFromTheMarkedTick() {
		Since since = new Since(() -> tick);
		since.mark();
		tick += 20;
		assertEquals(100, since.at());
		assertEquals(20, since.ticks());
		assertFalse(since.past(20));
		tick++;
		assertTrue(since.past(20));
	}

	@Test
	void markOnceKeepsTheFirstTick() {
		Since since = new Since(() -> tick);
		since.markOnce();
		tick += 5;
		since.markOnce();
		assertEquals(100, since.at());
		since.clear();
		since.markOnce();
		assertEquals(105, since.at());
	}
}
