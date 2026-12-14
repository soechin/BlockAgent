package blockagent.game.nav;

import blockagent.core.body.Channel;
import blockagent.core.nav.Cell;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.NavCosts;
import blockagent.core.nav.PathStep;
import blockagent.core.result.Outcome;
import blockagent.game.act.Body;
import blockagent.game.act.BreakBlock;
import blockagent.game.act.Moves;
import blockagent.game.scan.Reach;
import blockagent.game.world.OwnershipTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * 只挖不放的尋路動作執行驅動：
 * {@link MoveKind#SHAVE_AND_STEP}、{@link MoveKind#DIG_HORIZONTAL}、{@link MoveKind#DIG_ASCEND}、
 * {@link MoveKind#DIG_DESCEND}、{@link MoveKind#DIG_DOWN}。
 *
 * <p>每個目標格都經 {@link BreakBlock}(帶導航瞄準範圍 {@link Moves#asNavAim})與
 * {@link OwnershipTracker#confirmBlockUpdate} 等伺服器確認清空後，才執行移動進入終點；
 * 伺服器拒絕或逾時未回報時絕不踏入未確認的空間。
 */
final class DigDrivers {
	/**
	 * 往下挖前先對齊起點格心的水平門檻(格；玩家碰撞箱半寬 0.3，距格心 0.18 內時邊界距鄰格尚有 0.02 格，
	 * 挖空腳下後不會卡在相鄰方塊上緣)。
	 */
	private static final double DIG_DOWN_CENTER_TOL = 0.18;
	/** 往下挖落地後的水平對齊容許半徑(格；沿用墜落落地半徑 {@link WalkDrivers#FALL_ARRIVAL} 再留 0.07 格餘裕)。 */
	private static final double DIG_DOWN_ARRIVAL = WalkDrivers.FALL_ARRIVAL + 0.07;
	/** 同一步遇到上方落沙或礫石補填時，最多重挖幾次(設計取捨：足以清掉一般沙礫堆，超過就重算繞開)。 */
	private static final int MAX_FALLING_REFILLS = 8;

	private DigDrivers() {
	}

	/** 這個檔案提供的五種挖掘驅動。 */
	static Map<MoveKind, StepDriver> drivers() {
		Map<MoveKind, StepDriver> map = new EnumMap<>(MoveKind.class);
		map.put(MoveKind.SHAVE_AND_STEP, new DigAndMoveDriver());
		map.put(MoveKind.DIG_HORIZONTAL, new DigAndMoveDriver());
		map.put(MoveKind.DIG_ASCEND, new DigAndMoveDriver());
		map.put(MoveKind.DIG_DESCEND, new DigAndMoveDriver());
		map.put(MoveKind.DIG_DOWN, new DigAndMoveDriver());
		return map;
	}

	/**
	 * 先依序挖掉並等伺服器確認 {@link PathStep#changes()} 裡的每一個 {@code BREAK} 方塊，
	 * 確認通道清空後再依動作種類走到、跨上、走下或落入終點。
	 */
	private static final class DigAndMoveDriver implements StepDriver {
		/** 正在進行中的挖掘動作；不是 null 表示按著左鍵挖 {@link #breakingPos}。 */
		private BreakBlock breaking;
		private BlockPos breakingPos;
		/** 開挖前那一格的方塊種類，用來分辨伺服器退回原方塊與事後落沙補填。 */
		private Block breakingOriginal;
		/** 已送出預測挖掉、正在等伺服器回報那一格狀態的期約。 */
		private CompletableFuture<OwnershipTracker.Confirmation> confirmFuture;
		private BlockPos confirmPos;
		/** 同一步因上方落沙／礫石掉下補填而重挖的次數(避免與 LegacyPrimitivesTest 計時欄位樣式衝突)。 */
		private int refillCount;
		private double lastMoveDist = Double.POSITIVE_INFINITY;
		private int stallCount;
		/** 離目標距離一個 tick 至少縮短這麼多才算有進展(同 {@code WalkDrivers.STALL_PROGRESS_EPS})。 */
		private static final double PROGRESS_EPS = 0.03;
		/** 連續無進展且受實體阻擋達此次數即回報實體阻擋(同 {@code WalkDrivers.ENTITY_STALL_LIMIT})。 */
		private static final int ENTITY_BLOCK_LIMIT = 10;

		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			// 正在等伺服器確認或所有目標格都已清空並確認：只需移動與視角(不佔手)
			if (confirmFuture != null) return WalkDrivers.moveChannels(ctx);
			if (breaking != null) return Channel.ALL;
			if (firstPendingBreak(ctx, step) != null) return Channel.ALL;
			return WalkDrivers.moveChannels(ctx);
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			if (p == null) return true;
			// 還在等伺服器確認剛挖掉的那一格，或已經離地跳躍／下落時，不可中斷
			if (confirmFuture != null) return false;
			if (step.kind() == MoveKind.DIG_DOWN && p.getY() < step.fromY() - WalkDrivers.FALL_EDGE_Y_SLACK) {
				return false;
			}
			return p.onGround() || p.isInWater();
		}

		@Override
		public void begin(Context ctx, PathStep step) {
			clearState(false);
		}

		@Override
		public void reset(Minecraft mc) {
			clearState(true);
		}

		private void clearState(boolean cancelBreak) {
			if (cancelBreak && breaking != null) {
				breaking.reset();
			}
			breaking = null;
			breakingPos = null;
			breakingOriginal = null;
			confirmFuture = null;
			confirmPos = null;
			refillCount = 0;
			lastMoveDist = Double.POSITIVE_INFINITY;
			stallCount = 0;
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			// 1. 若剛預測挖掉一格，先等伺服器確認結果，確認前不踏進也不重挖
			if (confirmFuture != null) {
				return pollConfirmation(ctx, step);
			}

			// 2. 若正在挖某一格，持續推進 BreakBlock
			if (breaking != null) {
				return tickBreaking(ctx, step);
			}

			// 3. 檢查所有規劃要挖的格子是否皆已清空並經伺服器確認
			BlockPos nextTarget = firstPendingBreak(ctx, step);
			if (nextTarget != null) {
				return prepareBreak(ctx, step, nextTarget);
			}

			// 4. 全部目標格已確認清空：執行對應的移動收尾
			return tickMove(ctx, step);
		}

		/** 找出清單裡第一個還沒清空(或伺服器尚未確認清空)的 {@code BREAK} 目標格。 */
		private BlockPos firstPendingBreak(Context ctx, PathStep step) {
			Minecraft mc = ctx.mc();
			List<PathStep.BlockChange> changes = step.changes();
			for (PathStep.BlockChange ch : changes) {
				if (ch.kind() != PathStep.BlockChange.ChangeKind.BREAK) continue;
				BlockPos pos = new BlockPos(ch.x(), ch.y(), ch.z());
				if (ctx.tracker().breakUnanswered(pos)) return pos;
				Cell cell = NavWindow.liveCell(mc.level, pos);
				if (!cell.passable()) return pos;
			}
			return null;
		}

		/** 準備開挖或接回被打斷前尚未確認的那一下挖掘。 */
		private StepOutcome prepareBreak(Context ctx, PathStep step, BlockPos pos) {
			Minecraft mc = ctx.mc();
			LocalPlayer p = mc.player;

			// 先前已預測挖掉、伺服器還沒回報：接回來等確認，絕不重複挖也不前進
			if (ctx.tracker().breakUnanswered(pos)) {
				ctx.body().standStill();
				confirmPos = pos;
				confirmFuture = ctx.tracker().confirmBlockUpdate(mc.level, pos);
				return StepOutcome.running("dig_confirm_resume");
			}

			Cell live = NavWindow.liveCell(mc.level, pos);
			if (live.isHarmful() || live.isLava() || !live.breakable()) {
				return StepOutcome.replan("dig_target_invalid");
			}
			if (live.fallingBlock() && refillCount >= MAX_FALLING_REFILLS) {
				return StepOutcome.replan("falling_block_refill_limit");
			}
			// 規劃時查的是當時那一塊：上面掉下來補進這一格的可能是不准尋路拆的(自己用沙、礫石、混凝土粉末蓋的)
			if (!ctx.policy().breaks().allows(pos.getX(), pos.getY(), pos.getZ(), NavWindow.liveState(mc.level, pos))) {
				return StepOutcome.replan("dig_target_protected");
			}

			// 往下挖前先對齊起點格心，避免挖掉腳下後身體還掛在鄰格上掉不下去
			if (step.kind() == MoveKind.DIG_DOWN) {
				double fromCx = step.fromX() + 0.5;
				double fromCz = step.fromZ() + 0.5;
				double dist = Math.hypot(fromCx - p.getX(), fromCz - p.getZ());
				if (dist > DIG_DOWN_CENTER_TOL && p.onGround()) {
					WalkDrivers.steerHorizontal(ctx, fromCx, fromCz, false);
					return StepOutcome.running("center_for_dig_down");
				}
			}

			// 若距離超出互動距離，先靠向起點格心再挖
			if (!Reach.canReach(p, pos)) {
				WalkDrivers.steerHorizontal(ctx, step.fromX() + 0.5, step.fromZ() + 0.5, false);
				return StepOutcome.running("approach_dig_target");
			}

			// 離地時挖掘速度只有 1/5，先等落地站穩再開始
			if (!p.onGround() && !p.isInWater() && !p.onClimbable()) {
				ctx.body().standStill();
				return StepOutcome.running("wait_ground_to_dig");
			}

			breakingOriginal = NavWindow.liveState(mc.level, pos).getBlock();
			breakingPos = pos;
			breaking = new BreakBlock(ctx.hands(), pos);
			return tickBreaking(ctx, step);
		}

		/** 站穩並在導航瞄準範圍內推進 {@link BreakBlock}。 */
		private StepOutcome tickBreaking(Context ctx, PathStep step) {
			Minecraft mc = ctx.mc();
			ctx.body().standStill();
			Outcome out = Moves.asNavAim(ctx.goalHolder(), ctx.goalVersion(), () -> breaking.tick(mc), null);
			if (out == null) {
				breaking.reset();
				breaking = null;
				breakingPos = null;
				breakingOriginal = null;
				return StepOutcome.replan("stale_nav_aim");
			}
			if (out.pending()) {
				return StepOutcome.running("digging");
			}
			BlockPos pos = breakingPos;
			breaking = null;
			breakingPos = null;

			if (out.ok()) {
				// 預測成功後確認伺服器是否已回報；還沒回報就等 confirmBlockUpdate 結算
				if (ctx.tracker().breakUnanswered(pos)) {
					confirmPos = pos;
					confirmFuture = ctx.tracker().confirmBlockUpdate(mc.level, pos);
					return StepOutcome.running("dig_confirm");
				}
				return verifyClearedAfterConfirm(ctx, step, pos, NavWindow.liveState(mc.level, pos).getBlock(), true);
			}
			breakingOriginal = null;
			if (out.kind() == Outcome.Kind.REFUSED) {
				return StepOutcome.failed("dig_refused:" + out.reason());
			}
			return StepOutcome.replan("dig_" + out.kind().name().toLowerCase(Locale.ROOT));
		}

		/** 輪詢伺服器對剛挖掉方塊的確認結果。 */
		private StepOutcome pollConfirmation(Context ctx, PathStep step) {
			Minecraft mc = ctx.mc();
			// DIG_DOWN 客戶端預測挖空後人可能已開始下落，維持水平靠向目標格心但不亂走
			if (step.kind() == MoveKind.DIG_DOWN) {
				LocalPlayer p = mc.player;
				double tx = step.toX() + 0.5;
				double tz = step.toZ() + 0.5;
				if (Math.hypot(tx - p.getX(), tz - p.getZ()) > DIG_DOWN_CENTER_TOL) {
					WalkDrivers.steerHorizontal(ctx, tx, tz, false);
				} else {
					ctx.body().standStill();
				}
			} else {
				ctx.body().standStill();
			}

			if (!confirmFuture.isDone()) {
				return StepOutcome.running("dig_confirm");
			}
			OwnershipTracker.Confirmation conf = confirmFuture.getNow(null);
			BlockPos pos = confirmPos;
			confirmFuture = null;
			confirmPos = null;

			if (conf == null || conf.state() == null) {
				breakingOriginal = null;
				return StepOutcome.failed("break_unconfirmed:" + (conf == null ? "null" : conf.outcome()));
			}
			return verifyClearedAfterConfirm(ctx, step, pos, conf.state().getBlock(), false);
		}

		/** 伺服器確認回送後核對目標格是否真的清空；退回原方塊即判定受阻，落沙補填則重挖。 */
		private StepOutcome verifyClearedAfterConfirm(Context ctx, PathStep step, BlockPos pos,
													  Block serverBlock, boolean immediate) {
			Cell live = NavWindow.liveCell(ctx.mc().level, pos);
			Block orig = breakingOriginal;
			breakingOriginal = null;
			if (live.passable()) {
				// 若此格已清空且全部 changes 也清空，直接接著移動(但若是最後一刻剛確認，交給下一步或本 tick 移動)
				if (firstPendingBreak(ctx, step) == null) {
					return tickMove(ctx, step);
				}
				return StepOutcome.running(immediate ? "dig_cleared" : "dig_confirmed");
			}
			// 伺服器把原本那塊放回來(或沒讓挖)：拒絕，絕不重挖也不往前走
			if (orig != null && serverBlock == orig && !live.fallingBlock()) {
				return StepOutcome.failed("break_refused_by_server");
			}
			// 上方沙子／礫石掉下來補滿同一格：計數後重挖
			if (live.fallingBlock() && ++refillCount <= MAX_FALLING_REFILLS) {
				return StepOutcome.running("dig_refilled_falling_block");
			}
			return StepOutcome.failed("break_not_cleared:" + serverBlock);
		}

		/** 全部目標格已確認清空後的移動階段(依動作種類：平走、上台階、下台階或垂直下落)。 */
		private StepOutcome tickMove(Context ctx, PathStep step) {
			return switch (step.kind()) {
				case SHAVE_AND_STEP -> step.toY() > step.fromY() ? moveStepUp(ctx, step) : moveFlat(ctx, step);
				case DIG_HORIZONTAL -> moveFlat(ctx, step);
				case DIG_ASCEND -> moveStepUp(ctx, step);
				case DIG_DESCEND -> moveStepDown(ctx, step);
				case DIG_DOWN -> moveDigDown(ctx, step);
				default -> StepOutcome.failed("unsupported_dig_move:" + step.kind());
			};
		}

		private boolean checkEntityStall(Context ctx, PathStep step, double dist) {
			if (dist + PROGRESS_EPS < lastMoveDist) {
				lastMoveDist = dist;
				stallCount = 0;
				return false;
			}
			stallCount++;
			return stallCount >= ENTITY_BLOCK_LIMIT && WalkDrivers.blockedByEntity(ctx, step);
		}

		private StepOutcome moveFlat(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double destY = WalkDrivers.expectedDestY(ctx, step);
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

			if (hDist <= WalkDrivers.TIGHT_ARRIVAL && Math.abs(p.getY() - destY) <= WalkDrivers.ARRIVAL_Y_TOL) {
				return StepOutcome.DONE;
			}
			if (checkEntityStall(ctx, step, hDist)) {
				return StepOutcome.entityBlocked("entity_blocking_dig_walk");
			}
			WalkDrivers.steerHorizontal(ctx, tx, tz, false);
			double rise = destY - p.getY();
			if (rise > NavCosts.MAX_AUTO_STEP_HEIGHT + WalkDrivers.AUTO_STEP_EPS
				&& p.onGround() && hDist < WalkDrivers.WALK_JUMP_DIST) {
				ctx.body().press(Body.Key.JUMP);
			}
			return StepOutcome.running("dig_walk");
		}

		private StepOutcome moveStepUp(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double destY = WalkDrivers.expectedDestY(ctx, step);
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

			if (hDist <= WalkDrivers.TIGHT_ARRIVAL + WalkDrivers.STEP_UP_ARRIVAL_SLACK
				&& p.getY() >= destY - WalkDrivers.STEP_UP_Y_SLACK && p.onGround()) {
				return StepOutcome.DONE;
			}
			if (checkEntityStall(ctx, step, hDist)) {
				return StepOutcome.entityBlocked("entity_blocking_dig_ascend");
			}
			WalkDrivers.steerHorizontal(ctx, tx, tz, false);
			double rise = destY - p.getY();
			boolean needsJump = rise > NavCosts.MAX_AUTO_STEP_HEIGHT + WalkDrivers.AUTO_STEP_EPS
				|| (p.horizontalCollision && rise > WalkDrivers.MIN_RISE_TO_JUMP);
			if (needsJump && p.onGround() && hDist <= WalkDrivers.STEP_UP_JUMP_DIST) {
				ctx.body().press(Body.Key.JUMP);
			}
			return StepOutcome.running("dig_ascend");
		}

		private StepOutcome moveStepDown(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double destY = WalkDrivers.expectedDestY(ctx, step);
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

			if (hDist <= WalkDrivers.TIGHT_ARRIVAL + WalkDrivers.STEP_DOWN_ARRIVAL_SLACK
				&& p.getY() <= destY + WalkDrivers.STEP_DOWN_Y_SLACK && (p.onGround() || p.isInWater())) {
				return StepOutcome.DONE;
			}
			if (checkEntityStall(ctx, step, hDist)) {
				return StepOutcome.entityBlocked("entity_blocking_dig_descend");
			}
			WalkDrivers.steerHorizontal(ctx, tx, tz, false);
			return StepOutcome.running("dig_descend");
		}

		private StepOutcome moveDigDown(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double destY = WalkDrivers.expectedDestY(ctx, step);
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

			if (hDist <= DIG_DOWN_ARRIVAL && p.getY() <= destY + WalkDrivers.FALL_Y_SLACK
				&& (p.onGround() || p.isInWater())) {
				return StepOutcome.DONE;
			}
			if (p.onGround() && p.getY() < destY - WalkDrivers.FELL_PAST_DEPTH) {
				return StepOutcome.replan("dig_down_fell_past");
			}
			// 若仍靠在洞口邊緣稍微拉回格心，讓重力把人垂直帶下去
			if (hDist > DIG_DOWN_CENTER_TOL * 0.6) {
				WalkDrivers.steerHorizontal(ctx, tx, tz, false);
			} else {
				ctx.body().standStill();
			}
			return StepOutcome.running("dig_down_drop");
		}
	}
}
