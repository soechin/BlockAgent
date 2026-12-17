package blockagent.testkit.mixin;

import blockagent.testkit.ServerTeleports;
import java.util.Set;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 伺服器每次傳送玩家都記下來({@link ServerTeleports})。兩個 teleport 多載最後都進到這一個(26.3)。 */
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class TeleportRecorder {
	@Shadow
	public ServerPlayer player;

	@Shadow
	private Vec3 awaitingPositionFromClient;

	@Inject(method = "teleport(Lnet/minecraft/world/entity/PositionMoveRotation;Ljava/util/Set;)V", at = @At("HEAD"))
	private void blockagent$teleport(PositionMoveRotation to, Set<Relative> relatives, CallbackInfo ci) {
		ServerTeleports.record(player, to, relatives, awaitingPositionFromClient != null);
	}
}
