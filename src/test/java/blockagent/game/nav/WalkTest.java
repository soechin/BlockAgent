package blockagent.game.nav;

import blockagent.core.body.Claims;
import blockagent.core.nav.Goal;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 走路的把手：只管得到自己設的目標；重算有節流；換手時一次放掉。 */
class WalkTest {
	private static final BlockPos A = new BlockPos(3, 64, 3), B = new BlockPos(9, 64, 9);
	private static final Goal TO_A = Goals.at(A), TO_B = Goals.at(B);

	private final FakeNav nav = new FakeNav();
	private long tick = 100;
	private final Claims claims = new Claims();
	private final Walks walks = new Walks(nav, () -> tick, claims);

	@Test
	void onlyTheOneWhoSetTheGoalSeesAndStopsIt() {
		Walk task = walks.open(), reflex = walks.open();
		task.to(TO_A);

		assertTrue(task.active());
		assertFalse(reflex.active(), "別人設的目標不算自己在走");
		reflex.halt();
		assertEquals(0, nav.stopped, "別人設的目標停不掉");
		assertTrue(walks.any());

		task.halt();
		assertEquals(1, nav.stopped);
		assertFalse(task.active());
	}

	@Test
	void takingOverMakesThePreviousHolderInactive() {
		Walk task = walks.open(), reflex = walks.open();
		task.to(TO_A);
		reflex.to(TO_B);

		assertFalse(task.active());
		assertTrue(reflex.active());
		task.halt();
		assertEquals(0, nav.stopped, "已經被接手的人不能把接手者的路停掉");
	}

	@Test
	void releaseDropsTheGoalWhoeverSetIt() {
		Walk task = walks.open();
		task.to(TO_A);

		walks.release();

		assertEquals(1, nav.stopped);
		assertFalse(task.active());
		assertFalse(walks.any());
		task.halt();
		assertEquals(1, nav.stopped, "放掉之後不再重複停");
	}

	@Test
	void remnantOfAReleasedRouteCanBeStoppedByAnyone() {
		Walk task = walks.open(), reflex = walks.open();
		task.to(TO_A);
		nav.midStep = true;
		walks.release();
		assertTrue(walks.any(), "那一步還不能中斷，導航繼續走");
		assertFalse(task.active());
		assertFalse(reflex.active());

		reflex.halt();
		assertEquals(2, nav.stopped, "沒人認領的殘路誰都能再停一次");
		nav.midStep = false;
		reflex.halt();
		assertFalse(walks.any());
		reflex.halt();
		assertEquals(3, nav.stopped, "停住之後不再重複停");
	}

	@Test
	void arrivedGoalIsNoLongerActive() {
		Walk walk = walks.open();
		walk.to(TO_A);
		nav.busy = false;
		assertFalse(walk.active());
	}

	@Test
	void fixedDestinationIsNotReplannedWhileStillWalking() {
		Walk walk = walks.open();
		assertTrue(walk.toward(TO_A, A));
		tick += 100;
		assertFalse(walk.toward(TO_A, A), "目的地沒變而且還在走");
		nav.busy = false;
		assertTrue(walk.toward(TO_A, A), "走到一半停了就重算");
		assertEquals(2, nav.started);
	}

	@Test
	void changedDestinationWaitsForTheThrottle() {
		Walk walk = walks.open();
		walk.toward(TO_A, A);
		tick += Walk.REPATH_TICKS - 1;
		assertFalse(walk.toward(TO_B, B));
		tick++;
		assertTrue(walk.toward(TO_B, B));
		assertEquals(TO_B, nav.goal);
	}

	@Test
	void movingDestinationIsRefreshedEvenWhenUnchanged() {
		Walk walk = walks.open();
		walk.toward(TO_A, A, 10);
		tick += 9;
		assertFalse(walk.toward(TO_A, A, 10));
		tick++;
		assertTrue(walk.toward(TO_A, A, 10));
	}

	@Test
	void hurrySkipsTheThrottleOnce() {
		Walk walk = walks.open();
		walk.toward(TO_A, A, 10);
		walk.hurry();
		assertTrue(walk.toward(TO_B, B, 10));
		assertFalse(walk.toward(TO_A, A, 10));
	}

	@Test
	void headingLastsUntilHalted() {
		Walk walk = walks.open();
		assertFalse(walk.heading());
		walk.to(TO_A, A);
		walks.release();
		assertTrue(walk.heading(), "被別人放掉後還記得原本要去哪");
		walk.halt();
		assertFalse(walk.heading());
	}
}
