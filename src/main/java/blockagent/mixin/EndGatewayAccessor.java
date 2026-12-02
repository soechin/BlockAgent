package blockagent.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 終界折躍門的年齡、冷卻和出口(portal enter 用)：伺服器用方塊實體資料(Age、exit_portal、ExactTeleport)同步到客戶端，
 * 冷卻由方塊事件同步，客戶端每 tick 跟著加減，跟玩家看到的光柱是同一份資料。
 */
@Mixin(TheEndGatewayBlockEntity.class)
public interface EndGatewayAccessor {
	@Accessor("age")
	long blockagent$age();

	@Accessor("teleportCooldown")
	int blockagent$cooldown();

	@Accessor("exitPortal")
	BlockPos blockagent$exit();

	@Accessor("exactTeleport")
	boolean blockagent$exact();
}
