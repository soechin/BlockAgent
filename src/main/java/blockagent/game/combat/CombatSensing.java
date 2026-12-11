package blockagent.game.combat;

import net.minecraft.world.entity.monster.Ravager;
import net.minecraft.world.entity.Mob;
import blockagent.core.combat.Targeting;
import blockagent.core.combat.Incoming;
import blockagent.game.scan.BlazeWatch;
import blockagent.game.scan.WorldSnapshot;
import blockagent.game.scan.Sighting;
import blockagent.game.scan.HazardScan;
import blockagent.core.combat.CombatPolicy;
import blockagent.core.combat.CombatPolicy.ThreatKind;
import blockagent.core.world.Hazards;
import blockagent.core.Survival;
import blockagent.game.Agent;
import blockagent.game.Inv;
import blockagent.game.world.RuleGuard;
import blockagent.game.scan.SurvivalScan;
import blockagent.mixin.SpellcasterIllagerAccessor;
import blockagent.game.scan.Threats;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.util.Mth;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.entity.monster.illager.Evoker;
import net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
import net.minecraft.world.entity.projectile.EvokerFangs;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ShulkerBullet;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 戰鬥感測與威脅掃描工具(無狀態)：
 * 集中處理目標挑選、戰力評估、周圍威脅/射手/近戰壓力計算、苦力怕膨脹偵測與地形檢查。
 */
final class CombatSensing {
	/** 困難難度被近戰怪貼著或同時有兩個以上射手時，面前的射手也只算擋得住一半(盾要輪流朝向)。 */
	private static final double SPLIT_GUARD_SHARE = 0.5;
	/** 尖牙的咬合範圍比包圍盒寬一點(水平各多算這麼多)。 */
	private static final double FANG_MARGIN = 0.2;

	private CombatSensing() {
	}

	/**
	 * 16 格內最該處理的怪物；沒有回傳 null。只看自己和怪物，不看其他玩家(S4.7)。
	 * 除了要避開的，都要看得到才算(H8：隔著牆的怪物打不到，觸發了只會每隔幾秒打斷任務)。
	 * 不是敵對生物、但剛打過自己的(狼、蜜蜂、鐵傀儡…)也算，受保護的寵物除外。終界龍不挑(S4.2o：只由 hunt(target=ender_dragon) 處理)。
	 */
	static Combat.Threat pickThreat(Minecraft mc, Agent a, Predicate<Entity> ignore) {
		List<Combat.Rival> seen = survey(mc, a, ignore);
		List<Targeting.Rival> scores = new ArrayList<>();
		for (Combat.Rival r : seen) scores.add(r.score());
		Targeting.Rival best = Targeting.mostUrgent(scores, Inv.bestWeapon(mc.player, s -> true).damage());
		if (best == null) return null;
		Combat.Rival pick = seen.get(scores.indexOf(best));
		return new Combat.Threat(pick.entity(), best.priority(), pick.why());
	}

	/**
	 * 這個 tick 附近每一隻可能要處理的怪與牠的威脅評分({@link Targeting#targetPriority})：挑第一個對象、戰鬥中換目標都讀這一份。
	 * 16 格內的敵對生物與剛打過自己的，加上射程比 16 格遠而且打得到自己的；{@code ignore} 說不算的不列。
	 */
	static List<Combat.Rival> survey(Minecraft mc, Agent a, Predicate<Entity> ignore) {
		LocalPlayer p = mc.player;
		WorldSnapshot snapshot = Sense.now(mc);
		Entity attacker = snapshot.attacker();
		boolean bow = Bow.ready(p);
		List<Combat.Rival> out = new ArrayList<>();
		List<Entity> candidates = new ArrayList<>(snapshot.around(Combat.TRIGGER_RANGE, e -> e instanceof LivingEntity && e.isAlive() && !(e instanceof EnderDragon)
				&& (e instanceof Enemy || (e == attacker && !RuleGuard.isProtectedEntity(e)))));
		// 射程比 16 格遠的怪(地獄幽靈、烈焰使者、旋風人、界伏蚌)：在牠打得到自己的距離內就要處理
		for (Entity e : snapshot.around(Threats.MAX_RANGE, e -> e instanceof LivingEntity && e instanceof Enemy && e.isAlive() && !(e instanceof EnderDragon) && Threats.attackRange(e) > Combat.TRIGGER_RANGE)) {
			if (!candidates.contains(e)) candidates.add(e);
		}
		// 丟出投射物正朝自己飛來的怪，就算正在攻擊(界伏蚌子彈、剛射出的箭)：不等被打中才反應
		Set<Entity> shootingAtMe = new HashSet<>();
		for (Entity pr : snapshot.around(ShieldGuard.PROJECTILE_RANGE, x -> x instanceof Projectile && x.isAlive())) {
			Entity owner = ((Projectile) pr).getOwner();
			if (owner == null || owner == p) continue;
			if (pr instanceof ShulkerBullet
				|| pr.getDeltaMovement().dot(p.position().subtract(pr.position())) > 0) shootingAtMe.add(owner);
		}
		for (Entity e : candidates) {
			LivingEntity le = (LivingEntity) e;
			Sighting sighting = snapshot.sighting(e);
			double d = sighting.distance();
			if (d > Threats.attackRange(e) || ignore.test(e)) continue;
			boolean hurtMe = sighting.hurtMe();
			boolean los = sighting.visible();
			var kind = sighting.kind(bow);
			Vec3 toPlayer = p.position().subtract(e.position());
			boolean approaching = e.position().subtract(e.xo, e.yo, e.zo).dot(toPlayer) > 0 || e.getDeltaMovement().dot(toPlayer) > 0;
			boolean angry = Threats.angry(e) || shootingAtMe.contains(e);
			boolean swelling = e instanceof Creeper c && c.getSwellDir() > 0;
			boolean canAnswer = kind == ThreatKind.MELEE && hurtMe && d > Combat.MELEE_RANGE && bow && Bow.canShoot(e);
			boolean fastChaser = (kind == ThreatKind.MELEE || kind == ThreatKind.NEUTRAL) && SurvivalScan.isFastChaser(p, le, d);
			int priority = Targeting.targetPriority(kind, new Targeting.ThreatSignals(d, los, hurtMe, angry, approaching, swelling,
				e instanceof Ghast, canAnswer, fastChaser), Combat.MELEE_RANGE);
			String reason = switch (kind) {
				case EXPLODER -> swelling ? "swelling" : "approaching";
				case AVOID -> e instanceof Ghast ? "targeting_you" : "to_avoid";
				case RANGED -> le.isUsingItem() ? "aiming_bow" : "targeting_you";
				case NEUTRAL -> "angry";
				case MELEE -> "close";
			};
			out.add(new Combat.Rival(le, new Targeting.Rival(e.getId(), priority, d, le.getHealth(),
				kind == ThreatKind.MELEE || kind == ThreatKind.NEUTRAL), Combat.id(e) + " " + reason + " dist=" + Combat.fmt(d)));
		}
		return out;
	}

	/** 勝算用：stopHp 是現在的停手線({@link SurvivalScan#stopHp})，打完要留這麼多血。 */
	static CombatPolicy.Fighter assess(LocalPlayer p, double stopHp) {
		Inv.Weapon w = Inv.bestWeapon(p, s -> true);
		return new CombatPolicy.Fighter((float) SurvivalScan.hp(p), w.damage(), w.interval(), Inv.wornArmor(p), canUseShield(p), Bow.ready(p),
			Inv.hasFood(p), !p.isInLiquid() && !p.onClimbable(), SurvivalScan.difficulty(p), Inv.armorToughness(p), stopHp, Inv.wornProtection(p));
	}

	static boolean hardDifficulty(LocalPlayer player) {
		return player.level().getLevelData().getDifficulty() == Difficulty.HARD;
	}

	/** 副手已有未冷卻盾牌，或開戰時能把背包裡的未冷卻盾牌換上副手(副手不是不死圖騰且沒開其他容器)。 */
	private static boolean canUseShield(LocalPlayer p) {
		if (ShieldGuard.hasShield(p)) return true;
		if (p.getOffhandItem().is(Items.TOTEM_OF_UNDYING) || p.containerMenu != p.inventoryMenu) return false;
		return Inv.find(p, s -> s.has(DataComponents.BLOCKS_ATTACKS) && !p.getCooldowns().isOnCooldown(s)) >= 0;
	}

	/** 自己還要幾 tick 才能全力出手(冷卻到 0.9)。 */
	static int cooldownTicks(LocalPlayer p) {
		float s = p.getAttackStrengthScale(0);
		if (s >= CombatPolicy.READY_SWING) return 0;
		return (int) Math.ceil((CombatPolicy.READY_SWING - s) * p.getCurrentItemAttackStrengthDelay());
	}

	/** 目標會不會還手：怪物、剛打過自己的、已經被激怒的才算；主動去打的溫馴動物不必防。 */
	private static boolean fightsBack(Entity e, Entity attacker) {
		return e instanceof Enemy || e == attacker || Threats.angry(e);
	}

	/** 站位要看的怪：16 格內的威脅加上目標；會飛的近戰怪(幻翼、惱鬼)追不到也躲不掉，不算。 */
	static List<Footwork.Foe> foes(Minecraft mc, Agent agent, LivingEntity target) {
		WorldSnapshot snapshot = Sense.now(mc);
		Entity attacker = snapshot.attacker();
		List<Footwork.Foe> out = new ArrayList<>();
		for (Entity e : threats(mc, target, Combat.TRIGGER_RANGE)) {
			if (!(e instanceof LivingEntity le) || e == target && !fightsBack(e, attacker)) continue;
			ThreatKind k = snapshot.sighting(e).kind();
			boolean melee = k != ThreatKind.RANGED && k != ThreatKind.AVOID;
			if (k == ThreatKind.AVOID || melee && Threats.flying(e)) continue;
			out.add(new Footwork.Foe(le, melee, Footwork.speedOf(le), melee ? agent.swingWatch.readyIn(le, agent.tick()) : -1));
		}
		return out;
	}

	/**
	 * 這 tick 的來襲時間表：{@code guard} 看到的遠程攻擊，加上 16 格內每隻會打過來的怪最快幾 tick 打得到站在原地的自己。
	 * 走過來的怪高低差超過 3 格就走不到，不上表；會飛的另算一種({@link Incoming.Kind#DIVE})。
	 */
	static Incoming incoming(Minecraft mc, Agent agent, LivingEntity target, ShieldGuard guard) {
		LocalPlayer p = mc.player;
		WorldSnapshot snapshot = Sense.now(mc);
		Entity attacker = snapshot.attacker();
		List<Incoming.Hit> hits = new ArrayList<>(guard.hits());
		for (Entity e : threats(mc, target, Combat.TRIGGER_RANGE)) {
			if (!(e instanceof LivingEntity le) || e == target && !fightsBack(e, attacker)) continue;
			ThreatKind k = snapshot.sighting(e).kind();
			if (k == ThreatKind.RANGED || k == ThreatKind.AVOID) continue;
			boolean flying = Threats.flying(e);
			if (!flying && Math.abs(e.getY() - p.getY()) > Footwork.SAME_LEVEL) continue;
			Footwork.Foe foe = new Footwork.Foe(le, true, flying ? Footwork.flyingPursuitSpeed(le) : Footwork.speedOf(le),
				agent.swingWatch.readyIn(le, agent.tick()));
			Incoming.Kind kind = k == ThreatKind.EXPLODER ? Incoming.Kind.BLAST : flying ? Incoming.Kind.DIVE : Incoming.Kind.MELEE;
			hits.add(new Incoming.Hit(e.getId(), kind, Footwork.arriveTicks(foe, p.position(), p), false)
				.from(e.getX() - p.getX(), e.getZ() - p.getZ())
				.blockable(kind == Incoming.Kind.MELEE && swingBlockable(le, agent))
				.ignites(e.isOnFire()));
		}
		return Incoming.of(hits);
	}

	/** 這隻走過來的近戰怪是不是「看牠揮手就知道何時該舉盾」的：用身體撞的、暈眩中的劫毀獸、貼著很久都不揮手的不是。 */
	private static boolean swingBlockable(LivingEntity e, Agent agent) {
		return e instanceof Mob && !Threats.bodySlams(e) && !(e instanceof Ravager r && r.getStunnedTick() > 0)
			&& !agent.swingWatch.silent(e);
	}

	/** 近身({@link Targeting#NEARBY})、除了目前交戰目標的即時近戰威脅(未衝鋒且未貼身的懸停惱鬼不計入即時 DPS)。 */
	static List<CombatPolicy.MeleeThreat> meleeThreatsNear(Minecraft mc, Agent agent, LivingEntity target) {
		LocalPlayer p = mc.player;
		List<CombatPolicy.MeleeThreat> out = new ArrayList<>();
		for (Sighting sighting : Sense.now(mc).threats(Targeting.NEARBY)) {
			Entity e = sighting.entity();
			ThreatKind k = sighting.kind();
			if (e != target && sighting.distance() <= Targeting.NEARBY && k != ThreatKind.RANGED && k != ThreatKind.AVOID
				&& CombatPolicy.isActiveMeleeThreat(e instanceof Vex, e instanceof Vex v && v.isCharging(), inMobReach(e, p, Combat.REACH_SLACK))) {
				out.add(CombatPolicy.meleeThreatOf(Combat.id(e), SurvivalScan.meleeHit(e, Combat.id(e))));
			}
		}
		return out;
	}

	/**
	 * 6 格內可見、當下可反擊的近戰怪(地面近戰怪或正在衝鋒/貼身的惱鬼，不含苦力怕與其他高空飛行怪)，
	 * 依距離由近到遠排序；供追遠程怪被近戰拖累時優先評估是否先清近戰怪再回頭打遠程目標。
	 */
	static List<LivingEntity> nearbyActiveMelee(Minecraft mc, Agent agent, LivingEntity exclude) {
		LocalPlayer p = mc.player;
		List<LivingEntity> out = new ArrayList<>();
		for (Sighting sighting : Sense.now(mc).threats(Survival.MELEE_RANGE)) {
			Entity e = sighting.entity();
			if (!(e instanceof LivingEntity le) || e == exclude || e instanceof Creeper) continue;
			if (Threats.flying(e) && !(e instanceof Vex)) continue;
			ThreatKind k = sighting.kind();
			if (sighting.distance() <= Survival.MELEE_RANGE && k != ThreatKind.RANGED && k != ThreatKind.AVOID && sighting.visible()
				&& CombatPolicy.isActiveMeleeThreat(e instanceof Vex, e instanceof Vex v && v.isCharging(), inMobReach(e, p, Combat.REACH_SLACK))) {
				out.add(le);
			}
		}
		out.sort(java.util.Comparator.comparingDouble(e -> e.distanceToSqr(p)));
		return out;
	}

	/** range 格內的威脅(包含目標)。 */
	static List<Entity> threats(Minecraft mc, LivingEntity target, double range) {
		WorldSnapshot snapshot = Sense.now(mc);
		List<Entity> out = new ArrayList<>();
		for (Entity e : snapshot.around(range, e -> e == target || snapshot.sighting(e).threat())) {
			if (e.isAlive() && snapshot.sighting(e).distance() <= range) out.add(e);
		}
		return out;
	}

	static double nearestThreat(Minecraft mc, Agent agent, LivingEntity target, double range) {
		double best = Double.MAX_VALUE;
		for (Entity e : threats(mc, target, range)) best = Math.min(best, Sense.now(mc).sighting(e).distance());
		return best;
	}

	static double nearestThreatTo(Minecraft mc, Agent agent, LivingEntity target, BlockPos spot) {
		Vec3 center = Vec3.atBottomCenterOf(spot);
		double best = Double.MAX_VALUE;
		for (Entity e : threats(mc, target, Combat.FLEE_RANGE)) best = Math.min(best, center.distanceTo(e.position()));
		return best;
	}

	static double nearestMelee(Minecraft mc, Agent agent, LivingEntity target) {
		double best = Double.MAX_VALUE;
		WorldSnapshot snapshot = Sense.now(mc);
		for (Entity e : threats(mc, target, Combat.MELEE_RANGE)) {
			if (snapshot.sighting(e).kind() != ThreatKind.RANGED) best = Math.min(best, snapshot.sighting(e).distance());
		}
		return best;
	}

	/** 苦力怕的爆炸範圍(威力 × 2)：一般 6、充能 12(Hazards，26.3 javap Creeper.explodeCreeper)。 */
	static double explosionRange(Creeper c) {
		return 2 * (c.isPowered() ? Hazards.CHARGED_CREEPER_POWER : Hazards.CREEPER_POWER);
	}

	/** 正在膨脹、自己在牠爆炸範圍內({@link Hazards#explosionTouches})的最近一隻苦力怕。 */
	static Creeper nearestSwellingCreeper(Minecraft mc) {
		LocalPlayer p = mc.player;
		Creeper nearest = null;
		double best = Double.MAX_VALUE;
		for (Entity e : Sense.now(mc).around(2 * Hazards.CHARGED_CREEPER_POWER, x -> x instanceof Creeper c
			&& c.isAlive() && c.getSwellDir() > 0)) {
			Creeper c = (Creeper) e;
			double distance = e.distanceTo(p);
			if (Hazards.explosionTouches(c.isPowered() ? Hazards.CHARGED_CREEPER_POWER : Hazards.CREEPER_POWER, distance) && distance < best) {
				best = distance;
				nearest = c;
			}
		}
		return nearest;
	}

	static boolean anyThreatSees(Minecraft mc, Agent agent, LivingEntity target) {
		for (Entity e : threats(mc, target, Combat.TRIGGER_RANGE)) if (Sense.now(mc).sighting(e).visible()) return true;
		return false;
	}

	/** 在射程內看得到自己的遠程怪；16 格外的(烈焰使者等)要正在攻擊或打過自己才算。 */
	static List<LivingEntity> archersSeeingMe(Minecraft mc, Agent agent, LivingEntity target) {
		List<LivingEntity> out = new ArrayList<>();
		WorldSnapshot snapshot = Sense.now(mc);
		for (Entity e : threats(mc, target, Threats.MAX_RANGE)) {
			Sighting sighting = snapshot.sighting(e);
			double d = sighting.distance();
			if (d > Threats.attackRange(e) || (d > Combat.TRIGGER_RANGE && e != target && !sighting.hurtMe() && !Threats.angry(e))) continue;
			if (e instanceof LivingEntity le && sighting.kind(true) == ThreatKind.RANGED && sighting.visible()) out.add(le);
		}
		return out;
	}

	/**
	 * 以每 2 秒一發的射手為單位；困難骷髏每秒一箭。困難混戰在揮劍或轉向時會露出空檔，正面射手仍算半數。
	 */
	static double rangedPressure(Minecraft mc, LivingEntity target, List<LivingEntity> archers,
								 CombatPolicy.Fighter me, boolean shield, boolean meleeClose) {
		LocalPlayer p = mc.player;
		Vec3 facing = target.position().subtract(p.position()).multiply(1, 0, 1);
		double pressure = 0;
		for (LivingEntity a : archers) {
			double rate = a instanceof AbstractSkeleton ? me.difficulty().skeletonRate() : 1;
			int power = Inv.enchantLevel(SurvivalScan.bowInHand(a), "power");
			if (power > 0) rate *= Survival.bowHit(power) / Survival.ARROW_HIT;
			if (!shield || !Threats.shieldBlocks(a)) {
				pressure += rate;
				continue;
			}
			Vec3 dir = a.position().subtract(p.position()).multiply(1, 0, 1);
			// 高處烈焰使者位於正上方陡峭錐內時，原版水平夾角判盾不可靠，不視為盾牌可擋
			if (a instanceof Blaze && CombatPolicy.isBlazeSteep(Math.hypot(dir.x, dir.z), a.getY() - p.getY())) {
				pressure += rate;
				continue;
			}
			if (facing.lengthSqr() < 1e-4 || dir.lengthSqr() < 1e-4) continue;
			if (dir.normalize().dot(facing.normalize()) < CombatPolicy.SHIELD_FRONT_COS) pressure += rate;
			else if (me.hard() && (meleeClose || archers.size() > 1)) pressure += rate * SPLIT_GUARD_SHARE;
		}
		return pressure;
	}

	/** 射程內看得到自己的高處烈焰使者(含目前目標，高度達 {@link CombatPolicy#BLAZE_OVERHEAD_DY} 以上)。 */
	static List<Blaze> overheadBlazes(Minecraft mc, Agent agent, LivingEntity target) {
		LocalPlayer p = mc.player;
		WorldSnapshot snapshot = Sense.now(mc);
		List<Blaze> out = new ArrayList<>();
		for (Entity e : threats(mc, target, BlazeWatch.RANGE)) {
			if (e instanceof Blaze b && b.isAlive()
				&& CombatPolicy.isBlazeOverhead(b.getY() - p.getY())
				&& snapshot.sighting(b).visible()
				&& (b == target || snapshot.sighting(b).hurtMe() || Threats.angry(b) || agent.blazeWatch.shouldGuard(b, agent.tick()))) {
				out.add(b);
			}
		}
		return out;
	}

	/**
	 * 近戰怪打不打得到自己(原版 Mob.isWithinMeleeAttackRange)：牠的碰撞箱往水平方向各加 0.83 格，
	 * 跟自己的碰撞箱重疊就打得到。是分軸比，所以斜角比正面遠(正面約 1.43 格，斜角約 2.0 格)。margin 是額外留的格數。
	 */
	static boolean inMobReach(Entity mob, Entity me, double margin) {
		return Threats.inMeleeReach(mob, me, margin);
	}

	/** 頭上兩格內沒有方塊，跳得起來。 */
	static boolean headroom(Minecraft mc) {
		BlockPos head = mc.player.blockPosition().above(2);
		return mc.level.getBlockState(head).getCollisionShape(mc.level, head).isEmpty();
	}

	static boolean touchingFireBlock(Level level, AABB box) {
		int minX = Mth.floor(box.minX + 1e-3), maxX = Mth.floor(box.maxX - 1e-3);
		int minY = Mth.floor(box.minY + 1e-3), maxY = Mth.floor(box.maxY - 1e-3);
		int minZ = Mth.floor(box.minZ + 1e-3), maxZ = Mth.floor(box.maxZ - 1e-3);
		for (int x = minX; x <= maxX; x++) {
			for (int y = minY; y <= maxY; y++) {
				for (int z = minZ; z <= maxZ; z++) {
					if (HazardScan.isFire(level, new BlockPos(x, y, z))) return true;
				}
			}
		}
		return false;
	}

	static byte evokerSpell(Evoker evoker) {
		return evoker.getEntityData().get(SpellcasterIllagerAccessor.blockagent$spellCastingId());
	}

	static boolean fangsHit(List<EvokerFangs> fangs, AABB body) {
		return fangs.stream().anyMatch(fang -> fang.getBoundingBox().inflate(FANG_MARGIN, 0, FANG_MARGIN).intersects(body));
	}
}
