package blockagent.game.combat;

import blockagent.game.scan.RangedItems;
import blockagent.core.combat.Ballistics;
import blockagent.core.combat.CombatPolicy;
import blockagent.core.combat.CombatPolicy.ThreatKind;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.Inv;
import blockagent.game.world.Projectiles;
import blockagent.game.act.Moves;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;

/**
 * 戰鬥射擊協作者：負責弓箭拉放、弩裝填/視角同步、拉弓微移與兩箭之間換位({@code kite_reposition})，以及射擊統計。
 */
final class CombatArchery {
	/** 兩箭之間換位一次最多跑這麼久(1 秒，約一次拉弓的時間)。 */
	private static final int KITE_TICKS = 20;
	/** 最近的近戰怪貼到 6 格(近戰威脅半徑)內才換位，拉開到 8 格就停(多 2 格遲滯，免得在邊界一直換)。 */
	private static final double KITE_START = 6, KITE_END = 8;
	/** 換位衝刺往前檢查站不站得住的距離(衝刺 0.28 格/tick，放開按鍵還會滑約 0.3–0.6 格)。 */
	private static final double KITE_PROBE = 1.5;
	/** 弩瞄準的方向偏了這麼多度就重新穩住再射(弩箭不像弓能邊拉邊修正)。 */
	private static final float CROSSBOW_AIM_DRIFT = 4;
	/** 弩要穩住這麼多 tick 才扣：視角封包送到伺服器要一個 tick，多等一個確保是照新的方向射。 */
	private static final int CROSSBOW_STEADY_TICKS = 2;
	/** 算出來的箭速低於這個值(格/tick)就不射：幾乎沒拉，箭飛不到。 */
	private static final double MIN_SHOT_SPEED = 0.3;

	private final Agent agent;
	private final ActionLog.Source source;
	private final String logPrefix;
	private final Combat owner;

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
	/** 兩箭之間換位(kite_reposition)到哪個 tick；-1 是沒在換位。 */
	private long kiteUntil = -1;

	private int shots;
	private int arrowHits;
	private int arrowsEmbedded;
	private int arrowsUnconfirmed;
	private int drawCancels;

	CombatArchery(Agent agent, ActionLog.Source source, String logPrefix, Combat owner) {
		this.agent = agent;
		this.source = source;
		this.logPrefix = logPrefix;
		this.owner = owner;
	}

	void beginTick() {
		shooting = false;
		drawStopReason = null;
	}

	void resetForTarget() {
		kiteUntil = -1;
	}

	boolean isShooting() {
		return shooting;
	}

	void clearShooting() {
		shooting = false;
	}

	String drawStopReasonField() {
		return drawStopReason;
	}

	int shots() {
		return shots;
	}

	int arrowHits() {
		return arrowHits;
	}

	int arrowsEmbedded() {
		return arrowsEmbedded;
	}

	int arrowsUnconfirmed() {
		return arrowsUnconfirmed;
	}

	int drawCancels() {
		return drawCancels;
	}

	static boolean drawingBow(LocalPlayer p) {
		return p.isUsingItem() && RangedItems.isBow(p.getUseItem());
	}

	boolean hasBowDraw(LocalPlayer player) {
		return bowDrawSlot >= 0 || drawingBow(player);
	}

	/** 取消拉弓，不射出去。 */
	void cancelDraw(Minecraft mc, String reason) {
		if (!hasBowDraw(mc.player)) return;
		logDrawCancel(mc.player, reason);
		if (bowDrawSlot >= 0) {
			agent.hands.cancelUse(mc, bowDrawSlot);
			bowDrawSlot = -1;
		} else {
			agent.hands.cancelUse(mc);
		}
	}

	private void logDrawCancel(LocalPlayer player, String reason) {
		LivingEntity target = owner.target();
		if (target == null || owner.startTick() < 0) return;
		drawCancels++;
		agent.log.log(source, logPrefix + "_draw_cancel", "fight=" + owner.startTick() + " target=" + Combat.id(target)
			+ " target_id=" + target.getId() + " reason=" + reason + " draw_ticks=" + (drawingBow(player) ? player.getTicksUsingItem() : 0));
	}

	String drawStopReason(LocalPlayer player, ThreatKind kind, double distance, boolean los) {
		if (drawStopReason != null) return drawStopReason;
		if (!los) return "line_of_sight";
		if (!Bow.bowAndAmmo(player)) return "no_ammo";
		double minimum = kind == ThreatKind.RANGED ? 5 : 3.5;
		if (!keepDrawing(player, distance, minimum)) return "target_too_close";
		if (!clearShot(player)) return "trajectory_blocked";
		return owner.outmatched() ? "disengaging" : "tactic_changed";
	}

	static boolean keepDrawing(LocalPlayer player, double distance, double minimum) {
		return drawingBow(player) && CombatPolicy.canContinueDraw(distance, minimum, player.getTicksUsingItem());
	}

	int findLoadedCrossbow(LocalPlayer p) {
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

	boolean readyToShoot(LocalPlayer p) {
		return findLoadedCrossbow(p) >= 0 || Bow.bowAndAmmo(p);
	}

	Ballistics.Model shotModel(LocalPlayer p) {
		return Bow.model(!drawingBow(p) && findLoadedCrossbow(p) >= 0);
	}

	boolean clearShot(LocalPlayer p) {
		LivingEntity target = owner.target();
		return Bow.canShoot(target) && Bow.hasClearShot(p, target, shotModel(p));
	}

	/** 用已裝填的弩，或拉弓到滿弓/安全距離下限。失去射線時由呼叫端切回近戰或掩護。 */
	boolean shoot(Minecraft mc, String label, double releaseDistance) {
		LocalPlayer p = mc.player;
		LivingEntity target = owner.target();
		if (!Bow.canShoot(target)) return false;
		if (drawingBow(p)) {
			if (p.getTicksUsingItem() >= Bow.FULL_DRAW || p.getTicksUsingItem() >= CombatPolicy.WORTH_RELEASING_DRAW && target.distanceTo(p) <= releaseDistance) {
				return releaseArrow(mc, label);
			}
			if (!clearShot(p)) {
				drawStopReason = "trajectory_blocked";
				return false;
			}
			owner.halt();
			if (!Bow.aim(p, target, Ballistics.ARROW)) {
				drawStopReason = "trajectory_blocked";
				return false;
			}
			owner.tactic(kiteWhileDrawing(mc) ? "kite_draw" : label);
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
			owner.lowerShield(mc);
		}
		if (crossbow) {
			if (crossbowSlot >= 9 && firedCrossbowSlot >= 0 && p.getInventory().getSelectedSlot() == firedCrossbowSlot) {
				p.getInventory().setSelectedSlot((firedCrossbowSlot + 1) % 9);
			}
			if (!agent.hands.holdSlot(mc, crossbowSlot)) return false;
		} else if (!agent.hands.hold(mc, RangedItems::isBow)) {
			return false;
		}
		owner.halt();
		if (!Bow.aim(p, target, model)) return false;
		owner.tactic(label);
		if (crossbow) {
			if (!crossbowAimSettled(p, target)) return true;
			if (!agent.guard.canShoot(p, model, p.getMainHandItem()).allowed()) {
				owner.tactic("hold_fire_protected_in_line");
				return false;
			}
			if (!mc.gameMode.useItem(p, InteractionHand.MAIN_HAND).consumesAction()) return false;
			firedCrossbowSlot = p.getInventory().getSelectedSlot();
			crossbowFiredAt = agent.tick();
			recordShot(p, target, "crossbow", 0);
			startKite(mc);
			return true;
		}
		bowDrawSlot = p.getInventory().getSelectedSlot();
		agent.hands.startUsing(mc, InteractionHand.MAIN_HAND);
		shooting = drawingBow(p);
		return shooting;
	}

	static boolean crossbowAimChanged(float yaw, float refYaw, float pitch, float refPitch) {
		return Math.abs(Mth.wrapDegrees(yaw - refYaw)) > CROSSBOW_AIM_DRIFT || Math.abs(pitch - refPitch) > CROSSBOW_AIM_DRIFT;
	}

	/** 原版弩使用伺服器上一個實體 tick 的頭部朝向，先同步視角再等伺服器更新。 */
	private boolean crossbowAimSettled(LocalPlayer player, LivingEntity target) {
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
		return now - crossbowAimStart >= CROSSBOW_STEADY_TICKS;
	}

	private static void syncShotRotation(LocalPlayer player) {
		player.connection.send(new ServerboundMovePlayerPacket.Rot(
			player.getYRot(), player.getXRot(), player.onGround(), player.horizontalCollision));
	}

	boolean releaseArrow(Minecraft mc, String label) {
		LocalPlayer p = mc.player;
		LivingEntity target = owner.target();
		Ballistics.Model model = Projectiles.releaseModel(p);
		if (!Bow.bowAndAmmo(p)) {
			drawStopReason = "no_ammo";
			return false;
		}
		if (!Bow.canShoot(target) || model == null || model.speed() < MIN_SHOT_SPEED || !Bow.hasClearShot(p, target, model)) {
			drawStopReason = "trajectory_blocked";
			return false;
		}
		owner.halt();
		if (!Bow.aim(p, target, model)) {
			drawStopReason = "trajectory_blocked";
			return false;
		}
		if (!agent.guard.canShoot(p, model, p.getUseItem()).allowed()) {
			owner.tactic("hold_fire_protected_in_line");
			drawStopReason = "protected_in_line";
			return false;
		}
		owner.tactic(label);
		// 放弓封包沒有視角，先同步瞄準方向再放箭(同 tick 可能立刻轉頭舉盾)。
		syncShotRotation(p);
		int drawTicks = p.getTicksUsingItem();
		agent.hands.stopUsing(mc);
		bowDrawSlot = -1;
		recordShot(p, target, "bow", drawTicks);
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
		Footwork.Plan k = owner.evasion().footwork().kite(mc, owner.foes(mc), left, Footwork.DRAW_WALK, Footwork.STEP, p.getYRot());
		if (k.step() == null || k.front() == null && !"step_off_hazard".equals(k.why())) return false;
		owner.evasion().press(mc, k.step());
		return true;
	}

	/**
	 * 兩箭之間換位(S9.1b kite_reposition)：放箭後近戰怪在 6 格內、而且追不上衝刺的自己，就往遠離牠的方向衝刺，
	 * 到 8 格外或跑滿 20 tick 再拉下一弓。
	 */
	private void startKite(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (!p.getFoodData().hasEnoughFood() && !p.getAbilities().mayfly
			|| CombatSensing.nearestMelee(mc, agent, owner.target()) > KITE_START
			|| owner.cannotOutrun(mc)) return;
		kiteUntil = agent.tick() + KITE_TICKS;
	}

	boolean kiteReposition(Minecraft mc) {
		if (kiteUntil < 0) return false;
		LocalPlayer p = mc.player;
		if (agent.tick() >= kiteUntil || CombatSensing.nearestMelee(mc, agent, owner.target()) > KITE_END
			|| !readyToShoot(p) || p.isInWater()) {
			kiteUntil = -1;
			return false;
		}
		// 轉身面向要跑的方向衝刺；衝刺有慣性，往前查 1.5 格
		Footwork.Plan k = owner.evasion().footwork().kite(mc, owner.foes(mc), KITE_TICKS, Footwork.SPRINT, KITE_PROBE, Float.NaN);
		if (k.step() == null || k.cornered()) {
			kiteUntil = -1;
			return false;
		}
		owner.halt();
		owner.lowerShield(mc);
		if (hasBowDraw(p)) cancelDraw(mc, "kite_reposition");
		Moves.lookAt(p, p.getEyePosition().add(k.step().scale(4)));
		owner.evasion().sprintStepForward(mc);
		owner.tactic("kite_reposition");
		return true;
	}

	private void recordShot(LocalPlayer player, LivingEntity target, String weapon, int drawTicks) {
		agent.archery.fired(player, target, agent.tick(), owner.startTick(), source, logPrefix, weapon, drawTicks, result -> {
			switch (result) {
				case HIT -> arrowHits++;
				case EMBEDDED -> arrowsEmbedded++;
				case UNCONFIRMED -> arrowsUnconfirmed++;
			}
		});
		shots++;
		owner.recordHit(target);
	}
}
