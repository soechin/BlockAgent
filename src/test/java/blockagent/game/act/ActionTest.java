package blockagent.game.act;

import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import net.minecraft.client.Minecraft;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 動作的四段：事前檢查、送出、等確認、結果。 */
class ActionTest {
	private static final Outcome UNMET = Outcome.unmet(ErrorCode.MISSING_MATERIALS, "nothing to place");
	private static final Outcome EXPIRED = Outcome.timeout(ErrorCode.TIMEOUT, "no answer");

	private static final class Fake extends Action {
		boolean done;
		Outcome ready = Outcome.OK;
		Outcome sending = Outcome.OK;
		int sent;
		int abandoned;

		@Override
		protected void abandoned() {
			abandoned++;
		}

		@Override
		protected Confirm confirmation() {
			return Confirm.RESULT_SLOT;
		}

		@Override
		protected boolean alreadyDone(Minecraft mc) {
			return done;
		}

		@Override
		protected Outcome check(Minecraft mc) {
			return ready;
		}

		@Override
		protected Outcome send(Minecraft mc) {
			sent++;
			return sending;
		}

		@Override
		protected Outcome confirm(Minecraft mc) {
			return done ? Outcome.OK : Outcome.PENDING;
		}

		@Override
		protected Outcome expired(Minecraft mc) {
			return EXPIRED;
		}
	}

	@Test
	void skipsSendingWhenTheResultAlreadyHolds() {
		Fake a = new Fake();
		a.done = true;
		assertTrue(a.tick(null).ok());
		assertEquals(0, a.sent);
	}

	@Test
	void failedCheckSendsNothing() {
		Fake a = new Fake();
		a.ready = UNMET;
		assertSame(UNMET, a.tick(null));
		assertEquals(0, a.sent);
	}

	@Test
	void sendThatIsNotAcceptedEndsAtOnce() {
		Fake a = new Fake();
		a.sending = UNMET;

		assertSame(UNMET, a.tick(null), "當下就知道沒送成，不必等到期限");

		a.sending = Outcome.OK;
		assertTrue(a.tick(null).pending(), "沒送成的那一次不算送出，下一次從頭來");
		assertEquals(2, a.sent);
	}

	@Test
	void confirmsOnALaterTickThanTheSend() {
		Fake a = new Fake();
		assertTrue(a.tick(null).pending(), "送出的那個 tick 不算確認");
		assertEquals(1, a.sent);
		assertTrue(a.tick(null).pending());
		a.done = true;
		assertTrue(a.tick(null).ok());
		assertEquals(1, a.sent);
	}

	@Test
	void expiresAtTheConfirmationDeadlineAndCanBeSentAgain() {
		Fake a = new Fake();
		a.tick(null);
		for (int i = 1; i < Confirm.RESULT_SLOT.ticks(); i++) assertTrue(a.tick(null).pending());
		assertSame(EXPIRED, a.tick(null));
		a.reset();
		a.tick(null);
		assertEquals(2, a.sent);
	}

	@Test
	void resetAfterSendingLetsGoOnce() {
		Fake a = new Fake();
		a.reset();
		assertEquals(0, a.abandoned, "還沒送出就沒有東西要收");
		a.tick(null);
		a.reset();
		a.reset();
		assertEquals(1, a.abandoned, "送出後被放棄要收手，而且只收一次");
	}
}
