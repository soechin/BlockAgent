package blockagent.game.tasks.gather;

import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.step.Steps;
import blockagent.game.act.Confirm;
import blockagent.game.world.OwnershipTracker.Confirmation;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class FarmTaskTest {
	@Test
	void retryARejectedSeedOnceWhenTheCellIsStillPlantable() {
		var rejected = Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "server shows air");
		for (var result : java.util.List.of(rejected, Outcome.refused(ErrorCode.INVALID_ARGUMENT, "protected"),
			Outcome.timeout(ErrorCode.TIMEOUT, "no reply"), Outcome.unmet(ErrorCode.MISSING_MATERIALS, "no seed"))) {
			// 退回泥土(先補鋤)、仍是空耕地(直接再播)、都不是(不重送)
			for (String after : new String[]{"dirt", "farmland", "taken"}) {
				var actions = new StringBuilder();
				var sow = FarmTask.seedFarmland(() -> after.equals("dirt") && !actions.isEmpty(), () -> after.equals("farmland") && !actions.isEmpty(),
					() -> Steps.run(_ -> actions.append("hoe ")), () -> _ -> {
						actions.append("seed ");
						return result;
					}, _ -> actions.append("logged "));
				org.junit.jupiter.api.Assertions.assertEquals(result, sow.tick(null));
				String expected = result != rejected ? "seed " : switch (after) {
					case "dirt" -> "seed logged hoe seed logged ";
					case "farmland" -> "seed logged seed logged ";
					default -> "seed logged ";
				};
				org.junit.jupiter.api.Assertions.assertEquals(expected, actions.toString(), result + " " + after);
			}
		}
	}

	@Test
	void bareDirtAtTheStartIsTilledFirstAndAStillPlantableCellGetsOneMoreSeed() {
		var rejected = Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "server shows air");
		var actions = new StringBuilder();
		boolean[] tilled = {false};
		var sow = FarmTask.seedFarmland(() -> !tilled[0], () -> tilled[0], () -> Steps.run(_ -> {
			actions.append("hoe ");
			tilled[0] = true;
		}), () -> _ -> {
			actions.append("seed ");
			return rejected;
		}, _ -> actions.append("logged "));
		org.junit.jupiter.api.Assertions.assertEquals(rejected, sow.tick(null));
		org.junit.jupiter.api.Assertions.assertEquals("hoe seed logged seed logged ", actions.toString());
	}

	@Test
	void retillOnlyWhenTheServerAnsweredDirtAndOnlyOnce() {
		var untillable = Outcome.changed(ErrorCode.INVALID_ARGUMENT, FarmTask.UNTILLABLE);
		for (var result : java.util.List.of(untillable, Outcome.changed(ErrorCode.INVALID_ARGUMENT, "unreachable"), Outcome.OK)) {
			for (boolean dirt : new boolean[]{false, true}) {
				int[] hoes = {0};
				var till = FarmTask.retillOnce(() -> dirt, () -> _ -> {
					hoes[0]++;
					return result;
				});
				org.junit.jupiter.api.Assertions.assertEquals(result, till.tick(null));
				org.junit.jupiter.api.Assertions.assertEquals(result == untillable && dirt ? 2 : 1, hoes[0], result + " dirt=" + dirt);
			}
		}
	}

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
