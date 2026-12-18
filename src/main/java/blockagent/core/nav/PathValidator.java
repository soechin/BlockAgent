package blockagent.core.nav;

import java.util.List;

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
			overlay.apply(step);
		}
		return -1;
	}

	/** 便利方法：整條路徑是否全部通過採用前重查。 */
	public static boolean isValid(NavGrid baseGrid, List<PathStep> steps,
								  PathRules rules, SearchConfig config, int availableScaffold) {
		return firstInvalidStep(baseGrid, steps, rules, config, availableScaffold) < 0;
	}
}
