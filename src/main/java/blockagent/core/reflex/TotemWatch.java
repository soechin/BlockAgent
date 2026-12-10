package blockagent.core.reflex;

/** 副手空了且伺服器確認圖騰發動時才補；主動卸裝不算發動。 */
public final class TotemWatch {
	/** 發動事件與背包更新可由不同封包跨 tick 抵達，允許相差兩個 client tick。 */
	private static final int SYNC_TICKS = 2;
	private static final long NONE = Long.MIN_VALUE;

	/** {@code justUsed}：剛確認圖騰用掉；{@code refill}：要從主背包補進副手。 */
	public record Step(boolean justUsed, boolean refill) {}

	private boolean hadTotem;
	private boolean pending;
	private long lastTick = NONE;
	private long activatedAt = NONE;
	private long emptiedAt = NONE;

	public void activated(long tick) {
		activatedAt = tick;
	}

	public void reset() {
		hadTotem = false;
		pending = false;
		lastTick = NONE;
		activatedAt = NONE;
		emptiedAt = NONE;
	}

	public Step tick(long tick, boolean offhandTotem, boolean offhandEmpty, boolean spareInInventory) {
		boolean contiguous = lastTick != NONE && tick == lastTick + 1;
		lastTick = tick;
		if (!contiguous || !offhandEmpty) emptiedAt = NONE;
		else if (hadTotem) emptiedAt = tick;
		hadTotem = offhandTotem;
		boolean justUsed = recent(activatedAt, tick) && recent(emptiedAt, tick);
		if (justUsed) {
			activatedAt = NONE;
			emptiedAt = NONE;
			pending = true;
		}
		if (!contiguous || !offhandEmpty || !spareInInventory) pending = false;
		return new Step(justUsed, pending);
	}

	private static boolean recent(long observed, long tick) {
		return observed != NONE && tick >= observed && tick - observed <= SYNC_TICKS;
	}
}
