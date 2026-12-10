package blockagent.game.tasks.build;

import blockagent.game.world.TaskPolicy;
import blockagent.core.items.ItemMatcher;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.act.BreakBlock;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.tasks.Task;
import blockagent.game.world.Creative;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** 挖一格(需要在觸及範圍內)。 */
public final class BreakTask extends Task {
	private final BlockPos pos;
	private final ItemMatcher toolMatcher;
	/** 開始挖了；被打斷後回來那一格已經空了，就是挖掉了。 */
	private boolean started;
	private boolean broken;

	public BreakTask(Agent agent, BlockPos pos) {
		this(agent, pos, ItemMatcher.ANY);
	}

	public BreakTask(Agent agent, BlockPos pos, ItemMatcher toolMatcher) {
		super(agent, "break_block");
		this.pos = pos.immutable();
		this.toolMatcher = toolMatcher == null ? ItemMatcher.ANY : toolMatcher;
		this.timeoutTicks = 20 * 30;
	}

	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().breaksAnything();
	}

	@Override
	public String describe() {
		var level = Minecraft.getInstance().level;
		BlockState st = level == null ? null : level.getBlockState(pos);
		return st == null || st.isAir() ? "挖方塊" : "挖 " + name(st.getBlock());
	}

	@Override
	public String progress() {
		String at = "pos=" + Fmt.pos(pos);
		if (broken) return at + " state=broken";
		if (status == Status.DONE) return at + " state=already_empty";
		return at + (started ? " state=breaking" : " state=pending");
	}

	@Override
	protected Step flow(Minecraft mc) {
		return Steps.defer(() -> {
			if (mc.level.getBlockState(pos).isAir()) {
				broken = started;
				return null;
			}
			return Steps.seq(Steps.run(_ -> started = true), Steps.perform(new BreakBlock(agent.hands, pos).tool(toolMatcher)),
				Steps.run(_ -> broken = true));
		});
	}

	@Override
	protected String result(Minecraft mc) {
		return broken ? Creative.noDropsNote(mc) : "note=already_empty";
	}
}
