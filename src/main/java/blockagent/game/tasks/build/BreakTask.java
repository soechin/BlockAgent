package blockagent.game.tasks.build;

import blockagent.game.step.Kit;
import blockagent.game.world.TaskPolicy;
import blockagent.core.OwnershipLedger;
import blockagent.core.items.ItemMatcher;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.Fmt;
import blockagent.game.act.BreakBlock;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.tasks.Task;
import blockagent.game.world.Creative;
import blockagent.game.world.OwnershipTracker.Confirmation;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 挖一格(需要在觸及範圍內)。客戶端預測挖掉以後等那一格的伺服器回送才算挖掉：回送的還是原本的方塊就是伺服器放回來了，
 * 期限內沒有回送算沒確認，兩種都以失敗回報。
 */
public final class BreakTask extends Task {
	private final BlockPos pos;
	private final ItemMatcher toolMatcher;
	/** 開始挖了；被打斷後回來那一格已經空了、又沒有等過伺服器回送(不是自己挖掉的)，就照空了算。 */
	private boolean started;
	private boolean broken;
	/** 自己挖掉時那一格原本的方塊與伺服器回送；被打斷後回來接著等同一下。 */
	private BlockState before;
	private CompletableFuture<Confirmation> reply;

	public BreakTask(Kit kit, BlockPos pos) {
		this(kit, pos, ItemMatcher.ANY);
	}

	public BreakTask(Kit kit, BlockPos pos, ItemMatcher toolMatcher) {
		super(kit, "break_block");
		this.pos = pos.immutable();
		this.toolMatcher = toolMatcher == null ? ItemMatcher.ANY : toolMatcher;
		this.timeoutTicks = 20 * 30;
		events().whenSelfBroke(this::onSelfBroke);
	}

	/** 自己挖掉這一格(客戶端預測)：等那一格的伺服器回送。 */
	private void onSelfBroke(BlockPos at, BlockState was) {
		Minecraft mc = Minecraft.getInstance();
		if (!at.equals(pos) || mc.level == null) return;
		before = was;
		reply = kit.tracker.confirmBlockUpdate(mc.level, pos);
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
			if (reply != null) return settle();
			if (mc.level.getBlockState(pos).isAir()) {
				broken = started;
				return null;
			}
			// 挖掉的那一下有了就不再交給 BreakBlock：伺服器很快放回時它看到方塊還在會接著挖，回送才是結果
			return Steps.seq(Steps.run(_ -> started = true),
				Steps.until(_ -> reply != null, Steps.perform(new BreakBlock(kit.hands, pos).tool(toolMatcher))),
				Steps.defer(this::settle));
		});
	}

	/**
	 * 等自己那一下的伺服器回送(所有權追蹤到期會以沒有狀態結算)，照回送結案。伺服器回了原本的方塊、所有權追蹤還在等它延後挖掉時
	 * 不算時間(到期一定會結算，見 {@code OwnershipTracker.DELAYED_DESTROY_SLACK_TICKS})。
	 */
	private Step settle() {
		if (reply == null) {
			// 挖掉的那一下沒有經過自己(一碰就碎以外的情況不會這樣)：照客戶端世界
			broken = true;
			return null;
		}
		Wait answered = Wait.until(_ -> reply.isDone()).atMost(OwnershipLedger.CONFIRM_TICKS + 1).pausedWhile(_ -> kit.tracker.breakDelayed(pos));
		return Steps.seq(answered, Steps.defer(() -> {
			// 期限內沒有回送，或回送被之後在同一格的動作蓋掉(那一下的結果不知道)：都不說挖掉了
			Confirmation c = reply.getNow(null);
			if (c == null || c.state() == null) {
				return Steps.result(Outcome.timeout(ErrorCode.TIMEOUT, "the server did not confirm the break within "
					+ OwnershipLedger.CONFIRM_TICKS / 20 + " s; check the block before retrying"));
			}
			if (c.state().is(before.getBlock())) {
				return Steps.result(Outcome.rejected(ErrorCode.PATH_BLOCKED, "the server put the block back; it does not allow breaking here")
					.hint("this area may be protected; break blocks elsewhere"));
			}
			broken = true;
			return null;
		}));
	}

	@Override
	protected String result(Minecraft mc) {
		return broken ? Creative.noDropsNote(mc) : "note=already_empty";
	}
}
