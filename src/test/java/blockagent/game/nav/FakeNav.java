package blockagent.game.nav;

import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import net.minecraft.core.BlockPos;

import java.util.List;

/** 測試用的導航：只記被叫去哪、被停了幾次；走到沒有由測試自己改 {@link #busy} 與 {@link #outcome}。 */
public final class FakeNav implements Nav {
	public int started;
	public int stopped;
	public Goal goal;
	/** 最近一次 {@link #go} 的目標版本：測試自己寫的 {@link #outcome} 要帶這個版本，持有者才認得是自己這一趟。 */
	public long version;
	public boolean busy;
	public NavOutcome outcome;
	/** 當下那一步不能安全中斷：{@link #stop} 之後還在走。 */
	public boolean midStep;
	public boolean handsFree;
	/** 持有者判定到了時還有收尾要做({@link #arrive} 回 true，之後由測試自己改 {@link #busy})。 */
	public boolean windsDown;

	@Override
	public void prepareGoal(Object holder, long goalVersion, boolean taskOwned) {
		version = goalVersion;
	}

	@Override
	public void go(Goal goal) {
		started++;
		this.goal = goal;
		this.outcome = null;
		busy = true;
	}

	@Override
	public void stop() {
		stopped++;
		if (!midStep) busy = false;
	}

	@Override
	public boolean arrive() {
		return windsDown;
	}

	@Override
	public State state() {
		return new State(busy ? Activity.WALKING : Activity.IDLE, outcome);
	}

	@Override
	public BlockPos routeEnd() {
		return null;
	}

	@Override
	public List<BlockPos> routeAhead(int steps) {
		return List.of();
	}

	@Override
	public boolean handsFree(int steps) {
		return handsFree;
	}

	@Override
	public boolean canReroute() {
		return false;
	}

	@Override
	public boolean cancel() {
		return false;
	}

	@Override
	public BlockPos feet() {
		return BlockPos.ZERO;
	}

	@Override
	public boolean reached(Goal goal) {
		return goal.reached(0, 0, 0);
	}

	@Override
	public void sync() {
	}

	@Override
	public void freeLook(boolean userLooking) {
	}
}
