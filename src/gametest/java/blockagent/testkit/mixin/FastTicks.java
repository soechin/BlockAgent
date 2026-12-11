package blockagent.testkit.mixin;

import blockagent.testkit.TestKit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.TickRateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * -PtestTickRate 加速時讓客戶端跟著伺服器的 tick 倍率跑。
 * 原版 {@code Minecraft.getTickTargetMillis} 回傳 {@code max(50, TickRateManager.millisecondsPerTick())}：
 * {@code /tick rate} 調高只有伺服器變快，客戶端仍是每秒 20 tick。這裡在加速時拿掉那個下限。
 */
@Mixin(Minecraft.class)
public abstract class FastTicks {
	@Shadow
	public ClientLevel level;

	@Inject(method = "getTickTargetMillis", at = @At("HEAD"), cancellable = true)
	private void blockagent$followServerRate(float normal, CallbackInfoReturnable<Float> cir) {
		if (!TestKit.fastTicks() || level == null) return;
		TickRateManager rate = level.tickRateManager();
		if (rate.runsNormally()) cir.setReturnValue(rate.millisecondsPerTick());
	}
}
