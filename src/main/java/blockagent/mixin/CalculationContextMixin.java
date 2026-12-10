package blockagent.mixin;

import blockagent.game.nav.PathPolicy;
import blockagent.game.Agent;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 讓 Baritone 的路徑規劃一開始就避開不能拆的方塊(docs/SPEC.md S1.5)。
 * 真正擋下動作的是 MultiPlayerGameModeMixin；這裡只是「先避開」。
 */
@Mixin(targets = "baritone.pathing.movement.CalculationContext", remap = false)
public abstract class CalculationContextMixin {
	@Inject(method = "breakCostMultiplierAt", at = @At("HEAD"), cancellable = true, remap = false)
	private void blockagent$avoidProtected(int x, int y, int z, BlockState current, CallbackInfoReturnable<Double> cir) {
		Agent a = Agent.get();
		PathPolicy policy = a == null ? null : a.nav.policy();
		if (policy != null && !policy.breaks().allows(x, y, z, current)) {
			cir.setReturnValue(baritone.api.pathing.movement.ActionCosts.COST_INF);
		}
	}

	@Inject(method = "costOfPlacingAt", at = @At("HEAD"), cancellable = true, remap = false)
	private void blockagent$preserveDoorway(int x, int y, int z, BlockState current, CallbackInfoReturnable<Double> cir) {
		Agent a = Agent.get();
		// 門口、藍圖預留空位與預計要蓋方塊的目標格皆不准尋路拿來墊腳(S4.8c；M14；R92)
		PathPolicy policy = a == null ? null : a.nav.policy();
		if (policy != null && policy.noScaffold().contains(x, y, z)) {
			cir.setReturnValue(baritone.api.pathing.movement.ActionCosts.COST_INF);
		}
	}
}
