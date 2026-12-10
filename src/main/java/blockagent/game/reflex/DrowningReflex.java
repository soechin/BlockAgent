package blockagent.game.reflex;

import blockagent.core.reflex.DrowningPolicy;
import blockagent.game.nav.Nav;
import blockagent.game.act.Body;
import blockagent.game.nav.Goals;
import blockagent.game.world.WaterFloat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;

/** 溺水：頭在水裡、氧氣不到四成就去換氣；氧氣回滿才結束(頭一露出水面就結束的話，浮浮沉沉會一直重新觸發)。 */
final class DrowningReflex implements Reflex {
	private final Nav nav;
	private final Body body;

	DrowningReflex(Nav nav, Body body) {
		this.nav = nav;
		this.body = body;
	}

	@Override
	public String trigger(Minecraft mc, Reflexes.Kind active) {
		LocalPlayer p = mc.player;
		return p.isEyeInFluid(FluidTags.WATER) && p.getAirSupply() < p.getMaxAirSupply() * 0.4
			? "air=" + (100 * p.getAirSupply() / p.getMaxAirSupply()) + "%" : null;
	}

	@Override
	public void begin(Minecraft mc, long taskId) {
		// 上方直通開放水面就直接按住空白鍵上浮；被冰面或方塊封住才找最近可達的岸邊/破口(SPEC S9.1)
		if (DrowningPolicy.action(WaterFloat.hasOpenSurfaceAbove(mc.level, mc.player.blockPosition()))
			== DrowningPolicy.Action.PATH_TO_AIR) {
			BlockPos air = findAirSpot(mc);
			if (air != null) nav.go(Goals.at(air));
		}
	}

	@Override
	public String finished(Minecraft mc, int ticks) {
		return mc.player.getAirSupply() >= mc.player.getMaxAirSupply() ? "done" : null;
	}

	@Override
	public String act(Minecraft mc, int activeTicks) {
		swim(mc, activeTicks);
		return null;
	}

	@Override
	public Ending end(Minecraft mc, String how) {
		return Ending.resume("swim_to_air");
	}

	private void swim(Minecraft mc, int activeTicks) {
		LocalPlayer p = mc.player;
		if (DrowningPolicy.action(WaterFloat.hasOpenSurfaceAbove(mc.level, p.blockPosition()))
			== DrowningPolicy.Action.SWIM_UP) {
			if (nav.busy()) nav.stop();
			body.press(Body.Key.JUMP);
		} else if (!nav.busy()) {
			if (activeTicks % 20 == 0) {
				BlockPos air = findAirSpot(mc);
				if (air != null) {
					nav.go(Goals.at(air));
					return;
				}
			}
			body.press(Body.Key.JUMP);
		}
	}

	/**
	 * 頭頂被冰面或洞頂封住時找可換氣處：只挑腳下有實心方塊的乾地氣穴，或冰面破口正下方的水格，
	 * 絕不把浮在水面上方的懸空空氣格交給 Baritone(否則 Baritone 會試圖搭橋卡死 30 秒)。
	 */
	private BlockPos findAirSpot(Minecraft mc) {
		BlockPos f = mc.player.blockPosition();
		BlockPos bestDry = null;
		double bestDryDist = Double.MAX_VALUE;
		BlockPos bestHole = null;
		double bestHoleDist = Double.MAX_VALUE;
		for (BlockPos b : BlockPos.betweenClosed(f.offset(-8, -2, -8), f.offset(8, 8, 8))) {
			BlockState s = mc.level.getBlockState(b), head = mc.level.getBlockState(b.above());
			if (!s.getCollisionShape(mc.level, b).isEmpty() || !mc.level.getFluidState(b).isEmpty()) continue;
			if (!head.getCollisionShape(mc.level, b.above()).isEmpty() || !mc.level.getFluidState(b.above()).isEmpty()) continue;
			BlockPos below = b.below();
			BlockState belowState = mc.level.getBlockState(below);
			double d = b.distSqr(f);
			if (mc.level.getFluidState(below).isEmpty() && belowState.isFaceSturdy(mc.level, below, Direction.UP)) {
				if (d < bestDryDist) {
					bestDryDist = d;
					bestDry = b.immutable();
				}
			} else if (mc.level.getFluidState(below).is(FluidTags.WATER)
				&& belowState.getCollisionShape(mc.level, below).isEmpty()) {
				if (d < bestHoleDist) {
					bestHoleDist = d;
					bestHole = below.immutable();
				}
			}
		}
		if (bestHole != null && bestHoleDist <= bestDryDist) return bestHole;
		return bestDry != null ? bestDry : bestHole;
	}
}
