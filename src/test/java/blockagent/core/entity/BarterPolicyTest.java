package blockagent.core.entity;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class BarterPolicyTest {
	@Test
	void keepsGivingWhileEverythingIsFine() {
		assertEquals(BarterPolicy.Stop.NONE, BarterPolicy.beforeGive(1, 3, 2, true, false, 5));
	}

	@Test
	void doneOnceAllWantedAreGiven() {
		assertEquals(BarterPolicy.Stop.DONE, BarterPolicy.beforeGive(3, 3, 10, true, false, 5));
	}

	@Test
	void goneAndAngerComeBeforeEverythingElse() {
		// 豬布林走掉或生氣時，就算剛好給夠或金錠用完，也要照實說是牠的問題
		assertEquals(BarterPolicy.Stop.GONE, BarterPolicy.beforeGive(3, 3, 0, false, true, 0));
		assertEquals(BarterPolicy.Stop.ANGRY, BarterPolicy.beforeGive(3, 3, 0, true, true, 0));
	}

	@Test
	void runsOutOfGoldBeforeCheckingSpace() {
		assertEquals(BarterPolicy.Stop.OUT_OF_GOLD, BarterPolicy.beforeGive(2, 5, 0, true, false, 0));
	}

	@Test
	void stopsWhenNoSlotIsLeftForTheLoot() {
		assertEquals(BarterPolicy.Stop.INVENTORY_FULL, BarterPolicy.beforeGive(0, 5, 5, true, false, 0));
	}

	@Test
	void stopKeysAreReported() {
		assertNull(BarterPolicy.Stop.DONE.key);
		assertEquals("piglin_angry", BarterPolicy.Stop.ANGRY.key);
		assertEquals("piglin_gone", BarterPolicy.Stop.GONE.key);
		assertEquals("out_of_gold", BarterPolicy.Stop.OUT_OF_GOLD.key);
	}

	@Test
	void rejectsBabiesAndAngryPiglins() {
		assertEquals("baby", BarterPolicy.reject(new BarterPolicy.Candidate(false, false, false, 2)));
		assertEquals("angry", BarterPolicy.reject(new BarterPolicy.Candidate(true, true, false, 2)));
		assertNull(BarterPolicy.reject(new BarterPolicy.Candidate(true, false, true, 2)));
	}

	@Test
	void picksTheNearestFreeAdult() {
		var cs = List.of(
			new BarterPolicy.Candidate(false, false, false, 1),  // 幼年
			new BarterPolicy.Candidate(true, true, false, 2),    // 生氣
			new BarterPolicy.Candidate(true, false, true, 3),    // 正在看別的金錠
			new BarterPolicy.Candidate(true, false, false, 9),
			new BarterPolicy.Candidate(true, false, false, 6));
		assertEquals(4, BarterPolicy.pick(cs));
	}

	@Test
	void fallsBackToABusyPiglin() {
		var cs = List.of(new BarterPolicy.Candidate(true, false, true, 8), new BarterPolicy.Candidate(true, false, true, 4));
		assertEquals(1, BarterPolicy.pick(cs));
	}

	@Test
	void noneWhenAllAreRejected() {
		assertEquals(-1, BarterPolicy.pick(List.of(new BarterPolicy.Candidate(true, true, false, 1))));
		assertEquals(-1, BarterPolicy.pick(List.of()));
	}

	@Test
	void timeoutGrowsWithTheIngots() {
		long base = 10 * 60 * 20;
		assertEquals(base, BarterPolicy.timeoutTicks(base, 3));
		assertEquals(64L * BarterPolicy.PER_INGOT_TICKS + BarterPolicy.TIMEOUT_SLACK_TICKS, BarterPolicy.timeoutTicks(base, 64));
	}
}
