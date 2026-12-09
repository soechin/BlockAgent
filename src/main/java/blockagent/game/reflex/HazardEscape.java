package blockagent.game.reflex;

import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalRunAway;
import blockagent.core.combat.CombatPolicy;
import blockagent.core.combat.DragonPolicy;
import blockagent.core.world.Hazards;
import blockagent.core.Survival;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Fmt;
import blockagent.game.scan.HazardScan;
import blockagent.game.Inv;
import blockagent.game.world.WaterFloat;
import blockagent.game.combat.Combat;
import blockagent.game.combat.DragonFight;
import blockagent.game.tasks.Moves;
import blockagent.game.tasks.Task;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * 環境災害反射協作者：負責溺水尋氣({@code DROWNING})、著火({@code ON_FIRE})、岩漿與火({@code LAVA_AVOID})、
 * 爆炸閃避({@code BLAST_AVOID})與終界龍息/龍身閃避({@code BREATH_AVOID})。
 */
final class HazardEscape {
	private static final int LAVA_SCAN_RADIUS = 4;
	private static final int LAVA_MAX_COLUMNS = 24;
	/** 找岩漿落腳點的範圍(水平)。 */
	private static final int LAVA_FOOTHOLD_SCAN = 8;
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

	private final Agent agent;

	private BlockPos breathTarget;
	private DragonZones dragonZones;
	private long dragonZonesTick = Long.MIN_VALUE;
	private boolean dragonZonesHunting;

	private int lavaIdleTicks;
	private int lavaStallTicks;
	private int lavaReplans;
	private Vec3 lavaProgressPos;
	private long lavaQuietUntil = Long.MIN_VALUE;

	HazardEscape(Agent agent) {
		this.agent = agent;
	}

	void resetEnabled() {
		lavaQuietUntil = 0;
	}

	void resetForBegin(Minecraft mc) {
		lavaIdleTicks = 0;
		lavaStallTicks = 0;
		lavaReplans = 0;
		lavaProgressPos = mc.player == null ? null : mc.player.position();
	}

	void stopAll() {
		lavaIdleTicks = 0;
		lavaStallTicks = 0;
		lavaReplans = 0;
		lavaProgressPos = null;
		lavaQuietUntil = Long.MIN_VALUE;
	}

	static boolean isFire(BlockState st) {
		return st.is(Blocks.FIRE) || st.is(Blocks.SOUL_FIRE);
	}

	/** 腳那格碰到岩漿或火(ARCHITECTURE §4.2：在裡面或相鄰 1 格，含斜角)。 */
	static boolean burnTouches(Minecraft mc) {
		return HazardScan.burnTouches(mc.level, mc.player.blockPosition());
	}

	/** 腳那格離岩漿或火夠遠，算離開(3 格內都沒有)。 */
	static boolean burnClear(Minecraft mc) {
		BlockPos f = mc.player.blockPosition();
		return Hazards.burnClear(HazardScan.burning(mc.level), f.getX(), f.getY(), f.getZ());
	}

	/**
	 * 著火時有沒有事可做(S9.1)：站在成片火或打不到的火裡就走開，附近 8 格有水就去泡水；
	 * 站在可就地打滅的小撮火上直接打滅，不搶占任務或自衛；都沒有的話跑也沒用(例如地獄被烈焰使者火球打中)，等火自己熄。
	 */
	String fireReason(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (!p.isOnFire() || p.isInWater() || p.isInLava() || p.hasEffect(MobEffects.FIRE_RESISTANCE)) return null;
		BlockPos feet = p.blockPosition();
		boolean inFire = isFire(mc.level.getBlockState(feet)) || isFire(mc.level.getBlockState(feet.below()));
		if (inFire && !HazardScan.allTouchingFiresExtinguishable(mc, agent)) return "on_fire in_fire";
		if (Reflexes.waterWorks(mc) && !Moves.scan(mc, List.of(Blocks.WATER), 8, 1, null).isEmpty()) return "on_fire water_near";
		return null;
	}

	String triggerLavaAvoid(Minecraft mc) {
		if (mc.player.isInLava()) return "in_lava";
		if (agent.tick() < lavaQuietUntil) return null;
		// 任務在跑時由 Baritone 尋路避開岩漿和火，只有真的掉進去才觸發；沒任務或任務暫停時，
		// 腳邊若是可打滅的小撮火直接打滅而不躲開，只有岩漿、成片的火或打不到時才觸發 lava_avoid(R79)
		if (!agent.tasks.hasRunningTask() && burnTouches(mc)) {
			if (HazardScan.allTouchingFiresExtinguishable(mc, agent)) return null;
			return "burn_adjacent";
		}
		return null;
	}

	/**
	 * 非戰鬥狀態下(待機或一般任務走路中)主動打滅腳邊或接下來路上的單格/小撮火，不中斷任務也不切換反射。
	 */
	void extinguishSmallFire(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null || p.isUsingItem()) return;
		List<BlockPos> candidates = HazardScan.allTouchingFiresExtinguishable(mc, agent)
			? HazardScan.touchingFires(mc.level, p.blockPosition())
			: HazardScan.upcomingPathFires(mc, agent);
		if (candidates.isEmpty()) return;
		BlockPos extinguished = HazardScan.extinguishOne(mc, agent, candidates, !Bari.busy());
		if (extinguished != null) {
			agent.log.log(ActionLog.Source.reflex, "extinguish_fire", Fmt.pos(extinguished));
		}
	}

	String triggerBlastAvoid(Minecraft mc) {
		double d = nearestLitTnt(mc);
		return Hazards.explosionTouches(Hazards.TNT_POWER, d) ? "lit_tnt dist=" + Combat.fmt(d) : null;
	}

	String triggerBreathAvoid(Minecraft mc) {
		var zones = dragonZones(mc);
		if (zones.edge(HazardScan.standingPos(mc.player)) < 0) return "in_dragon_breath";
		if (zones.touches(mc.player.position())) return "near_dragon_parts";
		return null;
	}

	void beginDrowning(Minecraft mc) {
		// 上方直通開放水面就直接按住空白鍵上浮；被冰面或方塊封住才找最近可達的岸邊/破口(SPEC S9.1)
		if (CombatPolicy.drowningAction(WaterFloat.hasOpenSurfaceAbove(mc.level, mc.player.blockPosition()))
			== CombatPolicy.DrowningAction.PATH_TO_AIR) {
			BlockPos air = findAirSpot(mc);
			if (air != null) Bari.path(new GoalBlock(air));
		}
	}

	void beginOnFire(Minecraft mc) {
		List<BlockPos> water = Moves.scan(mc, List.of(Blocks.WATER), 8, 1, null);
		if (!water.isEmpty()) Bari.path(new GoalBlock(water.getFirst()));
		else Bari.path(new GoalRunAway(5, mc.player.blockPosition()));
	}

	boolean doneBlastAvoid(Minecraft mc) {
		double d = nearestLitTnt(mc);
		return !Hazards.explosionTouches(Hazards.TNT_POWER, d) && (d >= blastFlee() || !Bari.busy());
	}

	boolean doneBreathAvoid(Minecraft mc) {
		LocalPlayer p = mc.player;
		var zones = dragonZones(mc);
		double edge = zones.edge(HazardScan.standingPos(p));
		return !zones.touches(p.position()) && edge >= Hazards.BREATH_CLEAR && (edge >= Hazards.BREATH_FOOTHOLD || !Bari.busy());
	}

	void actDrowning(Minecraft mc, int activeTicks) {
		LocalPlayer p = mc.player;
		if (CombatPolicy.drowningAction(WaterFloat.hasOpenSurfaceAbove(mc.level, p.blockPosition()))
			== CombatPolicy.DrowningAction.SWIM_UP) {
			if (Bari.busy()) Bari.stopAll();
			mc.options.keyJump.setDown(true);
		} else if (!Bari.busy()) {
			if (activeTicks % 20 == 0) {
				BlockPos air = findAirSpot(mc);
				if (air != null) {
					mc.options.keyJump.setDown(false);
					Bari.path(new GoalBlock(air));
					return;
				}
			}
			mc.options.keyJump.setDown(true);
		}
	}

	/** 執行一 tick 岩漿閃避；若需結束反射回傳結束原因，否則回傳 {@code null}。 */
	String actLavaAvoid(Minecraft mc) {
		LocalPlayer p = mc.player;
		boolean inLava = p.isInLava();
		mc.options.keyJump.setDown(inLava);
		boolean busy = Bari.busy();
		if (busy) {
			lavaIdleTicks = 0;
			if (lavaProgressPos == null || p.position().distanceToSqr(lavaProgressPos) > 0.25) {
				lavaProgressPos = p.position();
				lavaStallTicks = 0;
			} else {
				lavaStallTicks++;
			}
		} else {
			lavaIdleTicks++;
		}
		boolean lavaAdjacent = burnTouches(mc);
		return switch (CombatPolicy.lavaAvoidAction(inLava, lavaAdjacent, busy, lavaIdleTicks, lavaStallTicks, lavaReplans)) {
			case WAIT -> null;
			case REPLAN -> {
				if (busy) Bari.stopAll();
				lavaIdleTicks = 0;
				lavaStallTicks = 0;
				lavaProgressPos = p.position();
				lavaReplans++;
				planLavaAvoid(mc);
				yield null;
			}
			case MOVED_CLEAR -> "moved_clear";
			case NO_PATH -> "no_path";
		};
	}

	void actBlastAvoid(Minecraft mc, int activeTicks) {
		if (activeTicks % 10 == 0 || (!Bari.busy() && activeTicks % 4 == 0)) fleeBlast(mc);
	}

	void actBreathAvoid(Minecraft mc, int activeTicks) {
		// 雲在變大：走向的落腳點離雲邊不到 1.5 了，或沒在走，就用當下的半徑重挑
		boolean stale = breathTarget != null && !dragonZones(mc).safeFoothold(Vec3.atBottomCenterOf(breathTarget));
		if (stale) Bari.stopAll();
		if (stale || (!Bari.busy() && activeTicks % 5 == 0)) leaveBreath(mc);
	}

	void recordLavaQuiet() {
		lavaQuietUntil = agent.tick() + CombatPolicy.LAVA_QUIET_TICKS;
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

	/**
	 * 離開岩漿或火(ARCHITECTURE §4.2 會燒的方塊：碰到 1、算離開 3、挑落腳點 5)：走去周圍 8 格內站得住、5 格外(4 格內都沒有)的最近一格；
	 * 找不到(例如岩漿海旁)就往遠離周圍岩漿柱的方向跑 5 格。
	 */
	void planLavaAvoid(Minecraft mc) {
		BlockPos feet = mc.player.blockPosition(), best = null;
		double bestD = Double.MAX_VALUE;
		Hazards.Burning burning = HazardScan.burning(mc.level);
		for (BlockPos b : BlockPos.betweenClosed(feet.offset(-LAVA_FOOTHOLD_SCAN, -2, -LAVA_FOOTHOLD_SCAN), feet.offset(LAVA_FOOTHOLD_SCAN, 2, LAVA_FOOTHOLD_SCAN))) {
			double d = b.distSqr(feet);
			if (d >= bestD || !HazardScan.standable(mc.level, b) || !Hazards.burnFoothold(burning, b.getX(), b.getY(), b.getZ())) continue;
			best = b.immutable();
			bestD = d;
		}
		if (best != null) Bari.path(new GoalBlock(best));
		else Bari.path(new GoalRunAway(Hazards.BURN_FOOTHOLD, lavaEscapeTargets(mc, LAVA_SCAN_RADIUS, LAVA_MAX_COLUMNS)));
	}

	/** 收集周圍岩漿的水平座標(依 (x,z) 去重並取最近的 maxColumns 柱)，避免 GoalRunAway 在大岩漿海重複掃描同柱或過多格。 */
	private BlockPos[] lavaEscapeTargets(Minecraft mc, int radius, int maxColumns) {
		BlockPos f = mc.player.blockPosition();
		Map<Long, BlockPos> byColumn = new HashMap<>();
		for (BlockPos b : BlockPos.betweenClosed(f.offset(-radius, -1, -radius), f.offset(radius, 1, radius))) {
			if (!HazardScan.burns(mc.level.getBlockState(b))) continue;
			long key = (((long) b.getX()) << 32) ^ (b.getZ() & 0xffffffffL);
			byColumn.putIfAbsent(key, new BlockPos(b.getX(), f.getY(), b.getZ()));
		}
		if (byColumn.isEmpty()) return new BlockPos[]{f};
		List<BlockPos> cols = new ArrayList<>(byColumn.values());
		cols.sort(Comparator.comparingDouble(pos -> pos.distSqr(f)));
		if (cols.size() > maxColumns) cols = cols.subList(0, maxColumns);
		return cols.toArray(new BlockPos[0]);
	}

	/** 跑開的距離：爆炸範圍(威力 × 2，TNT 8 格)外再多 2 格，同躲膨脹的苦力怕(Combat.avoidExplosion)。 */
	private static double blastFlee() {
		return Math.ceil(2 * Hazards.TNT_POWER) + 2;
	}

	/** 點燃的 TNT(PrimedTnt；威力照原版預設 4)離腳最近多遠，跑開距離內沒有回傳正無限大。 */
	private static double nearestLitTnt(Minecraft mc) {
		LocalPlayer p = mc.player;
		double best = Double.POSITIVE_INFINITY, range = blastFlee();
		for (PrimedTnt t : mc.level.getEntitiesOfClass(PrimedTnt.class, p.getBoundingBox().inflate(range), Entity::isAlive)) {
			double d = t.position().distanceTo(p.position());
			if (d <= range) best = Math.min(best, d);
		}
		return best;
	}

	/**
	 * 往遠離所有點燃的 TNT 的方向跑到範圍外 2 格；若最短引信已來不及跑出 8 格爆炸半徑(例如連鎖點燃的短引信 TNT)，
	 * 以 {@link HazardScan#explosionDamageAt}(內含 {@code getSeenPercent})在可達距離內優先挑能靠方塊遮擋降傷的掩體格。
	 */
	void fleeBlast(Minecraft mc) {
		LocalPlayer p = mc.player;
		double range = blastFlee();
		List<PrimedTnt> tnts = new ArrayList<>();
		List<BlockPos> from = new ArrayList<>();
		double minDist = Double.POSITIVE_INFINITY;
		int minFuse = Integer.MAX_VALUE;
		for (PrimedTnt t : mc.level.getEntitiesOfClass(PrimedTnt.class, p.getBoundingBox().inflate(range), Entity::isAlive)) {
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
				Bari.path(new GoalBlock(cover));
				return;
			}
		}
		Bari.path(new GoalRunAway(range, from.toArray(new BlockPos[0])));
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

	private DragonZones dragonZones(Minecraft mc) {
		// 打龍交戰期間由任務自行處理龍身走位(打倒後等出口門期間交回反射)；龍息撤離可搶佔任何任務。
		Task running = agent.tasks.runningTask();
		boolean hunting = running != null && running.handlesDragonBody();
		long now = agent.tick();
		if (dragonZonesTick == now && dragonZonesHunting == hunting) return dragonZones;
		dragonZonesTick = now;
		dragonZonesHunting = hunting;
		var clouds = agent.burnEdges.clouds();
		EnderDragon dragon = hunting || mc.level.dimension() != Level.END ? null : DragonFight.findDragon(mc.level);
		if (dragon == null) return dragonZones = new DragonZones(clouds, null, false, Vec3.ZERO);
		boolean flying = HazardScan.dragonFlying(dragon);
		Vec3 lead = flying ? dragon.position().subtract(dragon.xo, dragon.yo, dragon.zo).scale(DRAGON_LEAD_TICKS) : Vec3.ZERO;
		// 原版停棲時翅膀仍有擊退，靠近虛空也要避開。
		boolean wings = flying || HazardScan.voidDistance(mc.player, mc.player.getX(), mc.player.getZ()) < Hazards.VOID_MARGIN;
		return dragonZones = new DragonZones(clouds, HazardScan.dragonParts(dragon), wings, lead);
	}

	void leaveBreath(Minecraft mc) {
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
		if (best != null) Bari.path(new GoalBlock(best));
	}
}
