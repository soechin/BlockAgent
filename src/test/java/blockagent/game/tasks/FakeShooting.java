package blockagent.game.tasks;

import blockagent.game.Inv;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.projectile.ProjectileUtil;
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
 * <li>伺服器上的玩家：客戶端每個 tick 把位置與視角送給伺服器({@code LocalPlayer.sendPosition}，伺服器照 {@code absSnapTo} 收下)，
 *     和那個 tick 送出的操作一起在 {@link FakeClient#serverDelay} 個 tick 後到。替身裡玩家這個 tick 的移動是上一 tick 任務按的鍵走出來的，
 *     所以伺服器在第 T tick 看到的是第 {@code T − serverDelay + 1} tick 移動完的位置與視角。拉弓的生物找玩家、瞄準、走位，
 *     箭打不打得中、從哪一面來，都照伺服器上的玩家算。</li>
 * <li>玩家用物品：客戶端照 {@code Item.use} 開始用({@code startUsingItem})，每個 tick 剩餘時間減一({@code LivingEntity.updatingUsingItem})；
 *     使用鍵沒按著就送出放開({@code Minecraft.handleKeybinds} 呼叫 {@code releaseUsingItem})。開始與放開都在 {@link FakeClient#serverDelay}
 *     個 tick 後到伺服器，伺服器上的玩家從那時起舉著(用的是送出當下手上那一疊)或放下；放開還沒到之前伺服器照樣舉著。</li>
 * <li>拉弓的生物照 {@code RangedBowAttackGoal}(骷髏的參數：拉滿 20 tick 才放、射完隔 {@code attackIntervalMin} tick 再拉；
 *     一般難度 40、困難 20，{@code AbstractSkeleton.getAttackInterval})：看得到玩家就拉弓、拉滿就放；看不到超過 60 tick 就收弓。
 *     拉弓中的樣子(使用旗標、手上的弓、剩餘時間)客戶端同一 tick 看到。</li>
 * <li>拉弓的生物的走位也照 {@code RangedBowAttackGoal.tick}(骷髏的攻擊半徑 15 格)：玩家在半徑外或看到玩家還不滿 20 tick，就往玩家走
 *     ({@code moveTo} 速度倍率 1.0)；否則停下來面向玩家橫移({@code MoveControl.strafe}：前後、左右各 ±0.5，速度倍率 0.25)，
 *     每 20 tick 各有 0.3 的機率換左右、換前後，離玩家超過半徑的 √0.75 倍就往前、不到 √0.25 倍就往後。
 *     橫移前照 {@code MoveControl.tick} 的 {@code isWalkable} 看這一步的落點(輸入乘速度，約 0.03 格，所以幾乎總是牠自己那一格)
 *     是不是 {@code WalkNodeEvaluator.getPathTypeStatic} 的 {@code WALKABLE}，不是就改成只往前(前進量 1.0)；側邊有牆照樣橫移，被牆擋住。
 *     亂數以實體編號為種子。走路與橫移都取穩定後的速度(沒有加速的過程)，帶著原版的方塊碰撞。</li>
 * <li>放箭照 {@code AbstractSkeleton.performRangedAttack}：箭從牠眼睛下方 0.1 格出發({@code Arrow(Level, LivingEntity, …)})，
 *     瞄準玩家身高 1/3 處、仰角加上水平距離的 0.2 倍，初速 1.6，帶著隨機偏差({@code rangedAttackUncertainty}：{@code 14 − 難度 × 4}，
 *     {@code Projectile.getMovementToShoot} 三軸各加 {@code triangle(0, 0.0172275 × 偏差)})；基礎傷害照 {@code setBaseDamageFromMob}
 *     (拉力 × 2 加上 {@code triangle(難度 × 0.11, 0.57425)})。兩者都用箭自己的亂數，這裡換成固定種子的，同一個案例每次射法一樣。</li>
 * <li>箭每 tick 照 {@code AbstractArrow.tick}：先數 {@code tickCount}({@code ServerLevel.tickNonPassenger} 在 {@code tick} 之前的
 *     {@code commonTick})，再沿速度移動(路上碰到方塊就停下、消失)；玩家的包圍盒往外 {@code ProjectileUtil.computeMargin}
 *     (前 2 tick 是 0，之後每 tick 多 0.05，最多 0.3)碰到就打中，箭移到碰到的那一點({@code stepMoveAndHit})。
 *     之後速度乘空氣阻力 0.99、再減重力 0.05。打中照 {@code onHitEntity} 以 {@code ceil(速度 × 基礎傷害)} 點、來源 {@code DamageSources.arrow}
 *     交給 {@link FakeHealth#hurt}(暴擊與擊退沒有做)。擋下或打中的箭都消失(原版會彈開或插在身上)。箭只打玩家，不打別的生物。</li>
 * <li>盾照 {@code LivingEntity.applyItemBlocking}：伺服器上的玩家舉著滿 {@code blockDelayTicks}({@code getItemBlockingWith})，
 *     而且來源的位置(箭在命中點)在伺服器上的玩家視角那一面，就照盾的 {@code resolveBlockedDamage} 擋掉。近戰也一樣。</li>
 * </ul>
 */
final class FakeShooting {
	/** 弓拉滿的 tick 數(原版 {@code RangedBowAttackGoal} 在 {@code getTicksUsingItem() >= 20} 時放箭)。 */
	private static final int FULL_DRAW = 20;
	/** 看不到目標超過這麼久就收弓({@code RangedBowAttackGoal} 的 {@code seeTime < -60})。 */
	private static final int LOST_SIGHT = -60;
	/** 骷髏的攻擊半徑的平方(javap 26.3 {@code AbstractSkeleton} 建 {@code RangedBowAttackGoal(this, 1.0, 20, 15.0F)})。 */
	private static final double ATTACK_RADIUS_SQR = 15 * 15;
	/** 看到玩家滿這麼多 tick 才停下來橫移，橫移滿這麼多 tick 才考慮換方向。 */
	private static final int SETTLE_TICKS = 20;
	/** 每次考慮時換左右、換前後的機率。 */
	private static final float FLIP_CHANCE = 0.3f;
	/** 橫移的速度倍率({@code RangedBowAttackGoal} 呼叫 {@code strafe} 前的 {@code getMoveControl()} 設定：{@code MoveControl.strafe} 的 0.25 由目標傳入)。 */
	private static final float STRAFE_SPEED = 0.25f;
	/** 往玩家走的穩定速度：(速度屬性 0.25 × 倍率 1.0)² × 0.98 ÷ 0.454(推導見 {@link FakeEntities#walkToward})。 */
	private static final double APPROACH_STEP = 0.25 * 0.25 * 0.98 / 0.454;
	/** 橫移輸入 1.0 的穩定速度：速度屬性 0.25 × 倍率 0.25 × 0.98 ÷ 0.454(輸入 ±0.5 時每軸一半)。 */
	private static final double STRAFE_UNIT = 0.25 * STRAFE_SPEED * 0.98 / 0.454;
	/** 橫移的輸入({@code RangedBowAttackGoal.tick} 呼叫 {@code strafe(±0.5F, ±0.5F)})。 */
	private static final float STRAFE_INPUT = 0.5f;
	/** 箭的亂數種子(固定，讓案例重跑結果一樣)。 */
	private static final long ARROW_SEED = 0;

	private final FakeClient c;
	private final List<Archer> archers = new ArrayList<>();
	private final Map<AbstractArrow, Double> arrows = new HashMap<>();
	private final net.minecraft.util.RandomSource arrowRandom = net.minecraft.util.RandomSource.create(ARROW_SEED);
	/** 送往伺服器的舉起與放下：到達的 tick 與舉起的東西(放下是 null)。 */
	private final List<UseChange> useChanges = new ArrayList<>();
	/** 伺服器上的玩家從哪個 tick 開始舉著；沒舉著是 null。 */
	private Long serverUseSince;
	/** 伺服器上的玩家舉著的東西。 */
	private ItemStack serverUseItem = ItemStack.EMPTY;
	/** 客戶端每個 tick 移動完的位置與視角(伺服器晚 {@link FakeClient#serverDelay} − 1 個 tick 才看到，見類別註解)。 */
	private final Map<Long, Pose> sentPoses = new HashMap<>();

	private record UseChange(long arrives, ItemStack item) {}

	/** 玩家的位置與視角。 */
	private record Pose(Vec3 position, float yRot) {}

	/** 一隻拉弓的生物與牠的 {@code RangedBowAttackGoal} 狀態。 */
	private static final class Archer {
		final Mob mob;
		final int interval;
		final net.minecraft.util.RandomSource random;
		int seeTime;
		int attackTime = -1;
		int strafingTime = -1;
		boolean clockwise;
		boolean backwards;

		Archer(Mob mob, int interval) {
			this.mob = mob;
			this.interval = interval;
			this.random = net.minecraft.util.RandomSource.create(mob.getId());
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
		ItemStack sent = held.copy();
		InteractionResult result = held.use(c.level, c.player, hand);
		if (c.player.isUsingItem()) useChanges.add(new UseChange(c.harness.tick + c.serverDelay, sent));
		return result;
	}

	/** 客戶端放開正在用的東西({@code MultiPlayerGameMode.releaseUsingItem})。 */
	void releaseUsingItem() {
		c.sent.add("t" + c.harness.tick + " release_use");
		useChanges.add(new UseChange(c.harness.tick + c.serverDelay, null));
		c.player.releaseUsingItem();
	}

	/** 這一 tick 的使用：剩餘時間減一，使用鍵沒按著就放開(都在任務之前，與原版的客戶端 tick 相同)。 */
	void tickPlayer() {
		var player = c.player;
		if (player.isUsingItem()) {
			set(LivingEntity.class, player, "useItemRemaining", player.getUseItemRemainingTicks() - 1);
			if (!c.mc.options.keyUse.isDown()) c.mc.gameMode.releaseUsingItem(player);
		}
		for (UseChange change : List.copyOf(useChanges)) {
			if (change.arrives() > c.harness.tick) continue;
			useChanges.remove(change);
			serverUseSince = change.item() == null ? null : Long.valueOf(change.arrives());
			serverUseItem = change.item() == null ? ItemStack.EMPTY : change.item();
		}
	}

	// ---- 伺服器上的玩家 ----

	/** 記下客戶端這個 tick 移動完的位置與視角(每個 tick 移動之後呼叫)。 */
	void sendPose() {
		sentPoses.put(c.harness.tick, new Pose(c.player.position(), c.player.getYRot()));
		sentPoses.remove(c.harness.tick - c.serverDelay - 1);
	}

	/** 伺服器現在看到的玩家位置與視角；還沒收到任何一份就是開場的樣子。 */
	private Pose serverPose() {
		long from = c.harness.tick - c.serverDelay + 1;
		for (long t = from; t <= c.harness.tick; t++) {
			Pose pose = sentPoses.get(t);
			if (pose != null) return pose;
		}
		return new Pose(c.player.position(), c.player.getYRot());
	}

	/**
	 * 在伺服器那一側跑這一段：玩家暫時換成伺服器看到的位置與視角(原版的生物與箭讀到的就是伺服器上的玩家)，跑完換回客戶端的。
	 * 這段裡扣的血照常同步到客戶端。
	 */
	void onServer(Runnable server) {
		var player = c.player;
		Vec3 client = player.position();
		float yRot = player.getYRot(), head = player.getYHeadRot();
		Pose pose = serverPose();
		c.standAt(pose.position().x, pose.position().y, pose.position().z);
		player.setYRot(pose.yRot());
		player.setYHeadRot(pose.yRot());
		try {
			server.run();
		} finally {
			c.standAt(client.x, client.y, client.z);
			player.setYRot(yRot);
			player.setYHeadRot(head);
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
			footwork(a);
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

	/** 照 {@code RangedBowAttackGoal.tick} 的前半：走近、或停下來橫移。 */
	private void footwork(Archer a) {
		Mob mob = a.mob;
		double d2 = mob.distanceToSqr(c.player);
		if (d2 > ATTACK_RADIUS_SQR || a.seeTime < SETTLE_TICKS) {
			c.entities.walkToward(mob, c.player.position(), APPROACH_STEP);
			a.strafingTime = -1;
		} else {
			a.strafingTime++;
		}
		if (a.strafingTime >= SETTLE_TICKS) {
			if (a.random.nextFloat() < FLIP_CHANCE) a.clockwise = !a.clockwise;
			if (a.random.nextFloat() < FLIP_CHANCE) a.backwards = !a.backwards;
			a.strafingTime = 0;
		}
		if (a.strafingTime <= -1) return;
		if (d2 > ATTACK_RADIUS_SQR * 0.75) a.backwards = false;
		else if (d2 < ATTACK_RADIUS_SQR * 0.25) a.backwards = true;
		strafe(mob, a.backwards ? -1 : 1, a.clockwise ? 1 : -1);
	}

	/**
	 * 面向玩家，往前(1)或後(-1)、往左(1)或右(-1)橫移({@code MoveControl.tick} 的 {@code STRAFE})：這一步的落點不是 {@code WALKABLE}
	 * 就改成只往前({@code isWalkable} 失敗時把前後設成 1、左右設成 0)。
	 */
	private void strafe(Mob mob, int forward, int left) {
		mob.setYRot((float) Math.toDegrees(Math.atan2(-(c.player.getX() - mob.getX()), c.player.getZ() - mob.getZ())));
		float fwd = forward * STRAFE_INPUT, side = left * STRAFE_INPUT;
		float speed = (float) mob.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED) * STRAFE_SPEED;
		float scale = speed / Math.max(1, net.minecraft.util.Mth.sqrt(fwd * fwd + side * side));
		float sin = net.minecraft.util.Mth.sin(mob.getYRot() * net.minecraft.util.Mth.DEG_TO_RAD);
		float cos = net.minecraft.util.Mth.cos(mob.getYRot() * net.minecraft.util.Mth.DEG_TO_RAD);
		// 原版 isWalkable 的落點(這裡的轉向公式照位元碼，與 moveRelative 的不同)
		float probeX = fwd * scale * cos - side * scale * sin, probeZ = side * scale * cos + fwd * scale * sin;
		BlockPos probe = BlockPos.containing(mob.getX() + probeX, mob.getBlockY(), mob.getZ() + probeZ);
		if (net.minecraft.world.level.pathfinder.WalkNodeEvaluator.getPathTypeStatic(mob, probe) != net.minecraft.world.level.pathfinder.PathType.WALKABLE) {
			fwd = 1;
			side = 0;
		}
		double yaw = Math.toRadians(mob.getYRot());
		Vec3 want = turn(yaw, side * STRAFE_UNIT, fwd * STRAFE_UNIT);
		Vec3 moved = Entity.collideBoundingBox((Entity) null, want, mob.getBoundingBox(), c.level, List.of());
		mob.setPos(mob.getX() + moved.x, mob.getY(), mob.getZ() + moved.z);
	}

	/** 視角座標(左、前)轉成世界座標(與原版 {@code moveRelative} 相同)。 */
	private static Vec3 turn(double yaw, double left, double forward) {
		return new Vec3(left * Math.cos(yaw) - forward * Math.sin(yaw), 0, forward * Math.cos(yaw) + left * Math.sin(yaw));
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
		set(Entity.class, arrow, "random", arrowRandom);
		arrow.setBaseDamageFromMob(power);
		double dx = c.player.getX() - mob.getX();
		double dy = c.player.getY(1 / 3.0) - arrow.getY();
		double dz = c.player.getZ() - mob.getZ();
		float uncertainty = 14 - c.level.getDifficulty().getId() * 4;
		arrow.shoot(dx, dy + Math.sqrt(dx * dx + dz * dz) * 0.2, dz, 1.6f, uncertainty);
		c.entities.number(arrow);
		c.entities.appear(arrow);
		arrows.put(arrow, (Double) get(AbstractArrow.class, arrow, "baseDamage"));
	}

	// ---- 箭 ----

	void tickArrows() {
		for (AbstractArrow arrow : List.copyOf(arrows.keySet())) {
			if (!arrow.isAlive()) {
				arrows.remove(arrow);
				continue;
			}
			arrow.tickCount++;
			Vec3 from = arrow.position(), v = arrow.getDeltaMovement(), to = from.add(v);
			var wall = c.level.clip(new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, arrow));
			Vec3 end = wall.getType() == HitResult.Type.MISS ? to : wall.getLocation();
			var touch = c.player.getBoundingBox().inflate(ProjectileUtil.computeMargin(arrow)).clip(from, end);
			if (touch.isPresent()) {
				arrow.setPos(touch.get());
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
		float damage = (float) Math.ceil(v.length() * base);
		Entity owner = arrow.getOwner();
		var source = c.health.sources.arrow(arrow, owner);
		c.health.hurt(source, owner == null ? "arrow" : EntityType.getKey(owner.getType()).getPath() + " arrow", damage);
		gone(arrow);
	}

	/**
	 * 伺服器上的玩家用盾擋掉多少傷害({@code LivingEntity.applyItemBlocking})：舉著滿 {@code blockDelayTicks}，
	 * 來源的位置在視角那一面才擋(角度照原版用伺服器上的玩家的頭部朝向與位置算；在 {@link #onServer} 外呼叫時先換成伺服器的)。
	 */
	float blocked(DamageSource source, float damage) {
		var shield = serverUseItem.get(DataComponents.BLOCKS_ATTACKS);
		if (shield == null || serverUseSince == null || c.harness.tick - serverUseSince < shield.blockDelayTicks()) return 0;
		Pose pose = serverPose();
		Vec3 from = source.getSourcePosition();
		double angle = Math.PI;
		if (from != null) {
			Vec3 view = Entity.calculateViewVector(0, pose.yRot());
			Vec3 toward = from.subtract(pose.position());
			angle = Math.acos(new Vec3(toward.x, 0, toward.z).normalize().dot(view));
		}
		return shield.resolveBlockedDamage(source, damage, angle);
	}

	private void gone(AbstractArrow arrow) {
		arrows.remove(arrow);
		c.entities.remove(arrow);
	}
}
