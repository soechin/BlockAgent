package blockagent.core.nav;

import java.util.HashSet;
import java.util.Set;

/**
 * 同一趟導航的分段(部分路徑)進度追蹤：記下走過的區塊、分段終點與最短目標距離，
 * 當部分路徑在沒有新地形、沒有新進展的情況下重複走向已訪過的分段終點或來回折返時，立即判定停止。
 * 走到一半重算(前方出現危險、一步逾時)又選回這一段還沒走到的終點，是接著往同一個地方走，不算繞圈({@link #stillHeadingTo})。
 */
public final class SegmentTracker {
	private static final long NONE = Long.MIN_VALUE;
	private final Set<Long> visitedEndpoints = new HashSet<>();
	private final Set<Long> seenChunks = new HashSet<>();
	private double bestDistance = Double.POSITIVE_INFINITY;
	/** 正在走、還沒走到的那一段的終點；沒有在走分段時是 {@link #NONE}。 */
	private long pendingEndpoint = NONE;

	public void reset() {
		visitedEndpoints.clear();
		seenChunks.clear();
		bestDistance = Double.POSITIVE_INFINITY;
		pendingEndpoint = NONE;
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
	 * 檢查這個新的分段終點是否允許繼續走；允許時它就是正在走的那一段的終點。
	 * 若沒有新地形、目標距離也沒有比歷史最佳更近，且這個終點(或該區塊內的折返點)已經選過，回傳 {@code false}。
	 */
	public boolean acceptSegment(int endX, int endY, int endZ, double goalDistance, boolean newTerrainSeen) {
		long endKey = Goal.key(endX, endY, endZ);
		boolean improved = goalDistance + 0.5 < bestDistance;
		if (improved) bestDistance = goalDistance;
		boolean freshEndpoint = visitedEndpoints.add(endKey);
		boolean accepted = freshEndpoint || newTerrainSeen || improved;
		if (accepted) pendingEndpoint = endKey;
		return accepted;
	}

	/** 這個終點是正在走、還沒走到的那一段的終點：走到一半重算又選回它，是接著往同一個地方走。 */
	public boolean stillHeadingTo(int endX, int endY, int endZ) {
		return pendingEndpoint == Goal.key(endX, endY, endZ);
	}

	/** 這一段走完了，或改走完整的路線：之後再選回它的終點就照 {@link #acceptSegment} 判斷。 */
	public void leaveSegment() {
		pendingEndpoint = NONE;
	}

	public int visitedEndpointCount() {
		return visitedEndpoints.size();
	}

	public int seenChunkCount() {
		return seenChunks.size();
	}
}
