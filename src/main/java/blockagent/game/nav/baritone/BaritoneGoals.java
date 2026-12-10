package blockagent.game.nav.baritone;

import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.pathing.goals.GoalXZ;
import blockagent.core.nav.Goal;
import net.minecraft.core.BlockPos;

/**
 * 把 {@link Goal} 換成 Baritone 的目標。到達判定兩邊一致({@code BaritoneGoalsTest} 逐格比對)；
 * 搜尋用的成本估計交給 Baritone 自己的算法，單位是它的 tick 成本。
 */
final class BaritoneGoals {
	private BaritoneGoals() {
	}

	static baritone.api.pathing.goals.Goal of(Goal goal) {
		return switch (goal) {
			case Goal.Block g -> new GoalBlock(g.x(), g.y(), g.z());
			case Goal.Near g -> new GoalNear(new BlockPos(g.x(), g.y(), g.z()), g.range());
			case Goal.Beside g -> new GoalGetToBlock(new BlockPos(g.x(), g.y(), g.z()));
			case Goal.Column g -> new GoalXZ(g.x(), g.z());
			case Goal.NearColumn g -> new Custom(g, (x, _, z) -> GoalXZ.calculate(x - g.x(), z - g.z()),
				() -> GoalXZ.calculate(g.range(), 0));
			case Goal.Away g -> new GoalRunAway(g.distance(),
				g.from().stream().map(s -> new BlockPos(s.x(), 0, s.z())).toArray(BlockPos[]::new));
			case Goal.Landing g -> new Custom(g, (x, y, z) -> GoalBlock.calculate(x - g.x(), y - g.layerY(), z - g.z()),
				() -> GoalXZ.calculate(g.range(), 0));
			case Goal.AnyOf g -> new GoalComposite(g.goals().stream().map(BaritoneGoals::of).toArray(baritone.api.pathing.goals.Goal[]::new));
			case Goal.Within g -> {
				var inner = of(g.goal());
				yield new Custom(g, inner::heuristic, inner::heuristic);
			}
		};
	}

	@FunctionalInterface
	private interface Cost {
		double at(int x, int y, int z);
	}

	@FunctionalInterface
	private interface GoalCost {
		double inGoal();
	}

	/** Baritone 沒有對應型別的目標：到達判定照 {@link Goal}，成本估計另外給。Baritone 的尋路執行緒會讀，欄位都不可變。 */
	private record Custom(Goal goal, Cost cost, GoalCost atGoal) implements baritone.api.pathing.goals.Goal {
		@Override
		public boolean isInGoal(int x, int y, int z) {
			return goal.reached(x, y, z);
		}

		@Override
		public double heuristic(int x, int y, int z) {
			return cost.at(x, y, z);
		}

		@Override
		public double heuristic() {
			return atGoal.inGoal();
		}

		@Override
		public boolean equals(Object o) {
			return o instanceof Custom other && goal.equals(other.goal);
		}

		@Override
		public int hashCode() {
			return goal.hashCode();
		}
	}
}
