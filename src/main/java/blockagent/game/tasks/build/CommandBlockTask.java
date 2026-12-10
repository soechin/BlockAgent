package blockagent.game.tasks.build;


import blockagent.game.scan.AreaInspection;
import blockagent.core.result.Outcome;
import blockagent.game.act.Action;
import blockagent.game.act.Confirm;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.tasks.Task;
import blockagent.game.Agent;
import blockagent.game.build.BuildCommands;
import blockagent.game.world.Creative;
import blockagent.game.world.RuleGuard;
import blockagent.core.result.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;

/** 放置或拆除一格，等伺服器回傳方塊更新才完成。 */
public final class CommandBlockTask extends Task {
	private final ClientLevel level;
	private final BlockPos pos;
	private final BlockState before;
	private final BlockState after;
	private boolean sent;
	private boolean confirmed;

	public CommandBlockTask(Agent agent, ClientLevel level, BlockPos pos, BlockState before, BlockState after) {
		super(agent, after.isAir() ? "break_block" : "place_block");
		this.level = level;
		this.pos = pos;
		this.before = before;
		this.after = after;
	}

	@Override
	public String describe() {
		return after.isAir() ? "挖 " + name(before.getBlock()) : "放置 " + name(after.getBlock());
	}

	@Override
	public String progress() {
		String at = "pos=" + blockagent.game.Fmt.pos(pos) + (after.isAir() ? "" : " block=" + RuleGuard.shortId(after));
		if (confirmed) return at + (after.isAir() ? " state=broken" : " state=placed");
		if (status == Status.DONE) return at + " state=already_empty";
		return at + (sent ? " state=awaiting_server" : " state=pending");
	}

	@Override
	protected void start(Minecraft mc) {
		if (after.isAir() && before.isAir()) done("note=already_empty");
	}

	/** 輪到指令額度就送出，等伺服器回報那一格換好；期間不在創造模式了或指令權限被收回就停。 */
	@Override
	protected Step flow(Minecraft mc) {
		Step change = Steps.seq(Wait.until(m -> agent.blockCommands.ready(m)), Steps.perform(new Change()));
		return Steps.guard(this::stillAllowed, change);
	}

	@Override
	protected String result(Minecraft mc) {
		return after.isAir() ? Creative.noDropsNote(mc) : "";
	}

	private Outcome stillAllowed(Minecraft mc) {
		if (mc.level != level) return Outcome.changed(ErrorCode.INTERRUPTED, "dimension changed");
		if (confirmed) return Outcome.OK;
		if (!Creative.isCreative(mc)) return Outcome.changed(ErrorCode.WRONG_GAME_MODE, "no longer in creative mode");
		if (!BuildCommands.available(mc)) return Outcome.changed(ErrorCode.INTERRUPTED, "server revoked permission for this block command");
		return Outcome.OK;
	}

	/** 用指令把這一格從 {@code before} 換成 {@code after}，等伺服器回報。 */
	private final class Change extends Action {
		@Override
		protected Confirm confirmation() {
			return Confirm.COMMAND_CHANGE;
		}

		/** 送出後被打斷，回來時伺服器已經回報過就不再送。 */
		@Override
		protected boolean alreadyDone(Minecraft mc) {
			return confirmed;
		}

		@Override
		protected Outcome check(Minecraft mc) {
			if (!AreaInspection.validTarget(level, pos) || level.getBlockState(pos) != before) {
				return Outcome.unmet(ErrorCode.PATH_BLOCKED, "target block changed or unloaded");
			}
			var verdict = after.isAir() ? agent.guard.canBreak(level, pos) : agent.guard.canPlaceInto(level, pos);
			if (!verdict.allowed()) return Outcome.refused(verdict.code(), verdict.reason()).hint(verdict.hint());
			if (!after.isAir() && (!after.canSurvive(level, pos) || !level.isUnobstructed(after, pos, CollisionContext.empty()))) {
				return Outcome.unmet(ErrorCode.PATH_BLOCKED, "block cannot stay there (no support, or occupied)");
			}
			return Outcome.OK;
		}

		@Override
		protected Outcome send(Minecraft mc) {
			if (!agent.blockCommands.fill(mc, pos, pos, before, after)) return Outcome.rejected(ErrorCode.INTERRUPTED, "block command could not complete");
			sent = true;
			agent.tracker.expectCommandChange(level, pos, after.getBlock(), agent.tick() + Confirm.COMMAND_CHANGE.ticks(), _ -> confirmed = true);
			return Outcome.OK;
		}

		@Override
		protected Outcome confirm(Minecraft mc) {
			return confirmed ? Outcome.OK : Outcome.PENDING;
		}

		@Override
		protected Outcome expired(Minecraft mc) {
			return Outcome.timeout(ErrorCode.TIMEOUT, "no server confirmation within 5 s");
		}
	}
}
