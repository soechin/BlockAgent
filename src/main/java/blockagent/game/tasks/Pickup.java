package blockagent.game.tasks;

import blockagent.core.items.PickupReach;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.result.Outcome;
import blockagent.game.act.Confirm;
import blockagent.game.nav.Goals;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.Vec3;

import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * 走去撿一個掉落物(撿掉落物的任務共用)：導航走到 {@link Goals#pickup} 挑的格子，再往那格中央走到 {@link PickupReach#NEAR_MARGIN} 內，
 * 然後等伺服器撿起的結果，最多 {@link Confirm#ITEM_PICKED_UP}。
 * 要自己對正中央：沒有站在格內哪裡都撿得到的格子時，{@code Goals.pickup} 挑的格子只在中央附近撿得到，而導航以腳下那一格判斷到了沒，
 * 一開始就在那格裡時不會走，走過去時最後一步收斂到離中央 0.22 格就停(WalkDrivers.TIGHT_ARRIVAL)，都不保證在 0.2 格內。
 */
public final class Pickup {
	/** 對正中央最多走多久：格角到中央約 0.7 格，原版走路約 0.22 格/tick，加起步約 6 tick；取 20 tick 容許被動物推擠。 */
	static final int CENTER_MAX_TICKS = 20;

	private Pickup() {
	}

	/** 走到 {@code goal}(由 {@code Goals.pickup} 挑的)撿 {@code drop}：掉落物不見就是做完；走不到、到了期限內沒撿到回 {@code missed}。 */
	public static Step walk(Task task, Goal goal, ItemEntity drop, Function<Minecraft, Outcome> missed) {
		return walk(task, goal, drop, (m, _) -> missed.apply(m));
	}

	/**
	 * 同 {@link #walk(Task, Goal, ItemEntity, Function)}，{@code missed} 另外拿到導航交代的走不到的原因
	 * ({@link WalkTo#failure})；到了期限內沒撿到、或導航停下沒交代原因時是 null。
	 */
	public static Step walk(Task task, Goal goal, ItemEntity drop, BiFunction<Minecraft, NavOutcome, Outcome> missed) {
		// 只有停在撿的格子裡才對正、等撿起；走不到時 missed 可能回 OK(呼叫端接著撿別的)，不能接著在別的格子裡對正
		boolean[] there = {false};
		WalkTo[] leg = {null};
		leg[0] = WalkTo.toward(task, goal, drop.blockPosition(), _ -> !drop.isAlive(), m -> {
			if (!Goals.reached(goal, m.player.blockPosition())) return missed.apply(m, leg[0].failure());
			there[0] = true;
			return Outcome.OK;
		});
		return Steps.seq(leg[0], Steps.defer(() -> there[0] ? settle(task, drop, m -> missed.apply(m, null)) : null));
	}

	/** 已經站在撿的格子裡：對正中央再等伺服器撿起。掉落物不見就是做完，期限內沒撿到回 {@code missed}。 */
	public static Step settle(Task task, ItemEntity drop, Function<Minecraft, Outcome> missed) {
		Step center = Steps.within(CENTER_MAX_TICKS, Steps.until(m -> centered(m.player), m -> {
			center(task, m);
			return Outcome.PENDING;
		}), _ -> Outcome.OK);
		Step taken = Steps.within(Confirm.ITEM_PICKED_UP.ticks(), Wait.until(_ -> false), missed);
		return Steps.until(_ -> !drop.isAlive(), Steps.seq(center, taken));
	}

	/** 這一 tick 往腳下那格的中央走(停下導航，不轉視角)；已經在 {@link PickupReach#NEAR_MARGIN} 內就不動，回 false。 */
	public static boolean center(Task task, Minecraft mc) {
		LocalPlayer p = mc.player;
		if (centered(p)) return false;
		BlockPos b = p.blockPosition();
		task.walk().halt();
		task.kit.body.walk(p, new Vec3(b.getX() + 0.5 - p.getX(), 0, b.getZ() + 0.5 - p.getZ()).normalize());
		return true;
	}

	private static boolean centered(LocalPlayer p) {
		BlockPos b = p.blockPosition();
		return Math.abs(p.getX() - b.getX() - 0.5) <= PickupReach.NEAR_MARGIN && Math.abs(p.getZ() - b.getZ() - 0.5) <= PickupReach.NEAR_MARGIN;
	}
}
