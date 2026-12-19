package blockagent.game.nav;

import blockagent.core.items.PickupReach;
import blockagent.core.nav.Goal;
import blockagent.game.scan.HazardScan;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;

/** 用遊戲裡的座標建立與查詢 {@link Goal}。 */
public final class Goals {
	private Goals() {
	}

	/** 站上這一格。 */
	public static Goal at(BlockPos feet) {
		return new Goal.Block(feet.getX(), feet.getY(), feet.getZ());
	}

	public static Goal at(int x, int y, int z) {
		return new Goal.Block(x, y, z);
	}

	/** 離這一格的直線距離在 {@code range} 格內。 */
	public static Goal near(BlockPos pos, int range) {
		return new Goal.Near(pos.getX(), pos.getY(), pos.getZ(), range);
	}

	/** 站到這個方塊旁邊。 */
	public static Goal beside(BlockPos block) {
		return new Goal.Beside(block.getX(), block.getY(), block.getZ());
	}

	/** 離開 {@code from} 的每一點至少 {@code distance} 格(水平)。 */
	public static Goal away(double distance, BlockPos... from) {
		return away(distance, Arrays.asList(from));
	}

	public static Goal away(double distance, Collection<BlockPos> from) {
		List<Goal.Spot> spots = new ArrayList<>(from.size());
		for (BlockPos p : from) spots.add(new Goal.Spot(p.getX(), p.getZ()));
		return new Goal.Away(spots, distance);
	}

	/** 其中任一個到了就算到；只有一個時就是它自己。 */
	public static Goal anyOf(List<Goal> goals) {
		return goals.size() == 1 ? goals.getFirst() : new Goal.AnyOf(goals);
	}

	public static Goal anyOf(Goal... goals) {
		return anyOf(Arrays.asList(goals));
	}

	/** 站上其中任一格。 */
	public static Goal atAnyOf(Collection<BlockPos> feet) {
		List<Goal> goals = new ArrayList<>(feet.size());
		for (BlockPos p : feet) goals.add(at(p));
		return anyOf(goals);
	}

	public static boolean reached(Goal goal, BlockPos feet) {
		return goal.reached(feet.getX(), feet.getY(), feet.getZ());
	}

	public static double distance(Goal goal, BlockPos feet) {
		return goal.distance(feet.getX(), feet.getY(), feet.getZ());
	}

	/**
	 * 撿掉落物的目標：附近站得住、站在格內任何位置都撿得到它的任一格({@link PickupReach#reaches})，讓導航挑走得到又最近的那格；
	 * 沒有這種格子(掉落物貼在柵欄外側、落在柱頂)時退而用站在格子中央附近撿得到的格子({@link PickupReach#reachesNearMiddle})；
	 * 再沒有才站上掉落物那一格。
	 */
	public static Goal pickup(Level level, ItemEntity item) {
		return pickup(level, item, _ -> true);
	}

	/** 同上，只站 {@code allowed} 的格子(例如只在圍欄裡)；一格都沒有、掉落物那格也不准站時回 null。 */
	public static Goal pickup(Level level, ItemEntity item, Predicate<BlockPos> allowed) {
		BlockPos at = item.blockPosition();
		List<Goal> sure = new ArrayList<>(), loose = new ArrayList<>();
		// 水平只有相鄰格撿得到(見 PickupReach)；上下：身高 1.8 加放大 0.5，腳最多比掉落物那格低 2 格、高 1 格
		for (BlockPos q : BlockPos.betweenClosed(at.offset(-1, -2, -1), at.offset(1, 1, 1))) {
			var cell = new PickupReach.Cell(q.getX(), q.getY(), q.getZ());
			if (!allowed.test(q) || !PickupReach.reachesNearMiddle(cell, item.getX(), item.getY(), item.getZ())
				|| (!HazardScan.standable(level, q) && !HazardScan.waterSurface(level, q))) continue;
			loose.add(at(q));
			if (PickupReach.reaches(cell, item.getX(), item.getY(), item.getZ())) sure.add(at(q));
		}
		List<Goal> goals = sure.isEmpty() ? loose : sure;
		if (goals.isEmpty()) return allowed.test(at) ? near(at, 0) : null;
		return new Goal.AnyOf(goals);
	}
}
