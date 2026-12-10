package blockagent.mixin;

import blockagent.game.nav.PathPolicy;
import baritone.pathing.calc.AStarPathFinder;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Moves;
import baritone.utils.pathing.MutableMoveResult;
import blockagent.core.world.Hazards;
import blockagent.game.Agent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = AStarPathFinder.class, remap = false)
public abstract class AStarPathFinderMixin {
	@Redirect(method = "calculate0", at = @At(value = "INVOKE", target = "Lbaritone/pathing/movement/Moves;"
		+ "apply(Lbaritone/pathing/movement/CalculationContext;IIILbaritone/utils/pathing/MutableMoveResult;)V"))
	private void blockagent$blockBreath(Moves move, CalculationContext context, int x, int y, int z, MutableMoveResult result) {
		move.apply(context, x, y, z, result);
		Agent agent = Agent.get();
		PathPolicy policy = agent == null ? null : agent.nav.policy();
		if (policy == null || result.cost >= Hazards.COST_INF) return;
		var clouds = policy.clouds();
		if (clouds.isEmpty()) return;
		boolean escaping = policy.escapingBreath();
		double toX = result.x + 0.5, toZ = result.z + 0.5;
		if (Hazards.breathPathBlocked(x + 0.5, y, z + 0.5, toX, result.y, toZ, clouds, escaping)) {
			result.cost = Hazards.COST_INF;
		} else if (escaping && Hazards.breathTouches(toX, result.y, toZ, clouds)) {
			result.cost *= Hazards.BURN_COST;
		}
	}
}
