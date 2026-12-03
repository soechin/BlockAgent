package blockagent.mixin;

import blockagent.game.Agent;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 送視角給伺服器前後：避開終界使者的眼睛(docs/SPEC.md §8)。Baritone 在這之前就把這 tick 的視角設好了。 */
@Mixin(LocalPlayer.class)
public abstract class LocalPlayerMixin {
	@Inject(method = "sendPosition", at = @At("HEAD"))
	private void blockagent$gazeBefore(CallbackInfo ci) {
		Agent a = Agent.get();
		if (a != null) a.gaze.beforeSend((LocalPlayer) (Object) this);
	}

	@Inject(method = "sendPosition", at = @At("RETURN"))
	private void blockagent$gazeAfter(CallbackInfo ci) {
		Agent a = Agent.get();
		if (a != null) a.gaze.afterSend((LocalPlayer) (Object) this);
	}
}
