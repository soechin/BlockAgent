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
 * 游泳、上岸、梯子與藤蔓的執行驅動：
 * {@link MoveKind#SWIM}、{@link MoveKind#EXIT_WATER}、{@link MoveKind#CLIMB_UP}、{@link MoveKind#CLIMB_DOWN}。
 *
 * <p>到達半徑與高度容許值這些門檻是對著離線執行器測試(原版碰撞與按鍵物理)調出來的，
 * 沒有逐一量過邊界，也沒有在實機量過(未驗證)。
 */
final class WaterClimbDrivers {
	/** 水中水平到達容許半徑(格；水流推動下保留較寬鬆容許值)。 */
	private static final double SWIM_ARRIVAL = 0.38;
	/** 上岸時目標乾地的水平到達容許半徑(格)。 */
	private static final double EXIT_ARRIVAL = 0.34;
	/** 攀爬梯子/藤蔓時的水平居中門檻(超過才輕微往格心拉回)。 */
	private static final double CLIMB_CENTER_TOL = 0.14;
	/** 往上游算到達時，高度可以比終點那格的底低多少(格)。 */
	private static final double SWIM_UP_Y_SLACK = 0.15;
	/** 往下潛算到達時，高度可以比終點那格的底高多少(格)。 */
	private static final double SWIM_DOWN_Y_SLACK = 0.25;
	/** 水平游動算到達時，高度與終點那格的底的容許差(格；浮在水面時人會上下晃)。 */
	private static final double SWIM_LEVEL_Y_TOL = 0.6;
	/** 下潛時高出終點這麼多(格)以上才按潛行往下。 */
	private static final double DIVE_ABOVE = 0.1;
	/** 水平游動時低於終點加這個高度(格)就按跳維持浮力。 */
	private static final double FLOAT_BELOW = 0.05;
	/** 水平游動時高出終點這麼多(格)以上就按潛行壓下來。 */
	private static final double SINK_ABOVE = 0.45;
	/** 上岸算到達時，高度可以比岸上站面低多少(格)。 */
	private static final double EXIT_Y_SLACK = 0.12;
	/** 上岸時比岸上站面低這麼多(格)以上就繼續按跳。 */
	private static final double EXIT_JUMP_BELOW = 0.05;
	/** 攀爬算到達的水平半徑(格；貼著梯子時人偏在格子一側)。 */
	private static final double CLIMB_ARRIVAL = 0.42;
	/** 往上爬算到達時，高度可以比終點那格的底低多少(格)。 */
	private static final double CLIMB_UP_Y_SLACK = 0.08;
	/** 往下爬算到達時，高度可以比終點那格的底高多少(格)。 */
	private static final double CLIMB_DOWN_Y_SLACK = 0.16;

	private WaterClimbDrivers() {
	}

	/** 這個檔案提供的驅動。 */
	static Map<MoveKind, StepDriver> drivers() {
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

			boolean yReached = dy > 0 ? p.getY() >= step.toY() - SWIM_UP_Y_SLACK
				: dy < 0 ? p.getY() <= step.toY() + SWIM_DOWN_Y_SLACK
				: Math.abs(p.getY() - step.toY()) <= SWIM_LEVEL_Y_TOL;
			if (hDist <= SWIM_ARRIVAL && yReached) {
				return StepOutcome.DONE;
			}

			WalkDrivers.steerHorizontal(ctx, tx, tz, false);
			boolean inWater = p.isInWater();
			boolean inLava = p.isInLava();
			if (inWater || inLava) {
				if (dy > 0) {
					ctx.body().press(Body.Key.JUMP);
				} else if (dy < 0 && inWater) {
					if (p.getY() > step.toY() + DIVE_ABOVE) ctx.body().press(Body.Key.SNEAK);
				} else {
					// 水平游動：深水/岩漿(未踩地)下沉或眼睛浸液體時按 JUMP 維持浮力；1 格淺水踩地走時不亂跳
					boolean eyeInFluid = p.isEyeInFluid(FluidTags.WATER) || p.isEyeInFluid(FluidTags.LAVA);
					if (eyeInFluid || (!p.onGround() && p.getY() < step.toY() + FLOAT_BELOW)) {
						ctx.body().press(Body.Key.JUMP);
					} else if (inWater && !p.onGround() && p.getY() > step.toY() + SINK_ABOVE) {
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

			boolean inFluid = p.isInWater() || p.isInLava();
			if (hDist <= EXIT_ARRIVAL && p.getY() >= destY - EXIT_Y_SLACK && p.onGround() && !inFluid) {
				return StepOutcome.DONE;
			}

			WalkDrivers.steerHorizontal(ctx, tx, tz, false);
			boolean climbingBank = step.toY() > step.fromY();
			if (climbingBank) {
				// 往高一格岸邊游並持續按 JUMP：撞到岸邊時原版 jumpOutOfFluid 會給予 0.3 上跳速度上岸
				if (inFluid || p.getY() < destY - EXIT_JUMP_BELOW) {
					ctx.body().press(Body.Key.JUMP);
				}
			} else if (inFluid && (p.getY() < destY - EXIT_JUMP_BELOW || p.horizontalCollision)) {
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

			if (p.getY() >= step.toY() - CLIMB_UP_Y_SLACK && hDist <= CLIMB_ARRIVAL) {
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

			if (p.getY() <= step.toY() + CLIMB_DOWN_Y_SLACK && hDist <= CLIMB_ARRIVAL) {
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
