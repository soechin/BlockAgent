package blockagent.mixin;

import blockagent.game.Agent;
import blockagent.game.tasks.build.ClearAreaTask;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 伺服器確認的方塊狀態，用來確認放置、偵測被別人換掉(docs/SPEC.md S7.4)。
 * <p>
 * 客戶端對某格還有未 ack 的預測(自己剛放、剛挖)時，原版 {@code setServerVerifiedBlockState} 只記下伺服器狀態，
 * 等 {@code ClientboundBlockChangedAckPacket} 到了才由 {@code BlockStatePredictionHandler.endPredictionsUpTo}
 * 呼叫 {@code syncBlockState} 套用最後的伺服器狀態。這段期間可能先收到放置前的舊狀態：伺服器先處理移動封包，
 * {@code ServerGamePacketListenerImpl.forceSendPlayerSupportBlocks} 重送玩家碰撞箱四角正下方的方塊，
 * 才處理放置封包(javap 26.3)。所以有預測的格子不看中途的更新，只在 ack 時依最終狀態判斷。
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {
	/** 沒有預測、原版直接套用的伺服器更新。 */
	@Inject(method = "setServerVerifiedBlockState", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/Level;setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z"))
	private void blockagent$serverBlock(BlockPos pos, BlockState state, int flags, CallbackInfo ci) {
		blockagent$verified(pos, state);
	}

	/** 預測被 ack 結算：{@code state} 是這格最後收到的伺服器狀態(沒收到則是預測前的狀態)。 */
	@Inject(method = "syncBlockState", at = @At("HEAD"))
	private void blockagent$predictionSettled(BlockPos pos, BlockState state, Vec3 playerPos, CallbackInfo ci) {
		blockagent$verified(pos, state);
	}

	/** 伺服器確認方塊預測序列：在同 tick 的方塊與背包同步封包之後送達(javap 26.3 MinecraftServer.tickChildren)。 */
	@Inject(method = "handleBlockChangedAck", at = @At("TAIL"))
	private void blockagent$blockChangedAck(int sequence, CallbackInfo ci) {
		Agent a = Agent.get();
		if (a == null) return;
		a.tracker.onBlockChangedAck((ClientLevel) (Object) this, sequence);
	}

	private void blockagent$verified(BlockPos pos, BlockState state) {
		Agent a = Agent.get();
		if (a == null) return;
		ClientLevel level = (ClientLevel) (Object) this;
		a.tracker.onServerBlockState(level, pos.immutable(), state);
		if (a.tasks.current() instanceof ClearAreaTask clear) clear.onServerBlockState(level, pos, state);
	}
}
