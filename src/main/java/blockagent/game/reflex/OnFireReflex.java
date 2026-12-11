package blockagent.game.reflex;

import java.util.function.Predicate;
import blockagent.game.nav.Walk;
import blockagent.game.nav.Goals;
import blockagent.game.scan.BlockScan;
import blockagent.game.scan.HazardScan;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.block.Blocks;

/** 著火：站在成片或打不到的火裡就走開，附近有水就去泡水；火滅了或沒事可做就結束。 */
final class OnFireReflex implements Reflex {
	private final Walk walk;
	private final Predicate<BlockPos> canSnuff;

	OnFireReflex(Walk walk, Predicate<BlockPos> canSnuff) {
		this.walk = walk;
		this.canSnuff = canSnuff;
	}

	@Override
	public String trigger(Minecraft mc, Reflexes.Kind active) {
		return fireReason(mc);
	}

	@Override
	public void begin(Minecraft mc, long taskId) {
		List<BlockPos> water = BlockScan.scan(mc, List.of(Blocks.WATER), 8, 1, null);
		if (!water.isEmpty()) walk.to(Goals.at(water.getFirst()));
		else walk.to(Goals.away(5, mc.player.blockPosition()));
	}

	@Override
	public String finished(Minecraft mc, int ticks) {
		return fireReason(mc) == null ? "done" : null;
	}

	@Override
	public Ending end(Minecraft mc, String how) {
		return Ending.resume("seek_water_or_leave_fire");
	}

	/**
	 * 著火時有沒有事可做(S9.1)：站在成片火或打不到的火裡就走開，附近 8 格有水就去泡水；
	 * 站在可就地打滅的小撮火上直接打滅，不搶占任務或自衛；都沒有的話跑也沒用(例如地獄被烈焰使者火球打中)，等火自己熄。
	 */
	private String fireReason(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (!p.isOnFire() || p.isInWater() || p.isInLava() || p.hasEffect(MobEffects.FIRE_RESISTANCE)) return null;
		BlockPos feet = p.blockPosition();
		boolean inFire = HazardScan.isFire(mc.level, feet) || HazardScan.isFire(mc.level, feet.below());
		if (inFire && !HazardScan.allTouchingFiresExtinguishable(mc, canSnuff)) return "on_fire in_fire";
		if (Reflexes.waterWorks(mc) && !BlockScan.scan(mc, List.of(Blocks.WATER), 8, 1, null).isEmpty()) return "on_fire water_near";
		return null;
	}
}
