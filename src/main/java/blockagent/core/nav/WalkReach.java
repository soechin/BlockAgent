package blockagent.core.nav;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 從一格出發、不挖不放走得到多大一塊地方。 */
public final class WalkReach {
	private WalkReach() {
	}

	/**
	 * 從 (x, y, z) 不挖不放走得到的落腳格是不是不到 {@code limit} 格就走完了(人被關在一小塊地方裡)。
	 * 碰到未載入的格子時回 false：外面是什麼不知道，不能當成被關住。
	 */
	public static boolean enclosed(NavGrid grid, PathRules rules, SearchConfig config, int x, int y, int z, int limit) {
		PathRules walking = rules.walkOnly();
		ActionRules.Rejections rej = new ActionRules.Rejections();
		Set<Long> seen = new HashSet<>();
		ArrayDeque<int[]> open = new ArrayDeque<>();
		List<PathStep> steps = new ArrayList<>();
		seen.add(Goal.key(x, y, z));
		open.add(new int[]{x, y, z});
		while (!open.isEmpty()) {
			int[] at = open.poll();
			steps.clear();
			ActionRules.expand(grid, walking, config, at[0], at[1], at[2], 0, 0, false, true,
				config.enabledDrivers(), rej, steps);
			if (rej.unloaded > 0) return false;
			for (PathStep s : steps) {
				if (!s.changes().isEmpty() || !seen.add(Goal.key(s.toX(), s.toY(), s.toZ()))) continue;
				if (seen.size() >= limit) return false;
				open.add(new int[]{s.toX(), s.toY(), s.toZ()});
			}
		}
		return true;
	}
}
