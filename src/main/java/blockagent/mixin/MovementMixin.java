package blockagent.mixin;

import blockagent.game.Agent;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.IPlayerContext;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.movement.movements.MovementTraverse;
import baritone.utils.BlockStateInterface;
import blockagent.game.nav.baritone.IronDoorSupport;
import net.minecraft.core.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * 讓 {@link MovementTraverse} 遇到已開啟或附帶紅石開關的鐵門時不當作待破壞方塊，
 * 交給 {@link MovementTraverseMixin} 踩壓力板或按按鈕/拉桿開門通過。
 * 斜走、上下攀登等其他移動仍維持鐵門不可穿越，避免卡死在門框斜角。
 */
@Mixin(value = Movement.class, remap = false)
public abstract class MovementMixin {
	@Redirect(
		method = "prepared",
		at = @At(
			value = "INVOKE",
			target = "Lbaritone/pathing/movement/MovementHelper;canWalkThrough(Lbaritone/api/utils/IPlayerContext;Lbaritone/api/utils/BetterBlockPos;)Z"
		),
		remap = false
	)
	private boolean blockagent$allowSwitchedIronDoorPrepared(IPlayerContext ctx, BetterBlockPos pos) {
		if ((Object) this instanceof MovementTraverse mt
			&& IronDoorSupport.canWalkThroughIronDoor(Agent.aiInControl(), ctx.world(), mt.getSrc(), mt.getDest(), pos)) {
			return true;
		}
		return MovementHelper.canWalkThrough(ctx, pos);
	}

	@Redirect(
		method = "toBreak",
		at = @At(
			value = "INVOKE",
			target = "Lbaritone/pathing/movement/MovementHelper;canWalkThrough(Lbaritone/utils/BlockStateInterface;III)Z"
		),
		remap = false
	)
	private boolean blockagent$allowSwitchedIronDoorToBreak(BlockStateInterface bsi, int x, int y, int z) {
		if ((Object) this instanceof MovementTraverse mt
			&& IronDoorSupport.canWalkThroughIronDoor(Agent.aiInControl(), bsi.access, mt.getSrc(), mt.getDest(), new BlockPos(x, y, z))) {
			return true;
		}
		return MovementHelper.canWalkThrough(bsi, x, y, z);
	}
}
