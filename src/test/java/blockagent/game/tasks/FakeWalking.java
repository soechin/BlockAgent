package blockagent.game.tasks;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import static blockagent.game.tasks.Blank.set;

/** {@link FakeClient} 的移動：導航走到(不看中間有沒有路)與原地跳。 */
final class FakeWalking {
	private final FakeClient c;

	private int navStarted;
	private long navStartedAt;
	private int walkTicks = -1;
	private Vec3 walkTo;
	private Vec3 walkGoal;
	private long walkGoalAt;
	private double jumpFrom;
	private double jumpSpeed;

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
		tickJump();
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
			}
			if (c.harness.tick < walkGoalAt) return;
			c.standAt(walkGoal.x, walkGoal.y, walkGoal.z);
			c.harness.nav.busy = false;
		}
	}

	/** 離玩家最近、算是到了目標、站得住(腳和頭是空的、腳下不是空的)的那一格的腳底中心；16 格內沒有回 null。不看中間有沒有路。 */
	Vec3 nearestReached(blockagent.core.nav.Goal goal) {
		BlockPos feet = c.player.blockPosition();
		BlockPos best = null;
		for (BlockPos at : BlockPos.betweenClosed(feet.offset(-16, -16, -16), feet.offset(16, 16, 16))) {
			if (!goal.reached(at.getX(), at.getY(), at.getZ())) continue;
			if (!c.blocks.clientBlock(at).isAir() || !c.blocks.clientBlock(at.above()).isAir() || c.blocks.clientBlock(at.below()).isAir()) continue;
			if (best == null || at.distSqr(feet) < best.distSqr(feet)) best = at.immutable();
		}
		return best == null ? null : Vec3.atBottomCenterOf(best);
	}

	void jump() {
		jumpFrom = c.player.getY();
		jumpSpeed = 0.42;
		set(Entity.class, c.player, "onGround", false);
	}

	/** 跳起來之後照 {@code LivingEntity.travel}：每 tick 先移動，再減重力 0.08、乘 0.98；往下掉的距離累積成 {@code fallDistance}，回到起跳的高度就落地。 */
	void tickJump() {
		if (c.player.onGround()) return;
		double y = c.player.getY() + jumpSpeed;
		if (jumpSpeed < 0) c.player.fallDistance -= jumpSpeed;
		jumpSpeed = (jumpSpeed - 0.08) * 0.98;
		if (y <= jumpFrom) {
			y = jumpFrom;
			c.player.fallDistance = 0;
			set(Entity.class, c.player, "onGround", true);
		}
		c.standAt(c.player.getX(), y, c.player.getZ());
	}
}
