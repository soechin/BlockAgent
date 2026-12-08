package blockagent.mixin;

import baritone.api.pathing.movement.MovementStatus;
import baritone.pathing.movement.Movement;
import baritone.pathing.path.PathExecutor;
import blockagent.core.world.Hazards;
import blockagent.game.Agent;
import blockagent.game.scan.BurnEdges;
import blockagent.game.scan.HazardScan;
import blockagent.game.reflex.Reflexes;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = PathExecutor.class, remap = false)
public abstract class PathExecutorMixin {
	/** 雲可在路線算好以後才生成或擴張。送出移動輸入前再檢查當下的雲。 */
	@Redirect(method = "onTick", at = @At(value = "INVOKE",
		target = "Lbaritone/pathing/movement/Movement;update()Lbaritone/api/pathing/movement/MovementStatus;"))
	private MovementStatus blockagent$blockBreath(Movement movement) {
		Agent agent = Agent.get();
		Minecraft mc = Minecraft.getInstance();
		if (agent != null && agent.session.isRunning() && mc.player != null && mc.level != null) {
			var clouds = HazardScan.clouds(mc, BurnEdges.RANGE);
			if (!clouds.isEmpty()) {
				var from = HazardScan.standingPos(mc.player);
				var dest = movement.getDest();
				boolean escaping = agent.reflexes.active() == Reflexes.Kind.BREATH_AVOID;
				if (Hazards.breathPathBlocked(from.x, from.y, from.z, dest.getX() + 0.5, dest.getY(), dest.getZ() + 0.5, clouds, escaping)) {
					return MovementStatus.UNREACHABLE;
				}
			}
		}
		return movement.update();
	}
}
