package blockagent.game.reflex;

import blockagent.game.act.Bite;
import blockagent.core.combat.Tactics;
import blockagent.core.reflex.LavaAvoidPolicy;
import blockagent.core.reflex.ReflexPolicy;
import blockagent.game.nav.Goals;
import blockagent.game.scan.WorldSnapshot;
import blockagent.game.scan.Sighting;
import blockagent.core.combat.CombatPolicy;
import blockagent.core.combat.CombatPolicy.ThreatKind;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.scan.SurvivalScan;
import blockagent.game.combat.Combat;
import blockagent.game.combat.CoverRoute;
import blockagent.game.combat.Deflect;
import blockagent.game.combat.Dodge;
import blockagent.game.combat.ShieldGuard;
import blockagent.game.scan.Threats;
import blockagent.game.act.Moves;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.Item;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 撤退與回血({@code RETREAT})：血到停手線、有威脅而且跑得掉才撤；回到回來線才交回任務，同一個任務撤退第二次或回不了血就取消。
 * 採 {@code RUN}(拉開距離/找掩體/擋箭/躲苦力怕) 與 {@code RECOVER}(進食自然回血) 兩段狀態機。
 */
final class RetreatReflex implements Reflex {
	private enum Phase {RUN, RECOVER}

	private static final int RETREAT_QUIET_TICKS = 20 * 20;
	/** RECOVER 這麼久還回不了血(飢餓度不夠自然回血又沒東西吃)就放棄。 */
	private static final int CANNOT_HEAL_TICKS = 10 * 20;
	/** 撤退 RUN 階段 Baritone 閒置這麼久(0.3 秒，同 {@code LavaAvoidPolicy.IDLE_TICKS})即立即重規劃，避免停在短程掩體後發呆。 */
	private static final int RETREAT_IDLE_REPLAN_TICKS = LavaAvoidPolicy.IDLE_TICKS;
	/** 普通難度撤退進出 RECOVER 的遠程可見距離遲滯：15 格為原版骷髏射程，18 格落在 GoalRunAway(20) 內並留 3 格緩衝。 */
	private static final double RECOVER_ENTER_RANGED_RANGE = 18;
	private static final double RECOVER_LEAVE_RANGED_RANGE = 15;
	private static final double HARD_RECOVER_START_RANGE = 20;
	private static final double HARD_RECOVER_VISIBLE_RANGE = 18;
	private static final double HARD_RECOVER_CLOSE_RANGE = 10;

	private final Agent agent;
	private final CoverRoute coverRoute;
	private final ShieldGuard guard = new ShieldGuard();
	private final Dodge dodge = new Dodge();

	private int plannedAt;
	private Phase phase;
	private int clearTicks;
	private int recoverSince;
	/** 這個任務撤退了幾次(第二次回血後就取消任務)。 */
	private long retreatTask;
	private int retreatCount;
	/** 回不了血之後，這段時間內不再觸發撤退，除非期間又被打。 */
	private long quietFrom = Long.MIN_VALUE;
	private long quietUntil = Long.MIN_VALUE;
	private long lastDodgeLog = Long.MIN_VALUE;
	private final Bite bite;

	RetreatReflex(Agent agent) {
		this.agent = agent;
		this.coverRoute = new CoverRoute(agent.nav);
		this.bite = new Bite(agent.hands);
	}

	@Override
	public void reset() {
		quietUntil = 0;
		quietFrom = 0;
	}

	/** 接手的原因(何時接手見 {@link ThreatResponse})。 */
	String why(Minecraft mc) {
		return "hp=" + Math.round(SurvivalScan.hp(mc.player)) + " stop=" + Combat.fmt(SurvivalScan.stopHp(mc));
	}

	/** 附近有會打過來的東西：12 格內的怪、看得到自己的射手、遠處正在瞄自己的射手。 */
	boolean threatened(Minecraft mc) {
		return !Reflexes.hostiles(mc, 12).isEmpty() || visibleRangedThreats(mc, Combat.TRIGGER_RANGE) > 0 || !longRangeShooters(mc).isEmpty();
	}

	/** 剛因為回不了血放棄撤退，之後還沒再被打：這段時間內不再撤。 */
	boolean gaveUp() {
		return agent.tick() < quietUntil && agent.observation.lastAttackedTick() <= quietFrom;
	}

	@Override
	public void begin(Minecraft mc, long taskId) {
		plannedAt = 0;
		phase = Phase.RUN;
		clearTicks = 0;
		guard.reset();
		if (taskId != 0 && taskId == retreatTask) {
			retreatCount++;
		} else {
			retreatTask = taskId;
			retreatCount = taskId == 0 ? 0 : 1;
		}
		bite.forget();
		coverRoute.clear();
		planRetreat(mc, 0);
	}

	@Override
	public String finished(Minecraft mc, int activeTicks) {
		LocalPlayer p = mc.player;
		boolean hard = Combat.hardDifficulty(p);
		if (hard && phase != Phase.RECOVER) return null;
		// 回到回來線(停手線 + 6，ARCHITECTURE §5.1)才交回任務
		if (SurvivalScan.hp(p) >= SurvivalScan.recoverHp(mc)) return hard && hardRecoveryUnsafe(mc, false) ? null : "recovered";
		// RECOVER 10 秒還回不了血：飢餓度不夠自然回血(< 18)，又沒東西吃
		if (phase == Phase.RECOVER && activeTicks - recoverSince > CANNOT_HEAL_TICKS && !p.isUsingItem()
			&& p.getFoodData().getFoodLevel() < 18 && SurvivalScan.pickFood(mc) == null
			&& (!hard || !hardRecoveryUnsafe(mc, false))) {
			return "cannot_heal";
		}
		return null;
	}

	/** 執行一 tick 撤退邏輯；若判斷跑不掉應交給自衛，回傳結束原因 {@code "cannot_outrun"}，否則回傳 {@code null}。 */
	@Override
	public String act(Minecraft mc, int activeTicks) {
		LocalPlayer p = mc.player;
		agent.hands.keepUsing(mc);
		// 跑到一半才發現跑不掉(終界使者盯上、快的近戰怪追到 8 格內)：不再背對牠跑，交給自衛原地打、邊打邊吃(ARCHITECTURE §5.2、R45)
		if (SurvivalScan.cannotOutrun(mc)) return "cannot_outrun";
		// 保命動作照戰鬥同一張優先序表(Tactics)；撤退會其中四種：避爆、打回投射物、閃箭、舉盾
		Guarding now = new Guarding(mc, activeTicks);
		Tactics.Move move = null;
		while ((move = Tactics.next(now, move)) != null) {
			if (now.perform(move)) return null;
		}
		boolean hard = now.hard;
		boolean unsafe = now.unsafe;
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND) ShieldGuard.lower(agent.hands, mc);
		if (phase == Phase.RUN) {
			if (hard ? CombatPolicy.canRecoverOnHard(clearTicks)
				: CombatPolicy.shouldEnterRetreatRecover(visibleThreats(mc, 16) + longRangeShooters(mc).size(),
					visibleRangedThreats(mc, RECOVER_ENTER_RANGED_RANGE), Reflexes.hostiles(mc, 6).size())) {
				phase = Phase.RECOVER;
				recoverSince = activeTicks;
				agent.nav.stop();
				agent.log.log(ActionLog.Source.reflex, "retreat_recover", "hp=" + Math.round(p.getHealth()) + " food=" + p.getFoodData().getFoodLevel());
				return null;
			}
			boolean close = !Reflexes.hostiles(mc, hard ? 6 : 4).isEmpty();
			boolean idle = !agent.nav.busy() && activeTicks - plannedAt >= RETREAT_IDLE_REPLAN_TICKS;
			if (idle || activeTicks - plannedAt >= (close ? 10 : 40)) planRetreat(mc, activeTicks);
			return null;
		}
		// RECOVER
		if (hard ? unsafe : CombatPolicy.shouldLeaveRetreatRecover(visibleThreats(mc, 12) + longRangeShooters(mc).size(),
			visibleRangedThreats(mc, RECOVER_LEAVE_RANGED_RANGE), Reflexes.hostiles(mc, 4).size())) {
			bite.stop(mc);
			phase = Phase.RUN;
			planRetreat(mc, activeTicks);
			return null;
		}
		if (bite.started()) {
			if (bite.chew(mc)) return null;
			agent.hands.stopUsing(mc);
		}
		Item food = SurvivalScan.pickFood(mc);
		if (food != null) bite.start(mc, food);
		return null;
	}

	/** 撤退途中這個 tick 的保命動作：哪些可以({@link #can})、怎麼做({@link #perform})。 */
	private final class Guarding implements Tactics.Facts {
		private final Minecraft mc;
		private final LocalPlayer p;
		private final int activeTicks;
		private Creeper swelling;
		private boolean hard;
		private boolean unsafe;
		private boolean meleeClose;
		private boolean guarding;

		Guarding(Minecraft mc, int activeTicks) {
			this.mc = mc;
			this.p = mc.player;
			this.activeTicks = activeTicks;
		}

		@Override
		public boolean can(Tactics.Move move) {
			return switch (move) {
				// 撤退途中遇到正在膨脹的苦力怕：比擋箭與一般逃跑更急迫
				case AVOID_BLAST -> {
					swelling = Combat.nearestSwellingCreeper(mc);
					yield swelling != null;
				}
				// 撤退時飛進攻擊距離的火球、風彈、子彈也先打掉(S9.1b)
				case DEFLECT -> true;
				// 箭閃得開就邊跑邊側移閃開，不停下來舉盾(停下來近戰怪會追上、其他射手接著射；S9.1b)
				case DODGE_SHOT -> {
					watch();
					yield guarding && guard.dodgeable();
				}
				case SHIELD -> !meleeClose && guarding && ShieldGuard.canSafelyStop(mc, guard.faceAt());
				default -> false;
			};
		}

		/** 這個 tick 的回血條件(困難)、近處有沒有近戰怪、有沒有要擋的攻擊。 */
		private void watch() {
			hard = Combat.hardDifficulty(p);
			unsafe = hard && hardRecoveryUnsafe(mc, phase == Phase.RUN);
			if (hard) clearTicks = CombatPolicy.hardRecoveryClearTicks(clearTicks, unsafe);
			for (Sighting sighting : Sense.now(mc).threats(hard ? 6 : 4)) meleeClose |= sighting.kind() != ThreatKind.RANGED;
			dodge.release();
			guarding = guard.update(mc, agent.tick());
		}

		/** 做這個動作；回傳 false 是沒做成(沒有打得到的投射物、沒有閃得開的方向)，接著問後面的。 */
		boolean perform(Tactics.Move move) {
			switch (move) {
				case AVOID_BLAST -> avoidBlast();
				case DEFLECT -> {
					String deflected = Deflect.tryHit(agent.hands, mc);
					if (deflected == null) return false;
					agent.nav.stop();
					agent.log.log(ActionLog.Source.reflex, "retreat_deflect", deflected);
				}
				case DODGE_SHOT -> {
					if (!dodge.tryDodge(mc, agent)) return false;
					bite.stop(mc);
					phase = Phase.RUN;
					agent.nav.stop();
					plannedAt = -1000;
					if (agent.tick() - lastDodgeLog >= 20) {
						lastDodgeLog = agent.tick();
						agent.log.log(ActionLog.Source.reflex, "retreat_dodge", guard.source());
					}
				}
				case SHIELD -> {
					bite.stop(mc);
					phase = Phase.RUN;
					agent.nav.stop();
					if (guard.faceAt() != null) Moves.lookAt(p, guard.faceAt());
					ShieldGuard.raise(agent.hands, mc);
					plannedAt = -1000;
				}
				default -> throw new IllegalStateException("retreat cannot " + move);
			}
			return true;
		}

		/** 來得及就遠離牠、來不及就面向牠舉盾擋爆。 */
		private void avoidBlast() {
			bite.stop(mc);
			dodge.release();
			phase = Phase.RUN;
			plannedAt = -1000;
			if (Combat.blocksBlast(p, swelling)) {
				agent.nav.stop();
				Moves.lookAt(p, swelling.getBoundingBox().getCenter());
				ShieldGuard.raise(agent.hands, mc);
			} else {
				ShieldGuard.lower(agent.hands, mc);
				if (!agent.nav.busy() || activeTicks % 5 == 0) {
					agent.nav.go(Goals.away(Math.ceil(Combat.explosionRange(swelling)) + 2, swelling.blockPosition()));
				}
			}
		}
	}

	private void releaseControls(Minecraft mc) {
		bite.stop(mc);
		if (mc.player != null && mc.gameMode != null) ShieldGuard.lower(agent.hands, mc);
		dodge.release();
	}

	@Override
	public Ending end(Minecraft mc, String how) {
		releaseControls(mc);
		ReflexPolicy.RetreatOutcome outcome = ReflexPolicy.retreatOutcome(how, retreatCount);
		String phaseName = phase == null ? "run" : phase.name().toLowerCase(Locale.ROOT);
		StringBuilder suffix = new StringBuilder(" phase=").append(phaseName).append(" retreats=").append(retreatCount);
		if (outcome != ReflexPolicy.RetreatOutcome.RESUME) {
			suffix.append(" outcome=").append(outcome == ReflexPolicy.RetreatOutcome.CANCEL_REPEAT ? "retreated_twice" : "cannot_heal")
				.append(" | hint=").append(outcome == ReflexPolicy.RetreatOutcome.CANCEL_REPEAT
					? "go home, sleep, or wall yourself in before going on"
					: "find food or shelter; hp will not come back on its own");
		}
		if (how.equals("cannot_heal") || how.startsWith("gave_up")) {
			quietFrom = agent.tick();
			quietUntil = agent.tick() + RETREAT_QUIET_TICKS;
		}
		phase = null;
		Ending ending = Ending.resume("retreat_from_hostiles").note(suffix.toString()).fled(true);
		if (outcome == ReflexPolicy.RetreatOutcome.RESUME) return ending;
		return ending.cancel("retreat (" + (outcome == ReflexPolicy.RetreatOutcome.CANCEL_REPEAT
			? "retreated twice during this task; the area is too dangerous"
			: "could not heal (no food and hunger too low to regenerate)") + ")");
	}

	@Override
	public void stop(Minecraft mc) {
		bite.forget();
		phase = null;
		retreatTask = 0;
		retreatCount = 0;
		quietUntil = Long.MIN_VALUE;
	}

	private void planRetreat(Minecraft mc, int activeTicks) {
		LocalPlayer player = mc.player;
		boolean hard = Combat.hardDifficulty(player);
		List<Entity> shooters = longRangeShooters(mc);
		List<Entity> threats = new ArrayList<>(Reflexes.hostiles(mc, hard ? 24 : 16));
		for (Entity shooter : shooters) {
			if (!threats.contains(shooter)) threats.add(shooter);
		}
		if (threats.isEmpty()) return;
		List<BlockPos> from = new ArrayList<>();
		List<Entity> groundPursuers = new ArrayList<>();
		WorldSnapshot snapshot = Sense.now(mc);
		boolean tooCloseForCover = false;
		for (Entity threat : threats) {
			Sighting sighting = snapshot.sighting(threat);
			from.add(threat.blockPosition());
			double distance = player.distanceTo(threat);
			if (sighting.kind(true) == ThreatKind.RANGED) {
				if (distance <= 16 && sighting.visible()) shooters.add(threat);
			} else if (distance <= (hard ? 6 : 4)) {
				if (distance <= 2 || Threats.flying(threat) || !sighting.visible()) tooCloseForCover = true;
				else groundPursuers.add(threat);
			}
		}
		plannedAt = activeTicks;
		BlockPos here = player.blockPosition();
		List<Entity> coverThreats = new ArrayList<>(shooters);
		coverThreats.addAll(groundPursuers);
		BlockPos cover = tooCloseForCover ? null : coverRoute.choose(mc, coverThreats, agent.tick());
		if (cover != null && !here.equals(cover) && coverGainsDistance(player, cover, groundPursuers)) {
			agent.nav.go(Goals.at(cover));
			return;
		}
		double nearest = from.stream().mapToDouble(pos -> Math.hypot(here.getX() - pos.getX(), here.getZ() - pos.getZ())).min().orElseThrow();
		// 射手可能早已在基本逃跑半徑外，每次重算仍要能繼續拉開距離。
		double distance = hard ? 24 : 20;
		if (nearest >= distance) distance = nearest + 4;
		agent.nav.go(Goals.away(distance, from.toArray(new BlockPos[0])));
	}

	/** 有近戰追兵時只採用短程且能和每隻追兵拉遠的掩體。 */
	private static boolean coverGainsDistance(LocalPlayer player, BlockPos cover, List<Entity> pursuers) {
		if (pursuers.isEmpty()) return true;
		Vec3 spot = Vec3.atBottomCenterOf(cover);
		if (player.position().distanceToSqr(spot) > 36) return false;
		for (Entity pursuer : pursuers) {
			if (spot.distanceTo(pursuer.position()) < player.distanceTo(pursuer) + 1) return false;
		}
		return true;
	}

	private boolean hardRecoveryUnsafe(Minecraft mc, boolean entering) {
		LocalPlayer player = mc.player;
		if (player.hurtTime > 0 || ShieldGuard.incomingProjectile(mc) || !longRangeShooters(mc).isEmpty()) return true;
		// 先跑出追兵射程才停下，避免追兵剛跨出去就馬上跟進、一直打斷進食。
		double scan = entering ? HARD_RECOVER_START_RANGE : HARD_RECOVER_VISIBLE_RANGE;
		double close = entering ? HARD_RECOVER_START_RANGE : HARD_RECOVER_CLOSE_RANGE;
		for (Entity threat : Reflexes.hostiles(mc, scan)) {
			double distance = player.distanceTo(threat);
			if (distance <= close || (distance <= scan && player.hasLineOfSight(threat))) return true;
		}
		return false;
	}

	/** 這麼多格內看得到自己的威脅數量。 */
	private int visibleThreats(Minecraft mc, double r) {
		int n = 0;
		for (Entity e : Reflexes.hostiles(mc, r)) if (e.distanceTo(mc.player) <= r && mc.player.hasLineOfSight(e)) n++;
		return n;
	}

	/**
	 * 16 格外、但還在牠射程內看得到自己而且正在攻擊(或打過自己)的怪：地獄幽靈、烈焰使者、旋風人、界伏蚌。
	 * 撤退要躲牠們，回血也要等牠們看不到自己。
	 */
	private List<Entity> longRangeShooters(Minecraft mc) {
		LocalPlayer p = mc.player;
		Entity attacker = Sense.now(mc).attacker();
		List<Entity> out = new ArrayList<>();
		for (Entity e : Sense.now(mc).around(Threats.MAX_RANGE, e -> e instanceof Enemy && e.isAlive() && Threats.attackRange(e) > Combat.TRIGGER_RANGE)) {
			double d = e.distanceTo(p);
			if (d > Combat.TRIGGER_RANGE && d <= Threats.attackRange(e) && (e == attacker || Threats.angry(e)) && p.hasLineOfSight(e)) out.add(e);
		}
		return out;
	}

	/** 這麼多格內看得到自己的遠程威脅數量(骷髏在 13–16 格就能射，撤退觸發不能漏掉)。 */
	private int visibleRangedThreats(Minecraft mc, double r) {
		int n = 0;
		for (Sighting sighting : Sense.now(mc).threats(r)) {
			if (sighting.distance() <= r && sighting.kind() == ThreatKind.RANGED && sighting.visible()) n++;
		}
		return n;
	}
}
