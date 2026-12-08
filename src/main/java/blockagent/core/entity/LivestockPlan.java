package blockagent.core.entity;

import java.util.List;
import java.util.Set;

/**
 * livestock 圍欄作業的純邏輯：宰殺留種配額、繁殖支援種類、可繁殖對數與原版發情常數。
 */
public final class LivestockPlan {
	/** 預設至少留幾隻成年的：原版繁殖要兩隻成年的同時吃食物。 */
	public static final int DEFAULT_KEEP = 2;
	/** 原版動物發情持續時間(30 秒；javap 26.3 {@code Animal.setInLove} 設 {@code inLove = 600})。 */
	public static final int LOVE_DURATION_TICKS = 600;
	/**
	 * 餵完一對的第 1 隻後，最遲多久內要餵完第 2 隻才能湊對(25 秒)：
	 * 發情 600 tick 減 100 tick(5 秒)，留給兩隻動物走近完成配對(原版機制 + 幾何餘裕)。
	 */
	public static final int LOVE_MATE_WINDOW_TICKS = LOVE_DURATION_TICKS - 100;
	/** 原版發情動物尋找配偶的方形半徑(格；javap 26.3 {@code BreedGoal.getFreePartner} 用 {@code getBoundingBox().inflate(8.0)})。 */
	public static final double PARTNER_RANGE = 8.0;
	/**
	 * {@code livestock(action=breed)} 支援的種類(不含命名空間)：餵食即進入發情並直接生出幼體的常見畜牧動物。
	 * 排除需馴服的馬/羊駝(已馴服馬受守門員保護)、寵物、需竹子的熊貓與產卵的海龜。
	 */
	public static final List<String> BREEDABLE_TYPES = List.of("cow", "mooshroom", "sheep", "pig", "chicken", "rabbit", "goat");
	private static final Set<String> BREEDABLE_SET = Set.copyOf(BREEDABLE_TYPES);

	private LivestockPlan() {
	}

	/** 這種動物(不含命名空間)能不能用 {@code livestock(action=breed)} 直接餵食繁殖。 */
	public static boolean canBreedType(String shortType) {
		return shortType != null && BREEDABLE_SET.contains(shortType);
	}

	/** 還能殺幾隻：要殺的剩下 {@code wanted} 隻、欄裡現在有 {@code adults} 隻成年的時候。 */
	public static int cullQuota(int adults, int keep, int wanted) {
		return Math.max(0, Math.min(wanted, adults - keep));
	}

	/**
	 * 還能繁殖幾對：欄裡有 {@code adults} 隻未配對成年動物、身上有 {@code foodCount} 個繁殖食物。
	 * {@code requested} 為 null 時取上限；創造模式不消耗食物，只要至少有 1 個食物即可。
	 */
	public static int breedPairsQuota(int adults, int foodCount, Integer requested, boolean creative) {
		int byAdults = Math.max(0, adults) / 2;
		int byFood = creative ? (foodCount > 0 ? byAdults : 0) : Math.max(0, foodCount) / 2;
		int cap = Math.min(byAdults, byFood);
		if (requested == null) return cap;
		return Math.max(0, Math.min(requested, cap));
	}
}
