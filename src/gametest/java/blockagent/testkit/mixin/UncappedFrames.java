package blockagent.testkit.mixin;

import blockagent.testkit.TestKit;
import com.mojang.blaze3d.platform.FramerateLimitTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * -PtestTickRate 加速時不限畫面更新率：每幀最多一個 tick({@link OneTickPerFrame})，更新率就是 tick 速度的上限。
 * 原版沒有輸入一分鐘後會降到 30(再久降到 10)，測試不會有真的輸入。
 */
@Mixin(FramerateLimitTracker.class)
public abstract class UncappedFrames {
	/** 原版「不限制」的值({@code Options.framerateLimit} 的上限 260)。 */
	private static final int UNLIMITED = 260;

	@Inject(method = "getFramerateLimit", at = @At("HEAD"), cancellable = true)
	private void blockagent$unlimited(CallbackInfoReturnable<Integer> cir) {
		if (TestKit.fastTicks()) cir.setReturnValue(UNLIMITED);
	}
}
