package blockagent.game.nav;

import blockagent.core.body.Channel;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.PathStep;
import blockagent.game.act.Body;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.tags.FluidTags;

import java.util.EnumMap;
import java.util.Map;
import java.util.Set;

/**
 * R93 第 5 期游泳、上岸、梯子與藤蔓執行驅動：
 * {@link MoveKind#SWIM}、{@link MoveKind#EXIT_WATER}、{@link MoveKind#CLIMB_UP}、{@link MoveKind#CLIMB_DOWN}。
 */
final class WaterClimbDrivers {
	/** 水中水平到達容許半徑(格；水流推動下保留較寬鬆容許值)。 */
	private static final double SWIM_ARRIVAL = 0.38;
	/** 上岸時目標乾地的水平到達容許半徑(格)。 */
	private static final double EXIT_ARRIVAL = 0.34;
	/** 攀爬梯子/藤蔓時的水平居中門檻(超過才輕微往格心拉回)。 */
	private static final double CLIMB_CENTER_TOL = 0.14;

	private WaterClimbDrivers() {
	}

	/** 建立第 5 期新增的驅動映射表。 */
	static Map<MoveKind, StepDriver> phase5Drivers() {
		Map<MoveKind, StepDriver> map = new EnumMap<>(MoveKind.class);
		map.put(MoveKind.SWIM, new SwimDriver());
		map.put(MoveKind.EXIT_WATER, new ExitWaterDriver());
		map.put(MoveKind.CLIMB_UP, new ClimbUpDriver());
		map.put(MoveKind.CLIMB_DOWN, new ClimbDownDriver());
		return map;
	}

	// ---- 1. SWIM：水中游動(水平、上浮、下潛與從陸地入水) ----

	private static final class SwimDriver implements StepDriver {
		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			return WalkDrivers.moveChannels(ctx);
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			return true;
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());
			int dy = step.toY() - step.fromY();

			boolean yReached = dy > 0 ? p.getY() >= step.toY() - 0.15
				: dy < 0 ? p.getY() <= step.toY() + 0.25
				: Math.abs(p.getY() - step.toY()) <= 0.6;
			if (hDist <= SWIM_ARRIVAL && yReached) {
				return StepOutcome.DONE;
			}

			WalkDrivers.steerHorizontal(ctx, tx, tz, false);
			if (p.isInWater()) {
				if (dy > 0) {
					ctx.body().press(Body.Key.JUMP);
				} else if (dy < 0) {
					if (p.getY() > step.toY() + 0.1) ctx.body().press(Body.Key.SNEAK);
				} else {
					// 水平游動：深水(未踩地)下沉或眼睛浸水時輕按 JUMP 維持浮力；1 格淺水踩地走時不亂跳
					if (p.isEyeInFluid(FluidTags.WATER) || (!p.onGround() && p.getY() < step.toY() + 0.05)) {
						ctx.body().press(Body.Key.JUMP);
					} else if (!p.onGround() && p.getY() > step.toY() + 0.45) {
						ctx.body().press(Body.Key.SNEAK);
					}
				}
			}
			return StepOutcome.RUNNING;
		}
	}

	// ---- 2. EXIT_WATER：從水上岸(同高度乾地或高一格岸邊) ----

	private static final class ExitWaterDriver implements StepDriver {
		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			return WalkDrivers.moveChannels(ctx);
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			return p == null || p.onGround();
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double destY = WalkDrivers.expectedDestY(ctx, step);
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

			if (hDist <= EXIT_ARRIVAL && p.getY() >= destY - 0.12 && p.onGround() && !p.isInWater()) {
				return StepOutcome.DONE;
			}

			WalkDrivers.steerHorizontal(ctx, tx, tz, false);
			boolean climbingBank = step.toY() > step.fromY();
			if (climbingBank) {
				// 往高一格岸邊游並持續按 JUMP：撞到岸邊時原版 jumpOutOfFluid 會給予 0.3 上跳速度上岸
				if (p.isInWater() || p.getY() < destY - 0.05) {
					ctx.body().press(Body.Key.JUMP);
				}
			} else if (p.isInWater() && (p.getY() < destY - 0.05 || p.horizontalCollision)) {
				ctx.body().press(Body.Key.JUMP);
			}
			return StepOutcome.RUNNING;
		}
	}

	// ---- 3. CLIMB_UP：沿梯子或藤蔓往上爬 ----

	private static final class ClimbUpDriver implements StepDriver {
		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			return WalkDrivers.moveChannels(ctx);
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			return true;
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

			if (p.getY() >= step.toY() - 0.08 && hDist <= 0.42) {
				return StepOutcome.DONE;
			}

			if (hDist > CLIMB_CENTER_TOL || !p.onClimbable()) {
				WalkDrivers.steerHorizontal(ctx, tx, tz, false);
			}
			// 在梯子/藤蔓上按 JUMP 觸發原版 CLIMB_UP(vy=0.2)，無需鎖定牆面朝向
			ctx.body().press(Body.Key.JUMP);
			return StepOutcome.RUNNING;
		}
	}

	// ---- 4. CLIMB_DOWN：沿梯子或藤蔓往下爬(含從平台跨入梯井頂) ----

	private static final class ClimbDownDriver implements StepDriver {
		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			return WalkDrivers.moveChannels(ctx);
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			return p == null || p.onClimbable() || p.onGround();
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

			if (p.getY() <= step.toY() + 0.16 && hDist <= 0.42) {
				return StepOutcome.DONE;
			}

			// 還沒進入梯子格(例如從平台跨進梯井頂)或偏離格心時，往格心走進梯子；進入後放開 JUMP/SNEAK 安全下滑
			if (hDist > CLIMB_CENTER_TOL || !p.onClimbable()) {
				WalkDrivers.steerHorizontal(ctx, tx, tz, false);
			}
			return StepOutcome.RUNNING;
		}
	}
}
