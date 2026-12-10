package blockagent.game.tasks.build;


import blockagent.core.result.Outcome;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.act.BreakBlock;
import blockagent.core.nav.Goal;
import blockagent.game.nav.Goals;
import blockagent.core.nav.PathRules;
import blockagent.game.scan.Reach;
import blockagent.game.tasks.Task;
import blockagent.game.Agent;
import blockagent.game.build.BuildCommands;
import blockagent.game.world.Creative;
import blockagent.core.result.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.Map;

/**
 * clear_area：一格一格走過去，用一般的挖掘清掉開工時列出的天然方塊。
 * 每格最多試 {@link #ATTEMPT_TICKS}；客戶端挖掉後等伺服器回報才計數，期間只准挖正在處理的那一格，也不准放方塊。
 */
public final class ClearAreaTask extends Task {
	/** 一格從走過去到挖掉最多 30 秒(經驗值)，超過就算清不到。 */
	private static final int ATTEMPT_TICKS = 20 * 30;
	/** 客戶端挖掉後等伺服器回報最多 5 秒(同指令改方塊的確認期限，涵蓋多人伺服器的延遲)。 */
	private static final int CONFIRM_TICKS = 20 * 5;

	private final ClientLevel level;
	private final Iterator<Map.Entry<BlockPos, Block>> candidates;
	private final int total;
	private final int protectedCount;
	private Map.Entry<BlockPos, Block> target;
	/** 客戶端預測挖掉之後那一格的樣子；有值表示正在等伺服器回報。 */
	private BlockState predicted;
	private BlockState confirmed;
	private int cleared;
	private int vanished;
	private int changed;
	private int unreachable;

	public ClearAreaTask(Agent agent, ClientLevel level, Map<BlockPos, Block> candidates, int protectedCount) {
		super(agent, "clear_area");
		this.level = level;
		this.candidates = candidates.entrySet().iterator();
		this.total = candidates.size();
		this.protectedCount = protectedCount;
	}

	public static boolean eligible(Agent agent, ClientLevel level, BlockPos pos, BlockState state) {
		return !state.isAir() && agent.guard.isNatural(state) && !agent.guard.isOwned(pos)
			&& agent.guard.canBreak(level, pos).allowed() && state.getDestroySpeed(level, pos) >= 0;
	}

	@Override
	public boolean authorizesBreak(BlockPos pos) {
		return running() && !suspended && target != null && target.getKey().equals(pos);
	}

	@Override
	public boolean forbidsPlacement() {
		return true;
	}

	@Override
	public boolean expectsBlockBreak(BlockState before) {
		return true;
	}

	@Override
	public String describe() {
		return "清除天然方塊";
	}

	@Override
	public Progress hudProgress() {
		return new Progress(cleared + vanished + changed + unreachable, total);
	}

	@Override
	public String progress() {
		String text = "cleared=" + cleared + " vanished=" + vanished + " changed=" + changed + " unreachable=" + unreachable;
		if (protectedCount > 0) text += " protected=" + protectedCount;
		int remaining = total - cleared - vanished - changed - unreachable;
		return remaining == 0 ? text : text + " remaining=" + remaining;
	}

	@Override
	protected Step flow(Minecraft mc) {
		return Steps.guard(m -> m.level == level ? Outcome.OK : Outcome.changed(ErrorCode.INTERRUPTED, "dimension changed"),
			Steps.loop(this::nextTarget));
	}

	@Override
	protected String result(Minecraft mc) {
		return Creative.noDropsNote(mc);
	}

	/** 結束時伺服器的回報已經到了就先計數，進度才對得上。 */
	@Override
	protected void tidy(Minecraft mc) {
		super.tidy(mc);
		if (!running()) countConfirmation();
	}

	/** 一格一輪：走到看得到 → 挖 → 等伺服器回報；最後照那一格實際的樣子歸類計數。被打斷後回來接著處理同一格。 */
	private Step nextTarget() {
		if (target == null) {
			if (!candidates.hasNext()) return null;
			target = candidates.next();
		}
		BlockPos pos = target.getKey();
		Block block = target.getValue();
		Step work = Steps.seq(
			Steps.defer(() -> predicted != null ? null
				: Steps.seq(approach(pos), Steps.perform(new BreakBlock(agent.hands, pos).inSight()))),
			Wait.until(_ -> confirmed != null).atMost(CONFIRM_TICKS));
		// 走不到、挖不掉、挖太久都由 settle 照那一格當下的樣子歸類
		Step attempt = Steps.mapFailure(Steps.within(ATTEMPT_TICKS, work, _ -> Outcome.OK), _ -> Outcome.OK);
		return Steps.seq(Steps.until(_ -> predicted == null && !stillThere(pos, block), attempt), Steps.run(_ -> settle(pos, block)));
	}

	private boolean stillThere(BlockPos pos, Block block) {
		if (!BuildCommands.validTarget(level, pos)) return false;
		BlockState state = level.getBlockState(pos);
		return state.getBlock() == block && eligible(agent, level, pos, state);
	}

	private void settle(BlockPos pos, Block block) {
		if (predicted != null) {
			if (!countConfirmation()) unreachable++;
		} else if (!BuildCommands.validTarget(level, pos)) {
			unreachable++;
		} else if (level.isEmptyBlock(pos)) {
			vanished++;
		} else if (!stillThere(pos, block)) {
			changed++;
		} else {
			unreachable++;
		}
		target = null;
		predicted = null;
		confirmed = null;
		markProgress();
	}

	private boolean inSight(Minecraft mc, BlockPos pos) {
		return Reach.canReach(mc.player, pos) && sightLine(mc, mc.player.getEyePosition(), pos) != null;
	}

	/** 走到看得到那一格的地方。導航停下時人有移動就再走一段，原地不動就是走不到。 */
	private Step approach(BlockPos pos) {
		return Steps.loop(() -> {
			Minecraft mc = Minecraft.getInstance();
			if (inSight(mc, pos)) return null;
			BlockPos from = mc.player.blockPosition();
			Step walk = WalkTo.toward(this, approachGoal(mc, pos), pos, m -> inSight(m, pos), _ -> Outcome.OK);
			return Steps.seq(walk, m -> inSight(m, pos) || !m.player.blockPosition().equals(from)
				? Outcome.OK : Outcome.changed(ErrorCode.PATH_BLOCKED, "no path"));
		});
	}

	private Goal approachGoal(Minecraft mc, BlockPos targetPos) {
		var stands = new ArrayList<Goal>();
		double reach = Math.min(mc.player.blockInteractionRange(), 5);
		int radius = (int) Math.ceil(reach);
		Vec3 center = Vec3.atCenterOf(targetPos);
		for (BlockPos feet : BlockPos.betweenClosed(targetPos.offset(-radius, -radius - 2, -radius),
			targetPos.offset(radius, radius, radius))) {
			if (feet.equals(mc.player.blockPosition()) || !BuildCommands.validTarget(level, feet)) continue;
			Vec3 eye = Vec3.atBottomCenterOf(feet).add(0, mc.player.getEyeHeight(), 0);
			if (eye.distanceToSqr(center) > reach * reach) continue;
			BlockPos floor = feet.below();
			if (level.getBlockState(floor).getCollisionShape(level, floor).isEmpty()
				|| !level.getBlockState(feet).getCollisionShape(level, feet).isEmpty()
				|| !level.getBlockState(feet.above()).getCollisionShape(level, feet.above()).isEmpty()) continue;
			if (sightLine(mc, eye, targetPos) != null) stands.add(Goals.at(feet.immutable()));
		}
		return stands.isEmpty() ? Goals.beside(targetPos) : Goals.anyOf(stands.toArray(Goal[]::new));
	}

	private BlockHitResult sightLine(Minecraft mc, Vec3 eye, BlockPos pos) {
		return Reach.sightLine(level, mc.player, eye, pos);
	}

	/** 依方塊實際外框產生視線採樣點(中心點加上六方向內縮 37.5%)，讓一層雪、地毯等低矮方塊也能命中。 */
	public static double[][] samplePoints(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
		return Reach.samplePoints(minX, minY, minZ, maxX, maxY, maxZ);
	}

	@Override
	public void onSelfBroke(BlockPos pos, BlockState before) {
		if (authorizesBreak(pos)) predicted = level.getBlockState(pos);
	}

	@Override
	public void onServerBlockState(ClientLevel updatedLevel, BlockPos pos, BlockState state) {
		if (updatedLevel == level && predicted != null && confirmed == null && target != null
			&& target.getKey().equals(pos) && state.getBlock() != target.getValue()) {
			confirmed = state;
		}
	}

	private boolean countConfirmation() {
		if (confirmed == null) return false;
		if (confirmed.is(predicted.getBlock()) || (predicted.isAir() && confirmed.isAir())) cleared++;
		else changed++;
		confirmed = null;
		return true;
	}

	@Override
	public blockagent.core.StuckPolicy.Category stuckCategory() {
		return blockagent.core.StuckPolicy.Category.WORK;
	}

	@Override
	public boolean requiresFoot() {
		return true;
	}

	/** 清空區域期間導航不准自己挖和放。 */
	@Override
	public PathRules pathRules() {
		return PathRules.FREE.walkOnly();
	}
}
