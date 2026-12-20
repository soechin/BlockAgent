package blockagent.fake;

import blockagent.core.nav.MoveKind;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.core.nav.PathStep;
import blockagent.core.nav.RouteSearch;
import blockagent.core.nav.SearchConfig;
import blockagent.core.nav.SearchResult;
import blockagent.game.nav.CellClassifier;
import blockagent.game.nav.Nav;
import blockagent.game.nav.NavWindow;
import blockagent.game.nav.PathPolicy;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.component.UseEffects;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static blockagent.fake.Blank.set;

/** {@link FakeClient} 的移動：導航走到(沿路線逐格走，會上一格台階、往下跳、開門；找不到路的時間到就站到終點)，以及依按鍵照原版公式的走動、跳躍與落下。 */
final class FakeWalking {
	private static final Set<MoveKind> FAKE_DRIVERS = EnumSet.of(
		MoveKind.WALK, MoveKind.STEP_UP, MoveKind.STEP_DOWN, MoveKind.FALL, MoveKind.PASS_DOOR,
		MoveKind.SWIM, MoveKind.EXIT_WATER,
		MoveKind.DIG_HORIZONTAL, MoveKind.DIG_ASCEND, MoveKind.DIG_DESCEND, MoveKind.DIG_DOWN, MoveKind.PILLAR_UP);

	private record PlannedRoute(List<Vec3> stops, Set<BlockPos> scaffold) {
	}

	private final FakeClient c;

	private int navStarted;
	private long navStartedAt;
	private int walkTicks = -1;
	private Vec3 walkTo;
	/** 導航正在挖的那一格。 */
	private BlockPos digging;
	/** 這一趟路線上還沒墊的格子：人升到它正上方時在它這裡放方塊。 */
	private Set<BlockPos> scaffold = new HashSet<>();
	/** 這一趟導航還沒走到的站；null 是這一趟沒有路(導航停下)。 */
	private List<Vec3> route;
	/** 上一次替導航開門是哪個 tick；門沒開的話隔 {@link #DOOR_RETRY_TICKS} 再按一次。 */
	private long doorUsedAt = Long.MIN_VALUE / 2;
	private static final int DOOR_RETRY_TICKS = 10;
	/** 導航帶著走時腳下的地板不見了，正在往下掉(落地後重新找路)。 */
	private boolean falling;
	/** 剛走完的那一段是在原地升上去(上台階、墊高)：接著橫著走過去的那一段懸空是路線本來的樣子。 */
	private boolean rose;
	/** 導航上一次把玩家放到的高度(出發點或剛走到的那一站)：下一站不在這個高度就是路線本來要升降。 */
	private double level;
	/** 起跳後還要幾個 tick 才能再跳(按著跳躍鍵時)。 */
	private int jumpWait;
	/** 移動輸入的縮放({@code LocalPlayer.modifyInput} 的 0.98F)。 */
	private static final float INPUT_SCALE = 0.98f;
	/** 重力(玩家 {@code GRAVITY} 屬性的預設值)。 */
	private static final double GRAVITY = 0.08;
	/** 水裡按跳躍鍵往上、按潛行往下的速度({@code jumpInLiquid}、{@code goDownInWater})。 */
	private static final double WATER_PADDLE = 0.04;
	/** 水深超過這麼多才算在水裡游，否則是踩在淺水裡跳({@code getFluidJumpThreshold}，眼睛高於 0.4 格的生物)。 */
	private static final double FLUID_JUMP_THRESHOLD = 0.4;
	/** 水裡的加速度({@code travelInWater})。 */
	private static final double WATER_PUSH = 0.02;
	/** 撞到牆時往上跳出水面的速度({@code jumpOutOfFluid})。 */
	private static final double WATER_HOP = 0.3;
	/** 梯子上水平與往下滑的速度上限({@code handleOnClimbable})。 */
	private static final double CLIMB_SPEED = 0.15;
	/** 在梯子上撞牆或按跳躍時的垂直速度({@code travelInAir})。 */
	private static final double CLIMB_UP = 0.2;

	FakeWalking(FakeClient c) {
		this.c = c;
	}

	/** 導航每次收到目標，{@code ticks} 個 tick 後玩家就站到這個位置(腳底)、導航停下；沒設定就一直走不到。 */
	public void walkArrives(int ticks, double x, double y, double z) {
		walkTicks = ticks;
		walkTo = new Vec3(x, y, z);
	}

	/** 取消 {@link #walkArrives}，之後照 {@code ticksPerBlock} 沿路線走。 */
	void walkAlongRoute() {
		walkTo = null;
	}

	void tick() {
		walk();
		move();
	}

	void walk() {
		if (c.harness.nav.started != navStarted) {
			navStarted = c.harness.nav.started;
			navStartedAt = c.harness.tick;
		}
		if (!c.harness.nav.busy) {
			// 導航被停下時還按著左鍵挖它那一格就放開；任務接著自己挖別的格子時不能替它放開
			if (digging != null && digging.equals(c.blocks.digging())) c.mc.gameMode.stopDestroyBlock();
			digging = null;
			return;
		}
		if (c.noPath) {
			c.harness.nav.busy = false;
			if (c.noPathBecause != null && c.harness.nav.outcome == null) {
				c.harness.nav.outcome = new NavOutcome(c.harness.nav.version, c.noPathBecause, "fake", 0, 2, null, null, 0, 0, 0,
					c.noPathBecause.name().toLowerCase(java.util.Locale.ROOT));
			}
		} else if (walkTo != null) {
			if (c.harness.tick - navStartedAt < walkTicks) return;
			c.standAt(walkTo.x, walkTo.y, walkTo.z);
			c.harness.nav.busy = false;
		} else if (c.ticksPerBlock >= 0) {
			if (c.harness.tick == navStartedAt) {
				var found = searchRoute();
				rose = false;
				level = c.player.getY();
				route = found == null ? null : new ArrayList<>(found.stops());
				scaffold = found == null ? new HashSet<>() : new HashSet<>(found.scaffold());
			}
			if (route == null) {
				// 走得到的地方沒有目標：跟找不到路一樣，導航停下
				c.harness.nav.busy = false;
				return;
			}
			follow();
		}
	}

	/** 用正式尋路器({@link RouteSearch})在替身世界算出一條替身可逐步走完的路線。 */
	private PlannedRoute searchRoute() {
		PathRules rules = c.harness.runner.runningPolicy().path().get();
		var site = c.harness.runner.policy().site().get();
		PathPolicy policy = new PathPolicy(rules, site::noScaffoldAt,
			(x, y, z, state) -> c.harness.kit.guard.canPathBreak(site, x, y, z, state),
			List.of(), Map.of(), List.of(), false);
		NavWindow win = new NavWindow(c.level, policy, c.harness.kit.tracker, CellClassifier.snapshotTools(c.player), Map.of());
		int scaffolds = 0;
		for (int slot = 0; slot < 9; slot++) {
			var stack = c.inventory.getItem(slot);
			if (!stack.isEmpty() && Nav.SCAFFOLD_ITEMS.contains(stack.getItem())) scaffolds += stack.getCount();
		}
		BlockPos start = c.player.blockPosition();
		SearchResult res = RouteSearch.find(win, start.getX(), start.getY(), start.getZ(),
			c.harness.nav.goal, rules, scaffolds, SearchConfig.defaults().withDrivers(FAKE_DRIVERS));
		if (res.status() != SearchResult.Status.REACHED) return null;
		if (res.steps().isEmpty()) return new PlannedRoute(List.of(Vec3.atBottomCenterOf(start)), Set.of());
		PathStep last = res.steps().getLast();
		Vec3 dest = Vec3.atBottomCenterOf(new BlockPos(last.toX(), last.toY(), last.toZ()));
		boolean flatWalkOnly = res.steps().stream().allMatch(s -> s.kind() == MoveKind.WALK || s.kind() == MoveKind.SWIM);
		if (flatWalkOnly && c.player.getY() == dest.y && c.routes.clear(c.player, c.player.position(), dest)) {
			return new PlannedRoute(List.of(dest), Set.of());
		}
		List<Vec3> stops = new ArrayList<>();
		Set<BlockPos> placeAt = new HashSet<>();
		for (PathStep step : res.steps()) {
			if (step.kind() == MoveKind.PILLAR_UP) {
				placeAt.add(new BlockPos(step.fromX(), step.fromY(), step.fromZ()));
			} else if (step.toY() > step.fromY()) {
				stops.add(Vec3.atBottomCenterOf(new BlockPos(step.fromX(), step.toY(), step.fromZ())));
			} else if (step.toY() < step.fromY() && (step.toX() != step.fromX() || step.toZ() != step.fromZ())) {
				stops.add(Vec3.atBottomCenterOf(new BlockPos(step.toX(), step.fromY(), step.toZ())));
			}
			stops.add(Vec3.atBottomCenterOf(new BlockPos(step.toX(), step.toY(), step.toZ())));
		}
		return new PlannedRoute(stops, placeAt);
	}

	/**
	 * 導航可以挖哪些方塊開路：照執行中任務的路徑規則({@code PathRules.breaks})與規矩({@code RuleGuard.canPathBreak})，
	 * 原版挖得動的(硬度不是 -1)。不准挖回 null。
	 */
	private Predicate<BlockPos> diggable() {
		if (!c.harness.runner.runningPolicy().path().get().breaks()) return null;
		var site = c.harness.runner.policy().site().get();
		return cell -> {
			var state = c.blocks.clientBlock(cell);
			return state.getDestroySpeed(c.level, cell) >= 0 && c.harness.kit.guard.canPathBreak(site, cell.getX(), cell.getY(), cell.getZ(), state);
		};
	}

	/** 快捷列第一個墊腳方塊({@code Nav.SCAFFOLD_ITEMS})的格子；沒有回 -1。 */
	private int throwawaySlot() {
		for (int slot = 0; slot < 9; slot++) {
			if (blockagent.game.nav.Nav.SCAFFOLD_ITEMS.contains(c.inventory.getItem(slot).getItem())) return slot;
		}
		return -1;
	}

	/**
	 * 在 {@code cell} 墊一個方塊(人已經升到它正上方)：換上快捷列的墊腳方塊，對著下面那格的頂面按右鍵
	 * ({@code MultiPlayerGameMode.useItemOn})；按的時候標記尋路墊腳，所有權記成尋路墊腳。
	 * 墊腳方塊用完了導航就停下。
	 */
	private void pillar(BlockPos cell) {
		int slot = throwawaySlot();
		if (slot < 0) {
			c.harness.nav.busy = false;
			return;
		}
		c.inventory.setSelectedSlot(slot);
		BlockPos below = cell.below();
		c.harness.kit.tracker.markNextPathScaffold(true);
		try {
			c.mc.gameMode.useItemOn(c.player, InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(below).add(0, 0.5, 0), Direction.UP, below, false));
		} finally {
			c.harness.kit.tracker.markNextPathScaffold(false);
		}
	}

	/**
	 * 挖掉擋路的方塊(Baritone 挖路)：換上快捷列裡挖這個方塊最快的工具(Baritone 預設 {@code autoTool})，按住左鍵照原版的進度挖
	 * (第一下 {@code MultiPlayerGameMode.startDestroyBlock}，之後按著不放每個 tick {@code continueDestroyBlock}，
	 * 挖掉一格後的冷卻與換下一格都在它裡面，同原版 {@code Minecraft.continueAttack})。重新規劃路線不放開左鍵，挖到一半的進度留著。
	 */
	private void dig(BlockPos block) {
		var state = c.blocks.clientBlock(block);
		int best = c.inventory.getSelectedSlot();
		for (int slot = 0; slot < 9; slot++) {
			if (c.inventory.getItem(slot).getDestroySpeed(state) > c.inventory.getItem(best).getDestroySpeed(state)) best = slot;
		}
		c.inventory.setSelectedSlot(best);
		if (digging == null) c.mc.gameMode.startDestroyBlock(block, Direction.UP);
		else c.mc.gameMode.continueDestroyBlock(block, Direction.UP);
		digging = block;
	}

	/**
	 * 沿路線走這一 tick 的距離(每格 {@code ticksPerBlock} 個 tick，上下也算)，走到最後一站導航就停下。下一站是關著的門或柵欄門就先對它按右鍵
	 * (正式的導航也會自己開門)，等客戶端看到它開了再走；不會隨手關上。下一站有准挖的方塊擋著就先挖掉(見 {@link #dig})，
	 * 升到要墊的格子正上方就在腳下放方塊(見 {@link #pillar})。腳下懸空而這一段不是上台階或往下跳(例如地板被挖掉)時不帶著走，
	 * 由 {@link #move} 的重力讓玩家掉下去，落地後照新的位置重新找路(Baritone 走偏了也會重算)。
	 */
	private void follow() {
		double left = c.ticksPerBlock == 0 ? Double.MAX_VALUE : 1.0 / c.ticksPerBlock;
		if (c.harness.tick == navStartedAt && !route.get(route.size() - 1).equals(c.player.position())) {
			carry(c.player.position());
			return;
		}
		if (!route.isEmpty() && !floorWithin(0.5) && !climbingOrDropping()) {
			falling = true;
			return;
		}
		if (falling) {
			falling = false;
			var found = searchRoute();
			if (found == null) {
				c.harness.nav.busy = false;
				return;
			}
			route = new ArrayList<>(found.stops());
			scaffold = new HashSet<>(found.scaffold());
			rose = false;
			level = c.player.getY();
		}
		while (!route.isEmpty()) {
			Vec3 stop = route.get(0), at = c.player.position();
			BlockPos cell = BlockPos.containing(stop.x, stop.y, stop.z);
			BlockPos blocked = c.routes.firstBlocking(c.player, at, stop);
			var digs = blocked == null || c.routes.closedDoor(blocked) ? null : diggable();
			if (digs != null && digs.test(blocked)) {
				dig(blocked);
				return;
			}
			if (c.routes.closedDoor(cell)) {
				if (c.harness.tick >= doorUsedAt + DOOR_RETRY_TICKS) {
					doorUsedAt = c.harness.tick;
					c.mc.gameMode.useItemOn(c.player, InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(cell), Direction.UP, cell, false));
				}
				return;
			}
			double gap = stop.distanceTo(at);
			if (gap > left) {
				Vec3 to = at.add(stop.subtract(at).scale(left / gap));
				carry(to);
				return;
			}
			carry(stop);
			left -= gap;
			rose = stop.y > at.y + 1e-6;
			level = stop.y;
			route.remove(0);
			BlockPos under = cell.below();
			if (scaffold.remove(under)) {
				pillar(under);
				return;
			}
		}
		c.harness.nav.busy = false;
		// 走到了就放開左鍵(挖掉的那一下原版已經送出 STOP_DESTROY_BLOCK)
		digging = null;
	}

	/** 導航把玩家帶到這裡；腳下沒東西踩(升上台階、走到要跳下去的那一格上方)時不讓重力把他拉下去，那一段由導航帶著走。 */
	private void carry(Vec3 to) {
		c.standAt(to.x, to.y, to.z);
		if (supported()) return;
		Vec3 v = c.player.getDeltaMovement();
		c.player.setDeltaMovement(v.x, 0, v.z);
	}

	/** 玩家腳下有東西踩。 */
	private boolean supported() {
		return floorWithin(0.01);
	}

	/** 玩家腳下 {@code depth} 格內碰得到方塊(導航把人放在整數高度，踩在耕地、半磚上會懸空一點點，那不算地板不見了)。 */
	private boolean floorWithin(double depth) {
		var box = c.player.getBoundingBox().deflate(1e-4, 0, 1e-4);
		return c.level.getBlockCollisions(null, new net.minecraft.world.phys.AABB(box.minX, box.minY - depth, box.minZ, box.maxX, box.minY, box.maxZ)).iterator().hasNext();
	}

	/** 路線的這一段本來就懸空：正在升降(上台階、墊高、落下)、剛升上來要橫著走過去，或正走向要往下跳的那一格上方。 */
	private boolean climbingOrDropping() {
		Vec3 stop = route.get(0);
		if (rose || Math.abs(stop.y - level) > 1e-6) return true;
		return route.size() > 1 && sameColumn(stop, route.get(1)) && route.get(1).y < stop.y;
	}

	private static boolean sameColumn(Vec3 a, Vec3 b) {
		return Math.abs(a.x - b.x) < 1e-6 && Math.abs(a.z - b.z) < 1e-6;
	}

	/** 照 {@code LivingEntity.jumpFromGround}：垂直速度變成 0.42，衝刺中再往面朝的方向加 0.2；伺服器記上跳躍的飢餓消耗({@link FakeHealth})。 */
	void jump() {
		Vec3 v = c.player.getDeltaMovement();
		double yaw = Math.toRadians(c.player.getYRot());
		Vec3 boost = c.player.isSprinting() ? new Vec3(-Math.sin(yaw) * 0.2, 0, Math.cos(yaw) * 0.2) : Vec3.ZERO;
		c.player.setDeltaMovement(v.x + boost.x, Math.max(0.42, v.y), v.z + boost.z);
		c.health.food.addExhaustion(c.player.isSprinting() ? FakeHealth.SPRINT_JUMP : FakeHealth.JUMP);
	}

	/**
	 * 玩家這一 tick 的移動，照原版的公式(javap 26.3 {@code KeyboardInput.tick}、{@code LocalPlayer.aiStep}、{@code LivingEntity.aiStep}、
	 * {@code travelInAir}、{@code travelInWater}、{@code handleOnClimbable}、{@code getFrictionInfluencedSpeed}、{@code jumpFromGround})：
	 * <ul>
	 * <li>輸入照 {@code LocalPlayer.modifyInput}：前後左右鍵各 ±1，乘 0.98；正在用物品時乘它的 {@code USE_EFFECTS}(預設 {@code UseEffects.DEFAULT} 的 0.2)，
	 *     潛行乘 {@code SNEAKING_SPEED} 屬性(0.3)，再照 {@code modifyInputSpeedForSquareMovement} 把斜向的輸入拉到方形邊界；照視角轉向後乘上加速度加到速度上。</li>
	 * <li>衝刺：按著衝刺鍵往前走時開始衝刺，正在用的物品不准衝刺時({@code UseEffects.canSprint}，預設不准)不能開始({@code LocalPlayer.canStartSprinting})；
	 *     已經在衝刺的不會因為開始用物品而停下({@code shouldStopRunSprinting} 不看它)。不往前或潛行時停下。</li>
	 * <li>跳躍鍵：在水裡(腳沒踩地，或水深超過 0.4 格)每 tick 往上加 0.04；否則站在地上就起跳，按著不放的話兩次起跳至少隔 10 tick。
	 *     在水裡按潛行每 tick 往下加 0.04。</li>
	 * <li>地面與空中：地面的加速度是移動速度屬性(0.1，衝刺 0.13)乘 0.216/摩擦³，空中 0.02(衝刺 0.026)。移動後水平速度乘摩擦
	 *     (地面是腳下方塊的摩擦 × 0.91，空中 0.91)，垂直速度減重力 0.08 再乘 0.98。</li>
	 * <li>梯子與藤蔓({@code onClimbable})：移動前水平速度限在 ±0.15、往下最多 0.15，潛行時不往下滑；撞到牆或按著跳躍鍵時垂直速度變成 0.2
	 *     (減重力、乘 0.98 之後每 tick 爬 0.1176 格)。</li>
	 * <li>水裡({@code EntityFluidInteraction} 算出碰到水，每 tick 用原版的計算更新 {@code isInWater} 與 {@code isEyeInFluid})：加速度 0.02，
	 *     移動後水平速度乘 0.8(衝刺 0.9)、垂直乘 0.8，再減重力的 1/16(往下慢慢沉；接近靜止時固定 -0.003)；撞到牆而且往上 0.6 格空著就往上跳出水面(0.3)。</li>
	 * </ul>
	 * 碰撞與跨台階交給原版({@code Entity.collide}，玩家 {@code maxUpStep} 0.6 格)。往下掉的距離累積成 {@code fallDistance}，落地、在水裡或在梯子上歸零；
	 * 落地時照原版扣摔落傷害({@link FakeHealth#fell})，在地上衝刺記上飢餓消耗。
	 * 沒有的：水流推動、衝刺游泳的姿勢、深海探索者與海豚的恩典、岩漿、撞牆時停止衝刺。導航走路不經過這裡，直接站到定點。
	 */
	void move() {
		var player = c.player;
		var keys = c.mc.options;
		float forward = (keys.keyUp.isDown() ? 1 : 0) - (keys.keyDown.isDown() ? 1 : 0);
		float strafe = (keys.keyLeft.isDown() ? 1 : 0) - (keys.keyRight.isDown() ? 1 : 0);
		boolean sneaking = keys.keyShift.isDown(), jumping = keys.keyJump.isDown();
		var use = player.isUsingItem() ? player.getUseItem().getOrDefault(DataComponents.USE_EFFECTS, UseEffects.DEFAULT) : null;
		if (forward <= 0 || sneaking) player.setSprinting(false);
		else if (keys.keySprint.isDown() && (use == null || use.canSprint())) player.setSprinting(true);
		boolean water = touchWater();
		boolean lava = touchLava();
		boolean inFluid = water || lava;
		boolean grounded = player.onGround();
		if (inFluid && sneaking) player.setDeltaMovement(player.getDeltaMovement().add(0, -WATER_PADDLE, 0));
		if (jumpWait > 0) jumpWait--;
		if (!jumping) {
			jumpWait = 0;
		} else if (water && (!grounded || player.getFluidHeight(FluidTags.WATER) > FLUID_JUMP_THRESHOLD)) {
			player.setDeltaMovement(player.getDeltaMovement().add(0, WATER_PADDLE, 0));
		} else if (lava && (!grounded || player.getFluidHeight(FluidTags.LAVA) > FLUID_JUMP_THRESHOLD)) {
			player.setDeltaMovement(player.getDeltaMovement().add(0, WATER_PADDLE, 0));
		} else if (grounded && jumpWait == 0) {
			jump();
			jumpWait = 10;
		}
		Vec2 keyed = new Vec2(strafe, forward);
		if (keyed.lengthSquared() > 0) {
			keyed = keyed.scale(INPUT_SCALE);
			if (use != null) keyed = keyed.scale(use.speedMultiplier());
			if (sneaking) keyed = keyed.scale((float) player.getAttributeValue(Attributes.SNEAKING_SPEED));
			keyed = (Vec2) Blank.call(LocalPlayer.class, null, "modifyInputSpeedForSquareMovement", new Class<?>[]{Vec2.class}, keyed);
		}
		Vec3 input = new Vec3(keyed.x, 0, keyed.y);
		if (input.lengthSqr() > 1) input = input.normalize();
		double speed = player.getAttributeValue(Attributes.MOVEMENT_SPEED);
		float slip = grounded ? c.blocks.clientBlock(BlockPos.containing(player.getX(), player.getY() - 0.5, player.getZ())).getBlock().getFriction() : 1;
		double push = inFluid ? WATER_PUSH : grounded ? speed * (0.216 / (slip * slip * slip)) : player.isSprinting() ? 0.026 : 0.02;
		double yaw = Math.toRadians(player.getYRot());
		input = input.scale(push);
		Vec3 v = player.getDeltaMovement().add(input.x * Math.cos(yaw) - input.z * Math.sin(yaw), 0, input.z * Math.cos(yaw) + input.x * Math.sin(yaw));
		boolean climbing = !inFluid && player.onClimbable();
		if (climbing) {
			player.fallDistance = 0;
			double down = Math.max(v.y, -CLIMB_SPEED);
			if (down < 0 && sneaking) down = 0;
			v = new Vec3(Math.clamp(v.x, -CLIMB_SPEED, CLIMB_SPEED), down, Math.clamp(v.z, -CLIMB_SPEED, CLIMB_SPEED));
		}
		double fromY = player.getY();
		boolean fallingIn = v.y <= 0;
		// 碰撞與跨上台階都交給原版(Entity.collide：站在地上撞到 maxUpStep 0.6 格以內的高度就墊上去)
		Vec3 moved = (Vec3) Blank.call(Entity.class, player, "collide", new Class<?>[]{Vec3.class}, v);
		boolean landed = v.y < 0 && moved.y != v.y;
		if (moved.y < 0) player.fallDistance -= moved.y;
		if (landed && !water && player.fallDistance > 0) c.health.fell(player.fallDistance);
		if (landed || water) player.fallDistance = 0;
		set(Entity.class, player, "onGround", landed);
		player.horizontalCollision = moved.x != v.x || moved.z != v.z;
		c.standAt(player.getX() + moved.x, player.getY() + moved.y, player.getZ() + moved.z);
		// 腳下撐著人的方塊(Entity.mainSupportingBlockPos)照原版 Entity.move 在移動之後更新
		Blank.call(Entity.class, player, "checkSupportingBlock", new Class<?>[]{boolean.class, Vec3.class}, landed, moved);
		int cm = Math.round((float) Math.sqrt(moved.x * moved.x + moved.z * moved.z) * 100);
		if (landed && player.isSprinting() && cm > 0) c.health.food.addExhaustion(FakeHealth.SPRINT_PER_CM * cm);
		Vec3 after = new Vec3(moved.x != v.x ? 0 : v.x, moved.y != v.y ? 0 : v.y, moved.z != v.z ? 0 : v.z);
		if (water) {
			if (player.horizontalCollision && player.onClimbable()) after = new Vec3(after.x, CLIMB_UP, after.z);
			double drag = player.isSprinting() ? 0.9 : 0.8;
			after = after.multiply(drag, 0.8, drag);
			double sink = GRAVITY / 16;
			if (!player.isSprinting()) {
				boolean resting = fallingIn && Math.abs(after.y - 0.005) >= 0.003 && Math.abs(after.y - sink) < 0.003;
				after = new Vec3(after.x, resting ? -0.003 : after.y - sink, after.z);
			}
			player.setDeltaMovement(after);
			if (player.horizontalCollision && player.isFree(after.x, after.y + 0.6 - player.getY() + fromY, after.z)) {
				player.setDeltaMovement(after.x, WATER_HOP, after.z);
			}
			return;
		}
		if (lava) {
			// 26.3 javap LivingEntity.travelInLava：淺岩漿阻力 (0.5, 0.8, 0.5)，深岩漿全軸 0.5，重力減 0.08/4 = 0.02，撞牆跳出 0.3
			boolean shallow = player.getFluidHeight(FluidTags.LAVA) <= FLUID_JUMP_THRESHOLD;
			after = shallow ? after.multiply(0.5, 0.8, 0.5) : after.scale(0.5);
			after = after.add(0, -GRAVITY / 4.0, 0);
			player.setDeltaMovement(after);
			if (player.horizontalCollision && player.isFree(after.x, after.y + 0.6 - player.getY() + fromY, after.z)) {
				player.setDeltaMovement(after.x, WATER_HOP, after.z);
			}
			return;
		}
		if ((player.horizontalCollision || jumping) && player.onClimbable()) after = new Vec3(after.x, CLIMB_UP, after.z);
		double drag = grounded ? slip * 0.91 : 0.91;
		player.setDeltaMovement(after.x * drag, (after.y - GRAVITY) * 0.98, after.z * drag);
	}

	/** 用原版的計算更新玩家碰到的流體({@code Entity.updateFluidInteraction} 的前半，不推動玩家)，回傳在不在水裡。 */
	private boolean touchWater() {
		var player = c.player;
		set(Entity.class, player, "wasEyeInWater", player.isEyeInFluid(FluidTags.WATER));
		var fluids = (net.minecraft.world.entity.EntityFluidInteraction) Blank.get(Entity.class, player, "fluidInteraction");
		fluids.update(player, false);
		boolean water = fluids.isInFluid(FluidTags.WATER);
		set(Entity.class, player, "wasTouchingWater", water);
		return water;
	}

	/** 讀取剛更新過的 {@code EntityFluidInteraction}，回傳玩家是否在岩漿裡。 */
	private boolean touchLava() {
		var fluids = (net.minecraft.world.entity.EntityFluidInteraction) Blank.get(Entity.class, c.player, "fluidInteraction");
		return fluids.isInFluid(FluidTags.LAVA);
	}
}
