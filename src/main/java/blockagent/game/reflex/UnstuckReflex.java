package blockagent.game.reflex;

import java.util.function.Supplier;
import java.util.function.LongSupplier;
import java.util.function.BooleanSupplier;
import blockagent.game.world.TaskPulse;
import blockagent.game.world.RuleGuard;
import blockagent.game.act.Hands;
import blockagent.game.nav.Walk;
import blockagent.game.act.BreakBlock;
import blockagent.game.nav.Goals;
import blockagent.game.act.Body;
import blockagent.core.StuckPolicy;
import blockagent.core.result.ErrorCode;
import blockagent.game.step.ShoreExit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * 脫困({@code UNSTUCK})：移動中的任務沒有進展、軌跡又困在小範圍時接手；任務只是暫停，脫困後接著做。
 * 維護任務位置軌跡、累計脫困次數，以及水中上岸({@link ShoreExit}：淺水走上岸、深水游到站位)/陸地跳躍破塊退離的狀態機。
 */
final class UnstuckReflex implements Reflex {
	/** 短程淺水上岸最多 8 步，給水流中的走位與跳上岸 5 秒(深水游到站位不受這個限制，由導航自己結案)。 */
	private static final int SHORE_TIMEOUT_TICKS = 100;
	static final String NO_SHORE_ROUTE = "no_shore_route";

	private final Walk walk;
	private final Body body;
	private final Hands hands;
	private final RuleGuard guard;
	private final Supplier<TaskPulse> task;
	private final BooleanSupplier userLooking;
	private final BooleanSupplier navSearching;
	private final LongSupplier clock;
	private final ShoreExit shore;
	private final StuckPolicy.PositionHistory history = new StuckPolicy.PositionHistory();

	/** MCP 執行緒會在 WAIT task_running 讀取目前任務累計的脫困次數(volatile)。 */
	private volatile int attempts;
	private int progressCount;
	/** 位置軌跡只算目前這個任務開始之後的(脫困判斷用)。 */
	private long historyTask;

	/** unstuck：開始挖時鎖定的起點與目標格，避免中途被擠偏方向，且挖通後遠離起點 >= 3 格(大於 movedSinceUnstuck 的 2 格門檻)。 */
	private BlockPos startPos;
	private BlockPos frontBlock;
	private int runAwayAt = -1;
	private Vec3 originPos;
	private boolean fromWater;
	/** 正在挖頭前擋路的那一格。 */
	private BreakBlock digging;

	UnstuckReflex(Walk walk, Body body, Hands hands, RuleGuard guard, Supplier<TaskPulse> task,
				  BooleanSupplier userLooking, BooleanSupplier navSearching, LongSupplier clock) {
		this.walk = walk;
		this.body = body;
		this.hands = hands;
		this.guard = guard;
		this.task = task;
		this.userLooking = userLooking;
		this.navSearching = navSearching;
		this.clock = clock;
		this.shore = new ShoreExit(body, walk);
	}

	int attempts() {
		return attempts;
	}

	@Override
	public void reset() {
		history.clear();
		historyTask = 0;
		attempts = 0;
		progressCount = 0;
	}

	/** 每 tick 記下位置；換了任務或任務有進展時，軌跡與累計次數重新算(脫困累計次數只算同一個任務，任務實際推進後歸零)。 */
	void track(LocalPlayer p, boolean unstuckActive) {
		TaskPulse cur = task.get();
		long id = cur == null ? 0 : cur.id();
		if (id != historyTask) {
			history.clear();
			historyTask = id;
			if (!unstuckActive) {
				attempts = 0;
				progressCount = cur == null ? 0 : cur.progressCount();
			}
		} else if (cur != null && !unstuckActive && cur.progressCount() != progressCount) {
			attempts = 0;
			progressCount = cur.progressCount();
		}
		if (navSearching.getAsBoolean()) return;
		history.add(p.getX(), p.getY(), p.getZ());
	}

	@Override
	public String trigger(Minecraft mc, Reflexes.Kind active) {
		if (navSearching.getAsBoolean()) return null;
		TaskPulse t = task.get();
		// 站著不動但任務有進展不算卡住；無進展且困在小範圍或原地繞圈/折返時觸發(走路 10 秒、破塊或施工挖掘 20 秒，StuckPolicy)
		if (t != null && t.moving() && !mc.player.isPassenger() && !history.isEmpty()) {
			boolean destroying = mc.gameMode != null && mc.gameMode.isDestroying();
			return StuckPolicy.unstuckTriggerReason(t.ticksSinceProgress(), history, t.stuck(), destroying);
		}
		return null;
	}

	@Override
	public void begin(Minecraft mc, long taskId) {
		shore.stop();
		startPos = null;
		frontBlock = null;
		runAwayAt = -1;
		originPos = mc.player == null ? null : mc.player.position();
		fromWater = ShoreExit.inWater(mc);
		TaskPulse cur = task.get();
		if (cur != null) progressCount = cur.progressCount();
		attempts++;
	}

	@Override
	public String finished(Minecraft mc, int activeTicks) {
		return !shore.active() && activeTicks > 20 && movedSinceStart(mc) ? "done" : null;
	}

	/**
	 * 脫困步驟：
	 * - 水中先上岸(淺水沿水面走上乾地，深水交給導航游到最近的站位；不受樹冠遮蔽限制)，仍在水裡且上不了岸時結束原任務。
	 * - 陸地 0–9 tick 跳；第 10 tick 起挖頭前擋路的天然方塊(最多 {@code UNSTUCK_DIG_LIMIT_TICKS})，
	 *   挖通、挖不動或超時後再給 {@code UNSTUCK_ESCAPE_TICKS}(3 秒)走離起點。
	 * 回傳非 null 表示就以那個原因結束。
	 */
	@Override
	public String act(Minecraft mc, int activeTicks) {
		LocalPlayer p = mc.player;
		if (shore.active()) {
			return switch (shore.tick(mc, clock.getAsLong(), userLooking.getAsBoolean(), null)) {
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
			stopDigging();
			startPos = p.blockPosition().immutable();
			if (!shore.start(mc, clock.getAsLong() + SHORE_TIMEOUT_TICKS, null)) {
				return NO_SHORE_ROUTE;
			}
			return null;
		}
		if (runAwayAt >= 0) {
			if (StuckPolicy.unstuckEscapeTimedOut(activeTicks, runAwayAt)) return "still_stuck";
			return null;
		}
		if (activeTicks < 10) {
			body.press(Body.Key.JUMP);
			return null;
		}
		if (activeTicks == 10) {
			startPos = p.blockPosition().immutable();
			BlockPos front = startPos.relative(p.getDirection()).above();
			if (diggable(mc, front)) {
				frontBlock = front;
				digging = new BreakBlock(hands, front);
			}
		}
		boolean inTime = activeTicks < 10 + StuckPolicy.UNSTUCK_DIG_LIMIT_TICKS;
		if (digging != null && inTime && diggable(mc, frontBlock) && digging.tick(mc).pending()) return null;
		stopDigging();
		startRunAway(p, activeTicks);
		return null;
	}

	/** 只挖天然方塊：自己放的方塊(例如剛蓋的牆)規矩上可以挖，但脫困時不該拆掉。 */
	private boolean diggable(Minecraft mc, BlockPos pos) {
		BlockState st = mc.level.getBlockState(pos);
		return !st.isAir() && st.getFluidState().isEmpty() && st.getDestroySpeed(mc.level, pos) >= 0
			&& guard.isNatural(st) && guard.canBreak(mc.level, pos).allowed();
	}

	private void stopDigging() {
		if (digging != null) digging.reset();
		digging = null;
		frontBlock = null;
	}

	/** 累計失敗到上限或水裡確定上不了岸，任務以走不通結束。 */
	@Override
	public Ending end(Minecraft mc, String how) {
		String stuckInWater = shore.failure();
		stopDigging();
		releaseControls();
		Ending ending = Ending.resume("jump_dig_or_back_off");
		if (NO_SHORE_ROUTE.equals(how)) {
			resetAttempts();
			ending = ending.fail(ErrorCode.PATH_BLOCKED, stuckInWater, ShoreExit.NO_ROUTE_HINT)
				.note(" task_failed=true | hint=" + ShoreExit.NO_ROUTE_HINT);
		} else if (StuckPolicy.shouldCancelAfterUnstuck(how, attempts)) {
			resetAttempts();
			ending = ending.failResumed(ErrorCode.PATH_BLOCKED, "interrupted by the unstuck (failed " + StuckPolicy.MAX_ATTEMPTS + " times) reflex")
				.note(" unstuck_failed=" + StuckPolicy.MAX_ATTEMPTS + " task_failed=true");
		}
		history.clear();
		return ending;
	}

	private void releaseControls() {
		shore.stop();
		startPos = null;
		frontBlock = null;
		runAwayAt = -1;
		originPos = null;
		fromWater = false;
	}

	private void resetAttempts() {
		attempts = 0;
		progressCount = 0;
	}

	@Override
	public void stop(Minecraft mc) {
		stopDigging();
		releaseControls();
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
		walk.to(Goals.away(3, startPos != null ? startPos : p.blockPosition()));
	}
}
