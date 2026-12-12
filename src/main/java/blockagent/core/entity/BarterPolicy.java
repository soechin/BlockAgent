package blockagent.core.entity;

import java.util.List;

/** 跟豬布林以物易物的純邏輯：挑哪隻豬布林、下一個金錠給不給、什麼時候該停、整件事最多等多久。 */
public final class BarterPolicy {
	private BarterPolicy() {
	}

	/** 豬布林拿到金錠後看多久才丟回禮(javap 26.3 {@code PiglinAi.ADMIRE_DURATION})。 */
	public static final int ADMIRE_TICKS = 119;
	/**
	 * 估整件事的逾時時每個金錠算多久(15 秒)。各步驟自己的期限加起來比這個長：給出去等確認 20 tick、看金錠
	 * {@link #ADMIRE_TICKS} 加 40 tick、撿回禮 160 tick、走近 40 tick，共 379 tick。設計取捨：照一般情況(看完金錠約 120 tick 加撿回禮)估，
	 * 不照每一步都拖到期限估；多個金錠都拖到期限時，整件事的逾時會比個別步驟先到({@link #TIMEOUT_SLACK_TICKS} 可吸收約 15 個)。
	 */
	public static final int PER_INGOT_TICKS = 15 * 20;
	/** 整件事的逾時另外加的 1 分鐘：走到第一隻豬布林與反射接手的空檔(同熔煉的 60 秒緩衝)。 */
	public static final int TIMEOUT_SLACK_TICKS = 60 * 20;

	/** 停下的原因；{@link #NONE} 表示繼續給下一個。 */
	public enum Stop {
		NONE(null), DONE(null), GONE("piglin_gone"), ANGRY("piglin_angry"), OUT_OF_GOLD("out_of_gold"),
		INVENTORY_FULL("inventory_full"), REFUSED("refused"), NO_LOOT("no_loot"), LOOT_LEFT_BEHIND("loot_left_behind");

		/** 回報給 AI 的 {@code stopped=} 值；正常做完是 null。 */
		public final String key;

		Stop(String key) {
			this.key = key;
		}
	}

	/**
	 * 給下一個金錠之前檢查(依序：豬布林還在不在、有沒有生氣、給夠了沒、還有沒有金錠、背包放不放得下回禮)。
	 *
	 * @param given     已經給出去的金錠數
	 * @param wanted    要給的金錠數
	 * @param goldLeft  背包裡還有幾個金錠
	 * @param present   目標豬布林還在範圍內
	 * @param angry     目標豬布林在生氣
	 * @param freeSlots 主背包空格數(回禮可能是背包裡沒有的東西，至少要一格)
	 */
	public static Stop beforeGive(int given, int wanted, int goldLeft, boolean present, boolean angry, int freeSlots) {
		if (!present) return Stop.GONE;
		if (angry) return Stop.ANGRY;
		if (given >= wanted) return Stop.DONE;
		if (goldLeft <= 0) return Stop.OUT_OF_GOLD;
		if (freeSlots <= 0) return Stop.INVENTORY_FULL;
		return Stop.NONE;
	}

	/** 附近一隻豬布林在客戶端看得到的狀態。 */
	public record Candidate(boolean adult, boolean angry, boolean busy, double distance) {}

	/** 這隻不能換的原因(只有成年、不生氣的豬布林才會收金錠)；可以換回 null。 */
	public static String reject(Candidate c) {
		if (!c.adult()) return "baby";
		if (c.angry()) return "angry";
		return null;
	}

	/** 自動挑豬布林：能換的裡面先挑手上沒在看別的東西的，再挑最近的；一隻都不能換回 -1。 */
	public static int pick(List<Candidate> cs) {
		int best = -1;
		for (int i = 0; i < cs.size(); i++) {
			Candidate c = cs.get(i);
			if (reject(c) != null) continue;
			if (best < 0) {
				best = i;
				continue;
			}
			Candidate b = cs.get(best);
			if (c.busy() != b.busy() ? !c.busy() : c.distance() < b.distance()) best = i;
		}
		return best;
	}

	/** 整件事的逾時：一般逾時和「每個金錠 {@link #PER_INGOT_TICKS} 加 {@link #TIMEOUT_SLACK_TICKS}」取大的。 */
	public static long timeoutTicks(long baseTicks, int ingots) {
		return Math.max(baseTicks, (long) ingots * PER_INGOT_TICKS + TIMEOUT_SLACK_TICKS);
	}
}
