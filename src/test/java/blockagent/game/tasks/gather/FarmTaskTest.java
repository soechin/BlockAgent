package blockagent.game.tasks.gather;

import blockagent.core.result.Outcome;
import blockagent.game.act.Confirm;
import blockagent.game.world.OwnershipTracker.Confirmation;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class FarmTaskTest {
	@Test
	void lateButValidEchoStillAllowsSowing() {
		var reply = new CompletableFuture<Confirmation>();
		var till = FarmTask.tillConfirmed(_ -> reply.isDone() ? Outcome.OK : Outcome.PENDING, reply);
		int delay = Confirm.BLOCK_USED.ticks() / 2;
		for (int i = 0; i < delay; i++) assertTrue(till.tick(null).pending());
		reply.complete(new Confirmation(null, 0, delay, "updated"));
		assertTrue(till.tick(null).ok());
	}

	@Test
	void eitherOrderRequiresBothUpdatesThroughoutTheWindow() {
		int window = Confirm.BLOCK_USED.ticks();
		for (int tick = 1; tick <= window; tick++) {
			for (boolean first : new boolean[]{false, true}) {
				var echo = new CompletableFuture<Confirmation>();
				boolean[] farmland = {first};
				var till = FarmTask.tillConfirmed(_ -> farmland[0] ? Outcome.OK : Outcome.PENDING, echo);
				if (!first) echo.complete(new Confirmation(null, 0, 0, "updated"));
				for (int i = 0; i < tick; i++) assertTrue(till.tick(null).pending());
				if (first) echo.complete(new Confirmation(null, 0, tick, "updated"));
				else farmland[0] = true;
				assertTrue(till.tick(null).ok());
			}
		}
	}

	@Test
	void clientPredictionAloneIsNotConfirmation() {
		var echo = new CompletableFuture<Confirmation>();
		var till = FarmTask.tillConfirmed(_ -> Outcome.OK, echo);
		for (int i = 0; i < Confirm.BLOCK_USED.ticks(); i++) assertTrue(till.tick(null).pending());
		echo.complete(new Confirmation(null, 0, Confirm.BLOCK_USED.ticks(), "updated"));
		assertTrue(till.tick(null).ok());
	}

	@Test
	void finishedWithoutUpdateDoesNotPermitSowing() {
		for (String reason : java.util.List.of("timeout", "overwritten", "reset")) {
			var reply = CompletableFuture.completedFuture(new Confirmation(null, 0, Confirm.BLOCK_USED.ticks(), reason));
			var till = FarmTask.tillConfirmed(_ -> Outcome.OK, reply);
			assertTrue(till.tick(null).failed(), reason);
		}
	}
}
