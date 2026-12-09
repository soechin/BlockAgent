package blockagent.game.world;

import blockagent.core.combat.Ballistics;
import blockagent.game.scan.Sense;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.EggItem;
import net.minecraft.world.item.EnderpearlItem;
import net.minecraft.world.item.ExperienceBottleItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.SnowballItem;
import net.minecraft.world.item.ThrowablePotionItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 投射物在世界裡怎麼飛(docs/SPEC.md S4.2n、S7.7)：物品對應哪一種彈道、射手速度、水，
 * 以及照 {@link Ballistics} 一步一步檢查先撞到方塊還是實體。射擊工具、戰鬥和守門員共用。
 */
public final class Projectiles {
	/** 模擬最多幾 tick。 */
	private static final int MAX_TICKS = 300;

	private Projectiles() {
	}

	/** 按一下就丟出去的物品(雪球、蛋、珍珠、噴濺/滯留藥水、經驗瓶)。 */
	public static boolean isThrowable(Item item) {
		return item instanceof SnowballItem || item instanceof EggItem || item instanceof EnderpearlItem
			|| item instanceof ThrowablePotionItem || item instanceof ExperienceBottleItem;
	}

	/** 丟擲物的彈道；不是丟擲物回 null。 */
	public static Ballistics.Model throwModel(Item item) {
		if (item instanceof ThrowablePotionItem) return Ballistics.POTION;
		if (item instanceof ExperienceBottleItem) return Ballistics.XP_BOTTLE;
		if (isThrowable(item)) return Ballistics.THROWN;
		return null;
	}

	/** 放開使用鍵時射出去的彈道：拉著的弓(依蓄力)、拉滿 10 tick 的三叉戟；其他回 null。 */
	public static Ballistics.Model releaseModel(Player p) {
		ItemStack s = p.getUseItem();
		if (s.getItem() instanceof BowItem) return Ballistics.ARROW.withSpeed(BowItem.getPowerForTime(p.getTicksUsingItem()) * Ballistics.FULL_BOW_SPEED);
		if (s.getItem() instanceof TridentItem && p.getTicksUsingItem() >= TridentItem.THROW_THRESHOLD_TIME) return Ballistics.TRIDENT;
		return null;
	}

	/** 按右鍵就會射出去的彈道：上好箭的弩、丟擲物；其他回 null。 */
	public static Ballistics.Model useModel(ItemStack s) {
		if (s.getItem() instanceof CrossbowItem && CrossbowItem.isCharged(s)) return Ballistics.CROSSBOW_ARROW;
		return throwModel(s.getItem());
	}

	/** 出手時原版會加上的射手速度(S4.2n)：這一 tick 的位移，在地上時不算垂直；坐在別人駕駛的載具上用載具的。 */
	public static Ballistics.Vel shooterVel(Player p) {
		Entity v = p.getVehicle();
		Entity mover = v != null && v.getControllingPassenger() != p ? v : p;
		return Ballistics.Vel.ofShooter(mover.getX() - mover.xo, mover.getY() - mover.yo, mover.getZ() - mover.zo, p.onGround());
	}

	/** 投射物生成的位置：眼睛往下 0.1 格。 */
	public static Vec3 origin(Player p) {
		return p.getEyePosition().subtract(0, 0.1, 0);
	}

	public static Ballistics.Water water(Level level) {
		return (x, y, z) -> level.getFluidState(BlockPos.containing(x, y, z)).is(FluidTags.WATER);
	}

	/** 從射手這裡打到 at 要用的視角；打不到回 null。 */
	public static Ballistics.Aim aim(Player p, Ballistics.Model m, Vec3 at, Ballistics.Vel shooter, boolean high) {
		Vec3 o = origin(p);
		return Ballistics.aim(m, o.x, o.y, o.z, at.x, at.y, at.z, shooter, high, water(p.level()));
	}

	/** 打會動的目標：瞄碰撞箱中心，依目標最近一 tick 的水平移動加上飛行時間的前置量(垂直方向的跳、掉太難猜)。 */
	public static Ballistics.Aim aimAt(Player p, Ballistics.Model m, Entity target, Ballistics.Vel shooter, boolean high) {
		Vec3 center = target.getBoundingBox().getCenter();
		Vec3 vel = target.position().subtract(target.xo, target.yo, target.zo);
		Vec3 predicted = center;
		Ballistics.Aim sol = null;
		for (int i = 0; i < 3; i++) {
			sol = aim(p, m, predicted, shooter, high);
			if (sol == null) return null;
			predicted = center.add(vel.x * sol.ticks(), 0, vel.z * sol.ticks());
		}
		return sol;
	}

	/**
	 * 投射物會打到什麼。entity 和 block 最多一個不是 null；都是 null 表示飛完都沒碰到(at 是最後的位置)。
	 * face 是撞到方塊的那一面。
	 */
	public record Hit(Entity entity, BlockPos block, Direction face, Vec3 at, int ticks) {
	}

	/** 照這個視角從射手這裡射出去，第一個碰到的實體或方塊。 */
	public static Hit trace(Player p, Ballistics.Model m, float yRot, float xRot, Ballistics.Vel shooter) {
		Vec3 o = origin(p);
		return trace(p.level(), p, m, o, Ballistics.launch(m, yRot, xRot, shooter));
	}

	/**
	 * 一步一步模擬：先看這一步有沒有撞到方塊(縮短到撞牆點)，再看這一段碰到哪個實體(生物、盔甲座、物品展示框、畫、終界水晶)。
	 * 受保護的生物碰撞箱放寬 0.6 格，其他 0.3 格(S7.7)。
	 */
	public static Hit trace(Level level, Entity shooter, Ballistics.Model m, Vec3 from, double[] v) {
		var f = new Ballistics.Flight(m, from.x, from.y, from.z, v, water(level));
		for (int t = 0; t < MAX_TICKS; t++) {
			f.step();
			Vec3 a = new Vec3(f.px, f.py, f.pz), b = new Vec3(f.x, f.y, f.z);
			if (!level.isLoaded(BlockPos.containing(b))) return new Hit(null, null, null, a, f.ticks);
			BlockHitResult bh = level.clip(new ClipContext(a, b, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, shooter));
			boolean hitBlock = bh.getType() != HitResult.Type.MISS;
			Vec3 end = hitBlock ? bh.getLocation() : b;
			Entity first = null;
			double best = Double.MAX_VALUE;
			for (Entity e : Sense.live(level, shooter, new AABB(a, end).inflate(1.5), Projectiles::hittable)) {
				if (e == shooter.getVehicle()) continue;
				AABB box = e.getBoundingBox().inflate(RuleGuard.isProtectedEntity(e) ? 0.6 : 0.3);
				var hit = box.contains(a) ? java.util.Optional.of(a) : box.clip(a, end);
				if (hit.isPresent() && hit.get().distanceToSqr(a) < best) {
					best = hit.get().distanceToSqr(a);
					first = e;
				}
			}
			if (first != null) return new Hit(first, null, null, a.add(end.subtract(a).normalize().scale(Math.sqrt(best))), f.ticks);
			if (hitBlock) return new Hit(null, bh.getBlockPos(), bh.getDirection(), end, f.ticks);
			if (f.y < level.getMinY() - 64) return new Hit(null, null, null, b, f.ticks);
		}
		return new Hit(null, null, null, new Vec3(f.x, f.y, f.z), f.ticks);
	}

	private static boolean hittable(Entity e) {
		if (!e.isAlive() || e.isSpectator()) return false;
		return e instanceof LivingEntity || e instanceof HangingEntity || e instanceof EndCrystal;
	}
}
