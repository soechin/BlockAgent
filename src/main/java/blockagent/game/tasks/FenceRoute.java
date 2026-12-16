package blockagent.game.tasks;


import blockagent.game.scan.Pens;
import blockagent.core.result.Outcome;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.WalkTo;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import blockagent.core.nav.Goal;
import blockagent.core.entity.HerdPlan;
import blockagent.core.entity.PenScan;
import blockagent.game.Fmt;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 田被柵欄圍起來時，像玩家一樣從柵欄門進出(harvest、till_and_plant 共用)：要走去的地方跟自己不在同一個圍欄裡，
 * 先從所在圍欄的門出去、再從目的地圍欄的門進去，每次穿過都把門關上({@link PenDoor})；收工時開工前在圍欄外就走出來。
 * 任務用 {@link #walk} 與 {@link #exit} 兩個步驟。
 * 往圍欄裡走的目標只認圍欄裡的落腳處，Baritone 不會繞到柵欄外面站著搆。沒有柵欄門的圍欄不管，照常尋路。
 */
public final class FenceRoute {
	/**
	 * 範圍裡被柵欄圍起來的地方：有柵欄門的圍欄(會從門進出)與沒有門的圍欄數。
	 * 圍欄內部只存不可變的格子資料，Baritone 尋路執行緒判斷目標時會讀({@link #within})。
	 */
	public record Fences(List<Pens.Pen> gated, int gateless) {
		/** 開工回報：從哪些柵欄門進出、有幾個圍欄沒有門。 */
		public Kv report() {
			return Kv.of().put("gate", gated.isEmpty() ? null : String.join(";", gated.stream().map(p -> Fmt.pos(p.gate())).toList()))
				.putIf(gateless > 0, "fenced_no_gate", gateless);
		}
	}

	private final Task task;
	private final List<PenDoor> doors;
	private boolean startedOutside;
	/** 正在穿的門與方向；穿到一半被放棄時留著，下一個要走路的步驟會先把它穿完(把門關上)。 */
	private PenDoor current;
	private boolean currentIn;
	private boolean leftOpen;

	public FenceRoute(Task task, ClientLevel level, Fences fences) {
		this.task = task;
		List<PenDoor> list = new ArrayList<>();
		for (Pens.Pen pen : fences.gated()) list.add(new PenDoor(task, level, pen));
		this.doors = List.copyOf(list);
	}

	/**
	 * 找出 {@code feet}(要去的地方，腳的高度)與自己所在的圍欄：每一格往外找({@link PenScan#around})，找過的格子不再找。
	 * 柵欄門照 {@link HerdTask#inspect} 挑(門外通到開放處的優先)。
	 */
	public static Fences find(ClientLevel level, Collection<BlockPos> feet, BlockPos player) {
		PenScan.World w = Pens.penWorld(level);
		Set<HerdPlan.Cell> seen = new HashSet<>();
		List<Pens.Pen> gated = new ArrayList<>();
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
			Pens.Pen pen = Pens.inspect(level, HerdPlan.Pen.of(r.cells()), player);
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
		startedOutside = doorHolding(mc.player) == null;
	}

	/** 身體在哪個有門的圍欄裡(碰撞箱在柵欄哪一側，見 {@link PenDoor#holds})；都不在回 null。 */
	private PenDoor doorHolding(Entity e) {
		for (PenDoor d : doors) {
			if (d.holds(e)) return d;
		}
		return null;
	}

	private PenDoor doorAt(BlockPos feet) {
		for (PenDoor d : doors) {
			if (d.contains(feet)) return d;
		}
		return null;
	}

	/** 自己跟實體 {@code e}(例如掉落物)在同一側(同一個圍欄裡，或都不在有門的圍欄裡)：看牠的身體，貼著柵欄、中心落在柵欄格的也分得出在哪一側。 */
	public boolean sameSide(Minecraft mc, Entity e) {
		return doorHolding(mc.player) == doorHolding(e);
	}

	/**
	 * 往 {@code where} 走的步驟({@code goal} 是交給導航的目標)：已經 {@code arrived} 就不動；跟自己不在同一側就先穿門、隨手關門，
	 * 再走過去。門過不去以 {@code PATH_BLOCKED} 失敗；走不到時的結果由 {@code unreachable} 決定。
	 */
	public Step walk(Goal goal, BlockPos where, Predicate<Minecraft> arrived, Function<Minecraft, Outcome> unreachable) {
		return walk(goal, where, () -> doorAt(where), arrived, unreachable);
	}

	/**
	 * 同上，往實體 {@code target}(例如掉落物)走：在哪一側看牠的身體({@link PenDoor#holds})。貼著柵欄的掉落物中心常落在柵欄格，
	 * 照格子算會被當成在圍欄外，人就出去再從外面走回來撿，來回穿門。
	 */
	public Step walk(Goal goal, Entity target, Predicate<Minecraft> arrived, Function<Minecraft, Outcome> unreachable) {
		return walk(goal, target.blockPosition(), () -> doorHolding(target), arrived, unreachable);
	}

	private Step walk(Goal goal, BlockPos where, Supplier<PenDoor> there, Predicate<Minecraft> arrived, Function<Minecraft, Outcome> unreachable) {
		return Steps.defer(() -> {
			if (arrived.test(Minecraft.getInstance())) return null;
			return Steps.seq(Steps.loop(() -> doorToward(there.get())),
				Steps.defer(() -> WalkTo.toward(task, inside(goal, there.get()), where, arrived, unreachable)));
		});
	}

	/** 收工的步驟：開工時在圍欄外、現在在圍欄裡就走出去關門；走不出去以 {@code PATH_BLOCKED} 失敗。 */
	public Step exit() {
		return Steps.loop(() -> {
			if (current != null) return resumeDoor();
			if (!startedOutside) return null;
			var player = Minecraft.getInstance().player;
			// 門格不在圍欄內部。撿東西追到門格時，仍須走到外面再關門。
			for (PenDoor door : doors) {
				if (!door.leftOpen() && PenGate.isOpen(player.level(), door.pen().gate()) && PenGate.standingIn(player, door.pen().gate())) return throughDoor(door, false);
			}
			PenDoor here = doorHolding(player);
			return here == null ? null : throughDoor(here, false);
		});
	}

	/** 正在穿門(門開著、人在門口)：這段時間沒辦法做別的事。 */
	public boolean crossing() {
		return current != null;
	}

	/** 往目的地(在 {@code there} 這個圍欄裡，null 是都不在)還要穿的下一個門；已經在同一側回 null。上次穿到一半被打斷的先穿完(把門關上)。 */
	private Step doorToward(PenDoor there) {
		if (current != null) return resumeDoor();
		PenDoor here = doorHolding(Minecraft.getInstance().player);
		if (here == there) return null;
		return throughDoor(here != null ? here : there, here == null);
	}

	private Step resumeDoor() {
		return throughDoor(current, currentIn);
	}

	private Step throughDoor(PenDoor door, boolean in) {
		current = door;
		currentIn = in;
		Step done = Steps.run(_ -> {
			leftOpen |= door.leftOpen();
			current = null;
		});
		return Steps.seq(Steps.mapFailure(door.cross(in), o -> {
			current = null;
			return o;
		}), done);
	}

	private static Goal inside(Goal goal, PenDoor there) {
		return there == null ? goal : within(goal, there.pen().area());
	}

	/** 只認圍欄裡的落腳處。{@code area} 不可變，可在尋路執行緒讀。 */
	private static Goal within(Goal goal, HerdPlan.Pen area) {
		return new Goal.Within(goal, area::contains);
	}

	/** 收工回報：有門沒關上。 */
	public Kv report() {
		return Kv.of().putIf(leftOpen, "gate_open", true);
	}
}
