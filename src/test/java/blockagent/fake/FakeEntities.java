package blockagent.fake;

import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.LeashFenceKnotEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static blockagent.fake.Blank.blank;
import static blockagent.fake.Blank.call;
import static blockagent.fake.Blank.set;

/**
 * {@link FakeClient} 的實體：生物、掉落物、對生物按右鍵與攻擊。時序的依據見 {@link FakeClient}。
 * <p>
 * <b>沒有的</b>(都不影響現有案例的結果)：生物自己的 AI(閒晃、吃草、求偶配對、生出幼崽)，只有被打後驚慌、被食物引誘與案例指定的追擊；
 * 繁殖的愛心由案例在餵食時注入({@link FakeClient#loveHearts})。生物之間不互相推擠。掉落物不合併、不消失、在水裡沒有浮力；
 * 擊殺與熔爐、砂輪不生成經驗球(案例需要時自己生成並 {@link FakeClient#awardXp})。橫掃不排除盔甲座與同隊的生物。
 */
final class FakeEntities {
	private final FakeClient c;

	private int entityIds;
	/** 被擊退、還在滑的生物與剩下的水平速度。 */
	private final Map<Entity, Vec3> knocked = new HashMap<>();
	private final Map<Integer, java.util.function.Consumer<ItemStack>> usedEffects = new HashMap<>();
	private final List<EntityUse> entityUses = new ArrayList<>();
	private final Map<Integer, java.util.function.Consumer<ItemStack>> attackedEffects = new HashMap<>();
	/** 伺服器不處理對牠們按右鍵的生物編號(見 {@link FakeClient#refuseUses})。 */
	private final java.util.Set<Integer> refusedUses = new java.util.HashSet<>();
	/** 每隻生物最後一次被玩家打中的 tick(替身世界的遊戲時間不走，原版 {@code lastDamageStamp} 的用途由這裡代替)。 */
	private final Map<Entity, Long> hurtAt = new HashMap<>();
	/** 驚慌持續多久：最後一次受傷後這麼多 tick 內還會再挑下一個點跑(javap 26.3 {@code LivingEntity.getLastDamageSource()} 的 40)。 */
	private static final int PANIC_TICKS = 40;
	/** 驚慌時挑點的水平範圍(javap 26.3 {@code PanicGoal.findRandomPosition} 呼叫 {@code DefaultRandomPos.getPos(mob, 5, 4)})。 */
	private static final int PANIC_RANGE = 5;
	/** 挑點最多試幾次({@code RandomPos.generateRandomPos} 的 10 次)。 */
	private static final int PANIC_TRIES = 10;
	/** 引誘中斷後多久不再被引誘({@code TemptGoal.stop} 設 {@code reducedTickDelay(100)}，每兩個 tick 才檢查一次，合起來 100 tick)。 */
	static final int CALM_DOWN_TICKS = 100;
	/** 引誘的範圍(速度屬性 {@code TEMPT_RANGE} 的預設值)與停下的距離({@code TemptGoal} 的 {@code DEFAULT_STOP_DISTANCE})。 */
	private static final double TEMPT_RANGE = 10, TEMPT_STOP = 2.5;

	/** 對實體按右鍵的那一下：到伺服器的 tick、對象、送出當下手上的東西。 */
	private record EntityUse(long arrives, Entity target, ItemStack held, boolean attack, boolean sweep) {}

	FakeEntities(FakeClient c) {
		this.c = c;
	}

	/** 地上的掉落物各在哪一格。 */
	public List<BlockPos> dropsOnGround() {
		return c.world.entities.stream().filter(e -> e instanceof Drop).map(Entity::blockPosition).toList();
	}

	/** 伺服器在這一格生成掉落物：落在正下方第一個不是空氣的方塊上，客戶端同一 tick 看到。 */
	public void dropAt(ItemStack stack, BlockPos pos) {
		BlockPos rest = pos;
		while (rest.getY() > c.level.getMinY() && c.blocks.serverBlock(rest.below()).isAir()) rest = rest.below();
		dropAt(stack, Vec3.atBottomCenterOf(rest));
	}

	/** 掉落物停在 {@code at}(底部中心；例如柵欄柱頂靠邊的地方)，不往下掉。 */
	public void dropAt(ItemStack stack, Vec3 at) {
		Drop drop = blank(Drop.class);
		drop.stack = stack;
		drop.born = c.harness.tick;
		number(drop);
		// 和生物一樣在同一個世界裡(原版的視線判斷先比對兩者的世界)
		set(Entity.class, drop, "level", c.level);
		set(Entity.class, drop, "onGround", true);
		place(drop, at);
		drop.setDeltaMovement(Vec3.ZERO);
		appear(drop);
	}

	private static void place(Drop drop, Vec3 at) {
		set(Entity.class, drop, "position", at);
		set(Entity.class, drop, "blockPosition", BlockPos.containing(at));
		set(Entity.class, drop, "bb", new AABB(at.x - 0.125, at.y, at.z - 0.125, at.x + 0.125, at.y + 0.25, at.z + 0.125));
	}

	/**
	 * 掉落物腳下的方塊不見了就往下掉，照原版伺服器那一側的 {@code ItemEntity.tick}(javap 26.3)：重力 {@code getDefaultGravity} 0.04、
	 * 帶著方塊碰撞移動、空氣阻力 0.98，碰到地面停下。水平方向不動(出現時沒有初速，見 {@link #dropAt})。
	 * 沒有的：水裡的浮力({@code setUnderwaterMovement})，碰到液體就停在那裡，當成浮在水面。
	 */
	private void fall(Drop drop) {
		AABB box = drop.getBoundingBox();
		double vy = drop.getDeltaMovement().y;
		BlockPos at = drop.blockPosition();
		if (!c.level.getFluidState(at).isEmpty() || !c.level.getFluidState(at.below()).isEmpty() && box.minY - at.getY() < 0.01) {
			drop.setDeltaMovement(Vec3.ZERO);
			return;
		}
		if (vy == 0 && c.level.getBlockCollisions(null, box.move(0, -0.01, 0)).iterator().hasNext()) return;
		vy -= 0.04;
		Vec3 moved = Entity.collideBoundingBox((Entity) null, new Vec3(0, vy, 0), box, c.level, List.of());
		place(drop, drop.position().add(0, moved.y, 0));
		boolean landed = moved.y != vy && vy < 0;
		set(Entity.class, drop, "onGround", landed);
		drop.setDeltaMovement(0, landed ? 0 : moved.y * 0.98, 0);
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

	/** 伺服器不處理對這隻生物按右鍵(見 {@link FakeClient#refuseUses})。 */
	void refuseUses(Entity target) {
		refusedUses.add(target.getId());
	}

	/** 打這隻生物的那一下到伺服器時要發生什麼(參數是送出當下手上的東西)；沒設定就什麼都不發生。 */
	public void whenAttacked(Entity target, java.util.function.Consumer<ItemStack> effect) {
		attackedEffects.put(target.getId(), effect);
	}

	/** 伺服器把這個實體(生物或掉落物)移到這裡(腳底)，客戶端同一 tick 看到。生物不會自己動，要動由測試每個 tick 來移。 */
	public void move(Entity entity, double x, double y, double z) {
		if (entity instanceof Drop drop) place(drop, new Vec3(x, y, z));
		else entity.setPos(x, y, z);
	}

	/**
	 * 這隻生物每個 tick 往 {@code to} 走 {@code step} 格(水平)，帶著原版的方塊碰撞，並面向前進的方向；被擋住就繞路({@link FakeRoutes})，
	 * 不會開門、不跳、不被別的生物擋住。
	 * 原版生物的走路速度：加速度是(速度屬性 × 目標的速度倍率)²，摩擦 0.546，穩定後每 tick 走那個平方 × 0.98 ÷ 0.454 格
	 * (javap 26.3 {@code MoveControl.tick} 把速度同時設成 {@code speed} 與前進量；殭屍 0.23 約 0.114 格，被食物吸引的羊 0.23 × 1.1 約 0.138 格)。
	 */
	void walkToward(Entity mob, Vec3 to, double step) {
		List<Vec3> route = c.routes.route(mob, to);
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
	 * 這隻生物追著玩家打：每個 tick 往伺服器上的玩家(見 {@link FakeShooting#onServer})走 {@code step} 格，水平距離在 {@code reach} 內就停下，
	 * 每 {@code cooldown} 個 tick 打一下(照 {@link #hurt(Entity, float)} 扣血)。原版近戰是 20 tick 一下({@code MeleeAttackGoal})。
	 */
	void chases(Entity mob, double step, double reach, float damage, int cooldown) {
		long[] next = {0};
		c.eachTick(() -> c.shooting.onServer(() -> {
			if (!mob.isAlive() || c.player.getHealth() <= 0) return;
			double gap = Math.hypot(c.player.getX() - mob.getX(), c.player.getZ() - mob.getZ());
			if (gap > reach) {
				walkToward(mob, c.player.position(), step);
			} else if (c.harness.tick >= next[0]) {
				next[0] = c.harness.tick + cooldown;
				hurt(mob, damage);
			}
		}));
	}

	/**
	 * 這隻生物被玩家手上的食物吸引(javap 26.3 {@code TemptGoal})：玩家在 {@link #TEMPT_RANGE} 格內而且主手或副手拿著 {@code food}
	 * ({@code shouldFollow})，就每個 tick 往玩家走 {@code step} 格，走到 {@link #TEMPT_STOP} 格內停下。跟著的途中玩家換掉手上的食物或走遠了，
	 * 之後 {@link #CALM_DOWN_TICKS} 個 tick 內不再被引誘({@code stop} 設的 {@code calmDown})。
	 */
	void tempted(Entity mob, java.util.function.Predicate<ItemStack> food, double step) {
		boolean[] following = {false};
		int[] calm = {0};
		c.eachTick(() -> {
			if (!mob.isAlive()) return;
			double gap = mob.position().distanceTo(c.player.position());
			boolean lured = gap <= TEMPT_RANGE && (food.test(c.player.getMainHandItem()) || food.test(c.player.getOffhandItem()));
			if (!following[0] && calm[0] > 0) {
				calm[0]--;
				return;
			}
			if (following[0] && !lured) calm[0] = CALM_DOWN_TICKS;
			following[0] = lured;
			if (lured && gap > TEMPT_STOP) walkToward(mob, c.player.position(), step);
		});
	}

	/**
	 * 這隻生物被玩家打中後驚慌亂跑(javap 26.3 {@code PanicGoal})：在身邊水平 {@link #PANIC_RANGE} 格內隨機挑一個站得住、走得到的點
	 * (只挑同一層)，每 tick 跑 {@code step} 格過去；跑到了而且最後一次受傷還在 {@link #PANIC_TICKS} 個 tick 內就再挑一個，否則停下。
	 * 亂數以實體編號為種子，同一個案例每次跑法一樣。原版的羊、豬、牛驚慌時的速度倍率是 1.25、1.25、2.0。
	 */
	void panics(Entity mob, double step) {
		var random = net.minecraft.util.RandomSource.create(mob.getId());
		Vec3[] spot = {null};
		c.eachTick(() -> {
			if (!mob.isAlive()) return;
			if (spot[0] != null && Math.hypot(spot[0].x - mob.getX(), spot[0].z - mob.getZ()) < 1e-3) spot[0] = null;
			if (spot[0] == null) {
				Long at = hurtAt.get(mob);
				if (at == null || c.harness.tick - at > PANIC_TICKS) return;
				spot[0] = panicSpot(mob, random);
				if (spot[0] == null) return;
			}
			Vec3 before = mob.position();
			walkToward(mob, spot[0], step);
			// 走不過去(被擋住)就換一個點
			if (mob.position().equals(before)) spot[0] = null;
		});
	}

	private Vec3 panicSpot(Entity mob, net.minecraft.util.RandomSource random) {
		for (int i = 0; i < PANIC_TRIES; i++) {
			int dx = random.nextInt(2 * PANIC_RANGE + 1) - PANIC_RANGE, dz = random.nextInt(2 * PANIC_RANGE + 1) - PANIC_RANGE;
			BlockPos cell = mob.blockPosition().offset(dx, 0, dz);
			Vec3 to = Vec3.atBottomCenterOf(cell);
			if (c.blocks.serverBlock(cell.below()).isAir() || !c.routes.fits(mob, to) || c.routes.route(mob, to) == null) continue;
			return to;
		}
		return null;
	}

	/** 伺服器判定這隻生物近戰打中玩家 {@code amount} 點(難度縮放前，來源是原版 {@code DamageSources.mobAttack})，照 {@link FakeHealth#hurt} 扣血。 */
	void hurt(Entity by, float amount) {
		var source = by instanceof LivingEntity living ? c.health.sources.mobAttack(living) : c.health.sources.generic();
		c.health.hurt(source, EntityType.getKey(by.getType()).getPath(), amount);
	}

	/** 伺服器移除這個實體。 */
	public void remove(Entity entity) {
		c.world.entities.remove(entity);
		// 掉落物略過了建構式，原版的 setRemoved 會讀沒初始化的乘客清單
		if (entity instanceof Drop) set(Entity.class, entity, "removalReason", Entity.RemovalReason.DISCARDED);
		else entity.setRemoved(Entity.RemovalReason.DISCARDED);
	}

	/** 客戶端收到新實體：照 {@code ClientLevelMixin} 通知所有權追蹤。 */
	void appear(Entity entity) {
		c.world.entities.add(entity);
		c.harness.kit.tracker.onEntityLoad(entity);
	}

	/** 對生物按右鍵：先照 {@code MultiPlayerGameModeMixin} 在 {@code interact} 開頭問規矩，擋下就不送出、回 {@code FAIL}。 */
	InteractionResult interact(Entity target) {
		var guard = c.harness.kit.guard;
		if (guard.active()) {
			var verdict = guard.canInteract(target);
			if (!verdict.allowed()) {
				guard.reportBlocked("interact_entity", verdict);
				return InteractionResult.FAIL;
			}
		}
		ItemStack held = c.inventory.getSelectedItem().copy();
		c.sent.add("t" + c.harness.tick + " interact " + EntityType.getKey(target.getType()).getPath() + " with " + blockagent.game.Inv.id(held));
		entityUses.add(new EntityUse(c.harness.tick + c.serverDelay, target, held, false, false));
		return c.player.interactOn(target, InteractionHand.MAIN_HAND, target.position());
	}

	/**
	 * 照 {@code MultiPlayerGameMode.attack}：送出攻擊，蓄力歸零({@code Player.attack} 結尾的 {@code resetAttackStrengthTicker})。
	 * 這一下會不會橫掃照原版 {@code Player.attack} 的判斷(javap 26.3：蓄力 {@code getAttackStrengthScale(0.5)} 過 0.9、不是暴擊
	 * {@code canCriticalAttack}、不是衝刺擊退，交給 {@code isSweepAttack} 看在地上、走得夠慢、主手是劍)，用送出當下客戶端的狀態算。
	 */
	void attack(Entity target) {
		ItemStack held = c.inventory.getSelectedItem().copy();
		c.sent.add("t" + c.harness.tick + " attack " + EntityType.getKey(target.getType()).getPath() + " with " + blockagent.game.Inv.id(held));
		var player = c.player;
		boolean full = player.getAttackStrengthScale(0.5F) > 0.9F;
		boolean crit = full && (boolean) call(net.minecraft.world.entity.player.Player.class, player, "canCriticalAttack", new Class<?>[]{Entity.class}, target);
		boolean knock = full && player.isSprinting();
		boolean sweep = (boolean) call(net.minecraft.world.entity.player.Player.class, player, "isSweepAttack",
			new Class<?>[]{boolean.class, boolean.class, boolean.class}, full, crit, knock);
		entityUses.add(new EntityUse(c.harness.tick + c.serverDelay, target, held, true, sweep));
		set(LivingEntity.class, c.player, "attackStrengthTicker", 0);
		c.health.food.addExhaustion(FakeHealth.ATTACK);
	}

	void tickUses() {
		for (EntityUse use : List.copyOf(entityUses)) {
			if (use.arrives() > c.harness.tick) continue;
			entityUses.remove(use);
			if (!use.attack() && refusedUses.contains(use.target().getId())) continue;
			if (!use.attack() && leash(use)) continue;
			var effect = (use.attack() ? attackedEffects : usedEffects).get(use.target().getId());
			if (effect != null && use.target().isAlive()) effect.accept(use.held());
			if (use.attack() && use.target() instanceof LivingEntity && use.target().isAlive()) {
				hurtAt.put(use.target(), c.harness.tick);
				knockBack(use.target());
			}
			if (use.sweep()) sweep(use.target());
		}
		slide();
	}

	/**
	 * 橫掃(javap 26.3 {@code Player.doSweepAttack})：目標的包圍盒水平外擴 1、上下 0.25 格內、離玩家 3 格內的其他生物各受 1 點
	 * (沒有橫掃之刃時 {@code 1 + SWEEPING_DAMAGE_RATIO × 傷害} 就是 1)，並被擊退。盔甲座、同隊的判斷沒有做。
	 */
	private void sweep(Entity target) {
		for (LivingEntity mob : c.level.getEntitiesOfClass(LivingEntity.class, target.getBoundingBox().inflate(1, 0.25, 1))) {
			if (mob == c.player || mob == target || !mob.isAlive() || mob.distanceToSqr(c.player) >= 9) continue;
			c.swept.add("t" + c.harness.tick + " " + EntityType.getKey(mob.getType()).getPath());
			mob.setHealth(mob.getHealth() - 1);
			hurtAt.put(mob, c.harness.tick);
			knockBack(mob);
		}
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

	/**
	 * 對生物按右鍵的那一下到伺服器時先照原版處理拴繩(javap 26.3 {@code Entity.interact} 在伺服器端的分支)，處理了回 true，
	 * 不再跑測試給的反應：牠被這個玩家牽著就解開，拴繩掉在牠腳下({@code dropLeash})；手上是拴繩、牠不是被玩家牽著、
	 * 繩子搆得到({@code canHaveALeashAttachedTo})就牽到玩家手上(原本綁在柱子上的拴繩先掉下來)，用掉一條拴繩。
	 * 用掉的拴繩在同一 tick 從背包扣掉(原版由背包同步送回)。潛行時把附近的動物綁到牠身上、剪刀剪斷拴繩都沒有做。
	 */
	private boolean leash(EntityUse use) {
		if (!(use.target() instanceof Leashable leashed) || !use.target().isAlive()) return false;
		if (leashed.getLeashHolder() == c.player) {
			leashed.dropLeash();
			dropAt(new ItemStack(Items.LEAD), use.target().blockPosition());
			return true;
		}
		if (!use.held().is(Items.LEAD) || leashed.getLeashHolder() instanceof Player || !leashed.canHaveALeashAttachedTo(c.player)) return false;
		if (leashed.isLeashed()) {
			leashed.dropLeash();
			dropAt(new ItemStack(Items.LEAD), use.target().blockPosition());
		}
		leashed.setLeashedTo(c.player, false);
		ItemStack hand = c.inventory.getSelectedItem();
		if (hand.is(Items.LEAD)) {
			hand.shrink(1);
		} else {
			int slot = c.inventory.findSlotMatchingItem(new ItemStack(Items.LEAD));
			if (slot >= 0) c.inventory.getItem(slot).shrink(1);
		}
		return true;
	}

	/**
	 * 照原版 {@code LeadItem.bindPlayerMobs}(點柵欄時伺服器端不論手上拿什麼都會跑)：柱子附近被這個玩家牽著、繩子搆得到柱子上繩結的，
	 * 都改綁到繩結上；柱子上還沒有繩結就新建一個，一隻都沒綁上就不留。
	 */
	void bind(BlockPos post) {
		var mine = Leashable.leashableInArea(c.level, Vec3.atCenterOf(post), l -> l.getLeashHolder() == c.player);
		if (mine.isEmpty()) return;
		var existing = LeashFenceKnotEntity.getKnot(c.level, post);
		LeashFenceKnotEntity knot = existing.orElseGet(() -> new LeashFenceKnotEntity(c.level, post));
		boolean tied = false;
		for (Leashable l : mine) {
			if (!l.canHaveALeashAttachedTo(knot)) continue;
			l.setLeashedTo(knot, false);
			tied = true;
		}
		if (!tied || existing.isPresent()) return;
		number(knot);
		appear(knot);
	}

	/**
	 * 被拴住的生物每個 tick 照原版 {@code Leashable.tickLeash}(javap 26.3)：牽的東西(玩家或柵欄上的繩結)離牠超過
	 * {@code leashSnapDistance}(12 格，量碰撞箱中心)繩子就斷，拴繩掉在牠腳下；超過 {@code leashElasticDistance}(6 格)減去兩者的碰撞箱寬，
	 * 就呼叫原版的 {@code checkElasticInteractions} 把拉力加到牠的速度上；否則照 {@code PathfinderMob.closeRangeLeashBehaviour}
	 * 走向牽的東西、停在離它 2 格處，走路速度是 {@code followLeashSpeed}(1.0)乘牠的移動速度屬性(換算見 {@link #walkToward})。
	 * 被拉的時候原版的導航還走著上一段路線，這裡同樣繼續往牽的東西走。
	 * 速度每 tick 帶著方塊碰撞移動，再乘地面的摩擦 0.546；只算水平方向，拉力往上的分量與重力都沒有做。繩子讓牠轉身({@code angularMomentum})也沒有做。
	 * 玩家當牽的人時，原版拿客戶端回報的這一 tick 位移當它的速度({@code ServerPlayer.getKnownMovement})，這裡用 {@link FakePlayer#moved}。
	 */
	void tickLeashes() {
		for (Entity e : List.copyOf(c.world.entities)) {
			if (!(e instanceof net.minecraft.world.entity.PathfinderMob mob) || !(e instanceof Leashable leashed) || !mob.isAlive()) continue;
			Entity holder = leashed.getLeashHolder();
			if (holder == null) continue;
			if (leashed.leashDistanceTo(holder) > leashed.leashSnapDistance()) {
				leashed.dropLeash();
				dropAt(new ItemStack(Items.LEAD), mob.blockPosition());
				continue;
			}
			double speed = mob.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED);
			double step = speed * speed * 0.98 / 0.454;
			if (leashed.leashDistanceTo(holder) > leashed.leashElasticDistance() - holder.getBbWidth() - mob.getBbWidth()) {
				leashed.checkElasticInteractions(holder, leashed.getLeashData());
				walkToward(mob, holder.position(), step);
			} else {
				double gap = mob.distanceTo(holder);
				Vec3 toward = holder.position().subtract(mob.position()).normalize().scale(Math.max(gap - 2, 0));
				if (gap > 2) walkToward(mob, mob.position().add(toward), step);
			}
		}
	}

	/**
	 * 碰在一起的互相推開，之後每隻生物照自己的速度滑動({@link #drift})。推的力道照原版 {@code Entity.push(Entity)}(javap 26.3)：
	 * 兩者水平距離取 x、z 較大的那一軸 d(小於 0.01 不推)，往遠離對方的方向推 0.05 × 位移 ÷ √d ÷ max(√d, 1)。
	 * 碰在一起是兩個碰撞箱相交({@code Level.getPushableEntities})，只算還活著的生物與玩家({@code isPushable})。
	 * <ul>
	 * <li>伺服器：每隻生物與玩家各自的 {@code pushEntities} 都推一次碰到的(兩邊一起推開)，所以每一對每 tick 推兩次；
	 *     伺服器上玩家被推的那份不會同步回客戶端，這裡不動玩家。</li>
	 * <li>客戶端：生物只推本機玩家({@code EntitySelector.pushableBy})，每隻碰到玩家的生物每 tick 把玩家推開一次，
	 *     玩家下一 tick 照速度移動({@link FakeWalking#move})。</li>
	 * </ul>
	 * 實體塞太多受傷({@code maxEntityCramming})與隊伍的碰撞規則沒有做。
	 */
	void tickPushes() {
		List<LivingEntity> mobs = new ArrayList<>();
		for (Entity e : c.world.entities) {
			if (e instanceof LivingEntity mob && mob != c.player && mob.isPushable()) mobs.add(mob);
		}
		Map<Entity, Vec3> pushed = new HashMap<>();
		for (int i = 0; i < mobs.size(); i++) {
			LivingEntity a = mobs.get(i);
			for (int j = i + 1; j < mobs.size(); j++) {
				LivingEntity b = mobs.get(j);
				if (!a.getBoundingBox().intersects(b.getBoundingBox())) continue;
				Vec3 away = push(b, a);
				pushed.merge(a, away.scale(2), Vec3::add);
				pushed.merge(b, away.scale(-2), Vec3::add);
			}
			if (c.player.isPushable() && a.getBoundingBox().intersects(c.player.getBoundingBox())) {
				Vec3 away = push(c.player, a);
				pushed.merge(a, away.scale(2), Vec3::add);
				c.player.setDeltaMovement(c.player.getDeltaMovement().subtract(away));
			}
		}
		pushed.forEach((mob, v) -> mob.setDeltaMovement(mob.getDeltaMovement().add(v)));
		for (LivingEntity mob : mobs) drift(mob);
	}

	/** {@code target} 被 {@code from} 推開的速度(原版 {@code Entity.push(Entity)} 的公式)；太近(水平差小於 0.01)是零。 */
	private static Vec3 push(Entity from, Entity target) {
		double dx = target.getX() - from.getX(), dz = target.getZ() - from.getZ();
		double d = Math.max(Math.abs(dx), Math.abs(dz));
		if (d < 0.01) return Vec3.ZERO;
		d = Math.sqrt(d);
		double scale = Math.min(1 / d, 1) / d * 0.05;
		return new Vec3(dx * scale, 0, dz * scale);
	}

	/** 照生物現在的速度移動這一 tick(只算水平、帶方塊碰撞)，之後速度乘地面的摩擦 0.546，撞到方塊的那一軸歸零。 */
	private void drift(Entity mob) {
		Vec3 v = mob.getDeltaMovement();
		Vec3 flat = new Vec3(v.x, 0, v.z);
		if (flat.lengthSqr() < 1e-8) {
			mob.setDeltaMovement(Vec3.ZERO);
			return;
		}
		Vec3 moved = Entity.collideBoundingBox((Entity) null, flat, mob.getBoundingBox(), c.level, List.of());
		mob.setPos(mob.getX() + moved.x, mob.getY(), mob.getZ() + moved.z);
		mob.setDeltaMovement(moved.x != flat.x ? 0 : flat.x * 0.546, 0, moved.z != flat.z ? 0 : flat.z * 0.546);
	}

	/** 伺服器已經撿起、客戶端還沒看到的掉落物，與客戶端看到的 tick(見 {@link FakeClient#pickupDelay})。 */
	private final java.util.Map<Drop, Long> taken = new java.util.HashMap<>();

	/**
	 * 掉落物腳下空了就往下掉(見 {@link #fall})；出現 10 tick 後，玩家的包圍盒往外水平 1 格、上下 0.5 格碰到就撿起來，
	 * {@link FakeClient#pickupDelay} 個 tick 後客戶端才看到它消失、背包多了它。
	 */
	void tickDrops() {
		List<Entity> all = c.world.entities;
		AABB touch = c.player.getBoundingBox().inflate(1, 0.5, 1);
		for (Entity e : List.copyOf(all)) {
			if (!(e instanceof Drop drop)) continue;
			fall(drop);
			drop.tickCount = (int) (c.harness.tick - drop.born);
			Long due = taken.get(drop);
			if (due == null) {
				if (drop.tickCount < 10 || !touch.intersects(drop.getBoundingBox())) continue;
				due = c.harness.tick + c.pickupDelay;
				taken.put(drop, due);
			}
			if (c.harness.tick < due) continue;
			taken.remove(drop);
			// 26.3 ItemEntity.playerTouch 先讓 Inventory.add 扣掉裝得下的部分。
			// 通知帶原疊數，實收要看背包差額。這裡在回覆到達時才判容量，不模擬途中換裝。
			ItemStack left = drop.stack.copy();
			int[] before = new int[c.inventory.getContainerSize()];
			for (int i = 0; i < before.length; i++) before[i] = c.inventory.getItem(i).getCount();
			// 背包只能裝一部分時，add 最後一輪沒再裝入，會回 false 但已改變餘量。
			boolean notify = c.inventory.add(left);
			if (left.getCount() == drop.stack.getCount()) continue;
			for (int i = 0; i < before.length; i++) {
				if (before[i] != c.inventory.getItem(i).getCount()) c.chests.gave(i);
			}
			if (notify) c.harness.kit.tracker.onTakeItem(drop.getId(), c.player.getId(), drop.stack.getCount());
			if (!left.isEmpty()) {
				drop.stack = left;
				continue;
			}
			all.remove(drop);
			set(Entity.class, drop, "removalReason", Entity.RemovalReason.DISCARDED);
		}
	}

	/** 略過建構式的實體沒有編號，原版讀編號時會丟例外。 */
	void number(Entity entity) {
		entity.setId(++entityIds);
	}

	/** 地上的掉落物：出現時就落在被挖掉那一格正下方第一個不是空氣的方塊上；之後腳下的方塊被挖掉才會往下掉。 */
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

		/**
		 * 碰撞判斷(26.3 {@code EntityCollisionContext} 建構時)會問實體是不是在往下降；替身略過建構式沒有 {@code entityData}，
		 * 原版的掉落物不會蹲下(旗標從不設)，這裡直接回 false。
		 */
		@Override
		public boolean isDescending() {
			return false;
		}
	}
}
