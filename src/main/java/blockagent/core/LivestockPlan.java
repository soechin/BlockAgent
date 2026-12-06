package blockagent.core;

/** livestock 在圍欄裡宰殺時這次還能殺幾隻：只殺成年的，至少留 {@code keep} 隻成年的繼續繁殖。 */
public final class LivestockPlan {
	/** 預設至少留幾隻成年的：原版繁殖要兩隻成年的同時吃食物。 */
	public static final int DEFAULT_KEEP = 2;

	private LivestockPlan() {
	}

	/** 還能殺幾隻：要殺的剩下 {@code wanted} 隻、欄裡現在有 {@code adults} 隻成年的時候。 */
	public static int cullQuota(int adults, int keep, int wanted) {
		return Math.max(0, Math.min(wanted, adults - keep));
	}
}
