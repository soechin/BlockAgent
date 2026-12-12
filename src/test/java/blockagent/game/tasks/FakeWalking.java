package blockagent.game.tasks;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

import static blockagent.game.tasks.Blank.set;

/** {@link FakeClient} 的移動：導航走到(平地上沿路線逐格走、會開門；有高低差的時間到就站到終點)，以及依按鍵照原版公式的走動、跳躍與落下。 */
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
	/** 起跳後還要幾個 tick 才能再跳。 */
	private int jumpWait;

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
				route = walkGoal == null || walkGoal.y != c.player.getY() ? null : c.routes.route(c.player, walkGoal, true);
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
	 * 沿路線走這一 tick 的距離(每格 {@code ticksPerBlock} 個 tick)，走到最後一站導航就停下。下一站是關著的門或柵欄門就先對它按右鍵
	 * (正式的導航也會自己開門)，等客戶端看到它開了再走；不會隨手關上。
	 */
	private void follow() {
		double left = c.ticksPerBlock == 0 ? Double.MAX_VALUE : 1.0 / c.ticksPerBlock;
		if (c.harness.tick == navStartedAt && !route.get(route.size() - 1).equals(c.player.position())) return;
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
				c.standAt(to.x, to.y, to.z);
				return;
			}
			c.standAt(stop.x, stop.y, stop.z);
			left -= gap;
			route.remove(0);
		}
		c.harness.nav.busy = false;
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
	 * 玩家這一 tick 的移動，照原版在地面與空中的公式(javap 26.3 {@code KeyboardInput.tick}、{@code LivingEntity.aiStep}、
	 * {@code travelInAir}、{@code getFrictionInfluencedSpeed}、{@code jumpFromGround})：
	 * 前後左右鍵合成單位向量，潛行乘 0.3、兩軸再各乘 0.98；地面上加速度是移動速度屬性(0.1，衝刺 0.13)乘 0.216/摩擦³，空中是 0.02；
	 * 加到速度上、照視角轉向，帶著原版的碰撞與跨台階({@code Entity.collide}，玩家 {@code maxUpStep} 0.6 格)移動；之後水平速度乘摩擦(地面是腳下方塊的摩擦 × 0.91，
	 * 空中 0.91)，垂直速度減重力 0.08 再乘 0.98。按著跳躍鍵且站在地上就起跳，兩次起跳至少隔 10 tick。
	 * 往下掉的距離累積成 {@code fallDistance}，落地歸零。
	 * 沒有的：被生物推擠、水與梯子、使用物品時減速。導航走路不經過這裡，直接站到定點。
	 */
	void move() {
		var player = c.player;
		var keys = c.mc.options;
		float forward = (keys.keyUp.isDown() ? 1 : 0) - (keys.keyDown.isDown() ? 1 : 0);
		float strafe = (keys.keyLeft.isDown() ? 1 : 0) - (keys.keyRight.isDown() ? 1 : 0);
		boolean sneaking = keys.keyShift.isDown();
		if (forward <= 0 || sneaking) player.setSprinting(false);
		else if (keys.keySprint.isDown()) player.setSprinting(true);
		if (jumpWait > 0) jumpWait--;
		if (keys.keyJump.isDown() && player.onGround() && jumpWait == 0) {
			jump();
			jumpWait = 10;
		}
		boolean grounded = player.onGround();
		float slip = grounded ? c.blocks.clientBlock(BlockPos.containing(player.getX(), player.getY() - 0.5, player.getZ())).getBlock().getFriction() : 1;
		double push = grounded ? player.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.MOVEMENT_SPEED) * (0.216 / (slip * slip * slip))
			: player.isSprinting() ? 0.026 : 0.02;
		Vec3 input = new Vec3(strafe, 0, forward);
		if (input.lengthSqr() > 1) input = input.normalize();
		input = input.scale((sneaking ? 0.3 : 1) * 0.98 * push);
		double yaw = Math.toRadians(player.getYRot());
		Vec3 v = player.getDeltaMovement().add(input.x * Math.cos(yaw) - input.z * Math.sin(yaw), 0, input.z * Math.cos(yaw) + input.x * Math.sin(yaw));
		// 碰撞與跨上台階都交給原版(Entity.collide：站在地上撞到 maxUpStep 0.6 格以內的高度就墊上去)
		Vec3 moved = (Vec3) Blank.call(Entity.class, player, "collide", new Class<?>[]{Vec3.class}, v);
		boolean landed = v.y < 0 && moved.y != v.y;
		if (moved.y < 0) player.fallDistance -= moved.y;
		if (landed) player.fallDistance = 0;
		set(Entity.class, player, "onGround", landed);
		player.horizontalCollision = moved.x != v.x || moved.z != v.z;
		c.standAt(player.getX() + moved.x, player.getY() + moved.y, player.getZ() + moved.z);
		double drag = grounded ? slip * 0.91 : 0.91;
		player.setDeltaMovement(moved.x != v.x ? 0 : v.x * drag, ((moved.y != v.y ? 0 : v.y) - 0.08) * 0.98, moved.z != v.z ? 0 : v.z * drag);
	}
}
