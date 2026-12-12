package blockagent.game.tasks;

import blockagent.game.Inv;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static blockagent.game.tasks.Blank.get;
import static blockagent.game.tasks.Blank.set;

/**
 * {@link FakeClient} 的射擊：玩家舉盾(右鍵用手上有 {@code BLOCKS_ATTACKS} 的東西)、拿弓的生物照原版拉弓放箭、箭照原版飛行與打中玩家。
 * 依據都是 javap 26.3：
 * <ul>
 * <li>玩家用物品：客戶端照 {@code Item.use} 開始用({@code startUsingItem})，每個 tick 剩餘時間減一({@code LivingEntity.updatingUsingItem})；
 *     使用鍵沒按著就送出放開({@code Minecraft.handleKeybinds} 呼叫 {@code releaseUsingItem})。開始與放開都在 {@link FakeClient#serverDelay}
 *     個 tick 後到伺服器，伺服器上的玩家從那時起舉著或放下。</li>
 * <li>拉弓的生物照 {@code RangedBowAttackGoal}(骷髏的參數：拉滿 20 tick 才放、射完隔 {@code attackIntervalMin} tick 再拉；
 *     一般難度 40、困難 20，{@code AbstractSkeleton.getAttackInterval})：看得到玩家就拉弓、拉滿就放；看不到超過 60 tick 就收弓。
 *     拉弓中的樣子(使用旗標、手上的弓、剩餘時間)客戶端同一 tick 看到。生物不走動、不繞圈(原版會邊射邊橫移)。</li>
 * <li>放箭照 {@code AbstractSkeleton.performRangedAttack}：箭從牠眼睛下方 0.1 格出發({@code Arrow(Level, LivingEntity, …)})，
 *     瞄準玩家身高 1/3 處、仰角加上水平距離的 0.2 倍，初速 1.6。原版還有隨機偏差(一般難度 {@code 14 − 2 × 4})與基礎傷害的隨機部分
 *     ({@code setBaseDamageFromMob}：拉力 × 2 加上 {@code triangle(難度 × 0.11, 0.57425)})，這裡偏差取 0、隨機部分取中間值。</li>
 * <li>箭每 tick 照 {@code AbstractArrow.tick}：沿速度移動(路上碰到方塊就停下、消失；玩家的包圍盒往外 0.3 格碰到就打中)，
 *     之後速度乘空氣阻力 0.99、再減重力 0.05。打中扣 {@code ceil(速度 × 基礎傷害)} 點血({@code onHitEntity}，暴擊與擊退沒有做)，
 *     伺服器上的玩家舉盾滿 {@code blockDelayTicks} 而且箭從盾的那一面來({@code LivingEntity.applyItemBlocking} 的角度，
 *     伺服器以玩家送來的視角當頭的朝向)，就照盾的 {@code resolveBlockedDamage} 擋掉。擋下或打中的箭都消失(原版會彈開或插在身上)。
 *     箭只打玩家，不打別的生物。</li>
 * </ul>
 */
final class FakeShooting {
	/** 弓拉滿的 tick 數(原版 {@code RangedBowAttackGoal} 在 {@code getTicksUsingItem() >= 20} 時放箭)。 */
	private static final int FULL_DRAW = 20;
	/** 看不到目標超過這麼久就收弓({@code RangedBowAttackGoal} 的 {@code seeTime < -60})。 */
	private static final int LOST_SIGHT = -60;

	private final FakeClient c;
	private final List<Archer> archers = new ArrayList<>();
	private final Map<AbstractArrow, Double> arrows = new HashMap<>();
	/** 送往伺服器的舉起與放下：到達的 tick 與是不是舉起。 */
	private final List<long[]> useChanges = new ArrayList<>();
	/** 伺服器上的玩家從哪個 tick 開始舉著；沒舉著是 null。 */
	private Long serverUseSince;

	/** 一隻拉弓的生物與牠的 {@code RangedBowAttackGoal} 狀態。 */
	private static final class Archer {
		final Mob mob;
		final int interval;
		int seeTime;
		int attackTime = -1;

		Archer(Mob mob, int interval) {
			this.mob = mob;
			this.interval = interval;
		}
	}

	FakeShooting(FakeClient c) {
		this.c = c;
	}

	// ---- 玩家用物品 ----

	/** 客戶端按右鍵用手上的東西：照原版 {@code Item.use} 開始用，並把這一下送給伺服器。 */
	InteractionResult useItem(InteractionHand hand) {
		ItemStack held = c.player.getItemInHand(hand);
		c.sent.add("t" + c.harness.tick + " use_item " + Inv.id(held) + " " + hand);
		InteractionResult result = held.use(c.level, c.player, hand);
		if (c.player.isUsingItem()) useChanges.add(new long[]{c.harness.tick + c.serverDelay, 1});
		return result;
	}

	/** 客戶端放開正在用的東西({@code MultiPlayerGameMode.releaseUsingItem})。 */
	void releaseUsingItem() {
		c.sent.add("t" + c.harness.tick + " release_use");
		useChanges.add(new long[]{c.harness.tick + c.serverDelay, 0});
		c.player.releaseUsingItem();
	}

	/** 這一 tick 的使用：剩餘時間減一，使用鍵沒按著就放開(都在任務之前，與原版的客戶端 tick 相同)。 */
	void tickPlayer() {
		var player = c.player;
		if (player.isUsingItem()) {
			set(LivingEntity.class, player, "useItemRemaining", player.getUseItemRemainingTicks() - 1);
			if (!c.mc.options.keyUse.isDown()) c.mc.gameMode.releaseUsingItem(player);
		}
		for (long[] change : List.copyOf(useChanges)) {
			if (change[0] > c.harness.tick) continue;
			useChanges.remove(change);
			serverUseSince = change[1] == 1 ? Long.valueOf(change[0]) : null;
		}
	}

	// ---- 拉弓的生物 ----

	/** 這隻生物(手上要有弓)照原版的拉弓節奏射玩家；{@code interval} 是射完到再拉弓的 tick 數。 */
	void archer(Mob mob, int interval) {
		archers.add(new Archer(mob, interval));
	}

	void tickArchers() {
		for (Archer a : archers) {
			Mob mob = a.mob;
			if (!mob.isAlive() || c.player.getHealth() <= 0) continue;
			if (mob.isUsingItem()) set(LivingEntity.class, mob, "useItemRemaining", mob.getUseItemRemainingTicks() - 1);
			boolean seeing = mob.hasLineOfSight(c.player);
			if (seeing != a.seeTime > 0) a.seeTime = 0;
			a.seeTime += seeing ? 1 : -1;
			if (mob.isUsingItem()) {
				if (!seeing && a.seeTime < LOST_SIGHT) {
					draw(mob, false);
				} else if (seeing && mob.getTicksUsingItem() >= FULL_DRAW) {
					float power = BowItem.getPowerForTime(mob.getTicksUsingItem());
					draw(mob, false);
					shoot(mob, power);
					a.attackTime = a.interval;
				}
			} else if (--a.attackTime <= 0 && a.seeTime >= LOST_SIGHT) {
				draw(mob, true);
			}
		}
	}

	/** 生物開始或停止拉弓：原版的伺服器改使用旗標(同步給客戶端)，用的東西與剩餘時間跟著設好。 */
	@SuppressWarnings("unchecked")
	private static void draw(Mob mob, boolean start) {
		var flags = (EntityDataAccessor<Byte>) get(LivingEntity.class, null, "DATA_LIVING_ENTITY_FLAGS");
		if (start) {
			mob.startUsingItem(InteractionHand.MAIN_HAND);
			mob.getEntityData().set(flags, (byte) 1);
		} else {
			mob.getEntityData().set(flags, (byte) 0);
			mob.stopUsingItem();
		}
	}

	private void shoot(Mob mob, float power) {
		ItemStack bow = mob.getItemBySlot(EquipmentSlot.MAINHAND);
		Arrow arrow = new Arrow(c.level, mob, new ItemStack(Items.ARROW), bow);
		double dx = c.player.getX() - mob.getX();
		double dy = c.player.getY(1 / 3.0) - arrow.getY();
		double dz = c.player.getZ() - mob.getZ();
		arrow.shoot(dx, dy + Math.sqrt(dx * dx + dz * dz) * 0.2, dz, 1.6f, 0);
		c.entities.number(arrow);
		c.entities.appear(arrow);
		double difficulty = c.level.getDifficulty().getId();
		arrows.put(arrow, power * 2.0 + difficulty * 0.11);
	}

	// ---- 箭 ----

	void tickArrows() {
		for (AbstractArrow arrow : List.copyOf(arrows.keySet())) {
			if (!arrow.isAlive()) {
				arrows.remove(arrow);
				continue;
			}
			Vec3 from = arrow.position(), v = arrow.getDeltaMovement(), to = from.add(v);
			var wall = c.level.clip(new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, arrow));
			Vec3 end = wall.getType() == HitResult.Type.MISS ? to : wall.getLocation();
			if (c.player.getBoundingBox().inflate(0.3).clip(from, end).isPresent()) {
				hit(arrow, v);
				continue;
			}
			if (wall.getType() != HitResult.Type.MISS) {
				gone(arrow);
				continue;
			}
			arrow.setPos(to);
			arrow.setDeltaMovement(v.scale(0.99).add(0, -0.05, 0));
		}
	}

	private void hit(AbstractArrow arrow, Vec3 v) {
		double base = arrows.get(arrow);
		gone(arrow);
		float damage = (float) Math.ceil(v.length() * base);
		Entity owner = arrow.getOwner();
		var source = new DamageSource(Holder.direct(new DamageType("arrow", 0.1f)), arrow, owner);
		if (blocks(source, damage) >= damage) {
			c.hits.add("t" + c.harness.tick + " arrow blocked");
			return;
		}
		c.entities.hurt(source, owner == null ? "arrow" : EntityType.getKey(owner.getType()).getPath() + " arrow", damage);
	}

	/** 伺服器上的玩家用盾擋掉多少傷害({@code LivingEntity.applyItemBlocking})：舉著滿 {@code blockDelayTicks}、箭從盾那一面來才擋。 */
	private float blocks(DamageSource source, float damage) {
		Player player = c.player;
		ItemStack used = player.getUseItem();
		var shield = used.get(DataComponents.BLOCKS_ATTACKS);
		if (shield == null || serverUseSince == null || c.harness.tick - serverUseSince < shield.blockDelayTicks()) return 0;
		Vec3 view = Entity.calculateViewVector(0, player.getYRot());
		Vec3 toward = source.getSourcePosition().subtract(player.position());
		double angle = Math.acos(new Vec3(toward.x, 0, toward.z).normalize().dot(view));
		return shield.resolveBlockedDamage(source, damage, angle);
	}

	private void gone(AbstractArrow arrow) {
		arrows.remove(arrow);
		c.entities.remove(arrow);
	}
}
