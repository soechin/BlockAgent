package blockagent.game.reflex;

import blockagent.game.scan.Reach;
import baritone.api.pathing.goals.GoalRunAway;
import blockagent.core.StuckPolicy;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.tasks.build.BreakTask;
import blockagent.game.act.Moves;
import blockagent.game.tasks.ShoreExit;
import blockagent.game.tasks.Task;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * 脫困反射協作者({@code UNSTUCK})：
 * 維護任務位置軌跡、累計脫困次數，以及水中淺水上岸/陸地跳躍破塊退離的狀態機。
 */
final class UnstuckHandler {
	/** 短程淺水上岸最多 8 步，給水流中的走位與跳上岸 5 秒。 */
	private static final int SHORE_TIMEOUT_TICKS = 100;
	static final String NO_SHORE_ROUTE = "no_shore_route";

	private final Agent agent;
	private final ShoreExit shore = new ShoreExit();
	private final StuckPolicy.PositionHistory history = new StuckPolicy.PositionHistory();

	/** MCP 執行緒會在 WAIT task_running 讀取目前任務累計的脫困次數(volatile)。 */
	private volatile int attempts;
	private int progressCount;
	/** 位置軌跡只算目前這個任務開始之後的(脫困判斷用)。 */
	private Task historyTask;

	/** unstuck：開始挖時鎖定的起點與目標格，避免中途被擠偏方向，且挖通後遠離起點 >= 3 格(大於 movedSinceUnstuck 的 2 格門檻)。 */
	private BlockPos startPos;
	private BlockPos frontBlock;
	private int runAwayAt = -1;
	private Vec3 originPos;
	private boolean fromWater;

	UnstuckHandler(Agent agent) {
		this.agent = agent;
	}

	int attempts() {
		return attempts;
	}

	void resetEnabled() {
		history.clear();
		historyTask = null;
		attempts = 0;
		progressCount = 0;
	}

	void syncHistory(LocalPlayer p, Task cur, boolean unstuckActive) {
		if (cur != historyTask) {
			history.clear();
			historyTask = cur;
			// 脫困累計次數只算同一個任務，且在任務實際推進後歸零(H12)
			if (!unstuckActive) {
				attempts = 0;
				progressCount = cur == null ? 0 : cur.progressCount();
			}
		} else if (cur != null && !unstuckActive && cur.progressCount() != progressCount) {
			attempts = 0;
			progressCount = cur.progressCount();
		}
		history.add(p.getX(), p.getY(), p.getZ());
	}

	String trigger(Minecraft mc) {
		Task t = agent.tasks.current();
		// 站著不動但任務有進展不算卡住；無進展且困在小範圍或原地繞圈/折返時觸發(走路 10 秒、破塊或施工挖掘 20 秒，StuckPolicy)
		if (t != null && t.moves() && !mc.player.isPassenger() && !history.isEmpty()) {
			boolean destroying = mc.gameMode != null && mc.gameMode.isDestroying();
			return StuckPolicy.unstuckTriggerReason(t.ticksSinceProgress(), history, t.stuckCategory(), destroying);
		}
		return null;
	}

	void resetForBegin(Minecraft mc, boolean startingUnstuck) {
		shore.stop(mc);
		startPos = null;
		frontBlock = null;
		runAwayAt = -1;
		originPos = mc.player == null ? null : mc.player.position();
		fromWater = startingUnstuck && ShoreExit.inWater(mc);
	}

	void onBegin(Task currentTask) {
		if (currentTask != null) progressCount = currentTask.progressCount();
		attempts++;
	}

	boolean done(Minecraft mc, int activeTicks) {
		return !shore.active() && activeTicks > 20 && movedSinceStart(mc);
	}

	/**
	 * 脫困步驟：
	 * - 水中先走淺水上岸(不受樹冠遮蔽限制)，仍在水裡且無可走路線時結束原任務。
	 * - 陸地 0–9 tick 跳；第 10 tick 起挖頭前可破壞天然方塊(最多 UNSTUCK_DIG_LIMIT_TICKS)，
	 *   挖通或超時後再給足 UNSTUCK_ESCAPE_TICKS(3 秒)走離起點(H12、P3-M1)。
	 * 回傳非 null 表示需立即結束脫困反射的結果字串。
	 */
	String act(Minecraft mc, int activeTicks) {
		LocalPlayer p = mc.player;
		if (shore.active()) {
			return switch (shore.tick(mc, agent.tick(), agent.control.userLooking(), null)) {
				case ARRIVED -> "done";
				case FAILED -> {
					if (ShoreExit.inWater(mc)) yield NO_SHORE_ROUTE;
					startRunAway(p, activeTicks);
					yield null;
				}
				case WALKING -> null;
			};
		}
		if (ShoreExit.inWater(mc)) {
			fromWater = true;
			mc.gameMode.stopDestroyBlock();
			Moves.releaseMovement(mc);
			startPos = p.blockPosition().immutable();
			if (!shore.start(mc, agent.tick() + SHORE_TIMEOUT_TICKS, null, false)) {
				return NO_SHORE_ROUTE;
			}
			return null;
		}
		if (runAwayAt >= 0) {
			if (StuckPolicy.unstuckEscapeTimedOut(activeTicks, runAwayAt)) return "still_stuck";
			return null;
		}
		int digDeadline = 10 + StuckPolicy.UNSTUCK_DIG_LIMIT_TICKS;
		if (activeTicks < 10) {
			mc.options.keyJump.setDown(true);
		} else if (activeTicks == 10) {
			mc.options.keyJump.setDown(false);
			startPos = p.blockPosition().immutable();
			BlockPos front = startPos.relative(p.getDirection()).above();
			BlockState st = mc.level.getBlockState(front);
			boolean diggable = !st.isAir() && st.getFluidState().isEmpty() && st.getDestroySpeed(mc.level, front) >= 0
				&& agent.guard.isNatural(st) && agent.guard.canBreak(mc.level, front).allowed();
			// 只挖天然方塊：自己放的方塊(例如剛蓋的牆)也可以挖，但脫困時不該拆掉
			if (diggable) {
				BreakTask.equipBestTool(mc, st);
				mc.gameMode.startDestroyBlock(front, Reach.faceToward(p, front));
				frontBlock = front;
			} else {
				startRunAway(p, activeTicks);
			}
		} else if (activeTicks < digDeadline) {
			if (frontBlock != null) {
				BlockState st = mc.level.getBlockState(frontBlock);
				boolean diggable = !st.isAir() && st.getFluidState().isEmpty() && st.getDestroySpeed(mc.level, frontBlock) >= 0
					&& agent.guard.isNatural(st) && agent.guard.canBreak(mc.level, frontBlock).allowed();
				if (diggable) {
					mc.gameMode.continueDestroyBlock(frontBlock, Reach.faceToward(p, frontBlock));
				} else {
					mc.gameMode.stopDestroyBlock();
					frontBlock = null;
					startRunAway(p, activeTicks);
				}
			}
		} else {
			if (frontBlock != null) {
				mc.gameMode.stopDestroyBlock();
				frontBlock = null;
			}
			startRunAway(p, activeTicks);
		}
		return null;
	}

	void releaseControls(Minecraft mc) {
		shore.stop(mc);
		startPos = null;
		frontBlock = null;
		runAwayAt = -1;
		originPos = null;
		fromWater = false;
	}

	void clearHistory() {
		history.clear();
	}

	void resetAttempts() {
		attempts = 0;
		progressCount = 0;
	}

	void stopAll(Minecraft mc) {
		releaseControls(mc);
		history.clear();
		attempts = 0;
		progressCount = 0;
	}

	private boolean movedSinceStart(Minecraft mc) {
		if (fromWater) return ShoreExit.onDryGround(mc);
		if (originPos == null || history.isEmpty() || ShoreExit.inWater(mc)) return false;
		return history.lastDistanceTo(originPos.x, originPos.y, originPos.z) > 2;
	}

	private void startRunAway(LocalPlayer p, int activeTicks) {
		runAwayAt = activeTicks;
		Bari.path(new GoalRunAway(3, startPos != null ? startPos : p.blockPosition()));
	}
}
