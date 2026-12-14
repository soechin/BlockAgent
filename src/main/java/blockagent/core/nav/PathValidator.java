package blockagent.core.nav;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 採用前重查：沿選定的路徑依序套上前面各步預期的挖放(疊加層)，重查每一步的前提、規則、支撐與剩餘材料。
 * 任何一步不通過即回傳失敗索引，由上層換新視窗重算。執行階段不呼叫此疊加層，直接讀實際世界。
 */
public final class PathValidator {
	private PathValidator() {
	}

	/**
	 * 驗證整條路徑。
	 *
	 * @return 全部通過回傳 {@code -1}；否則回傳第一個不合法的步驟索引(0 起算)
	 */
	public static int firstInvalidStep(NavGrid baseGrid, List<PathStep> steps,
									   PathRules rules, SearchConfig config, int availableScaffold) {
		if (steps == null || steps.isEmpty()) return -1;
		OverlayGrid overlay = new OverlayGrid(baseGrid);
		int remaining = availableScaffold;
		for (int i = 0; i < steps.size(); i++) {
			PathStep step = steps.get(i);
			if (i > 0) {
				PathStep prev = steps.get(i - 1);
				if (prev.toX() != step.fromX() || prev.toY() != step.fromY() || prev.toZ() != step.fromZ()) {
					return i;
				}
			}
			if (!ActionRules.validateStep(overlay, rules, config, step, remaining)) {
				return i;
			}
			remaining -= step.scaffoldUsed();
			if (remaining < 0) return i;
			for (PathStep.BlockChange ch : step.changes()) {
				overlay.apply(ch);
			}
		}
		return -1;
	}

	/** 便利方法：整條路徑是否全部通過採用前重查。 */
	public static boolean isValid(NavGrid baseGrid, List<PathStep> steps,
								  PathRules rules, SearchConfig config, int availableScaffold) {
		return firstInvalidStep(baseGrid, steps, rules, config, availableScaffold) < 0;
	}

	/** 帶預期變更疊加層的唯讀網格檢視(不改動底層世界)。 */
	private static final class OverlayGrid implements NavGrid {
		private final NavGrid base;
		private final Map<Long, Cell> overrides = new HashMap<>();

		OverlayGrid(NavGrid base) {
			this.base = base;
		}

		void apply(PathStep.BlockChange change) {
			long key = Goal.key(change.x(), change.y(), change.z());
			Cell orig = cell(change.x(), change.y(), change.z());
			if (change.kind() == PathStep.BlockChange.ChangeKind.BREAK) {
				overrides.put(key, Cell.AIR.withOpenSky(orig.openSky()));
			} else {
				overrides.put(key, Cell.scaffold(orig.openSky()));
			}
		}

		@Override
		public Cell cell(int x, int y, int z) {
			Cell ov = overrides.get(Goal.key(x, y, z));
			return ov != null ? ov : base.cell(x, y, z);
		}

		@Override
		public boolean canBreak(int x, int y, int z) {
			long key = Goal.key(x, y, z);
			if (overrides.containsKey(key)) return overrides.get(key).breakable();
			return base.canBreak(x, y, z);
		}

		@Override
		public boolean canPlace(int x, int y, int z) {
			return base.canPlace(x, y, z);
		}

		@Override
		public double dangerMultiplier(int x, int y, int z) {
			return base.dangerMultiplier(x, y, z);
		}

		@Override
		public boolean breathBlocked(int ax, int ay, int az, int bx, int by, int bz) {
			return base.breathBlocked(ax, ay, az, bx, by, bz);
		}

		@Override
		public double transientPenalty(int x, int y, int z) {
			return base.transientPenalty(x, y, z);
		}

		@Override
		public boolean hasIronDoorSwitch(int fromX, int fromY, int fromZ, int doorX, int doorY, int doorZ) {
			return base.hasIronDoorSwitch(fromX, fromY, fromZ, doorX, doorY, doorZ);
		}

		@Override
		public boolean hasPressurePlate(int x, int y, int z) {
			return base.hasPressurePlate(x, y, z);
		}
	}
}
