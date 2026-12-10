package blockagent.game.nav.baritone;

import blockagent.core.nav.Goal;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 換成 Baritone 的目標後，到達判定要跟 {@link Goal} 逐格一致。 */
class BaritoneGoalsTest {
	private static final int SPAN = 7;

	private static void assertSameCells(Goal goal) {
		var translated = BaritoneGoals.of(goal);
		for (int x = -SPAN; x <= SPAN; x++) {
			for (int y = 64 - SPAN; y <= 64 + SPAN; y++) {
				for (int z = -SPAN; z <= SPAN; z++) {
					assertEquals(goal.reached(x, y, z), translated.isInGoal(x, y, z), goal + " @ " + x + "," + y + "," + z);
				}
			}
		}
	}

	@Test
	void everyKindReachesTheSameCells() {
		assertSameCells(new Goal.Block(1, 64, -2));
		for (int range = 0; range <= 4; range++) assertSameCells(new Goal.Near(-1, 65, 2, range));
		assertSameCells(new Goal.Beside(0, 64, 0));
		assertSameCells(new Goal.Beside(2, 61, -3));
		assertSameCells(new Goal.Column(3, -1));
		for (int range = 0; range <= 4; range++) assertSameCells(new Goal.NearColumn(1, -1, range));
		for (double distance : new double[]{1, 2.5, 3, 4.2, 5}) {
			assertSameCells(new Goal.Away(List.of(new Goal.Spot(0, 0)), distance));
			assertSameCells(new Goal.Away(List.of(new Goal.Spot(-2, 1), new Goal.Spot(3, 3)), distance));
		}
		assertSameCells(new Goal.Landing(0, 0, 2, 64, Set.of(Goal.key(1, 64, 0), Goal.key(-1, 65, -1), Goal.key(0, 60, 2))));
		assertSameCells(new Goal.AnyOf(List.of(new Goal.Block(0, 64, 0), new Goal.Near(4, 66, 4, 2), new Goal.Beside(-4, 62, -4))));
		assertSameCells(new Goal.Within(new Goal.Near(0, 64, 0, 4), (_, y, _) -> Math.abs(y - 64) <= 1));
	}

	@Test
	void customGoalsCompareByTheirGoal() {
		assertEquals(BaritoneGoals.of(new Goal.NearColumn(1, 2, 3)), BaritoneGoals.of(new Goal.NearColumn(1, 2, 3)));
	}
}
