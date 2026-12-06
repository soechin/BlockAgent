package blockagent.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LivestockPlanTest {
	@Test
	void keepsBreedersAndNeverGoesNegative() {
		assertEquals(2, LivestockPlan.cullQuota(4, LivestockPlan.DEFAULT_KEEP, 5));
		assertEquals(1, LivestockPlan.cullQuota(4, LivestockPlan.DEFAULT_KEEP, 1));
		assertEquals(0, LivestockPlan.cullQuota(2, LivestockPlan.DEFAULT_KEEP, 3));
		assertEquals(0, LivestockPlan.cullQuota(1, LivestockPlan.DEFAULT_KEEP, 3));
	}

	@Test
	void keepZeroAllowsTakingAll() {
		assertEquals(3, LivestockPlan.cullQuota(3, 0, 16));
	}
}
