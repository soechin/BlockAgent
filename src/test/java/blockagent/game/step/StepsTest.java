package blockagent.game.step;

import blockagent.core.body.Channel;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 步驟組合器的行為：推進、失敗、被放棄後重來、計時。這些步驟都不碰 {@code Minecraft}，直接傳 null。 */
class StepsTest {
	private static final Outcome TIMED_OUT = Outcome.timeout(ErrorCode.TIMEOUT, "late");
	private static final Outcome REFUSED = Outcome.refused(ErrorCode.RULE_PROTECTED_BLOCK, "no");

	/** 要 tick 幾次才完成的步驟，並記下被 tick 與被放棄的次數。 */
	private static final class Counted implements Step {
		private final int ticksNeeded;
		private final Outcome end;
		private int ticked;
		private int total;
		private int released;

		Counted(int ticksNeeded, Outcome end) {
			this.ticksNeeded = ticksNeeded;
			this.end = end;
		}

		@Override
		public Outcome tick(net.minecraft.client.Minecraft mc) {
			total++;
			if (++ticked < ticksNeeded) return Outcome.PENDING;
			ticked = 0;
			return end;
		}

		@Override
		public void release(net.minecraft.client.Minecraft mc) {
			released++;
			ticked = 0;
		}
	}

	@Test
	void aStepUsesEveryChannelUnlessItDeclaresFewer() {
		Step plain = new Counted(2, Outcome.OK);
		assertEquals(Channel.ALL, plain.uses());
		assertEquals(Channel.WALKING, Steps.using(() -> Channel.WALKING, plain).uses());
	}

	@Test
	void sequenceUsesWhatItsCurrentStepUses() {
		Step s = Steps.seq(Steps.using(() -> Channel.WALKING, new Counted(2, Outcome.OK)), new Counted(2, Outcome.OK));
		assertEquals(Channel.WALKING, s.uses());
		assertTrue(s.tick(null).pending());
		assertEquals(Channel.WALKING, s.uses());
		assertTrue(s.tick(null).pending());
		assertEquals(Channel.ALL, s.uses());
	}

	@Test
	void aStepNotMadeYetUsesEveryChannel() {
		Step later = Steps.defer(() -> Steps.using(() -> Channel.NONE, new Counted(2, Outcome.OK)));
		assertEquals(Channel.ALL, later.uses());
		assertTrue(later.tick(null).pending());
		assertEquals(Channel.NONE, later.uses());
	}

	@Test
	void duringUsesTheChannelsOfBothSides() {
		Step hands = Steps.using(() -> Set.of(Channel.HANDS), new Counted(3, Outcome.OK));
		Step walking = Steps.using(() -> Channel.WALKING, new Counted(3, Outcome.OK));
		assertEquals(Channel.ALL, Steps.during(walking, hands).uses());
		assertEquals(Channel.WALKING, Steps.during(walking, Steps.using(() -> Channel.NONE, new Counted(3, Outcome.OK))).uses());
	}

	@Test
	void sequenceAdvancesWithinTheSameTick() {
		List<String> log = new ArrayList<>();
		Step s = Steps.seq(Steps.run(_ -> log.add("a")), Steps.run(_ -> log.add("b")), new Counted(2, Outcome.OK), Steps.run(_ -> log.add("c")));
		assertTrue(s.tick(null).pending());
		assertEquals(List.of("a", "b"), log);
		assertTrue(s.tick(null).ok());
		assertEquals(List.of("a", "b", "c"), log);
	}

	@Test
	void sequenceStopsAtTheFirstFailure() {
		List<String> log = new ArrayList<>();
		Step s = Steps.seq(Steps.run(_ -> log.add("a")), Steps.result(REFUSED), Steps.run(_ -> log.add("never")));
		assertSame(REFUSED, s.tick(null));
		assertEquals(List.of("a"), log);
	}

	@Test
	void releasedSequenceStartsOver() {
		List<String> log = new ArrayList<>();
		Counted slow = new Counted(3, Outcome.OK);
		Step s = Steps.seq(Steps.run(_ -> log.add("a")), slow);
		s.tick(null);
		s.release(null);
		assertEquals(1, slow.released);
		s.tick(null);
		assertEquals(List.of("a", "a"), log, "被放棄後要從第一步重做");
	}

	@Test
	void deferBuildsWhenReachedAndRebuildsAfterRelease() {
		int[] built = {0};
		Step s = Steps.seq(Steps.run(_ -> { }), Steps.defer(() -> {
			built[0]++;
			return new Counted(2, Outcome.OK);
		}));
		assertEquals(0, built[0]);
		s.tick(null);
		assertEquals(1, built[0]);
		s.release(null);
		s.tick(null);
		assertEquals(2, built[0]);
		assertTrue(Steps.defer(() -> null).tick(null).ok(), "回傳 null 表示沒事要做");
	}

	@Test
	void untilStopsTheBodyOnceEnough() {
		boolean[] enough = {false};
		Counted body = new Counted(10, Outcome.OK);
		Step s = Steps.until(_ -> enough[0], body);
		assertTrue(s.tick(null).pending());
		assertTrue(s.tick(null).pending());
		enough[0] = true;
		assertTrue(s.tick(null).ok(), "條件成立就當成做完");
		assertEquals(2, body.total, "條件成立的那個 tick 不再做");
		assertEquals(1, body.released, "做到一半的要放開");
	}

	@Test
	void untilPassesTheBodyFailureThrough() {
		Step s = Steps.until(_ -> false, Steps.result(REFUSED));
		assertSame(REFUSED, s.tick(null));
	}

	@Test
	void duringRunsTheSideUntilTheMainEnds() {
		Counted main = new Counted(3, Outcome.OK), side = new Counted(10, Outcome.OK);
		Step s = Steps.during(main, side);
		assertTrue(s.tick(null).pending());
		assertTrue(s.tick(null).pending());
		assertTrue(s.tick(null).ok());
		assertEquals(3, side.total, "主要步驟進行的每個 tick 都推進旁邊那一步");
		assertEquals(1, side.released, "主要步驟有結果時，旁邊沒做完的要放開");
	}

	@Test
	void duringKeepsWaitingAfterTheSideFinishes() {
		Counted main = new Counted(3, Outcome.OK), side = new Counted(1, Outcome.OK);
		Step s = Steps.during(main, side);
		assertTrue(s.tick(null).pending());
		assertTrue(s.tick(null).pending());
		assertTrue(s.tick(null).ok());
		assertEquals(1, side.total, "旁邊那一步做完就不再做");
		assertEquals(0, side.released);
	}

	@Test
	void duringFailsWhenTheSideFails() {
		Counted main = new Counted(5, Outcome.OK);
		Step s = Steps.during(main, new Counted(2, REFUSED));
		assertTrue(s.tick(null).pending());
		assertSame(REFUSED, s.tick(null));
		assertEquals(1, main.released, "旁邊那一步失敗時主要步驟要放開");
	}

	@Test
	void waitDoesNotCountPausedTicks() {
		boolean[] busy = {true};
		Step s = Wait.until(_ -> false).atMost(2).pausedWhile(_ -> busy[0]);
		for (int i = 0; i < 5; i++) assertTrue(s.tick(null).pending(), "暫停期間不算時間");
		busy[0] = false;
		assertTrue(s.tick(null).pending());
		assertTrue(s.tick(null).pending());
		assertTrue(s.tick(null).ok(), "期限從沒暫停的 tick 起算");
	}

	@Test
	void loopRunsRoundsUntilTheSupplierReturnsNull() {
		int[] left = {3};
		Step s = Steps.loop(() -> left[0]-- > 0 ? new Counted(2, Outcome.OK) : null);
		int ticks = 1;
		while (s.tick(null).pending()) {
			ticks++;
			assertTrue(ticks <= 4, "三輪各多等一次，第四個 tick 必須完成");
		}
		assertEquals(4, ticks, "三輪各等一個 tick，最後一輪做完的同一個 tick 就結束");
	}

	@Test
	void loopYieldsInsteadOfSpinningOnInstantRounds() {
		int[] rounds = {0};
		Step s = Steps.loop(() -> {
			rounds[0]++;
			return Steps.result(Outcome.OK);
		});
		assertTrue(s.tick(null).pending());
		assertEquals(Steps.MAX_ROUNDS_PER_TICK, rounds[0]);
	}

	@Test
	void loopDropsTheCurrentRoundWhenReleased() {
		List<Counted> made = new ArrayList<>();
		Step s = Steps.loop(() -> {
			made.add(new Counted(5, Outcome.OK));
			return made.getLast();
		});
		s.tick(null);
		s.release(null);
		s.tick(null);
		assertEquals(2, made.size(), "被打斷的那一輪要重新問一次該做什麼");
		assertEquals(1, made.getFirst().released);
	}

	@Test
	void retryRepeatsOnlyTimeouts() {
		List<Counted> made = new ArrayList<>();
		Step s = Steps.retry(3, () -> {
			made.add(new Counted(2, TIMED_OUT));
			return made.getLast();
		});
		Outcome o = Outcome.PENDING;
		int ticks = 0;
		while (o.pending()) {
			o = s.tick(null);
			ticks++;
		}
		assertSame(TIMED_OUT, o);
		assertEquals(3, made.size());
		assertEquals(4, ticks, "逾時的同一個 tick 就開始下一次嘗試");

		int[] attempts = {0};
		Step refused = Steps.retry(3, () -> {
			attempts[0]++;
			return Steps.result(REFUSED);
		});
		assertSame(REFUSED, refused.tick(null));
		assertEquals(1, attempts[0], "被規矩擋下不重試");
	}

	@Test
	void withinFailsWhenTheBodyTakesTooLong() {
		Counted slow = new Counted(10, Outcome.OK);
		Step s = Steps.within(3, slow, _ -> TIMED_OUT);
		assertTrue(s.tick(null).pending());
		assertTrue(s.tick(null).pending());
		assertSame(TIMED_OUT, s.tick(null));
		assertEquals(1, slow.released);
		Counted exact = new Counted(3, Outcome.OK);
		Step onTime = Steps.within(3, exact, _ -> TIMED_OUT);
		assertTrue(onTime.tick(null).pending());
		assertTrue(onTime.tick(null).pending());
		assertTrue(onTime.tick(null).ok(), "期限當下完成優先於逾時");
		assertEquals(0, exact.released);
	}

	@Test
	void guardChecksBeforeEveryTick() {
		boolean[] open = {true};
		Counted body = new Counted(5, Outcome.OK);
		Step s = Steps.guard(_ -> open[0] ? Outcome.OK : REFUSED, body);
		assertTrue(s.tick(null).pending());
		open[0] = false;
		assertSame(REFUSED, s.tick(null));
		assertEquals(1, body.total);
	}

	@Test
	void waitHonoursTheMinimumAndTheDeadline() {
		boolean[] ready = {true};
		Wait w = Wait.until(_ -> ready[0]).atLeast(3);
		assertTrue(w.tick(null).pending());
		assertTrue(w.tick(null).pending());
		assertTrue(w.tick(null).pending());
		assertTrue(w.tick(null).ok(), "開始後第 3 個 tick 才看條件");

		ready[0] = false;
		Wait lenient = Wait.until(_ -> ready[0]).atMost(2);
		assertTrue(lenient.tick(null).pending());
		assertTrue(lenient.tick(null).pending());
		assertTrue(lenient.tick(null).ok(), "沒指定失敗結果時，期限到了就當成等到了");

		Wait strict = Wait.until(_ -> ready[0]).atMost(1).orFail(_ -> TIMED_OUT);
		assertTrue(strict.tick(null).pending());
		assertSame(TIMED_OUT, strict.tick(null));
	}

	@Test
	void attemptsRunOut() {
		Attempts a = new Attempts(2);
		assertTrue(a.take());
		assertTrue(a.take());
		assertFalse(a.take());
	}
}
