package blockagent.game.scan;


import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.core.combat.CombatPolicy;
import blockagent.core.combat.CombatPolicy.ThreatKind;
import blockagent.core.Survival;
import blockagent.game.combat.DragonFight;
import blockagent.game.combat.ShieldGuard;
import blockagent.game.combat.Threats;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.cubemob.AbstractCubeMob;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * 讀世界給 {@link Survival} 用的唯一一處(docs/ARCHITECTURE.md §3、§5)：周圍的怪、身上正在扣血的、護甲、背包裡的食物。
 * 停手線、回來線、跑不跑得掉、吃什麼，自衛、撤退、進食、打龍、{@code health_low} 都從這裡拿。
 * 每 tick 只掃一次周圍的怪(同一 tick 內重複呼叫用快取)。
 */
public final class SurvivalScan {
	private SurvivalScan() {
	}

	/**
	 * 龍在這麼近內(水平)才把龍算進停手線(龍火球、俯衝都打得到)。龍繞圈的路徑點分三圈，離噴泉 60、40、20 格
	 * (26.3 javap EnderDragon.findClosestNode)：最外圈 60 再多 4 格，站在噴泉附近時龍繞到哪裡都算。
	 */
	public static final double DRAGON_RANGE = 64;
	/** 鐵傀儡在這個距離內算跑不掉：牠走得慢，但打中會把人往上擊飛(遊戲測試：貼身脫身 2.5 秒被打死，2026-11-30)。 */
	private static final double GOLEM_LAUNCH_RANGE = 4;

	private static long cachedTick = Long.MIN_VALUE;
	private static Entity cachedPlayer;
	private static double cachedStop;
	private static Boolean cachedOutrun;
	private static LivingEntity cachedOutrunChaser;

	public static CombatPolicy.Difficulty difficulty(LocalPlayer p) {
		return switch (p.level().getLevelData().getDifficulty()) {
			case PEACEFUL -> CombatPolicy.Difficulty.PEACEFUL;
			case EASY -> CombatPolicy.Difficulty.EASY;
			case NORMAL -> CombatPolicy.Difficulty.NORMAL;
			case HARD -> CombatPolicy.Difficulty.HARD;
		};
	}

	/** 血量，含吸收的黃心(§5.1)。 */
	public static double hp(LocalPlayer p) {
		return p.getHealth() + p.getAbsorptionAmount();
	}

	private static void refresh(Minecraft mc, Agent agent) {
		long now = agent.tick();
		if (now == cachedTick && cachedPlayer == mc.player) return;
		cachedTick = now;
		cachedPlayer = mc.player;
		cachedOutrun = null;
		cachedOutrunChaser = null;
		LocalPlayer p = mc.player;
		Entity attacker = agent.observation.attacker(mc);
		Survival.Protection prot = Inv.wornProtection(p);
		boolean shieldBlocks = shieldBlocksRanged(mc, attacker);
		double incomingFall = HazardScan.predictedLevitationFallDamage(p);
		cachedStop = Survival.stopHp(difficulty(p), Inv.wornArmor(p), Inv.armorToughness(p), prot,
			foes(mc, attacker), dragonNear(mc), dots(p), shieldBlocks, incomingFall);
	}

	/** 停手線(§5.1)：6 + 接下來會挨的幾下 + 吃一口期間持續傷害會扣的，上限 14。 */
	public static double stopHp(Minecraft mc, Agent agent) {
		refresh(mc, agent);
		return cachedStop;
	}

	/** 回來線 = 停手線 + 6(最多 20)。 */
	public static double recoverHp(Minecraft mc, Agent agent) {
		return Survival.recoverHp(stopHp(mc, agent));
	}

	/** 血到停手線了嗎。 */
	public static boolean atStopLine(Minecraft mc, Agent agent) {
		return hp(mc.player) <= stopHp(mc, agent);
	}

	/** 活著、在 {@link #DRAGON_RANGE} 格內的終界龍：算一隻近戰怪。 */
	public static boolean dragonNear(Minecraft mc) {
		EnderDragon d = DragonFight.findDragon(mc.level);
		return d != null && Math.hypot(d.getX() - mc.player.getX(), d.getZ() - mc.player.getZ()) <= DRAGON_RANGE;
	}

	/**
	 * 周圍的怪(威脅，{@link Threats#isThreat})：近戰的照手上的武器、鋒利附魔或身體大小算實際一下，
	 * 遠程的看牠打不打得到、看不看得到自己，並讀弓的力量與火焰附魔。
	 * 遠程或近戰照 {@link Threats#ranged}(手上拿弓、弩、三叉戟，或本來就只會遠程)。
	 */
	public static List<Survival.Foe> foes(Minecraft mc, Entity attacker) {
		LocalPlayer p = mc.player;
		boolean fireRes = p.hasEffect(MobEffects.FIRE_RESISTANCE);
		List<Survival.Foe> out = new ArrayList<>();
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(Threats.MAX_RANGE), e -> Threats.isThreat(e, p, attacker))) {
			String id = Fmt.entityId(e);
			double d = e.distanceTo(p);
			if (Threats.ranged(e)) {
				if (d > Threats.attackRange(e)) continue;
				ItemStack bow = bowInHand(e);
				int power = Inv.enchantLevel(bow, "power");
				boolean flame = !fireRes && Inv.enchantLevel(bow, "flame") > 0;
				boolean shieldable = Threats.shieldBlocks(e) && !(e instanceof Ghast);
				out.add(Survival.Foe.shooter(id, d, p.hasLineOfSight(e), power, flame, shieldable));
			} else if (d <= Survival.MELEE_RANGE) {
				out.add(new Survival.Foe(id, d, false, true, meleeHit(e, id)));
			}
		}
		return out;
	}

	/** 讀取遠程怪手上拿的弓(沒有回傳 EMPTY)。 */
	public static ItemStack bowInHand(Entity e) {
		if (!(e instanceof LivingEntity le)) return ItemStack.EMPTY;
		ItemStack main = le.getMainHandItem();
		if (main.getItem() instanceof BowItem) return main;
		ItemStack off = le.getOffhandItem();
		return off.getItem() instanceof BowItem ? off : ItemStack.EMPTY;
	}

	/**
	 * 副手盾牌能否安全涵蓋周圍所有看得到自己的可擋遠程怪(無破盾斧怪在近戰範圍、且所有可擋遠程落在單一安全格擋角內)。
	 */
	private static boolean shieldBlocksRanged(Minecraft mc, Entity attacker) {
		LocalPlayer p = mc.player;
		if (!ShieldGuard.hasShield(p)) return false;
		List<ShieldGuard.GuardThreat> guardThreats = new ArrayList<>();
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(Threats.MAX_RANGE), x -> Threats.isThreat(x, p, attacker))) {
			double d = e.distanceTo(p);
			if (!Threats.ranged(e)) {
				if (d <= Survival.MELEE_RANGE && Threats.disablesShield(e)) return false;
				continue;
			}
			if (d > Threats.attackRange(e) || !p.hasLineOfSight(e)) continue;
			if (!Threats.shieldBlocks(e) || e instanceof Ghast) continue;
			Vec3 flat = new Vec3(e.getX() - p.getX(), 0, e.getZ() - p.getZ());
			if (flat.lengthSqr() > 1e-4) {
				guardThreats.add(ShieldGuard.GuardThreat.of(flat.normalize(), 10, 2));
			}
		}
		if (guardThreats.isEmpty()) return false;
		if (guardThreats.size() == 1) return true;
		ShieldGuard.FacingChoice choice = ShieldGuard.chooseFacing(guardThreats);
		return choice != null && choice.coversAll();
	}

	/** 實際近戰一下(難度調整前)：拿武器的怪 = 攻擊屬性 + 主手武器加成 + 鋒利附魔；史萊姆、岩漿怪照大小；其他 NaN(照表)。 */
	public static double meleeHit(Entity e, String id) {
		if (e instanceof AbstractCubeMob cube) return Survival.cubeHit(id, cube.getSize());
		double base = Survival.armedBase(id);
		if (Double.isNaN(base) || !(e instanceof LivingEntity le)) return Double.NaN;
		ItemStack hand = le.getItemBySlot(EquipmentSlot.MAINHAND);
		return hand.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY)
			.compute(Attributes.ATTACK_DAMAGE, base, EquipmentSlot.MAINHAND)
			+ Survival.sharpnessBonus(Inv.enchantLevel(hand, "sharpness"));
	}

	/** 身上正在扣血的(§5.1)：中毒、凋零、著火、溺水、凍傷、餓、窒息。 */
	public static List<Survival.Dot> dots(LocalPlayer p) {
		List<Survival.Dot> out = new ArrayList<>();
		MobEffectInstance poison = p.getEffect(MobEffects.POISON), wither = p.getEffect(MobEffects.WITHER);
		if (poison != null) out.add(new Survival.Dot(Survival.Bleed.POISON, poison.getAmplifier()));
		if (wither != null) out.add(new Survival.Dot(Survival.Bleed.WITHER, wither.getAmplifier()));
		if (p.isOnFire() && !p.hasEffect(MobEffects.FIRE_RESISTANCE)) out.add(new Survival.Dot(Survival.Bleed.ON_FIRE, 0));
		if (p.getAirSupply() <= 0 && p.isEyeInFluid(FluidTags.WATER)) out.add(new Survival.Dot(Survival.Bleed.DROWNING, 0));
		if (p.isFullyFrozen()) out.add(new Survival.Dot(Survival.Bleed.FREEZING, 0));
		if (p.getFoodData().getFoodLevel() <= 0) out.add(new Survival.Dot(Survival.Bleed.STARVING, 0));
		if (p.isInWall()) out.add(new Survival.Dot(Survival.Bleed.SUFFOCATING, 0));
		return out;
	}

	/**
	 * 怪在地面追人的速度(格/tick，AI 倍率 1)。26.3 javap：Mob.setSpeed 同時把前進輸入設成速度，
	 * 地面加速 = 速度 × 輸入 = 屬性²，每 tick 速度乘 0.6 × 0.91，穩定後 屬性² / (1 − 0.546)。
	 * 殭屍 0.23 → 0.117、終界使者 0.3 → 0.198(終界使者另照會瞬移算跑不掉)。
	 */
	public static double groundSpeed(LivingEntity e) {
		double attr = e.getAttributeValue(Attributes.MOVEMENT_SPEED);
		return attr * attr / (1 - 0.6 * 0.91);
	}

	/**
	 * 跑不掉嗎(§5.2)：8 格內有地面速度 ≥ 自己 90% 的近戰怪(依衝刺與緩速/速度倍率調整)，或終界使者(會瞬移)。
	 * 會飛的、遠程的、要避開的不算(跑開才對)。鐵傀儡 4 格內也算(打中會擊飛)。
	 */
	public static boolean cannotOutrun(Minecraft mc, Agent agent) {
		return cannotOutrunChaser(mc, agent) != null;
	}

	/** 最近一隻跑不掉的近戰追兵；全部跑得掉時回傳 null。 */
	public static LivingEntity cannotOutrunChaser(Minecraft mc, Agent agent) {
		refresh(mc, agent);
		if (cachedOutrun != null) return cachedOutrunChaser;
		LocalPlayer p = mc.player;
		Entity attacker = agent.observation.attacker(mc);
		List<Survival.Chaser> chasers = new ArrayList<>();
		List<LivingEntity> entities = new ArrayList<>();
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(Survival.OUTRUN_RANGE), e -> Threats.isThreat(e, p, attacker))) {
			if (!(e instanceof LivingEntity le) || Threats.flying(e)) continue;
			ThreatKind k = Threats.kind(e, false, p, attacker);
			if (k == ThreatKind.RANGED || k == ThreatKind.AVOID || k == ThreatKind.EXPLODER) continue;
			double d = e.distanceTo(p);
			double speed = e instanceof IronGolem && d <= GOLEM_LAUNCH_RANGE ? Double.POSITIVE_INFINITY : groundSpeed(le);
			chasers.add(new Survival.Chaser(d, speed, e instanceof Enderman));
			entities.add(le);
		}
		boolean canSprint = Survival.canSprint(p.getFoodData().getFoodLevel()) || p.getAbilities().mayfly;
		double speedMultiplier = p.getAttributeValue(Attributes.MOVEMENT_SPEED) / (p.isSprinting() ? 0.13 : 0.1);
		int index = Survival.cannotOutrunIndex(chasers, canSprint, speedMultiplier);
		cachedOutrun = index >= 0;
		cachedOutrunChaser = index >= 0 ? entities.get(index) : null;
		return cachedOutrunChaser;
	}

	/** 單一近戰怪是否屬於「跑不掉的快怪」(同 {@link #cannotOutrun} 速度門檻，供目標優先序共用唯一出處)。 */
	public static boolean isFastChaser(LocalPlayer player, LivingEntity mob, double distance) {
		if (Threats.flying(mob) || distance > Survival.OUTRUN_RANGE) return false;
		double speed = mob instanceof IronGolem && distance <= GOLEM_LAUNCH_RANGE ? Double.POSITIVE_INFINITY : groundSpeed(mob);
		boolean canSprint = Survival.canSprint(player.getFoodData().getFoodLevel()) || player.getAbilities().mayfly;
		double speedMultiplier = player.getAttributeValue(Attributes.MOVEMENT_SPEED) / (player.isSprinting() ? 0.13 : 0.1);
		return Survival.cannotOutrun(List.of(new Survival.Chaser(distance, speed, mob instanceof Enderman)), canSprint, speedMultiplier);
	}

	// ---- 吃什麼(§5.3) ----

	/** 身上跟吃東西有關的效果。 */
	public static Set<Survival.Status> status(LocalPlayer p) {
		Set<Survival.Status> s = EnumSet.noneOf(Survival.Status.class);
		if (p.hasEffect(MobEffects.REGENERATION)) s.add(Survival.Status.REGENERATING);
		if (p.hasEffect(MobEffects.POISON)) s.add(Survival.Status.POISONED);
		if (p.hasEffect(MobEffects.WITHER)) s.add(Survival.Status.WITHERED);
		return s;
	}

	/** 主背包裡的食物和牛奶(反射換到主手吃，副手的不算)。 */
	public static List<Survival.Food> foods(LocalPlayer p) {
		List<Survival.Food> out = new ArrayList<>();
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			Survival.Food f = food(p.getInventory().getItem(i));
			if (f != null) out.add(f);
		}
		return out;
	}

	/** 一格物品當食物看：有營養值的食物，或牛奶(營養 0)；其他回傳 null。 */
	public static Survival.Food food(ItemStack s) {
		if (s.isEmpty()) return null;
		FoodProperties fp = s.get(DataComponents.FOOD);
		if (fp != null) return new Survival.Food(Inv.id(s.getItem()), fp.nutrition());
		return s.is(Items.MILK_BUCKET) ? new Survival.Food(Inv.id(s.getItem()), 0) : null;
	}

	/** 照 {@link Survival#pickFood} 挑要吃的，回傳背包裡那一格的物品；沒得吃是 null。 */
	public static net.minecraft.world.item.Item pickFood(LocalPlayer p, double stopHp) {
		Survival.Food f = Survival.pickFood(foods(p), hp(p), stopHp, p.getFoodData().getFoodLevel(), status(p));
		if (f == null) return null;
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			ItemStack s = p.getInventory().getItem(i);
			if (!s.isEmpty() && Inv.id(s.getItem()).equals(f.id())) return s.getItem();
		}
		return null;
	}

	public static net.minecraft.world.item.Item pickFood(Minecraft mc, Agent agent) {
		return pickFood(mc.player, stopHp(mc, agent));
	}
}
