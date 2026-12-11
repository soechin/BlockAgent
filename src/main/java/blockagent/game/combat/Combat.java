package blockagent.game.combat;

import blockagent.core.combat.Targeting;
import blockagent.core.combat.Incoming;
import blockagent.core.combat.Tactics;
import blockagent.core.combat.Busy;
import blockagent.game.act.Occupancy;
import blockagent.core.nav.Goal;
import blockagent.game.nav.Goals;
import blockagent.game.act.Body;
import blockagent.game.scan.Sense;
import blockagent.core.combat.CombatPolicy;
import blockagent.core.combat.CombatPolicy.ThreatKind;
import blockagent.core.StuckPolicy;
import blockagent.core.Survival;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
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
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.Ravager;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.entity.monster.illager.Evoker;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 戰鬥主協調器(docs/SPEC.md S9.1b、S4.7)：自衛反射與 {@code hunt} 共用同一套戰術，
 * 並將環境感測({@link CombatSensing})、弓弩射擊({@link CombatArchery})與走位脫身({@link CombatEvasion})分由各自協作者處理。
 */
public final class Combat {
	/** 怎麼走和怎麼停：任務用自己的 path/stop(會記錄目標供反射結束後恢復)，反射直接叫 Baritone。 */
	public interface Mover {
		void path(Goal goal);

		void stop();
	}

	public enum Outcome {CONTINUE, BLOCKED, GONE, SUBMERGED_TARGET, OUTMATCHED}

	/** 反射用的威脅摘要：priority 越小越緊急。 */
	public record Threat(LivingEntity entity, int priority, String why) {
	}

	public static final double TRIGGER_RANGE = Threats.DEFAULT_RANGE;
	/** 近戰怪超過這個距離就收手(沒有弓時)；觸發條件也用同一個距離，免得一開始就結束、馬上又觸發。 */
	public static final double MELEE_RANGE = 8;
	/** 苦力怕已膨脹過半且在這個距離內時，來不及跑出爆炸範圍，原地舉盾面向牠擋爆({@link #blocksBlast})。 */
	private static final double CREEPER_SHIELD_DIST = 4.5;
	private static final float CREEPER_SHIELD_SWELL = 0.5f;
	/** 對近戰敵對怪起手拉弓的最低距離(格)。 */
	public static final double BOW_START_MIN_DIST = 6;
	/** 烈焰使者浮在空中時，站到牠正下方幾格內等牠。 */
	private static final double BLAZE_UNDER = 2.0;
	/** 在近戰怪攻擊距離內等這麼久都沒看到牠揮手，就當成不會揮手(用身體撞的)。 */
	private static final int SWING_GIVE_UP = 25;
	/** 換成最先到的近戰怪之後，這麼久內不再換。 */
	private static final int FRONT_COOLDOWN = 20;
	/** 舉盾 5 tick 才生效，再擋一下：舉起後至少這麼久才因為站位放下。 */
	private static final int SHIELD_MIN_HOLD = 12;
	/** 原版 SpellcasterIllager 的客戶端同步法術 ID。 */
	private static final byte SUMMON_VEX = 1;
	/** 近戰站位的範圍：目標在這個距離內、看得到時用 {@link Footwork} 一步一步走，更遠才交給 Baritone 走過去。 */
	private static final double FOOTWORK_RANGE = 6;
	/** 打中後這麼多 tick 內死掉算自己打死的(箭還在飛、死亡動畫)。 */
	private static final int KILL_CREDIT_TICKS = 40;
	private static final int SUBMERGED_MISS_LIMIT = 3;

	private final Agent agent;
	private final ActionLog.Source source;
	private final String logPrefix;
	private final Mover mover;
	/** true：hunt 主動去打；false：自衛反射。 */
	private final boolean hunting;
	private final ShieldGuard guard = new ShieldGuard();
	private final CombatArchery archery;
	private final CombatEvasion evasion;

	private LivingEntity target;
	/** 正面處理持續貼身的怪時，保留原本要追的遠程目標。 */
	private LivingEntity rangedObjective;
	private LivingEntity pursuer;
	private long pressureSince;
	private int pursuerReachIn = Integer.MAX_VALUE;
	/** 這 tick 的來襲時間表：「還有多久會挨打」都問它。 */
	private Incoming incoming = Incoming.NONE;
	private String tactic;
	private final Set<String> used = new LinkedHashSet<>();
	private int backoff;
	private long lastPathTick = -100;
	private BlockPos pathKey;
	private double closest;
	private int noCloserTicks;
	private int lostSightTicks;
	private RuleGuard.Verdict blocked;
	private int hits;
	private long lastHoldLog = -1000;
	private boolean prepared;
	/** 這 tick 在 strike() 裡舉盾等目標出手(先擋再砍)：站位不要再放下盾。 */
	private boolean blockingSwing;
	private long shieldRaisedAt = Long.MIN_VALUE / 2;
	/** 這個 tick 有遠程攻擊需要戒備(擋箭空檔可平砍但不跳劈)。 */
	private boolean guardActive;
	/** 為了跳劈起跳了，還沒出手。 */
	private boolean jumpedForCrit;
	/** 打苦力怕前先按前進+衝刺一 tick，讓這一下帶衝刺擊退。 */
	private boolean sprintWindup;
	/** 在目標攻擊距離內、還沒看到牠揮手已經等了幾 tick。 */
	private int swingWaitTicks;
	private long lastFrontTick = Long.MIN_VALUE / 2;

	// ---- 戰鬥紀錄(fight_summary) ----
	private long startTick = -1;
	private float hpStart;
	private int swings;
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
	private final Set<String> targets = new LinkedHashSet<>();

	public Combat(Agent agent, ActionLog.Source source, String logPrefix, Mover mover, boolean hunting) {
		this.agent = agent;
		this.source = source;
		this.logPrefix = logPrefix;
		this.mover = mover;
		this.hunting = hunting;
		this.archery = new CombatArchery(agent, source, logPrefix, this);
		this.evasion = new CombatEvasion(agent, source, logPrefix, this);
	}

	// ---- 對外靜態轉發(保留既有簽章) ----

	public static Threat pickThreat(Minecraft mc, Agent a, Predicate<Entity> ignore) {
		return CombatSensing.pickThreat(mc, a, ignore);
	}

	public static CombatPolicy.Fighter assess(LocalPlayer p) {
		return CombatSensing.assess(p, Survival.BASE_STOP_HP);
	}

	public static CombatPolicy.Fighter assess(LocalPlayer p, double stopHp) {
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

	static boolean inMobReach(Entity mob, Entity me, double margin) {
		return CombatSensing.inMobReach(mob, me, margin);
	}

	static boolean shouldResetOutmatchedOnRetarget(boolean targetDied, String escapeTactic) {
		return targetDied || "leave_deep_water".equals(escapeTactic);
	}

	static boolean crossbowAimChanged(float yaw, float refYaw, float pitch, float refPitch) {
		return CombatArchery.crossbowAimChanged(yaw, refYaw, pitch, refPitch);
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

	// ---- 狀態 ----

	public LivingEntity target() {
		return target;
	}

	/** 目前的目標是會在自己下一刀前後打到自己的近戰怪(站位算的)：這時不換去打遠處的怪，免得轉身被牠從背後打(S9.1b)。 */
	public boolean holdingFront() {
		LocalPlayer p = Minecraft.getInstance().player;
		Footwork.Plan plan = evasion.plan();
		return p != null && plan.front() != null && plan.front() == target
			&& !incoming.meleeClearFor(CombatSensing.cooldownTicks(p) + 2 * Footwork.MARGIN);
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
		if (evasion.outmatched() || target == null || (rangedObjective == null && targetKind(mc, archery.readyToShoot(mc.player)) != ThreatKind.RANGED)) {
			return false;
		}
		ThreatKind kind = Sense.now(mc).sighting(candidate).kind();
		return kind == ThreatKind.MELEE || kind == ThreatKind.NEUTRAL;
	}

	public boolean resumeRangedPursuit(Minecraft mc) {
		if (evasion.outmatched() || rangedObjective == null) return false;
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
			evasion.resetOnTargetChange(died);
			archery.cancelDraw(Minecraft.getInstance(), "target_changed");
		} else {
			evasion.resetForNewTarget();
		}
		target = e;
		submergedMisses = 0;
		submergedHealth = e.getHealth();
		targets.add(id(e));
		closest = e.distanceTo(Minecraft.getInstance().player);
		noCloserTicks = 0;
		swingWaitTicks = 0;
		lostSightTicks = 0;
		backoff = 0;
		jumpedForCrit = false;
		sprintWindup = false;
		archery.resetForTarget();
		agent.danger.setIgnoredEntity(evasion.outmatched() ? -1 : e.getId());
	}

	/** 打不贏，正在(或剛)拉開距離。 */
	public boolean outmatched() {
		return evasion.outmatched();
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

	ThreatKind targetKind(Minecraft mc, boolean bow) {
		return Sense.now(mc).sighting(target).kind(bow);
	}

	/** 自衛反射什麼時候可以收手。 */
	public boolean finished(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (gone(mc)) return true;
		double d = target.distanceTo(p);
		boolean canShoot = archery.readyToShoot(p);
		ThreatKind k = targetKind(mc, canShoot);
		// 沒弓躲地獄幽靈：離開牠的射程，或 3 秒看不到牠就收手
		if (k == ThreatKind.AVOID && target instanceof Ghast) return d > Threats.attackRange(target) + 2 || lostSightTicks > 60;
		if (k == ThreatKind.AVOID) return d > 24;
		// 脫身要甩掉整群：最近的威脅超過 18 格，或超過 12 格而且 3 秒都沒有一隻看得到自己。
		if (evasion.outmatched()) {
			double nearest = CombatSensing.nearestThreat(mc, agent, target, 24);
			int unseen = evasion.unseenTicks();
			if (hardDifficulty(p)) return (nearest > 20 && unseen >= 20) || (nearest > CombatEvasion.ESCAPE_COVER_MIN_DIST && unseen > 60);
			return nearest > TRIGGER_RANGE + 2 || (nearest > CombatEvasion.ESCAPE_COVER_MIN_DIST && unseen > 60);
		}
		int sightLimit = evasion.ambushing() ? CombatPolicy.AMBUSH_LOST_SIGHT_TICKS : 60;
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

	/** 每 tick：先記帳，再照 {@link Tactics} 的優先序由上往下問，第一個可以的動作去做；做了沒有結果就接著問。 */
	public Outcome tick(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (gone(mc)) return Outcome.GONE;
		agent.hands.keepUsing(mc);
		// 舉著盾擋快爆的苦力怕：放下再舉要重新預熱 5 tick，擋完才讓撤退接手
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND && nearestSwellingCreeper(mc) != null) {
			agent.busy.claim(Occupancy.BLAST_BLOCK, Occupancy.Grip.FIRM, agent.tick() + 1);
		}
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
		Now now = new Now(mc);
		lostSightTicks = now.los ? 0 : lostSightTicks + 1;
		agent.danger.setIgnoredEntity(evasion.outmatched() ? -1 : target.getId());
		archery.beginTick();
		blockingSwing = false;
		pursuerReachIn = Integer.MAX_VALUE;
		evasion.carryWaterKeys();
		Tactics.Move move = null;
		while ((move = Tactics.next(now, move)) != null) {
			Outcome done = now.perform(move);
			if (done != null) return done;
		}
		return blocked != null ? Outcome.BLOCKED : Outcome.CONTINUE;
	}

	/**
	 * 這個 tick 的局面：{@link #can} 回答每個動作現在可不可以，{@link #perform} 去做。
	 * {@link Tactics#next} 只會照優先序由上往下各問一次，所以要到某個動作才需要的觀察(擋不擋、站位、最先到的怪)
	 * 就寫在問那個動作的地方，前面的動作成立時不會白算。
	 */
	private final class Now implements Tactics.Facts {
		private final Minecraft mc;
		private final LocalPlayer p;
		private final double d;
		private final boolean los;
		private final boolean hostile;
		private final boolean bow;
		private final ThreatKind k;
		private Creeper swelling;
		private boolean deepTarget;
		private Footwork.Plan plan = Footwork.Plan.NONE;
		private LivingEntity front;
		private int meleeIn = Incoming.NEVER;
		private int rangedIn = Incoming.NEVER;
		private boolean rangedPursuit;
		private ShieldGuard.FacingChoice facing;
		private BlockPos cover;

		Now(Minecraft mc) {
			this.mc = mc;
			this.p = mc.player;
			this.d = target.distanceTo(p);
			this.los = p.hasLineOfSight(target);
			this.hostile = target instanceof Enemy;
			this.bow = hostile && Bow.canShoot(target) && archery.readyToShoot(p);
			this.k = targetKind(mc, bow);
		}

		@Override
		public boolean can(Tactics.Move move) {
			return switch (move) {
				case AVOID_BLAST -> {
					swelling = nearestSwellingCreeper(mc);
					yield swelling != null;
				}
				// 腳下或腳邊有火(R79)：非投射物迫近時直接打滅，迫近中若站火裡則持盾滑出火格
				case HANDLE_HAZARD -> {
					watchIncoming();
					yield true;
				}
				// 血到停手線：跑得掉時撤退反射會接手，還在這裡就是跑不掉，原地邊打邊找空檔吃(ARCHITECTURE §2、§5.2，R45)
				// 混戰時先看全部威脅，不只看目標(S9.1b)：打得回去的投射物 → 盾擋不住的攻擊 → 盾擋得住的攻擊 → 目標的打法
				case EAT, DEFLECT, DODGE_UNBLOCKABLE -> true;
				case LEAVE_SUBMERGED -> {
					if (!WaterFloat.needsSurfaceFloat(mc)) evasion.releaseWaterKeys();
					deepTarget = targetInDeepWater();
					yield deepTarget && !evasion.outmatched() && !(bow && los && !p.isInWater() && worthShooting(mc) && archery.clearShot(p));
				}
				case DODGE_SHOT -> {
					planFootwork();
					yield shouldDodgeInsteadOfShield(guardActive, guard.dodgeable(), evasion.outmatched(), plan.shotClear(), plan.step() != null,
						guard.threatNow(), plan.cornered(), holdingShield(p), !strikeGap(), agent.tick() - shieldRaisedAt, SHIELD_MIN_HOLD)
						&& !(canStrikeNow(mc, los) && strikeGap());
				}
				case SHIELD_BOTH -> {
					if (guardActive && evasion.outmatched()) guardActive = ShieldGuard.canSafelyStop(mc, guard.faceAt());
					front = plan.front();
					meleeIn = incoming.nextMelee();
					rangedIn = incoming.nextRanged();
					facing = facingBothWays();
					yield facing != null;
				}
				// 近戰交手優先集火收頭，僅在原目標已拉遠或新貼近怪明顯更容易擊殺時轉火(避免輪流揮劍 0 擊殺)。
				case SWITCH_FRONT -> {
					rangedPursuit = rangedObjective != null || k == ThreatKind.RANGED;
					yield !hunting && !evasion.outmatched() && !rangedPursuit && front != null && front != target
						&& agent.tick() - lastFrontTick >= FRONT_COOLDOWN
						&& Targeting.shouldSwitchMeleeFront(d, los, target.getHealth(), front.getHealth(), Inv.bestWeapon(p, s -> true).damage(),
							meleeIn, CombatSensing.cooldownTicks(p) + Footwork.MARGIN);
				}
				// 高處烈焰使者在正上方陡峭區內：舉盾容易從頭頂後半側穿透，先找掩體或水平退離正下方(R77)
				case LEAVE_STEEP_FIRE -> guardActive && !evasion.outmatched() && guard.steepOverhead();
				// 要擋的攻擊從相差太大的方向同時來，盾只擋得住一邊：來得及就躲到能擋住牠們的位置，來不及就照常舉盾
				case TAKE_COVER -> {
					cover = guardActive && !evasion.outmatched() && guard.spread() ? evasion.coverInTime(mc, guard.sources(), rangedIn) : null;
					yield cover != null;
				}
				case SHIELD -> guardActive && !(canStrikeNow(mc, los) && strikeGap());
				case HANDLE_PURSUER -> !hunting && !evasion.outmatched() && rangedPursuit;
				case TURN_AND_FIGHT -> {
					trackApproach();
					yield evasion.outmatched() && !hunting && !"leave_deep_water".equals(evasion.escapeTactic()) && cannotOutrun(mc);
				}
				case DISENGAGE -> evasion.outmatched();
				case SHOOT_SUBMERGED -> deepTarget;
				case ENGAGE -> true;
			};
		}

		/** 做這個動作。回傳 null 是做了但這個 tick 還沒有結果(沒事可做，或只是改了狀態)，接著問後面的動作。 */
		Outcome perform(Tactics.Move move) {
			return switch (move) {
				case AVOID_BLAST -> {
					evasion.avoidExplosion(mc, swelling);
					yield Outcome.CONTINUE;
				}
				case HANDLE_HAZARD -> evasion.handleCombatFire(mc, guardActive) ? Outcome.CONTINUE : null;
				case EAT -> evasion.eatInGap(mc) ? Outcome.CONTINUE : null;
				case DEFLECT -> {
					String deflected = Deflect.tryHit(agent.hands, mc);
					if (deflected == null) yield null;
					archery.cancelDraw(mc, "deflect");
					halt();
					tactic("deflect_" + deflected);
					yield Outcome.CONTINUE;
				}
				case DODGE_UNBLOCKABLE -> evasion.dodgeUnblockable(mc) ? Outcome.CONTINUE : null;
				case LEAVE_SUBMERGED -> {
					archery.cancelDraw(mc, "deep_water");
					if (hunting) yield Outcome.SUBMERGED_TARGET;
					evasion.startEscape("leave_deep_water");
					yield null;
				}
				case DODGE_SHOT -> {
					if (CombatArchery.drawingBow(p) && p.getTicksUsingItem() >= 15 && los && d > 3.5 && worthShooting(mc)) {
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
					jumpedForCrit = false;
					sprintWindup = false;
					Moves.lookAt(p, p.getEyePosition().add(facing.dir().scale(4)));
					raiseShield(mc);
					tactic(facing.coversAll() ? "shield_both_sides" : "shield_priority");
					yield Outcome.CONTINUE;
				}
				case SWITCH_FRONT -> {
					retargetFront(front);
					yield Outcome.CONTINUE;
				}
				case LEAVE_STEEP_FIRE -> {
					List<Blaze> overhead = CombatSensing.overheadBlazes(mc, agent, target);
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
					if (!evasion.outmatched() && CombatArchery.drawingBow(p) && p.getTicksUsingItem() >= 15 && d > 3.5 && los
						&& incoming.rangedClearFor(Busy.SHOT_THEN_GUARD) && worthShooting(mc)) {
						archery.releaseArrow(mc, "bow_before_guard");
					}
					holdGuard(mc);
					yield Outcome.CONTINUE;
				}
				case HANDLE_PURSUER -> handlePursuitPressure(mc, bow, los) ? Outcome.CONTINUE : null;
				// 脫身途中被跑不掉的快怪追近：不再背對牠逃，改回正面應戰(ARCHITECTURE §5.2)。
				case TURN_AND_FIGHT -> {
					evasion.clearOutmatched();
					LivingEntity chaser = SurvivalScan.cannotOutrunChaser(mc);
					if (chaser == null || chaser == target || !p.hasLineOfSight(chaser)) yield null;
					retargetFront(chaser);
					yield Outcome.CONTINUE;
				}
				case DISENGAGE -> {
					if (hunting && hardDifficulty(p) && finished(mc)) yield Outcome.OUTMATCHED;
					evasion.escape(mc);
					if (!archery.isShooting()) archery.cancelDraw(mc, "disengaging");
					yield blocked != null ? Outcome.BLOCKED : Outcome.CONTINUE;
				}
				case SHOOT_SUBMERGED -> shootSubmerged();
				case ENGAGE -> engageByKind();
			};
		}

		/** 這個 tick 要不要擋(驚慌逃跑時不擋)，以及接下來何時會挨打。 */
		private void watchIncoming() {
			boolean panic = k == ThreatKind.AVOID || (evasion.outmatched() && CombatSensing.nearestMelee(mc, agent, target) <= 4);
			guardActive = !panic && guard.update(mc, agent.tick());
			incoming = CombatSensing.incoming(mc, agent, target, guard);
		}

		private boolean targetInDeepWater() {
			BlockPos targetPos = target.blockPosition();
			Level targetLevel = target.level();
			boolean waterBelow = targetLevel.getFluidState(targetPos.below()).is(FluidTags.WATER);
			boolean waterAbove = targetLevel.getFluidState(targetPos.above()).is(FluidTags.WATER);
			boolean targetSurfaceOpen = target.isInWater() && WaterFloat.hasOpenSurfaceAbove(targetLevel, targetPos);
			return CombatPolicy.isBlockedDeepWaterTarget(k == ThreatKind.AVOID, target.isInWater(),
				waterBelow, waterAbove, p.isEyeInFluid(FluidTags.WATER), los && inReach(mc), hunting, hostile, targetSurfaceOpen);
		}

		/** 站位：被擊退或跳劈時人在空中也照算(誰會先打到自己)，只是 footwork() 不按方向鍵。 */
		private void planFootwork() {
			// 遠程怪也往前補位：閃箭時挑斜前方，邊閃邊靠近(S9.1b)
			boolean closeIn = los && !Threats.flying(target) && !evasion.outmatched()
				&& (k == ThreatKind.MELEE || k == ThreatKind.NEUTRAL || k == ThreatKind.RANGED);
			evasion.computePlan(mc, target, closeIn);
			plan = evasion.plan();
			if (evasion.outmatched() && CombatSensing.nearestMelee(mc, agent, target) <= 4) guardActive = false;
		}

		/**
		 * 有算得出時間的遠程攻擊，而且最先到的近戰怪會在它之前或前後到：兩邊一起算朝向。
		 * 擋得住全部、或已經迫近就回傳那個朝向；尚不迫近且擋不住全部時回傳 null，這個 tick 也不舉盾，交給掩體或站位把怪收進前方。
		 */
		private ShieldGuard.FacingChoice facingBothWays() {
			if (!guardActive || front == null || rangedIn == Incoming.NEVER || meleeIn > rangedIn + Footwork.MARGIN) return null;
			List<ShieldGuard.GuardThreat> combined = new ArrayList<>(guard.threats());
			Vec3 toFront = front.position().subtract(p.position()).multiply(1, 0, 1);
			if (toFront.lengthSqr() > 1e-4) {
				int frontSeverity = front.isOnFire() && meleeIn <= Busy.STRIKE_THEN_GUARD_VS_SWING
					? ShieldGuard.SEVERITY_HAZARD_PROJECTILE : ShieldGuard.SEVERITY_MELEE;
				combined.add(ShieldGuard.GuardThreat.of(toFront.normalize(), meleeIn, frontSeverity));
			}
			ShieldGuard.FacingChoice choice = ShieldGuard.chooseFacing(combined);
			boolean strikeNow = canStrikeNow(mc, los) && strikeGap();
			if (choice != null && !strikeNow) {
				boolean urgent = !strikeGap() || meleeIn <= Footwork.MARGIN;
				if (choice.coversAll() || urgent) return choice;
			}
			if (strikeGap()) guardActive = false;
			return null;
		}

		/** 走不近的判斷(R2)：擋箭的 tick 不算；砍中時在 strike() 重算。 */
		private void trackApproach() {
			if (d < closest - 0.5) {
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
			if (submergedMisses < SUBMERGED_MISS_LIMIT && archery.shoot(mc, "bow_from_shore", 5)) {
				submergedMisses += archery.shots() - before;
				return Outcome.CONTINUE;
			}
			archery.cancelDraw(mc, "deep_water");
			if (hunting) return Outcome.SUBMERGED_TARGET;
			evasion.startEscape("leave_deep_water");
			evasion.escape(mc);
			return Outcome.CONTINUE;
		}

		private Outcome engageByKind() {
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
					if (hunting && hardDifficulty(p)) evasion.startEscape("flee_" + id(target));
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
			if (!archery.isShooting() && archery.hasBowDraw(p)) archery.cancelDraw(mc, archery.drawStopReason(p, k, d, los));
			return blocked != null ? Outcome.BLOCKED : Outcome.CONTINUE;
		}
	}

	/** 舉盾擋：停下 Baritone(走路會轉視角，R1)、對準射手或箭的來向、舉盾。 */
	private void holdGuard(Minecraft mc) {
		halt();
		evasion.releaseMoveKeys();
		jumpedForCrit = false;
		sprintWindup = false;
		if (guard.faceAt() != null) Moves.lookAt(mc.player, guard.faceAt());
		raiseShield(mc);
		String src = guard.source();
		tactic(src.startsWith("arrow") || src.startsWith("trident") || src.endsWith("_drawing") ? "shield_vs_bow" : "shield_block");
	}

	/** 開打時自動備戰(S9.1b)：穿上背包裡的護甲、把盾牌換到副手。 */
	private boolean prepare(Minecraft mc) {
		String done = agent.hands.equipForCombat(mc);
		if (done.isEmpty()) return false;
		agent.log.log(source, logPrefix + "_equip", done);
		return true;
	}

	/** 記下挨打次數和盾擋次數(盾牌耐久少了 = 擋下一次)。 */
	private void trackDamage(LocalPlayer p) {
		if (p.hurtTime > lastHurtTime) {
			hitsTaken++;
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
			if (archery.hasBowDraw(mc.player)) archery.cancelDraw(mc, "suspended");
			else lowerShield(mc);
		}
		evasion.releaseMoveKeys();
		agent.hands.letGo(mc);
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

	public void release(Minecraft mc, String how) {
		agent.danger.setIgnoredEntity(-1);
		sprintWindup = false;
		jumpedForCrit = false;
		if (mc.player != null && mc.gameMode != null) {
			if (archery.hasBowDraw(mc.player)) archery.cancelDraw(mc, targetDied() ? "target_died" : how);
			else lowerShield(mc);
			summarize(mc, how);
		}
		evasion.releaseMoveKeys();
		agent.hands.letGo(mc);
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
		else if (evasion.outmatched()) result = "disengaged";
		else result = how;
		int shots = archery.shots();
		int arrowHits = archery.arrowHits();
		int arrowsEmbedded = archery.arrowsEmbedded();
		int arrowsUnconfirmed = archery.arrowsUnconfirmed();
		agent.log.log(source, "fight_summary", "targets=" + String.join(",", targets) + " secs=" + fmt((agent.tick() - startTick) / 20.0)
			+ " tactics=" + summary() + " swings=" + swings + " crits=" + crits + " shots=" + shots
			+ " kills=" + (kills + (killed ? 1 : 0)) + " hp=" + Math.round(hpStart) + "->" + Math.round(p.getHealth())
			+ " hits_taken=" + hitsTaken + " shield_blocks=" + shieldBlocks + " fight=" + startTick
			+ " arrow_hits=" + arrowHits + " arrow_embedded=" + arrowsEmbedded + " arrow_unconfirmed=" + arrowsUnconfirmed
			+ " arrow_pending=" + (shots - arrowHits - arrowsEmbedded - arrowsUnconfirmed) + " draw_cancelled=" + archery.drawCancels()
			+ " result=" + result);
		startTick = -1;
	}

	// ---- 戰術 ----

	private void melee(Minecraft mc, double d, boolean los) {
		if (archery.kiteReposition(mc)) return;
		CombatPolicy.Fighter me = assessSelf(mc.player);
		List<CombatPolicy.MeleeThreat> others = CombatSensing.meleeThreatsNear(mc, agent, target);
		List<LivingEntity> shooters = CombatSensing.archersSeeingMe(mc, agent, target);
		int targetArmor = Inv.wornArmor(target);
		double targetToughness = Inv.armorToughness(target);
		if (los && target instanceof Enemy && Bow.canShoot(target)
			&& CombatPolicy.preferBowAgainstMelee(d, BOW_START_MIN_DIST, CombatArchery.keepDrawing(mc.player, d, CombatPolicy.BOW_CONTINUE_MIN_DIST))
			&& CombatPolicy.worthShooting(me, target.getHealth(), others, CombatSensing.rangedPressure(mc, target, shooters, me, false, false),
				targetArmor, targetToughness)
			&& archery.shoot(mc, "bow_first", 4.5)) return;
		List<CombatPolicy.MeleeThreat> melee = others;
		// 狩獵牛羊不算牠的傷害；被惹毛會還手的(鐵傀儡)要算
		if (target instanceof Enemy || !hunting || Threats.angry(target)) {
			melee = new ArrayList<>(others);
			melee.add(CombatPolicy.meleeThreatOf(id(target), SurvivalScan.meleeHit(target, id(target))));
		}
		double exposed = CombatSensing.rangedPressure(mc, target, shooters, me, me.shield(), !melee.isEmpty());
		// 主動狩獵(hunting)滿血時照常開打；血量已降到回血線以下又打不贏時及時脫身，避免硬追高傷地獄怪陣亡
		if ((!hunting || me.hard() || me.hp() < Survival.recoverHp(me.stopHp())) && !cannotOutrun(mc)
			&& !CombatPolicy.worthFighting(me, target.getHealth(), d, melee, exposed, false, targetArmor, targetToughness)) {
			logOdds(me, CombatPolicy.expectedLoss(me, target.getHealth(), d, melee, exposed, false, targetArmor, targetToughness), melee.size(), exposed);
			evasion.startEscape("disengage_outmatched");
			evasion.escape(mc);
			return;
		}
		boolean inOpenWater = WaterFloat.needsSurfaceFloat(mc);
		boolean directWaterChase = CombatPolicy.shouldDirectWaterChase(inOpenWater, los,
			WaterFloat.isOnWaterSurface(mc.level, target));
		if (directWaterChase || (inOpenWater && inReach(mc) && los)) {
			halt();
			evasion.holdWaterKeys(directWaterChase && !inReach(mc));
			if (strike(mc)) {
				tactic("melee");
				return;
			}
			if (blocked != null) {
				evasion.releaseWaterKeys();
				return;
			}
			if (CombatPolicy.shouldWaitInReach(inReach(mc), los)) {
				Moves.lookAt(mc.player, target.getBoundingBox().getCenter());
				evasion.holdWaterKeys(false);
				if (target instanceof Enemy && !Threats.bodySlams(target) && d < 4 && !jumpedForCrit) raiseShield(mc);
				tactic("melee");
				return;
			}
			if (d >= 4) lowerShield(mc);
			Moves.lookAt(mc.player, target.getBoundingBox().getCenter());
			evasion.holdWaterKeys(true);
			tactic("melee");
			return;
		}
		evasion.releaseWaterKeys();
		if (strike(mc)) {
			tactic("melee");
			return;
		}
		if (blocked != null || blockingSwing) return;
		if (spaceOut(mc)) return;
		if (evasion.plan() == Footwork.Plan.NONE || d > FOOTWORK_RANGE || !los) {
			if (jumpedForCrit && !mc.player.onGround()) return;
			if (d >= 4) lowerShield(mc);
			tactic("melee");
			approach(mc);
			return;
		}
		evasion.footwork(mc);
	}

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

	private boolean shieldBlockableMeleeTarget(Minecraft mc) {
		if (!hasShield(mc) || !(target instanceof Mob) || Threats.flying(target)
			|| Threats.bodySlams(target) || (target instanceof Ravager r && r.getStunnedTick() > 0)) return false;
		ThreatKind k = targetKind(mc, false);
		return k == ThreatKind.MELEE || k == ThreatKind.NEUTRAL;
	}

	private int swingWindow(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (!shieldBlockableMeleeTarget(mc)) return -1;
		if (!inMobReach(target, p, 0.5)) {
			swingWaitTicks = 0;
			return -1;
		}
		int ready = agent.swingWatch.readyIn(target, agent.tick());
		if (ready >= 0) {
			swingWaitTicks = 0;
			return ready;
		}
		return ++swingWaitTicks > SWING_GIVE_UP ? -1 : 0;
	}

	/** 目標最快幾 tick 打得到自己；牠不是盾擋得住的近戰怪是 -1。 */
	private int targetArriveTicks(Minecraft mc) {
		return shieldBlockableMeleeTarget(mc) ? incoming.from(target.getId()) : -1;
	}

	/** 放下盾砍一下(或吃一口、滅個火)再舉回來的這段時間內，沒有遠程攻擊會到。 */
	boolean strikeGap() {
		return incoming.rangedClearFor(Busy.STRIKE_THEN_GUARD);
	}

	Incoming incoming() {
		return incoming;
	}

	private boolean handlePursuitPressure(Minecraft mc, boolean bow, boolean los) {
		LocalPlayer p = mc.player;
		LivingEntity ranged = rangedObjective != null ? rangedObjective : target;
		double travelSpeed = Footwork.travelSpeed(p);
		double neededDistance = bow && los ? 0 : Math.max(0,
			Math.sqrt(ranged.getBoundingBox().distanceToSqr(p.getEyePosition())) - p.entityInteractionRange());
		int window = Targeting.pursuitWindow(CombatSensing.cooldownTicks(p), (int) Math.ceil(neededDistance / travelSpeed), Footwork.MARGIN);
		Footwork.Foe nearest = null;
		int reachIn = Integer.MAX_VALUE;
		for (Entity e : CombatSensing.threats(mc, target, 6)) {
			if (!(e instanceof LivingEntity mob) || e == ranged || e instanceof Creeper || !handlesPursuer(mc, mob)
				|| !p.hasLineOfSight(e) || Math.abs(e.getY() - p.getY()) > 3) continue;
			boolean flying = Threats.flying(e);
			if (!CombatPolicy.isActiveMeleeThreat(e instanceof Vex, e instanceof Vex vex && vex.isCharging(), inMobReach(e, p, 0.5))) continue;
			int arrival = incoming.from(mob.getId());
			if (arrival == Incoming.NEVER) continue;
			double speed = flying ? Footwork.flyingPursuitSpeed(mob) : Footwork.speedOf(mob);
			var foe = new Footwork.Foe(mob, true, speed, agent.swingWatch.readyIn(mob, agent.tick()));
			if (arrival < reachIn || (arrival == reachIn && nearest != null && speed > nearest.speed())) {
				nearest = foe;
				reachIn = arrival;
			}
		}
		pursuerReachIn = reachIn;
		if (rangedObjective != null) {
			int resumeWindow = Math.max(window, Busy.STRIKE_THEN_GUARD_VS_SWING + Busy.CRIT_AIR);
			if (agent.tick() - lastFrontTick < FRONT_COOLDOWN || reachIn < resumeWindow) return false;
			return resumeRangedPursuit(mc);
		}
		boolean canStrikeTarget = canStrikeNow(mc, los);
		boolean checkNow = nearest != null && Targeting.shouldCheckPursuer(reachIn, Footwork.MARGIN, Busy.STRIKE_THEN_GUARD_VS_SWING,
			canStrikeTarget, nearest.e().isOnFire());
		if (nearest == null || (reachIn >= window && !checkNow)) {
			pursuer = null;
			return false;
		}
		LivingEntity approaching = nearest.e();
		if (pursuer != approaching) {
			pursuer = approaching;
			pressureSince = agent.tick();
		}
		int safeStepIn = reachIn;
		Footwork.Plan plan = evasion.plan();
		if (plan.step() != null) {
			Vec3 next = p.position().add(plan.step().scale(travelSpeed * Footwork.STEP_TICKS));
			safeStepIn = Footwork.arriveTicks(nearest, next, p);
		}
		if (reachIn < window && Targeting.shouldFightPursuer(reachIn, safeStepIn, window, (int) (agent.tick() - pressureSince),
			nearest.speed(), travelSpeed, Footwork.MARGIN, !Threats.flying(approaching))) {
			rangedObjective = ranged;
			retargetFront(approaching);
			BlockPos cover = evasion.coverInTime(mc, List.of(ranged), reachIn);
			if (cover != null) goTo(Goals.at(cover), cover);
			return true;
		}
		if (!checkNow) return false;
		return checkPursuer(mc, approaching, reachIn);
	}

	private boolean checkPursuer(Minecraft mc, LivingEntity approaching, int reachIn) {
		LocalPlayer p = mc.player;
		if (p.isWithinEntityInteractionRange(approaching, 0) && p.getAttackStrengthScale(0) >= 0.9f) {
			archery.cancelDraw(mc, "melee_pressure");
			selectMeleeWeapon(mc, approaching);
			if (p.getAttackStrengthScale(0) >= 0.9f && agent.guard.canAttack(approaching).allowed()) {
				halt();
				Moves.lookAt(p, approaching.getBoundingBox().getCenter());
				attackTarget(mc, approaching, false);
				tactic("check_pursuer");
				return true;
			}
		}
		if (!hasShield(mc) || Threats.bodySlams(approaching)
			|| (reachIn >= Busy.STRIKE_THEN_GUARD_VS_SWING && !inMobReach(approaching, p, 0.5))
			|| (!approaching.isOnFire() && guardActive && !ShieldGuard.canSafelyStop(mc, approaching.position()))) {
			return false;
		}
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

	private void creeper(Minecraft mc, Creeper c, double d, boolean los, boolean bow) {
		if (c.getSwellDir() > 0) {
			evasion.avoidExplosion(mc, c);
			return;
		}
		if (backoff > 0) {
			sprintWindup = false;
			evasion.releaseMoveKeys();
			backoff--;
			flee(c, 5);
			return;
		}
		if (bow && los && (d >= 5 || CombatArchery.keepDrawing(mc.player, d, 3.5)) && worthShooting(mc) && archery.shoot(mc, "bow_creeper", 4.5)) {
			sprintWindup = false;
			evasion.releaseMoveKeys();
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
				agent.body.press(Body.Key.FORWARD);
				mc.player.setSprinting(true);
				sprintWindup = true;
				return;
			}
		}
		sprintWindup = false;
		if (strike(mc)) {
			evasion.releaseMoveKeys();
			tactic("hit_and_back");
			backoff = 12;
			return;
		}
		evasion.releaseMoveKeys();
		if (blocked != null || CombatPolicy.shouldWaitInReach(inReach(mc), los)) return;
		approach(mc);
	}

	private void ranged(Minecraft mc, double d, boolean los) {
		CombatPolicy.Fighter me = assessSelf(mc.player);
		List<LivingEntity> archers = CombatSensing.archersSeeingMe(mc, agent, target);
		List<CombatPolicy.MeleeThreat> melee = CombatSensing.meleeThreatsNear(mc, agent, target);
		double exposed = CombatSensing.rangedPressure(mc, target, archers, me, me.shield(), !melee.isEmpty());
		double shooters = CombatSensing.rangedPressure(mc, target, archers, me, false, false);
		boolean canShoot = me.bow() && los && archery.clearShot(mc.player);
		boolean stalled = StuckPolicy.isStalled(StuckPolicy.Category.COMBAT, noCloserTicks);
		int targetArmor = Inv.wornArmor(target);
		double targetToughness = Inv.armorToughness(target);
		CombatPolicy.RangedStance st = CombatPolicy.rangedStance(me, d, canShoot, stalled, target.getHealth(),
			melee, exposed, shooters, targetArmor, targetToughness);
		boolean overheadBlaze = target instanceof Blaze && CombatPolicy.isBlazeOverhead(target.getY() - mc.player.getY());
		if (canShoot && (overheadBlaze || CombatArchery.keepDrawing(mc.player, d, 5))
			&& CombatPolicy.worthShooting(me, target.getHealth(), melee, shooters, targetArmor, targetToughness)) st = CombatPolicy.RangedStance.SHOOT;
		if (hunting && !me.hard() && st == CombatPolicy.RangedStance.COVER) {
			st = me.shield() ? CombatPolicy.RangedStance.GUARD_ADVANCE : CombatPolicy.RangedStance.CHARGE;
		}
		boolean summoning = target instanceof Evoker ev && los && me.hp() >= Survival.recoverHp(me.stopHp())
			&& CombatSensing.evokerSpell(ev) == SUMMON_VEX
			&& st != CombatPolicy.RangedStance.SHOOT && st != CombatPolicy.RangedStance.COVER;
		if (summoning) st = CombatPolicy.RangedStance.CHARGE;
		if (st != CombatPolicy.RangedStance.AMBUSH) evasion.clearAmbushing();
		if (st == CombatPolicy.RangedStance.SHOOT) {
			if (archery.shoot(mc, "bow_duel", 5)) return;
			st = CombatPolicy.rangedStance(me, d, false, stalled, target.getHealth(), melee, exposed, shooters, targetArmor, targetToughness);
			if (hunting && !me.hard() && st == CombatPolicy.RangedStance.COVER) st = CombatPolicy.RangedStance.CHARGE;
		}
		if (st == CombatPolicy.RangedStance.AMBUSH) {
			evasion.ambush(mc);
			return;
		}
		if (st == CombatPolicy.RangedStance.COVER) {
			if (!hunting && cannotOutrun(mc)) {
				LivingEntity chaser = SurvivalScan.cannotOutrunChaser(mc);
				if (chaser != null && chaser != target && mc.player.hasLineOfSight(chaser)) {
					retargetFront(chaser);
					return;
				}
				st = me.shield() ? CombatPolicy.RangedStance.GUARD_ADVANCE : CombatPolicy.RangedStance.CHARGE;
			} else {
				LivingEntity clearFirst = !hunting && !melee.isEmpty() ? pickWinnableMelee(mc, archers, me, melee) : null;
				if (clearFirst != null) {
					if (clearFirst instanceof Vex) rangedObjective = target;
					retargetFront(clearFirst);
					return;
				}
				if (!evasion.outmatched()) {
					logOdds(me, CombatPolicy.expectedLoss(me, target.getHealth(), d, melee, exposed, true, targetArmor, targetToughness),
						melee.size(), exposed);
				}
				evasion.startEscape("back_off");
				evasion.escape(mc);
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
		if (overheadBlaze) {
			approach(mc);
			return;
		}
		lowerShield(mc);
		if (summoning) tactic("press_during_summon");
		else tactic(st == CombatPolicy.RangedStance.GUARD_ADVANCE ? "shield_advance" : "charge");
		LocalPlayer p = mc.player;
		if (CombatPolicy.shouldDirectSprintPursuit(target instanceof Evoker, los, p.isInWater(), p.isInLava(),
			p.onGround(), target.getY() - p.getY(), d) && evasion.tryDirectSprintToward(mc, target)) {
			return;
		}
		approach(mc);
	}

	private LivingEntity pickWinnableMelee(Minecraft mc, List<LivingEntity> archers, CombatPolicy.Fighter me,
		List<CombatPolicy.MeleeThreat> allMelee) {
		for (LivingEntity candidate : CombatSensing.nearbyActiveMelee(mc, agent, target)) {
			double exposedFacing = CombatSensing.rangedPressure(mc, candidate, archers, me, me.shield(), true);
			if (Targeting.shouldClearMeleeBeforeRanged(me, candidate.getHealth(), candidate.distanceTo(mc.player),
				allMelee, exposedFacing, Inv.wornArmor(candidate), Inv.armorToughness(candidate))) {
				return candidate;
			}
		}
		return null;
	}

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

	private void flyer(Minecraft mc, double d, boolean los, boolean bow) {
		if (bow && los && (d > 4 || CombatArchery.keepDrawing(mc.player, d, 3.5)) && worthShooting(mc) && archery.shoot(mc, "bow", 4)) return;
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

	private void logOdds(CombatPolicy.Fighter me, double loss, int melee, double exposed) {
		if (evasion.outmatched()) return;
		agent.log.log(source, logPrefix + "_odds", id(target) + " expected_loss=" + fmt(loss) + " hp=" + fmt(me.hp()) + " melee=" + melee
			+ " ranged_exposed=" + fmt(exposed) + " armor=" + me.armor() + " weapon=" + fmt(me.weaponDamage()) + " shield=" + me.shield()
			+ " difficulty=" + Minecraft.getInstance().level.getLevelData().getDifficulty().getSerializedName());
	}

	// ---- 動作與協作介面 ----

	private Inv.Weapon selectMeleeWeapon(Minecraft mc, LivingEntity opponent) {
		LocalPlayer p = mc.player;
		if (RuleGuard.protectedNearTarget(p, opponent) != null) {
			if (!agent.hands.holdWeapon(mc, s -> s.is(ItemTags.AXES))) agent.hands.hold(mc, s -> !s.is(ItemTags.SWORDS));
			return Inv.bestWeapon(p, s -> s.is(ItemTags.AXES));
		}
		agent.hands.holdWeapon(mc, s -> true);
		return Inv.bestWeapon(p, s -> true);
	}

	boolean strike(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (!inReach(mc) || !p.hasLineOfSight(target)) {
			jumpedForCrit = false;
			return false;
		}
		halt();
		Moves.lookAt(p, target.getBoundingBox().getCenter());
		Inv.Weapon weapon = selectMeleeWeapon(mc, target);
		float cd = p.getAttackStrengthScale(0);
		boolean crit = false;
		int swingIn = swingWindow(mc);
		boolean inMobReachNow = inMobReach(target, p, 0.5);
		int targetArrive = targetArriveTicks(mc);
		boolean midJump = jumpedForCrit && !p.onGround() && !p.isInLiquid() && !p.onClimbable();
		boolean readyCrit = midJump && CombatPolicy.critReady(false, p.fallDistance, cd);
		double critDamage = CombatPolicy.damageAfterArmor(weapon.damage() * CombatPolicy.CRIT_MULTIPLIER,
			Inv.wornArmor(target), Inv.armorToughness(target));
		boolean needBlock = CombatPolicy.shouldRaiseEarlyMeleeShield(hasShield(mc), inMobReachNow, swingIn,
			targetArrive, CombatSensing.cooldownTicks(p), Busy.STRIKE_THEN_GUARD_VS_SWING, Footwork.MARGIN, !midJump && cd >= 0.9f);
		int blockIn = inMobReachNow ? swingIn : targetArrive;
		if (needBlock && !(midJump && readyCrit && !inMobReachNow)
			&& (!midJump || CombatPolicy.shouldAbortCritToBlock(blockIn, Busy.STRIKE_THEN_GUARD_VS_SWING, readyCrit, target.getHealth(), critDamage))) {
			jumpedForCrit = false;
			raiseShield(mc);
			blockingSwing = true;
			tactic("block_then_hit");
			return false;
		}
		if (midJump) {
			if (!readyCrit) return false;
			crit = true;
		} else {
			jumpedForCrit = false;
			int jumpSafeNow = incoming.nextMelee();
			int otherMeleeIn = pursuerReachIn;
			LivingEntity frontMob = evasion.plan().front();
			if (frontMob != null) {
				Vec3 v = p.getDeltaMovement();
				Vec3 landed = p.position().add(v.x * CombatPolicy.CRIT_AIR_DRIFT, 0, v.z * CombatPolicy.CRIT_AIR_DRIFT);
				var frontFoe = new Footwork.Foe(frontMob, true, Footwork.speedOf(frontMob),
					agent.swingWatch.readyIn(frontMob, agent.tick()));
				jumpSafeNow = Math.min(jumpSafeNow, Footwork.arriveTicks(frontFoe, landed, p));
				if (frontMob != target) otherMeleeIn = Math.min(otherMeleeIn, jumpSafeNow);
			}
			if (!(target instanceof Creeper)
				&& CombatPolicy.canStartJumpCrit(jumpSafeNow, otherMeleeIn, swingIn, Busy.JUMP_CRIT, Busy.STRIKE_THEN_GUARD_VS_SWING, hasShield(mc))
				&& CombatPolicy.shouldJumpForCrit(p.onGround(), p.isInLiquid(), p.onClimbable(),
				CombatSensing.headroom(mc), weapon.interval(), cd, guardActive)) {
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
		if (crit && p.isSprinting()) p.setSprinting(false);
		int swingNow = agent.swingWatch.readyIn(opponent, agent.tick());
		agent.log.log(source, logPrefix + "_attack", id(opponent) + " 距離 " + fmt(opponent.distanceTo(p)) + (crit ? " crit" : "")
			+ (swingNow >= 0 ? " swing_in=" + swingNow : ""));
		agent.attackConfirm.recordAttack(opponent.getId(), agent.tick(), source, agent.log);
		mc.gameMode.attack(p, opponent);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		hits++;
		swings++;
		if (crit) crits++;
		jumpedForCrit = false;
		if (opponent == target) {
			lastHitId = target.getId();
			lastHitTick = agent.tick();
			evasion.clearAmbushing();
			closest = target.distanceTo(p);
			noCloserTicks = 0;
		} else {
			targets.add(id(opponent));
		}
	}

	private CombatPolicy.Fighter assessSelf(LocalPlayer p) {
		CombatPolicy.Fighter me = assess(p, SurvivalScan.stopHp(Minecraft.getInstance()));
		return me.bow() && !archery.readyToShoot(p) ? me.withBow(false) : me;
	}

	private boolean worthShooting(Minecraft mc) {
		CombatPolicy.Fighter me = assessSelf(mc.player);
		return CombatPolicy.worthShooting(me, target.getHealth(), CombatSensing.meleeThreatsNear(mc, agent, target),
			CombatSensing.rangedPressure(mc, target, CombatSensing.archersSeeingMe(mc, agent, target), me, false, false),
			Inv.wornArmor(target), Inv.armorToughness(target));
	}

	boolean cannotOutrun(Minecraft mc) {
		return SurvivalScan.cannotOutrun(mc);
	}

	List<Footwork.Foe> foes(Minecraft mc) {
		return CombatSensing.foes(mc, agent, target);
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
		return startTick;
	}

	long lastHitTick() {
		return lastHitTick;
	}

	boolean jumpedForCrit() {
		return jumpedForCrit;
	}

	void clearWindups() {
		jumpedForCrit = false;
		sprintWindup = false;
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
		lastPathTick = -1000;
	}

	void recordHit(LivingEntity hitTarget) {
		hits++;
		lastHitId = hitTarget.getId();
		lastHitTick = agent.tick();
	}

	void forcePath(Goal goal, BlockPos key, long now) {
		pathKey = key;
		lastPathTick = now;
		mover.path(goal);
	}

	private static boolean holdingShield(LocalPlayer p) {
		return p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND
			&& p.getOffhandItem().has(DataComponents.BLOCKS_ATTACKS);
	}

	boolean hasShield(Minecraft mc) {
		return ShieldGuard.hasShield(mc.player);
	}

	void raiseShield(Minecraft mc) {
		if (!holdingShield(mc.player)) shieldRaisedAt = agent.tick();
		if (archery.hasBowDraw(mc.player)) {
			archery.clearShooting();
			if (ShieldGuard.hasShield(mc.player)) {
				String reason = archery.drawStopReasonField();
				archery.cancelDraw(mc, reason == null ? "shield" : reason);
			}
		}
		ShieldGuard.raise(agent.hands, mc);
	}

	void lowerShield(Minecraft mc) {
		ShieldGuard.lower(agent.hands, mc);
	}

	void relaxShield(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND && agent.tick() - shieldRaisedAt < SHIELD_MIN_HOLD) return;
		lowerShield(mc);
	}

	boolean inReach(Minecraft mc) {
		return mc.player.isWithinEntityInteractionRange(target, 0);
	}

	void approach(Minecraft mc) {
		boolean visible = mc.player.hasLineOfSight(target);
		BlockPos at = target.blockPosition();
		if (target instanceof Blaze && target.getY() > mc.player.getY() + 1.5) {
			double dy = target.getY() - mc.player.getY();
			if (CombatPolicy.isBlazeOverhead(dy)) {
				List<Blaze> overhead = CombatSensing.overheadBlazes(mc, agent, target);
				if (evasion.positionForHighBlaze(mc, overhead, guardActive)) return;
				halt();
				tactic("wait_high_blaze");
				Moves.lookAt(mc.player, target.getBoundingBox().getCenter());
				if (guardActive) raiseShield(mc);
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
			goTo(new Goal.NearColumn(at.getX(), at.getZ(), (int) BLAZE_UNDER), at.atY(0));
			return;
		}
		goTo(Goals.near(at, visible ? 1 : 0), at);
	}

	void flee(Entity from, double distance) {
		BlockPos at = from.blockPosition();
		goTo(Goals.away(distance, at), at);
	}

	/** 同一個目的地 10 tick 內不重新規劃；換目的地也至少隔 5 tick。 */
	void goTo(Goal goal, BlockPos key) {
		long now = agent.tick();
		if (now - lastPathTick < 5 || (key.equals(pathKey) && now - lastPathTick < 10)) return;
		pathKey = key;
		lastPathTick = now;
		evasion.releaseWaterKeys();
		mover.path(goal);
	}

	boolean isApproaching() {
		return pathKey != null;
	}

	void halt() {
		if (pathKey == null) return;
		pathKey = null;
		mover.stop();
	}

	void tactic(String t) {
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
