package blockagent.game.reflex;

import java.util.function.LongSupplier;
import java.util.function.BooleanSupplier;
import blockagent.game.scan.BurnEdges;
import blockagent.game.nav.Walk;
import blockagent.core.combat.DragonPolicy;
import blockagent.core.world.Hazards;
import blockagent.game.combat.DragonFight;
import blockagent.game.nav.Goals;
import blockagent.game.scan.HazardScan;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** 終界龍：站在龍息雲、預測的噴火範圍或龍身會碰到的地方，就走到離雲邊夠遠、碰不到龍身的落腳點。 */
final class BreathAvoidReflex implements Reflex {
	private static final int DRAGON_LEAD_TICKS = 4;
	private static final int DRAGON_ESCAPE_STEPS = 12;

	private record DragonZones(List<DragonPolicy.Cloud> clouds, DragonPolicy.Parts parts, boolean flying, Vec3 lead) {
		double edge(Vec3 feet) {
			return HazardScan.breathEdge(feet, clouds);
		}

		boolean touches(Vec3 feet) {
			return parts != null && (Hazards.dragonTouches(feet.x, feet.y, feet.z, parts, flying)
				|| Hazards.dragonTouches(feet.x - lead.x, feet.y - lead.y, feet.z - lead.z, parts, flying));
		}

		boolean safeFoothold(Vec3 feet) {
			return !touches(feet) && edge(feet) >= Hazards.BREATH_FOOTHOLD;
		}
	}

	private record EscapeStep(BlockPos feet, int steps) {
	}

	private final Walk walk;
	private final BurnEdges burnEdges;
	private final BooleanSupplier taskDodgesDragon;
	private final LongSupplier clock;
	/** 挑到的落腳點寫進行動記錄(只在換了落腳點時寫)。 */
	private final java.util.function.Consumer<String> note;

	private BlockPos breathTarget;
	private String lastNote;
	private DragonZones dragonZones;
	private long dragonZonesTick = Long.MIN_VALUE;
	private boolean dragonZonesHunting;

	BreathAvoidReflex(Walk walk, BurnEdges burnEdges, BooleanSupplier taskDodgesDragon, LongSupplier clock,
		java.util.function.Consumer<String> note) {
		this.walk = walk;
		this.burnEdges = burnEdges;
		this.taskDodgesDragon = taskDodgesDragon;
		this.clock = clock;
		this.note = note;
	}

	@Override
	public String trigger(Minecraft mc, Reflexes.Kind active) {
		var zones = dragonZones(mc);
		if (zones.edge(HazardScan.standingPos(mc.player)) < 0) return "in_dragon_breath";
		if (zones.touches(mc.player.position())) return "near_dragon_parts";
		return null;
	}

	@Override
	public void begin(Minecraft mc, long taskId) {
		leave(mc);
	}

	@Override
	public String finished(Minecraft mc, int ticks) {
		LocalPlayer p = mc.player;
		var zones = dragonZones(mc);
		double edge = zones.edge(HazardScan.standingPos(p));
		boolean clear = !zones.touches(p.position()) && edge >= Hazards.BREATH_CLEAR && (edge >= Hazards.BREATH_FOOTHOLD || !walk.active());
		return clear ? "done" : null;
	}

	@Override
	public String act(Minecraft mc, int activeTicks) {
		// 雲在變大：走向的落腳點離雲邊不到 1.5 了，或沒在走，就用當下的半徑重挑
		boolean stale = breathTarget != null && !dragonZones(mc).safeFoothold(Vec3.atBottomCenterOf(breathTarget));
		if (stale) walk.halt();
		if (stale || (!walk.active() && activeTicks % 5 == 0)) leave(mc);
		return null;
	}

	@Override
	public Ending end(Minecraft mc, String how) {
		lastNote = null;
		return Ending.resume("evade_dragon_hazard");
	}

	private DragonZones dragonZones(Minecraft mc) {
		// 打龍交戰期間由任務自行處理龍身走位(打倒後等出口門期間交回反射)；龍息撤離可搶佔任何任務。
		boolean hunting = taskDodgesDragon.getAsBoolean();
		long now = clock.getAsLong();
		if (dragonZonesTick == now && dragonZonesHunting == hunting) return dragonZones;
		dragonZonesTick = now;
		dragonZonesHunting = hunting;
		var clouds = burnEdges.clouds();
		EnderDragon dragon = hunting || mc.level.dimension() != Level.END ? null : DragonFight.findDragon(mc.level);
		if (dragon == null) return dragonZones = new DragonZones(clouds, null, false, Vec3.ZERO);
		boolean flying = HazardScan.dragonFlying(dragon);
		Vec3 lead = flying ? dragon.position().subtract(dragon.xo, dragon.yo, dragon.zo).scale(DRAGON_LEAD_TICKS) : Vec3.ZERO;
		// 原版停棲時翅膀仍有擊退，靠近虛空也要避開。
		boolean wings = flying || HazardScan.voidDistance(mc.player, mc.player.getX(), mc.player.getZ()) < Hazards.VOID_MARGIN;
		return dragonZones = new DragonZones(clouds, HazardScan.dragonParts(dragon), wings, lead);
	}

	private void leave(Minecraft mc) {
		LocalPlayer p = mc.player;
		var zones = dragonZones(mc);
		BlockPos start = BlockPos.containing(HazardScan.standingPos(p)), best = null;
		double bestScore = Double.POSITIVE_INFINITY;
		var terrain = HazardScan.terrain(mc.level);
		var seen = new HashSet<BlockPos>();
		var queue = new ArrayDeque<EscapeStep>();
		seen.add(start);
		queue.add(new EscapeStep(start, 0));
		while (!queue.isEmpty()) {
			EscapeStep current = queue.removeFirst();
			int steps = current.steps();
			double travel = (double) steps * steps;
			if (travel >= bestScore) break;
			BlockPos from = current.feet();
			Vec3 here = Vec3.atBottomCenterOf(from);
			if (steps > 0 && zones.safeFoothold(here)) {
				double score = travel + Hazards.voidCost(HazardScan.voidDistance(p, here.x, here.z));
				if (score < bestScore) {
					best = from;
					bestScore = score;
				}
			}
			if (steps >= DRAGON_ESCAPE_STEPS) continue;
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos across = from.relative(side);
				for (int dy = -1; dy <= 1; dy++) {
					BlockPos dest = across.offset(0, dy, 0);
					if (seen.contains(dest) || Math.abs(dest.getY() - start.getY()) > 2) continue;
					if (!Hazards.standable(terrain, dest.getX(), dest.getY(), dest.getZ())
						|| HazardScan.burnTouches(mc.level, dest) || HazardScan.contactTouches(mc.level, dest)) continue;
					if (dy != 0) {
						BlockPos headroom = (dy > 0 ? from : dest).above(2);
						if (terrain.solid(headroom.getX(), headroom.getY(), headroom.getZ())) continue;
					}
					Vec3 there = Vec3.atBottomCenterOf(dest);
					if (Hazards.breathPathBlocked(here.x, here.y, here.z, there.x, there.y, there.z, zones.clouds(), true)) continue;
					seen.add(dest);
					queue.addLast(new EscapeStep(dest, steps + 1));
				}
			}
		}
		breathTarget = best;
		String chosen = "from=" + blockagent.game.Fmt.pos(start) + " to=" + (best == null ? "none" : blockagent.game.Fmt.pos(best))
			+ " edge=" + String.format(java.util.Locale.ROOT, "%.1f", zones.edge(HazardScan.standingPos(p)));
		if (!chosen.equals(lastNote)) note.accept(chosen);
		lastNote = chosen;
		if (best != null) walk.to(Goals.at(best));
	}
}
