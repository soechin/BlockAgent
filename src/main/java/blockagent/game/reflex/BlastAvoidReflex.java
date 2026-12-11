package blockagent.game.reflex;

import blockagent.game.nav.Walk;
import blockagent.core.Survival;
import blockagent.core.world.Hazards;
import blockagent.game.Inv;
import blockagent.game.combat.Combat;
import blockagent.game.nav.Goals;
import blockagent.game.scan.HazardScan;
import blockagent.game.scan.Sense;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.phys.AABB;

/** 爆炸：範圍內有點燃的 TNT 就跑到範圍外，引信太短跑不出去就近找掩體。 */
final class BlastAvoidReflex implements Reflex {
	private final Walk walk;

	BlastAvoidReflex(Walk walk) {
		this.walk = walk;
	}

	@Override
	public String trigger(Minecraft mc, Reflexes.Kind active) {
		double d = nearestLitTnt(mc);
		return Hazards.explosionTouches(Hazards.TNT_POWER, d) ? "lit_tnt dist=" + Combat.fmt(d) : null;
	}

	@Override
	public void begin(Minecraft mc, long taskId) {
		flee(mc);
	}

	@Override
	public String finished(Minecraft mc, int ticks) {
		double d = nearestLitTnt(mc);
		return !Hazards.explosionTouches(Hazards.TNT_POWER, d) && (d >= blastFlee() || !walk.active()) ? "done" : null;
	}

	@Override
	public String act(Minecraft mc, int activeTicks) {
		if (activeTicks % 10 == 0 || (!walk.active() && activeTicks % 4 == 0)) flee(mc);
		return null;
	}

	@Override
	public Ending end(Minecraft mc, String how) {
		return Ending.resume("run_from_lit_tnt");
	}

	/** 跑開的距離：爆炸範圍(威力 × 2，TNT 8 格)外再多 2 格，同躲膨脹的苦力怕(Combat.avoidExplosion)。 */
	private static double blastFlee() {
		return Math.ceil(2 * Hazards.TNT_POWER) + 2;
	}

	/** 點燃的 TNT(PrimedTnt；威力照原版預設 4)離腳最近多遠，跑開距離內沒有回傳正無限大。 */
	private static double nearestLitTnt(Minecraft mc) {
		LocalPlayer p = mc.player;
		double best = Double.POSITIVE_INFINITY, range = blastFlee();
		for (PrimedTnt t : Sense.now(mc).around(PrimedTnt.class, range, Entity::isAlive)) {
			double d = t.position().distanceTo(p.position());
			if (d <= range) best = Math.min(best, d);
		}
		return best;
	}

	/**
	 * 往遠離所有點燃的 TNT 的方向跑到範圍外 2 格；若最短引信已來不及跑出 8 格爆炸半徑(例如連鎖點燃的短引信 TNT)，
	 * 以 {@link HazardScan#explosionDamageAt}(內含 {@code getSeenPercent})在可達距離內優先挑能靠方塊遮擋降傷的掩體格。
	 */
	private void flee(Minecraft mc) {
		LocalPlayer p = mc.player;
		double range = blastFlee();
		List<PrimedTnt> tnts = new ArrayList<>();
		List<BlockPos> from = new ArrayList<>();
		double minDist = Double.POSITIVE_INFINITY;
		int minFuse = Integer.MAX_VALUE;
		for (PrimedTnt t : Sense.now(mc).around(PrimedTnt.class, range, Entity::isAlive)) {
			double d = t.position().distanceTo(p.position());
			if (d > range) continue;
			tnts.add(t);
			from.add(t.blockPosition());
			minDist = Math.min(minDist, d);
			minFuse = Math.min(minFuse, t.getFuse());
		}
		if (tnts.isEmpty()) return;
		double needed = Math.max(0, 2 * Hazards.TNT_POWER - minDist);
		double canRun = Survival.SPRINT_SPEED * Math.max(0, minFuse - 4);
		if (needed > canRun) {
			BlockPos cover = bestBlastCover(mc, tnts, Math.max(2, (int) Math.ceil(canRun) + 2));
			if (cover != null && !cover.equals(p.blockPosition())) {
				walk.to(Goals.at(cover));
				return;
			}
		}
		walk.to(Goals.away(range, from.toArray(new BlockPos[0])));
	}

	private BlockPos bestBlastCover(Minecraft mc, List<PrimedTnt> tnts, int radius) {
		LocalPlayer p = mc.player;
		BlockPos feet = p.blockPosition();
		int blastEpf = Inv.wornProtection(p).epf(Survival.DamageKind.EXPLOSION);
		double hereDmg = totalBlastDamage(mc, tnts, p.getBoundingBox(), p, blastEpf);
		if (hereDmg <= 0) return null;
		double bestDmg = hereDmg - 1.0;
		double bestDistSq = Double.MAX_VALUE;
		BlockPos best = null;
		double halfW = p.getBbWidth() / 2.0, height = p.getBbHeight();
		for (BlockPos b : BlockPos.betweenClosed(feet.offset(-radius, -1, -radius), feet.offset(radius, 1, radius))) {
			double dSq = b.distSqr(feet);
			if (dSq > (double) radius * radius || !HazardScan.standable(mc.level, b) || HazardScan.burnTouches(mc.level, b)) continue;
			AABB box = new AABB(b.getX() + 0.5 - halfW, b.getY(), b.getZ() + 0.5 - halfW,
				b.getX() + 0.5 + halfW, b.getY() + height, b.getZ() + 0.5 + halfW);
			double dmg = totalBlastDamage(mc, tnts, box, p, blastEpf);
			if (dmg < bestDmg - 0.1 || (Math.abs(dmg - bestDmg) <= 0.1 && dSq < bestDistSq)) {
				bestDmg = dmg;
				bestDistSq = dSq;
				best = b.immutable();
			}
		}
		return best;
	}

	private static double totalBlastDamage(Minecraft mc, List<PrimedTnt> tnts, AABB box, LocalPlayer p, int blastEpf) {
		double sum = 0;
		for (PrimedTnt t : tnts) {
			sum += HazardScan.explosionDamageAt(mc.level, t.position(), Hazards.TNT_POWER, box, p, blastEpf);
		}
		return sum;
	}
}
