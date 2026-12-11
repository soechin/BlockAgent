package blockagent.core.combat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FootworkCostTest {
	@Test
	void closeArrivalsAndCrossfireIncreaseFootworkCost() {
		assertEquals(16.0, FootworkCost.meleeArrivalCost(5, 9));
		assertEquals(0.0, FootworkCost.meleeArrivalCost(9, 9));
		assertEquals(0.0, FootworkCost.flankingCost(90, 100, 1, 20, 10));
		assertTrue(FootworkCost.flankingCost(120, 100, 1, 4, 10) > FootworkCost.flankingCost(90, 100, 1, 4, 10));
		assertTrue(FootworkCost.flankingCost(90, 100, 1, 4, 10) > FootworkCost.flankingCost(90, 100, 1, 20, 10));
	}
}
