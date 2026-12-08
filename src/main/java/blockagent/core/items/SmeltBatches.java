package blockagent.core.items;


import blockagent.core.OwnershipLedger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 放進熔爐、還沒收回的熔煉批次(docs/SPEC.md §4 熔煉)：以(維度, 位置)為鍵，記住放了什麼、幾件與預估燒完的遊戲時間，
 * 供 {@code smelt(action=list|take)} 不帶座標時回頭查看與收取。只存在記憶體，換世界清空。
 * 只在客戶端執行緒讀寫(工具呼叫經 {@code ClientThread.call})。位置打包方式同 {@link OwnershipLedger#pack}。
 */
public final class SmeltBatches {
	/** 一座熔爐裡的批次；{@code readyAt} 是預估全部燒完的遊戲時間(tick)。 */
	public record Batch(String dim, long pos, String furnace, String input, String result, int count, int cookTicks, long readyAt) {
		public long readyInTicks(long now) {
			return Math.max(0, readyAt - now);
		}
	}

	private final Map<String, Map<Long, Batch>> batches = new LinkedHashMap<>();

	/**
	 * 熔爐還有 {@code queued} 件原料(含正在燒的那件)、目前那件已燒 {@code progress}(0–1)時，預估全部燒完的遊戲時間。
	 */
	public static long readyAt(long now, int queued, int cookTicks, float progress) {
		if (queued <= 0) return now;
		float p = Math.max(0f, Math.min(1f, progress));
		return now + (long) queued * cookTicks - Math.round(p * cookTicks);
	}

	/** tick 換成無條件進位的秒數(回報用)。 */
	public static long seconds(long ticks) {
		return (Math.max(0, ticks) + 19) / 20;
	}

	public void put(Batch b) {
		batches.computeIfAbsent(b.dim(), d -> new LinkedHashMap<>()).put(b.pos(), b);
	}

	public Batch get(String dim, long pos) {
		Map<Long, Batch> m = batches.get(dim);
		return m == null ? null : m.get(pos);
	}

	public void remove(String dim, long pos) {
		Map<Long, Batch> m = batches.get(dim);
		if (m == null) return;
		m.remove(pos);
		if (m.isEmpty()) batches.remove(dim);
	}

	/** 這個維度的批次，依登記先後。 */
	public List<Batch> in(String dim) {
		Map<Long, Batch> m = batches.get(dim);
		return m == null ? List.of() : List.copyOf(m.values());
	}

	/** 其他維度還有幾批。 */
	public int countOutside(String dim) {
		int n = 0;
		for (var e : batches.entrySet()) {
			if (!e.getKey().equals(dim)) n += e.getValue().size();
		}
		return n;
	}

	public void clear() {
		batches.clear();
	}
}
