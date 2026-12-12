package blockagent.game.tasks;

import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static blockagent.game.tasks.Blank.blank;
import static blockagent.game.tasks.Blank.set;

/** {@link FakeClient} 的實體：生物、掉落物、對生物按右鍵與攻擊。時序的依據見 {@link FakeClient}。 */
final class FakeEntities {
	private final FakeClient c;

	private int entityIds;
	/** 被擊退、還在滑的生物與剩下的水平速度。 */
	private final Map<Entity, Vec3> knocked = new HashMap<>();
	private final Map<Integer, java.util.function.Consumer<ItemStack>> usedEffects = new HashMap<>();
	private final List<EntityUse> entityUses = new ArrayList<>();
	private final Map<Integer, java.util.function.Consumer<ItemStack>> attackedEffects = new HashMap<>();

	/** 對實體按右鍵的那一下：到伺服器的 tick、對象、送出當下手上的東西。 */
	private record EntityUse(long arrives, Entity target, ItemStack held, boolean attack) {}

	FakeEntities(FakeClient c) {
		this.c = c;
	}

	/** 地上的掉落物各在哪一格。 */
	public List<BlockPos> dropsOnGround() {
		return c.world.entities.stream().filter(e -> e instanceof Drop).map(Entity::blockPosition).toList();
	}

	/** 伺服器在這一格生成掉落物：落在正下方第一個不是空氣的方塊上，客戶端同一 tick 看到。 */
	public void dropAt(ItemStack stack, BlockPos pos) {
		Drop drop = blank(Drop.class);
		drop.stack = stack;
		drop.born = c.harness.tick;
		number(drop);
		set(Entity.class, drop, "onGround", true);
		BlockPos rest = pos;
		while (rest.getY() > c.level.getMinY() && c.blocks.serverBlock(rest.below()).isAir()) rest = rest.below();
		Vec3 center = Vec3.atBottomCenterOf(rest);
		set(Entity.class, drop, "position", center);
		set(Entity.class, drop, "blockPosition", rest);
		set(Entity.class, drop, "bb", new AABB(center.x - 0.125, center.y, center.z - 0.125, center.x + 0.125, center.y + 0.25, center.z + 0.125));
		appear(drop);
	}

	/** 伺服器生成一隻這種生物(走原版的建構式，狀態之後用原版的方法改)，客戶端同一 tick 看到。 */
	public <T extends Entity> T spawn(EntityType<T> type, double x, double y, double z) {
		T entity = type.create(c.level, net.minecraft.world.entity.EntitySpawnReason.LOAD);
		number(entity);
		entity.setPos(x, y, z);
		appear(entity);
		return entity;
	}

	/** 對這隻生物按右鍵的那一下到伺服器時要發生什麼(參數是送出當下手上的東西)；沒設定就什麼都不發生。 */
	public void whenUsed(Entity target, java.util.function.Consumer<ItemStack> effect) {
		usedEffects.put(target.getId(), effect);
	}

	/** 打這隻生物的那一下到伺服器時要發生什麼(參數是送出當下手上的東西)；沒設定就什麼都不發生。 */
	public void whenAttacked(Entity target, java.util.function.Consumer<ItemStack> effect) {
		attackedEffects.put(target.getId(), effect);
	}

	/** 伺服器把這個實體移到這裡(腳底)，客戶端同一 tick 看到。生物不會自己動，要動由測試每個 tick 來移。 */
	public void move(Entity entity, double x, double y, double z) {
		entity.setPos(x, y, z);
	}

	/**
	 * 這隻生物每個 tick 往 {@code to} 走 {@code step} 格(水平)，帶著原版的方塊碰撞，並面向前進的方向；被擋住就繞路({@link FakeRoutes})，
	 * 不會開門、不跳、不被別的生物擋住。
	 * 原版生物的走路速度：加速度是(速度屬性 × 目標的速度倍率)²，摩擦 0.546，穩定後每 tick 走那個平方 × 0.98 ÷ 0.454 格
	 * (javap 26.3 {@code MoveControl.tick} 把速度同時設成 {@code speed} 與前進量；殭屍 0.23 約 0.114 格，被食物吸引的羊 0.23 × 1.1 約 0.138 格)。
	 */
	void walkToward(Entity mob, Vec3 to, double step) {
		List<Vec3> route = c.routes.route(mob, to, false);
		if (route == null) return;
		Vec3 stop = route.get(0);
		Vec3 gap = new Vec3(stop.x - mob.getX(), 0, stop.z - mob.getZ());
		if (gap.lengthSqr() < 1e-6) return;
		Vec3 want = gap.normalize().scale(Math.min(step, gap.length()));
		Vec3 moved = Entity.collideBoundingBox((Entity) null, want, mob.getBoundingBox(), c.level, List.of());
		mob.setPos(mob.getX() + moved.x, mob.getY(), mob.getZ() + moved.z);
		mob.setYRot((float) Math.toDegrees(Math.atan2(-gap.x, gap.z)));
	}

	/**
	 * 這隻生物追著玩家打：每個 tick 往玩家走 {@code step} 格，水平距離在 {@code reach} 內就停下，每 {@code cooldown} 個 tick 打一下。
	 * 原版近戰是 20 tick 一下({@code MeleeAttackGoal})。
	 */
	void chases(Entity mob, double step, double reach, float damage, int cooldown) {
		long[] next = {0};
		c.eachTick(() -> {
			if (!mob.isAlive() || c.player.getHealth() <= 0) return;
			double gap = Math.hypot(c.player.getX() - mob.getX(), c.player.getZ() - mob.getZ());
			if (gap > reach) {
				walkToward(mob, c.player.position(), step);
			} else if (c.harness.tick >= next[0]) {
				next[0] = c.harness.tick + cooldown;
				hurt(mob, damage);
			}
		});
	}

	/**
	 * 這隻生物被玩家手上的食物吸引：玩家在 10 格內(速度屬性 {@code TEMPT_RANGE} 的預設值)而且主手是 {@code food}，就每個 tick 往玩家走
	 * {@code step} 格，走到 2.5 格內停下(javap 26.3 {@code TemptGoal} 的 {@code DEFAULT_STOP_DISTANCE})。
	 */
	void tempted(Entity mob, java.util.function.Predicate<ItemStack> food, double step) {
		c.eachTick(() -> {
			if (!mob.isAlive() || !food.test(c.inventory.getSelectedItem())) return;
			double gap = mob.position().distanceTo(c.player.position());
			if (gap <= 10 && gap > 2.5) walkToward(mob, c.player.position(), step);
		});
	}

	/** 伺服器判定這隻生物打中玩家：扣血(不算護甲與盾)，客戶端同一 tick 看到受傷。 */
	void hurt(Entity by, float amount) {
		FakePlayer player = (FakePlayer) c.player;
		player.health = Math.max(0, player.health - amount);
		player.hurtTime = 10;
		player.hurtDuration = 10;
		var type = net.minecraft.core.Holder.direct(new net.minecraft.world.damagesource.DamageType("mob", 0.1f));
		set(LivingEntity.class, player, "lastDamageSource", new net.minecraft.world.damagesource.DamageSource(type, by));
		set(LivingEntity.class, player, "lastDamageStamp", c.level.getGameTime());
		c.hits.add("t" + c.harness.tick + " " + EntityType.getKey(by.getType()).getPath() + " hits " + amount);
	}

	/** 伺服器移除這個實體。 */
	public void remove(Entity entity) {
		c.world.entities.remove(entity);
		entity.setRemoved(Entity.RemovalReason.DISCARDED);
	}

	/** 客戶端收到新實體：照 {@code ClientLevelMixin} 通知所有權追蹤。 */
	void appear(Entity entity) {
		c.world.entities.add(entity);
		c.harness.kit.tracker.onEntityLoad(entity);
	}

	InteractionResult interact(Entity target) {
		ItemStack held = c.inventory.getSelectedItem().copy();
		c.sent.add("t" + c.harness.tick + " interact " + EntityType.getKey(target.getType()).getPath() + " with " + blockagent.game.Inv.id(held));
		entityUses.add(new EntityUse(c.harness.tick + c.serverDelay, target, held, false));
		return c.player.interactOn(target, InteractionHand.MAIN_HAND, target.position());
	}

	/** 照 {@code MultiPlayerGameMode.attack}：送出攻擊，蓄力歸零({@code Player.attack} 結尾的 {@code resetAttackStrengthTicker})。 */
	void attack(Entity target) {
		ItemStack held = c.inventory.getSelectedItem().copy();
		c.sent.add("t" + c.harness.tick + " attack " + EntityType.getKey(target.getType()).getPath() + " with " + blockagent.game.Inv.id(held));
		entityUses.add(new EntityUse(c.harness.tick + c.serverDelay, target, held, true));
		set(LivingEntity.class, c.player, "attackStrengthTicker", 0);
	}

	void tickUses() {
		for (EntityUse use : List.copyOf(entityUses)) {
			if (use.arrives() > c.harness.tick) continue;
			entityUses.remove(use);
			var effect = (use.attack() ? attackedEffects : usedEffects).get(use.target().getId());
			if (effect != null && use.target().isAlive()) effect.accept(use.held());
			if (use.attack() && use.target() instanceof LivingEntity && use.target().isAlive()) knockBack(use.target());
		}
		slide();
	}

	/**
	 * 被玩家打中的生物往遠離玩家的方向得到 0.4 的水平速度(原版受傷時的擊退力道；{@code LivingEntity.knockback} 把原速度減半再加上去，
	 * 這裡的生物本來沒有速度)。擊退抗性、衝刺攻擊多出來的擊退都沒有。
	 */
	private void knockBack(Entity target) {
		Vec3 away = new Vec3(target.getX() - c.player.getX(), 0, target.getZ() - c.player.getZ());
		if (away.lengthSqr() < 1e-6) return;
		knocked.put(target, away.normalize().scale(0.4));
	}

	/** 被擊退的生物每個 tick 照剩下的速度滑動(帶方塊碰撞)，速度乘地面摩擦 0.546，總共約 0.88 格。 */
	private void slide() {
		for (Entity mob : List.copyOf(knocked.keySet())) {
			Vec3 v = knocked.get(mob);
			if (!mob.isAlive() || v.lengthSqr() < 1e-4) {
				knocked.remove(mob);
				continue;
			}
			Vec3 moved = Entity.collideBoundingBox((Entity) null, v, mob.getBoundingBox(), c.level, List.of());
			mob.setPos(mob.getX() + moved.x, mob.getY(), mob.getZ() + moved.z);
			knocked.put(mob, v.scale(0.546));
		}
	}

	/** 掉落物出現 10 tick 後，玩家的包圍盒往外水平 1 格、上下 0.5 格碰到就撿起來。 */
	void tickDrops() {
		List<Entity> all = c.world.entities;
		AABB touch = c.player.getBoundingBox().inflate(1, 0.5, 1);
		for (Entity e : List.copyOf(all)) {
			if (!(e instanceof Drop drop)) continue;
			drop.tickCount = (int) (c.harness.tick - drop.born);
			if (drop.tickCount < 10 || !touch.intersects(drop.getBoundingBox())) continue;
			c.harness.kit.tracker.onTakeItem(drop.getId(), c.player.getId(), drop.stack.getCount());
			all.remove(drop);
			set(Entity.class, drop, "removalReason", Entity.RemovalReason.DISCARDED);
			c.receive(drop.stack.getItem(), drop.stack.getCount());
		}
	}

	/** 略過建構式的實體沒有編號，原版讀編號時會丟例外。 */
	void number(Entity entity) {
		entity.setId(++entityIds);
	}

	/** 地上的掉落物：出現時就落在被挖掉那一格正下方第一個不是空氣的方塊上，之後不會動。 */
	static class Drop extends ItemEntity {
		ItemStack stack;
		long born;

		Drop() {
			super((EntityType<? extends ItemEntity>) null, (Level) null);
		}

		@Override
		public ItemStack getItem() {
			return stack;
		}
	}
}
