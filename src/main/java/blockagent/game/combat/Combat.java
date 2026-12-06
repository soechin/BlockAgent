package blockagent.game.combat;

import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import blockagent.core.Ballistics;
import blockagent.core.CombatPolicy;
import blockagent.core.CombatPolicy.ThreatKind;
import blockagent.core.Hazards;
import blockagent.core.StuckPolicy;
import blockagent.core.Survival;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Inv;
import blockagent.game.Projectiles;
import blockagent.game.RuleGuard;
import blockagent.game.SurvivalScan;
import blockagent.game.UseKey;
import blockagent.game.WaterFloat;
import blockagent.game.tasks.Moves;
import blockagent.mixin.SpellcasterIllagerAccessor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.monster.Ravager;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.entity.monster.illager.Evoker;
import net.minecraft.world.entity.projectile.EvokerFangs;
import net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 依怪物種類應對(docs/SPEC.md S9.1b)。自衛反射和 hunt 共用：每 tick 呼叫 {@link #tick}，
 * 依 {@link ThreatKind} 決定走近打、打了就退、跑開、舉盾、用弓射或躲起來。
 * 每 tick 先問 {@link ShieldGuard} 要不要擋箭(R1)；打不打、怎麼打看 {@link CombatPolicy} 的勝算(R7)。
 * 所有攻擊都經過守門員；射箭前做拋物線檢查(S7.7)。
 */
public final class Combat {
	/** 移動交給呼叫的人：反射直接用 Baritone，任務要記住目標以便恢復。 */
	public interface Mover {
		void path(Goal goal);

		void stop();
	}

	public enum Outcome {CONTINUE, BLOCKED, GONE, SUBMERGED_TARGET, OUTMATCHED}

	/** priority 越小越優先：0 膨脹中的苦力怕，1 苦力怕或要避開的，2 貼身的，3 瞄準中的遠程，4 其他。 */
	public record Threat(LivingEntity entity, int priority, String why) {
	}

	public static final double TRIGGER_RANGE = Threats.DEFAULT_RANGE;
	/** 近戰怪超過這個距離就收手(沒有弓時)；觸發條件也用同一個距離，免得一開始就結束、馬上又觸發。 */
	public static final double MELEE_RANGE = 8;
	/** 苦力怕已膨脹過半且在這個距離內時，來不及跑出爆炸範圍，原地舉盾面向牠擋爆(與 Reflexes 撤退共用)。 */
	public static final double CREEPER_SHIELD_DIST = 4.5;
	public static final float CREEPER_SHIELD_SWELL = 0.5f;
	/** 脫身時躲進掩體至少離所有威脅這麼遠(與 finished() 連續 3 秒不見面的 12 格門檻一致，避免 1 格樹幹來回震盪)。 */
	private static final double ESCAPE_COVER_MIN_DIST = 12;
	/** 對近戰敵對怪起手拉弓的最低距離(格)。 */
	public static final double BOW_START_MIN_DIST = 6;
	/** 烈焰使者浮在空中時，站到牠正下方幾格內等牠。 */
	private static final double BLAZE_UNDER = 2.0;
	/** 近戰怪還要這麼多 tick 以上才能出手才放盾砍：砍一下、再舉盾要 5 tick 生效，再留伺服器延遲(7 tick 實測還會被打到)。 */
	private static final int SWING_SAFE = 9;
	/** 走位退不開時提早起盾的門檻(原版 5 tick 預熱 + 2 tick 同步緩衝 + 1 tick 餘裕)：等到 < 6 tick 才起盾來不及生效。 */
	private static final int CORNERED_SHIELD_TICKS = 8;
	/** 在近戰怪攻擊距離內等這麼久都沒看到牠揮手，就當成不會揮手(用身體撞的)。 */
	private static final int SWING_GIVE_UP = 25;
	/** 換成最先到的近戰怪之後，這麼久內不再換。 */
	private static final int FRONT_COOLDOWN = 20;
	/** 舉盾 5 tick 才生效，再擋一下：舉起後至少這麼久才因為站位放下。 */
	private static final int SHIELD_MIN_HOLD = 12;
	/** 跳劈從起跳到落下砍到約 7–10 tick：最快的近戰怪要這麼久以後才打得到自己才跳。 */
	private static final int CRIT_SAFE = 10;
	/** 原版 SpellcasterIllager 的客戶端同步法術 ID。 */
	private static final byte SUMMON_VEX = 1;
	private static final byte FANGS = 2;
	/** 近戰站位的範圍：目標在這個距離內、看得到時用 {@link Footwork} 一步一步走，更遠才交給 Baritone 走過去。 */
	private static final double FOOTWORK_RANGE = 6;

	private final Agent agent;
	private final ActionLog.Source source;
	private final String logPrefix;
	private final Mover mover;
	/** true：hunt 主動去打；false：自衛反射。 */
	private final boolean hunting;

	private LivingEntity target;
	/** 正面處理持續貼身的怪時，保留原本要追的遠程目標。 */
	private LivingEntity rangedObjective;
	private LivingEntity pursuer;
	private long pressureSince;
	private int pursuerReachIn = Integer.MAX_VALUE;
	private String tactic;
	private final Set<String> used = new LinkedHashSet<>();
	private int backoff;
	private long lastPathTick = -100;
	private BlockPos pathKey;
	private double closest;
	private int noCloserTicks;
	private int lostSightTicks;
	private final CoverRoute coverRoute = new CoverRoute();
	private long lastFleeAllTick = -100;
	private RuleGuard.Verdict blocked;
	private int hits;
	private long lastHoldLog = -1000;
	private boolean prepared;
	/** 這個 tick 有在拉弓或放箭；沒有的話 tick 最後把弓收起來。 */
	private boolean shooting;
	/** 已送出使用弓的快捷列位置。伺服器同步的使用狀態可能比客戶端起手慢。 */
	private int bowDrawSlot = -1;
	private String drawStopReason;
	private int firedCrossbowSlot = -1;
	private long crossbowFiredAt;
	private int aimingCrossbowAt = -1;
	private long crossbowAimStart;
	private long crossbowAimTick = -1;
	private float crossbowAimYaw;
	private float crossbowAimPitch;
	private final ShieldGuard guard = new ShieldGuard();
	private final Footwork footwork = new Footwork();
	/** 兩箭之間換位(kite_reposition)到哪個 tick；-1 是沒在換位。 */
	private long kiteUntil = -1;
	private static final int KITE_TICKS = 20;
	private static final double KITE_START = 6, KITE_END = 8;
	/** 換位衝刺往前檢查站不站得住的距離(衝刺 0.28 格/tick，放開按鍵還會滑約 0.3–0.6 格)。 */
	private static final double KITE_PROBE = 1.5;
	/** 這 tick 的站位判斷(S9.1b)。 */
	private Footwork.Plan plan = Footwork.Plan.NONE;
	/** 這 tick 站位按了前進鍵：下一 tick 先放開(跟苦力怕的衝刺、水裡的前進分開)。 */
	private boolean footUp;
	/** 這 tick 在 strike() 裡舉盾等目標出手(先擋再砍)：站位不要再放下盾。 */
	private boolean blockingSwing;
	private long shieldRaisedAt = Long.MIN_VALUE / 2;
	/** 這個 tick 有遠程攻擊需要戒備(擋箭空檔可平砍但不跳劈)。 */
	private boolean guardActive;
	/** 正在掩體後埋伏等遠程怪繞過來(容許較長的失去視線時間)。 */
	private boolean ambushing;
	/**
	 * 打不贏，正在脫身(一旦決定就不再改主意，換目標也一樣，免得一下打一下跑)：借掩護擋住射手、
	 * 往遠離整群怪的方向跑，甩掉整群才收手。
	 */
	private boolean outmatched;
	/** 脫身時記給 AI 看的戰術：近戰怪是 disengage_outmatched，遠程怪是 back_off。 */
	private String escapeTactic = "back_off";
	/** 脫身時連續多少 tick 沒有任何威脅看得到自己。 */
	private int unseenTicks;
	/** 為了跳劈起跳了，還沒出手。 */
	private boolean jumpedForCrit;
	/** 打苦力怕前先按前進+衝刺一 tick，讓這一下帶衝刺擊退。 */
	private boolean sprintWindup;
	/** 這 tick 按著後退或側移鍵(拉開距離、閃尖牙)：下一 tick 先放開。 */
	private boolean stepKeys;
	/** 在目標攻擊距離內、還沒看到牠揮手已經等了幾 tick。 */
	private int swingWaitTicks;
	private long lastFrontTick = Long.MIN_VALUE / 2;
	/** 在開放水域近戰或追擊水面目標時，由戰鬥邏輯按住空白鍵/前進鍵(與 sprintWindup 獨立清理)。 */
	private boolean waterJumpHeld;
	private boolean waterForwardHeld;
	// ---- 戰鬥紀錄(fight_summary) ----
	private long startTick = -1;
	private float hpStart;
	private int swings;
	private int shots;
	private int arrowHits;
	private int arrowsEmbedded;
	private int arrowsUnconfirmed;
	private int drawCancels;
	private int kills;
	private int submergedMisses;
	private float submergedHealth;
	private int crits;
	private int hitsTaken;
	private int shieldBlocks;
	private int lastHurtTime;
	private int lastShieldDamage = -1;
	/** 最後一次打中(揮劍或放箭)的目標和 tick：目標死了是不是自己打死的。 */
	private int lastHitId = -1;
	private long lastHitTick = -1000;
	/** 停手回血中(ARCHITECTURE §5.1：血到停手線開始，回到回來線結束)。 */
	private boolean resting;
	/** 正在吃的食物；從哪個 tick 開始等空檔。 */
	private net.minecraft.world.item.Item eatingFood;
	private long eatWaitFrom = -1;
	/** 等空檔最多這麼久(tick)：怪一直貼著也要吃，挨打不會打斷吃東西。 */
	private static final int EAT_WAIT_TICKS = 40;
	/** 打中後這麼多 tick 內死掉算自己打死的(箭還在飛、死亡動畫)。 */
	private static final int KILL_CREDIT_TICKS = 40;
	private static final int SUBMERGED_MISS_LIMIT = 3;
	private final Set<String> targets = new LinkedHashSet<>();

	public Combat(Agent agent, ActionLog.Source source, String logPrefix, Mover mover, boolean hunting) {
		this.agent = agent;
		this.source = source;
		this.logPrefix = logPrefix;
		this.mover = mover;
		this.hunting = hunting;
	}

	// ---- 挑目標(反射的觸發條件) ----

	/**
	 * 16 格內最該處理的怪物；沒有回傳 null。只看自己和怪物，不看其他玩家(S4.7)。
	 * 除了要避開的，都要看得到才算(H8：隔著牆的怪物打不到，觸發了只會每隔幾秒打斷任務)。
	 * 不是敵對生物、但剛打過自己的(狼、蜜蜂、鐵傀儡…)也算，受保護的寵物除外。終界龍不挑(S4.2o：只由 hunt(target=ender_dragon) 處理)。
	 *
	 * @param ignore 剛收手、還在冷卻的怪物
	 */
	public static Threat pickThreat(Minecraft mc, Agent a, java.util.function.Predicate<Entity> ignore) {
		LocalPlayer p = mc.player;
		Entity attacker = a.observation.attacker(mc);
		boolean bow = Bow.ready(p);
		double weaponDamage = Inv.bestWeapon(p, s -> true).damage();
		Threat best = null;
		double bestD = Double.MAX_VALUE;
		double bestHp = Double.MAX_VALUE;
		List<Entity> candidates = new ArrayList<>(mc.level.getEntities(p, p.getBoundingBox().inflate(TRIGGER_RANGE),
			e -> e instanceof LivingEntity && e.isAlive() && !(e instanceof EnderDragon)
				&& (e instanceof Enemy || (e == attacker && !RuleGuard.isProtectedEntity(e)))));
		// 射程比 16 格遠的怪(地獄幽靈、烈焰使者、旋風人、界伏蚌)：在牠打得到自己的距離內就要處理
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(Threats.MAX_RANGE),
			e -> e instanceof LivingEntity && e instanceof Enemy && e.isAlive() && !(e instanceof EnderDragon) && Threats.attackRange(e) > TRIGGER_RANGE)) {
			if (!candidates.contains(e)) candidates.add(e);
		}
		// 丟出投射物正朝自己飛來的怪，就算正在攻擊(界伏蚌子彈、剛射出的箭)：不等被打中才反應
		java.util.Set<Entity> shootingAtMe = new java.util.HashSet<>();
		for (Entity pr : mc.level.getEntities(p, p.getBoundingBox().inflate(24), x -> x instanceof net.minecraft.world.entity.projectile.Projectile && x.isAlive())) {
			Entity owner = ((net.minecraft.world.entity.projectile.Projectile) pr).getOwner();
			if (owner == null || owner == p) continue;
			if (pr instanceof net.minecraft.world.entity.projectile.ShulkerBullet
				|| pr.getDeltaMovement().dot(p.position().subtract(pr.position())) > 0) shootingAtMe.add(owner);
		}
		for (Entity e : candidates) {
			LivingEntity le = (LivingEntity) e;
			double d = e.distanceTo(p);
			if (d > Threats.attackRange(e) || ignore.test(e)) continue;
			boolean hurtMe = e == attacker;
			boolean los = p.hasLineOfSight(e);
			var kind = Threats.kind(e, bow, p, attacker);
			Vec3 toPlayer = p.position().subtract(e.position());
			boolean approaching = e.position().subtract(e.xo, e.yo, e.zo).dot(toPlayer) > 0 || e.getDeltaMovement().dot(toPlayer) > 0;
			boolean angry = Threats.angry(e) || shootingAtMe.contains(e);
			boolean swelling = e instanceof Creeper c && c.getSwellDir() > 0;
			boolean canAnswer = kind == ThreatKind.MELEE && hurtMe && d > MELEE_RANGE && bow && Bow.canShoot(e);
			boolean fastChaser = (kind == ThreatKind.MELEE || kind == ThreatKind.NEUTRAL) && SurvivalScan.isFastChaser(p, le, d);
			int priority = CombatPolicy.targetPriority(kind, new CombatPolicy.ThreatSignals(d, los, hurtMe, angry, approaching, swelling,
				e instanceof Ghast, canAnswer, fastChaser), MELEE_RANGE);
			double hp = le.getHealth();
			if (priority == CombatPolicy.THREAT_IGNORED
				|| best != null && !CombatPolicy.ranksBefore(priority, d, hp, best.priority(), bestD, bestHp, weaponDamage)) continue;
			String reason = switch (kind) {
				case EXPLODER -> swelling ? "swelling" : "approaching";
				case AVOID -> e instanceof Ghast ? "targeting_you" : "to_avoid";
				case RANGED -> le.isUsingItem() ? "aiming_bow" : "targeting_you";
				case NEUTRAL -> "angry";
				case MELEE -> "close";
			};
			best = new Threat(le, priority, id(e) + " " + reason + " dist=" + fmt(d));
			bestD = d;
			bestHp = hp;
		}
		return best;
	}

	// ---- 狀態 ----

	public LivingEntity target() {
		return target;
	}

	/** 目前的目標是會在自己下一刀前後打到自己的近戰怪(站位算的)：這時不換去打遠處的怪，免得轉身被牠從背後打(S9.1b)。 */
	public boolean holdingFront() {
		LocalPlayer p = Minecraft.getInstance().player;
		return p != null && plan.front() != null && plan.front() == target
			&& plan.safeNow() < cooldownTicks(p) + 2 * Footwork.MARGIN;
	}

	/** 換目標(或第一次指定)。 */
	public void engage(LivingEntity e) {
		if (e == target) return;
		rangedObjective = null;
		pursuer = null;
		engageTarget(e);
	}

	/** 近戰壓力由戰鬥每 tick 自己判斷，避免反射只依距離換掉遠程目標。 */
	public boolean handlesPursuer(Minecraft mc, LivingEntity candidate) {
		if (outmatched || target == null || (rangedObjective == null && targetKind(mc, readyToShoot(mc.player)) != ThreatKind.RANGED)) {
			return false;
		}
		ThreatKind kind = Threats.kind(candidate, false, mc.player, agent.observation.attacker(mc));
		return kind == ThreatKind.MELEE || kind == ThreatKind.NEUTRAL;
	}

	public boolean resumeRangedPursuit(Minecraft mc) {
		if (outmatched || rangedObjective == null) return false;
		LivingEntity ranged = rangedObjective;
		rangedObjective = null;
		if (!ranged.isAlive() || mc.level.getEntity(ranged.getId()) != ranged
			|| ranged.distanceTo(mc.player) > Threats.attackRange(ranged)) return false;
		pursuer = null;
		engageTarget(ranged);
		agent.log.log(source, logPrefix + "_retarget", id(ranged) + " resume_ranged");
		return true;
	}

	private void engageTarget(LivingEntity e) {
		if (target != null) {
			boolean died = targetDied();
			if (died && recentlyAttackedTarget()) kills++;
			// 舊目標已死或原本只是避開深水目標時，換目標後重新評估勝算，不沿用舊的脫身狀態。
			if (shouldResetOutmatchedOnRetarget(died, escapeTactic)) {
				outmatched = false;
				escapeTactic = "disengage_outmatched";
			}
			cancelDraw(Minecraft.getInstance(), "target_changed");
		}
		target = e;
		submergedMisses = 0;
		submergedHealth = e.getHealth();
		targets.add(id(e));
		closest = e.distanceTo(Minecraft.getInstance().player);
		noCloserTicks = 0;
		swingWaitTicks = 0;
		lostSightTicks = 0;
		coverRoute.clear();
		backoff = 0;
		jumpedForCrit = false;
		sprintWindup = false;
		ambushing = false;
		kiteUntil = -1;
		footwork.clear();
		agent.danger.setIgnoredEntity(outmatched ? -1 : e.getId());
	}

	/**
	 * 自己現在的戰力(R7)：最佳近戰武器、護甲、盾牌(副手或開戰能換上去的未冷卻盾)、弓箭、食物，
	 * 以及能不能跳劈。戰前評估(S9.1c)也用這個。
	 */
	/** 備戰程度用(不看周圍的怪：停手線用底線 6)。 */
	public static CombatPolicy.Fighter assess(LocalPlayer p) {
		return assess(p, Survival.BASE_STOP_HP);
	}

	/** 勝算用：stopHp 是現在的停手線({@link SurvivalScan#stopHp})，打完要留這麼多血。 */
	public static CombatPolicy.Fighter assess(LocalPlayer p, double stopHp) {
		Inv.Weapon w = Inv.bestWeapon(p, s -> true);
		return new CombatPolicy.Fighter((float) SurvivalScan.hp(p), w.damage(), w.interval(), Inv.wornArmor(p), canUseShield(p), Bow.ready(p),
			Inv.hasFood(p), !p.isInLiquid() && !p.onClimbable(), SurvivalScan.difficulty(p), Inv.armorToughness(p), stopHp, Inv.wornProtection(p));
	}

	public static boolean hardDifficulty(LocalPlayer player) {
		return player.level().getLevelData().getDifficulty() == Difficulty.HARD;
	}

	/** 副手已有未冷卻盾牌，或開戰時能把背包裡的未冷卻盾牌換上副手(副手不是不死圖騰且沒開其他容器)。 */
	private static boolean canUseShield(LocalPlayer p) {
		if (ShieldGuard.hasShield(p)) return true;
		if (p.getOffhandItem().is(Items.TOTEM_OF_UNDYING) || p.containerMenu != p.inventoryMenu) return false;
		return Inv.find(p, s -> s.has(DataComponents.BLOCKS_ATTACKS) && !p.getCooldowns().isOnCooldown(s)) >= 0;
	}

	/** 打不贏，正在(或剛)拉開距離。 */
	public boolean outmatched() {
		return outmatched;
	}

	/** 打到或射出過至少一次。 */
	public boolean engaged() {
		return hits > 0;
	}

	/** 出手(揮劍或放箭)的次數。 */
	public int hits() {
		return hits;
	}

	public RuleGuard.Verdict blocked() {
		return blocked;
	}

	/** 用過的戰術(給 AI 看)，例如 {@code hit_and_back,creeper_run}；沒出手是 none。 */
	public String summary() {
		return used.isEmpty() ? "none" : String.join(",", used);
	}

	private ThreatKind targetKind(Minecraft mc, boolean bow) {
		return Threats.kind(target, bow, mc.player, agent.observation.attacker(mc));
	}

	/** 自衛反射什麼時候可以收手。 */
	public boolean finished(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (gone(mc)) return true;
		double d = target.distanceTo(p);
		boolean canShoot = readyToShoot(p);
		ThreatKind k = targetKind(mc, canShoot);
		// 沒弓躲地獄幽靈：離開牠的射程，或 3 秒看不到牠就收手
		if (k == ThreatKind.AVOID && target instanceof Ghast) return d > Threats.attackRange(target) + 2 || lostSightTicks > 60;
		if (k == ThreatKind.AVOID) return d > 24;
		// 脫身要甩掉整群：最近的威脅超過 18 格，或超過 12 格而且 3 秒都沒有一隻看得到自己。
		// 只看目標、躲到牆後就收手的話，牠們繞過來或追上來又觸發自衛(遊戲測試：被 2 隻殭屍追 30 秒觸發 8 次)
		if (outmatched) {
			double nearest = nearestThreat(mc, 24);
			if (hardDifficulty(p)) return (nearest > 20 && unseenTicks >= 20) || (nearest > ESCAPE_COVER_MIN_DIST && unseenTicks > 60);
			return nearest > TRIGGER_RANGE + 2 || (nearest > ESCAPE_COVER_MIN_DIST && unseenTicks > 60);
		}
		int sightLimit = ambushing ? CombatPolicy.AMBUSH_LOST_SIGHT_TICKS : 60;
		if (d > Threats.attackRange(target) + 2 || lostSightTicks > sightLimit) return true;
		return switch (k) {
			case EXPLODER -> d > 10;
			case MELEE, NEUTRAL -> d > MELEE_RANGE && !(k == ThreatKind.MELEE && canShoot && lostSightTicks == 0);
			default -> false;
		};
	}

	private boolean gone(Minecraft mc) {
		return target == null || !target.isAlive() || mc.level.getEntity(target.getId()) != target;
	}

	// ---- 每 tick ----

	public Outcome tick(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (gone(mc)) return Outcome.GONE;
		if (mc.options.keyUse.isDown()) UseKey.holdOff(mc);
		if (startTick < 0) {
			startTick = agent.tick();
			hpStart = p.getHealth();
			lastHurtTime = p.hurtTime;
		}
		if (!prepared) {
			prepared = true;
			// 剛穿上的護甲下一個 tick 才算進護甲值：這個 tick 先不判斷勝算，免得用 0 護甲算出「打不贏」就決定脫身
			if (prepare(mc)) return Outcome.CONTINUE;
		}
		trackDamage(p);
		blocked = null;
		double d = target.distanceTo(p);
		boolean los = p.hasLineOfSight(target);
		lostSightTicks = los ? 0 : lostSightTicks + 1;
		boolean hostile = target instanceof Enemy;
		boolean bow = hostile && Bow.canShoot(target) && readyToShoot(p);
		ThreatKind k = targetKind(mc, bow);
		agent.danger.setIgnoredEntity(outmatched ? -1 : target.getId());
		shooting = false;
		drawStopReason = null;
		blockingSwing = false;
		pursuerReachIn = Integer.MAX_VALUE;
		releaseStepKeys(mc);
		Creeper swelling = nearestSwellingCreeper(mc);
		if (swelling != null) {
			avoidExplosion(mc, swelling);
			return Outcome.CONTINUE;
		}
		// 站的那一格燒起來了(火球打在腳邊點火)：先離開，比擋和打都急
		if (stepOutOfFire(mc)) return Outcome.CONTINUE;
		// 血到停手線：跑得掉時撤退反射會接手，還在這裡就是跑不掉，原地邊打邊找空檔吃(ARCHITECTURE §2、§5.2，R45)
		if (eatInGap(mc)) return Outcome.CONTINUE;
		// 混戰時先看全部威脅，不只看目標(S9.1b)：打得回去的投射物 → 盾擋不住的攻擊 → 盾擋得住的攻擊 → 目標的打法
		String deflected = Deflect.tryHit(mc);
		if (deflected != null) {
			cancelDraw(mc, "deflect");
			halt();
			tactic("deflect_" + deflected);
			return Outcome.CONTINUE;
		}
		if (dodgeUnblockable(mc)) return Outcome.CONTINUE;
		if (!WaterFloat.needsSurfaceFloat(mc)) releaseWaterKeys(mc);
		BlockPos targetPos = target.blockPosition();
		Level targetLevel = target.level();
		boolean waterBelow = targetLevel.getFluidState(targetPos.below()).is(FluidTags.WATER);
		boolean waterAbove = targetLevel.getFluidState(targetPos.above()).is(FluidTags.WATER);
		boolean targetSurfaceOpen = target.isInWater() && WaterFloat.hasOpenSurfaceAbove(targetLevel, targetPos);
		boolean deepTarget = CombatPolicy.isBlockedDeepWaterTarget(k == ThreatKind.AVOID, target.isInWater(),
			waterBelow, waterAbove, p.isEyeInFluid(FluidTags.WATER), los && inReach(mc), hunting, hostile, targetSurfaceOpen);
		if (deepTarget && !outmatched && !(bow && los && !p.isInWater() && worthShooting(mc) && clearShot(p))) {
			cancelDraw(mc, "deep_water");
			if (hunting) return Outcome.SUBMERGED_TARGET;
			startEscape("leave_deep_water");
		}
		// 被擊退或跳劈時人在空中也照算(誰會先打到自己)，只是 footwork() 不按方向鍵
		// 遠程怪也往前補位：閃箭時挑斜前方，邊閃邊靠近(S9.1b)
		boolean closeIn = los && !Threats.flying(target) && !outmatched
			&& (k == ThreatKind.MELEE || k == ThreatKind.NEUTRAL || k == ThreatKind.RANGED);
		plan = p.isInWater() || p.isInLava() ? Footwork.Plan.NONE : footwork.plan(mc, foes(mc), target, cooldownTicks(p), (int) Math.ceil(p.getCurrentItemAttackStrengthDelay()), closeIn);
		// 盾牌守備優先(R1)：身旁有苦力怕在膨脹、要避開的、脫身時近戰怪貼身(或停步會露背給其他射手)時照樣跑；
		// 攻擊冷卻滿了而且箭還沒到時可以先平砍(但不跳劈)
		boolean panic = k == ThreatKind.AVOID || (outmatched && nearestMelee(mc) <= 4);
		guardActive = !panic && guard.update(mc, agent.tick());
		// 箭是瞄準放箭當下的位置(閃箭)：閃得開就側移，不舉盾(舉盾只能用 20% 速度走，追不近邊退邊射的骷髏)；
		// 已舉盾且攻擊迫近或剛舉起不久時維持舉盾，避免來回放盾重置 5 tick 預熱。
		boolean shielding = holdingShield(p);
		if (shouldDodgeInsteadOfShield(guardActive, guard.dodgeable(), outmatched, plan.shotClear(), plan.step() != null,
			guard.threatNow(), plan.cornered(), shielding, guard.arrowImminent(), agent.tick() - shieldRaisedAt, SHIELD_MIN_HOLD)
			&& !(canStrikeNow(mc, los) && !guard.arrowImminent())) {
			if (drawingBow(p) && p.getTicksUsingItem() >= 15 && los && d > 3.5 && worthShooting(mc)) releaseArrow(mc, "bow_before_dodge");
			else if (hasBowDraw(p)) cancelDraw(mc, "dodge");
			dodge(mc);
			return Outcome.CONTINUE;
		}
		if (guardActive && outmatched) {
			guardActive = ShieldGuard.canSafelyStop(mc, agent.observation.attacker(mc), guard.faceAt());
		}
		// 近戰怪快打到且同時有遠程威脅：交由 ShieldGuard.chooseFacing 決定是否能同時安全格擋；
		// 擋不住全部時，時間充裕就由走位收束隊形，已迫近則維持舉盾對準最致命/最急迫的方向(火球 > 箭 > 近戰)。
		LivingEntity front = plan.front();
		if (guardActive && front != null && plan.safeNow() <= guard.impactIn() + Footwork.MARGIN) {
			List<ShieldGuard.GuardThreat> combined = new ArrayList<>(guard.threats());
			Vec3 toFront = front.position().subtract(p.position()).multiply(1, 0, 1);
			if (toFront.lengthSqr() > 1e-4) {
				combined.add(ShieldGuard.GuardThreat.of(toFront.normalize(), plan.safeNow(), ShieldGuard.SEVERITY_MELEE));
			}
			ShieldGuard.FacingChoice choice = ShieldGuard.chooseFacing(combined);
			boolean strikeGap = canStrikeNow(mc, los) && !guard.arrowImminent();
			if (choice != null && !strikeGap) {
				boolean urgent = guard.arrowImminent() || plan.safeNow() <= Footwork.MARGIN;
				if (choice.coversAll() || urgent) {
					halt();
					releaseMoveKeys(mc);
					jumpedForCrit = false;
					sprintWindup = false;
					Moves.lookAt(p, p.getEyePosition().add(choice.dir().scale(4)));
					raiseShield(mc);
					tactic(choice.coversAll() ? "shield_both_sides" : "shield_priority");
					return Outcome.CONTINUE;
				}
			}
			// 尚不迫近且擋不住全部：交給下方掩體或站位走位把怪收進前方安全角
			if (!guard.arrowImminent()) guardActive = false;
		}
		boolean rangedPursuit = rangedObjective != null || k == ThreatKind.RANGED;
		// 近戰交手優先集火收頭，僅在原目標已拉遠或新貼近怪明顯更容易擊殺時轉火(避免輪流揮劍 0 擊殺)。
		if (!hunting && !outmatched && !rangedPursuit && front != null && front != target
			&& agent.tick() - lastFrontTick >= FRONT_COOLDOWN
			&& CombatPolicy.shouldSwitchMeleeFront(d, los, target.getHealth(), front.getHealth(), Inv.bestWeapon(p, s -> true).damage(),
				plan.safeNow(), cooldownTicks(p) + Footwork.MARGIN)) {
			retargetFront(front);
			return Outcome.CONTINUE;
		}
		// 要擋的攻擊從相差太大的方向同時來，盾只擋得住一邊：來得及就躲到能擋住牠們的位置，來不及就照常舉盾
		if (guardActive && !outmatched && guard.spread()) {
			BlockPos spot = coverInTime(mc, guard.sources(), guard.impactIn());
			if (spot != null) {
				lowerShield(mc);
				cancelDraw(mc, "crossfire");
				tactic("cover_from_crossfire");
				goTo(new GoalBlock(spot), spot);
				return Outcome.CONTINUE;
			}
		}
		if (guardActive && !(canStrikeNow(mc, los) && !guard.arrowImminent())) {
			if (!outmatched && drawingBow(p) && p.getTicksUsingItem() >= 15 && d > 3.5 && los
				&& guard.canFireBeforeBlocking() && worthShooting(mc)) {
				releaseArrow(mc, "bow_before_guard");
			}
			holdGuard(mc);
			return Outcome.CONTINUE;
		}
		if (!hunting && !outmatched && rangedPursuit && handlePursuitPressure(mc, bow, los)) return Outcome.CONTINUE;
		// 走不近的判斷(R2)：擋箭的 tick 不算；砍中時在 strike() 重算
		if (d < closest - 0.5) {
			closest = d;
			noCloserTicks = 0;
		} else {
			noCloserTicks++;
		}
		if (outmatched) {
			if (!hunting && !"leave_deep_water".equals(escapeTactic) && cannotOutrun(mc)) {
				// 脫身途中被跑不掉的快怪追近：不再背對牠逃，改回正面應戰(ARCHITECTURE §5.2)。
				outmatched = false;
				LivingEntity chaser = SurvivalScan.cannotOutrunChaser(mc, agent);
				if (chaser != null && chaser != target && p.hasLineOfSight(chaser)) {
					retargetFront(chaser);
					return Outcome.CONTINUE;
				}
			} else {
				if (hunting && hardDifficulty(p) && finished(mc)) return Outcome.OUTMATCHED;
				escape(mc);
				if (!shooting) cancelDraw(mc, "disengaging");
				return blocked != null ? Outcome.BLOCKED : Outcome.CONTINUE;
			}
		}
		if (deepTarget) {
			if (target.getHealth() < submergedHealth) submergedMisses = 0;
			submergedHealth = target.getHealth();
			int before = shots;
			if (submergedMisses < SUBMERGED_MISS_LIMIT && shoot(mc, "bow_from_shore", 5)) {
				submergedMisses += shots - before;
				return Outcome.CONTINUE;
			}
			cancelDraw(mc, "deep_water");
			if (hunting) return Outcome.SUBMERGED_TARGET;
			startEscape("leave_deep_water");
			escape(mc);
			return Outcome.CONTINUE;
		}
		submergedMisses = 0;
		switch (k) {
			case EXPLODER -> creeper(mc, (Creeper) target, d, los, bow);
			// 地獄幽靈飄在半空追不到：站著射，飛近再砍
			case RANGED -> {
				if (target instanceof Ghast) flyer(mc, d, los, bow);
				else if (target instanceof Shulker s && s.getClientPeekAmount(1f) < 0.05f && inReach(mc) && los) {
					// 界伏蚌關殼時護甲很高：舉盾等牠開殼再砍
					halt();
					Moves.lookAt(mc.player, target.getBoundingBox().getCenter());
					raiseShield(mc);
					tactic("wait_shulker_open");
				} else ranged(mc, d, los);
			}
			case AVOID -> {
				if (target instanceof Ghast) {
					hideFromGhast(mc, los);
					break;
				}
				if (hunting && hardDifficulty(p)) startEscape("flee_" + id(target));
				lowerShield(mc);
				tactic("flee_" + id(target));
				flee(target, 24);
			}
			case MELEE, NEUTRAL -> {
				if (hostile && Threats.flying(target)) flyer(mc, d, los, bow);
				else melee(mc, d, los);
			}
		}
		// 這個 tick 換了別的戰術(或瞄不到)：拉到一半的弓收起來，不然會一直拉著、也舉不起盾(H8)
		if (!shooting && hasBowDraw(p)) cancelDraw(mc, drawStopReason(p, k, d, los));
		return blocked != null ? Outcome.BLOCKED : Outcome.CONTINUE;
	}

	/** 舉盾擋：停下 Baritone(走路會轉視角，R1)、對準射手或箭的來向、舉盾。 */
	private void holdGuard(Minecraft mc) {
		halt();
		releaseMoveKeys(mc);
		jumpedForCrit = false;
		sprintWindup = false;
		if (guard.faceAt() != null) Moves.lookAt(mc.player, guard.faceAt());
		raiseShield(mc);
		String src = guard.source();
		tactic(src.startsWith("arrow") || src.startsWith("trident") || src.endsWith("_drawing") ? "shield_vs_bow" : "shield_block");
	}

	/** 開打時自動備戰(S9.1b)：穿上背包裡的護甲、把盾牌換到副手。 */
	private boolean prepare(Minecraft mc) {
		String done = Inv.prepareForCombat(mc);
		if (done.isEmpty()) return false;
		agent.log.log(source, logPrefix + "_equip", done);
		return true;
	}

	/** 記下挨打次數和盾擋次數(盾牌耐久少了 = 擋下一次)。 */
	private void trackDamage(LocalPlayer p) {
		if (p.hurtTime > lastHurtTime) {
			hitsTaken++;
			// 挨打的當下記一筆：誰打的、盾有沒有舉著、正在用什麼戰術(找「放盾被射」這類空檔用)
			var src = p.getLastDamageSource();
			Entity by = src == null ? null : src.getEntity();
			agent.log.log(source, logPrefix + "_hurt", (src == null ? "?" : src.getMsgId()) + " by=" + (by == null ? "?" : id(by))
				+ (by == null ? "" : " dist=" + fmt(by.distanceTo(p))) + " shield=" + (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND)
				+ " tactic=" + tactic + " target=" + id(target));
		}
		lastHurtTime = p.hurtTime;
		var off = p.getOffhandItem();
		int dmg = off.has(DataComponents.BLOCKS_ATTACKS) ? off.getDamageValue() : -1;
		if (dmg >= 0 && lastShieldDamage >= 0 && dmg > lastShieldDamage) shieldBlocks++;
		lastShieldDamage = dmg;
	}

	private boolean canStrikeNow(Minecraft mc, boolean los) {
		return los && inReach(mc) && mc.player.getAttackStrengthScale(0) >= 0.9f;
	}

	/** 暫停(例如 HuntTask 被反射暫時接手)：收盾/收弓、放開按鍵、停下移動，但不寫 fight_summary。 */
	public void suspend(Minecraft mc) {
		agent.danger.setIgnoredEntity(-1);
		sprintWindup = false;
		jumpedForCrit = false;
		if (mc.player != null && mc.gameMode != null) {
			if (hasBowDraw(mc.player)) cancelDraw(mc, "suspended");
			else lowerShield(mc);
		}
		releaseMoveKeys(mc);
		if (mc.options != null && mc.options.keyUse.isDown()) mc.options.keyUse.setDown(false);
		try {
			halt();
		} catch (RuntimeException ignored) {
			// 不在世界裡時 Baritone 可能還沒準備好；按鍵已經放開了
		}
	}

	/** 結束時：放下盾牌或收弓、放開使用鍵、停下移動。斷線時(沒有玩家)只放開按鍵(H9)。 */
	public void release(Minecraft mc) {
		release(mc, "ended");
	}

	/**
	 * 結束並記一筆 {@code fight_summary}(S9.1b：試玩後比較擊殺率、每場掉血、盾擋次數，用來調整
	 * {@link CombatPolicy} 的常數)。
	 *
	 * @param how 結束原因(反射的結束原因；任務是 ended)
	 */
	public void release(Minecraft mc, String how) {
		agent.danger.setIgnoredEntity(-1);
		sprintWindup = false;
		jumpedForCrit = false;
		if (mc.player != null && mc.gameMode != null) {
			if (hasBowDraw(mc.player)) cancelDraw(mc, targetDied() ? "target_died" : how);
			else lowerShield(mc);
			summarize(mc, how);
		}
		releaseMoveKeys(mc);
		if (mc.options != null && mc.options.keyUse.isDown()) mc.options.keyUse.setDown(false);
		try {
			halt();
		} catch (RuntimeException ignored) {
			// 不在世界裡時 Baritone 可能還沒準備好；按鍵已經放開了
		}
	}

	public boolean targetDied() {
		return target != null && (target.isDeadOrDying() || target.getRemovalReason() == Entity.RemovalReason.KILLED);
	}

	/** 只有剛出手的目標才算自己打死的，免得把自然死亡或別人的擊殺算進來。 */
	private boolean recentlyAttackedTarget() {
		return target.getId() == lastHitId && agent.tick() - lastHitTick <= KILL_CREDIT_TICKS;
	}

	private void summarize(Minecraft mc, String how) {
		if (startTick < 0) return;
		LocalPlayer p = mc.player;
		boolean targetDied = targetDied();
		boolean killed = targetDied && recentlyAttackedTarget();
		String result;
		if (p.isDeadOrDying()) result = "died";
		else if (targetDied) result = killed ? "killed" : "target_died";
		else if (outmatched) result = "disengaged";
		else result = how;
		agent.log.log(source, "fight_summary", "targets=" + String.join(",", targets) + " secs=" + fmt((agent.tick() - startTick) / 20.0)
			+ " tactics=" + summary() + " swings=" + swings + " crits=" + crits + " shots=" + shots
			+ " kills=" + (kills + (killed ? 1 : 0)) + " hp=" + Math.round(hpStart) + "->" + Math.round(p.getHealth())
			+ " hits_taken=" + hitsTaken + " shield_blocks=" + shieldBlocks + " fight=" + startTick
			+ " arrow_hits=" + arrowHits + " arrow_embedded=" + arrowsEmbedded + " arrow_unconfirmed=" + arrowsUnconfirmed
			+ " arrow_pending=" + (shots - arrowHits - arrowsEmbedded - arrowsUnconfirmed) + " draw_cancelled=" + drawCancels
			+ " result=" + result);
		startTick = -1;
	}

	private void releaseMoveKeys(Minecraft mc) {
		if (mc == null || mc.options == null) return;
		mc.options.keyUp.setDown(false);
		releaseStepKeys(mc);
		if (waterJumpHeld) mc.options.keyJump.setDown(false);
		waterJumpHeld = false;
		waterForwardHeld = false;
	}

	private void releaseStepKeys(Minecraft mc) {
		if (!stepKeys || mc == null || mc.options == null) return;
		mc.options.keyDown.setDown(false);
		mc.options.keyLeft.setDown(false);
		mc.options.keyRight.setDown(false);
		if (footUp) mc.options.keyUp.setDown(false);
		footUp = false;
		stepKeys = false;
	}

	private void releaseWaterKeys(Minecraft mc) {
		if (mc != null && mc.options != null) {
			if (waterJumpHeld) mc.options.keyJump.setDown(false);
			if (waterForwardHeld) mc.options.keyUp.setDown(false);
		}
		waterJumpHeld = false;
		waterForwardHeld = false;
	}

	private void holdWaterKeys(Minecraft mc, boolean forward) {
		if (mc == null || mc.options == null) return;
		mc.options.keyJump.setDown(true);
		waterJumpHeld = true;
		mc.options.keyUp.setDown(forward);
		waterForwardHeld = forward;
	}

	private static boolean drawingBow(LocalPlayer p) {
		return p.isUsingItem() && Bow.isBow(p.getUseItem());
	}

	private boolean hasBowDraw(LocalPlayer player) {
		return bowDrawSlot >= 0 || drawingBow(player);
	}

	/** 取消拉弓，不射出去。 */
	private void cancelDraw(Minecraft mc, String reason) {
		if (!hasBowDraw(mc.player)) return;
		logDrawCancel(mc.player, reason);
		if (bowDrawSlot >= 0) {
			UseKey.cancelMainHandUse(mc, bowDrawSlot);
			bowDrawSlot = -1;
		} else {
			UseKey.cancelUse(mc);
		}
	}

	private void logDrawCancel(LocalPlayer player, String reason) {
		if (target == null || startTick < 0) return;
		drawCancels++;
		agent.log.log(source, logPrefix + "_draw_cancel", "fight=" + startTick + " target=" + id(target)
			+ " target_id=" + target.getId() + " reason=" + reason + " draw_ticks=" + (drawingBow(player) ? player.getTicksUsingItem() : 0));
	}

	private String drawStopReason(LocalPlayer player, ThreatKind kind, double distance, boolean los) {
		if (drawStopReason != null) return drawStopReason;
		if (!los) return "line_of_sight";
		if (!Bow.bowAndAmmo(player)) return "no_ammo";
		double minimum = kind == ThreatKind.RANGED ? 5 : 3.5;
		if (!keepDrawing(player, distance, minimum)) return "target_too_close";
		if (!clearShot(player)) return "trajectory_blocked";
		return outmatched ? "disengaging" : "tactic_changed";
	}

	// ---- 戰術 ----

	private void melee(Minecraft mc, double d, boolean los) {
		if (kiteReposition(mc)) return;
		CombatPolicy.Fighter me = assessSelf(mc.player);
		List<CombatPolicy.MeleeThreat> others = meleeThreatsNear(mc);
		List<LivingEntity> shooters = archersSeeingMe(mc);
		int targetArmor = Inv.wornArmor(target);
		double targetToughness = Inv.armorToughness(target);
		if (los && target instanceof Enemy && Bow.canShoot(target) && CombatPolicy.preferBowAgainstMelee(d, BOW_START_MIN_DIST, keepDrawing(mc.player, d, CombatPolicy.BOW_CONTINUE_MIN_DIST))
			&& CombatPolicy.worthShooting(me, target.getHealth(), others, rangedPressure(mc, shooters, me, false, false), targetArmor, targetToughness)
			&& shoot(mc, "bow_first", 4.5)) return;
		List<CombatPolicy.MeleeThreat> melee = others;
		// 狩獵牛羊不算牠的傷害；被惹毛會還手的(鐵傀儡)要算
		if (target instanceof Enemy || !hunting || Threats.angry(target)) {
			melee = new ArrayList<>(others);
			melee.add(CombatPolicy.meleeThreatOf(id(target), SurvivalScan.meleeHit(target, id(target))));
		}
		double exposed = rangedPressure(mc, shooters, me, me.shield(), !melee.isEmpty());
		// 主動狩獵(hunting)滿血時照常開打；血量已降到回血線以下又打不贏時及時脫身，避免硬追高傷地獄怪陣亡
		if ((!hunting || me.hard() || me.hp() < Survival.recoverHp(me.stopHp())) && !cannotOutrun(mc)
			&& !CombatPolicy.worthFighting(me, target.getHealth(), d, melee, exposed, false, targetArmor, targetToughness)) {
			logOdds(me, CombatPolicy.expectedLoss(me, target.getHealth(), d, melee, exposed, false, targetArmor, targetToughness), melee.size(), exposed);
			startEscape("disengage_outmatched");
			escape(mc);
			return;
		}
		boolean inOpenWater = WaterFloat.needsSurfaceFloat(mc);
		boolean directWaterChase = CombatPolicy.shouldDirectWaterChase(inOpenWater, los,
			WaterFloat.isOnWaterSurface(mc.level, target));
		if (directWaterChase || (inOpenWater && inReach(mc) && los)) {
			// 在開放水域打水面/岸邊目標：直接邊按空白鍵保持漂浮邊游近揮劍，不交給 Baritone 算深水路徑
			halt();
			holdWaterKeys(mc, directWaterChase && !inReach(mc));
			if (strike(mc)) {
				tactic("melee");
				return;
			}
			if (blocked != null) {
				releaseWaterKeys(mc);
				return;
			}
			if (CombatPolicy.shouldWaitInReach(inReach(mc), los)) {
				Moves.lookAt(mc.player, target.getBoundingBox().getCenter());
				holdWaterKeys(mc, false);
				if (target instanceof Enemy && !Threats.bodySlams(target) && d < 4 && !jumpedForCrit) raiseShield(mc);
				tactic("melee");
				return;
			}
			if (d >= 4) lowerShield(mc);
			Moves.lookAt(mc.player, target.getBoundingBox().getCenter());
			holdWaterKeys(mc, true);
			tactic("melee");
			return;
		}
		releaseWaterKeys(mc);
		if (strike(mc)) {
			tactic("melee");
			return;
		}
		if (blocked != null || blockingSwing) return;
		if (spaceOut(mc)) return;
		// 遠一點或看不到：交給 Baritone 走過去(隔著牆要繞，P3-H4)
		if (plan == Footwork.Plan.NONE || d > FOOTWORK_RANGE || !los) {
			if (jumpedForCrit && !mc.player.onGround()) return;
			if (d >= 4) lowerShield(mc);
			tactic("melee");
			approach(mc);
			return;
		}
		footwork(mc);
	}

	/**
	 * 照 {@link Footwork} 的判斷走一步(S9.1b)：面向目標，直接按方向鍵(倒退、側移)，不交給 Baritone(走路會轉視角)。
	 * 每一步都退不到安全的地方(被逼到牆角、比自己快的怪)才舉盾。跳劈在空中時不動。
	 */
	private void footwork(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (jumpedForCrit && !p.onGround()) return;
		if (!p.onGround()) return;
		// 最先到的是史萊姆、岩漿怪：盾擋一下就扣一大截耐久、也換不到砍的空檔，照站位退開(Threats.bodySlams)
		if (hasShield(mc) && plan.front() != null && !Threats.bodySlams(plan.front())) {
			Vec3 shieldDir = meleeShieldDir(mc, p);
			boolean earlyShield = plan.safeNext() < CORNERED_SHIELD_TICKS
				&& (shieldDir != null || SurvivalScan.isFastChaser(p, plan.front(), plan.front().distanceTo(p)));
			if (plan.cornered() || earlyShield) {
				halt();
				boolean faceOther = shieldDir != null || plan.front() != target;
				if (shieldDir != null) Moves.lookAt(p, p.getEyePosition().add(shieldDir.scale(4)));
				else Moves.lookAt(p, (faceOther ? plan.front() : target).getBoundingBox().getCenter());
				raiseShield(mc);
				tactic("cornered_shield");
				if (plan.step() != null && !faceOther) press(mc, plan.step());
				return;
			}
		}
		// 遠程怪看得到自己、近戰怪還要一陣子才到：先躲到牠們看不到的地方，讓近戰怪跟過來在那裡打(斷視線，S9.1b)
		List<LivingEntity> seeing = archersSeeingMe(mc);
		if (!seeing.isEmpty() && plan.safeNow() > 2 * Footwork.MARGIN) {
			BlockPos spot = coverInTime(mc, seeing, plan.safeNow() - Footwork.MARGIN);
			if (spot != null) {
				relaxShield(mc);
				tactic("fight_from_cover");
				goTo(new GoalBlock(spot), spot);
				return;
			}
		}
		// 一步一步走不近(目標站在高一格、中間有坑)，而且近戰怪暫時打不到自己：交給 Baritone 繞過去
		if (plan.step() == null && !inReach(mc) && noCloserTicks >= StuckPolicy.IDLE_CONFIRM_TICKS && plan.safeNow() >= 2 * Footwork.MARGIN) {
			relaxShield(mc);
			tactic("melee");
			approach(mc);
			return;
		}
		halt();
		Moves.lookAt(p, target.getBoundingBox().getCenter());
		relaxShield(mc);
		if (plan.step() != null) press(mc, plan.step());
		tactic(plan.why());
	}

	/** 兩隻以上近戰怪同時迫近時，用 {@link ShieldGuard#chooseFacing} 挑能同時涵蓋牠們的最佳舉盾朝向。 */
	private Vec3 meleeShieldDir(Minecraft mc, LocalPlayer p) {
		List<ShieldGuard.GuardThreat> close = new ArrayList<>();
		for (Footwork.Foe f : foes(mc)) {
			if (!f.melee() || Threats.bodySlams(f.e())) continue;
			int eta = Footwork.arriveTicks(f, p.position(), p);
			if (eta > SWING_SAFE) continue;
			Vec3 flat = f.e().position().subtract(p.position()).multiply(1, 0, 1);
			if (flat.lengthSqr() > 1e-4) {
				close.add(ShieldGuard.GuardThreat.of(flat.normalize(), eta, ShieldGuard.SEVERITY_MELEE));
			}
		}
		if (close.size() < 2) return null;
		ShieldGuard.FacingChoice choice = ShieldGuard.chooseFacing(close);
		return choice == null ? null : choice.dir();
	}

	/**
	 * 閃箭：面向站位挑的方向衝刺(側移比倒退快，衝刺 0.28 格/tick)，放下盾；站位說原地就閃得開就停著。
	 * 方向鍵下一 tick 開頭放開。
	 */
	private void dodge(Minecraft mc) {
		LocalPlayer p = mc.player;
		halt();
		lowerShield(mc);
		jumpedForCrit = false;
		sprintWindup = false;
		tactic("dodge_arrow");
		Vec3 dir = plan.step();
		if (dir == null) {
			Moves.lookAt(p, target.getBoundingBox().getCenter());
			return;
		}
		Moves.lookAt(p, p.getEyePosition().add(dir.scale(4)));
		mc.options.keyUp.setDown(true);
		footUp = true;
		stepKeys = true;
		if (p.getFoodData().getFoodLevel() > 6 && !p.isUsingItem()) p.setSprinting(true);
	}

	/** 按方向鍵往 dir(水平)走：依目前的視角拆成前後、左右。下一 tick 開頭放開。 */
	private void press(Minecraft mc, Vec3 dir) {
		LocalPlayer p = mc.player;
		double yaw = Math.toRadians(p.getYRot());
		double forward = dir.x * -Math.sin(yaw) + dir.z * Math.cos(yaw);
		double left = dir.x * Math.cos(yaw) + dir.z * Math.sin(yaw);
		mc.options.keyUp.setDown(forward > 0.38);
		mc.options.keyDown.setDown(forward < -0.38);
		mc.options.keyLeft.setDown(left > 0.38);
		mc.options.keyRight.setDown(left < -0.38);
		if (forward > 0.38 && p.isSprinting()) p.setSprinting(false);
		footUp = forward > 0.38;
		stepKeys = true;
	}

	/** 自己還要幾 tick 才能全力出手(冷卻到 0.9)。 */
	private static int cooldownTicks(LocalPlayer p) {
		float s = p.getAttackStrengthScale(0);
		if (s >= 0.9f) return 0;
		return (int) Math.ceil((0.9f - s) * p.getCurrentItemAttackStrengthDelay());
	}

	/** 站位要看的怪：16 格內的威脅加上目標；會飛的近戰怪(幻翼、惱鬼)追不到也躲不掉，不算。 */
	private List<Footwork.Foe> foes(Minecraft mc) {
		LocalPlayer p = mc.player;
		Entity attacker = agent.observation.attacker(mc);
		List<Footwork.Foe> out = new ArrayList<>();
		for (Entity e : threats(mc, TRIGGER_RANGE)) {
			if (!(e instanceof LivingEntity le) || e == target && !(e instanceof Enemy || e == attacker || Threats.angry(e))) continue;
			ThreatKind k = Threats.kind(e, false, p, attacker);
			boolean melee = k != ThreatKind.RANGED && k != ThreatKind.AVOID;
			if (k == ThreatKind.AVOID || melee && Threats.flying(e)) continue;
			out.add(new Footwork.Foe(le, melee, Footwork.speedOf(le), melee ? agent.meleeWatch.readyIn(le, agent.tick()) : -1));
		}
		return out;
	}

	/**
	 * 等冷卻時的站位(S9.1b)：劫毀獸被盾擋下暈眩時不舉盾、猛砍。其他近戰怪(包括拿斧頭的)交給盾和「先擋再砍」：
	 * 拿斧頭的擋一下盾會停用 5 秒，但擋下的那一下沒傷害，牠 20 tick 冷卻內砍兩刀通常就打死(遊戲測試：往後退追不過衛道士，
	 * 被斧頭砍兩下 20 → 9 血)。回傳 true 表示這 tick 已經決定好動作；false 交給呼叫的人舉盾。
	 */
	private boolean spaceOut(Minecraft mc) {
		if (target instanceof Ravager r && r.getStunnedTick() > 0) {
			halt();
			lowerShield(mc);
			Moves.lookAt(mc.player, target.getBoundingBox().getCenter());
			tactic("hit_stunned");
			return true;
		}
		return false;
	}

	/**
	 * 目標(近戰怪)還要幾 tick 能再出手；不適用回傳 -1。只在有盾、牠打得到自己、而且會揮手出招時算：
	 * 暈眩中的劫毀獸、會飛的、遠程的、用身體撞的史萊姆和岩漿怪({@link Threats#bodySlams})不算。還沒看過牠揮手就當成隨時會出手(0)，
	 * 但在牠攻擊距離內等了 {@link #SWING_GIVE_UP} tick 都沒揮過手就不再等。
	 */
	private int swingWindow(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (!hasShield(mc) || !(target instanceof net.minecraft.world.entity.Mob) || Threats.flying(target)
			|| Threats.bodySlams(target) || (target instanceof Ravager r && r.getStunnedTick() > 0)) return -1;
		ThreatKind k = targetKind(mc, false);
		if (k != ThreatKind.MELEE && k != ThreatKind.NEUTRAL) return -1;
		if (!inMobReach(target, p, 0.5)) {
			swingWaitTicks = 0;
			return -1;
		}
		int ready = agent.meleeWatch.readyIn(target, agent.tick());
		if (ready >= 0) {
			swingWaitTicks = 0;
			return ready;
		}
		return ++swingWaitTicks > SWING_GIVE_UP ? -1 : 0;
	}

	/**
	 * 邊打邊吃(ARCHITECTURE §2、§5)：血到停手線就停手回血，回到回來線(停手線 + 6)才不吃。吃什麼照 {@link Survival#pickFood}。
	 * 空檔：剛砍中(怪被擊退)、3.5 格內沒有近戰怪，而且沒有箭或火球快到；等了 2 秒還沒有空檔也吃(挨打不會打斷吃東西，一口 32 tick)。
	 * 開始吃之後吃完這一口才回去打。
	 */
	private boolean eatInGap(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (eatingFood != null) {
			if (p.isUsingItem() && p.getUseItem().is(eatingFood)) {
				halt();
				releaseMoveKeys(mc);
				UseKey.holdOff(mc);
				return true;
			}
			eatingFood = null;
			eatWaitFrom = agent.tick();
		}
		double stop = SurvivalScan.stopHp(mc, agent);
		resting = Survival.resting(resting, SurvivalScan.hp(p), stop);
		if (!resting) {
			eatWaitFrom = -1;
			return false;
		}
		if (eatWaitFrom < 0) eatWaitFrom = agent.tick();
		net.minecraft.world.item.Item food = SurvivalScan.pickFood(p, stop);
		if (food == null) return false;
		boolean waited = agent.tick() - eatWaitFrom >= EAT_WAIT_TICKS;
		boolean gap = (agent.tick() - lastHitTick <= 3 || nearestMelee(mc) > 3.5) && !guard.arrowImminent();
		if (!gap && !waited) return false;
		cancelDraw(mc, "eat");
		lowerShield(mc);
		halt();
		releaseMoveKeys(mc);
		if (!Inv.selectInHand(mc, s -> s.getItem() == food)) return false;
		eatingFood = food;
		UseKey.startEating(mc);
		tactic("eat_in_gap");
		agent.log.log(source, logPrefix + "_eat", Inv.id(food) + " hp=" + fmt(SurvivalScan.hp(p)) + " stop=" + fmt(stop)
			+ (gap ? "" : " no_gap"));
		return true;
	}

	/** 碰撞箱接觸到火方塊(含跨格邊緣)或腳底是火時，立刻走到旁邊沒火、沒岩漿、站得住的一格，優先離目標遠的方向。 */
	private boolean stepOutOfFire(Minecraft mc) {
		LocalPlayer p = mc.player;
		Level level = mc.level;
		BlockPos feet = p.blockPosition();
		if (!touchingFireBlock(level, p.getBoundingBox()) && !isFire(level, feet.below())) return false;
		BlockPos best = null;
		double bestScore = -Double.MAX_VALUE;
		for (Direction dir : Direction.Plane.HORIZONTAL) {
			BlockPos c = feet.relative(dir);
			if (isFire(level, c) || !blockagent.game.HazardScan.standable(level, c)) continue;
			double score = Vec3.atCenterOf(c).distanceToSqr(target.position());
			if (score > bestScore) {
				bestScore = score;
				best = c;
			}
		}
		if (best == null) return false;
		tactic("step_out_of_fire");
		goTo(new GoalBlock(best), best);
		return true;
	}

	private static boolean touchingFireBlock(Level level, AABB box) {
		int minX = Mth.floor(box.minX + 1e-3), maxX = Mth.floor(box.maxX - 1e-3);
		int minY = Mth.floor(box.minY + 1e-3), maxY = Mth.floor(box.maxY - 1e-3);
		int minZ = Mth.floor(box.minZ + 1e-3), maxZ = Mth.floor(box.maxZ - 1e-3);
		for (int x = minX; x <= maxX; x++) {
			for (int y = minY; y <= maxY; y++) {
				for (int z = minZ; z <= maxZ; z++) {
					if (isFire(level, new BlockPos(x, y, z))) return true;
				}
			}
		}
		return false;
	}

	private static boolean isFire(Level level, BlockPos pos) {
		return level.getBlockState(pos).getBlock() instanceof net.minecraft.world.level.block.BaseFireBlock;
	}

	/** 在攻擊打到之前走得到的掩體(走路每 tick 約 0.215 格，再留 2 tick)；來不及或沒有回傳 null。 */
	private BlockPos coverInTime(Minecraft mc, List<? extends Entity> from, int impactTicks) {
		BlockPos spot = coverRoute.choose(mc, from, agent.tick());
		if (spot == null || mc.player.blockPosition().equals(spot)) return null;
		if (impactTicks == Integer.MAX_VALUE) return spot;
		double ticks = Math.sqrt(mc.player.blockPosition().distSqr(spot)) / 0.215 + 2;
		return ticks <= impactTicks ? spot : null;
	}

	/**
	 * 近戰怪打不打得到自己(原版 Mob.isWithinMeleeAttackRange)：牠的碰撞箱往水平方向各加 0.83 格，
	 * 跟自己的碰撞箱重疊就打得到。是分軸比，所以斜角比正面遠(正面約 1.43 格，斜角約 2.0 格)。margin 是額外留的格數。
	 */
	static boolean inMobReach(Entity mob, Entity me, double margin) {
		double reach = mob.getBbWidth() / 2 + 0.828 + me.getBbWidth() / 2 + margin;
		return Math.abs(mob.getX() - me.getX()) <= reach && Math.abs(mob.getZ() - me.getZ()) <= reach
			&& mob.getBoundingBox().minY <= me.getBoundingBox().maxY + margin && me.getBoundingBox().minY <= mob.getBoundingBox().maxY + margin;
	}

	private boolean handlePursuitPressure(Minecraft mc, boolean bow, boolean los) {
		LocalPlayer p = mc.player;
		LivingEntity ranged = rangedObjective != null ? rangedObjective : target;
		double travelSpeed = Footwork.travelSpeed(p);
		double neededDistance = bow && los ? 0 : Math.max(0,
			Math.sqrt(ranged.getBoundingBox().distanceToSqr(p.getEyePosition())) - p.entityInteractionRange());
		int window = CombatPolicy.pursuitWindow(cooldownTicks(p), (int) Math.ceil(neededDistance / travelSpeed), Footwork.MARGIN);
		Footwork.Foe nearest = null;
		int reachIn = Integer.MAX_VALUE;
		for (Entity e : threats(mc, 6)) {
			if (!(e instanceof LivingEntity mob) || e == ranged || e instanceof Creeper || !handlesPursuer(mc, mob)
				|| !p.hasLineOfSight(e) || Math.abs(e.getY() - p.getY()) > 3) continue;
			boolean flying = Threats.flying(e);
			if (e instanceof Vex vex && !vex.isCharging() && !inMobReach(e, p, 0.5)) continue;
			double speed = flying ? Footwork.flyingPursuitSpeed(mob) : Footwork.speedOf(mob);
			var foe = new Footwork.Foe(mob, true, speed, agent.meleeWatch.readyIn(mob, agent.tick()));
			int arrival = Footwork.arriveTicks(foe, p.position(), p);
			if (arrival < reachIn || (arrival == reachIn && nearest != null && speed > nearest.speed())) {
				nearest = foe;
				reachIn = arrival;
			}
		}
		pursuerReachIn = reachIn;
		if (rangedObjective != null) {
			if (agent.tick() - lastFrontTick < FRONT_COOLDOWN || reachIn < window) return false;
			return resumeRangedPursuit(mc);
		}
		if (nearest == null || reachIn >= window) {
			pursuer = null;
			return false;
		}
		LivingEntity approaching = nearest.e();
		if (pursuer != approaching) {
			pursuer = approaching;
			pressureSince = agent.tick();
		}
		int safeStepIn = reachIn;
		if (plan.step() != null) {
			Vec3 next = p.position().add(plan.step().scale(travelSpeed * Footwork.STEP_TICKS));
			safeStepIn = Footwork.arriveTicks(nearest, next, p);
		}
		if (CombatPolicy.shouldFightPursuer(reachIn, safeStepIn, window, (int) (agent.tick() - pressureSince),
			nearest.speed(), travelSpeed, Footwork.MARGIN, !Threats.flying(approaching))) {
			rangedObjective = ranged;
			retargetFront(approaching);
			BlockPos cover = coverInTime(mc, List.of(ranged), reachIn);
			if (cover != null) goTo(new GoalBlock(cover), cover);
			return true;
		}
		if (reachIn > Footwork.MARGIN || (reachIn > 2 && canStrikeNow(mc, los))) return false;
		return checkPursuer(mc, approaching);
	}

	private boolean checkPursuer(Minecraft mc, LivingEntity approaching) {
		LocalPlayer p = mc.player;
		if (p.isWithinEntityInteractionRange(approaching, 0) && p.getAttackStrengthScale(0) >= 0.9f) {
			cancelDraw(mc, "melee_pressure");
			selectMeleeWeapon(mc, approaching);
			if (p.getAttackStrengthScale(0) >= 0.9f && agent.guard.canAttack(approaching).allowed()) {
				halt();
				Moves.lookAt(p, approaching.getBoundingBox().getCenter());
				attackTarget(mc, approaching, false);
				tactic("check_pursuer");
				return true;
			}
		}
		if (!hasShield(mc) || Threats.bodySlams(approaching) || !inMobReach(approaching, p, 0.5)
			|| !ShieldGuard.canSafelyStop(mc, agent.observation.attacker(mc), approaching.position())) return false;
		halt();
		Moves.lookAt(p, approaching.getBoundingBox().getCenter());
		raiseShield(mc);
		tactic("guard_pursuer");
		return true;
	}

	private void retargetFront(LivingEntity front) {
		lastFrontTick = agent.tick();
		engageTarget(front);
		agent.log.log(source, logPrefix + "_retarget", id(front) + " front_runner dist=" + fmt(front.distanceTo(Minecraft.getInstance().player)));
		tactic("front_runner");
	}

	/** 深海守衛瞄準自己時找掩體，尖牙則避開實際會咬到的落點。 */
	private boolean dodgeUnblockable(Minecraft mc) {
		LocalPlayer p = mc.player;
		List<LivingEntity> lasers = new ArrayList<>();
		for (Guardian g : mc.level.getEntitiesOfClass(Guardian.class, p.getBoundingBox().inflate(TRIGGER_RANGE), Guardian::isAlive)) {
			if (g.getActiveAttackTarget() == p && p.hasLineOfSight(g)) lasers.add(g);
		}
		if (!lasers.isEmpty()) {
			BlockPos spot = coverRoute.choose(mc, lasers, agent.tick());
			if (spot != null && !p.blockPosition().equals(spot)) {
				lowerShield(mc);
				cancelDraw(mc, "laser");
				tactic("break_laser_los");
				goTo(new GoalBlock(spot), spot);
				return true;
			}
		}
		return dodgeFangs(mc);
	}

	private boolean dodgeFangs(Minecraft mc) {
		LocalPlayer p = mc.player;
		// 尖牙在開始動畫後約 8 tick 咬一次。同步剛到或動畫過半以前都視為有風險。
		AABB body = p.getBoundingBox();
		Vec3 velocity = p.getDeltaMovement().multiply(1, 0, 1);
		List<EvokerFangs> fangs = mc.level.getEntitiesOfClass(EvokerFangs.class, body.inflate(4),
			fang -> fang.getAnimationProgress(0f) < 0.5f);
		// 近距離尖牙會在施法者 1.5/2.5 格形成兩圈，生成前先為自己留出空間。
		Evoker caster = fangs.isEmpty() ? mc.level.getEntitiesOfClass(Evoker.class, body.inflate(3.2),
			ev -> ev.isAlive() && ev.distanceTo(p) < 3.2 && p.hasLineOfSight(ev) && evokerSpell(ev) == FANGS)
			.stream().min(java.util.Comparator.comparingDouble(p::distanceToSqr)).orElse(null) : null;
		if (caster == null && !fangsHit(fangs, body.inflate(0.2, 0, 0.2).expandTowards(velocity.scale(3)))) return false;

		Vec3 forward = target.position().subtract(p.position()).multiply(1, 0, 1).normalize();
		Vec3 move = null;
		double best = -Double.MAX_VALUE;
		for (int i = 0; i < 8; i++) {
			double angle = i * Math.PI / 4;
			Vec3 dir = new Vec3(Math.cos(angle), 0, Math.sin(angle));
			Vec3 step = dir.scale(0.85);
			if (!Footwork.walkable(mc.level, p, p.position().add(step.scale(0.5)))
				|| !Footwork.walkable(mc.level, p, p.position().add(step)) || fangsHit(fangs, body.move(step))) continue;
			double score = (outmatched ? -1 : 1) * dir.dot(forward) + 0.25 * dir.dot(velocity.normalize());
			if (caster != null) score = p.position().add(step).distanceToSqr(caster.position());
			if (score > best) {
				best = score;
				move = dir;
			}
		}
		lowerShield(mc);
		cancelDraw(mc, "fangs");
		halt();
		releaseWaterKeys(mc);
		if (move != null) {
			Moves.lookAt(p, p.getEyePosition().add(move));
			mc.options.keyUp.setDown(true);
			footUp = true;
			stepKeys = true;
			if (p.getFoodData().getFoodLevel() > 6) p.setSprinting(true);
		}
		tactic("dodge_fangs");
		return true;
	}

	private static byte evokerSpell(Evoker evoker) {
		return evoker.getEntityData().get(SpellcasterIllagerAccessor.blockagent$spellCastingId());
	}

	private static boolean fangsHit(List<EvokerFangs> fangs, AABB body) {
		return fangs.stream().anyMatch(fang -> fang.getBoundingBox().inflate(0.2, 0, 0.2).intersects(body));
	}

	/** 6 格內、除了目前交戰目標的近戰威脅數量。 */
	private List<CombatPolicy.MeleeThreat> meleeThreatsNear(Minecraft mc) {
		LocalPlayer p = mc.player;
		Entity attacker = agent.observation.attacker(mc);
		List<CombatPolicy.MeleeThreat> out = new ArrayList<>();
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(6), e -> Threats.isThreat(e, p, attacker))) {
			ThreatKind k = Threats.kind(e, false, p, attacker);
			if (e != target && e.distanceTo(p) <= 6 && k != ThreatKind.RANGED && k != ThreatKind.AVOID) {
				out.add(CombatPolicy.meleeThreatOf(id(e), SurvivalScan.meleeHit(e, id(e))));
			}
		}
		return out;
	}

	/** 引爆比持續追擊、舉盾擋箭或走向原本的掩體更急迫。 */
	private void avoidExplosion(Minecraft mc, Creeper creeper) {
		cancelDraw(mc, "creeper_fuse");
		jumpedForCrit = false;
		sprintWindup = false;
		releaseMoveKeys(mc);
		LocalPlayer p = mc.player;
		if (hasShield(mc) && creeper.distanceTo(p) < CREEPER_SHIELD_DIST && creeper.getSwelling(1f) > CREEPER_SHIELD_SWELL) {
			tactic("creeper_shield");
			halt();
			Moves.lookAt(p, creeper.getBoundingBox().getCenter());
			raiseShield(mc);
		} else {
			lowerShield(mc);
			if (!"creeper_run".equals(tactic)) {
				halt();
				lastPathTick = -1000;
			}
			tactic("creeper_run");
			// 跑出爆炸範圍(ARCHITECTURE §4.2：威力 × 2，苦力怕 6、充能 12)再多 2 格
			flee(creeper, (int) Math.ceil(explosionRange(creeper)) + 2);
		}
	}

	private void creeper(Minecraft mc, Creeper c, double d, boolean los, boolean bow) {
		if (c.getSwellDir() > 0) {
			avoidExplosion(mc, c);
			return;
		}
		if (backoff > 0) {
			sprintWindup = false;
			releaseMoveKeys(mc);
			backoff--;
			flee(c, 5);
			return;
		}
		if (bow && los && (d >= 5 || keepDrawing(mc.player, d, 3.5)) && worthShooting(mc) && shoot(mc, "bow_creeper", 4.5)) {
			sprintWindup = false;
			releaseMoveKeys(mc);
			return;
		}
		// 衝刺擊退：出手前一 tick 先切好近戰武器，再按住前進並開衝刺，避免下一 tick 換武器重設冷卻
		if (!sprintWindup && los && inReach(mc) && !mc.player.isSprinting() && mc.player.getFoodData().getFoodLevel() > 6
			&& mc.player.onGround()) {
			selectMeleeWeapon(mc, target);
			if (mc.player.getAttackStrengthScale(0) >= 0.9f) {
				halt();
				lowerShield(mc);
				Moves.lookAt(mc.player, c.getBoundingBox().getCenter());
				mc.options.keyUp.setDown(true);
				mc.player.setSprinting(true);
				sprintWindup = true;
				return;
			}
		}
		sprintWindup = false;
		if (strike(mc)) {
			releaseMoveKeys(mc);
			tactic("hit_and_back");
			backoff = 12;
			return;
		}
		releaseMoveKeys(mc);
		if (blocked != null || CombatPolicy.shouldWaitInReach(inReach(mc), los)) return;
		approach(mc);
	}

	private void ranged(Minecraft mc, double d, boolean los) {
		CombatPolicy.Fighter me = assessSelf(mc.player);
		List<LivingEntity> archers = archersSeeingMe(mc);
		List<CombatPolicy.MeleeThreat> melee = meleeThreatsNear(mc);
		double exposed = rangedPressure(mc, archers, me, me.shield(), !melee.isEmpty());
		double shooters = rangedPressure(mc, archers, me, false, false);
		boolean canShoot = me.bow() && los && clearShot(mc.player);
		boolean stalled = StuckPolicy.isStalled(StuckPolicy.Category.COMBAT, noCloserTicks);
		int targetArmor = Inv.wornArmor(target);
		double targetToughness = Inv.armorToughness(target);
		CombatPolicy.RangedStance st = CombatPolicy.rangedStance(me, d, canShoot, stalled, target.getHealth(),
			melee, exposed, shooters, targetArmor, targetToughness);
		if (canShoot && keepDrawing(mc.player, d, 5)
			&& CombatPolicy.worthShooting(me, target.getHealth(), melee, shooters, targetArmor, targetToughness)) st = CombatPolicy.RangedStance.SHOOT;
		if (hunting && !me.hard() && st == CombatPolicy.RangedStance.COVER) {
			st = me.shield() ? CombatPolicy.RangedStance.GUARD_ADVANCE : CombatPolicy.RangedStance.CHARGE;
		}
		boolean summoning = target instanceof Evoker ev && los && me.hp() >= Survival.recoverHp(me.stopHp())
			&& evokerSpell(ev) == SUMMON_VEX
			&& st != CombatPolicy.RangedStance.SHOOT && st != CombatPolicy.RangedStance.COVER;
		if (summoning) st = CombatPolicy.RangedStance.CHARGE;
		if (st != CombatPolicy.RangedStance.AMBUSH) ambushing = false;
		if (st == CombatPolicy.RangedStance.SHOOT) {
			if (shoot(mc, "bow_duel", 5)) return;
			st = CombatPolicy.rangedStance(me, d, false, stalled, target.getHealth(), melee, exposed, shooters, targetArmor, targetToughness);
			if (hunting && !me.hard() && st == CombatPolicy.RangedStance.COVER) st = CombatPolicy.RangedStance.CHARGE;
		}
		if (st == CombatPolicy.RangedStance.AMBUSH) {
			ambush(mc);
			return;
		}
		if (st == CombatPolicy.RangedStance.COVER) {
			if (!hunting && cannotOutrun(mc)) {
				// 8 格內有跑不掉的快怪(例如豬布林蠻兵)：不可背對牠往後躲遠程怪，改回正面處理追兵(ARCHITECTURE §5.2)。
				LivingEntity chaser = SurvivalScan.cannotOutrunChaser(mc, agent);
				if (chaser != null && chaser != target && mc.player.hasLineOfSight(chaser)) {
					retargetFront(chaser);
					return;
				}
				st = me.shield() ? CombatPolicy.RangedStance.GUARD_ADVANCE : CombatPolicy.RangedStance.CHARGE;
			} else {
				if (!outmatched) {
					logOdds(me, CombatPolicy.expectedLoss(me, target.getHealth(), d, melee, exposed, true, targetArmor, targetToughness),
						melee.size(), exposed);
				}
				startEscape("back_off");
				escape(mc);
				return;
			}
		}
		if (strike(mc)) {
			tactic(summoning ? "press_during_summon" : "charge");
			return;
		}
		if (blocked != null) return;
		if (CombatPolicy.shouldWaitInReach(inReach(mc), los)) {
			if (d < 4 && !jumpedForCrit) raiseShield(mc);
			return;
		}
		// 兩輪射擊之間：放下盾牌往前衝(牠再拉弓時 ShieldGuard 會先擋)
		lowerShield(mc);
		if (summoning) tactic("press_during_summon");
		else tactic(st == CombatPolicy.RangedStance.GUARD_ADVANCE ? "shield_advance" : "charge");
		approach(mc);
	}

	/**
	 * 沒弓時的地獄幽靈：往遠處跑沒用(射程 64 格)，躲起來也打不死牠。停下來面向牠舉盾，
	 * 火球飛進攻擊距離時 {@link Deflect} 會放盾把它打回去(反彈的火球對牠是 1000 點傷害)；沒打到也有盾擋爆炸。
	 */
	private void hideFromGhast(Minecraft mc, boolean los) {
		halt();
		if (!los) {
			lowerShield(mc);
			tactic("wait_for_ghast");
			return;
		}
		Moves.lookAt(mc.player, target.getBoundingBox().getCenter());
		raiseShield(mc);
		tactic("shield_vs_ghast");
	}

	/** 會飛的(幻翼、惱鬼)：追不到，等牠飛近再打，有弓就射。 */
	private void flyer(Minecraft mc, double d, boolean los, boolean bow) {
		if (bow && los && (d > 4 || keepDrawing(mc.player, d, 3.5)) && worthShooting(mc) && shoot(mc, "bow", 4)) return;
		if (strike(mc)) {
			tactic("hit_when_close");
			return;
		}
		if (blocked != null) return;
		halt();
		tactic("wait_for_flyer");
		Moves.lookAt(mc.player, target.getBoundingBox().getCenter());
		if (d < 6) raiseShield(mc);
	}

	/** 決定脫身時記下勝算的依據(試玩後調 CombatPolicy 常數用)。 */
	private void logOdds(CombatPolicy.Fighter me, double loss, int melee, double exposed) {
		if (outmatched) return;
		agent.log.log(source, logPrefix + "_odds", id(target) + " expected_loss=" + fmt(loss) + " hp=" + fmt(me.hp()) + " melee=" + melee
			+ " ranged_exposed=" + fmt(exposed) + " armor=" + me.armor() + " weapon=" + fmt(me.weaponDamage()) + " shield=" + me.shield()
			+ " difficulty=" + Minecraft.getInstance().level.getLevelData().getDifficulty().getSerializedName());
	}

	/**
	 * 埋伏：打得贏但追不近(骷髏邊退邊射)。躲到擋住射手的位置等牠繞過來，走進攻擊距離就砍；
	 * 找不到(或走不到)掩體就重新算「走不近」，再往前推。不是脫身，不會一直跑。
	 */
	private void ambush(Minecraft mc) {
		ambushing = true;
		if (strike(mc)) {
			tactic("hit_from_cover");
			return;
		}
		if (blocked != null) return;
		List<LivingEntity> seeing = archersSeeingMe(mc);
		if (!seeing.isEmpty()) {
			BlockPos spot = coverRoute.choose(mc, seeing, agent.tick());
			if (spot == null) {
				// 附近沒有走得到的掩體可以埋伏：重新往前推
				ambushing = false;
				noCloserTicks = 0;
				closest = target.distanceTo(mc.player);
				return;
			}
			if (!mc.player.blockPosition().equals(spot)) {
				lowerShield(mc);
				tactic("ambush_from_cover");
				goTo(new GoalBlock(spot), spot);
				return;
			}
		}
		// 躲好了：停下來等牠繞過來(箭飛來時 ShieldGuard 會先擋)
		halt();
		tactic("ambush_from_cover");
	}

	private void startEscape(String tactic) {
		if (outmatched) return;
		outmatched = true;
		ambushing = false;
		escapeTactic = tactic;
		unseenTicks = 0;
		coverRoute.clear();
		agent.danger.setIgnoredEntity(-1);
	}

	/**
	 * 脫身(R7、S9.1b)：射手看得到自己時，先躲到擋住所有射手、而且離射手比現在更遠的位置(不會往回躲)；
	 * 沒有射手看得到(或找不到/走不到掩體)就往遠離整群怪的方向跑。遠程目標繞過來走進攻擊距離時照樣砍。
	 */
	private void escape(Minecraft mc) {
		LocalPlayer p = mc.player;
		List<LivingEntity> seeing = archersSeeingMe(mc);
		unseenTicks = seeing.isEmpty() && !anyThreatSees(mc) ? unseenTicks + 1 : 0;
		if (!hardDifficulty(p) && !p.isEyeInFluid(FluidTags.WATER) && targetKind(mc, false) == ThreatKind.RANGED) {
			if (strike(mc)) {
				tactic("hit_from_cover");
				return;
			}
			if (blocked != null) return;
		}
		lowerShield(mc);
		double meleeDist = nearestMelee(mc);
		if (!seeing.isEmpty() && meleeDist > Survival.MELEE_RANGE) {
			BlockPos spot = coverRoute.choose(mc, seeing, agent.tick());
			if (spot != null && CombatPolicy.shouldUseEscapeCover(meleeDist, nearestThreatTo(mc, spot), Survival.MELEE_RANGE, ESCAPE_COVER_MIN_DIST)) {
				tactic("hide_from_" + id(seeing.getFirst()));
				if (!p.blockPosition().equals(spot)) goTo(new GoalBlock(spot), spot);
				else halt();
				return;
			}
		}
		tactic(escapeTactic);
		fleeAll(mc, hardDifficulty(p) ? 24 : TRIGGER_RANGE + 6);
	}

	/**
	 * 跑不掉(ARCHITECTURE §5.2，{@link SurvivalScan#cannotOutrun})：8 格內有跑得跟自己差不多快的近戰怪(衛道士、豬布林、掠奪者、小殭屍…)
	 * 或終界使者，逃只會背對牠挨打(遊戲測試：困難模式逃離衛道士 30 秒，20 → 12 血)：不脫身、照站位和盾打，邊打邊找空檔吃。
	 */
	private boolean cannotOutrun(Minecraft mc) {
		return SurvivalScan.cannotOutrun(mc, agent);
	}

	/** 往遠離 24 格內所有威脅的方向跑(節流重規劃：4 格內有怪半秒一次、否則 1.5 秒一次)。 */
	private void fleeAll(Minecraft mc, double distance) {
		long now = agent.tick();
		int interval = nearestThreat(mc, 4) <= 4 ? 10 : 30;
		if (now - lastFleeAllTick < interval && Bari.busy()) return;
		List<BlockPos> from = new ArrayList<>();
		for (Entity e : threats(mc, 24)) from.add(e.blockPosition());
		if (from.isEmpty()) from.add(target.blockPosition());
		lastFleeAllTick = now;
		pathKey = from.getFirst();
		lastPathTick = now;
		releaseWaterKeys(mc);
		mover.path(new GoalRunAway(distance, from.toArray(new BlockPos[0])));
	}

	/** range 格內的威脅(包含目標)。 */
	private List<Entity> threats(Minecraft mc, double range) {
		LocalPlayer p = mc.player;
		Entity attacker = agent.observation.attacker(mc);
		List<Entity> out = new ArrayList<>();
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(range), e -> e == target || Threats.isThreat(e, p, attacker))) {
			if (e.isAlive() && e.distanceTo(p) <= range) out.add(e);
		}
		return out;
	}

	private double nearestThreat(Minecraft mc, double range) {
		double best = Double.MAX_VALUE;
		for (Entity e : threats(mc, range)) best = Math.min(best, e.distanceTo(mc.player));
		return best;
	}

	private double nearestThreatTo(Minecraft mc, BlockPos spot) {
		Vec3 center = Vec3.atBottomCenterOf(spot);
		double best = Double.MAX_VALUE;
		for (Entity e : threats(mc, 24)) best = Math.min(best, center.distanceTo(e.position()));
		return best;
	}

	private double nearestMelee(Minecraft mc) {
		double best = Double.MAX_VALUE;
		Entity attacker = agent.observation.attacker(mc);
		for (Entity e : threats(mc, 8)) {
			if (Threats.kind(e, false, mc.player, attacker) != ThreatKind.RANGED) best = Math.min(best, e.distanceTo(mc.player));
		}
		return best;
	}

	/** 苦力怕的爆炸範圍(威力 × 2)：一般 6、充能 12(Hazards，26.3 javap Creeper.explodeCreeper)。 */
	public static double explosionRange(Creeper c) {
		return 2 * (c.isPowered() ? Hazards.CHARGED_CREEPER_POWER : Hazards.CREEPER_POWER);
	}

	/** 正在膨脹、自己在牠爆炸範圍內({@link Hazards#explosionTouches})的最近一隻苦力怕。 */
	public static Creeper nearestSwellingCreeper(Minecraft mc) {
		LocalPlayer p = mc.player;
		Creeper nearest = null;
		double best = Double.MAX_VALUE;
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(2 * Hazards.CHARGED_CREEPER_POWER), x -> x instanceof Creeper c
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

	private boolean anyThreatSees(Minecraft mc) {
		for (Entity e : threats(mc, TRIGGER_RANGE)) if (mc.player.hasLineOfSight(e)) return true;
		return false;
	}

	/** 在射程內看得到自己的遠程怪；16 格外的(烈焰使者等)要正在攻擊或打過自己才算。 */
	private List<LivingEntity> archersSeeingMe(Minecraft mc) {
		List<LivingEntity> out = new ArrayList<>();
		Entity attacker = agent.observation.attacker(mc);
		for (Entity e : threats(mc, Threats.MAX_RANGE)) {
			double d = e.distanceTo(mc.player);
			if (d > Threats.attackRange(e) || (d > TRIGGER_RANGE && e != target && e != attacker && !Threats.angry(e))) continue;
			if (e instanceof LivingEntity le && Threats.kind(e, true, mc.player, attacker) == ThreatKind.RANGED
				&& mc.player.hasLineOfSight(e)) out.add(le);
		}
		return out;
	}

	/**
	 * 以每 2 秒一發的射手為單位；困難骷髏每秒一箭。困難混戰在揮劍或轉向時會露出空檔，正面射手仍算半數。
	 */
	private double rangedPressure(Minecraft mc, List<LivingEntity> archers, CombatPolicy.Fighter me, boolean shield, boolean meleeClose) {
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
			if (facing.lengthSqr() < 1e-4 || dir.lengthSqr() < 1e-4) continue;
			if (dir.normalize().dot(facing.normalize()) < CombatPolicy.SHIELD_FRONT_COS) pressure += rate;
			else if (me.hard() && (meleeClose || archers.size() > 1)) pressure += rate * 0.5;
		}
		return pressure;
	}

	// ---- 動作 ----

	/** 依身旁有沒有受保護生物挑近戰武器並切到主手，回傳實際使用的武器數值。 */
	private Inv.Weapon selectMeleeWeapon(Minecraft mc, LivingEntity opponent) {
		LocalPlayer p = mc.player;
		if (RuleGuard.protectedNearTarget(p, opponent) != null) {
			if (!Inv.selectBestWeapon(mc, s -> s.is(ItemTags.AXES))) Inv.selectInHand(mc, s -> !s.is(ItemTags.SWORDS));
			return Inv.bestWeapon(p, s -> s.is(ItemTags.AXES));
		}
		Inv.selectBestWeapon(mc, s -> true);
		return Inv.bestWeapon(p, s -> true);
	}

	/**
	 * 在攻擊距離內、冷卻滿了就打。打了回傳 true；被守門員擋下時記在 {@link #blocked}。
	 * 用劍或斧頭、條件允許時先起跳，往下掉時才砍(跳劈暴擊 1.5 倍)。
	 */
	private boolean strike(Minecraft mc) {
		LocalPlayer p = mc.player;
		// 隔著方塊打不到(原版玩家也打不到)：先走過去(M14)
		if (!inReach(mc) || !p.hasLineOfSight(target)) {
			jumpedForCrit = false;
			return false;
		}
		halt();
		Moves.lookAt(p, target.getBoundingBox().getCenter());
		// 先換武器再看冷卻：換手上的東西會重設冷卻。
		// 目標旁邊有玩家、寵物或村民時不用劍：劍的橫掃會打到牠們(M14)，改用斧頭或其他東西
		Inv.Weapon weapon = selectMeleeWeapon(mc, target);
		float cd = p.getAttackStrengthScale(0);
		boolean crit = false;
		// 先擋再砍：牠快能出手時舉盾等這一下打在盾上，剛揮完才放盾砍
		int swingIn = swingWindow(mc);
		if (swingIn >= 0 && swingIn < SWING_SAFE && !(jumpedForCrit && !p.onGround())) {
			jumpedForCrit = false;
			raiseShield(mc);
			blockingSwing = true;
			tactic("block_then_hit");
			return false;
		}
		// 跳起來掉進水裡或抓到梯子：fallDistance 歸零，等不到暴擊，改平砍
		if (jumpedForCrit && !p.onGround() && !p.isInLiquid() && !p.onClimbable()) {
			if (!CombatPolicy.critReady(false, p.fallDistance, cd)) return false;
			crit = true;
		} else {
			jumpedForCrit = false;
			// 苦力怕要的是擊退，不跳；擋箭空檔直接平砍，不放盾起跳
			// 跳劈約 10 tick 才落下：起跳前最快的近戰怪要在這之後才打得到自己(站位算的，S9.1b)
			if (!(target instanceof Creeper) && Math.min(plan.safeNow(), pursuerReachIn) >= CRIT_SAFE
				&& CombatPolicy.shouldJumpForCrit(p.onGround(), p.isInLiquid(), p.onClimbable(),
				headroom(mc), weapon.interval(), cd, guardActive)) {
				lowerShield(mc);
				p.jumpFromGround();
				jumpedForCrit = true;
				return false;
			}
			if (cd < 0.9f) return false;
		}
		RuleGuard.Verdict v = agent.guard.canAttack(target);
		if (!v.allowed()) {
			blocked = v;
			jumpedForCrit = false;
			if (!hunting) {
				if (agent.tick() - lastHoldLog >= 20) {
					lastHoldLog = agent.tick();
					agent.log.log(source, logPrefix + "_hold", v.reason());
				}
				flee(target, 5);
			}
			return false;
		}
		attackTarget(mc, target, crit);
		return true;
	}

	private void attackTarget(Minecraft mc, LivingEntity opponent, boolean crit) {
		LocalPlayer p = mc.player;
		lowerShield(mc);
		// 原版暴擊不能在衝刺中
		if (crit && p.isSprinting()) p.setSprinting(false);
		int swingNow = agent.meleeWatch.readyIn(opponent, agent.tick());
		agent.log.log(source, logPrefix + "_attack", id(opponent) + " 距離 " + fmt(opponent.distanceTo(p)) + (crit ? " crit" : "")
			+ (swingNow >= 0 ? " swing_in=" + swingNow : ""));
		agent.meleeWatch.recordAttack(opponent.getId(), agent.tick(), source, agent.log);
		mc.gameMode.attack(p, opponent);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		hits++;
		swings++;
		if (crit) crits++;
		jumpedForCrit = false;
		if (opponent == target) {
			lastHitId = target.getId();
			lastHitTick = agent.tick();
			ambushing = false;
			// 打中會把目標擊退：從這裡重新算「走不近」(R2)
			closest = target.distanceTo(p);
			noCloserTicks = 0;
		} else {
			targets.add(id(opponent));
		}
	}

	/** 頭上兩格內沒有方塊，跳得起來。 */
	private static boolean headroom(Minecraft mc) {
		BlockPos head = mc.player.blockPosition().above(2);
		return mc.level.getBlockState(head).getCollisionShape(mc.level, head).isEmpty();
	}

	private CombatPolicy.Fighter assessSelf(LocalPlayer p) {
		CombatPolicy.Fighter me = assess(p, SurvivalScan.stopHp(Minecraft.getInstance(), agent));
		return me.bow() && !readyToShoot(p) ? me.withBow(false) : me;
	}

	private boolean worthShooting(Minecraft mc) {
		CombatPolicy.Fighter me = assessSelf(mc.player);
		return CombatPolicy.worthShooting(me, target.getHealth(), meleeThreatsNear(mc),
			rangedPressure(mc, archersSeeingMe(mc), me, false, false), Inv.wornArmor(target), Inv.armorToughness(target));
	}

	private static boolean keepDrawing(LocalPlayer player, double distance, double minimum) {
		return drawingBow(player) && CombatPolicy.canContinueDraw(distance, minimum, player.getTicksUsingItem());
	}

	private int findLoadedCrossbow(LocalPlayer p) {
		// 發射後，客戶端要等伺服器同步，快捷列上的弩才會從已裝填變成空弩；若有第二把已裝填的弩仍可使用。
		boolean skipFired = firedCrossbowSlot >= 0 && agent.tick() - crossbowFiredAt <= ArcheryLog.SPAWN_WAIT_TICKS
			&& Bow.loadedArrowCrossbow(p.getInventory().getItem(firedCrossbowSlot));
		if (!skipFired) firedCrossbowSlot = -1;
		var inv = p.getInventory();
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			if (skipFired && i == firedCrossbowSlot) continue;
			var stack = inv.getItem(i);
			if (!stack.isEmpty() && Bow.loadedArrowCrossbow(stack)) return i;
		}
		return -1;
	}

	private boolean readyToShoot(LocalPlayer p) {
		return findLoadedCrossbow(p) >= 0 || Bow.bowAndAmmo(p);
	}

	private Ballistics.Model shotModel(LocalPlayer p) {
		return Bow.model(!drawingBow(p) && findLoadedCrossbow(p) >= 0);
	}

	private boolean clearShot(LocalPlayer p) {
		return Bow.canShoot(target) && Bow.hasClearShot(p, target, shotModel(p));
	}

	/** 用已裝填的弩，或拉弓到滿弓/安全距離下限。失去射線時由呼叫端切回近戰或掩護。 */
	private boolean shoot(Minecraft mc, String label, double releaseDistance) {
		LocalPlayer p = mc.player;
		if (!Bow.canShoot(target)) return false;
		if (drawingBow(p)) {
			if (p.getTicksUsingItem() >= Bow.FULL_DRAW || p.getTicksUsingItem() >= 14 && target.distanceTo(p) <= releaseDistance) {
				return releaseArrow(mc, label);
			}
			if (!clearShot(p)) {
				drawStopReason = "trajectory_blocked";
				return false;
			}
			halt();
			if (!Bow.aim(p, target, Ballistics.ARROW)) {
				drawStopReason = "trajectory_blocked";
				return false;
			}
			tactic(kiteWhileDrawing(mc) ? "kite_draw" : label);
			shooting = true;
			return true;
		}
		if (bowDrawSlot >= 0) cancelDraw(mc, "bow_state_changed");
		int crossbowSlot = findLoadedCrossbow(p);
		boolean crossbow = crossbowSlot >= 0;
		if (!crossbow && !Bow.bowAndAmmo(p)) return false;
		Ballistics.Model model = Bow.model(crossbow);
		if (!Bow.hasClearShot(p, target, model)) return false;
		if (p.isUsingItem()) {
			if (p.getUsedItemHand() != InteractionHand.OFF_HAND) return false;
			lowerShield(mc);
		}
		if (crossbow) {
			if (crossbowSlot >= 9 && firedCrossbowSlot >= 0 && p.getInventory().getSelectedSlot() == firedCrossbowSlot) {
				p.getInventory().setSelectedSlot((firedCrossbowSlot + 1) % 9);
			}
			if (!Inv.selectSlotInHand(mc, crossbowSlot)) return false;
		} else if (!Inv.selectInHand(mc, Bow::isBow)) {
			return false;
		}
		halt();
		if (!Bow.aim(p, target, model)) return false;
		tactic(label);
		if (crossbow) {
			if (!crossbowAimSettled(p)) return true;
			if (!agent.guard.canShoot(p, model, p.getMainHandItem()).allowed()) {
				tactic("hold_fire_protected_in_line");
				return false;
			}
			if (!mc.gameMode.useItem(p, InteractionHand.MAIN_HAND).consumesAction()) return false;
			firedCrossbowSlot = p.getInventory().getSelectedSlot();
			crossbowFiredAt = agent.tick();
			recordShot(p, "crossbow", 0);
			startKite(mc);
			return true;
		}
		bowDrawSlot = p.getInventory().getSelectedSlot();
		UseKey.startUsing(mc, InteractionHand.MAIN_HAND);
		shooting = drawingBow(p);
		return shooting;
	}

	static boolean shouldResetOutmatchedOnRetarget(boolean targetDied, String escapeTactic) {
		return targetDied || "leave_deep_water".equals(escapeTactic);
	}

	static boolean crossbowAimChanged(float yaw, float refYaw, float pitch, float refPitch) {
		return Math.abs(Mth.wrapDegrees(yaw - refYaw)) > 4 || Math.abs(pitch - refPitch) > 4;
	}

	/** 原版弩使用伺服器上一個實體 tick 的頭部朝向，先同步視角再等伺服器更新。 */
	private boolean crossbowAimSettled(LocalPlayer player) {
		long now = agent.tick();
		if (aimingCrossbowAt != target.getId() || now - crossbowAimTick > 1
			|| crossbowAimChanged(player.getYRot(), crossbowAimYaw, player.getXRot(), crossbowAimPitch)) {
			aimingCrossbowAt = target.getId();
			crossbowAimStart = now;
			crossbowAimYaw = player.getYRot();
			crossbowAimPitch = player.getXRot();
			syncShotRotation(player);
		}
		crossbowAimTick = now;
		return now - crossbowAimStart >= 2;
	}

	private static void syncShotRotation(LocalPlayer player) {
		player.connection.send(new ServerboundMovePlayerPacket.Rot(
			player.getYRot(), player.getXRot(), player.onGround(), player.horizontalCollision));
	}

	private boolean releaseArrow(Minecraft mc, String label) {
		LocalPlayer p = mc.player;
		Ballistics.Model model = Projectiles.releaseModel(p);
		if (!Bow.bowAndAmmo(p)) {
			drawStopReason = "no_ammo";
			return false;
		}
		if (!Bow.canShoot(target) || model == null || model.speed() < 0.3 || !Bow.hasClearShot(p, target, model)) {
			drawStopReason = "trajectory_blocked";
			return false;
		}
		halt();
		if (!Bow.aim(p, target, model)) {
			drawStopReason = "trajectory_blocked";
			return false;
		}
		if (!agent.guard.canShoot(p, model, p.getUseItem()).allowed()) {
			tactic("hold_fire_protected_in_line");
			drawStopReason = "protected_in_line";
			return false;
		}
		tactic(label);
		// 放弓封包沒有視角，先同步瞄準方向再放箭(同 tick 可能立刻轉頭舉盾)。
		syncShotRotation(p);
		int drawTicks = p.getTicksUsingItem();
		UseKey.release(mc);
		bowDrawSlot = -1;
		recordShot(p, "bow", drawTicks);
		startKite(mc);
		shooting = true;
		return true;
	}

	/**
	 * 邊拉弓邊走(S9.1b kite_draw)：拉弓時只能用 0.2 倍速走(約 0.043 格/tick)，閃不開箭，只用來拉開跟近戰怪的距離。
	 * 有近戰怪會在放箭前趕到、或站的格子起火時，照站位挑的方向按方向鍵(不跳、不轉頭，視角留給瞄準)。
	 */
	private boolean kiteWhileDrawing(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (!p.onGround() || p.isInWater()) return false;
		int left = Math.max(0, Bow.FULL_DRAW - p.getTicksUsingItem());
		// 臉對著目標瞄準，只能按方向鍵走：只考慮相對臉的 8 個方向
		Footwork.Plan k = footwork.kite(mc, foes(mc), left, Footwork.DRAW_WALK, Footwork.STEP, p.getYRot());
		if (k.step() == null || k.front() == null && !"step_off_hazard".equals(k.why())) return false;
		press(mc, k.step());
		return true;
	}

	/**
	 * 兩箭之間換位(S9.1b kite_reposition)：放箭後近戰怪在 6 格內、而且追不上衝刺的自己，就往遠離牠的方向衝刺，
	 * 到 8 格外或跑滿 20 tick 再拉下一弓。
	 */
	private void startKite(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.getFoodData().getFoodLevel() <= 6 && !p.getAbilities().mayfly || nearestMelee(mc) > KITE_START || cannotOutrun(mc)) return;
		kiteUntil = agent.tick() + KITE_TICKS;
	}

	private boolean kiteReposition(Minecraft mc) {
		if (kiteUntil < 0) return false;
		LocalPlayer p = mc.player;
		if (agent.tick() >= kiteUntil || nearestMelee(mc) > KITE_END || !readyToShoot(p) || p.isInWater()) {
			kiteUntil = -1;
			return false;
		}
		// 轉身面向要跑的方向衝刺；衝刺有慣性，往前查 1.5 格
		Footwork.Plan k = footwork.kite(mc, foes(mc), KITE_TICKS, Footwork.SPRINT, KITE_PROBE, Float.NaN);
		if (k.step() == null || k.cornered()) {
			kiteUntil = -1;
			return false;
		}
		halt();
		lowerShield(mc);
		if (hasBowDraw(p)) cancelDraw(mc, "kite_reposition");
		Moves.lookAt(p, p.getEyePosition().add(k.step().scale(4)));
		mc.options.keyUp.setDown(true);
		footUp = true;
		stepKeys = true;
		if (p.getFoodData().getFoodLevel() > 6 && !p.isUsingItem()) p.setSprinting(true);
		tactic("kite_reposition");
		return true;
	}

	private void recordShot(LocalPlayer player, String weapon, int drawTicks) {
		agent.archery.fired(player, target, agent.tick(), startTick, source, logPrefix, weapon, drawTicks, result -> {
			switch (result) {
				case HIT -> arrowHits++;
				case EMBEDDED -> arrowsEmbedded++;
				case UNCONFIRMED -> arrowsUnconfirmed++;
			}
		});
		shots++;
		hits++;
		lastHitId = target.getId();
		lastHitTick = agent.tick();
	}

	/**
	 * 決定這 tick 應側移閃箭而非舉盾：已舉盾時若攻擊迫近({@code arrowImminent})、舉盾未滿 {@code shieldMinHold}
	 * 或未能明確閃開所有投射物({@code !shotClear})，維持舉盾不放下，以免重設 5 tick 預熱時間。
	 */
	static boolean shouldDodgeInsteadOfShield(boolean guardActive, boolean dodgeable, boolean outmatched, boolean shotClear,
		boolean hasStep, boolean threatNow, boolean cornered, boolean holdingShield, boolean arrowImminent,
		long ticksSinceShieldRaised, int shieldMinHold) {
		if (!guardActive || !dodgeable || cornered) return false;
		if (holdingShield) {
			if (arrowImminent || ticksSinceShieldRaised < shieldMinHold) return false;
			return outmatched ? shotClear && hasStep : shotClear;
		}
		return outmatched ? shotClear && hasStep : shotClear || !threatNow;
	}

	private static boolean holdingShield(LocalPlayer p) {
		return p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND
			&& p.getOffhandItem().has(DataComponents.BLOCKS_ATTACKS);
	}

	private boolean hasShield(Minecraft mc) {
		return ShieldGuard.hasShield(mc.player);
	}

	private void raiseShield(Minecraft mc) {
		if (!holdingShield(mc.player)) shieldRaisedAt = agent.tick();
		if (hasBowDraw(mc.player)) {
			shooting = false;
			if (ShieldGuard.hasShield(mc.player)) {
				cancelDraw(mc, drawStopReason == null ? "shield" : drawStopReason);
			}
		}
		ShieldGuard.raise(mc);
	}

	private void lowerShield(Minecraft mc) {
		ShieldGuard.lower(mc);
	}

	/**
	 * 站位時不需要盾就放下，但剛舉起的盾至少舉 {@link #SHIELD_MIN_HOLD} tick：盾舉起 5 tick 才生效，
	 * 每 tick 判斷換來換去時半途放下等於沒舉(遊戲測試：舉盾 2 tick 就被殭屍打中)。
	 */
	private void relaxShield(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND && agent.tick() - shieldRaisedAt < SHIELD_MIN_HOLD) return;
		lowerShield(mc);
	}

	private boolean inReach(Minecraft mc) {
		return mc.player.isWithinEntityInteractionRange(target, 0);
	}

	private void approach(Minecraft mc) {
		boolean visible = mc.player.hasLineOfSight(target);
		BlockPos at = target.blockPosition();
		if (target instanceof net.minecraft.world.entity.monster.Blaze && target.getY() > mc.player.getY() + 1.5) {
			// 烈焰使者浮在半空：走到牠底下等牠靠近再砍，不要往空中的座標走(尋路會搭柱子或找不到路，S9.1b)
			double dx = target.getX() - mc.player.getX(), dz = target.getZ() - mc.player.getZ();
			if (dx * dx + dz * dz <= BLAZE_UNDER * BLAZE_UNDER) {
				halt();
				tactic("wait_under_blaze");
				Moves.lookAt(mc.player, target.getBoundingBox().getCenter());
				raiseShield(mc);
				return;
			}
			goTo(new blockagent.game.tasks.GotoTask.GoalNearXZ(at.getX(), at.getZ(), (int) BLAZE_UNDER), at.atY(0));
			return;
		}
		goTo(new GoalNear(at, visible ? 1 : 0), at);
	}

	private void flee(Entity from, double distance) {
		BlockPos at = from.blockPosition();
		goTo(new GoalRunAway(distance, at), at);
	}

	/** 同一個目的地 10 tick 內不重新規劃；換目的地也至少隔 5 tick。 */
	private void goTo(Goal goal, BlockPos key) {
		long now = agent.tick();
		if (now - lastPathTick < 5 || (key.equals(pathKey) && now - lastPathTick < 10)) return;
		pathKey = key;
		lastPathTick = now;
		releaseWaterKeys(Minecraft.getInstance());
		mover.path(goal);
	}

	private void halt() {
		if (pathKey == null) return;
		pathKey = null;
		mover.stop();
	}

	private void tactic(String t) {
		if (t.equals(tactic)) return;
		tactic = t;
		used.add(t);
		agent.log.log(source, logPrefix + "_tactic", id(target) + "：" + t);
	}

	static String id(Entity e) {
		return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
	}

	public static String fmt(double d) {
		return String.format(Locale.ROOT, "%.1f", d);
	}
}
