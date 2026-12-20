package blockagent.game.nav;

import blockagent.core.nav.Goal;
import blockagent.core.nav.MoveKind;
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
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * 導航執行期的環狀緩衝逐 tick 紀錄與失敗傾印器：
 * 平常只寫進固定大小記憶體緩衝(零檔案 I/O)，搜尋或執行失敗時才連同搜尋傾印({@link SearchDump})
 * 以同一趟 {@code tripId} 串接輸出，供 {@code core/nav} 離線重播與診斷。
 * 主執行緒只複製參考(搜尋讀過的格子、這一趟的逐 tick 紀錄)，轉成 JSON、寫檔與清舊檔都在寫檔執行緒做。
 */
public final class NavTrace {
	/** 環狀緩衝保留的 tick 數(設計取捨：8 秒，涵蓋失敗前最後幾步的走位；每筆約百位元組)。 */
	private static final int RING_CAPACITY = 160;
	/** 磁碟上保留的傾印次數(設計取捨：每次兩個檔，搜尋傾印一份通常幾 MB；留最近 16 次，其餘寫檔時刪掉)。 */
	private static final int DISK_DUMP_LIMIT = 16;
	private static final String SEARCH_SUFFIX = ".search.json";
	private static final String TRACE_SUFFIX = ".trace.json";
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
		/** 這一 tick 的移動照哪些移動鍵算(上一個 tick 結尾按著的)。 */
		String keys,
		String action,
		String note
	) {
	}

	/** 一次搜尋的輸入：讀過的格子(之後才轉成傾印)加上起訖、規則、材料、設定與結果。 */
	public record SearchInput(Supplier<SearchDump.RecordedGrid> cells, int startX, int startY, int startZ, Goal goal,
							  PathRules rules, int availableScaffold, SearchConfig config, SearchResult result) {
	}

	private final TickEntry[] ring = new TickEntry[RING_CAPACITY];
	private int ringHead;
	private int ringSize;
	private final Path dumpDir;
	private final Executor writer;
	/** 這次啟動的時間，放在檔名開頭：不同次啟動的行程編號都從 1 起算，不加會互相蓋掉。 */
	private final String launchStamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT));
	private int dumpSeq;
	/** 上一份傾印是哪一種失敗；呼叫端原地重試而一再出現同一種失敗時只寫第一份。 */
	private String lastSignature;
	private int skippedRepeats;

	/** {@code dumpDir} 是 null 時不寫檔。 */
	public NavTrace(Path dumpDir) {
		this(dumpDir, Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "blockagent-nav-dump");
			t.setDaemon(true);
			return t;
		}));
	}

	/** 指定寫檔工作交給誰跑(測試用同步執行)。 */
	NavTrace(Path dumpDir, Executor writer) {
		this.dumpDir = dumpDir;
		this.writer = writer;
	}

	/** 記錄這一 tick 的位置、速度、碰撞、按著的移動鍵與動作狀態(僅記憶體環狀緩衝)。 */
	public void recordTick(long tick, long tripId, int stepIndex, MoveKind kind,
						   double x, double y, double z, double vx, double vy, double vz,
						   boolean onGround, boolean horizontalCollision, String keys, String action, String note) {
		ring[ringHead] = new TickEntry(tick, tripId, stepIndex, kind == null ? "-" : kind.name(),
			round3(x), round3(y), round3(z), round3(vx), round3(vy), round3(vz),
			onGround, horizontalCollision, keys, action, note);
		ringHead = (ringHead + 1) % RING_CAPACITY;
		if (ringSize < RING_CAPACITY) ringSize++;
	}

	/** 取出指定 {@code tripId} 在環狀緩衝裡的逐 tick 軌跡(依時間順序)。 */
	private List<TickEntry> traceForTrip(long tripId) {
		List<TickEntry> out = new ArrayList<>(ringSize);
		int start = (ringHead - ringSize + RING_CAPACITY) % RING_CAPACITY;
		for (int i = 0; i < ringSize; i++) {
			TickEntry e = ring[(start + i) % RING_CAPACITY];
			if (e != null && e.tripId() == tripId) out.add(e);
		}
		return out;
	}

	/**
	 * 失敗時把這一趟的逐 tick 軌跡與搜尋的輸入({@code search}，沒有可重播的搜尋時是 null)交給寫檔執行緒傾印。
	 * {@code signature} 說明這是哪一種失敗(原因、從哪裡、搜了多少)；和上一份相同時略過，只記次數，寫在下一份裡。
	 */
	public void captureFailure(long tripId, String reason, String signature, SearchInput search) {
		if (dumpDir == null) return;
		if (signature.equals(lastSignature)) {
			skippedRepeats++;
			return;
		}
		lastSignature = signature;
		int suppressed = skippedRepeats;
		skippedRepeats = 0;
		List<TickEntry> trace = traceForTrip(tripId);
		String base = String.format(Locale.ROOT, "%s-%04d-trip-%d-%s", launchStamp, ++dumpSeq, tripId, sanitize(reason));
		writer.execute(() -> writeToDisk(base, tripId, reason, suppressed, trace, search));
	}

	private void writeToDisk(String base, long tripId, String reason, int suppressed,
							 List<TickEntry> trace, SearchInput search) {
		try {
			Files.createDirectories(dumpDir);
			if (search != null) {
				SearchDump.Snapshot snapshot = new SearchDump.Snapshot(search.config().goalVersion(),
					search.startX(), search.startY(), search.startZ(), search.goal(), search.rules(),
					search.availableScaffold(), search.config(), search.cells().get(),
					search.result().status().name(), search.result().stats().expandedNodes());
				Files.writeString(dumpDir.resolve(base + SEARCH_SUFFIX), SearchDump.toJson(snapshot), StandardCharsets.UTF_8);
			}
			Map<String, Object> traceRoot = new LinkedHashMap<>();
			traceRoot.put("tripId", tripId);
			traceRoot.put("reason", reason);
			if (suppressed > 0) traceRoot.put("repeatedFailuresSkippedBefore", suppressed);
			traceRoot.put("ticks", trace);
			Files.writeString(dumpDir.resolve(base + TRACE_SUFFIX), GSON.toJson(traceRoot), StandardCharsets.UTF_8);
			pruneOldDumps();
		} catch (IOException | RuntimeException ignored) {
			// 傾印失敗不得干擾遊戲運作
		}
	}

	/** 只留最近 {@link #DISK_DUMP_LIMIT} 次傾印的檔案。 */
	private void pruneOldDumps() throws IOException {
		List<Path> files;
		try (Stream<Path> listed = Files.list(dumpDir)) {
			files = listed.filter(NavTrace::isDumpFile).toList();
		}
		Map<Path, FileTime> modified = new LinkedHashMap<>();
		for (Path f : files) modified.put(f, Files.getLastModifiedTime(f));
		Map<String, FileTime> newestByDump = new LinkedHashMap<>();
		for (Path f : files) newestByDump.merge(dumpName(f), modified.get(f), (a, b) -> a.compareTo(b) >= 0 ? a : b);
		List<String> keep = newestByDump.entrySet().stream()
			.sorted(Map.Entry.<String, FileTime>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey(Comparator.reverseOrder())))
			.limit(DISK_DUMP_LIMIT)
			.map(Map.Entry::getKey)
			.toList();
		for (Path f : files) {
			if (!keep.contains(dumpName(f))) Files.deleteIfExists(f);
		}
	}

	private static boolean isDumpFile(Path f) {
		String name = f.getFileName().toString();
		return name.endsWith(SEARCH_SUFFIX) || name.endsWith(TRACE_SUFFIX);
	}

	/** 同一次傾印的兩個檔共用的檔名開頭。 */
	private static String dumpName(Path f) {
		String name = f.getFileName().toString();
		String suffix = name.endsWith(SEARCH_SUFFIX) ? SEARCH_SUFFIX : TRACE_SUFFIX;
		return name.substring(0, name.length() - suffix.length());
	}

	private static String sanitize(String s) {
		return s == null ? "unknown" : s.replaceAll("[^a-zA-Z0-9_-]", "_");
	}

	private static double round3(double v) {
		return Math.round(v * 1000.0) / 1000.0;
	}
}
