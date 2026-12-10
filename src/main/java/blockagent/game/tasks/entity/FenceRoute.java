package blockagent.game.tasks.entity;


import blockagent.game.tasks.Task;
import baritone.api.pathing.goals.Goal;
import blockagent.core.entity.HerdPlan;
import blockagent.core.entity.PenScan;
import blockagent.game.Fmt;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 田被柵欄圍起來時，像玩家一樣從柵欄門進出(harvest、till_and_plant 共用)：要走去的地方跟自己不在同一個圍欄裡，
 * 先從所在圍欄的門出去、再從目的地圍欄的門進去，每次穿過都把門關上({@link PenDoor})；收工時開工前在圍欄外就走出來。
 * 往圍欄裡走的目標只認圍欄裡的落腳處，Baritone 不會繞到柵欄外面站著搆。沒有柵欄門的圍欄不管，照常尋路。
 */
public final class FenceRoute {
	/**
	 * 範圍裡被柵欄圍起來的地方：有柵欄門的圍欄(會從門進出)與沒有門的圍欄數。
	 * 圍欄內部只存不可變的格子資料，Baritone 尋路執行緒判斷目標時會讀({@link #within})。
	 */
	public record Fences(List<HerdTask.Pen> gated, int gateless) {
		/** 開工回報：從哪些柵欄門進出、有幾個圍欄沒有門。 */
		public Kv report() {
			return Kv.of().put("gate", gated.isEmpty() ? null : String.join(";", gated.stream().map(p -> Fmt.pos(p.gate())).toList()))
				.putIf(gateless > 0, "fenced_no_gate", gateless);
		}
	}

	private final Task task;
	private final List<PenDoor> doors;
	private boolean startedOutside;
	private PenDoor current;
	private Goal pending;
	private BlockPos pendingWhere;
	private boolean leaving;
	private boolean leftOpen;
	private String failure;
	private String hint;

	public FenceRoute(Task task, ClientLevel level, Fences fences) {
		this.task = task;
		List<PenDoor> list = new ArrayList<>();
		for (HerdTask.Pen pen : fences.gated()) list.add(new PenDoor(task, level, pen));
		this.doors = List.copyOf(list);
	}

	/**
	 * 找出 {@code feet}(要去的地方，腳的高度)與自己所在的圍欄：每一格往外找({@link PenScan#around})，找過的格子不再找。
	 * 柵欄門照 {@link HerdTask#inspect} 挑(門外通到開放處的優先)。
	 */
	public static Fences find(ClientLevel level, Collection<BlockPos> feet, BlockPos player) {
		PenScan.World w = HerdTask.penWorld(level);
		Set<HerdPlan.Cell> seen = new HashSet<>();
		List<HerdTask.Pen> gated = new ArrayList<>();
		int gateless = 0;
		List<BlockPos> starts = new ArrayList<>(feet.size() + 1);
		starts.add(player);
		starts.addAll(feet);
		for (BlockPos f : starts) {
			if (seen(seen, f)) continue;
			PenScan.Result r = PenScan.around(w, f.getX(), f.getY(), f.getZ());
			if (r == null) continue;
			seen.addAll(r.cells());
			if (!r.enclosed()) continue;
			HerdTask.Pen pen = HerdTask.inspect(level, HerdPlan.Pen.of(r.cells()), player);
			if (pen.gate() == null) gateless++;
			else gated.add(pen);
		}
		return new Fences(List.copyOf(gated), gateless);
	}

	private static boolean seen(Set<HerdPlan.Cell> seen, BlockPos f) {
		for (int dy = -HerdPlan.PEN_Y_SLACK; dy <= HerdPlan.PEN_Y_SLACK; dy++) {
			if (seen.contains(new HerdPlan.Cell(f.getX(), f.getY() + dy, f.getZ()))) return true;
		}
		return false;
	}

	/** 有要從門進出的圍欄：任務期間不讓 Baritone 挖或放(挖穿柵欄底下或墊方塊翻過柵欄)。 */
	public boolean fenced() {
		return !doors.isEmpty();
	}

	/** 任務開始時記下自己在不在圍欄外(收工時走回那一側)。 */
	public void start(Minecraft mc) {
		startedOutside = doorAt(mc.player.blockPosition()) == null;
	}

	private PenDoor doorAt(BlockPos feet) {
		for (PenDoor d : doors) {
			if (d.contains(feet)) return d;
		}
		return null;
	}

	/** 自己跟 {@code where} 在同一側(同一個圍欄裡，或都不在有門的圍欄裡)。 */
	public boolean sameSide(Minecraft mc, BlockPos where) {
		return doorAt(mc.player.blockPosition()) == doorAt(where);
	}

	/** 正在穿門：任務這 tick 交給 {@link #tick}。 */
	public boolean busy() {
		return current != null;
	}

	/** 往 {@code where} 走(goal 是交給 Baritone 的目標)：跟自己不在同一側就先穿門，穿過後再走。 */
	public void go(Minecraft mc, Goal goal, BlockPos where) {
		PenDoor here = doorAt(mc.player.blockPosition()), there = doorAt(where);
		if (here != there) {
			pending = goal;
			pendingWhere = where;
			current = here != null ? here : there;
			current.begin(here == null);
			return;
		}
		task.path(there == null ? goal : within(goal, there.pen().area()));
	}

	/** 只認圍欄裡的落腳處。{@code area} 不可變，可在 Baritone 尋路執行緒讀。 */
	private static Goal within(Goal goal, HerdPlan.Pen area) {
		return new Goal() {
			@Override
			public boolean isInGoal(int x, int y, int z) {
				return goal.isInGoal(x, y, z) && area.contains(x, y, z);
			}

			@Override
			public double heuristic(int x, int y, int z) {
				return goal.heuristic(x, y, z);
			}
		};
	}

	/** 穿門這一步；穿過後接著往原本要去的地方走(可能還要再穿一個門)。 */
	public PenDoor.Status tick(Minecraft mc) {
		PenDoor.Status s = current.tick(mc);
		if (s == PenDoor.Status.RUNNING) return s;
		leftOpen |= current.leftOpen();
		if (s == PenDoor.Status.BLOCKED) {
			failure = current.failure();
			hint = current.hint();
			current = null;
			pending = null;
			return s;
		}
		current = null;
		if (pending != null) {
			Goal g = pending;
			pending = null;
			go(mc, g, pendingWhere);
		}
		return current == null ? PenDoor.Status.DONE : PenDoor.Status.RUNNING;
	}

	/** 收工：開工時在圍欄外、現在在圍欄裡就走出去關門。做完回 DONE，走不出去回 BLOCKED。 */
	public PenDoor.Status leave(Minecraft mc) {
		if (current == null) {
			PenDoor here = startedOutside && !leaving ? doorAt(mc.player.blockPosition()) : null;
			leaving = true;
			if (here == null) return PenDoor.Status.DONE;
			pending = null;
			current = here;
			current.begin(false);
		}
		return tick(mc);
	}

	/** 穿門走不過去的原因與建議。 */
	public String failure() {
		return failure;
	}

	public String hint() {
		return hint;
	}

	/** 收工回報：有門沒關上。 */
	public Kv report() {
		return Kv.of().putIf(leftOpen, "gate_open", true);
	}

	public void stop(Minecraft mc) {
		if (current != null) current.stop(mc);
	}

	public void resume() {
		if (current != null) current.resume();
	}

	public void shiftTimers(long pausedTicks) {
		for (PenDoor d : doors) d.shiftTimers(pausedTicks);
	}
}
