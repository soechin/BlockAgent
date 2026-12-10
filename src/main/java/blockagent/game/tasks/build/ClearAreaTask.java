package blockagent.game.tasks.build;


import blockagent.game.scan.Reach;
import blockagent.game.act.Moves;
import blockagent.game.tasks.Task;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalGetToBlock;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.build.BuildCommands;
import blockagent.game.world.Creative;
import blockagent.core.result.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.Map;

/** Walks to the original candidates and removes them with normal player interactions. */
public final class ClearAreaTask extends Task {
	private static final int ATTEMPT_TICKS = 20 * 30;
	private static final int CONFIRM_TICKS = 20 * 5;

	private final ClientLevel level;
	private final Iterator<Map.Entry<BlockPos, Block>> candidates;
	private final int total;
	private final int protectedCount;
	private Map.Entry<BlockPos, Block> target;
	private long deadline;
	private boolean walking;
	private BlockPos walkingFrom;
	private boolean digging;
	private boolean authorizingBreak;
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
		return running() && !suspended && authorizingBreak && target != null && target.getKey().equals(pos);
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
	protected void start(Minecraft mc) {
		Bari.stopAll();
	}

	@Override
	protected void tick(Minecraft mc) {
		if (mc.level != level) {
			fail(ErrorCode.INTERRUPTED, "dimension changed");
			return;
		}
		if (target == null) {
			if (!candidates.hasNext()) {
				done(Creative.noDropsNote(mc));
				return;
			}
			target = candidates.next();
			deadline = agent.tick() + ATTEMPT_TICKS;
		}
		BlockPos pos = target.getKey();
		if (predicted != null) {
			if (!countConfirmation()) {
				if (agent.tick() < deadline) return;
				unreachable++;
			}
		} else if (!BuildCommands.validTarget(level, pos)) {
			unreachable++;
		} else {
			BlockState state = level.getBlockState(pos);
			if (state.isAir()) {
				vanished++;
			} else if (state.getBlock() != target.getValue() || !eligible(agent, level, pos, state)) {
				changed++;
			} else if (agent.tick() >= deadline || !approachAndBreak(mc, pos, state)) {
				unreachable++;
			} else {
				return;
			}
		}
		finishTarget(mc);
	}

	private boolean approachAndBreak(Minecraft mc, BlockPos pos, BlockState state) {
		BlockHitResult hit = Reach.canReach(mc.player, pos) ? sightLine(mc, mc.player.getEyePosition(), pos) : null;
		if (hit == null) {
			if (digging) {
				mc.gameMode.stopDestroyBlock();
				digging = false;
			}
			if (walking) {
				if (Bari.hasWalkGoal()) return true;
				if (walkingFrom.equals(mc.player.blockPosition())) return false;
			}
			path(approachGoal(mc, pos));
			walkingFrom = mc.player.blockPosition();
			walking = true;
			return true;
		}
		if (walking) {
			Bari.stopAll();
			walking = false;
		}
		if (!digging) BreakTask.equipBestTool(agent.hands, mc, state);
		Direction face = hit.getDirection();
		Moves.lookAt(mc.player, hit.getLocation());
		boolean acted;
		authorizingBreak = true;
		try {
			acted = digging ? mc.gameMode.continueDestroyBlock(pos, face) : mc.gameMode.startDestroyBlock(pos, face);
		} finally {
			authorizingBreak = false;
		}
		if (acted) mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		digging = acted;
		return acted || predicted != null;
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
			if (sightLine(mc, eye, targetPos) != null) stands.add(new GoalBlock(feet.immutable()));
		}
		return stands.isEmpty() ? new GoalGetToBlock(targetPos) : new GoalComposite(stands.toArray(Goal[]::new));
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
		if (authorizesBreak(pos)) {
			predicted = level.getBlockState(pos);
			deadline = agent.tick() + CONFIRM_TICKS;
		}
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

	private void finishTarget(Minecraft mc) {
		stopMovingAndDigging(mc);
		target = null;
		predicted = null;
		confirmed = null;
		markProgress();
	}

	private void stopMovingAndDigging(Minecraft mc) {
		if (walking) Bari.stopAll();
		if (digging && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
		walking = false;
		digging = false;
	}

	@Override
	public boolean moves() {
		return walking;
	}

	@Override
	public blockagent.core.StuckPolicy.Category stuckCategory() {
		return blockagent.core.StuckPolicy.Category.WORK;
	}

	@Override
	public boolean requiresFoot() {
		return true;
	}

	/** 清空區域期間 Baritone 不准自己挖和放(由 Bari.applySettings 統一套用，暫停或結束時還原)。 */
	@Override
	public void adjustBaritone(baritone.api.Settings s) {
		s.allowBreak.value = false;
		s.allowPlace.value = false;
	}

	@Override
	protected void onSuspend(Minecraft mc) {
		stopMovingAndDigging(mc);
	}

	@Override
	protected void onResume(Minecraft mc) {
		deadline = agent.tick() + (predicted == null ? ATTEMPT_TICKS : CONFIRM_TICKS);
	}

	@Override
	protected void onStop(Minecraft mc) {
		countConfirmation();
		stopMovingAndDigging(mc);
	}
}
