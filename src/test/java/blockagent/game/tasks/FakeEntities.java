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
