package blockagent.game.step;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class StreakTest {
	@Test
	void countsConsecutiveTicksAndStartsOverWhenBroken() {
		Streak streak = new Streak();
		assertEquals(1, streak.count(true));
		assertEquals(2, streak.count(true));
		assertEquals(0, streak.count(false));
		assertEquals(1, streak.count(true));
		streak.reset();
		assertEquals(0, streak.length());
	}
}
