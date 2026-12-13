package blockagent.testkit.mixin;

import blockagent.testkit.TestKit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * -PtestTickRate 加速時讓客戶端跟著伺服器的 tick 倍率跑。
 * 原版 {@code Minecraft.getTickTargetMillis} 回傳 {@code max(50, TickRateManager.millisecondsPerTick())}：
 * {@code /tick rate} 調高只有伺服器變快，客戶端仍是每秒 20 tick。這裡在加速時拿掉那個下限。
 * 原版在 {@code /tick freeze} 時(runsNormally 為 false)直接回傳 50 ms；伺服器凍結時仍照 tick rate 跑玩家，
 * 所以凍住火或岩漿的情境也跟著伺服器的倍率跑。
 */
@Mixin(Minecraft.class)
public abstract class FastTicks {
	@Shadow
	public ClientLevel level;

	@Inject(method = "getTickTargetMillis", at = @At("HEAD"), cancellable = true)
	private void blockagent$followServerRate(float normal, CallbackInfoReturnable<Float> cir) {
		if (!TestKit.fastTicks() || level == null) return;
		cir.setReturnValue(level.tickRateManager().millisecondsPerTick());
	}
}
