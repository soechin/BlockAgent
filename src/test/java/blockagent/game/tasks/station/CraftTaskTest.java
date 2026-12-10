package blockagent.game.tasks.station;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@link CraftTask} 補格的純邏輯測試。 */
class CraftTaskTest {
	@Test
	void cellShortfallComputesRemainingNeeded() {
		assertEquals(2, CraftTask.cellShortfall(0, 2));
		assertEquals(1, CraftTask.cellShortfall(1, 2));
		assertEquals(0, CraftTask.cellShortfall(2, 2));
		assertEquals(0, CraftTask.cellShortfall(5, 2));
		assertEquals(2, CraftTask.cellShortfall(-1, 2));
	}
}
