package blockagent.testkit.mixin;

import blockagent.testkit.TestKit;
import net.minecraft.client.DeltaTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * -PtestTickRate 加速時每幀最多跑一個客戶端 tick。
 * 測試框架讓伺服器與客戶端輪流走：伺服器一輪一個 tick，客戶端一輪是一幀(原版一幀最多補 10 個 tick)。
 * 畫面更新率跟不上 tick 倍率時，客戶端會一幀跑好幾個 tick 而伺服器只跑一個，兩邊就不同步；多出來的直接丟掉，整體變慢但保持一比一。
 */
@Mixin(DeltaTracker.Timer.class)
public abstract class OneTickPerFrame {
	@Inject(method = "advanceGameTime", at = @At("RETURN"), cancellable = true)
	private void blockagent$dropExtraTicks(long now, CallbackInfoReturnable<Integer> cir) {
		if (TestKit.fastTicks() && cir.getReturnValue() > 1) cir.setReturnValue(1);
	}
}
