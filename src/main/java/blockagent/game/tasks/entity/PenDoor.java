package blockagent.game.tasks.entity;


import blockagent.game.scan.Reach;
import blockagent.game.act.Moves;
import blockagent.game.tasks.Task;
import baritone.api.pathing.goals.GoalBlock;
import blockagent.core.StuckPolicy;
import blockagent.game.Bari;
import blockagent.game.Fmt;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/**
 * 穿過圍欄的柵欄門進去或出來，穿過後隨手關門(livestock 進出畜欄、harvest 與 till_and_plant 進出圍起來的田共用)。
 * 走到門外(內)那格、自己點開門、直直穿過門走到門內(外)那格，再從那一側把門關上。關著的門 Baritone 會亂穿(見 {@link PenGate})，
 * 所以門口這一段不交給 Baritone 規劃，由這裡一步一步走。
 */
public final class PenDoor {
	public enum Status {RUNNING, DONE, BLOCKED}

	/** 由使用的任務決定的細節：開門前收起什麼、門口還有什麼要先等。 */
	interface Hooks {
		/** 每 tick 開始時(開關門與穿門前)。 */
		default void beforeGate(Minecraft mc) {
		}

		/** 門還關著、人已在門口時，回 true 就先不開門(例如等貼在門邊的動物走開)。 */
		default boolean holdGate(Minecraft mc) {
			return false;
		}
	}

	private static final Hooks NO_HOOKS = new Hooks() {
	};

	/** 重新規劃路線的最短間隔(1 秒；經驗值，同 herd、livestock 追動物)。 */
	private static final int REPATH_TICKS = 20;
	/** 卡在門格裡往前擠最多多久：取脫困反射判定走路卡住門檻的 4/5(8 秒；經驗值，同 herd 等落後動物)。 */
	private static final int DOORWAY_MAX_TICKS = StuckPolicy.Category.WALK.ticks() * 4 / 5;
	/** 關門最多點幾次：點下去門沒關上(點到擠進門板的動物、伺服器沒回)再試一次，還是開著就回報門沒關(經驗值)。 */
	private static final int CLOSE_TRIES = 2;
	/** 離門內(外)那格多近算走到門口(格；同 {@link #reachedFar} 判斷出門的距離)。 */
	private static final double AT_CELL = 1.5;

	private final Task task;
	private final ClientLevel level;
	private final HerdTask.Pen pen;
	private final Hooks hooks;
	/** 門內那格(從門往欄內一步)。 */
	private final BlockPos inner;

	private boolean active;
	/** 這次往欄內走。 */
	private boolean in;
	/** 已經穿過門，接著關門。 */
	private boolean closing;
	private int ticks;
	private int clicks;
	private BlockPos gateClicked;
	private long gateClickedAt;
	private int doorwayTicks;
	private boolean forwardHeld;
	private BlockPos goalPos;
	private long lastPathTick = Long.MIN_VALUE / 2;
	private int pathFailures;
	private String failure;
	private String hint;
	private boolean leftOpen;

	PenDoor(Task task, ClientLevel level, HerdTask.Pen pen) {
		this(task, level, pen, NO_HOOKS);
	}

	/** {@code pen} 要有柵欄門({@link HerdTask.Pen#gate()} 不是 null)。 */
	PenDoor(Task task, ClientLevel level, HerdTask.Pen pen, Hooks hooks) {
		this.task = task;
		this.level = level;
		this.pen = pen;
		this.hooks = hooks;
		int[] out = pen.out(pen.gate());
		this.inner = pen.gate().offset(-out[0], 0, -out[1]);
	}

	HerdTask.Pen pen() {
		return pen;
	}

	/** 這格(腳下那格的方塊座標)在圍欄裡。 */
	boolean contains(BlockPos feet) {
		return pen.area().contains(feet.getX(), feet.getY(), feet.getZ());
	}

	boolean active() {
		return active;
	}

	/** 開始穿門：{@code in} 為真時往欄內走；已經在那一側就只把門關上。 */
	void begin(boolean in) {
		this.in = in;
		active = true;
		closing = false;
		failure = null;
		hint = null;
		leftOpen = false;
		ticks = 0;
		clicks = 0;
		gateClicked = null;
		doorwayTicks = 0;
		goalPos = null;
		pathFailures = 0;
	}

	/** {@link Status#BLOCKED} 的原因與建議。 */
	String failure() {
		return failure;
	}

	String hint() {
		return hint;
	}

	/** 這次結束時門還開著(關不上或走不到關門的位置)。 */
	boolean leftOpen() {
		return leftOpen;
	}

	Status tick(Minecraft mc) {
		if (!active) return Status.DONE;
		ticks++;
		hooks.beforeGate(mc);
		return closing ? close(mc) : pass(mc);
	}

	// ---- 穿門 ----

	/** 已經在要去的那一側：往裡走時人在欄內、身體沒碰到門；往外走時人在門外那格附近。 */
	private boolean reachedFar(LocalPlayer p) {
		BlockPos b = p.blockPosition();
		if (in) return contains(b) && !PenGate.standingIn(p, pen.gate());
		return !contains(b) && !pen.area().onEdge(b.getX(), b.getY(), b.getZ()) && b.closerThan(pen.outside(), AT_CELL);
	}

	/**
	 * 站在門口開得到門：往裡走時站在門外那格(或已經擠進門格)；往外走時在欄內門邊。
	 * 開門不怕身體碰到門那格(關著的門板只有中間一條，人可以半個身子貼進門格)；會卡住的是關門。
	 */
	private boolean atDoor(LocalPlayer p) {
		BlockPos b = p.blockPosition();
		if (in) return b.equals(pen.outside()) || PenGate.standingIn(p, pen.gate());
		return Reach.canReach(p, pen.gate()) && contains(b) && b.closerThan(inner, AT_CELL);
	}

	private Status pass(Minecraft mc) {
		LocalPlayer p = mc.player;
		BlockPos g = pen.gate();
		if (reachedFar(p)) {
			closing = true;
			ticks = 0;
			stopWalking();
			task.markProgress();
			return close(mc);
		}
		if (awaitingGate(g, true)) return Status.RUNNING;
		if (!PenGate.isOpen(level, g)) {
			if (!atDoor(p)) {
				if (walkTo(mc, in ? pen.outside() : inner)) return Status.RUNNING;
				return in ? block("cannot reach the gate at " + Fmt.pos(g), "check the way to the pen with inspect_area")
					: block("cannot walk back to the gate at " + Fmt.pos(g), "check the gate with inspect_area");
			}
			if (hooks.holdGate(mc)) {
				stopWalking();
				return Status.RUNNING;
			}
			clickGate(mc, g);
			return Status.RUNNING;
		}
		if (passDoor(mc, in ? inner : pen.outside())) return Status.RUNNING;
		return block("cannot walk " + (in ? "into" : "out of") + " the pen through the gate at " + Fmt.pos(g),
			"something may be crowding the gate; check the gate with inspect_area");
	}

	/**
	 * 穿過門口到門內(外)那格：還沒進門格時由 Baritone 走到門口；身體已在門格裡就看著那格自己往前走，把擋在門口的動物擠開
	 * (Baritone 不把動物當障礙，被擋住或被擠到門格側邊就規劃不出路，gametest 實測)。走不過去回 false。
	 */
	private boolean passDoor(Minecraft mc, BlockPos cell) {
		LocalPlayer p = mc.player;
		if (!PenGate.standingIn(p, pen.gate())) {
			releaseForward(mc);
			return walkTo(mc, cell);
		}
		if (++doorwayTicks > DOORWAY_MAX_TICKS) {
			releaseForward(mc);
			return false;
		}
		stopWalking();
		task.trackApproach(mc, cell);
		if (task.agent.control.userLooking()) {
			releaseForward(mc);
			return true;
		}
		Moves.lookAtWithPitch(p, Vec3.atCenterOf(cell), 0);
		mc.options.keyUp.setDown(true);
		forwardHeld = true;
		return true;
	}

	// ---- 關門 ----

	/** 從這一側把門關上(等擋在門板上的動物讓開，最多 {@link PenGate#CLEAR_MAX_TICKS})；關不上就記下門還開著。 */
	private Status close(Minecraft mc) {
		LocalPlayer p = mc.player;
		BlockPos g = pen.gate();
		if (awaitingGate(g, false)) return Status.RUNNING;
		if (!PenGate.isOpen(level, g)) return end(Status.DONE);
		if (clicks >= CLOSE_TRIES) {
			leftOpen = true;
			return end(Status.DONE);
		}
		if (!Reach.canReach(p, g) || PenGate.standingIn(p, g)) {
			// 站在門那一格關門會把自己卡在門裡：退到門內(外)那格；已經在那格身體還碰到門，再退一格
			int[] out = pen.out(g);
			int dir = in ? -1 : 1;
			BlockPos back = g.offset(out[0] * dir, 0, out[1] * dir);
			if (p.blockPosition().equals(back)) back = back.offset(out[0] * dir, 0, out[1] * dir);
			if (walkTo(mc, back)) return Status.RUNNING;
			leftOpen = true;
			return end(Status.DONE);
		}
		stopWalking();
		if (PenGate.panelBlocked(mc, g) && ticks <= PenGate.CLEAR_MAX_TICKS) return Status.RUNNING;
		clickGate(mc, g);
		clicks++;
		return Status.RUNNING;
	}

	// ---- 門與走路 ----

	private void clickGate(Minecraft mc, BlockPos g) {
		stopWalking();
		PenGate.click(mc, g);
		gateClicked = g;
		gateClickedAt = task.agent.tick();
	}

	/** 剛點了門、還在等方塊更新成 {@code open}：等到了或等太久都結束等待；還在等回 true。 */
	private boolean awaitingGate(BlockPos g, boolean open) {
		if (gateClicked == null) return false;
		if (PenGate.isOpen(level, g) != open && task.agent.tick() - gateClickedAt <= PenGate.CONFIRM_TICKS) return true;
		gateClicked = null;
		task.markProgress();
		return false;
	}

	/** 走到某一格(門內、門外那格：都是直直穿過門，不讓 Baritone 斜著擠過門格)；走不到(Baritone 停了又沒到)累計到上限回 false。 */
	private boolean walkTo(Minecraft mc, BlockPos cell) {
		task.trackApproach(mc, cell);
		boolean retarget = !cell.equals(goalPos);
		if (!retarget && (Bari.busy() || task.agent.tick() - lastPathTick < REPATH_TICKS)) return true;
		if (!retarget && StuckPolicy.isExhausted(++pathFailures)) return false;
		if (retarget) {
			pathFailures = 0;
			task.resetApproach();
		}
		goalPos = cell;
		lastPathTick = task.agent.tick();
		task.path(new GoalBlock(cell));
		return true;
	}

	private void stopWalking() {
		if (goalPos != null || Bari.busy()) Bari.stopAll();
		goalPos = null;
	}

	private void releaseForward(Minecraft mc) {
		if (forwardHeld && mc != null && mc.options != null) mc.options.keyUp.setDown(false);
		forwardHeld = false;
	}

	private Status block(String why, String advice) {
		failure = why;
		hint = advice;
		return end(Status.BLOCKED);
	}

	private Status end(Status s) {
		active = false;
		stopWalking();
		releaseForward(Minecraft.getInstance());
		task.markProgress();
		return s;
	}

	// ---- 任務生命週期 ----

	/** 任務被取消或被反射打斷：放開前進鍵。 */
	void stop(Minecraft mc) {
		releaseForward(mc);
		goalPos = null;
	}

	/** 反射接手後：重新規劃路線，點門從頭來。 */
	void resume() {
		goalPos = null;
		gateClicked = null;
		ticks = 0;
	}

	void shiftTimers(long pausedTicks) {
		gateClickedAt += pausedTicks;
		lastPathTick += pausedTicks;
	}
}
