package blockagent.game.combat;

import blockagent.core.CombatPolicy;
import blockagent.game.UseKey;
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
import net.minecraft.world.entity.projectile.hurtingprojectile.SmallFireball;
import net.minecraft.world.entity.projectile.hurtingprojectile.AbstractHurtingProjectile;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 盾牌守備(docs/SPEC.md S9.1b、docs/REVIEW.md R1)：每 tick 看有沒有遠程怪在拉弓、有沒有箭或火球正飛過來，
 * 決定這 tick 要不要舉盾、該面向哪裡。
 * <ul>
 *   <li>16 格內看得到自己的遠程怪拉弓 10 tick 以上才開始擋(骷髏 20 tick 放箭、盾要舉 5 tick 生效，再留伺服器延遲；太早停步在多隻射手錯開射擊時會完全走不近)。</li>
 *   <li>放箭之後盾牌照樣舉著，直到箭飛到({@link CombatPolicy#shieldHoldTicks})；不會在箭還在空中時收盾。</li>
 *   <li>24 格內有不是自己射的箭、三叉戟、火球或界伏蚌子彈，預測 10 tick 內會進到自己的碰撞箱，也要擋。</li>
 *   <li>看得到自己的烈焰使者快要射或正在射({@link BlazeWatch})：第一發前 8 tick 舉起，舉到熄火。</li>
 *   <li>盾擋得住視線左右各 90 度(原版 horizontal_blocking_angle)。要擋的方向都在 160 度內就面向它們中間({@link #faceAt()})；
 *   相差超過 160 度({@link #spread()})擋不住兩邊，交給呼叫的人找掩體。</li>
 * </ul>
 * 只做判斷和舉盾；停下移動交給呼叫的人(Baritone 走路時會轉視角，盾就沒對著射手了)。
 */
public final class ShieldGuard {
	private static final double DRAW_RANGE = 16;
	private static final double PROJECTILE_RANGE = 24;
	private static final int DRAW_TICKS = 10;
	private static final int PREDICT_TICKS = 10;
	/** 烈焰使者在這個距離內連射時來不及看火球的線閃，只能舉盾。 */
	private static final double DODGE_BLAZE_RANGE = 6;

	private long holdUntil = Long.MIN_VALUE;
	private Vec3 faceAt;
	/** 最快會到的那支箭還要幾 tick；沒有來箭是 Integer.MAX_VALUE。 */
	private int arrowEta = Integer.MAX_VALUE;
	private String source = "";
	/** 有烈焰使者正在連射或快射了：這段時間不能放盾去砍。 */
	private boolean burst;
	/**
	 * 這次要擋的都是骷髏一類拉弓、已經射出的箭或小火球(直線飛、不追人，跑得開)，烈焰使者連射也在 6 格外。這 tick 沒看到新的攻擊、
	 * 只是還在 holdUntil 裡時沿用上一次的判斷。
	 */
	private boolean dodgeable = true;
	private boolean onlyArrows;
	/** 這 tick 要擋的攻擊來自哪些生物、從哪個方向來(給掩體和夾擊判斷)。 */
	private final List<Entity> sources = new ArrayList<>();
	private final List<Vec3> directions = new ArrayList<>();
	private Vec3 lastEye;

	/** 這 tick 要不要擋。沒有盾牌時一律 false。 */
	public boolean update(Minecraft mc, long now) {
		LocalPlayer p = mc.player;
		arrowEta = Integer.MAX_VALUE;
		burst = false;
		onlyArrows = true;
		sources.clear();
		directions.clear();
		lastEye = p.getEyePosition();
		if (!hasShield(p)) {
			holdUntil = Long.MIN_VALUE;
			return false;
		}
		double bestDraw = Double.MAX_VALUE;
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(DRAW_RANGE), ShieldGuard::drawingShooter)) {
			LivingEntity le = (LivingEntity) e;
			double d = e.distanceTo(p);
			if (d > DRAW_RANGE || le.getTicksUsingItem() < DRAW_TICKS || !p.hasLineOfSight(e)) continue;
			holdUntil = Math.max(holdUntil, now + CombatPolicy.shieldHoldTicks(d));
			if (!(le.getUseItem().getItem() instanceof BowItem)) onlyArrows = false;
			note(e, e.position().subtract(p.position()));
			// 骷髏拉滿 20 tick 放箭：推算還有幾 tick
			arrowEta = Math.min(arrowEta, Math.max(0, 20 - le.getTicksUsingItem()));
			if (d < bestDraw) {
				bestDraw = d;
				faceAt = le.getEyePosition();
				source = Combat.id(e) + "_drawing";
			}
		}
		AABB me = p.getBoundingBox().inflate(0.5);
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(PROJECTILE_RANGE), ShieldGuard::blockable)) {
			if (((Projectile) e).getOwner() == p) continue;
			int eta = eta(e, me);
			if (eta < 0) continue;
			holdUntil = Math.max(holdUntil, now + eta + 3);
			if (!(e instanceof AbstractArrow || e instanceof SmallFireball)) onlyArrows = false;
			Entity owner = ((Projectile) e).getOwner();
			note(owner instanceof LivingEntity ? owner : null, e.getDeltaMovement().scale(-1));
			if (eta < arrowEta) {
				arrowEta = eta;
				// 面向箭飛來的方向(反著速度往回看)，比面向射手更準：射手可能已經換位置了
				faceAt = p.getEyePosition().subtract(e.getDeltaMovement().normalize().scale(4));
				source = Combat.id(e) + "_incoming";
			}
		}
		var agent = blockagent.game.Agent.get();
		if (agent != null) {
			int soonest = Integer.MAX_VALUE;
			for (Blaze b : mc.level.getEntitiesOfClass(Blaze.class, p.getBoundingBox().inflate(BlazeWatch.RANGE), Blaze::isAlive)) {
				if (!agent.blazeWatch.shouldGuard(b, now) || !p.hasLineOfSight(b)) continue;
				holdUntil = Math.max(holdUntil, now + 2);
				burst = true;
				// 小火球一開始飛得慢(每 tick 加速 0.1、阻力 0.95，6 格約 11 tick 才到)，飛出來再閃來得及；太近才只能擋
				if (b.distanceTo(p) < DODGE_BLAZE_RANGE) onlyArrows = false;
				note(b, b.position().subtract(p.position()));
				int next = agent.blazeWatch.nextShotIn(b, now);
				if (next >= 0) arrowEta = Math.min(arrowEta, next);
				// 烈焰使者連射時盾優先對著牠：火球一定讓人著火，比箭傷得多
				if (next >= 0 && next < soonest) {
					soonest = next;
					faceAt = b.getEyePosition();
					source = "blaze_burst";
				}
			}
		}
		if (!directions.isEmpty()) dodgeable = onlyArrows;
		else if (now >= holdUntil) dodgeable = true;
		return now < holdUntil;
	}

	private void note(Entity from, Vec3 direction) {
		if (from != null && !sources.contains(from)) sources.add(from);
		Vec3 flat = new Vec3(direction.x, 0, direction.z);
		if (flat.lengthSqr() > 1e-4) directions.add(flat.normalize());
	}

	/** 要擋的都是拉弓或已經射出的箭：可以改成側移閃開({@link Footwork})。 */
	public boolean dodgeable() {
		return dodgeable;
	}

	/** 這 tick 有看到要擋的攻擊(不是只靠 holdUntil 撐著)。 */
	public boolean threatNow() {
		return !directions.isEmpty();
	}

	/** 這 tick 要擋的攻擊來自哪些生物。 */
	public List<Entity> sources() {
		return sources;
	}

	/** 要擋的方向相差超過 160 度：盾(左右各 90 度)擋不住兩邊。 */
	public boolean spread() {
		return directions.size() >= 2 && bisector(directions) == null;
	}

	/**
	 * 能同時擋住這些方向的面向：每個方向離它都不超過 80 度(盾是 90 度，留 10 度)。找不到回傳 null。
	 * 方向是水平單位向量(從自己指向攻擊來源)。
	 */
	public static Vec3 bisector(List<Vec3> dirs) {
		if (dirs.isEmpty()) return null;
		Vec3 best = null;
		double bestWorst = -2;
		// 候選：每一對方向的中線，以及每個方向本身
		List<Vec3> candidates = new ArrayList<>(dirs);
		for (int i = 0; i < dirs.size(); i++) {
			for (int j = i + 1; j < dirs.size(); j++) {
				Vec3 sum = dirs.get(i).add(dirs.get(j));
				if (sum.lengthSqr() > 1e-6) candidates.add(sum.normalize());
			}
		}
		for (Vec3 c : candidates) {
			double worst = 2;
			for (Vec3 d : dirs) worst = Math.min(worst, c.dot(d));
			if (worst > bestWorst) {
				bestWorst = worst;
				best = c;
			}
		}
		return bestWorst >= 0.17 ? best : null;
	}

	/** 目前要對準的位置：要擋的方向不只一個而且都擋得住時，對準它們中間；否則是最急的那一個(射手的眼睛或箭的來向)。 */
	public Vec3 faceAt() {
		if (directions.size() >= 2 && lastEye != null) {
			Vec3 mid = bisector(directions);
			if (mid != null) return lastEye.add(mid.scale(4));
		}
		return faceAt;
	}

	/** 要擋的攻擊最快還要幾 tick 打到(箭、火球、拉弓推算、烈焰使者下一發)；沒有回傳 Integer.MAX_VALUE。 */
	public int impactIn() {
		return arrowEta;
	}

	/**
	 * 最快的那一下 6 tick 內就到(箭、拉弓推算、火球)，或烈焰使者正在連射：不能放盾去砍。
	 * 砍完再舉盾要 5 tick 才生效，再留 1 tick 延遲(2026-11-29：骷髏 3 格內拉弓時放盾砍一下，盾還沒生效就中箭)。
	 */
	public boolean arrowImminent() {
		return arrowEta <= 6 || burst;
	}

	/** 若要先放箭，至少保留盾牌的 5 tick 預熱時間。 */
	public boolean canFireBeforeBlocking() {
		return arrowEta > 5 && !burst;
	}

	/** 給紀錄看的原因，例如 {@code skeleton_drawing}、{@code arrow_incoming}。 */
	public String source() {
		return source;
	}

	public void reset() {
		holdUntil = Long.MIN_VALUE;
		faceAt = null;
		arrowEta = Integer.MAX_VALUE;
	}

	/** 撤退回血時也要判斷來箭，即使當下沒有盾。 */
	public static boolean incomingProjectile(Minecraft mc) {
		LocalPlayer player = mc.player;
		AABB target = player.getBoundingBox().inflate(0.5);
		for (Entity projectile : mc.level.getEntities(player, player.getBoundingBox().inflate(PROJECTILE_RANGE), ShieldGuard::blockable)) {
			if (((Projectile) projectile).getOwner() != player && eta(projectile, target) >= 0) return true;
		}
		return false;
	}

	/** 正在拉弓、拉弩或舉三叉戟的敵對遠程生物(女巫的「使用中」是在喝藥水，不算)。 */
	private static boolean drawingShooter(Entity e) {
		return e instanceof LivingEntity le && e instanceof Enemy && e.isAlive() && !(e instanceof Witch)
			&& le.isUsingItem() && Threats.ranged(e);
	}

	/** 盾牌擋得住的投射物：箭、三叉戟、火球、風彈，以及飛得慢的界伏蚌子彈。 */
	private static boolean blockable(Entity e) {
		if (!e.isAlive()) return false;
		if (e instanceof ShulkerBullet) return true;
		return (e instanceof AbstractArrow || e instanceof AbstractHurtingProjectile) && e.getDeltaMovement().lengthSqr() > 0.09;
	}

	/** 預測幾 tick 後會碰到自己；不會碰到回傳 -1。箭有重力和阻力，火球直線飛。 */
	private static int eta(Entity e, AABB me) {
		// 界伏蚌子彈會轉彎追人，直線預測不準：4 格內就當成馬上到
		if (e instanceof ShulkerBullet) return me.getCenter().distanceTo(e.position()) < 4 ? 1 : -1;
		Vec3 pos = e.position();
		Vec3 v = e.getDeltaMovement();
		boolean gravity = e instanceof AbstractArrow;
		for (int t = 1; t <= PREDICT_TICKS; t++) {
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
	 * 若有盾牌擋不住的遠程怪看得到自己，或有其他看得到自己的遠程怪在側面／背後，停步只會露背挨打，改繼續跑。
	 */
	public static boolean canSafelyStop(Minecraft mc, Entity attacker, Vec3 faceAt) {
		LocalPlayer p = mc.player;
		if (faceAt == null) return true;
		double faceDx = faceAt.x - p.getX(), faceDz = faceAt.z - p.getZ();
		List<double[]> offsets = new ArrayList<>();
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(DRAW_RANGE), x -> Threats.isThreat(x, p, attacker))) {
			if (e.distanceTo(p) > DRAW_RANGE || Threats.kind(e, false, p, attacker) != Threats.Kind.RANGED || !p.hasLineOfSight(e)) continue;
			if (!Threats.shieldBlocks(e)) return false;
			offsets.add(new double[]{e.getX() - p.getX(), e.getZ() - p.getZ()});
		}
		return CombatPolicy.canSafelyStopToShield(faceDx, faceDz, offsets);
	}

	/** 舉盾：按住使用鍵對副手使用；主手正在使用物品(拉弓、吃東西等)時先取消，不然舉不起來(H8)。 */
	public static void raise(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (!hasShield(p)) return;
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.MAIN_HAND) UseKey.cancelUse(mc);
		if (p.isUsingItem()) {
			if (p.getUsedItemHand() == InteractionHand.OFF_HAND) UseKey.holdOff(mc);
			return;
		}
		UseKey.startUsing(mc, InteractionHand.OFF_HAND);
	}

	/** 放下盾牌(沒在舉就只放開使用鍵)。 */
	public static void lower(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND) {
			mc.options.keyUse.setDown(false);
			mc.gameMode.releaseUsingItem(p);
		} else if (!p.isUsingItem() && mc.options.keyUse.isDown()) {
			mc.options.keyUse.setDown(false);
		}
	}
}
