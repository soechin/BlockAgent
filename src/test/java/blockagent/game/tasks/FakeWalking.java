package blockagent.game.tasks;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

import static blockagent.game.tasks.Blank.set;

/** {@link FakeClient} 的移動：導航走到(沿路線逐格走，會上一格台階、往下跳、開門；找不到路的時間到就站到終點)，以及依按鍵照原版公式的走動、跳躍與落下。 */
final class FakeWalking {
	private final FakeClient c;

	private int navStarted;
	private long navStartedAt;
	private int walkTicks = -1;
	private Vec3 walkTo;
	private Vec3 walkGoal;
	private long walkGoalAt;
	/** 這一趟導航還沒走到的站(平地上找得到路時)；null 是照時間直接站到終點。 */
	private List<Vec3> route;
	/** 上一次替導航開門是哪個 tick；門沒開的話隔 {@link #DOOR_RETRY_TICKS} 再按一次。 */
	private long doorUsedAt = Long.MIN_VALUE / 2;
	private static final int DOOR_RETRY_TICKS = 10;
	/** 起跳後還要幾個 tick 才能再跳(按著跳躍鍵時)。 */
	private int jumpWait;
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

	void tick() {
		walk();
		move();
	}

	void walk() {
		if (c.harness.nav.started != navStarted) {
			navStarted = c.harness.nav.started;
			navStartedAt = c.harness.tick;
		}
		if (!c.harness.nav.busy) return;
		if (c.noPath) {
			c.harness.nav.busy = false;
		} else if (walkTo != null) {
			if (c.harness.tick - navStartedAt < walkTicks) return;
			c.standAt(walkTo.x, walkTo.y, walkTo.z);
			c.harness.nav.busy = false;
		} else if (c.ticksPerBlock >= 0) {
			if (c.harness.tick == navStartedAt) {
				walkGoal = nearestReached(c.harness.nav.goal);
				walkGoalAt = walkGoal == null ? Long.MAX_VALUE : c.harness.tick + (long) Math.ceil(walkGoal.distanceTo(c.player.position()) * c.ticksPerBlock);
				route = walkGoal == null ? null : c.routes.route(c.player, walkGoal, true);
				if (route != null) route = new ArrayList<>(route);
			}
			if (route != null) {
				follow();
				return;
			}
			if (c.harness.tick < walkGoalAt) return;
			c.standAt(walkGoal.x, walkGoal.y, walkGoal.z);
			c.harness.nav.busy = false;
		}
	}

	/**
	 * 沿路線走這一 tick 的距離(每格 {@code ticksPerBlock} 個 tick，上下也算)，走到最後一站導航就停下。下一站是關著的門或柵欄門就先對它按右鍵
	 * (正式的導航也會自己開門)，等客戶端看到它開了再走；不會隨手關上。
	 */
	private void follow() {
		double left = c.ticksPerBlock == 0 ? Double.MAX_VALUE : 1.0 / c.ticksPerBlock;
		if (c.harness.tick == navStartedAt && !route.get(route.size() - 1).equals(c.player.position())) {
			carry(c.player.position());
			return;
		}
		while (!route.isEmpty()) {
			Vec3 stop = route.get(0), at = c.player.position();
			BlockPos cell = BlockPos.containing(stop.x, stop.y, stop.z);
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
			route.remove(0);
		}
		c.harness.nav.busy = false;
	}

	/** 導航把玩家帶到這裡；腳下沒東西踩(升上台階、走到要跳下去的那一格上方)時不讓重力把他拉下去，那一段由導航帶著走。 */
	private void carry(Vec3 to) {
		c.standAt(to.x, to.y, to.z);
		if (c.level.getBlockCollisions(null, c.player.getBoundingBox().deflate(1e-4, 0, 1e-4).move(0, -0.01, 0)).iterator().hasNext()) return;
		Vec3 v = c.player.getDeltaMovement();
		c.player.setDeltaMovement(v.x, 0, v.z);
	}

	/** 離玩家最近、算是到了目標、站得住(腳和頭是空的、腳下不是空的)的那一格的腳底中心；{@link FakeRoutes#RANGE} 格內沒有回 null。不看中間有沒有路。 */
	Vec3 nearestReached(blockagent.core.nav.Goal goal) {
		BlockPos feet = c.player.blockPosition();
		BlockPos best = null;
		int r = FakeRoutes.RANGE;
		for (BlockPos at : BlockPos.betweenClosed(feet.offset(-r, -r, -r), feet.offset(r, r, r))) {
			if (!goal.reached(at.getX(), at.getY(), at.getZ())) continue;
			if (!c.blocks.clientBlock(at).isAir() || !c.blocks.clientBlock(at.above()).isAir() || c.blocks.clientBlock(at.below()).isAir()) continue;
			if (best == null || at.distSqr(feet) < best.distSqr(feet)) best = at.immutable();
		}
		return best == null ? null : Vec3.atBottomCenterOf(best);
	}

	/** 照 {@code LivingEntity.jumpFromGround}：垂直速度變成 0.42，衝刺中再往面朝的方向加 0.2。 */
	void jump() {
		Vec3 v = c.player.getDeltaMovement();
		double yaw = Math.toRadians(c.player.getYRot());
		Vec3 boost = c.player.isSprinting() ? new Vec3(-Math.sin(yaw) * 0.2, 0, Math.cos(yaw) * 0.2) : Vec3.ZERO;
		c.player.setDeltaMovement(v.x + boost.x, Math.max(0.42, v.y), v.z + boost.z);
	}

	/**
	 * 玩家這一 tick 的移動，照原版的公式(javap 26.3 {@code KeyboardInput.tick}、{@code LocalPlayer.aiStep}、{@code LivingEntity.aiStep}、
	 * {@code travelInAir}、{@code travelInWater}、{@code handleOnClimbable}、{@code getFrictionInfluencedSpeed}、{@code jumpFromGround})：
	 * <ul>
	 * <li>輸入：前後左右鍵各 ±1，潛行乘 0.3、兩軸再各乘 0.98，長度超過 1 才正規化；照視角轉向後乘上加速度加到速度上。</li>
	 * <li>跳躍鍵：在水裡(腳沒踩地，或水深超過 0.4 格)每 tick 往上加 0.04；否則站在地上就起跳，按著不放的話兩次起跳至少隔 10 tick。
	 *     在水裡按潛行每 tick 往下加 0.04。</li>
	 * <li>地面與空中：地面的加速度是移動速度屬性(0.1，衝刺 0.13)乘 0.216/摩擦³，空中 0.02(衝刺 0.026)。移動後水平速度乘摩擦
	 *     (地面是腳下方塊的摩擦 × 0.91，空中 0.91)，垂直速度減重力 0.08 再乘 0.98。</li>
	 * <li>梯子與藤蔓({@code onClimbable})：移動前水平速度限在 ±0.15、往下最多 0.15，潛行時不往下滑；撞到牆或按著跳躍鍵時垂直速度變成 0.2
	 *     (減重力、乘 0.98 之後每 tick 爬 0.1176 格)。</li>
	 * <li>水裡({@code EntityFluidInteraction} 算出碰到水，每 tick 用原版的計算更新 {@code isInWater} 與 {@code isEyeInFluid})：加速度 0.02，
	 *     移動後水平速度乘 0.8(衝刺 0.9)、垂直乘 0.8，再減重力的 1/16(往下慢慢沉；接近靜止時固定 -0.003)；撞到牆而且往上 0.6 格空著就往上跳出水面(0.3)。</li>
	 * </ul>
	 * 碰撞與跨台階交給原版({@code Entity.collide}，玩家 {@code maxUpStep} 0.6 格)。往下掉的距離累積成 {@code fallDistance}，落地、在水裡或在梯子上歸零。
	 * 沒有的：水流推動、衝刺游泳的姿勢、深海探索者與海豚的恩典、岩漿、使用物品時減速。導航走路不經過這裡，直接站到定點。
	 */
	void move() {
		var player = c.player;
		var keys = c.mc.options;
		float forward = (keys.keyUp.isDown() ? 1 : 0) - (keys.keyDown.isDown() ? 1 : 0);
		float strafe = (keys.keyLeft.isDown() ? 1 : 0) - (keys.keyRight.isDown() ? 1 : 0);
		boolean sneaking = keys.keyShift.isDown(), jumping = keys.keyJump.isDown();
		if (forward <= 0 || sneaking) player.setSprinting(false);
		else if (keys.keySprint.isDown()) player.setSprinting(true);
		boolean water = touchWater();
		boolean grounded = player.onGround();
		if (water && sneaking) player.setDeltaMovement(player.getDeltaMovement().add(0, -WATER_PADDLE, 0));
		if (jumpWait > 0) jumpWait--;
		if (!jumping) {
			jumpWait = 0;
		} else if (water && (!grounded || player.getFluidHeight(FluidTags.WATER) > FLUID_JUMP_THRESHOLD)) {
			player.setDeltaMovement(player.getDeltaMovement().add(0, WATER_PADDLE, 0));
		} else if (grounded && jumpWait == 0) {
			jump();
			jumpWait = 10;
		}
		Vec3 input = new Vec3(strafe, 0, forward).scale((sneaking ? 0.3 : 1) * 0.98);
		if (input.lengthSqr() > 1) input = input.normalize();
		double speed = player.getAttributeValue(Attributes.MOVEMENT_SPEED);
		float slip = grounded ? c.blocks.clientBlock(BlockPos.containing(player.getX(), player.getY() - 0.5, player.getZ())).getBlock().getFriction() : 1;
		double push = water ? WATER_PUSH : grounded ? speed * (0.216 / (slip * slip * slip)) : player.isSprinting() ? 0.026 : 0.02;
		double yaw = Math.toRadians(player.getYRot());
		input = input.scale(push);
		Vec3 v = player.getDeltaMovement().add(input.x * Math.cos(yaw) - input.z * Math.sin(yaw), 0, input.z * Math.cos(yaw) + input.x * Math.sin(yaw));
		boolean climbing = !water && player.onClimbable();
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
		if (landed || water) player.fallDistance = 0;
		set(Entity.class, player, "onGround", landed);
		player.horizontalCollision = moved.x != v.x || moved.z != v.z;
		c.standAt(player.getX() + moved.x, player.getY() + moved.y, player.getZ() + moved.z);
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
}
