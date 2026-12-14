package blockagent.game.nav;

import blockagent.core.body.Channel;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.PathStep;
import blockagent.core.result.Outcome;
import blockagent.core.world.DoorwayPolicy;
import blockagent.game.act.Confirm;
import blockagent.game.act.Moves;
import blockagent.game.act.UseBlock;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 帶紅石開關的鐵門通行驅動({@link MoveKind#PASS_IRON_DOOR})：
 * 支援壓力板(走上站定等待，絕不按右鍵)、按鈕與拉桿(透過 {@link UseBlock} 在 {@link Moves#asNavAim} 下明確點擊開關，
 * 等伺服器確認開關啟動且鐵門實際開啟後，沿門洞中線通過)。
 */
final class IronDoorDriver implements StepDriver {
	private UseBlock activating;
	private int syncCount;
	private final WalkDrivers.StallMonitor stall = new WalkDrivers.StallMonitor();

	static Map<MoveKind, StepDriver> drivers() {
		return Map.of(MoveKind.PASS_IRON_DOOR, new IronDoorDriver());
	}

	private static boolean needsOpening(NavWindow.DoorInfo info) {
		return info.blocked() || (info.pos() != null && !info.open());
	}

	@Override
	public Set<Channel> requiredChannels(Context ctx, PathStep step) {
		if (activating != null) return WalkDrivers.moveChannels(ctx);
		NavWindow.DoorInfo info = NavWindow.inspectDoorway(ctx.mc().level,
			step.fromX(), step.fromY(), step.fromZ(), step.toX(), step.toY(), step.toZ());
		if (!needsOpening(info) || info.plateWillPower()) {
			return WalkDrivers.moveChannels(ctx);
		}
		return Channel.ALL;
	}

	@Override
	public boolean canReroute(Context ctx, PathStep step) {
		return ctx.mc().player == null || ctx.mc().player.onGround();
	}

	@Override
	public void begin(Context ctx, PathStep step) {
		clearState();
	}

	@Override
	public void reset(Minecraft mc) {
		clearState();
	}

	private void clearState() {
		if (activating != null) activating.reset();
		activating = null;
		syncCount = 0;
		stall.reset();
	}

	@Override
	public StepOutcome tick(Context ctx, PathStep step) {
		Minecraft mc = ctx.mc();
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null) return StepOutcome.RUNNING;

		double tx = step.toX() + 0.5;
		double tz = step.toZ() + 0.5;
		double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

		NavWindow.DoorInfo info = NavWindow.inspectDoorway(mc.level,
			step.fromX(), step.fromY(), step.fromZ(), step.toX(), step.toY(), step.toZ());

		// 鐵門已開且不再擋路：結束任何開關等待，沿門洞中線穿過
		if (!needsOpening(info)) {
			if (activating != null) {
				activating.reset();
				activating = null;
			}
			syncCount = 0;
			double tol = WalkDrivers.isStraightContinuation(ctx, step) ? WalkDrivers.SMOOTH_ARRIVAL : WalkDrivers.TIGHT_ARRIVAL;
			if (hDist <= tol && Math.abs(p.getY() - step.toY()) <= WalkDrivers.ARRIVAL_Y_TOL) {
				return StepOutcome.DONE;
			}
			if (stall.updateStalled(hDist) && WalkDrivers.blockedByEntity(ctx, step)) {
				return StepOutcome.entityBlocked("entity_blocking_iron_door");
			}
			WalkDrivers.steerThroughDoorway(ctx, step, true, WalkDrivers.canSprintNow(ctx, step, false, hDist));
			return StepOutcome.running("walk_through_iron_door");
		}

		// 若已送出按鈕/拉桿點擊，先等伺服器確認開關變化
		if (activating != null) {
			return awaitSwitch(ctx, step);
		}

		// 1) 壓力板供電：對齊壓力板中心站定等鐵門開，絕不按右鍵
		int dx = Integer.compare(step.toX(), step.fromX());
		int dz = Integer.compare(step.toZ(), step.fromZ());
		if (info.plateWillPower()) {
			standOnPlate(ctx, p, step.fromX(), step.fromZ());
			return StepOutcome.running("wait_iron_plate");
		}

		// 2) 手動開關(按鈕或拉桿)
		NavWindow.ManualSwitch sw = NavWindow.findReachableManualSwitch(mc.level, p, info.pos(), info.moveDir(), info.exitDoor());
		if (sw == null) {
			BlockPos doorLower = info.pos();
			// 人在關著的門格裡，開這扇門的壓力板在身後那一格(踩板進門後門又關上，或一開始就站在門格裡)：
			// 退回去踩板，門開了再照上面的分支穿過去
			BlockPos behind = new BlockPos(step.fromX() - dx, step.fromY(), step.fromZ() - dz);
			if (doorLower != null && info.exitDoor() && NavWindow.platePowersDoor(mc.level, behind, doorLower)) {
				standOnPlate(ctx, p, behind.getX(), behind.getZ());
				return StepOutcome.running("back_to_iron_plate");
			}
			// 先確認這一側是否還有開關(可能玩家離格心稍遠導致觸及不到)
			if (doorLower != null && NavWindow.hasAccessibleSwitch(mc.level, step.fromX(), step.fromY(), step.fromZ(), doorLower, info.moveDir())) {
				WalkDrivers.steerHorizontal(ctx, step.fromX() + 0.5, step.fromZ() + 0.5, false);
				return StepOutcome.running("approach_iron_switch");
			}
			return StepOutcome.replan("iron_door_no_switch");
		}

		// 按鈕已經按下但鐵門紅石更新尚未送到：站著等伺服器同步，不重複點第二下
		if (sw.powered()) {
			WalkDrivers.steerThroughDoorway(ctx, step, false, false);
			if (++syncCount > Confirm.BLOCK_USED.ticks()) {
				return StepOutcome.replan("iron_door_did_not_open");
			}
			return StepOutcome.running("wait_iron_door_sync");
		}

		// 不換手：原版點按鈕/拉桿會先觸發開關而不會消耗手上方塊
		activating = new UseBlock(ctx.guard(), ctx.tracker(), ctx.hands(), sw.pos(), NavWindow::isSwitchPowered)
			.face(sw.face())
			.serverConfirmed();
		return awaitSwitch(ctx, step);
	}

	/** 走到 (plateX, plateZ) 那一格壓力板的中心站定，等鐵門開；不按右鍵。 */
	private static void standOnPlate(Context ctx, LocalPlayer p, int plateX, int plateZ) {
		double cx = plateX + 0.5, cz = plateZ + 0.5;
		boolean onPlate = Math.abs(p.getX() - cx) <= DoorwayPolicy.PLATE_CENTER_MARGIN
			&& Math.abs(p.getZ() - cz) <= DoorwayPolicy.PLATE_CENTER_MARGIN;
		if (onPlate) ctx.body().standStill();
		else WalkDrivers.steerHorizontal(ctx, cx, cz, false);
	}

	private StepOutcome awaitSwitch(Context ctx, PathStep step) {
		WalkDrivers.steerThroughDoorway(ctx, step, false, false);
		Outcome out = Moves.asNavAim(ctx.goalHolder(), ctx.goalVersion(), () -> activating.tick(ctx.mc()), null);
		if (out == null) {
			activating.reset();
			activating = null;
			return StepOutcome.replan("stale_nav_aim");
		}
		if (out.pending()) return StepOutcome.running("iron_switch_confirm");
		activating = null;
		if (out.ok()) {
			syncCount = 0;
			return StepOutcome.running("iron_switch_activated");
		}
		if (out.kind() == Outcome.Kind.REFUSED) {
			return StepOutcome.failed("iron_switch_refused:" + out.reason());
		}
		return StepOutcome.replan("iron_switch_" + out.kind().name().toLowerCase(Locale.ROOT));
	}
}
