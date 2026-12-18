package blockagent.core.nav;

import java.util.HashSet;
import java.util.Set;

/**
 * 同一趟導航的分段(部分路徑)進度追蹤：記下走過的區塊、分段終點與最短目標距離，
 * 當部分路徑在沒有新地形、沒有新進展的情況下重複走向已訪過的分段終點或來回折返時，立即判定停止。
 */
public final class SegmentTracker {
	private final Set<Long> visitedEndpoints = new HashSet<>();
	private final Set<Long> seenChunks = new HashSet<>();
	private double bestDistance = Double.POSITIVE_INFINITY;
	/** 連續幾段的終點都沒有比歷史最佳更靠近目標。 */
	private int stalled;

	public void reset() {
		visitedEndpoints.clear();
		seenChunks.clear();
		bestDistance = Double.POSITIVE_INFINITY;
		stalled = 0;
	}

	/** 記錄目前已知(已載入)的區塊鍵；回傳是否出現新地形。 */
	public boolean recordChunks(Iterable<Long> chunkKeys) {
		boolean anyNew = false;
		for (long ck : chunkKeys) {
			if (seenChunks.add(ck)) anyNew = true;
		}
		return anyNew;
	}

	public boolean recordChunk(int chunkX, int chunkZ) {
		long ck = (((long) chunkX) << 32) | (chunkZ & 0xFFFFFFFFL);
		return seenChunks.add(ck);
	}

	/**
	 * 檢查這個新的分段終點是否允許繼續走。
	 * 若沒有新地形、目標距離也沒有比歷史最佳更近，且這個終點(或該區塊內的折返點)已經走過，回傳 {@code false}。
	 */
	public boolean acceptSegment(int endX, int endY, int endZ, double goalDistance, boolean newTerrainSeen) {
		long endKey = Goal.key(endX, endY, endZ);
		boolean improved = goalDistance + 0.5 < bestDistance;
		if (improved) bestDistance = goalDistance;
		stalled = improved ? 0 : stalled + 1;
		boolean freshEndpoint = visitedEndpoints.add(endKey);
		return freshEndpoint || newTerrainSeen || improved;
	}

	/** 連續幾段的終點都沒有比之前更靠近目標(最近一次 {@link #acceptSegment} 算進去)。 */
	public int stalledSegments() {
		return stalled;
	}

	public int visitedEndpointCount() {
		return visitedEndpoints.size();
	}

	public int seenChunkCount() {
		return seenChunks.size();
	}
}
