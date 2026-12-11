package blockagent.core.body;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

class ClaimsTest {
	private final Claims claims = new Claims();

	@Test
	void nothingIsTakenUntilAReflexTakesIt() {
		claims.taskTurn(true);
		for (Channel channel : Channel.values()) assertDoesNotThrow(() -> claims.need(channel));
		assertEquals(Channel.ALL, claims.free());
	}

	@Test
	void taskTurnIsStoppedOnlyOnTheTakenChannel() {
		claims.take(Set.of(Channel.HANDS));
		claims.taskTurn(true);
		assertThrows(Preempted.class, () -> claims.need(Channel.HANDS));
		assertDoesNotThrow(() -> claims.need(Channel.MOVE));
		assertDoesNotThrow(() -> claims.need(Channel.LOOK));
		assertEquals(Channel.WALKING, claims.free());
	}

	@Test
	void theReflexItselfIsNeverStopped() {
		claims.take(Channel.ALL);
		for (Channel channel : Channel.values()) assertDoesNotThrow(() -> claims.need(channel));
		assertTrue(claims.free().isEmpty());
	}

	@Test
	void givingBackFreesEverything() {
		claims.take(Channel.ALL);
		claims.giveBack();
		claims.taskTurn(true);
		assertDoesNotThrow(() -> claims.need(Channel.HANDS));
		assertTrue(claims.taken().isEmpty());
	}

	@Test
	void overlapIsAboutSharedChannels() {
		assertTrue(Channel.overlap(Channel.ALL, Channel.WALKING));
		assertFalse(Channel.overlap(Set.of(Channel.HANDS), Channel.WALKING));
		assertFalse(Channel.overlap(Channel.ALL, Channel.NONE));
	}
}
