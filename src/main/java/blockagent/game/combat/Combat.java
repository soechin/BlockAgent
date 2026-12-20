package blockagent.game.combat;

import blockagent.core.combat.RangedStance;
import blockagent.core.combat.Odds;
import blockagent.core.combat.Fighter;
import blockagent.core.combat.Approach;
import blockagent.game.step.Kit;
import blockagent.game.nav.Walk;
import blockagent.game.act.Hands;
import java.util.function.DoubleConsumer;
import blockagent.core.combat.Posture;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import blockagent.core.combat.ShieldFacing;
import blockagent.core.combat.Strike;
import blockagent.core.combat.Targeting;
import blockagent.core.combat.Incoming;
import blockagent.core.combat.Tactics;
import blockagent.core.combat.Busy;
import blockagent.game.act.Occupancy;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.game.nav.Goals;
import blockagent.game.act.Body;
import blockagent.game.scan.Sense;
import blockagent.core.combat.ThreatKind;
import blockagent.core.StuckPolicy;
import blockagent.core.Survival;
import blockagent.game.ActionLog;
import blockagent.game.Inv;
import blockagent.game.world.RuleGuard;
import blockagent.game.scan.SurvivalScan;
import blockagent.game.world.WaterFloat;
import blockagent.game.act.Moves;
import blockagent.game.scan.Threats;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.Ravager;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.entity.monster.illager.Evoker;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * 戰鬥主協調器：自衛反射與 {@code hunt} 共用同一套戰術，
 * 並將環境感測({@link CombatSensing})、弓弩射擊({@link CombatArchery})與走位脫身({@link CombatEvasion})分由各自協作者處理。
 */
public final class Combat {

	public enum Outcome {CONTINUE, BLOCKED, GONE, SUBMERGED_TARGET, OUTMATCHED}

	/** 反射用的威脅摘要：priority 越小越緊急。 */
	public record Threat(LivingEntity entity, int priority, String why) {
	}

	/** 附近的一隻怪：牠本身、這個 tick 的評分資料({@link Targeting.Rival})、給紀錄看的說明。 */
	public record Rival(LivingEntity entity, Targeting.Rival score, String why) {
	}

	/** 自衛與撤退看多遠的威脅(格)：同 {@link Threats#DEFAULT_RANGE}。 */
	public static final double TRIGGER_RANGE = Threats.DEFAULT_RANGE;
	/** 躲爆要跑到爆炸範圍外再多這麼多格(苦力怕追著走，留 2 格才不會剛好停在邊上)。 */
	public static final int BLAST_MARGIN = 2;
	/** 近戰怪超過這個距離就收手(沒有弓時)；觸發條件也用同一個距離，免得一開始就結束、馬上又觸發。 */
	public static final double MELEE_RANGE = 8;
	/** 脫身與遠離時看的範圍、跑開的距離(實測調校值)：觸發範圍 16 格外再多半個觸發範圍，怪不會一回頭又進到觸發範圍內。 */
	public static final double FLEE_RANGE = 24;
	/** 怪進到這個距離內就先把盾舉著：比近戰攻擊距離(3 格)多一格，舉盾預熱的 5 tick 內走路的怪大約走一格。 */
	static final double GUARD_RANGE = 4;
	/** 判斷怪打不打得到自己時，在牠的攻擊距離外多算半格(牠下一步就進來了)。 */
	static final double REACH_SLACK = 0.5;
	/** 目標跑出牠的攻擊距離外這麼多格就算脫離(留一點餘裕，免得在邊界來回進出)。 */
	private static final double OUT_OF_RANGE_SLACK = 2;
	/** 一般的對手連續這麼久看不到就收手(3 秒)。 */
	private static final int LOST_SIGHT_TICKS = 60;
	/** 埋伏等遠程怪繞過來時，看不到目標最多等幾 tick(比一般的長，免得牠還沒繞過來就收手)。 */
	private static final int AMBUSH_LOST_SIGHT_TICKS = 200;
	/** 苦力怕退到這個距離外就不理(實測調校值)：牠在 3 格內才開始引爆，10 格外來不及在一次出手的時間內貼上來。 */
	private static final double CREEPER_CLEAR_RANGE = 10;
	/** 退開的距離：出了近戰攻擊距離與苦力怕的引爆距離(都是 3 格)再多兩格。 */
	private static final double BACK_OFF_DISTANCE = 5;
	/** 弓拉到一半、目標進到這個距離內就提早放箭(再近就要換近戰或舉盾)：對射手、對會飛的、其他。已經在拉的箭也照對射手的距離決定拉不拉完。 */
	private static final double EARLY_RELEASE_VS_SHOOTER = 5, EARLY_RELEASE_VS_FLYER = 4, EARLY_RELEASE = 4.5;
	/** 界伏蚌的殼開合程度低於這個值算關著(0 是全關；同步有誤差，留一點)。 */
	private static final float SHULKER_SHUT = 0.05f;
	/** 準備閃箭或舉盾前，弓已經拉到這麼多 tick(滿弓 20 tick 的四分之三)就先把這一箭放掉。 */
	private static final int QUICK_RELEASE_DRAW = 15;
	/** 靠近了這麼多格以上才算有進展(原地晃動不算)。 */
	private static final double CLOSER_BY = 0.5;
	/** 守門員擋下出手時，同一個理由每秒只記一次。 */
	private static final int HOLD_LOG_TICKS = 20;
	/** 烈焰使者高出自己這麼多格以上：站在地上揮不到，要另找站位。 */
	private static final double BLAZE_ABOVE = 1.5;
	/** 目的地還是同一格時隔半秒重新規劃一次(目標與其他怪在動，同一格的走法會變)。 */
	private static final int SAME_GOAL_REPATH_TICKS = 10;
	/** 苦力怕已膨脹過半且在這個距離內時，來不及跑出爆炸範圍，原地舉盾面向牠擋爆({@link #blocksBlast})。 */
	private static final double CREEPER_SHIELD_DIST = 4.5;
	private static final float CREEPER_SHIELD_SWELL = 0.5f;
	/** 烈焰使者浮在空中時，站到牠正下方幾格內等牠。 */
	private static final double BLAZE_UNDER = 2.0;
	/**
	 * 旋風人跳在空中時，往牠底下靠到水平幾格內：牠多半落在附近，玩家攻擊距離 3 格(原版 entity_interaction_range)，
	 * 2 格內落地就打得到；和 {@link #BLAZE_UNDER} 同一個道理。
	 */
	private static final double LEAPER_UNDER = 2.0;
	/** 原版 SpellcasterIllager 的客戶端同步法術 ID。 */
	private static final byte SUMMON_VEX = 1;
	private static final int SUBMERGED_MISS_LIMIT = 3;

	private final Kit kit;
	private final ActionLog.Source source;
	private final String logPrefix;
	/** 這場戰鬥自己的走路(接近、拉開、找站位)。 */
	private final Walk walk;
	/** {@link #walk} 最近一次下的目標是不是走向目標({@link #approach})，而不是拉開或找站位。 */
	private boolean walkApproaches;
	/** true：hunt 主動去打；false：自衛反射。 */
	private final Posture.Terms terms;
	private final ShieldGuard guard;
	private final CombatArchery archery;
	private final CombatEvasion evasion;

	private LivingEntity target;
	/** 正面處理持續貼身的怪時，保留原本要追的遠程目標。 */
	private LivingEntity rangedObjective;
	private LivingEntity pursuer;
	private long pressureSince;
	/** 這 tick 的來襲時間表：「還有多久會挨打」都問它。 */
	private Incoming incoming = Incoming.NONE;
	private String tactic;
	private int backoff;
	private double closest;
	private int noCloserTicks;
	private int lostSightTicks;
	/** {@link #finished} 最後一次說可以收手的原因(行動紀錄用)。 */
	private String endReason = "";
	private RuleGuard.Verdict blocked;
	private long lastHoldLog = -1000;
	private boolean prepared;
	/** 各動作互相要知道的出手狀態(跳劈、蓄勢、戒備、打不過)。 */
	private final FightState state = new FightState();
	/** 在目標攻擊距離內、還沒看到牠揮手已經等了幾 tick。 */
	private long lastFrontTick = Long.MIN_VALUE / 2;
	/** 現在的目標當初被挑中時有多急({@link Targeting#targetPriority})；要比這更急才因為威脅換目標。 */
	private int engagedPriority = Targeting.THREAT_IGNORED;
	/** 自衛時哪些怪不算威脅(剛收手還在冷卻的、任務說不必理的)。 */
	private Supplier<Predicate<Entity>> ignored = () -> e -> false;

	/** 從岸上射水裡的目標：連續幾箭沒讓牠掉血、上一次看到牠的血量。 */
	private int submergedMisses;
	private float submergedHealth;
	/** 這場戰鬥的紀錄(fight_summary)。 */
	private final FightRecord record = new FightRecord();

	public Combat(Kit kit, ActionLog.Source source, String logPrefix, Posture.Terms terms) {
		this.kit = kit;
		this.source = source;
		this.logPrefix = logPrefix;
		this.walk = kit.walks.open();
		this.terms = terms;
		this.guard = new ShieldGuard(kit.blazeWatch);
		this.archery = new CombatArchery(kit, source, logPrefix, this);
		this.evasion = new CombatEvasion(kit, source, logPrefix, this, state);
	}

	// ---- 對外靜態轉發(保留既有簽章) ----

	public static Threat pickThreat(Minecraft mc, Kit kit, Predicate<Entity> ignore) {
		return CombatSensing.pickThreat(mc, kit, ignore);
	}

	public static Fighter assess(LocalPlayer p) {
		return CombatSensing.assess(p, Survival.BASE_STOP_HP);
	}

	public static Fighter assess(LocalPlayer p, double stopHp) {
		return CombatSensing.assess(p, stopHp);
	}

	public static boolean hardDifficulty(LocalPlayer player) {
		return CombatSensing.hardDifficulty(player);
	}

	public static double explosionRange(Creeper c) {
		return CombatSensing.explosionRange(c);
	}

	public static Creeper nearestSwellingCreeper(Minecraft mc) {
		return CombatSensing.nearestSwellingCreeper(mc);
	}

	/** 快爆的苦力怕要原地舉盾擋，還是跑：有盾、牠已膨脹過半而且近到跑不出爆炸範圍才擋。主動狩獵、自衛與撤退共用。 */
	public static boolean blocksBlast(LocalPlayer p, Creeper creeper) {
		return ShieldGuard.hasShield(p) && creeper.distanceTo(p) < CREEPER_SHIELD_DIST && creeper.getSwelling(1f) > CREEPER_SHIELD_SWELL;
	}

	/**
	 * 躲爆的做法(主動狩獵、自衛與撤退共用)：來得及擋({@link #blocksBlast})就停下來面向牠舉盾，回傳 true；
	 * 否則放下盾，跑到爆炸範圍(威力 × 2：苦力怕 6 格、充能 12 格)再多 {@link #BLAST_MARGIN} 格外，回傳 false。
	 * 怎麼停、怎麼跑由呼叫的人給(各用自己的走路)。
	 */
	public static boolean avoidBlast(Minecraft mc, Hands hands, Creeper creeper, Runnable stop, DoubleConsumer runBeyond) {
		LocalPlayer p = mc.player;
		if (blocksBlast(p, creeper)) {
			stop.run();
			Moves.lookAt(p, creeper.getBoundingBox().getCenter());
			ShieldGuard.raise(hands, mc);
			return true;
		}
		ShieldGuard.lower(hands, mc);
		runBeyond.accept(Math.ceil(explosionRange(creeper)) + BLAST_MARGIN);
		return false;
	}

	static boolean inMobReach(Entity mob, Entity me, double margin) {
		return CombatSensing.inMobReach(mob, me, margin);
	}

	static boolean shouldResetOutmatchedOnRetarget(boolean targetDied, String escapeTactic) {
		return targetDied || "leave_deep_water".equals(escapeTactic);
	}

	static boolean crossbowAimChanged(float yaw, float refYaw, float pitch, float refPitch) {
		return CombatArchery.crossbowAimChanged(yaw, refYaw, pitch, refPitch);
	}

	// ---- 狀態 ----

	public LivingEntity target() {
		return target;
	}

	/** 目前的目標是會在自己下一刀前後打到自己的近戰怪(站位算的)：這時不換去打遠處的怪，免得轉身被牠從背後打。 */
	public boolean holdingFront() {
		LocalPlayer p = Minecraft.getInstance().player;
		Footwork.Plan plan = evasion.plan();
		return p != null && plan.front() != null && plan.front() == target
			&& !incoming.meleeClearFor(CombatSensing.cooldownTicks(p) + Busy.GUARD_TWICE);
	}

	/** 指定對象，連同牠被挑中時有多急(之後要比這更急才因為威脅換目標)。 */
	public void engage(Threat threat) {
		engage(threat.entity());
		engagedPriority = threat.priority();
	}

	/** 自衛時哪些怪不算威脅(每個 tick 問一次)。 */
	public void ignoring(Supplier<Predicate<Entity>> ignored) {
		this.ignored = ignored;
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
		if (state.outmatched() || target == null || (rangedObjective == null && targetKind(mc, archery.readyToShoot(mc.player)) != ThreatKind.RANGED)) {
			return false;
		}
		ThreatKind kind = Sense.now(mc).sighting(candidate).kind();
		return kind == ThreatKind.MELEE || kind == ThreatKind.NEUTRAL;
	}

	public boolean resumeRangedPursuit(Minecraft mc) {
		if (state.outmatched() || rangedObjective == null) return false;
		LivingEntity ranged = rangedObjective;
		rangedObjective = null;
		if (!ranged.isAlive() || mc.level.getEntity(ranged.getId()) != ranged
			|| ranged.distanceTo(mc.player) > Threats.attackRange(ranged)) return false;
		pursuer = null;
		engageTarget(ranged);
		kit.log.log(source, logPrefix + "_retarget", id(ranged) + " resume_ranged");
		return true;
	}

	private void engageTarget(LivingEntity e) {
		if (target != null) {
			boolean died = targetDied();
			if (died && recentlyAttackedTarget()) record.killed();
			evasion.resetOnTargetChange(died);
			archery.cancelDraw(Minecraft.getInstance(), "target_changed");
		} else {
			evasion.resetForNewTarget();
		}
		target = e;
		submergedMisses = 0;
		submergedHealth = e.getHealth();
		record.met(id(e));
		closest = e.distanceTo(Minecraft.getInstance().player);
		noCloserTicks = 0;
		lostSightTicks = 0;
		backoff = 0;
		state.clearWindups();
		archery.resetForTarget();
		kit.danger.setIgnoredEntity(state.outmatched() ? -1 : e.getId());
	}

	/** 打不贏，正在(或剛)拉開距離。 */
	public boolean outmatched() {
		return state.outmatched();
	}

	/** 打到或射出過至少一次。 */
	public boolean engaged() {
		return record.hits() > 0;
	}

	/** 出手(揮劍或放箭)的次數。 */
	public int hits() {
		return record.hits();
	}

	public RuleGuard.Verdict blocked() {
		return blocked;
	}

	/** 用過的戰術(給 AI 看)，例如 {@code hit_and_back,creeper_run}；沒出手是 none。 */
	public String summary() {
		return record.tactics();
	}

	ThreatKind targetKind(Minecraft mc, boolean bow) {
		return Sense.now(mc).sighting(target).kind(bow);
	}

	/** 自衛反射什麼時候可以收手；可以時把原因記在 {@link #endReason()}。 */
	public boolean finished(Minecraft mc) {
		String why = finishReason(mc);
		if (why != null) endReason = why;
		return why != null;
	}

	/** {@link #finished} 最後一次說可以收手的原因：target_gone、out_of_range、lost_sight、shaken_off、fled_far、creeper_clear、out_of_melee；還沒收手過是空字串。 */
	public String endReason() {
		return endReason;
	}

	private String finishReason(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (gone(mc)) return "target_gone";
		double d = target.distanceTo(p);
		boolean canShoot = archery.readyToShoot(p);
		ThreatKind k = targetKind(mc, canShoot);
		String outOfReach = d > Threats.attackRange(target) + OUT_OF_RANGE_SLACK ? "out_of_range" : null;
		// 沒弓躲地獄幽靈：離開牠的射程，或 3 秒看不到牠就收手
		if (k == ThreatKind.AVOID && target instanceof Ghast) return outOfReach != null ? outOfReach : lostSightTicks > LOST_SIGHT_TICKS ? "lost_sight" : null;
		if (k == ThreatKind.AVOID) return d > FLEE_RANGE ? "fled_far" : null;
		// 脫身要甩掉整群才算結束
		if (state.outmatched()) {
			return Posture.shakenOff(hardDifficulty(p), CombatSensing.nearestThreat(mc, kit, target, FLEE_RANGE), evasion.unseenTicks())
				? "shaken_off" : null;
		}
		int sightLimit = evasion.ambushing() ? AMBUSH_LOST_SIGHT_TICKS : LOST_SIGHT_TICKS;
		if (outOfReach != null) return outOfReach;
		if (lostSightTicks > sightLimit) return "lost_sight";
		return switch (k) {
			case EXPLODER -> d > CREEPER_CLEAR_RANGE ? "creeper_clear" : null;
			case MELEE, NEUTRAL -> d > MELEE_RANGE && !(k == ThreatKind.MELEE && canShoot && lostSightTicks == 0) ? "out_of_melee" : null;
			default -> null;
		};
	}

	/** 主動狩獵(不是自衛)。 */
	private boolean hunting() {
		return terms == Posture.Terms.HUNT;
	}

	private boolean gone(Minecraft mc) {
		return target == null || !target.isAlive() || mc.level.getEntity(target.getId()) != target;
	}

	// ---- 每 tick ----

	/** 每 tick：先記帳，再照 {@link Tactics} 的優先序由上往下問，第一個可以的動作去做；做了沒有結果就接著問。 */
	public Outcome tick(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (gone(mc)) return Outcome.GONE;
		kit.hands.keepUsing(mc);
		// 舉著盾擋快爆的苦力怕：放下再舉要重新預熱 5 tick，擋完才讓撤退接手
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND && nearestSwellingCreeper(mc) != null) {
			kit.busy.claim(Occupancy.BLAST_BLOCK, Occupancy.Grip.FIRM, kit.tick() + 1);
		}
		if (!record.started()) record.start(kit.tick(), p);
		if (!prepared) {
			prepared = true;
			// 剛穿上的護甲下一個 tick 才算進護甲值：這個 tick 先不判斷勝算，免得用 0 護甲算出「打不贏」就決定脫身
			if (prepare(mc)) return Outcome.CONTINUE;
		}
		trackDamage(p);
		blocked = null;
		Now now = new Now(mc);
		record.observe(now.d, now.inReach, !target.onGround() && !target.isInWater());
		lostSightTicks = now.los ? 0 : lostSightTicks + 1;
		kit.danger.setIgnoredEntity(state.outmatched() ? -1 : target.getId());
		archery.beginTick();
		state.tickBegins();
		evasion.carryWaterKeys();
		Tactics.Move move = null;
		while ((move = Tactics.next(now, move)) != null) {
			Outcome done = now.perform(move);
			if (done != null) return done;
		}
		return blocked != null ? Outcome.BLOCKED : Outcome.CONTINUE;
	}

	/**
	 * 砍了苦力怕一下之後退開這麼久(tick)：原版 {@code Creeper.tick} 每 tick {@code swell += swellDir}(沒在引爆時是 −1、滿 30 才炸)，
	 * 膨脹到一半(15)被擊退後 12 tick 內幾乎歸零，再上前才不會馬上炸。
	 */
	private static final int BACK_OFF_TICKS = 12;

	/** 近戰打現在這個目標的勝算：要算進來的近戰怪、露給射手多少、值不值得打。 */
	private record MeleeOdds(List<Odds.MeleeThreat> melee, double exposed, boolean worth) {
	}

	/** 對遠程怪的打法與算它用的幾個判斷：射不射得到、走不走得近、露給射手多少、弓要不要拉完、牠是不是在召喚。 */
	private record RangedCall(boolean canShoot, boolean stalled, double exposed, boolean finishShot, boolean summoning, RangedStance plain) {
	}

	/**
	 * 這個 tick 的局面：{@link #can} 回答每個動作現在可不可以，{@link #perform} 去做。
	 * 看得到的事實(距離、視線、自己的戰力、附近的射手與近戰怪、目標的護甲)在建立時整理一次，之後不變。
	 * {@link Tactics#next} 只會照優先序由上往下各問一次，所以跟順序有關的記帳與要搜尋的決定(擋不擋、站位、最先到的怪、打法)
	 * 寫在問那個動作的地方({@link #reach})，前面的動作成立時不會做。
	 */
	private final class Now implements Tactics.Facts, Tactics.Situation, Targeting.Fight {
		private final Minecraft mc;
		private final LocalPlayer p;
		private final double d;
		private final boolean los;
		private final boolean hostile;
		private final boolean bow;
		private final ThreatKind k;
		private final boolean inReach;
		private final Tactics.Style style;
		private final Creeper swelling;
		private final boolean deepTarget;
		/** 自己的戰力、附近的射手與近戰怪(目標以外)、射手的壓力、目標的護甲：算勝算的幾個動作共用。 */
		private final Fighter me;
		private final List<LivingEntity> archers;
		private final List<Odds.MeleeThreat> meleeNear;
		private final double shooters;
		private final int targetArmor;
		private final double targetToughness;
		private final boolean overheadBlaze;

		private Footwork.Plan plan = Footwork.Plan.NONE;
		private LivingEntity front;
		private int meleeIn = Incoming.NEVER;
		private int rangedIn = Incoming.NEVER;
		private ShieldFacing.Choice facing;
		private boolean facingKnown;
		/** 近戰的勝算；問到才算，算一次。 */
		private MeleeOdds meleeOdds;
		/** 對遠程怪的打法是怎麼算出來的；問到才算。彈道被擋、射不出去({@link #shotFailed})之後當成沒有弓重算。 */
		private RangedCall ranged;
		private boolean shotFailed;
		/** 看過「躲不躲得了」之後的打法；{@link RangedCall#plain} 是還沒看的。 */
		private RangedStance stance;
		private List<Rival> rivals;
		private Targeting.Pick pick;
		private boolean picked;
		private BlockPos cover;

		Now(Minecraft mc) {
			this.mc = mc;
			this.p = mc.player;
			this.d = target.distanceTo(p);
			this.los = p.hasLineOfSight(target);
			this.hostile = target instanceof Enemy;
			this.bow = hostile && Bow.canShoot(target) && archery.readyToShoot(p);
			this.k = targetKind(mc, bow);
			this.inReach = Combat.this.inReach(mc);
			this.style = styleOf();
			this.swelling = nearestSwellingCreeper(mc);
			this.deepTarget = targetInDeepWater();
			this.me = assessSelf(p);
			this.archers = CombatSensing.archersSeeingMe(mc, kit, target);
			this.meleeNear = CombatSensing.meleeThreatsNear(mc, kit, target);
			this.shooters = CombatSensing.rangedPressure(mc, target, archers, me, false, false);
			this.targetArmor = Inv.wornArmor(target);
			this.targetToughness = Inv.armorToughness(target);
			this.overheadBlaze = target instanceof Blaze && ShieldFacing.isBlazeOverhead(target.getY() - p.getY());
		}

		@Override
		public boolean can(Tactics.Move move) {
			reach(move);
			return Tactics.allows(move, this);
		}

		/** 問到這個動作時才做的記帳與搜尋：前面的動作成立時不會做，擋箭的 tick 也不會算進「走不近」。 */
		private void reach(Tactics.Move move) {
			switch (move) {
				// 腳下或腳邊有火：非投射物迫近時直接打滅，迫近中若站火裡則持盾滑出火格
				case HANDLE_HAZARD -> watchIncoming();
				case LEAVE_SUBMERGED -> {
					if (!WaterFloat.needsSurfaceFloat(mc)) evasion.releaseWaterKeys();
				}
				case DODGE_SHOT -> planFootwork();
				case SHIELD_BOTH -> {
					front = plan.front();
					meleeIn = incoming.nextMelee();
					rangedIn = incoming.nextRanged();
				}
				// 走不近的判斷：擋箭的 tick 不算；砍中時在 strike() 重算
				case TURN_AND_FIGHT -> trackApproach();
				case KEEP_AWAY -> submergedMisses = 0;
				case SHOOT -> {
					if (style() == Tactics.Style.RANGED && stance() != RangedStance.AMBUSH) evasion.clearAmbushing();
				}
				case STRIKE -> {
					if (style() == Tactics.Style.CREEPER) state.windUpDone();
					if (style() == Tactics.Style.MELEE) evasion.releaseWaterKeys();
					if (!inReach() || !los) state.landed();
				}
				case HOLD -> {
					if (style() == Tactics.Style.CREEPER) evasion.releaseMoveKeys();
				}
				default -> {
				}
			}
			state.guarding(Tactics.stillGuards(move, this));
		}

		@Override
		public boolean blastImminent() {
			return swelling != null;
		}

		@Override
		public boolean targetSubmerged() {
			return deepTarget;
		}

		@Override
		public boolean canShootSubmerged() {
			return bow && los && !p.isInWater() && worthShooting() && archery.clearShot(p);
		}

		@Override
		public Posture.Terms terms() {
			return terms;
		}

		@Override
		public double nearestThreat() {
			return CombatSensing.nearestThreat(mc, kit, target, FLEE_RANGE);
		}

		@Override
		public int unseenTicks() {
			return evasion.unseenTicks();
		}

		@Override
		public boolean outmatched() {
			return state.outmatched();
		}

		@Override
		public boolean leavingDeepWater() {
			return "leave_deep_water".equals(evasion.escapeTactic());
		}

		@Override
		public boolean cannotOutrun() {
			return Combat.this.cannotOutrun(mc);
		}

		@Override
		public boolean guarding() {
			return state.guarding();
		}

		@Override
		public boolean meleeOnTop() {
			return CombatSensing.nearestMelee(mc, kit, target) <= GUARD_RANGE;
		}

		@Override
		public boolean safeToStop() {
			return ShieldGuard.canSafelyStop(mc, guard.faceAt());
		}

		@Override
		public boolean shotDodgeable() {
			return guard.dodgeable();
		}

		@Override
		public boolean dodgeClearsShot() {
			return plan.shotClear();
		}

		@Override
		public boolean hasDodgeStep() {
			return plan.step() != null;
		}

		@Override
		public boolean shotArrivingNow() {
			return guard.threatNow();
		}

		@Override
		public boolean cornered() {
			return plan.cornered();
		}

		@Override
		public boolean shieldUp() {
			return holdingShield(p);
		}

		@Override
		public long shieldHeldTicks() {
			return kit.tick() - state.shieldRaisedAt();
		}

		@Override
		public boolean strikeGap() {
			return Combat.this.strikeGap();
		}

		@Override
		public boolean canStrike() {
			return canStrikeNow(mc, los);
		}

		@Override
		public boolean hasFront() {
			return front != null;
		}

		@Override
		public int nextMelee() {
			return meleeIn;
		}

		@Override
		public int nextRanged() {
			return rangedIn;
		}

		@Override
		public boolean facingFound() {
			return facing() != null;
		}

		@Override
		public boolean facingCoversAll() {
			return facing().coversAll();
		}

		@Override
		public boolean rangedPursuit() {
			return rangedObjective != null || k == ThreatKind.RANGED;
		}

		@Override
		public long ticksSinceFrontSwitch() {
			return kit.tick() - lastFrontTick;
		}

		@Override
		public Targeting.Why switchReason() {
			return pick() == null ? null : pick().why();
		}

		/** 目標層這個 tick 的決定：附近每一隻怪整理成同一份評分資料，問一次 {@link Targeting#choose}。 */
		private Targeting.Pick pick() {
			if (!picked) {
				picked = true;
				trackPursuer();
				pick = terms.keepsTarget() ? null : Targeting.choose(this, scores());
			}
			return pick;
		}

		private List<Targeting.Rival> scores() {
			List<Targeting.Rival> out = new ArrayList<>();
			for (Rival r : rivals()) out.add(r.score());
			return out;
		}

		/** {@link #pick} 挑中的那一隻。 */
		private Rival picked() {
			for (Rival r : rivals()) if (r.score() == pick.rival()) return r;
			throw new IllegalStateException("picked rival is not in this tick's list");
		}

		/**
		 * 這個 tick 附近的怪：威脅評分({@link CombatSensing#survey})，加上戰鬥中才知道的——幾 tick 後打得到、是不是站位算出來最先到的、
		 * 算不算追兵、是不是跑不掉的那隻、是不是打得贏而該先清掉的那隻。
		 */
		private List<Rival> rivals() {
			if (rivals != null) return rivals;
			LivingEntity near = SurvivalScan.cannotOutrunChaser(mc);
			LivingEntity chaser = near != null && p.hasLineOfSight(near) ? near : null;
			LivingEntity winnable = wantsCover() && chaser == null && near == null && !meleeNear.isEmpty()
				? pickWinnableMelee(mc, archers, me, meleeNear) : null;
			LivingEntity ranged = rangedObjective != null ? rangedObjective : target;
			List<Entity> close = CombatSensing.threats(mc, target, Targeting.NEARBY);
			Map<LivingEntity, Rival> seen = new LinkedHashMap<>();
			for (Rival r : CombatSensing.survey(mc, kit, ignored.get())) seen.put(r.entity(), r);
			List<Entity> extra = new ArrayList<>(close);
			extra.add(front);
			extra.add(chaser);
			extra.add(winnable);
			for (Entity e : extra) {
				if (!(e instanceof LivingEntity mob) || seen.containsKey(mob)) continue;
				ThreatKind kind = Sense.now(mc).sighting(mob).kind();
				seen.put(mob, new Rival(mob, new Targeting.Rival(mob.getId(), Targeting.THREAT_IGNORED, mob.distanceTo(p), mob.getHealth(),
					kind == ThreatKind.MELEE || kind == ThreatKind.NEUTRAL), id(mob)));
			}
			rivals = new ArrayList<>();
			for (Rival r : seen.values()) {
				LivingEntity e = r.entity();
				Targeting.Rival score = r.score();
				int arrivesIn = incoming.from(e.getId());
				boolean pursues = e != ranged && close.contains(e) && !(e instanceof Creeper) && handlesPursuer(mc, e)
					&& p.hasLineOfSight(e) && Math.abs(e.getY() - p.getY()) <= Footwork.SAME_LEVEL && arrivesIn != Incoming.NEVER
					&& Odds.isActiveMeleeThreat(e instanceof Vex, e instanceof Vex vex && vex.isCharging(), inMobReach(e, p, REACH_SLACK));
				rivals.add(new Rival(e, new Targeting.Rival(score.id(), score.priority(), score.distance(), score.hp(), score.walks(), arrivesIn,
					e == front, pursues ? pursuit(e, arrivesIn) : null, e == chaser, e == winnable), r.why()));
			}
			return rivals;
		}

		/** 這隻追兵怎麼追來：速度，以及自己照站位走一步之後牠幾 tick 後打得到。 */
		private Targeting.Pursuit pursuit(LivingEntity mob, int arrivesIn) {
			boolean flying = Threats.flying(mob);
			double speed = flying ? Footwork.flyingPursuitSpeed(mob) : Footwork.speedOf(mob);
			int afterStep = arrivesIn;
			Vec3 step = evasion.plan().step();
			if (step != null) {
				Vec3 next = p.position().add(step.scale(travelSpeed() * Footwork.STEP_TICKS));
				afterStep = Footwork.arriveTicks(new Footwork.Foe(mob, true, speed, kit.swingWatch.readyIn(mob, kit.tick())), next, p);
			}
			return new Targeting.Pursuit(speed, !flying, afterStep);
		}

		/** 記下現在是哪一隻追兵在壓著自己、從何時開始({@link #pressedFor})；沒有壓力就忘掉。 */
		private void trackPursuer() {
			if (terms.keepsTarget() || state.outmatched() || detoured() || k != ThreatKind.RANGED) return;
			Rival nearest = nearestPursuer();
			if (nearest == null || nearest.score().arrivesIn() >= attackWindow() && !checkNow(nearest)) {
				pursuer = null;
			} else if (pursuer != nearest.entity()) {
				pursuer = nearest.entity();
				pressureSince = kit.tick();
			}
		}

		private Rival nearestPursuer() {
			Targeting.Rival nearest = Targeting.nearestPursuer(scores());
			if (nearest == null) return null;
			for (Rival r : rivals()) if (r.score() == nearest) return r;
			throw new IllegalStateException("pursuer is not in this tick's list");
		}

		/** 這隻追兵快打到了，現在就該原地擋牠一下({@link Targeting#shouldCheckPursuer})。 */
		private boolean checkNow(Rival nearest) {
			return Targeting.shouldCheckPursuer(nearest.score().arrivesIn(), Footwork.MARGIN, Busy.STRIKE_THEN_GUARD_VS_SWING,
				canStrikeNow(mc, los), nearest.entity().isOnFire());
		}

		/**
		 * 追遠程怪途中的近戰壓力：目標層說該回頭打({@link Targeting.Why#PURSUER})就換過去，記下原本追的遠程怪；
		 * 正在打追兵時，沒有壓力了就回頭追；其餘只在牠快打到時原地擋牠一下。
		 */
		private Outcome handlePursuer() {
			Rival nearest = nearestPursuer();
			int reachIn = nearest == null ? Integer.MAX_VALUE : nearest.score().arrivesIn();
			if (detoured()) {
				int resumeWindow = Math.max(attackWindow(), Busy.STRIKE_THEN_GUARD_VS_SWING + Busy.CRIT_AIR);
				if (kit.tick() - lastFrontTick < Targeting.FRONT_COOLDOWN || reachIn < resumeWindow) return null;
				return resumeRangedPursuit(mc) ? Outcome.CONTINUE : null;
			}
			if (switchReason() == Targeting.Why.PURSUER) {
				LivingEntity ranged = target;
				rangedObjective = ranged;
				retargetFront(picked().entity());
				BlockPos spot = evasion.coverInTime(mc, List.of(ranged), reachIn);
				if (spot != null) goTo(Goals.at(spot), spot);
				return Outcome.CONTINUE;
			}
			if (nearest == null || !checkNow(nearest)) return null;
			return checkPursuer(mc, nearest.entity(), reachIn) ? Outcome.CONTINUE : null;
		}

		@Override
		public boolean detoured() {
			return rangedObjective != null;
		}

		@Override
		public int attackWindow() {
			LivingEntity ranged = rangedObjective != null ? rangedObjective : target;
			double neededDistance = bow && los ? 0
				: Math.max(0, Math.sqrt(ranged.getBoundingBox().distanceToSqr(p.getEyePosition())) - p.entityInteractionRange());
			return Targeting.pursuitWindow(CombatSensing.cooldownTicks(p), (int) Math.ceil(neededDistance / travelSpeed()), Footwork.MARGIN);
		}

		@Override
		public int pressedFor(int rival) {
			return pursuer != null && pursuer.getId() == rival ? (int) (kit.tick() - pressureSince) : 0;
		}

		@Override
		public double travelSpeed() {
			return Footwork.travelSpeed(p);
		}

		@Override
		public int target() {
			return target.getId();
		}

		@Override
		public boolean targetGone() {
			return !target.isAlive();
		}

		@Override
		public int engagedPriority() {
			return engagedPriority;
		}

		@Override
		public boolean holdingFront() {
			return Combat.this.holdingFront();
		}

		@Override
		public boolean wantsCover() {
			return style() == Tactics.Style.RANGED && ranged().plain() == RangedStance.COVER;
		}

		@Override
		public double targetHp() {
			return target.getHealth();
		}

		@Override
		public double weaponDamage() {
			return Inv.bestWeapon(p, stack -> true).damage();
		}

		// 近戰交手優先集火收頭，僅在原目標已拉遠或新貼近怪明顯更容易擊殺時轉火(避免輪流揮劍 0 擊殺)。
		@Override
		public int strikeWindow() {
			return CombatSensing.cooldownTicks(p) + Footwork.MARGIN;
		}

		// 高處烈焰使者在正上方陡峭區內：舉盾容易從頭頂後半側穿透，先找掩體或水平退離正下方
		@Override
		public boolean steepOverhead() {
			return guard.steepOverhead();
		}

		@Override
		public boolean crossfire() {
			return guard.spread();
		}

		// 要擋的攻擊從相差太大的方向同時來，盾只擋得住一邊：來得及就躲到能擋住牠們的位置，來不及就照常舉盾
		@Override
		public boolean coverReachable() {
			cover = evasion.coverInTime(mc, guard.sources(), rangedIn);
			return cover != null;
		}

		@Override
		public Tactics.Style style() {
			return style;
		}

		private Tactics.Style styleOf() {
			return switch (k) {
				case EXPLODER -> Tactics.Style.CREEPER;
				case AVOID -> Tactics.Style.AVOID;
				// 地獄幽靈飄在半空追不到：站著射，飛近再砍。界伏蚌關殼時護甲很高：舉盾等牠開殼再砍
				case RANGED -> target instanceof Ghast ? Tactics.Style.FLYER
					: target instanceof Shulker shulker && shulker.getClientPeekAmount(1f) < SHULKER_SHUT && inReach && los ? Tactics.Style.SHELLED
					: Tactics.Style.RANGED;
				default -> hostile && Threats.flying(target) ? Tactics.Style.FLYER : Tactics.Style.MELEE;
			};
		}

		@Override
		public double distance() {
			return d;
		}

		@Override
		public boolean sees() {
			return los;
		}

		@Override
		public boolean inReach() {
			return inReach;
		}

		@Override
		public boolean bowReady() {
			return bow;
		}

		@Override
		public boolean drawCanFinish(double minimum) {
			return CombatArchery.keepDrawing(p, d, minimum);
		}

		@Override
		public boolean worthShooting() {
			return Odds.worthShooting(me, target.getHealth(), meleeNear, shooters, targetArmor, targetToughness);
		}

		@Override
		public boolean backingOff() {
			return backoff > 0;
		}

		@Override
		public RangedStance stance() {
			if (stance == null) {
				RangedCall call = ranged();
				// 該找掩體卻被跑不掉的怪追著：看得到牠就回頭打牠(FACE_CHASER)，找不到牠就躲不了，只好推進
				boolean cornered = call.plain() == RangedStance.COVER && !terms.keepsTarget() && Combat.this.cannotOutrun(mc)
					&& switchReason() != Targeting.Why.CHASER;
				stance = cornered ? settled(call.canShoot(), call.stalled(), call.exposed(), call.finishShot(), false, true) : call.plain();
			}
			return stance;
		}

		/** 對遠程怪的打法，還沒看「躲不躲得了」。 */
		private RangedCall ranged() {
			if (ranged != null) return ranged;
			boolean canShoot = !shotFailed && me.bow() && los && archery.clearShot(p);
			boolean stalled = StuckPolicy.isStalled(StuckPolicy.Category.COMBAT, noCloserTicks);
			double exposed = CombatSensing.rangedPressure(mc, target, archers, me, me.shield(), !meleeNear.isEmpty());
			boolean finishShot = canShoot && (overheadBlaze || CombatArchery.keepDrawing(p, d, EARLY_RELEASE_VS_SHOOTER))
				&& Odds.worthShooting(me, target.getHealth(), meleeNear, shooters, targetArmor, targetToughness);
			boolean spell = target instanceof Evoker evoker && los && me.hp() >= Survival.recoverHp(me.stopHp())
				&& CombatSensing.evokerSpell(evoker) == SUMMON_VEX;
			RangedStance plain = settled(canShoot, stalled, exposed, finishShot, false, false);
			boolean summoning = spell && plain != RangedStance.SHOOT && plain != RangedStance.COVER;
			ranged = new RangedCall(canShoot, stalled, exposed, finishShot, summoning,
				summoning ? settled(canShoot, stalled, exposed, finishShot, true, false) : plain);
			return ranged;
		}

		/** 照勝算算出基本打法，再照處境修正({@link Tactics#settle})。 */
		private RangedStance settled(boolean canShoot, boolean stalled, double exposed, boolean finishShot, boolean spell, boolean cornered) {
			RangedStance base = RangedStance.of(me, d, canShoot, stalled, target.getHealth(),
				meleeNear, exposed, shooters, targetArmor, targetToughness);
			return Tactics.settle(base, finishShot, terms, me.hard(), me.shield(), spell, cornered);
		}

		@Override
		public boolean hardDifficulty() {
			return me.hard();
		}

		@Override
		public boolean belowRecoverHp() {
			return me.hp() < Survival.recoverHp(me.stopHp());
		}

		@Override
		public boolean worthFighting() {
			return meleeOdds().worth();
		}

		/** 近戰打這個目標的勝算：附近的近戰怪加上會還手的目標。 */
		private MeleeOdds meleeOdds() {
			if (meleeOdds != null) return meleeOdds;
			List<Odds.MeleeThreat> all = meleeNear;
			// 狩獵牛羊不算牠的傷害；被惹毛會還手的(鐵傀儡)要算
			if (hostile || !hunting() || Threats.angry(target)) {
				all = new ArrayList<>(meleeNear);
				all.add(Odds.meleeThreatOf(id(target), SurvivalScan.meleeHit(target, id(target))));
			}
			double exposed = CombatSensing.rangedPressure(mc, target, archers, me, me.shield(), !all.isEmpty());
			meleeOdds = new MeleeOdds(all, exposed, Odds.worthFighting(me, target.getHealth(), d, all, exposed, false, targetArmor, targetToughness));
			return meleeOdds;
		}

		@Override
		public boolean waterFight() {
			boolean inOpenWater = WaterFloat.needsSurfaceFloat(mc);
			return Approach.shouldDirectWaterChase(inOpenWater, los, WaterFloat.isOnWaterSurface(mc.level, target))
				|| inOpenWater && inReach() && los;
		}

		@Override
		public boolean windingUp() {
			return state.windingUp();
		}

		@Override
		public boolean ableToSprintOff() {
			return !p.isSprinting() && p.getFoodData().hasEnoughFood() && p.onGround();
		}

		@Override
		public boolean windUpGap() {
			return incoming.rangedClearFor(Busy.SPRINT_STRIKE_THEN_GUARD);
		}

		@Override
		public boolean heldByRules() {
			return blocked != null;
		}

		@Override
		public boolean blockingSwing() {
			return state.blockingSwing();
		}

		@Override
		public boolean targetStunned() {
			return target instanceof Ravager ravager && ravager.getStunnedTick() > 0;
		}

		@Override
		public boolean hasFootworkPlan() {
			return evasion.plan() != Footwork.Plan.NONE;
		}

		/**
		 * 做這個動作。回傳 null 是做了但這個 tick 還沒有結果(沒事可做，或只是改了狀態)，接著問後面的動作。
		 * 照目標種類打的那幾個動作(KEEP_AWAY 以後)做完時，這個 tick 沒在射就把拉到一半的弓收起來，不然會一直拉著、也舉不起盾。
		 */
		Outcome perform(Tactics.Move move) {
			Outcome done = act(move);
			if (done == null || move.compareTo(Tactics.Move.KEEP_AWAY) < 0) return done;
			if (!archery.isShooting() && archery.hasBowDraw(p)) archery.cancelDraw(mc, archery.drawStopReason(p, k, d, los));
			return blocked != null ? Outcome.BLOCKED : Outcome.CONTINUE;
		}

		/** 做這個動作。回傳 null 是做了但這個 tick 還沒有結果(沒事可做，或只是改了狀態)，接著問後面的動作。 */
		private Outcome act(Tactics.Move move) {
			return switch (move) {
				case AVOID_BLAST -> {
					evasion.avoidExplosion(mc, swelling);
					yield Outcome.CONTINUE;
				}
				case HANDLE_HAZARD -> evasion.handleCombatFire(mc) ? Outcome.CONTINUE : null;
				case EAT -> evasion.eatInGap(mc) ? Outcome.CONTINUE : null;
				case DEFLECT -> {
					String deflected = Deflect.tryHit(kit, mc, source);
					if (deflected == null) yield null;
					archery.cancelDraw(mc, "deflect");
					halt();
					tactic("deflect_" + deflected);
					yield Outcome.CONTINUE;
				}
				case DODGE_UNBLOCKABLE -> evasion.dodgeUnblockable(mc) ? Outcome.CONTINUE : null;
				case LEAVE_SUBMERGED -> {
					archery.cancelDraw(mc, "deep_water");
					if (hunting()) yield Outcome.SUBMERGED_TARGET;
					evasion.startEscape("leave_deep_water");
					yield null;
				}
				case DODGE_SHOT -> {
					if (CombatArchery.drawingBow(p) && p.getTicksUsingItem() >= QUICK_RELEASE_DRAW && los && d > Tactics.BOW_CONTINUE_MIN_DIST && worthShooting()) {
						archery.releaseArrow(mc, "bow_before_dodge");
					} else if (archery.hasBowDraw(p)) {
						archery.cancelDraw(mc, "dodge");
					}
					evasion.dodge(mc);
					yield Outcome.CONTINUE;
				}
				case SHIELD_BOTH -> {
					halt();
					evasion.releaseMoveKeys();
					state.clearWindups();
					Moves.lookAt(p, p.getEyePosition().add(facing().x() * 4, 0, facing().z() * 4));
					raiseShield(mc);
					tactic(facing().coversAll() ? "shield_both_sides" : "shield_priority");
					yield Outcome.CONTINUE;
				}
				case SWITCH_TARGET -> {
					Rival to = picked();
					if (pick.why() == Targeting.Why.MORE_URGENT) {
						engage(new Threat(to.entity(), to.score().priority(), to.why()));
						kit.log.log(source, logPrefix + "_retarget", to.why());
					} else {
						retargetFront(to.entity());
					}
					yield Outcome.CONTINUE;
				}
				case LEAVE_STEEP_FIRE -> {
					List<Blaze> overhead = CombatSensing.overheadBlazes(mc, kit, target);
					yield !overhead.isEmpty() && evasion.positionForHighBlaze(mc, overhead, true) ? Outcome.CONTINUE : null;
				}
				case TAKE_COVER -> {
					lowerShield(mc);
					archery.cancelDraw(mc, "crossfire");
					tactic("cover_from_crossfire");
					goTo(Goals.at(cover), cover);
					yield Outcome.CONTINUE;
				}
				case SHIELD -> {
					if (!state.outmatched() && CombatArchery.drawingBow(p) && p.getTicksUsingItem() >= QUICK_RELEASE_DRAW && d > Tactics.BOW_CONTINUE_MIN_DIST && los
						&& incoming.rangedClearFor(Busy.SHOT_THEN_GUARD) && worthShooting()) {
						archery.releaseArrow(mc, "bow_before_guard");
					}
					holdGuard(mc);
					yield Outcome.CONTINUE;
				}
				case HANDLE_PURSUER -> handlePursuer();
				// 脫身途中被跑不掉的快怪追近：不再背對牠逃，改回正面應戰(SPEC §7.2)。
				case TURN_AND_FIGHT -> {
					boolean chased = switchReason() == Targeting.Why.CHASER;
					evasion.clearOutmatched();
					if (!chased) yield null;
					retargetFront(picked().entity());
					yield Outcome.CONTINUE;
				}
				case DISENGAGE -> {
					if (hunting() && Combat.hardDifficulty(p) && finished(mc)) yield Outcome.OUTMATCHED;
					evasion.escape(mc);
					if (!archery.isShooting()) archery.cancelDraw(mc, "disengaging");
					yield blocked != null ? Outcome.BLOCKED : Outcome.CONTINUE;
				}
				case SHOOT_SUBMERGED -> shootSubmerged();
				case KEEP_AWAY -> {
					if (target instanceof Ghast) {
						// 沒弓躲地獄幽靈：看得到牠就面向牠舉盾，看不到就等
						halt();
						if (los) {
							Moves.lookAt(p, target.getBoundingBox().getCenter());
							raiseShield(mc);
						} else {
							lowerShield(mc);
						}
						tactic(los ? "shield_vs_ghast" : "wait_for_ghast");
					} else {
						if (hunting() && Combat.hardDifficulty(p)) evasion.startEscape("flee_" + id(target));
						lowerShield(mc);
						tactic("flee_" + id(target));
						flee(target, FLEE_RANGE);
					}
					yield Outcome.CONTINUE;
				}
				case WAIT_OPENING -> {
					halt();
					Moves.lookAt(p, target.getBoundingBox().getCenter());
					raiseShield(mc);
					tactic("wait_shulker_open");
					yield Outcome.CONTINUE;
				}
				case BACK_OFF -> {
					state.windUpDone();
					evasion.releaseMoveKeys();
					backoff--;
					flee(target, BACK_OFF_DISTANCE);
					yield Outcome.CONTINUE;
				}
				case KITE -> archery.kiteReposition(mc) ? Outcome.CONTINUE : null;
				case SHOOT -> shoot();
				case AMBUSH -> {
					evasion.ambush(mc);
					yield Outcome.CONTINUE;
				}
				case FACE_CHASER -> {
					retargetFront(picked().entity());
					yield Outcome.CONTINUE;
				}
				case CLEAR_MELEE -> {
					LivingEntity first = picked().entity();
					if (first instanceof Vex) rangedObjective = target;
					retargetFront(first);
					yield Outcome.CONTINUE;
				}
				case GIVE_UP -> {
					boolean vsRanged = style() == Tactics.Style.RANGED;
					List<Odds.MeleeThreat> melee = vsRanged ? meleeNear : meleeOdds().melee();
					double exposed = vsRanged ? ranged().exposed() : meleeOdds().exposed();
					logOdds(me, Odds.expectedLoss(me, target.getHealth(), d, melee, exposed, vsRanged, targetArmor, targetToughness),
						melee.size(), exposed);
					evasion.startEscape(vsRanged ? "back_off" : "disengage_outmatched");
					evasion.escape(mc);
					yield Outcome.CONTINUE;
				}
				case WATER_FIGHT -> {
					fightInWater();
					yield Outcome.CONTINUE;
				}
				// 衝刺擊退：出手前一 tick 先切好近戰武器，再按住前進並開衝刺，避免下一 tick 換武器重設冷卻
				case WIND_UP -> {
					selectMeleeWeapon(mc, target);
					if (p.getAttackStrengthScale(0) < Strike.READY_SWING) yield null;
					halt();
					lowerShield(mc);
					Moves.lookAt(p, target.getBoundingBox().getCenter());
					kit.body.press(Body.Key.FORWARD);
					p.setSprinting(true);
					state.windUp();
					yield Outcome.CONTINUE;
				}
				case STRIKE -> {
					if (!strike(mc)) yield null;
					switch (style()) {
						case CREEPER -> {
							evasion.releaseMoveKeys();
							tactic("hit_and_back");
							backoff = BACK_OFF_TICKS;
						}
						case FLYER -> tactic("hit_when_close");
						case RANGED -> tactic(ranged().summoning() ? "press_during_summon" : "charge");
						default -> tactic("melee");
					}
					yield Outcome.CONTINUE;
				}
				case HOLD -> {
					if (blocked == null && style() == Tactics.Style.RANGED && d < GUARD_RANGE && !state.jumpedForCrit()) raiseShield(mc);
					if (blocked == null && style() == Tactics.Style.FLYER) {
						halt();
						tactic("wait_for_flyer");
						Moves.lookAt(p, target.getBoundingBox().getCenter());
						if (d < Targeting.NEARBY) raiseShield(mc);
					}
					yield Outcome.CONTINUE;
				}
				case SPACE_OUT -> {
					halt();
					lowerShield(mc);
					Moves.lookAt(p, target.getBoundingBox().getCenter());
					tactic("hit_stunned");
					yield Outcome.CONTINUE;
				}
				case CLOSE_IN -> {
					closeIn();
					yield Outcome.CONTINUE;
				}
				case FOOTWORK -> {
					evasion.footwork(mc);
					yield Outcome.CONTINUE;
				}
			};
		}

		/** 這個 tick 要不要擋(驚慌逃跑時不擋)，以及接下來何時會挨打。 */
		private void watchIncoming() {
			boolean panic = k == ThreatKind.AVOID || Tactics.tooCloseToGuard(this);
			state.guarding(!panic && guard.update(mc, kit.tick()));
			incoming = CombatSensing.incoming(mc, kit, target, guard);
		}

		private boolean targetInDeepWater() {
			BlockPos targetPos = target.blockPosition();
			Level targetLevel = target.level();
			boolean waterBelow = targetLevel.getFluidState(targetPos.below()).is(FluidTags.WATER);
			boolean waterAbove = targetLevel.getFluidState(targetPos.above()).is(FluidTags.WATER);
			boolean targetSurfaceOpen = target.isInWater() && WaterFloat.hasOpenSurfaceAbove(targetLevel, targetPos);
			return Approach.isBlockedDeepWaterTarget(k == ThreatKind.AVOID, target.isInWater(),
				waterBelow, waterAbove, p.isEyeInFluid(FluidTags.WATER), los && inReach(), hunting(), hostile, targetSurfaceOpen);
		}

		/** 站位：被擊退或跳劈時人在空中也照算(誰會先打到自己)，只是 footwork() 不按方向鍵。 */
		private void planFootwork() {
			// 遠程怪也往前補位：閃箭時挑斜前方，邊閃邊靠近
			boolean closeIn = los && !Threats.flying(target) && !state.outmatched()
				&& (k == ThreatKind.MELEE || k == ThreatKind.NEUTRAL || k == ThreatKind.RANGED);
			evasion.computePlan(mc, target, closeIn);
			plan = evasion.plan();
		}

		/** 遠程攻擊與最先到的近戰怪一起算的舉盾朝向；一個 tick 只算一次。著火的怪貼上來時當成帶火的攻擊，優先擋牠。 */
		private ShieldFacing.Choice facing() {
			if (facingKnown) return facing;
			facingKnown = true;
			List<Incoming.Hit> both = new ArrayList<>(guard.hits());
			both.add(new Incoming.Hit(front.getId(), Incoming.Kind.MELEE, meleeIn, false)
				.from(front.getX() - p.getX(), front.getZ() - p.getZ()).ignites(front.isOnFire()));
			facing = ShieldFacing.choose(both);
			return facing;
		}

		/** 走不近的判斷：擋箭的 tick 不算；砍中時在 strike() 重算。 */
		private void trackApproach() {
			if (d < closest - CLOSER_BY) {
				closest = d;
				noCloserTicks = 0;
			} else {
				noCloserTicks++;
			}
		}

		private Outcome shootSubmerged() {
			if (target.getHealth() < submergedHealth) submergedMisses = 0;
			submergedHealth = target.getHealth();
			int before = archery.shots();
			if (submergedMisses < SUBMERGED_MISS_LIMIT && archery.shoot(mc, "bow_from_shore", EARLY_RELEASE_VS_SHOOTER)) {
				submergedMisses += archery.shots() - before;
				return Outcome.CONTINUE;
			}
			archery.cancelDraw(mc, "deep_water");
			if (hunting()) return Outcome.SUBMERGED_TARGET;
			evasion.startEscape("leave_deep_water");
			evasion.escape(mc);
			return Outcome.CONTINUE;
		}

		/** 開弓；沒射成(彈道被擋、還沒準備好)回傳 null。對遠程怪沒射成就當成沒有弓，重新決定打法。 */
		private Outcome shoot() {
			boolean shot = switch (style()) {
				case RANGED -> archery.shoot(mc, "bow_duel", EARLY_RELEASE_VS_SHOOTER);
				case FLYER -> archery.shoot(mc, "bow", EARLY_RELEASE_VS_FLYER);
				case CREEPER -> archery.shoot(mc, "bow_creeper", EARLY_RELEASE);
				default -> archery.shoot(mc, "bow_first", EARLY_RELEASE);
			};
			if (!shot) {
				if (style() == Tactics.Style.RANGED) {
					shotFailed = true;
					ranged = null;
					stance = null;
					rivals = null;
					picked = false;
				}
				return null;
			}
			if (style() == Tactics.Style.CREEPER) {
				state.windUpDone();
				evasion.releaseMoveKeys();
			}
			return Outcome.CONTINUE;
		}

		/** 人在開放水域：按住空白鍵浮在水面，目標還沒進攻擊距離就同時按前進；進了攻擊距離就在水面上打。 */
		private void fightInWater() {
			boolean chase = Approach.shouldDirectWaterChase(WaterFloat.needsSurfaceFloat(mc), los, WaterFloat.isOnWaterSurface(mc.level, target));
			halt();
			evasion.holdWaterKeys(chase && !inReach());
			boolean hit = strike(mc);
			if (!hit && blocked != null) {
				evasion.releaseWaterKeys();
				return;
			}
			tactic("melee");
			if (hit) return;
			Moves.lookAt(p, target.getBoundingBox().getCenter());
			if (Approach.shouldWaitInReach(inReach(), los)) {
				evasion.holdWaterKeys(false);
				if (hostile && !Threats.bodySlams(target) && d < GUARD_RANGE && !state.jumpedForCrit()) raiseShield(mc);
				return;
			}
			if (d >= GUARD_RANGE) lowerShield(mc);
			evasion.holdWaterKeys(true);
		}

		/** 往目標走。 */
		private void closeIn() {
			switch (style()) {
				case RANGED -> {
					if (overheadBlaze) {
						approach(mc);
						return;
					}
					lowerShield(mc);
					tactic(ranged().summoning() ? "press_during_summon" : stance == RangedStance.GUARD_ADVANCE ? "shield_advance" : "charge");
					if (Approach.shouldDirectSprintPursuit(target instanceof Evoker, los, p.isInWater(), p.isInLava(),
						p.onGround(), target.getY() - p.getY(), d) && evasion.tryDirectSprintToward(mc, target)) {
						return;
					}
					approach(mc);
				}
				case MELEE -> {
					// 跳劈滯空中不重新尋路
					if (state.jumpedForCrit() && !p.onGround()) return;
					if (d >= GUARD_RANGE) lowerShield(mc);
					tactic("melee");
					approach(mc);
				}
				default -> approach(mc);
			}
		}
	}

	/** 舉盾擋：停下 Baritone(走路會轉視角)、對準射手或箭的來向、舉盾。 */
	private void holdGuard(Minecraft mc) {
		halt();
		evasion.releaseMoveKeys();
		state.clearWindups();
		beforeRaising(mc);
		guard.hold(kit.hands, mc);
		String src = guard.source();
		tactic(src.startsWith("arrow") || src.startsWith("trident") || src.endsWith("_drawing") ? "shield_vs_bow" : "shield_block");
	}

	/** 開打時自動備戰：穿上背包裡的護甲、把盾牌換到副手。 */
	private boolean prepare(Minecraft mc) {
		String done = kit.hands.equipForCombat(mc);
		if (done.isEmpty()) return false;
		kit.log.log(source, logPrefix + "_equip", done);
		return true;
	}

	/** 記下挨打次數和盾擋次數，剛挨了一下就記一筆是誰打的。 */
	private void trackDamage(LocalPlayer p) {
		if (record.trackDamage(p)) {
			var src = p.getLastDamageSource();
			Entity by = src == null ? null : src.getEntity();
			kit.log.log(source, logPrefix + "_hurt", (src == null ? "?" : src.getMsgId()) + " by=" + (by == null ? "?" : id(by))
				+ (by == null ? "" : " dist=" + fmt(by.distanceTo(p))) + " shield=" + (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND)
				+ " tactic=" + tactic + " target=" + id(target));
		}
	}

	private boolean canStrikeNow(Minecraft mc, boolean los) {
		return los && inReach(mc) && mc.player.getAttackStrengthScale(0) >= Strike.READY_SWING;
	}

	/** 暫停(例如 HuntTask 被反射暫時接手)：收盾/收弓、放開按鍵、停下移動，但不寫 fight_summary。 */
	public void suspend(Minecraft mc) {
		kit.danger.setIgnoredEntity(-1);
		state.clearWindups();
		if (mc.player != null && mc.gameMode != null) {
			if (archery.hasBowDraw(mc.player)) archery.cancelDraw(mc, "suspended");
			else lowerShield(mc);
		}
		evasion.releaseMoveKeys();
		kit.hands.letGo(mc);
		halt();
	}

	/** 結束時：放下盾牌或收弓、放開使用鍵、停下移動。斷線時(沒有玩家)只放開按鍵。 */
	public void release(Minecraft mc) {
		release(mc, "ended");
	}

	public void release(Minecraft mc, String how) {
		kit.danger.setIgnoredEntity(-1);
		state.clearWindups();
		if (mc.player != null && mc.gameMode != null) {
			if (archery.hasBowDraw(mc.player)) archery.cancelDraw(mc, targetDied() ? "target_died" : how);
			else lowerShield(mc);
			summarize(mc, how);
		}
		evasion.releaseMoveKeys();
		kit.hands.letGo(mc);
		halt();
	}

	public boolean targetDied() {
		return target != null && (target.isDeadOrDying() || target.getRemovalReason() == Entity.RemovalReason.KILLED);
	}

	/** 只有剛出手的目標才算自己打死的，免得把自然死亡或別人的擊殺算進來。 */
	private boolean recentlyAttackedTarget() {
		return record.creditsKill(target.getId(), kit.tick());
	}

	private void summarize(Minecraft mc, String how) {
		if (!record.started()) return;
		LocalPlayer p = mc.player;
		boolean targetDied = targetDied();
		boolean killed = targetDied && recentlyAttackedTarget();
		String result;
		if (p.isDeadOrDying()) result = "died";
		else if (targetDied) result = killed ? "killed" : "target_died";
		else if (state.outmatched()) result = "disengaged";
		else result = how;
		kit.log.log(source, "fight_summary", record.close(kit.tick(), p, killed, archery, result));
	}

	// ---- 戰術 ----

	/** 放下盾砍一下(或吃一口、滅個火)再舉回來的這段時間內，沒有遠程攻擊會到。 */
	boolean strikeGap() {
		return incoming.rangedClearFor(Busy.STRIKE_THEN_GUARD);
	}

	Incoming incoming() {
		return incoming;
	}

	private boolean checkPursuer(Minecraft mc, LivingEntity approaching, int reachIn) {
		LocalPlayer p = mc.player;
		if (p.isWithinEntityInteractionRange(approaching, 0) && p.getAttackStrengthScale(0) >= Strike.READY_SWING) {
			archery.cancelDraw(mc, "melee_pressure");
			selectMeleeWeapon(mc, approaching);
			if (p.getAttackStrengthScale(0) >= Strike.READY_SWING && kit.guard.canAttack(approaching).allowed()) {
				halt();
				Moves.lookAt(p, approaching.getBoundingBox().getCenter());
				attackTarget(mc, approaching, false);
				tactic("check_pursuer");
				return true;
			}
		}
		if (!hasShield(mc) || Threats.bodySlams(approaching)
			|| (reachIn >= Busy.STRIKE_THEN_GUARD_VS_SWING && !inMobReach(approaching, p, REACH_SLACK))
			|| (!approaching.isOnFire() && state.guarding() && !ShieldGuard.canSafelyStop(mc, approaching.position()))) {
			return false;
		}
		halt();
		Moves.lookAt(p, approaching.getBoundingBox().getCenter());
		raiseShield(mc);
		tactic("guard_pursuer");
		return true;
	}

	private void retargetFront(LivingEntity front) {
		lastFrontTick = kit.tick();
		engageTarget(front);
		kit.log.log(source, logPrefix + "_retarget", id(front) + " front_runner dist=" + fmt(front.distanceTo(Minecraft.getInstance().player)));
		tactic("front_runner");
	}

	private LivingEntity pickWinnableMelee(Minecraft mc, List<LivingEntity> archers, Fighter me,
		List<Odds.MeleeThreat> allMelee) {
		for (LivingEntity candidate : CombatSensing.nearbyActiveMelee(mc, kit, target)) {
			double exposedFacing = CombatSensing.rangedPressure(mc, candidate, archers, me, me.shield(), true);
			if (Targeting.shouldClearMeleeBeforeRanged(me, candidate.getHealth(), candidate.distanceTo(mc.player),
				allMelee, exposedFacing, Inv.wornArmor(candidate), Inv.armorToughness(candidate))) {
				return candidate;
			}
		}
		return null;
	}

	private void logOdds(Fighter me, double loss, int melee, double exposed) {
		if (state.outmatched()) return;
		kit.log.log(source, logPrefix + "_odds", id(target) + " expected_loss=" + fmt(loss) + " hp=" + fmt(me.hp()) + " melee=" + melee
			+ " ranged_exposed=" + fmt(exposed) + " armor=" + me.armor() + " weapon=" + fmt(me.weaponDamage()) + " shield=" + me.shield()
			+ " difficulty=" + Minecraft.getInstance().level.getLevelData().getDifficulty().getSerializedName());
	}

	// ---- 動作與協作介面 ----

	private Inv.Weapon selectMeleeWeapon(Minecraft mc, LivingEntity opponent) {
		LocalPlayer p = mc.player;
		if (RuleGuard.protectedNearTarget(p, opponent) != null) {
			if (!kit.hands.holdWeapon(mc, s -> s.is(ItemTags.AXES))) kit.hands.hold(mc, s -> !s.is(ItemTags.SWORDS));
			return Inv.bestWeapon(p, s -> s.is(ItemTags.AXES));
		}
		kit.hands.holdWeapon(mc, s -> true);
		return Inv.bestWeapon(p, s -> true);
	}

	/**
	 * 目標在攻擊距離內而且看得到時出手：照 {@link Strike} 的決定舉盾擋、等、起跳或砍。真的砍下去才回傳 true。
	 * 守門員不准打時記在 {@link #blocked}，自衛就退開。
	 */
	boolean strike(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (!inReach(mc) || !p.hasLineOfSight(target)) {
			state.landed();
			return false;
		}
		halt();
		Moves.lookAt(p, target.getBoundingBox().getCenter());
		Swing swing = new Swing(mc, selectMeleeWeapon(mc, target));
		Strike.Call call = Strike.decide(swing);
		if (!swing.midJump()) state.landed();
		switch (call) {
			case BLOCK -> {
				state.landed();
				raiseShield(mc);
				state.blockSwing();
				tactic("block_then_hit");
				return false;
			}
			case JUMP -> {
				lowerShield(mc);
				p.jumpFromGround();
				state.jumped();
				return false;
			}
			case WAIT -> {
				return false;
			}
			default -> {
			}
		}
		RuleGuard.Verdict v = kit.guard.canAttack(target);
		if (!v.allowed()) {
			blocked = v;
			state.landed();
			if (!hunting()) {
				if (kit.tick() - lastHoldLog >= HOLD_LOG_TICKS) {
					lastHoldLog = kit.tick();
					kit.log.log(source, logPrefix + "_hold", v.reason());
				}
				flee(target, BACK_OFF_DISTANCE);
			}
			return false;
		}
		attackTarget(mc, target, call == Strike.Call.CRIT);
		return true;
	}

	/** 出手前的事實(給 {@link Strike})：冷卻、是不是在跳劈途中、目標與別的近戰怪何時打得到。 */
	private final class Swing implements Strike.Facts {
		private final Minecraft mc;
		private final LocalPlayer p;
		private final Inv.Weapon weapon;
		private final float cooldown;
		private final boolean midJump;

		Swing(Minecraft mc, Inv.Weapon weapon) {
			this.mc = mc;
			this.p = mc.player;
			this.weapon = weapon;
			this.cooldown = p.getAttackStrengthScale(0);
			this.midJump = state.jumpedForCrit() && !p.onGround() && !p.isInLiquid() && !p.onClimbable();
		}

		@Override
		public boolean hasShield() {
			return Combat.this.hasShield(mc);
		}

		@Override
		public Incoming incoming() {
			return incoming;
		}

		@Override
		public int target() {
			return target.getId();
		}

		@Override
		public boolean targetInItsReach() {
			return inMobReach(target, p, REACH_SLACK);
		}

		@Override
		public int weaponCooldown() {
			return CombatSensing.cooldownTicks(p);
		}

		@Override
		public boolean weaponReady() {
			return cooldown >= Strike.READY_SWING;
		}

		@Override
		public boolean midJump() {
			return midJump;
		}

		@Override
		public boolean critReady() {
			return midJump && Strike.critReady(false, p.fallDistance, cooldown);
		}

		@Override
		public boolean critKills() {
			return target.getHealth() <= Odds.damageAfterArmor(weapon.damage() * Odds.CRIT_MULTIPLIER,
				Inv.wornArmor(target), Inv.armorToughness(target));
		}

		@Override
		public boolean ableToJump() {
			return !(target instanceof Creeper) && Strike.shouldJumpForCrit(p.onGround(), p.isInLiquid(), p.onClimbable(),
				CombatSensing.headroom(mc), weapon.interval(), cooldown, state.guarding());
		}

		/** 跳起來會照現在的速度漂一段：最先貼上來的那隻要從落點算。 */
		@Override
		public int frontAtLanding() {
			LivingEntity front = evasion.plan().front();
			if (front == null) return Incoming.NEVER;
			Vec3 v = p.getDeltaMovement();
			Vec3 landed = p.position().add(v.x * Strike.CRIT_AIR_DRIFT, 0, v.z * Strike.CRIT_AIR_DRIFT);
			return Footwork.arriveTicks(new Footwork.Foe(front, true, Footwork.speedOf(front), kit.swingWatch.readyIn(front, kit.tick())), landed, p);
		}

		@Override
		public boolean frontIsTarget() {
			return evasion.plan().front() == target;
		}
	}

	private void attackTarget(Minecraft mc, LivingEntity opponent, boolean crit) {
		LocalPlayer p = mc.player;
		lowerShield(mc);
		if (crit && p.isSprinting()) p.setSprinting(false);
		int swingNow = kit.swingWatch.readyIn(opponent, kit.tick());
		kit.log.log(source, logPrefix + "_attack", id(opponent) + " 距離 " + fmt(opponent.distanceTo(p)) + (crit ? " crit" : "")
			+ (swingNow >= 0 ? " swing_in=" + swingNow : ""));
		kit.attack.strike(mc, opponent, source);
		record.swung(crit);
		state.landed();
		if (opponent == target) {
			record.hit(target.getId(), kit.tick());
			evasion.clearAmbushing();
			closest = target.distanceTo(p);
			noCloserTicks = 0;
		} else {
			record.met(id(opponent));
		}
	}

	private Fighter assessSelf(LocalPlayer p) {
		Fighter me = assess(p, SurvivalScan.stopHp(Minecraft.getInstance()));
		return me.bow() && !archery.readyToShoot(p) ? me.withBow(false) : me;
	}

	boolean cannotOutrun(Minecraft mc) {
		return SurvivalScan.cannotOutrun(mc);
	}

	List<Footwork.Foe> foes(Minecraft mc) {
		return CombatSensing.foes(mc, kit, target);
	}

	CombatArchery archery() {
		return archery;
	}

	CombatEvasion evasion() {
		return evasion;
	}

	ShieldGuard guard() {
		return guard;
	}

	long startTick() {
		return record.startTick();
	}

	long lastHitTick() {
		return record.lastHitTick();
	}

	void clearWindups() {
		state.clearWindups();
	}

	int noCloserTicks() {
		return noCloserTicks;
	}

	void resetApproachProgress(Minecraft mc) {
		noCloserTicks = 0;
		closest = target.distanceTo(mc.player);
	}

	String currentTactic() {
		return tactic;
	}

	void resetPathThrottle() {
		walk.hurry();
	}

	void recordHit(LivingEntity hitTarget) {
		record.shot();
		record.hit(hitTarget.getId(), kit.tick());
	}

	void forcePath(Goal goal, BlockPos key) {
		walkApproaches = false;
		walk.to(goal, key);
	}

	private static boolean holdingShield(LocalPlayer p) {
		return p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND
			&& p.getOffhandItem().has(DataComponents.BLOCKS_ATTACKS);
	}

	boolean hasShield(Minecraft mc) {
		return ShieldGuard.hasShield(mc.player);
	}

	void raiseShield(Minecraft mc) {
		beforeRaising(mc);
		ShieldGuard.raise(kit.hands, mc);
	}

	/** 舉盾前的記帳：記下舉起的時間(最短舉盾時間用)，拉到一半的弓先收掉。 */
	void beforeRaising(Minecraft mc) {
		if (!holdingShield(mc.player)) state.shieldRaised(kit.tick());
		if (archery.hasBowDraw(mc.player)) {
			archery.clearShooting();
			if (ShieldGuard.hasShield(mc.player)) {
				String reason = archery.drawStopReasonField();
				archery.cancelDraw(mc, reason == null ? "shield" : reason);
			}
		}
	}

	void lowerShield(Minecraft mc) {
		ShieldGuard.lower(kit.hands, mc);
	}

	void relaxShield(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND && kit.tick() - state.shieldRaisedAt() < Busy.SHIELD_MIN_HOLD) return;
		lowerShield(mc);
	}

	boolean inReach(Minecraft mc) {
		return mc.player.isWithinEntityInteractionRange(target, 0);
	}

	void approach(Minecraft mc) {
		boolean visible = mc.player.hasLineOfSight(target);
		BlockPos at = target.blockPosition();
		if (target instanceof Blaze && target.getY() > mc.player.getY() + BLAZE_ABOVE) {
			double dy = target.getY() - mc.player.getY();
			if (ShieldFacing.isBlazeOverhead(dy)) {
				List<Blaze> overhead = CombatSensing.overheadBlazes(mc, kit, target);
				if (evasion.positionForHighBlaze(mc, overhead, state.guarding())) return;
				halt();
				tactic("wait_high_blaze");
				Moves.lookAt(mc.player, target.getBoundingBox().getCenter());
				if (state.guarding()) raiseShield(mc);
				else relaxShield(mc);
				return;
			}
			double dx = target.getX() - mc.player.getX(), dz = target.getZ() - mc.player.getZ();
			if (dx * dx + dz * dz <= BLAZE_UNDER * BLAZE_UNDER) {
				halt();
				tactic("wait_under_blaze");
				Moves.lookAt(mc.player, target.getBoundingBox().getCenter());
				raiseShield(mc);
				return;
			}
			approachTo(new Goal.NearColumn(at.getX(), at.getZ(), (int) BLAZE_UNDER), at.atY(0));
			return;
		}
		// 旋風人跳在空中：腳下 1 格內全是空氣，三維的接近目標走不到(目標預檢判定不可能)；只縮短水平距離，等牠落地。
		// 要看得到牠：牠可能在試煉密室的另一層，只比水平座標會停在錯的樓層。烈焰使者那套等待與站位不照搬：旋風人會一直跳、換位置
		if (visible && Threats.leaps(target) && !target.onGround() && !target.isInWater()) {
			tactic("approach_under_leaper");
			approachTo(new Goal.NearColumn(at.getX(), at.getZ(), (int) LEAPER_UNDER), at.atY(0));
			return;
		}
		// 看不看得到都走到牠旁邊一格就好：牠那一格常要挖才站得進去(頭上的樹葉、矮縫)，
		// 旁邊的格子跟牠那一格共用一面，從那裡看牠中間沒有別的格子擋
		approachTo(Goals.near(at, 1), at);
	}

	/** 走向目標；之後 {@link #approachFailure} 問得到這一趟為什麼沒到。 */
	private void approachTo(Goal goal, BlockPos key) {
		if (walk.toward(goal, key, SAME_GOAL_REPATH_TICKS)) {
			walkApproaches = true;
			evasion.releaseWaterKeys();
		}
	}

	/**
	 * 最近一趟走向目標的導航沒到就停下了：回傳導航交代的結果(搜尋預算用完、沒有路、先靠近的分段繞回原地…)；
	 * 還在走、已經到了、最近一次下的目標不是走向目標，或導航沒交代原因時回 null。
	 */
	public NavOutcome approachFailure() {
		if (!walkApproaches) return null;
		NavOutcome out = walk.outcome();
		return out != null && out.isFailure() ? out : null;
	}

	/** 最近一次下給導航的目標是走向目標(不是拉開或找站位)。 */
	public boolean approachingTarget() {
		return walkApproaches;
	}

	void flee(Entity from, double distance) {
		BlockPos at = from.blockPosition();
		goTo(Goals.away(distance, at), at);
	}

	/** 走去這個目的地；重新規劃有節流({@link Walk#toward(Goal, BlockPos, int)})。 */
	void goTo(Goal goal, BlockPos key) {
		if (walk.toward(goal, key, SAME_GOAL_REPATH_TICKS)) {
			walkApproaches = false;
			evasion.releaseWaterKeys();
		}
	}

	boolean isApproaching() {
		return walk.heading();
	}

	/** 這場戰鬥叫的導航還在走。 */
	boolean walking() {
		return walk.active();
	}

	Walk walk() {
		return walk;
	}

	void halt() {
		walk.halt();
	}

	void tactic(String t) {
		if (t.equals(tactic)) return;
		tactic = t;
		record.used(t);
		kit.log.log(source, logPrefix + "_tactic", id(target) + "：" + t);
	}

	static String id(Entity e) {
		return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath();
	}

	public static String fmt(double d) {
		return String.format(Locale.ROOT, "%.1f", d);
	}
}
