package blockagent.game.nav;

import blockagent.core.nav.Goal;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;

import java.util.List;

/** 測試用的導航：只記被叫去哪、被停了幾次；走到沒有由測試自己改 {@link #busy}。 */
public final class FakeNav implements Nav {
	public int started;
	public int stopped;
	public Goal goal;
	public boolean busy;
	/** 當下那一步不能安全中斷：{@link #stop} 之後還在走。 */
	public boolean midStep;
	public boolean handsFree;
	/** 導航這一下是在墊腳({@link #placing} 回報的)。 */
	public boolean scaffolding;

	@Override
	public void go(Goal goal) {
		started++;
		this.goal = goal;
		busy = true;
	}

	@Override
	public void stop() {
		stopped++;
		if (!midStep) busy = false;
	}

	@Override
	public boolean busy() {
		return busy;
	}

	@Override
	public boolean hasGoal() {
		return busy;
	}

	@Override
	public boolean planning() {
		return busy;
	}

	@Override
	public boolean hasRoute() {
		return busy;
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
	public boolean feetInFloor(Level level, BlockPos floor) {
		return false;
	}

	@Override
	public boolean placing(BlockPos pos) {
		return scaffolding;
	}

	/** Baritone 1.20.0 {@code acceptableThrowawayItems} 的預設值(javap {@code baritone.api.Settings})。 */
	@Override
	public List<Item> scaffoldItems() {
		return List.of(Items.DIRT, Items.COBBLESTONE, Items.NETHERRACK, Items.STONE);
	}

	@Override
	public void sync() {
	}

	@Override
	public PathPolicy policy() {
		return null;
	}

	@Override
	public void freeLook(boolean userLooking) {
	}
}
