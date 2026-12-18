package blockagent.game.nav;

import blockagent.core.nav.Cell;
import blockagent.core.result.Outcome;
import blockagent.game.act.BreakBlock;
import blockagent.game.act.Moves;
import blockagent.game.scan.Reach;
import blockagent.game.world.OwnershipTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * 站著不動挖掉一格、等伺服器回送清空才算數(墊高前挖頭頂、鋪路面前挖擋路的格子共用)。
 * 開挖前與挖掘途中每個 tick 都照 {@link DigDrivers#checkBreakAllowed(StepDriver.Context, BlockPos, boolean)} 重查；落沙、礫石補回來就再挖，次數照
 * {@link DigDrivers#MAX_FALLING_REFILLS}。
 */
final class BlockBreaker {
	/** 紀錄裡這個動作的名稱(例如 {@code pillar}、{@code pave})。 */
	private final String name;
	private BreakBlock breaking;
	private BlockPos breakingPos;
	private CompletableFuture<OwnershipTracker.Confirmation> confirm;
	private int refillCount;
	/** 這一格挖掉後同一步馬上放回實心方塊(見 {@link DigDrivers#checkBreakAllowed(StepDriver.Context, BlockPos, boolean)})。 */
	private boolean refilledAtOnce;

	BlockBreaker(String name) {
		this.name = name;
	}

	/** 正在等伺服器回送挖掉的那一格(這時不能中斷)。 */
	boolean confirming() {
		return confirm != null;
	}

	void reset() {
		abort();
		confirm = null;
		refillCount = 0;
	}

	/** 推進挖 {@code pos}：回 null 表示這一格已經由伺服器確認清空，可以做下一件事。 */
	StepDriver.StepOutcome tick(StepDriver.Context ctx, BlockPos pos) {
		return tick(ctx, pos, false);
	}

	/** 同 {@link #tick(StepDriver.Context, BlockPos)}；{@code refilledAtOnce} 時這一格挖掉後同一步馬上放回實心方塊。 */
	StepDriver.StepOutcome tick(StepDriver.Context ctx, BlockPos pos, boolean refilledAtOnce) {
		this.refilledAtOnce = refilledAtOnce;
		if (confirm != null) return pollConfirm(ctx, pos);
		if (PlaceDrivers.confirmedPassable(ctx.mc().level, ctx.tracker(), pos)) {
			// 一步要挖好幾格時，呼叫端每個 tick 從第一格問起：已經清空的那幾格不能打斷正在挖的另一格
			if (pos.equals(breakingPos)) abort();
			return null;
		}
		return dig(ctx, pos);
	}

	private void abort() {
		if (breaking != null) breaking.reset();
		breaking = null;
		breakingPos = null;
	}

	private StepDriver.StepOutcome dig(StepDriver.Context ctx, BlockPos pos) {
		Minecraft mc = ctx.mc();
		if (ctx.tracker().breakUnanswered(pos)) {
			abort();
			confirm = ctx.tracker().confirmBlockUpdate(mc.level, pos);
			return pollConfirm(ctx, pos);
		}
		String denied = DigDrivers.checkBreakAllowed(ctx, pos, refilledAtOnce);
		if (denied != null) {
			abort();
			ctx.body().standStill();
			return StepDriver.StepOutcome.replan(denied);
		}
		if (NavWindow.liveCell(mc.level, pos).fallingBlock() && refillCount >= DigDrivers.MAX_FALLING_REFILLS) {
			abort();
			ctx.body().standStill();
			return StepDriver.StepOutcome.replan("falling_block_refill_limit");
		}
		if (!mc.player.onGround()) {
			ctx.body().standStill();
			return StepDriver.StepOutcome.running("wait_ground_dig");
		}
		if (!Reach.canReach(mc.player, pos)) {
			abort();
			return StepDriver.StepOutcome.replan(name + "_dig_out_of_reach");
		}
		if (breaking == null || !pos.equals(breakingPos)) {
			abort();
			breakingPos = pos;
			breaking = new BreakBlock(ctx.hands(), pos);
		}
		ctx.body().standStill();
		Outcome out = Moves.asNavAim(ctx.goalHolder(), ctx.goalVersion(), () -> breaking.tick(mc), null);
		if (out == null) {
			abort();
			return StepDriver.StepOutcome.replan("stale_nav_aim");
		}
		// 挖的是哪一格也寫上：一步卡在挖掘逾時時，重算紀錄(nav_replan 的 last)看得出卡在哪一格
		if (out.pending()) return StepDriver.StepOutcome.running(name + "_dig@" + pos.getX() + "," + pos.getY() + "," + pos.getZ());
		breaking = null;
		breakingPos = null;
		if (out.ok()) {
			if (ctx.tracker().breakUnanswered(pos)) {
				confirm = ctx.tracker().confirmBlockUpdate(mc.level, pos);
				return pollConfirm(ctx, pos);
			}
			return StepDriver.StepOutcome.running(name + "_dig_cleared");
		}
		if (out.kind() == Outcome.Kind.REFUSED) {
			return StepDriver.StepOutcome.failed("break_refused:" + out.reason());
		}
		return StepDriver.StepOutcome.replan(name + "_dig_" + out.kind().name().toLowerCase(Locale.ROOT));
	}

	private StepDriver.StepOutcome pollConfirm(StepDriver.Context ctx, BlockPos pos) {
		ctx.body().standStill();
		if (!confirm.isDone()) return StepDriver.StepOutcome.running(name + "_dig_confirm");
		OwnershipTracker.Confirmation conf = confirm.join();
		confirm = null;
		if (conf.state() == null) return StepDriver.StepOutcome.failed("break_unconfirmed:" + conf.outcome());
		Cell live = NavWindow.liveCell(ctx.mc().level, pos);
		if (!live.passable()) {
			if (live.fallingBlock() && refillCount < DigDrivers.MAX_FALLING_REFILLS
				&& DigDrivers.checkBreakAllowed(ctx, pos, refilledAtOnce) == null) {
				refillCount++;
				return StepDriver.StepOutcome.running(name + "_dig_refill");
			}
			return StepDriver.StepOutcome.failed("break_refused_by_server");
		}
		return StepDriver.StepOutcome.running(name + "_dig_confirmed");
	}
}
