package blockagent.game.scan;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/** 開工前看工地：要填的格子裡哪些接不到現有的方塊。 */
public final class BuildSite {
	private BuildSite() {
	}

	/**
	 * 懸空的格子(S4.4c)：跟現有的方塊連不起來，Baritone 找不到可以貼著放的面。
	 * 從「旁邊有實心方塊」的格子開始，沿著要填的格子往外擴散，擴散不到的就是懸空。
	 */
	public static Set<BlockPos> floating(Level level, Set<BlockPos> fill) {
		return floating(level, fill, Set.of());
	}

	/** {@code clearing} 是開工前會挖空的格子，不能拿來當支撐。 */
	public static Set<BlockPos> floating(Level level, Set<BlockPos> fill, Set<BlockPos> clearing) {
		Deque<BlockPos> q = new ArrayDeque<>();
		Set<BlockPos> ok = new HashSet<>();
		for (BlockPos p : fill) {
			for (Direction d : Direction.values()) {
				BlockPos n = p.relative(d);
				if (fill.contains(n) || clearing.contains(n)) continue;
				BlockState st = level.getBlockState(n);
				if (!st.isAir() && !st.canBeReplaced()) {
					ok.add(p);
					q.add(p);
					break;
				}
			}
		}
		while (!q.isEmpty()) {
			BlockPos p = q.poll();
			for (Direction d : Direction.values()) {
				BlockPos n = p.relative(d);
				if (fill.contains(n) && ok.add(n)) q.add(n);
			}
		}
		Set<BlockPos> out = new LinkedHashSet<>(fill);
		out.removeAll(ok);
		return out;
	}
}
