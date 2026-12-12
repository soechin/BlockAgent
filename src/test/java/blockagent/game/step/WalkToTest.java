package blockagent.game.step;

import blockagent.core.body.Claims;
import blockagent.core.nav.Goal;
import blockagent.game.nav.FakeNav;
import blockagent.game.nav.Goals;
import blockagent.game.nav.Walk;
import blockagent.game.nav.Walks;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 走到定點：到達、到不了、中途放棄與被打斷後重新出發。 */
class WalkToTest {
	private static final Outcome UNREACHABLE = Outcome.unmet(ErrorCode.PATH_BLOCKED, "cannot reach");
	private static final BlockPos TARGET = new BlockPos(3, 64, 3);

	private static final class FakeHost implements StepHost {
		final FakeNav nav = new FakeNav();
		private final Walk walk = new Walks(nav, () -> 0, new Claims()).open();

		@Override
		public Walk walk() {
			return walk;
		}

		@Override
		public void resetApproach() {
		}

		@Override
		public void trackApproach(Minecraft mc, BlockPos target) {
		}

		@Override
		public void markOpenedContainer(boolean opened) {
		}
	}

	@Test
	void alreadyThereFinishesWithoutWalking() {
		FakeHost host = new FakeHost();
		WalkTo walk = new WalkTo(host, TARGET, _ -> true, _ -> UNREACHABLE);
		assertTrue(walk.tick(null).ok());
		assertEquals(0, host.nav.started);
		assertEquals(0, host.nav.stopped);
	}

	@Test
	void walksUntilArrivedThenStopsPathing() {
		FakeHost host = new FakeHost();
		boolean[] arrived = {false};
		WalkTo walk = new WalkTo(host, TARGET, _ -> arrived[0], _ -> UNREACHABLE);
		assertTrue(walk.tick(null).pending());
		assertTrue(walk.moving());
		assertTrue(walk.tick(null).pending());
		arrived[0] = true;
		assertTrue(walk.tick(null).ok());
		assertEquals(1, host.nav.started);
		assertEquals(1, host.nav.stopped);
		assertFalse(walk.moving());
	}

	@Test
	void ontoWalksToStandOnThatBlock() {
		FakeHost host = new FakeHost();
		WalkTo walk = WalkTo.onto(host, TARGET, _ -> false, _ -> UNREACHABLE);

		assertTrue(walk.tick(null).pending());

		assertEquals(Goals.at(TARGET), host.nav.goal, "站位是挑過的，要走到那一格上而不是旁邊");
	}

	@Test
	void besideWalksNextToTheBlock() {
		FakeHost host = new FakeHost();
		new WalkTo(host, TARGET, _ -> false, _ -> UNREACHABLE).tick(null);
		assertEquals(Goals.beside(TARGET), host.nav.goal);
	}

	@Test
	void towardWalksToTheGivenGoal() {
		FakeHost host = new FakeHost();
		Goal away = Goals.away(2, TARGET);
		WalkTo.toward(host, away, TARGET, _ -> false, _ -> UNREACHABLE).tick(null);
		assertEquals(away, host.nav.goal);
	}

	@Test
	void recoveredNavigationStartsANewIdleWindow() {
		FakeHost host = new FakeHost();
		WalkTo walk = new WalkTo(host, TARGET, _ -> false, _ -> UNREACHABLE);
		walk.tick(null);
		for (int gap = 0; gap < 2; gap++) {
			host.nav.busy = false;
			for (int i = 0; i < WalkTo.IDLE_LIMIT_TICKS; i++) assertTrue(walk.tick(null).pending());
			host.nav.busy = true;
			assertTrue(walk.tick(null).pending());
		}
	}

	@Test
	void idlePathingBecomesUnreachable() {
		FakeHost host = new FakeHost();
		WalkTo walk = new WalkTo(host, TARGET, _ -> false, _ -> UNREACHABLE);
		walk.tick(null);
		host.nav.busy = false;
		Outcome o = Outcome.PENDING;
		int idle = 0;
		while (o.pending()) {
			o = walk.tick(null);
			idle++;
		}
		assertSame(UNREACHABLE, o);
		assertTrue(idle > WalkTo.IDLE_LIMIT_TICKS, "尋路停下後要等滿期限才判定到不了");
	}

	@Test
	void givesUpWithoutFailing() {
		FakeHost host = new FakeHost();
		boolean[] danger = {false};
		WalkTo walk = new WalkTo(host, TARGET, _ -> false, _ -> UNREACHABLE).giveUpWhen(_ -> danger[0]);
		walk.tick(null);
		danger[0] = true;
		assertTrue(walk.tick(null).ok());
		assertEquals(1, host.nav.stopped);
	}

	@Test
	void releasedWalkSetsOutAgain() {
		FakeHost host = new FakeHost();
		WalkTo walk = new WalkTo(host, TARGET, _ -> false, _ -> UNREACHABLE);
		walk.tick(null);
		walk.release(null);
		assertEquals(1, host.nav.stopped);
		assertFalse(walk.moving());
		walk.tick(null);
		assertEquals(2, host.nav.started);
	}
}
