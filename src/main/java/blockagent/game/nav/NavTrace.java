package blockagent.game.nav;

import blockagent.core.nav.Goal;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.NavGrid;
import blockagent.core.nav.PathRules;
import blockagent.core.nav.SearchConfig;
import blockagent.core.nav.SearchDump;
import blockagent.core.nav.SearchResult;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 導航執行期的環狀緩衝逐 tick 紀錄與失敗傾印器：
 * 平常只寫進固定大小記憶體緩衝(零檔案 I/O)，搜尋或執行失敗時才連同搜尋傾印({@link SearchDump})
 * 以同一趟 {@code tripId} 串接輸出，供 {@code core/nav} 離線重播與診斷。
 */
public final class NavTrace {
	private static final int RING_CAPACITY = 160;
	private static final int RECENT_DUMP_LIMIT = 4;
	private static final int DUMP_HALF_EXTENT = 24;
	private static final int DUMP_Y_MARGIN = 12;
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/** 單一 tick 的執行紀錄。 */
	public record TickEntry(
		long tick,
		long tripId,
		int stepIndex,
		String moveKind,
		double x,
		double y,
		double z,
		double vx,
		double vy,
		double vz,
		boolean onGround,
		boolean horizontalCollision,
		String action,
		String note
	) {
	}

	/** 最近一次失敗傾印的記憶體快照(供測試直接重播或傾印到磁碟)。 */
	public record FailureDump(long tripId, String reason, String searchJson, List<TickEntry> trace) {
	}

	private final TickEntry[] ring = new TickEntry[RING_CAPACITY];
	private int ringHead;
	private int ringSize;
	private final Deque<FailureDump> recentDumps = new ArrayDeque<>();
	private Path dumpDir;

	public NavTrace(Path dumpDir) {
		this.dumpDir = dumpDir;
	}

	public void setDumpDir(Path dir) {
		this.dumpDir = dir;
	}

	/** 記錄這一 tick 的位置、速度、碰撞與動作狀態(僅記憶體環狀緩衝)。 */
	public void recordTick(long tick, long tripId, int stepIndex, MoveKind kind,
						   double x, double y, double z, double vx, double vy, double vz,
						   boolean onGround, boolean horizontalCollision, String action, String note) {
		ring[ringHead] = new TickEntry(tick, tripId, stepIndex, kind == null ? "-" : kind.name(),
			round3(x), round3(y), round3(z), round3(vx), round3(vy), round3(vz),
			onGround, horizontalCollision, action, note);
		ringHead = (ringHead + 1) % RING_CAPACITY;
		if (ringSize < RING_CAPACITY) ringSize++;
	}

	/** 取出指定 {@code tripId} 在環狀緩衝裡的逐 tick 軌跡(依時間順序)。 */
	public List<TickEntry> traceForTrip(long tripId) {
		List<TickEntry> out = new ArrayList<>(ringSize);
		int start = (ringHead - ringSize + RING_CAPACITY) % RING_CAPACITY;
		for (int i = 0; i < ringSize; i++) {
			TickEntry e = ring[(start + i) % RING_CAPACITY];
			if (e != null && e.tripId() == tripId) out.add(e);
		}
		return out;
	}

	/** 失敗時把搜尋視窗與逐 tick 軌跡傾印成檔案並保留最近幾筆於記憶體。 */
	public FailureDump captureFailure(long tripId, String reason, NavGrid grid,
									  int startX, int startY, int startZ, Goal goal,
									  PathRules rules, int availableScaffold, SearchConfig config,
									  long goalVersion, SearchResult result) {
		String searchJson = null;
		if (grid != null && goal != null && rules != null && config != null && result != null) {
			int minX = startX - DUMP_HALF_EXTENT;
			int maxX = startX + DUMP_HALF_EXTENT;
			int minY = startY - DUMP_Y_MARGIN;
			int maxY = startY + DUMP_Y_MARGIN;
			int minZ = startZ - DUMP_HALF_EXTENT;
			int maxZ = startZ + DUMP_HALF_EXTENT;
			searchJson = SearchDump.dumpBox(grid, minX, minY, minZ, maxX, maxY, maxZ,
				startX, startY, startZ, goal, rules, availableScaffold,
				config.withGoalVersion(goalVersion), result);
		}
		List<TickEntry> trace = traceForTrip(tripId);
		FailureDump dump = new FailureDump(tripId, reason, searchJson, trace);
		recentDumps.addLast(dump);
		while (recentDumps.size() > RECENT_DUMP_LIMIT) recentDumps.removeFirst();

		if (dumpDir != null) {
			writeToDisk(dump);
		}
		return dump;
	}

	public List<FailureDump> recentDumps() {
		return List.copyOf(recentDumps);
	}

	public void clear() {
		ringHead = 0;
		ringSize = 0;
		recentDumps.clear();
	}

	private void writeToDisk(FailureDump dump) {
		try {
			Files.createDirectories(dumpDir);
			String base = "trip-" + dump.tripId() + "-" + sanitize(dump.reason());
			if (dump.searchJson() != null) {
				Files.writeString(dumpDir.resolve(base + ".search.json"), dump.searchJson(), StandardCharsets.UTF_8);
			}
			Map<String, Object> traceRoot = new LinkedHashMap<>();
			traceRoot.put("tripId", dump.tripId());
			traceRoot.put("reason", dump.reason());
			traceRoot.put("ticks", dump.trace());
			Files.writeString(dumpDir.resolve(base + ".trace.json"), GSON.toJson(traceRoot), StandardCharsets.UTF_8);
		} catch (IOException ignored) {
			// 傾印失敗不得干擾遊戲運作
		}
	}

	private static String sanitize(String s) {
		return s == null ? "unknown" : s.replaceAll("[^a-zA-Z0-9_-]", "_");
	}

	private static double round3(double v) {
		return Math.round(v * 1000.0) / 1000.0;
	}
}
