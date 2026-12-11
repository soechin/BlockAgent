package blockagent.game.combat;

import blockagent.game.act.Moves;
import blockagent.core.combat.ShieldFacing;
import blockagent.core.combat.Incoming;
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
	private final BlazeWatch blazeWatch;

	/** @param blazeWatch 烈焰使者連射的觀測 */
	public ShieldGuard(BlazeWatch blazeWatch) {
		this.blazeWatch = blazeWatch;
	}

	/** 拉弓的射手在這麼多格內才要擋(威脅觸發半徑；原版骷髏的射程 15 格)。 */
	private static final double DRAW_RANGE = 16;
	/** 飛行中的投射物在這麼多格內才追蹤：滿弓的箭 3 格/tick，24 格是 8 tick，夠舉盾預熱。 */
	static final double PROJECTILE_RANGE = 24;
	/** 算投射物會不會中時，把自己的包圍盒外擴半格：擦身而過的也擋(位置同步有誤差)。 */
	private static final double NEAR_MISS = 0.5;
	/** 投射物預計打到之後盾再多舉這麼久(預測的到達時間有誤差)。 */
	private static final int HOLD_AFTER_IMPACT = 3;
	/** 烈焰使者熄火的瞬間，最後一發小火球可能還在空中或還沒同步：多舉這麼久。 */
	private static final int BLAZE_HOLD_SLACK = 4;
	/** 慢於這個速度(平方，格/tick)的不算飛行中：火球初速只有 0.1 格/tick，門檻取 0.05；箭取 0.3(插在地上的箭會微微晃動)。 */
	private static final double FIREBALL_MIN_SPEED_SQR = 0.05 * 0.05, ARROW_MIN_SPEED_SQR = 0.3 * 0.3;
	/** 界伏蚌子彈會轉彎追人，直線預測不準：進到這個距離內就當成馬上到。 */
	private static final double BULLET_RANGE = 4;
	/** 弓拉了這麼久才當成快放了：原版 {@code RangedBowAttackGoal.tick} 拉滿 20 tick 才放，拉到一半開始擋還有 10 tick，夠舉盾預熱。 */
	private static final int DRAW_TICKS = 10;
	/** 預測箭矢命中的最大 tick。 */
	private static final int PREDICT_TICKS = 14;
	/** 預測火球命中的最大 tick：涵蓋 12–16 格外高處烈焰使者剛射出且仍在加速的小火球。 */
	private static final int FIREBALL_PREDICT_TICKS = 20;
	/** 原版 Blaze$BlazeAttackGoal：距離平方 < 4.0(2 格內)只做近戰接觸攻擊、不會射火球也不會熄火。 */
	private static final double BLAZE_FIREBALL_MIN_DIST_SQR = 4.0;
	/** 原版 AbstractHurtingProjectile 預設加速度與空氣/水中阻力。 */
	static final double FIREBALL_ACCEL = 0.1;
	static final double FIREBALL_INERTIA = 0.95;
	static final double FIREBALL_LIQUID_INERTIA = 0.8;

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
	/** 這 tick 要擋的攻擊來自哪些生物(給掩體判斷)。 */
	private final List<Entity> sources = new ArrayList<>();
	/** 這 tick 要擋的攻擊各自何時到、從哪裡來(給來襲時間表；朝向與夾擊都讀它)。 */
	private final List<Incoming.Hit> hits = new ArrayList<>();
	private Vec3 lastEye;

	/** 這 tick 要不要擋。沒有盾牌時一律 false。 */
	public boolean update(Minecraft mc, long now) {
		LocalPlayer p = mc.player;
		arrowEta = Integer.MAX_VALUE;
		steepOverhead = false;
		onlyArrows = true;
		sources.clear();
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
			int drawEta = Math.max(0, Bow.FULL_DRAW - le.getTicksUsingItem());
			note(e, new Incoming.Hit(e.getId(), bow ? Incoming.Kind.ARROW : Incoming.Kind.HAZARD, drawEta, false).dodgeable(bow),
				e.position().subtract(p.position()));
			arrowEta = Math.min(arrowEta, drawEta);
			if (d < bestDraw) {
				bestDraw = d;
				faceAt = le.getEyePosition();
				source = Combat.id(e) + "_drawing";
			}
		}
		AABB me = p.getBoundingBox().inflate(NEAR_MISS);
		for (Entity e : Sense.now(mc).around(PROJECTILE_RANGE, ShieldGuard::blockable)) {
			if (((Projectile) e).getOwner() == p) continue;
			int eta = eta(e, me);
			if (eta < 0) continue;
			holdUntil = Math.max(holdUntil, now + eta + HOLD_AFTER_IMPACT);
			if (!(e instanceof AbstractArrow)) onlyArrows = false;
			Entity owner = ((Projectile) e).getOwner();
			Incoming.Kind kind = e instanceof AbstractHurtingProjectile ? Incoming.Kind.FIREBALL
				: e instanceof AbstractArrow ? Incoming.Kind.ARROW : Incoming.Kind.HAZARD;
			// 26.3 javap LivingEntity.applyItemBlocking 以 (projectile.pos - player.pos) 水平向量判盾，
			// 優先對齊投射物所在方位(極近中心時才退回反速度方向)
			Vec3 toProj = e.position().subtract(p.position());
			Vec3 dir = new Vec3(toProj.x, 0, toProj.z).lengthSqr() > 1e-4 ? toProj : e.getDeltaMovement().scale(-1);
			if (e instanceof AbstractHurtingProjectile
				&& CombatPolicy.isBlazeSteep(Math.hypot(toProj.x, toProj.z), e.getY() - p.getY())) {
				steepOverhead = true;
			}
			note(owner instanceof LivingEntity ? owner : null,
				new Incoming.Hit(owner == null ? -1 : owner.getId(), kind, eta, false).dodgeable(e instanceof AbstractArrow), dir);
			if (eta < arrowEta) {
				arrowEta = eta;
				Vec3 flatDir = new Vec3(dir.x, 0, dir.z);
				faceAt = flatDir.lengthSqr() > 1e-4
					? p.getEyePosition().add(flatDir.normalize().scale(4))
					: p.getEyePosition().subtract(e.getDeltaMovement().normalize().scale(4));
				source = Combat.id(e) + "_incoming";
			}
		}
		int soonest = Integer.MAX_VALUE;
		for (Blaze b : Sense.now(mc).around(Blaze.class, BlazeWatch.RANGE, Blaze::isAlive)) {
			if (b.distanceToSqr(p) < BLAZE_FIREBALL_MIN_DIST_SQR || !blazeWatch.shouldGuard(b, now) || !p.hasLineOfSight(b)) continue;
			holdUntil = Math.max(holdUntil, now + BLAZE_HOLD_SLACK);
			onlyArrows = false;
			int next = blazeWatch.nextShotIn(b, now);
			Vec3 toBlaze = b.position().subtract(p.position());
			if (CombatPolicy.isBlazeSteep(Math.hypot(toBlaze.x, toBlaze.z), b.getY() - p.getY())) {
				steepOverhead = true;
			}
			note(b, new Incoming.Hit(b.getId(), Incoming.Kind.FIREBALL, next >= 0 ? next : Incoming.NEVER, true), toBlaze);
			if (next >= 0) arrowEta = Math.min(arrowEta, next);
			if (next >= 0 && next < soonest) {
				soonest = next;
				faceAt = b.getEyePosition();
				source = "blaze_burst";
			}
		}
		if (threatNow()) dodgeable = onlyArrows;
		else if (now >= holdUntil) dodgeable = true;
		return now < holdUntil;
	}

	private void note(Entity from, Incoming.Hit hit, Vec3 direction) {
		if (from != null && !sources.contains(from)) sources.add(from);
		hits.add(hit.from(direction.x, direction.z));
	}

	/** 要擋的都是拉弓或已經射出的箭：可以改成側移閃開({@link Footwork})。 */
	public boolean dodgeable() {
		return dodgeable;
	}

	/** 這 tick 有看到要擋的攻擊(不是只靠 holdUntil 撐著)。 */
	public boolean threatNow() {
		for (Incoming.Hit h : hits) if (h.hasDirection()) return true;
		return false;
	}

	/** 這 tick 要擋的攻擊來自哪些生物。 */
	public List<Entity> sources() {
		return sources;
	}

	/** 要擋的方向超出安全格擋角：盾無法同時安全擋住全部。 */
	public boolean spread() {
		int known = 0;
		for (Incoming.Hit h : hits) if (h.hasDirection()) known++;
		return known >= 2 && !ShieldFacing.coversAll(hits);
	}

	/** 是否有高處烈焰使者或火球落在頭頂陡峭區內(站原地舉盾容易從頭頂後半側穿透)。 */
	public boolean steepOverhead() {
		return steepOverhead;
	}

	/** 目前要對準的位置：依 {@link ShieldFacing#choose} 選出能同時涵蓋全部或最致命威脅的朝向；沒有即時威脅時沿用上次位置。 */
	public Vec3 faceAt() {
		ShieldFacing.Choice choice = lastEye == null ? null : ShieldFacing.choose(hits);
		if (choice != null) return lastEye.add(choice.x() * 4, 0, choice.z() * 4);
		return faceAt;
	}

	/** 這 tick 要擋的攻擊各自何時到、從哪裡來：箭、火球、拉弓推算、烈焰使者的連射。 */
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
		hits.clear();
		sources.clear();
	}

	/** 撤退回血時也要判斷來箭，即使當下沒有盾。 */
	public static boolean incomingProjectile(Minecraft mc) {
		LocalPlayer player = mc.player;
		AABB target = player.getBoundingBox().inflate(NEAR_MISS);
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
		if (e instanceof AbstractHurtingProjectile) return e.getDeltaMovement().lengthSqr() > FIREBALL_MIN_SPEED_SQR;
		return e instanceof AbstractArrow && e.getDeltaMovement().lengthSqr() > ARROW_MIN_SPEED_SQR;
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
		if (e instanceof ShulkerBullet) return me.getCenter().distanceTo(e.position()) < BULLET_RANGE ? 1 : -1;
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

	/** 舉盾擋的做法(戰鬥與撤退共用)：對準這個 tick 要擋的來向({@link #faceAt})再舉盾。 */
	public void hold(Hands hands, Minecraft mc) {
		Vec3 at = faceAt();
		if (at != null) Moves.lookAt(mc.player, at);
		raise(hands, mc);
	}

	/** 舉盾：按住使用鍵對副手使用；主手正在使用物品(拉弓、吃東西等)時先取消，不然舉不起來。 */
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
