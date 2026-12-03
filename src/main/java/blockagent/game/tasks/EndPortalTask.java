package blockagent.game.tasks;

import baritone.api.pathing.goals.GoalNear;
import blockagent.core.EndPortalPlanner;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.mcp.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.WinScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EndPortalFrameBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.Map;

/**
 * 終界傳送門(docs/SPEC.md S4.2k)：
 * <ul>
 *   <li>fill：一格一格把終界之眼嵌進空的門框，構不到就走近；12 顆都嵌好後等門亮起來。</li>
 *   <li>enter：Baritone 不會走進終界門方塊，所以走到門邊後放開 Baritone，面向門心按住前進加跳，掉進門裡換到終界。</li>
 * </ul>
 */
public final class EndPortalTask extends Task {
	/** 點了以後等伺服器把門框改成有眼睛。 */
	private static final int CONFIRM_TICKS = 10;
	private static final int MAX_TRIES = 3;
	private static final int LIGHT_TICKS = 40;
	/** 走不過去多久就放棄。 */
	private static final int IDLE_TICKS = 100;
	/** 按住前進多久還沒換維度就放棄。 */
	private static final int STEP_TICKS = 100;
	/** 離門心水平這麼近就開始自己走最後一步(門框在 2 格外，再外面一格是 3)。 */
	private static final double STEP_RANGE = 3.6;

	private enum Phase {FILL, LIGHT, WALK, STEP}

	private final boolean entering;
	private final BlockPos center;
	private Phase phase;
	private BlockPos clicked;
	private long clickedTick;
	private final Map<BlockPos, Integer> tries = new HashMap<>();
	private int filled;
	private int idleTicks;
	private long phaseTick;
	private net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> fromDim;
	private BlockPos fromPos;
	private boolean keysHeld;

	private EndPortalTask(Agent agent, boolean entering, BlockPos center) {
		super(agent, "portal");
		this.entering = entering;
		this.center = center.immutable();
	}

	/** 把眼睛嵌進以 center 為門心的那一圈門框。 */
	public static EndPortalTask fill(Agent agent, BlockPos center) {
		return new EndPortalTask(agent, false, center);
	}

	/** 走進以 center 為門心的終界門。 */
	public static EndPortalTask enter(Agent agent, BlockPos center) {
		return new EndPortalTask(agent, true, center);
	}

	@Override
	public String describe() {
		return entering ? "走進終界傳送門" : "嵌終界之眼";
	}

	@Override
	public String progress() {
		String state = phase == null ? (entering ? "walking" : "filling") : switch (phase) {
			case FILL -> "filling";
			case LIGHT -> "lighting";
			case WALK -> "walking";
			case STEP -> "stepping_in";
		};
		return "state=" + state + " portal=" + Fmt.pos(center) + (entering ? "" : " eyes=" + eyes() + "/" + EndPortalPlanner.FRAMES);
	}

	@Override
	public boolean moves() {
		return true;
	}

	@Override
	public boolean crossesDimensions() {
		return entering;
	}

	@Override
	protected void start(Minecraft mc) {
		fromDim = mc.level.dimension();
		fromPos = mc.player.blockPosition();
		phase = entering ? Phase.WALK : Phase.FILL;
		phaseTick = agent.tick();
		if (entering) path(new GoalNear(center.above(), 3));
	}

	@Override
	protected void tick(Minecraft mc) {
		switch (phase) {
			case FILL -> fillTick(mc);
			case LIGHT -> lightTick(mc);
			case WALK -> walkTick(mc);
			case STEP -> stepTick(mc);
		}
	}

	private int eyes() {
		var level = net.minecraft.client.Minecraft.getInstance().level;
		if (level == null) return 0;
		int n = 0;
		for (var c : EndPortalPlanner.ring(center.getX(), center.getY(), center.getZ())) {
			BlockState st = level.getBlockState(new BlockPos(c.x(), c.y(), c.z()));
			if (st.is(Blocks.END_PORTAL_FRAME) && st.getValue(EndPortalFrameBlock.HAS_EYE)) n++;
		}
		return n;
	}

	/** 離自己最近、還沒有眼睛的門框；都有了回傳 null。 */
	private BlockPos nextEmpty(Minecraft mc) {
		BlockPos best = null;
		double bestDist = Double.MAX_VALUE;
		Vec3 eye = mc.player.getEyePosition();
		for (var c : EndPortalPlanner.ring(center.getX(), center.getY(), center.getZ())) {
			BlockPos q = new BlockPos(c.x(), c.y(), c.z());
			BlockState st = mc.level.getBlockState(q);
			if (!st.is(Blocks.END_PORTAL_FRAME) || st.getValue(EndPortalFrameBlock.HAS_EYE)) continue;
			double d = Vec3.atCenterOf(q).distanceToSqr(eye);
			if (d < bestDist) {
				bestDist = d;
				best = q;
			}
		}
		return best;
	}

	private void fillTick(Minecraft mc) {
		if (clicked != null) {
			BlockState st = mc.level.getBlockState(clicked);
			if (st.is(Blocks.END_PORTAL_FRAME) && st.getValue(EndPortalFrameBlock.HAS_EYE)) {
				filled++;
				clicked = null;
				markProgress();
			} else if (agent.tick() - clickedTick < CONFIRM_TICKS) {
				return;
			} else {
				clicked = null;
			}
		}
		BlockPos next = nextEmpty(mc);
		if (next == null) {
			Bari.stopAll();
			phase = Phase.LIGHT;
			phaseTick = agent.tick();
			return;
		}
		if (!Moves.canReach(mc.player, next)) {
			var b = Bari.b();
			if (!b.getCustomGoalProcess().isActive() && !b.getPathingBehavior().isPathing()) {
				if (++idleTicks > IDLE_TICKS) {
					fail(ErrorCode.PATH_BLOCKED, "cannot get within reach of the frame at " + Fmt.pos(next),
						"goto next to the portal frames, then portal action=fill again");
					return;
				}
				path(new GoalNear(next, 2));
			} else {
				idleTicks = 0;
			}
			return;
		}
		Bari.stopAll();
		idleTicks = 0;
		if (tries.merge(next, 1, Integer::sum) > MAX_TRIES) {
			fail(ErrorCode.INVALID_ARGUMENT, "the frame at " + Fmt.pos(next) + " did not take the eye");
			return;
		}
		if (Inv.countWithOffhand(mc.player, Items.ENDER_EYE) == 0) {
			fail(ErrorCode.MISSING_MATERIALS, "ran out of ender eyes with " + eyes() + "/" + EndPortalPlanner.FRAMES + " frames filled",
				"craft ender_eye (ender_pearl + blaze_powder)");
			return;
		}
		if (!Inv.selectBestInHand(mc, Items.ENDER_EYE, blockagent.core.ItemMatcher.ANY)) {
			fail(ErrorCode.INVALID_ARGUMENT, "could not take ender_eye into the hand");
			return;
		}
		long mark = agent.guard.blockMark();
		Moves.useOnWithShieldBypass(mc, next, Direction.UP);
		var blocked = agent.guard.blockedAfter(mark);
		if (blocked != null) {
			fail(blocked.code(), blocked.reason(), blocked.hint());
			return;
		}
		clicked = next;
		clickedTick = agent.tick();
	}

	private void lightTick(Minecraft mc) {
		if (mc.level.getBlockState(center).is(Blocks.END_PORTAL)) {
			done("portal=" + Fmt.pos(center) + " eyes=" + EndPortalPlanner.FRAMES + "/" + EndPortalPlanner.FRAMES + " filled=" + filled
				+ " lit=true hint=\"memory_write the end portal position into places; portal action=enter to go to the End\"");
			return;
		}
		if (agent.tick() - phaseTick > LIGHT_TICKS) {
			fail(ErrorCode.INVALID_ARGUMENT, "all 12 frames have eyes but the portal did not light",
				"the frames must all face inward (placed from inside the ring)");
		}
	}

	private void walkTick(Minecraft mc) {
		if (!mc.level.getBlockState(center).is(Blocks.END_PORTAL)) {
			fail(ErrorCode.NOT_FOUND, "the end portal at " + Fmt.pos(center) + " is gone");
			return;
		}
		if (nearEdge(mc)) {
			Bari.stopAll();
			phase = Phase.STEP;
			phaseTick = agent.tick();
			markProgress();
			return;
		}
		trackApproach(mc, center);
		var b = Bari.b();
		if (!b.getCustomGoalProcess().isActive() && !b.getPathingBehavior().isPathing()) {
			if (++idleTicks > IDLE_TICKS) fail(ErrorCode.PATH_BLOCKED, "no path next to the end portal at " + Fmt.pos(center));
		} else {
			idleTicks = 0;
		}
	}

	private boolean nearEdge(Minecraft mc) {
		Vec3 me = mc.player.position();
		double h = Math.hypot(me.x - (center.getX() + 0.5), me.z - (center.getZ() + 0.5));
		return h <= STEP_RANGE && me.y >= center.getY() - 0.1 && me.y <= center.getY() + 1.5;
	}

	/** 面向門心，按住前進和跳：從地上跳上門框，再往前掉進門裡。首次進終界出口出現通關畫面時自動關閉以返回主世界。 */
	private void stepTick(Minecraft mc) {
		if (mc.gui.screen() instanceof WinScreen win) {
			releaseKeys(mc);
			win.onClose();
			return;
		}
		if (!mc.level.dimension().equals(fromDim)) {
			releaseKeys(mc);
			BlockPos now = mc.player.blockPosition();
			String hint = fromDim.equals(Level.END)
				? "returned to the overworld through the exit portal"
				: "the only way back is the exit portal that appears after the ender dragon dies";
			done("from=" + fromDim.identifier().getPath() + " dim=" + mc.level.dimension().identifier().getPath()
				+ " arrived=" + Fmt.pos(now) + " left=" + Fmt.pos(fromPos) + " hint=\"" + hint + "\"");
			return;
		}
		if (agent.tick() - phaseTick > STEP_TICKS) {
			releaseKeys(mc);
			fail(ErrorCode.TIMEOUT, "stepped toward the end portal for " + STEP_TICKS / 20 + " s without changing dimension",
				"goto next to the portal frames and try again");
			return;
		}
		Moves.lookAtWithPitch(mc.player, Vec3.atCenterOf(center), 0f);
		mc.options.keyUp.setDown(true);
		mc.options.keyJump.setDown(true);
		keysHeld = true;
	}

	private void releaseKeys(Minecraft mc) {
		if (!keysHeld) return;
		mc.options.keyUp.setDown(false);
		mc.options.keyJump.setDown(false);
		keysHeld = false;
	}

	@Override
	protected void onStop(Minecraft mc) {
		releaseKeys(mc);
		Bari.stopAll();
	}

	@Override
	protected void onResume(Minecraft mc) {
		if (phase == Phase.STEP) {
			phase = Phase.WALK;
			path(new GoalNear(center.above(), 3));
			return;
		}
		super.onResume(mc);
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		phaseTick += pausedTicks;
		clickedTick += pausedTicks;
	}
}
