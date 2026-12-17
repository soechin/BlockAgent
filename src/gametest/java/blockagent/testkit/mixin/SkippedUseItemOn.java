package blockagent.testkit.mixin;

import blockagent.testkit.SkippedUses;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 伺服器收到右鍵方塊、卻沒走到 {@code ServerPlayerGameMode.useItemOn}(交給遊戲執行)就結束時，記下來({@link SkippedUses})。
 * 有沒有處理由原版自己的流程決定，這裡不重寫它的條件。這個方法會先在網路執行緒被呼叫一次，
 * 在 {@code PacketUtils.ensureRunningOnSameThread} 丟例外轉到伺服器執行緒，走不到結束；旗標只在伺服器執行緒上讀寫，只有那次會記。
 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class SkippedUseItemOn {
	@Shadow
	public ServerPlayer player;

	@Shadow
	private Vec3 awaitingPositionFromClient;

	/** 這一下有沒有交給遊戲執行；只在伺服器執行緒上讀寫。 */
	@Unique
	private boolean blockagent$handed;

	@Shadow
	public abstract boolean hasClientLoaded();

	@Inject(method = "handleUseItemOn", at = @At("HEAD"))
	private void blockagent$begin(ServerboundUseItemOnPacket packet, CallbackInfo ci) {
		// 網路執行緒那次不碰旗標：伺服器執行緒可能正處理上一下，清掉會把它誤記成跳過
		if (player.level().getServer().isSameThread()) blockagent$handed = false;
	}

	// ServerPlayerGameMode 只有一個 useItemOn(26.3)，省略參數也不會掛錯
	@Inject(method = "handleUseItemOn", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerPlayerGameMode;useItemOn"))
	private void blockagent$markHanded(ServerboundUseItemOnPacket packet, CallbackInfo ci) {
		blockagent$handed = true;
	}

	@Inject(method = "handleUseItemOn", at = @At("RETURN"))
	private void blockagent$end(ServerboundUseItemOnPacket packet, CallbackInfo ci) {
		if (blockagent$handed || !player.level().getServer().isSameThread()) return;
		SkippedUses.record(player, packet, awaitingPositionFromClient != null, hasClientLoaded());
	}
}
