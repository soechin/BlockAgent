package blockagent.core.nav;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 在五座原版村莊的實際地形上離線重跑 {@code goto} 的搜尋：每一趟都要算得出到目的地的路，而且不挖任何方塊。
 * <p>
 * 地形與行程是遊戲裡 {@code VillageWalkGameTest} 存下來的({@code src/test/resources/blockagent/nav/villages/<種子>/})：
 * 導航在 {@code goto} 規則下看到的每一格，加上當時走的每一趟的起點、目的地與遊戲裡的結果。
 * <p>
 * 和遊戲的差別：只算路、不走(沒有執行失敗與半路重算)；省略高度的目的地在遊戲裡是先看水平再挑落腳格，
 * 這裡一律用當時量到的地表高度；門的開關、村民的位置停在擷取的那一刻。
 * 行程檔記的「遊戲裡的結果」是擷取當時(舊搜尋)的，只印出來對照。
 */
class VillageReplayTest {
	private static final String[] SEEDS = {"blockagent-end-1", "104729", "130363", "196613", "314159"};
	/** 一個 tick 給搜尋的節點數(同遊戲)。 */
	private static final int ROUND = SearchConfig.DEFAULT_PER_TICK_QUOTA;
	/** 一趟最多分幾段靠近(同 {@link GotoWalkingTest})。 */
	private static final int MAX_LEGS = 5;
	/** 身上的墊腳材料：遊戲裡發了一組圓石。 */
	private static final int SCAFFOLD = 64;
	private static final Cell PLACED = Cell.solid(15.0, true, true);
	private static final Pattern POS = Pattern.compile("(-?\\d+), (-?\\d+), (-?\\d+)");

	private record Trip(String seed, String kind, String name, int[] from, int[] to, int range, boolean arrivedInGame, int walkedInGame) {
	}

	private record Outcome(SearchResult.Status status, int legs, int ticks, int nodes, int places, int breaks, String edits) {
		boolean arrived() {
			return status == SearchResult.Status.REACHED;
		}
	}

	/** 存下來的一塊地形；範圍外當成沒載入。挖放的改動記在 {@link #edits}，每趟重跑前清掉。 */
	private static final class Region implements NavGrid {
		final int minX, minY, minZ, sizeX, sizeY, sizeZ, worldMinY, worldMaxY;
		final short[] ids;
		final SearchDump.RecordedGrid.CellEntry[] palette;
		final boolean[] plate, stopAllowed;
		final PathRules rules;
		final Map<Long, Cell> edits = new HashMap<>();

		Region(String seed) throws IOException {
			String dir = "/blockagent/nav/villages/" + seed + "/";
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
			int id = id(x, y, z);
			return id >= 0 && palette[id].canBreak();
		}

		@Override
		public boolean canPlace(int x, int y, int z) {
			int id = id(x, y, z);
			return id >= 0 && palette[id].canPlace();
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
	}

	private static InputStream open(String resource) throws IOException {
		InputStream in = VillageReplayTest.class.getResourceAsStream(resource);
		if (in == null) throw new IOException("找不到 " + resource);
		return in;
	}

	private static String text(String resource) throws IOException {
		try (InputStream in = open(resource)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static int[] pos(String text) {
		Matcher m = POS.matcher(text);
		if (!m.find()) throw new IllegalArgumentException(text);
		return new int[] {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))};
	}

	private static List<Trip> trips(String seed) throws IOException {
		List<Trip> out = new ArrayList<>();
		JsonObject doc = JsonParser.parseString(text("/blockagent/nav/villages/" + seed + "/trips.json")).getAsJsonObject();
		for (JsonElement el : doc.getAsJsonArray("trips")) {
			JsonObject t = el.getAsJsonObject();
			String kind = t.get("kind").getAsString();
			out.add(new Trip(seed, kind, t.get("name").getAsString(), pos(t.get("from").getAsString()), pos(t.get("to").getAsString()),
				kind.equals("village") ? 1 : 2, t.get("outcome").getAsString().startsWith("task_done"), t.get("walked").getAsInt()));
		}
		return out;
	}

	/** 算路的起點：遊戲記的是 {@code blockPosition()}，站在土徑上會比站位低一格，往上下各找一格。 */
	private static int startY(Region g, int[] from) {
		for (int dy : new int[] {0, 1, -1}) {
			int y = from[1] + dy;
			if (g.cell(from[0], y, from[2]).isWater() || !Double.isNaN(ActionRules.standSurfaceY(g, from[0], y, from[2]))) return y;
		}
		return from[1];
	}

	/** 照導航的做法走一趟：只先靠近了一段就從停點接著算，挖放套回地形。 */
	private static Outcome travel(Region g, Trip trip) {
		g.edits.clear();
		// 遊戲裡荒野的去程沒給高度(只有 x、z)，回程與村莊的行程有
		boolean columnOnly = trip.kind().equals("wild") && trip.name().endsWith("_out");
		Goal goal = columnOnly ? new Goal.NearColumn(trip.to()[0], trip.to()[2], trip.range())
			: new Goal.Near(trip.to()[0], trip.to()[1], trip.to()[2], trip.range());
		int x = trip.from()[0], z = trip.from()[2], y = startY(g, trip.from());
		int legs = 0, ticks = 0, nodes = 0, places = 0, breaks = 0;
		StringBuilder edits = new StringBuilder();
		SearchResult leg;
		do {
			RouteSearch search = RouteSearch.start(g, x, y, z, goal, g.rules, SCAFFOLD - places, SearchConfig.defaults());
			while (!search.isDone()) {
				search.step(ROUND);
				ticks++;
			}
			leg = search.result();
			RouteSearch.Tally tally = search.tally();
			nodes += tally.forward() + tally.gentlerRoute() + tally.returnTrip();
			legs++;
			for (PathStep step : leg.steps()) {
				for (PathStep.BlockChange c : step.changes()) {
					boolean place = c.kind() == PathStep.BlockChange.ChangeKind.PLACE;
					g.edits.put(Goal.key(c.x(), c.y(), c.z()), place ? PLACED : Cell.AIR);
					edits.append(' ').append(step.kind()).append(place ? " place@" : " break@").append(c.x()).append(',').append(c.y()).append(',').append(c.z());
					if (place) places++;
					else breaks++;
				}
			}
			if (!leg.steps().isEmpty()) {
				PathStep end = leg.steps().get(leg.steps().size() - 1);
				x = end.toX();
				y = end.toY();
				z = end.toZ();
			}
		} while (leg.status() == SearchResult.Status.PARTIAL && !leg.steps().isEmpty() && legs < MAX_LEGS);
		return new Outcome(leg.status(), legs, ticks, nodes, places, breaks, edits.toString());
	}

	@Test
	void everyTripInFiveVillagesFindsARouteWithoutDigging() throws IOException {
		List<String> failed = new ArrayList<>();
		List<String> dug = new ArrayList<>();
		int trips = 0, places = 0, maxTicks = 0, slow = 0, nodes = 0;
		for (String seed : SEEDS) {
			Region region = new Region(seed);
			for (Trip trip : trips(seed)) {
				Outcome o = travel(region, trip);
				trips++;
				places += o.places();
				nodes += o.nodes();
				maxTicks = Math.max(maxTicks, o.ticks());
				if (o.ticks() >= SLOW_TICKS) slow++;
				String id = trip.seed() + "/" + trip.name();
				if (!o.arrived()) failed.add(id + " " + o.status() + " legs=" + o.legs());
				if (o.breaks() > 0) dug.add(id + o.edits());
				if (!o.edits().isEmpty()) System.out.println("EDITS " + id + o.edits());
				if (!trip.arrivedInGame()) System.out.println("GAME-THEN " + id + " failed in the recorded run, walked=" + trip.walkedInGame());
			}
		}
		System.out.printf("VILLAGES trips=%d arrived=%d places=%d nodes=%d wait_ticks max=%d over_1s=%d%n",
			trips, trips - failed.size(), places, nodes, maxTicks, slow);
		assertEquals(168, trips, "五座村莊的行程數");
		assertTrue(failed.isEmpty(), "每一趟都要算得出到目的地的路：" + failed);
		assertTrue(dug.isEmpty(), "村莊裡與周圍的荒野都走得到，不該挖：" + dug);
	}

	/** 搜尋等多久算慢：20 tick 是 1 秒。 */
	private static final int SLOW_TICKS = 20;
}
