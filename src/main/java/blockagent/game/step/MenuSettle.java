package blockagent.game.step;

import blockagent.core.result.Outcome;
import blockagent.game.act.Confirm;
import blockagent.game.act.MenuOps;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;

/**
 * 點了格子以後，等畫面與伺服器對齊再做下一件事：游標是空的，而且容器的狀態編號連續幾個 tick 沒再變。
 * 放一個材料可能讓伺服器重算結果格並補送內容，緊接著再點會撞上還沒收斂的中途狀態。
 * 期限到了游標上還有東西就主動放回背包；放不回去才算失敗。
 */
public final class MenuSettle implements Step {
	/** 游標為空且連續幾個 tick 沒再收到容器狀態更新，才視為已經對齊。 */
	static final int QUIET_TICKS = 2;

	/** 一次推進的結果。 */
	record Progress(int lastStateId, int quietTicks, boolean settled) {
	}

	private final Outcome stuck;
	private boolean watching;
	private int lastStateId;
	private int quietTicks;
	private int elapsed;

	/** @param stuck 游標上的東西放不回背包時的結果 */
	public MenuSettle(Outcome stuck) {
		this.stuck = stuck;
	}

	/**
	 * 推進一個 tick(純邏輯)：游標上還有東西，或狀態編號剛變(剛收到伺服器的更新)，就把安靜的 tick 數歸零繼續等；
	 * 游標為空且連續 {@link #QUIET_TICKS} 個 tick 沒變才算對齊。
	 */
	static Progress advance(int lastStateId, int currentStateId, boolean carriedEmpty, int quietTicks) {
		if (!carriedEmpty || currentStateId != lastStateId) return new Progress(currentStateId, 0, false);
		int quiet = quietTicks + 1;
		return new Progress(currentStateId, quiet, quiet >= QUIET_TICKS);
	}

	@Override
	public Outcome tick(Minecraft mc) {
		AbstractContainerMenu m = mc.player.containerMenu;
		if (!watching) {
			// 第一個 tick 與點擊同一個 tick：只記下當時的狀態編號，下一個 tick 才開始比
			watching = true;
			lastStateId = m.getStateId();
			quietTicks = 0;
			elapsed = 0;
			return Outcome.PENDING;
		}
		elapsed++;
		Progress p = advance(lastStateId, m.getStateId(), m.getCarried().isEmpty(), quietTicks);
		lastStateId = p.lastStateId();
		quietTicks = p.quietTicks();
		if (!p.settled()) {
			if (elapsed < Confirm.MENU_QUIET.ticks()) return Outcome.PENDING;
			if (!m.getCarried().isEmpty()) MenuOps.returnCarried(mc, m, -1);
		}
		watching = false;
		return m.getCarried().isEmpty() ? Outcome.OK : stuck;
	}

	@Override
	public void release(Minecraft mc) {
		watching = false;
	}
}
