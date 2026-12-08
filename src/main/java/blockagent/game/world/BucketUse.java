package blockagent.game.world;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** 原版 26.3 桶子使用的命中與落點，供座標工具和守門員共用。 */
public final class BucketUse {
	private BucketUse() {
	}

	/** Item.getPlayerPOVHitResult：空桶找源頭，滿桶略過流體，方塊用 OUTLINE 外形。 */
	public static BlockHitResult hit(Level level, Player player, BucketItem bucket) {
		Vec3 eye = player.getEyePosition();
		Vec3 view = Player.calculateViewVector(player.getXRot(), player.getYRot());
		Vec3 end = eye.add(view.scale(player.blockInteractionRange()));
		return level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, bucket.getFluidContext(), player));
	}

	public static boolean triesClickedContainer(Fluid content, BlockState state) {
		return content == Fluids.WATER && state.getBlock() instanceof LiquidBlockContainer;
	}

	/** BucketItem.use/emptyContents：水先嘗試可含水的點擊格，裝不下或蹲下時改試點擊面旁。 */
	public static BlockPos fluidTarget(Level level, Player player, BucketItem bucket, BlockHitResult hit) {
		Fluid content = bucket.getContent();
		BlockPos pos = hit.getBlockPos();
		if (content == Fluids.EMPTY) return pos;
		BlockState state = level.getBlockState(pos);
		if (triesClickedContainer(content, state) && !player.isShiftKeyDown()
			&& (state.canBeReplaced(content) || ((LiquidBlockContainer) state.getBlock()).canPlaceLiquid(player, level, pos, state, content))) {
			return pos;
		}
		return pos.relative(hit.getDirection());
	}
}
