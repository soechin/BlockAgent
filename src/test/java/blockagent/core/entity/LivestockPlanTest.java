package blockagent.core.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

	@Test
	void breedableTypesMatchSimpleFeedToLoveLivestock() {
		for (String ok : new String[]{"cow", "mooshroom", "sheep", "pig", "chicken", "rabbit", "goat"}) {
			assertTrue(LivestockPlan.canBreedType(ok), ok);
		}
		for (String no : new String[]{"horse", "llama", "wolf", "cat", "panda", "turtle", "villager", "", null}) {
			assertFalse(LivestockPlan.canBreedType(no), String.valueOf(no));
		}
	}

	@Test
	void breedPairsQuotaCapsByAdultsFoodAndRequest() {
		assertEquals(2, LivestockPlan.breedPairsQuota(5, 10, null, false));
		assertEquals(1, LivestockPlan.breedPairsQuota(6, 3, null, false));
		assertEquals(0, LivestockPlan.breedPairsQuota(1, 10, null, false));
		assertEquals(0, LivestockPlan.breedPairsQuota(4, 1, null, false));
		assertEquals(1, LivestockPlan.breedPairsQuota(6, 10, 1, false));
		assertEquals(2, LivestockPlan.breedPairsQuota(6, 4, 5, false));
		assertEquals(3, LivestockPlan.breedPairsQuota(6, 1, null, true));
		assertEquals(0, LivestockPlan.breedPairsQuota(6, 0, null, true));
	}
}
