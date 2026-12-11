package blockagent.game.combat;

import blockagent.core.combat.Incoming;
import blockagent.core.combat.Busy;
import blockagent.game.act.Hands;
import blockagent.game.scan.BlazeWatch;
import blockagent.game.scan.Sighting;
import blockagent.game.scan.RangedItems;
import blockagent.core.combat.CombatPolicy;
import blockagent.core.combat.CombatPolicy.ThreatKind;
import blockagent.game.scan.Threats;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ShulkerBullet;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.hurtingprojectile.AbstractHurtingProjectile;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 盾牌守備：每 tick 檢查遠程拉弓、飛來投射物與烈焰使者連射，決定是否舉盾及最佳朝向。
 * <ul>
 *   <li>16 格內看得到自己的遠程怪拉弓 10 tick 以上才開始擋(骷髏 20 tick 放箭、盾要舉 5 tick 生效，再留伺服器延遲)。</li>
 *   <li>放箭之後盾牌照樣舉著，直到箭飛到({@link CombatPolicy#shieldHoldTicks})；不會在箭還在空中時收盾。</li>
 *   <li>24 格內非自己射出的箭、三叉戟、火球或界伏蚌子彈，依原版加速度/重力模擬 {@link #PREDICT_TICKS} tick 內會進碰撞箱即擋。</li>
 *   <li>看得到自己的烈焰使者快射或正在連射({@link BlazeWatch})：第一發前 8 tick 舉盾至熄火，連射與飛來火球一律舉盾格擋不放盾閃避。</li>
 *   <li>原版盾牌水平格擋角為視線左右各 90 度({@code LivingEntity.applyItemBlocking})，且判定點為投射物命中座標而非射手中心；
 *   考量碰撞箱擦邊偏角，一般多方向安全角為 120 度(各 60 度)，火球則須落在 30 度內以防散射與角點擦邊繞盾。
 *   無法同時涵蓋全部威脅時，優先涵蓋「最急迫且最致命」的子集(火球 > 特效投射物 > 箭 > 近戰)。</li>
 * </ul>
 * 只做判斷和舉盾；停下移動交給呼叫端。
 */
public final class ShieldGuard {
	private static final double DRAW_RANGE = 16;
	private static final double PROJECTILE_RANGE = 24;
	private static final int DRAW_TICKS = 10;
	/** 預測箭矢命中的最大 tick。 */
	private static final int PREDICT_TICKS = 14;
	/** 預測火球命中的最大 tick：涵蓋 12–16 格外高處烈焰使者剛射出且仍在加速的小火球。 */
	private static final int FIREBALL_PREDICT_TICKS = 20;
	/** 這麼快就到的攻擊排最優先：盾的預熱再留 1 tick 同步緩衝。 */
	private static final int IMMINENT_TICKS = Busy.SHIELD_WARMUP + 1;
	/** 一般多方向格擋的安全總夾角(度)：左右各 60 度，保留 30 度餘裕給碰撞箱偏角。 */
	static final double SAFE_ARC_DEGREES = 120;
	static final double DEFAULT_BLOCK_COS = Math.cos(Math.toRadians(SAFE_ARC_DEGREES / 2));
	/** 火球角點擦邊最大偏角為 atan2(0.6, 0.6) = 45 度，加上烈焰使者散射與轉頭延遲，限制火球偏角 ≤ 30 度以保 60 度餘裕。 */
	static final double FIREBALL_BLOCK_COS = Math.cos(Math.toRadians(30));
	/** 威脅嚴重度(未擋下的後果)：火球帶 5 秒點火與地面著火最痛，其次為特效投射物、箭、一般近戰。 */
	static final int SEVERITY_MELEE = 1;
	static final int SEVERITY_ARROW = 2;
	static final int SEVERITY_HAZARD_PROJECTILE = 3;
	static final int SEVERITY_FIREBALL = 4;
	/** 原版 Blaze$BlazeAttackGoal：距離平方 < 4.0(2 格內)只做近戰接觸攻擊、不會射火球也不會熄火。 */
	private static final double BLAZE_FIREBALL_MIN_DIST_SQR = 4.0;
	/** 原版 AbstractHurtingProjectile 預設加速度與空氣/水中阻力。 */
	static final double FIREBALL_ACCEL = 0.1;
	static final double FIREBALL_INERTIA = 0.95;
	static final double FIREBALL_LIQUID_INERTIA = 0.8;

	/** 單一可格擋威脅方向：水平單位向量 dir、預計命中 tick(eta)、嚴重度與所需最小餘弦門檻。 */
	public record GuardThreat(Vec3 dir, int eta, int severity, double minCos) {
		public static GuardThreat of(Vec3 dir, int eta, int severity) {
			return new GuardThreat(dir, eta, severity, severity >= SEVERITY_FIREBALL ? FIREBALL_BLOCK_COS : DEFAULT_BLOCK_COS);
		}
	}

	/** 盾牌朝向選擇結果：面向的水平單位向量 dir，以及該方向是否能安全涵蓋全部威脅。 */
	public record FacingChoice(Vec3 dir, boolean coversAll) {
	}

	private long holdUntil = Long.MIN_VALUE;
	private Vec3 faceAt;
	/** 最快會到的那支箭還要幾 tick(挑要面向誰用)；沒有來箭是 Integer.MAX_VALUE。 */
	private int arrowEta = Integer.MAX_VALUE;
	private String source = "";
	/** 有高處烈焰使者或其火球正處於頭頂陡峭錐內(原版水平夾角判盾不可靠，須先找掩體或水平拉開)。 */
	private boolean steepOverhead;
	/**
	 * 這次要擋的都是骷髏一類拉弓或已射出的箭(直線飛、不連發點火，可側移閃開)。這 tick 沒看到新的攻擊、
	 * 只是還在 holdUntil 裡時沿用上一次的判斷。
	 */
	private boolean dodgeable = true;
	private boolean onlyArrows;
	/** 這 tick 要擋的攻擊來自哪些生物與對應方向威脅(給掩體、夾擊與優先朝向判斷)。 */
	private final List<Entity> sources = new ArrayList<>();
	private final List<GuardThreat> threats = new ArrayList<>();
	/** 這 tick 要擋的攻擊各自何時到(給來襲時間表)。 */
	private final List<Incoming.Hit> hits = new ArrayList<>();
	private Vec3 lastEye;

	/** 這 tick 要不要擋。沒有盾牌時一律 false。 */
	public boolean update(Minecraft mc, long now) {
		LocalPlayer p = mc.player;
		arrowEta = Integer.MAX_VALUE;
		steepOverhead = false;
		onlyArrows = true;
		sources.clear();
		threats.clear();
		hits.clear();
		lastEye = p.getEyePosition();
		if (!hasShield(p)) {
			holdUntil = Long.MIN_VALUE;
			return false;
		}
		double bestDraw = Double.MAX_VALUE;
		for (Entity e : Sense.now(mc).around(DRAW_RANGE, ShieldGuard::drawingShooter)) {
			LivingEntity le = (LivingEntity) e;
			double d = e.distanceTo(p);
			if (d > DRAW_RANGE || le.getTicksUsingItem() < DRAW_TICKS || !p.hasLineOfSight(e)) continue;
			holdUntil = Math.max(holdUntil, now + CombatPolicy.shieldHoldTicks(d));
			boolean bow = RangedItems.isBow(le.getUseItem());
			if (!bow) onlyArrows = false;
			// 骷髏拉滿 20 tick 放箭：推算還有幾 tick
			int drawEta = Math.max(0, 20 - le.getTicksUsingItem());
			note(e, e.position().subtract(p.position()), drawEta, bow ? SEVERITY_ARROW : SEVERITY_HAZARD_PROJECTILE);
			hits.add(new Incoming.Hit(e.getId(), bow ? Incoming.Kind.ARROW : Incoming.Kind.HAZARD, drawEta, false));
			arrowEta = Math.min(arrowEta, drawEta);
			if (d < bestDraw) {
				bestDraw = d;
				faceAt = le.getEyePosition();
				source = Combat.id(e) + "_drawing";
			}
		}
		AABB me = p.getBoundingBox().inflate(0.5);
		for (Entity e : Sense.now(mc).around(PROJECTILE_RANGE, ShieldGuard::blockable)) {
			if (((Projectile) e).getOwner() == p) continue;
			int eta = eta(e, me);
			if (eta < 0) continue;
			holdUntil = Math.max(holdUntil, now + eta + 3);
			if (!(e instanceof AbstractArrow)) onlyArrows = false;
			Entity owner = ((Projectile) e).getOwner();
			int sev = e instanceof AbstractHurtingProjectile ? SEVERITY_FIREBALL
				: e instanceof AbstractArrow ? SEVERITY_ARROW : SEVERITY_HAZARD_PROJECTILE;
			// 26.3 javap LivingEntity.applyItemBlocking 以 (projectile.pos - player.pos) 水平向量判盾，
			// 優先對齊投射物所在方位(極近中心時才退回反速度方向)
			Vec3 toProj = e.position().subtract(p.position());
			Vec3 dir = new Vec3(toProj.x, 0, toProj.z).lengthSqr() > 1e-4 ? toProj : e.getDeltaMovement().scale(-1);
			if (e instanceof AbstractHurtingProjectile
				&& CombatPolicy.isBlazeSteep(Math.hypot(toProj.x, toProj.z), e.getY() - p.getY())) {
				steepOverhead = true;
			}
			note(owner instanceof LivingEntity ? owner : null, dir, eta, sev);
			hits.add(new Incoming.Hit(owner == null ? -1 : owner.getId(), sev == SEVERITY_FIREBALL ? Incoming.Kind.FIREBALL
				: sev == SEVERITY_ARROW ? Incoming.Kind.ARROW : Incoming.Kind.HAZARD, eta, false));
			if (eta < arrowEta) {
				arrowEta = eta;
				Vec3 flatDir = new Vec3(dir.x, 0, dir.z);
				faceAt = flatDir.lengthSqr() > 1e-4
					? p.getEyePosition().add(flatDir.normalize().scale(4))
					: p.getEyePosition().subtract(e.getDeltaMovement().normalize().scale(4));
				source = Combat.id(e) + "_incoming";
			}
		}
		var agent = blockagent.game.Agent.get();
		if (agent != null) {
			int soonest = Integer.MAX_VALUE;
			for (Blaze b : Sense.now(mc).around(Blaze.class, BlazeWatch.RANGE, Blaze::isAlive)) {
				if (b.distanceToSqr(p) < BLAZE_FIREBALL_MIN_DIST_SQR || !agent.blazeWatch.shouldGuard(b, now) || !p.hasLineOfSight(b)) continue;
				// 熄火瞬間最後一發小火球可能仍在空中或同步延遲，多留 4 tick 緩衝
				holdUntil = Math.max(holdUntil, now + 4);
				onlyArrows = false;
				int next = agent.blazeWatch.nextShotIn(b, now);
				int blazeEta = next >= 0 ? next : 0;
				Vec3 toBlaze = b.position().subtract(p.position());
				if (CombatPolicy.isBlazeSteep(Math.hypot(toBlaze.x, toBlaze.z), b.getY() - p.getY())) {
					steepOverhead = true;
				}
				note(b, toBlaze, blazeEta, SEVERITY_FIREBALL);
				hits.add(new Incoming.Hit(b.getId(), Incoming.Kind.FIREBALL, next >= 0 ? next : Incoming.NEVER, true));
				if (next >= 0) arrowEta = Math.min(arrowEta, next);
				if (next >= 0 && next < soonest) {
					soonest = next;
					faceAt = b.getEyePosition();
					source = "blaze_burst";
				}
			}
		}
		if (!threats.isEmpty()) dodgeable = onlyArrows;
		else if (now >= holdUntil) dodgeable = true;
		return now < holdUntil;
	}

	private void note(Entity from, Vec3 direction, int eta, int severity) {
		if (from != null && !sources.contains(from)) sources.add(from);
		Vec3 flat = new Vec3(direction.x, 0, direction.z);
		if (flat.lengthSqr() > 1e-4) threats.add(GuardThreat.of(flat.normalize(), eta, severity));
	}

	/** 要擋的都是拉弓或已經射出的箭：可以改成側移閃開({@link Footwork})。 */
	public boolean dodgeable() {
		return dodgeable;
	}

	/** 這 tick 有看到要擋的攻擊(不是只靠 holdUntil 撐著)。 */
	public boolean threatNow() {
		return !threats.isEmpty();
	}

	/** 這 tick 要擋的攻擊來自哪些生物。 */
	public List<Entity> sources() {
		return sources;
	}

	/** 這 tick 要擋的所有威脅方向與權重。 */
	public List<GuardThreat> threats() {
		return threats;
	}

	/** 要擋的方向超出安全格擋角：盾無法同時安全擋住全部。 */
	public boolean spread() {
		if (threats.size() < 2) return false;
		FacingChoice choice = chooseFacing(threats);
		return choice == null || !choice.coversAll();
	}

	/** 是否有高處烈焰使者或火球落在頭頂陡峭區內(站原地舉盾容易從頭頂後半側穿透)。 */
	public boolean steepOverhead() {
		return steepOverhead;
	}

	/**
	 * 挑選最佳舉盾水平朝向：若所有威脅能同時落在各自安全角內({@link GuardThreat#minCos})，回傳最大餘裕的中線；
	 * 否則挑選能涵蓋「嚴重度 × 急迫度」總分最高子集的方向，同分時取最差餘裕較大者。
	 */
	public static FacingChoice chooseFacing(List<GuardThreat> threats) {
		if (threats.isEmpty()) return null;
		List<Vec3> candidates = new ArrayList<>();
		for (GuardThreat t : threats) candidates.add(t.dir());
		for (int i = 0; i < threats.size(); i++) {
			GuardThreat a = threats.get(i);
			for (int j = i + 1; j < threats.size(); j++) {
				GuardThreat b = threats.get(j);
				Vec3 sum = a.dir().add(b.dir());
				if (sum.lengthSqr() > 1e-6) candidates.add(sum.normalize());
				// 兩威脅安全角不對稱時(例如火球 45 度 + 箭 60 度)，補上貼近嚴格門檻邊界的候選朝向
				if (Math.abs(a.minCos() - b.minCos()) > 1e-4) {
					addRotatedCandidate(candidates, a.dir(), b.dir(), Math.acos(a.minCos()));
					addRotatedCandidate(candidates, b.dir(), a.dir(), Math.acos(b.minCos()));
				}
			}
		}
		Vec3 bestDir = null;
		boolean bestCoversAll = false;
		int bestScore = -1;
		double bestMargin = -2;
		for (Vec3 c : candidates) {
			int covered = 0;
			int score = 0;
			double worstMargin = 2;
			for (GuardThreat t : threats) {
				double margin = c.dot(t.dir()) - t.minCos();
				if (margin >= -1e-6) {
					covered++;
					score += t.severity() * urgency(t.eta());
					worstMargin = Math.min(worstMargin, margin);
				}
			}
			if (covered == 0) continue;
			boolean coversAll = covered == threats.size();
			if (bestDir == null
				|| (coversAll && !bestCoversAll)
				|| (coversAll == bestCoversAll && (score > bestScore || (score == bestScore && worstMargin > bestMargin)))) {
				bestDir = c;
				bestCoversAll = coversAll;
				bestScore = score;
				bestMargin = worstMargin;
			}
		}
		return bestDir == null ? null : new FacingChoice(bestDir, bestCoversAll);
	}

	private static void addRotatedCandidate(List<Vec3> out, Vec3 from, Vec3 toward, double maxAngle) {
		double dot = Math.max(-1, Math.min(1, from.dot(toward)));
		double angle = Math.acos(dot);
		if (angle <= 1e-4 || angle <= maxAngle) return;
		double crossY = from.x * toward.z - from.z * toward.x;
		double sign = crossY >= 0 ? 1 : -1;
		double a = sign * (maxAngle - 1e-3);
		double cos = Math.cos(a), sin = Math.sin(a);
		out.add(new Vec3(from.x * cos - from.z * sin, 0, from.x * sin + from.z * cos).normalize());
	}

	private static int urgency(int eta) {
		if (eta <= IMMINENT_TICKS) return 10;
		if (eta <= 10) return 2;
		return 1;
	}

	/**
	 * 能同時擋住這些方向的面向：每個方向離它都不超過 {@link #SAFE_ARC_DEGREES}/2。找不到回傳 null。
	 * 方向是水平單位向量(從自己指向攻擊來源)。
	 */
	public static Vec3 bisector(List<Vec3> dirs) {
		if (dirs.isEmpty()) return null;
		List<GuardThreat> list = new ArrayList<>(dirs.size());
		for (Vec3 d : dirs) list.add(new GuardThreat(d, 0, SEVERITY_ARROW, DEFAULT_BLOCK_COS));
		FacingChoice choice = chooseFacing(list);
		return choice != null && choice.coversAll() ? choice.dir() : null;
	}

	/** 目前要對準的位置：依 {@link #chooseFacing} 選出能同時涵蓋全部或最致命威脅的朝向；沒有即時威脅時沿用上次位置。 */
	public Vec3 faceAt() {
		if (!threats.isEmpty() && lastEye != null) {
			FacingChoice choice = chooseFacing(threats);
			if (choice != null) return lastEye.add(choice.dir().scale(4));
		}
		return faceAt;
	}

	/** 這 tick 要擋的攻擊各自何時到：箭、火球、拉弓推算、烈焰使者的連射。 */
	public List<Incoming.Hit> hits() {
		return hits;
	}

	/** 給紀錄看的原因，例如 {@code skeleton_drawing}、{@code arrow_incoming}。 */
	public String source() {
		return source;
	}

	public void reset() {
		holdUntil = Long.MIN_VALUE;
		faceAt = null;
		arrowEta = Integer.MAX_VALUE;
		steepOverhead = false;
		threats.clear();
		hits.clear();
		sources.clear();
	}

	/** 撤退回血時也要判斷來箭，即使當下沒有盾。 */
	public static boolean incomingProjectile(Minecraft mc) {
		LocalPlayer player = mc.player;
		AABB target = player.getBoundingBox().inflate(0.5);
		for (Entity projectile : Sense.now(mc).around(PROJECTILE_RANGE, ShieldGuard::blockable)) {
			if (((Projectile) projectile).getOwner() != player && eta(projectile, target) >= 0) return true;
		}
		return false;
	}

	/** 正在拉弓、拉弩或舉三叉戟的敵對遠程生物(女巫的「使用中」是在喝藥水，不算)。 */
	private static boolean drawingShooter(Entity e) {
		return e instanceof LivingEntity le && e instanceof Enemy && e.isAlive() && !(e instanceof Witch)
			&& le.isUsingItem() && Threats.ranged(e);
	}

	/** 盾牌擋得住的投射物：箭、三叉戟、火球、風彈，以及飛得慢的界伏蚌子彈。火球初速僅 0.1 格/tick，門檻低於箭。 */
	private static boolean blockable(Entity e) {
		if (!e.isAlive()) return false;
		if (e instanceof ShulkerBullet) return true;
		if (e instanceof AbstractHurtingProjectile) return e.getDeltaMovement().lengthSqr() > 0.0025;
		return e instanceof AbstractArrow && e.getDeltaMovement().lengthSqr() > 0.09;
	}

	/**
	 * 依原版 {@code AbstractHurtingProjectile.tick} 模擬火球加速飛行 {@code distance} 格所需 tick：
	 * 每 tick 先執行 {@code v = (v + accel) * inertia} 再前進；超過 {@code maxTicks} 回傳 -1。
	 */
	static int fireballTravelTicks(double distance, double speed, double accel, double inertia, int maxTicks) {
		if (distance <= 0) return 0;
		double pos = 0;
		double v = Math.max(0, speed);
		for (int t = 1; t <= maxTicks; t++) {
			v = (v + accel) * inertia;
			if (v <= 1e-6) return -1;
			pos += v;
			if (pos >= distance) return t;
		}
		return -1;
	}

	/** 預測幾 tick 後會碰到自己；不會碰到回傳 -1。箭有重力和阻力，火球依加速度與阻力直線加速。 */
	private static int eta(Entity e, AABB me) {
		// 界伏蚌子彈會轉彎追人，直線預測不準：4 格內就當成馬上到
		if (e instanceof ShulkerBullet) return me.getCenter().distanceTo(e.position()) < 4 ? 1 : -1;
		Vec3 pos = e.position();
		Vec3 v = e.getDeltaMovement();
		boolean gravity = e instanceof AbstractArrow;
		AbstractHurtingProjectile hurting = e instanceof AbstractHurtingProjectile hp ? hp : null;
		Vec3 dir = hurting != null && v.lengthSqr() > 1e-8 ? v.normalize() : Vec3.ZERO;
		double inertia = hurting != null ? (hurting.isInWater() ? FIREBALL_LIQUID_INERTIA : FIREBALL_INERTIA) : 1;
		int maxTicks = hurting != null ? FIREBALL_PREDICT_TICKS : PREDICT_TICKS;
		for (int t = 1; t <= maxTicks; t++) {
			if (hurting != null) v = v.add(dir.scale(hurting.accelerationPower)).scale(inertia);
			Vec3 next = pos.add(v);
			if (me.contains(pos) || me.clip(pos, next).isPresent()) return t;
			pos = next;
			if (gravity) v = v.scale(0.99).subtract(0, 0.05, 0);
		}
		return -1;
	}

	/** 副手有盾且沒在破盾冷卻中。 */
	public static boolean hasShield(LocalPlayer p) {
		var off = p.getOffhandItem();
		return off.has(DataComponents.BLOCKS_ATTACKS) && !p.getCooldowns().isOnCooldown(off);
	}

	/**
	 * 脫身或撤退中，停下來面向 {@code faceAt} 舉盾安不安全：
	 * 若有盾牌擋不住的遠程怪看得到自己，或有其他看得到自己的遠程怪在側面/背後，停步只會露背挨打，改繼續跑。
	 */
	public static boolean canSafelyStop(Minecraft mc, Vec3 faceAt) {
		LocalPlayer p = mc.player;
		if (faceAt == null) return true;
		double faceDx = faceAt.x - p.getX(), faceDz = faceAt.z - p.getZ();
		List<double[]> offsets = new ArrayList<>();
		for (Sighting sighting : Sense.now(mc).threats(DRAW_RANGE)) {
			Entity e = sighting.entity();
			if (sighting.distance() > DRAW_RANGE || sighting.kind() != ThreatKind.RANGED || !sighting.visible()) continue;
			if (!Threats.shieldBlocks(e)) return false;
			offsets.add(new double[]{e.getX() - p.getX(), e.getZ() - p.getZ()});
		}
		return CombatPolicy.canSafelyStopToShield(faceDx, faceDz, offsets);
	}

	/** 舉盾：按住使用鍵對副手使用；主手正在使用物品(拉弓、吃東西等)時先取消，不然舉不起來(H8)。 */
	public static void raise(Hands hands, Minecraft mc) {
		LocalPlayer p = mc.player;
		if (!hasShield(p)) return;
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.MAIN_HAND) hands.cancelUse(mc);
		if (p.isUsingItem()) {
			if (p.getUsedItemHand() == InteractionHand.OFF_HAND) hands.keepUsing(mc);
			return;
		}
		hands.startUsing(mc, InteractionHand.OFF_HAND);
	}

	/** 放下盾牌(沒在舉就只放開使用鍵)。 */
	public static void lower(Hands hands, Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND) hands.stopUsing(mc);
		else if (!p.isUsingItem()) hands.letGo(mc);
	}
}
