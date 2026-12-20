package blockagent.core.nav;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * 遊戲裡擷取下來的一塊地形(遊戲端的 {@code TerrainCapture} 寫的 {@code terrain.bin.gz}、{@code palette.json}、{@code palette-flags.json})，
 * 給離線重跑搜尋用；範圍外當成沒載入。挖放的改動記在 {@link #edits}，每趟重跑前清掉；不准挖的格子記在 {@link #kept}(遊戲裡任務標的保護)，
 * 准挖的這次自己放的方塊記在 {@link #clearing}。
 */
final class CapturedTerrain implements NavGrid {
	final int minX, minY, minZ, sizeX, sizeY, sizeZ, worldMinY, worldMaxY;
	private final short[] ids;
	private final SearchDump.RecordedGrid.CellEntry[] palette;
	private final boolean[] plate, stopAllowed;
	final PathRules rules;
	final Map<Long, Cell> edits = new HashMap<>();
	final Set<Long> kept = new HashSet<>();
	/**
	 * 這一次開路自己放下的方塊(遊戲裡 {@code MakePathTask} 標成可以清掉的格子 {@code clearing})：同一次開路准挖，記在 {@link #kept} 的地板除外。
	 * 原始地形照擷取的規則判，放下的方塊在擷取裡是空氣，不記在這裡就一律判成不准挖，比遊戲嚴。
	 */
	final Set<Long> clearing = new HashSet<>();

	CapturedTerrain(String dir) throws IOException {
		try (DataInputStream in = new DataInputStream(new GZIPInputStream(open(dir + "terrain.bin.gz")))) {
			minX = in.readInt();
			minY = in.readInt();
			minZ = in.readInt();
			sizeX = in.readInt();
			sizeY = in.readInt();
			sizeZ = in.readInt();
			worldMinY = in.readInt();
			worldMaxY = in.readInt();
			ids = new short[sizeX * sizeY * sizeZ];
			for (int i = 0; i < ids.length; i++) ids[i] = in.readShort();
		}
		SearchDump.Snapshot snap = SearchDump.fromJson(text(dir + "palette.json"));
		rules = snap.rules();
		JsonArray flags = JsonParser.parseString(text(dir + "palette-flags.json")).getAsJsonArray();
		palette = new SearchDump.RecordedGrid.CellEntry[flags.size()];
		plate = new boolean[flags.size()];
		stopAllowed = new boolean[flags.size()];
		for (int i = 0; i < palette.length; i++) {
			palette[i] = snap.grid().entries().get(Goal.key(i, 0, 0));
			plate[i] = flags.get(i).getAsJsonArray().get(0).getAsBoolean();
			stopAllowed[i] = flags.get(i).getAsJsonArray().get(1).getAsBoolean();
		}
	}

	/** 同一塊擷取地形只解壓一次。陣列建好後唯讀，每條路各自有空的 edits、kept。 */
	CapturedTerrain(CapturedTerrain source) {
		minX = source.minX;
		minY = source.minY;
		minZ = source.minZ;
		sizeX = source.sizeX;
		sizeY = source.sizeY;
		sizeZ = source.sizeZ;
		worldMinY = source.worldMinY;
		worldMaxY = source.worldMaxY;
		ids = source.ids;
		palette = source.palette;
		plate = source.plate;
		stopAllowed = source.stopAllowed;
		rules = source.rules;
	}

	private int id(int x, int y, int z) {
		int dx = x - minX, dy = y - minY, dz = z - minZ;
		if (dx < 0 || dy < 0 || dz < 0 || dx >= sizeX || dy >= sizeY || dz >= sizeZ) return -1;
		return ids[(dx * sizeZ + dz) * sizeY + dy];
	}

	@Override
	public Cell cell(int x, int y, int z) {
		if (y < worldMinY || y > worldMaxY) return Cell.AIR_INDOOR;
		Cell edited = edits.get(Goal.key(x, y, z));
		if (edited != null) return edited;
		int id = id(x, y, z);
		return id < 0 ? Cell.UNLOADED : palette[id].cell();
	}

	@Override
	public boolean canBreak(int x, int y, int z) {
		long key = Goal.key(x, y, z);
		if (kept.contains(key)) return false;
		if (clearing.contains(key)) return true;
		int id = id(x, y, z);
		return id >= 0 && palette[id].canBreak();
	}

	/**
	 * 和遊戲端 {@code NavWindow} 同一個語意，只回答規則。早期的擷取存的是「格子能直接放上去而且規則准」：格子本身放不上去的那一格
	 * 規則沒記下來，當成准(要先挖掉才放得上去，准不准挖另由 {@link #canBreak} 管)。
	 */
	@Override
	public boolean canPlace(int x, int y, int z) {
		int id = id(x, y, z);
		if (id < 0) return false;
		Cell c = palette[id].cell();
		return palette[id].canPlace() || !(c.replaceable() || c.isLava());
	}

	@Override
	public double dangerMultiplier(int x, int y, int z) {
		int id = id(x, y, z);
		return id < 0 ? 1.0 : palette[id].dangerMultiplier();
	}

	@Override
	public boolean partialStopAllowed(int x, int y, int z) {
		int id = id(x, y, z);
		return id < 0 || stopAllowed[id];
	}

	@Override
	public boolean hasPressurePlate(int x, int y, int z) {
		int id = id(x, y, z);
		return id >= 0 && plate[id];
	}

	int unloadedCells() {
		int n = 0;
		for (short id : ids) {
			if (palette[id].cell().isUnloaded()) n++;
		}
		return n;
	}

	private static InputStream open(String resource) throws IOException {
		InputStream in = CapturedTerrain.class.getResourceAsStream(resource);
		if (in == null) throw new IOException("找不到 " + resource);
		return in;
	}

	/** 讀一個測試資源檔的文字。 */
	static String text(String resource) throws IOException {
		try (InputStream in = open(resource)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}
