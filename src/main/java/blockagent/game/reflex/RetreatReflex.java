package blockagent.game.reflex;

import blockagent.game.step.Kit;
import blockagent.game.step.Streak;
import blockagent.game.nav.Walk;
import blockagent.core.combat.Posture;
import blockagent.game.act.Bite;
import blockagent.core.combat.Tactics;
import blockagent.core.reflex.LavaAvoidPolicy;
import blockagent.core.reflex.ReflexPolicy;
import blockagent.game.nav.Goals;
import blockagent.game.scan.WorldSnapshot;
import blockagent.game.scan.Sighting;
import blockagent.core.combat.ThreatKind;
import blockagent.game.ActionLog;
import blockagent.game.scan.SurvivalScan;
import blockagent.game.combat.Combat;
import blockagent.game.combat.CoverRoute;
import blockagent.game.combat.Deflect;
import blockagent.game.combat.Dodge;
import blockagent.game.combat.ShieldGuard;
import blockagent.game.scan.Threats;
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

/**
 * 撤退與回血({@code RETREAT})：血到停手線、有威脅而且跑得掉才撤；回到回來線才交回任務，同一個任務撤退第二次或回不了血就取消。
 * 接手之後每 tick 問一次 {@link Posture#retreating}：繼續跑(拉開距離、找掩體、擋箭、躲苦力怕)、停下來回血(進食、自然回血)、
 * 交回任務，還是跑不掉改由自衛接手；這裡只寫各自怎麼做。
 */
final class RetreatReflex implements Reflex {
	/** 回不了血而放棄撤退之後，這麼久(20 秒)內不再撤，除非期間又被打；免得放棄後馬上又觸發、一直打斷任務。 */
	private static final int RETREAT_QUIET_TICKS = 20 * 20;
	/** 同一種紀錄每秒最多寫一次。 */
	private static final int LOG_EVERY_TICKS = 20;
	/** 躲苦力怕時每隔這麼久重新挑一次跑的方向(牠會跟著移動)。 */
	private static final int BLAST_REPLAN_TICKS = 5;
	/** 這個距離內的近戰怪算追兵(困難難度的怪追得緊，看遠一點)；貼到 2 格內就來不及躲進掩體了。 */
	private static final double PURSUER_RANGE = 4, PURSUER_RANGE_HARD = 6, NO_COVER_RANGE = 2;
	/** 普通難度以下跑開的距離(困難用 {@link Combat#FLEE_RANGE})；怪本來就在這個距離外時，再多拉開這麼多格。 */
	private static final double RUN_DISTANCE = 20, RUN_FARTHER = 4;
	/** 有追兵時掩體最遠只找到這麼近(6 格，平方)：再遠會在路上被追到。 */
	private static final double COVER_MAX_DIST_SQ = 6 * 6;
	/** 撤退 RUN 階段導航閒置這麼久(0.3 秒，同 {@code LavaAvoidPolicy.IDLE_TICKS})即立即重規劃，避免停在短程掩體後發呆。 */
	private static final int RETREAT_IDLE_REPLAN_TICKS = LavaAvoidPolicy.IDLE_TICKS;

	private final Kit kit;
	private final Walk walk;
	private final CoverRoute coverRoute;
	private final ShieldGuard guard;
	private final Dodge dodge = new Dodge();

	private int plannedAt;
	/** 現在在跑({@code RETREAT})還是停下來回血({@code RECOVER})；沒在撤退是 null。 */
	private Posture.Stance stance;
	/** 這個 tick 態勢說該跑還是該停({@link #finished} 問的，{@link #act} 照做)。 */
	private Posture.Stance wanted;
	private int clearTicks;
	/** 這次撤退有射手在附近(開始時附近有遠程怪，或之後有射手看到自己、有東西飛過來)：要等 {@link #unseen} 數滿才停。 */
	private boolean shooterAround;
	/** 射手連續幾 tick 沒看到自己、也沒有東西飛過來({@link Posture#shotAt})。 */
	private final Streak unseen = new Streak();
	private int recoverSince;
	/** 這個任務撤退了幾次(第二次回血後就取消任務)。 */
	private long retreatTask;
	private int retreatCount;
	/** 回不了血之後，這段時間內不再觸發撤退，除非期間又被打。 */
	private long quietFrom = Long.MIN_VALUE;
	private long quietUntil = Long.MIN_VALUE;
	private long lastDodgeLog = Long.MIN_VALUE;
	private final Bite bite;

	RetreatReflex(Kit kit) {
		this.kit = kit;
		this.walk = kit.walks.open();
		this.coverRoute = new CoverRoute(walk);
		this.guard = new ShieldGuard(kit.blazeWatch);
		this.bite = new Bite(kit.hands);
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
		return !Reflexes.hostiles(mc, Posture.RUN_SEEN_RANGE).isEmpty() || visibleRangedThreats(mc, Combat.TRIGGER_RANGE) > 0 || !longRangeShooters(mc).isEmpty();
	}

	/** 剛因為回不了血放棄撤退，之後還沒再被打：這段時間內不再撤。 */
	boolean gaveUp() {
		return kit.tick() < quietUntil && kit.observation.lastAttackedTick() <= quietFrom;
	}

	@Override
	public void begin(Minecraft mc, long taskId) {
		plannedAt = 0;
		stance = Posture.Stance.RETREAT;
		wanted = Posture.Stance.RETREAT;
		clearTicks = 0;
		// 撤退前射手何時看過自己查不到：附近有射手(看不看得到都算)就從頭數，沒有就不用等
		shooterAround = rangedNear(mc, Posture.REST_SHOOTER_RANGE);
		unseen.reset();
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

	/** 這個 tick 的態勢：要結束就回傳原因(回到回來線、回不了血、跑不掉改由自衛原地打)，否則記下該跑還是該停。 */
	@Override
	public String finished(Minecraft mc, int activeTicks) {
		Withdrawing facts = new Withdrawing(mc, activeTicks);
		if (facts.hardDifficulty()) clearTicks = Posture.exposed(stance == Posture.Stance.RECOVER, facts) ? 0 : clearTicks + 1;
		boolean shot = Posture.shotAt(facts);
		shooterAround |= shot;
		unseen.count(!shot);
		Posture.Next next = Posture.retreating(stance, facts);
		wanted = next.stance();
		return next.ended();
	}

	/** 態勢要看的事實。 */
	private final class Withdrawing implements Posture.Withdrawal {
		private final Minecraft mc;
		private final LocalPlayer p;
		private final int activeTicks;

		Withdrawing(Minecraft mc, int activeTicks) {
			this.mc = mc;
			this.p = mc.player;
			this.activeTicks = activeTicks;
		}

		@Override
		public double hp() {
			return SurvivalScan.hp(p);
		}

		@Override
		public double stopHp() {
			return SurvivalScan.stopHp(mc);
		}

		@Override
		public boolean cannotOutrun() {
			return SurvivalScan.cannotOutrun(mc);
		}

		@Override
		public boolean hardDifficulty() {
			return Combat.hardDifficulty(p);
		}

		@Override
		public int seenBy(double range) {
			int n = longRangeShooters(mc).size();
			for (Sighting sighting : Sense.now(mc).threats(range)) if (sighting.distance() <= range && sighting.visible()) n++;
			return n;
		}

		@Override
		public int shootersSeeing(double range) {
			return visibleRangedThreats(mc, range);
		}

		@Override
		public int within(double range) {
			int n = 0;
			for (Sighting sighting : Sense.now(mc).threats(range)) if (sighting.distance() <= range) n++;
			return n;
		}

		@Override
		public boolean underFire() {
			return p.hurtTime > 0 || projectileIncoming();
		}

		@Override
		public int shooterClearTicks() {
			return shooterAround ? unseen.length() : Posture.SHOOTER_CLEAR_TICKS;
		}

		@Override
		public boolean projectileIncoming() {
			return ShieldGuard.incomingProjectile(mc);
		}

		@Override
		public int clearTicks() {
			return clearTicks;
		}

		@Override
		public int restingTicks() {
			return activeTicks - recoverSince;
		}

		@Override
		public boolean usingItem() {
			return p.isUsingItem();
		}

		@Override
		public int food() {
			return p.getFoodData().getFoodLevel();
		}

		@Override
		public boolean hasFood() {
			return SurvivalScan.pickFood(mc) != null;
		}
	}

	/** 照這個 tick 的態勢做：先看保命動作，再照「跑」或「停下來回血」各自的做法。 */
	@Override
	public String act(Minecraft mc, int activeTicks) {
		LocalPlayer p = mc.player;
		kit.hands.keepUsing(mc);
		// 保命動作照戰鬥同一張優先序表(Tactics)；撤退會其中四種：避爆、打回投射物、閃箭、舉盾
		Guarding now = new Guarding(mc, activeTicks);
		Tactics.Move move = null;
		while ((move = Tactics.next(now, move)) != null) {
			if (now.perform(move)) return null;
		}
		boolean hard = Combat.hardDifficulty(p);
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND) ShieldGuard.lower(kit.hands, mc);
		if (stance == Posture.Stance.RETREAT) {
			if (wanted == Posture.Stance.RECOVER) {
				stance = Posture.Stance.RECOVER;
				recoverSince = activeTicks;
				walk.halt();
				kit.log.log(ActionLog.Source.reflex, "retreat_recover", "hp=" + Math.round(p.getHealth()) + " food=" + p.getFoodData().getFoodLevel());
				return null;
			}
			boolean close = !Reflexes.hostiles(mc, hard ? 6 : 4).isEmpty();
			boolean idle = !walk.active() && activeTicks - plannedAt >= RETREAT_IDLE_REPLAN_TICKS;
			if (idle || activeTicks - plannedAt >= (close ? 10 : 40)) planRetreat(mc, activeTicks);
			return null;
		}
		// 停下來回血中：不安全了就重新開跑
		if (wanted == Posture.Stance.RETREAT) {
			bite.stop(mc);
			stance = Posture.Stance.RETREAT;
			planRetreat(mc, activeTicks);
			return null;
		}
		if (bite.started()) {
			if (bite.chew(mc)) return null;
			kit.hands.stopUsing(mc);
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
				// 撤退時飛進攻擊距離的火球、風彈、子彈也先打掉
				case DEFLECT -> true;
				// 箭閃得開就邊跑邊側移閃開，不停下來舉盾(停下來近戰怪會追上、其他射手接著射)
				case DODGE_SHOT -> {
					watch();
					yield guarding && guard.dodgeable();
				}
				case SHIELD -> !meleeClose && guarding && ShieldGuard.canSafelyStop(mc, guard.faceAt());
				default -> false;
			};
		}

		/** 近處有沒有近戰怪、有沒有要擋的攻擊。 */
		private void watch() {
			for (Sighting sighting : Sense.now(mc).threats(Combat.hardDifficulty(p) ? 6 : 4)) meleeClose |= sighting.kind() != ThreatKind.RANGED;
			dodge.release();
			guarding = guard.update(mc, kit.tick());
		}

		/** 做這個動作；回傳 false 是沒做成(沒有打得到的投射物、沒有閃得開的方向)，接著問後面的。 */
		boolean perform(Tactics.Move move) {
			switch (move) {
				case AVOID_BLAST -> avoidBlast();
				case DEFLECT -> {
					String deflected = Deflect.tryHit(kit, mc, ActionLog.Source.reflex);
					if (deflected == null) return false;
					walk.halt();
					kit.log.log(ActionLog.Source.reflex, "retreat_deflect", deflected);
				}
				case DODGE_SHOT -> {
					if (!dodge.tryDodge(mc, kit)) return false;
					bite.stop(mc);
					stance = Posture.Stance.RETREAT;
					walk.halt();
					plannedAt = -1000;
					if (kit.tick() - lastDodgeLog >= LOG_EVERY_TICKS) {
						lastDodgeLog = kit.tick();
						kit.log.log(ActionLog.Source.reflex, "retreat_dodge", guard.source());
					}
				}
				case SHIELD -> {
					bite.stop(mc);
					stance = Posture.Stance.RETREAT;
					walk.halt();
					guard.hold(kit.hands, mc);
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
			stance = Posture.Stance.RETREAT;
			plannedAt = -1000;
			Combat.avoidBlast(mc, kit.hands, swelling, walk::halt, distance -> {
				if (!walk.active() || activeTicks % BLAST_REPLAN_TICKS == 0) walk.to(Goals.away(distance, swelling.blockPosition()));
			});
		}
	}

	private void releaseControls(Minecraft mc) {
		bite.stop(mc);
		if (mc.player != null && mc.gameMode != null) ShieldGuard.lower(kit.hands, mc);
		dodge.release();
	}

	@Override
	public Ending end(Minecraft mc, String how) {
		releaseControls(mc);
		ReflexPolicy.RetreatOutcome outcome = ReflexPolicy.retreatOutcome(how, retreatCount);
		String phaseName = stance == Posture.Stance.RECOVER ? "recover" : "run";
		StringBuilder suffix = new StringBuilder(" phase=").append(phaseName).append(" retreats=").append(retreatCount);
		if (outcome != ReflexPolicy.RetreatOutcome.RESUME) {
			suffix.append(" outcome=").append(outcome == ReflexPolicy.RetreatOutcome.CANCEL_REPEAT ? "retreated_twice" : "cannot_heal")
				.append(" | hint=").append(outcome == ReflexPolicy.RetreatOutcome.CANCEL_REPEAT
					? "go home, sleep, or wall yourself in before going on"
					: "find food or shelter; hp will not come back on its own");
		}
		if (how.equals("cannot_heal") || how.startsWith("gave_up")) {
			quietFrom = kit.tick();
			quietUntil = kit.tick() + RETREAT_QUIET_TICKS;
		}
		stance = null;
		Ending ending = Ending.resume("retreat_from_hostiles").note(suffix.toString()).fled(true);
		if (outcome == ReflexPolicy.RetreatOutcome.RESUME) return ending;
		return ending.cancel("retreat (" + (outcome == ReflexPolicy.RetreatOutcome.CANCEL_REPEAT
			? "retreated twice during this task; the area is too dangerous"
			: "could not heal (no food and hunger too low to regenerate)") + ")");
	}

	@Override
	public void stop(Minecraft mc) {
		bite.forget();
		stance = null;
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
				if (distance <= Combat.TRIGGER_RANGE && sighting.visible()) shooters.add(threat);
			} else if (distance <= (hard ? PURSUER_RANGE_HARD : PURSUER_RANGE)) {
				if (distance <= NO_COVER_RANGE || Threats.flying(threat) || !sighting.visible()) tooCloseForCover = true;
				else groundPursuers.add(threat);
			}
		}
		plannedAt = activeTicks;
		BlockPos here = player.blockPosition();
		List<Entity> coverThreats = new ArrayList<>(shooters);
		coverThreats.addAll(groundPursuers);
		BlockPos cover = tooCloseForCover ? null : coverRoute.choose(mc, coverThreats, kit.tick());
		if (cover != null && !here.equals(cover) && coverGainsDistance(player, cover, groundPursuers)) {
			walk.to(Goals.at(cover));
			return;
		}
		double nearest = from.stream().mapToDouble(pos -> Math.hypot(here.getX() - pos.getX(), here.getZ() - pos.getZ())).min().orElseThrow();
		// 射手可能早已在基本逃跑半徑外，每次重算仍要能繼續拉開距離。
		double distance = hard ? Combat.FLEE_RANGE : RUN_DISTANCE;
		if (nearest >= distance) distance = nearest + RUN_FARTHER;
		walk.to(Goals.away(distance, from.toArray(new BlockPos[0])));
	}

	/** 有近戰追兵時只採用短程且能和每隻追兵拉遠的掩體。 */
	private static boolean coverGainsDistance(LocalPlayer player, BlockPos cover, List<Entity> pursuers) {
		if (pursuers.isEmpty()) return true;
		Vec3 spot = Vec3.atBottomCenterOf(cover);
		if (player.position().distanceToSqr(spot) > COVER_MAX_DIST_SQ) return false;
		for (Entity pursuer : pursuers) {
			if (spot.distanceTo(pursuer.position()) < player.distanceTo(pursuer) + 1) return false;
		}
		return true;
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

	/** 這麼多格內有遠程威脅，看不看得到自己都算。 */
	private static boolean rangedNear(Minecraft mc, double r) {
		for (Sighting sighting : Sense.now(mc).threats(r)) {
			if (sighting.distance() <= r && sighting.kind() == ThreatKind.RANGED) return true;
		}
		return false;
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
