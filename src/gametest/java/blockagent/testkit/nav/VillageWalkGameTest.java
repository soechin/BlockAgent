package blockagent.testkit.nav;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.testkit.session.SmokeGameTest;
import blockagent.core.nav.Cell;
import blockagent.core.nav.Goal;
import blockagent.core.nav.SearchConfig;
import blockagent.core.nav.SearchDump;
import blockagent.game.nav.CellClassifier;
import blockagent.game.nav.NavWindow;
import blockagent.game.nav.OwnNav;
import blockagent.game.nav.PathPolicy;
import com.google.gson.GsonBuilder;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.Heightmap;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.since;

/**
 * 在原版生成的村莊與附近荒野來回走的觀察(不是驗收)：只給 {@code goto} 目的地，記下每一趟有沒有到、走了多遠、
 * 搜尋等了多久、導航打算動與實際動了哪些格子，最後比對整個區域前後多了、少了什麼方塊。
 * <p>
 * 簡化：用 tp 傳到離出生點最近的村莊；和平難度、固定白天；出發前發一把鐵鎬和一組圓石當墊腳材料。
 * 村民照常活動，他們開關的門與田裡的作物會出現在方塊差異裡，和導航動到的格子分開列。
 * <p>
 * 要明講才跑：{@code ./gradlew runClientGameTest -PtestOnly=VillageWalkGameTest}，可加 {@code -PtestSeed=<種子>}。
 * 輸出在 {@code build/village-walk/<種子>/}。
 */
@SuppressWarnings("UnstableApiUsage")
public class VillageWalkGameTest implements FabricClientGameTest {
	/** 找村莊的範圍(區塊)：原版村莊的間距是 34 個區塊，取 100 一定涵蓋最近的一座。 */
	private static final int VILLAGE_SEARCH_CHUNKS = 100;
	/** 在村莊中心周圍找床的半徑(設計取捨：原版村莊多半在中心 48 格內，再遠的屋子不取)。 */
	private static final int BED_RADIUS = 48;
	/** 取幾張床當「進屋」的目的地。 */
	private static final int BEDS = 6;
	/** 兩張床至少相隔幾格才算不同的屋子。 */
	private static final int BED_SPACING = 6;
	/** 村莊裡每個目的地來回幾趟。 */
	private static final int VILLAGE_ROUNDS = 2;
	/** 荒野目的地離村莊中心多遠(設計取捨：超過 {@link #BED_RADIUS}，落在村外)。 */
	private static final int WILD_DISTANCE = 80;
	/** 比對方塊的範圍：村莊中心往外的水平半徑與上下高度。 */
	private static final int DIFF_RADIUS = WILD_DISTANCE + 12;
	private static final int DIFF_BELOW = 20;
	private static final int DIFF_ABOVE = 32;
	/** 存給離線重播的地形範圍：水平涵蓋荒野目的地外再多 24 格的繞路空間，高度涵蓋村莊上方 72 格的山(這五座村莊最高到 +67)。 */
	private static final int TERRAIN_RADIUS = WILD_DISTANCE + 24;
	private static final int TERRAIN_BELOW = 24;
	private static final int TERRAIN_ABOVE = 72;
	/** 擷取地形時一塊的邊長(設計取捨：人站在中央時，半個邊長 35 格要落在客戶端已載入的區塊內)。 */
	private static final int TERRAIN_TILE = 70;
	/** 每趟最多等多久：起步 30 秒，加上每格 2 秒(走路每格約 0.25 秒，其餘留給搜尋與挖放)。 */
	private static final int BASE_SECS = 30;
	private static final int SECS_PER_BLOCK = 2;
	/** 每 5 tick 取一次位置累計實際走的距離。 */
	private static final int SAMPLE_TICKS = 5;
	/** 一次最多看路線的幾步(設計取捨：比這次最長的路線 100 步左右大得多)。 */
	private static final int ROUTE_STEPS = 4096;
	/** 往下幾格以上算走不回去的落差：往上一步最多跨 1 格。 */
	private static final int ONE_WAY_DROP = 2;
	private static final Pattern RESULT = Pattern.compile("\"action\":\"(nav_search|nav_step|path_place|path_break|task_done|task_failed|task_cancelled)\""
		+ ".*?\"result\":\"((?:[^\"\\\\]|\\\\.)*)\"");
	private static final Pattern CELL = Pattern.compile("(place|break)@(-?\\d+),(-?\\d+),(-?\\d+)");

	private record Trip(String kind, String name, BlockPos from, BlockPos to, boolean exactY) {
	}

	private final List<Map<String, Object>> rows = new ArrayList<>();
	private BlockPos hub;
	private List<BlockPos> beds = List.of();
	private List<BlockPos> doors = List.of();

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "VillageWalkGameTest");
		for (String raw : System.getProperty("blockagent.test.seed", TestKit.DEFAULT_VANILLA_SEED).split(",")) {
			if (!raw.isBlank()) runOneWorld(suite, raw.strip());
		}
		suite.finish();
	}

	private void runOneWorld(Suite suite, String seed) {
		rows.clear();
		TestKit.Setup setup = k -> {
			BlockPos spawn = k.myPos();
			BlockPos village = k.server.computeOnServer(s -> s.overworld().findNearestMapStructure(StructureTags.VILLAGE, spawn, VILLAGE_SEARCH_CHUNKS, false));
			check(village != null, "出生點 " + VILLAGE_SEARCH_CHUNKS + " 個區塊內應該找得到村莊");
			BlockPos surface = k.server.computeOnServer(s -> surfaceAt(s.overworld(), village.getX(), village.getZ()));
			k.cmd("tp @p " + TestKit.pos(surface));
			k.difficulty("peaceful");
			k.cmd("time set 1000");
			k.start();
			k.ctx.waitTicks(60);
			hub = k.server.computeOnServer(s -> findHub(s.overworld(), surface));
			beds = k.server.computeOnServer(s -> findBeds(s.overworld(), hub));
			doors = k.server.computeOnServer(s -> findDoors(s.overworld(), hub));
			System.out.println("[village] seed=" + seed + " village=" + village.toShortString() + " hub=" + hub.toShortString() + " beds=" + beds.size());
			return hub;
		};
		try (var arena = suite.optInArena(TestKit.vanillaWorld(seed, true), setup)) {
			arena.test("village_and_wild_round_trips", (k, c) -> observe(k, seed));
		}
	}

	private void observe(TestKit k, String seed) throws Exception {
		k.give("minecraft:iron_pickaxe", 1);
		k.give("minecraft:cobblestone", 64);
		k.give("minecraft:bread", 16);
		int[] before = k.server.computeOnServer(s -> snapshot(s.overworld(), hub));

		List<Trip> trips = new ArrayList<>();
		for (int round = 1; round <= VILLAGE_ROUNDS; round++) {
			for (int i = 0; i < beds.size(); i++) {
				trips.add(new Trip("village", "bed" + (i + 1) + "_r" + round + "_in", hub, beds.get(i), true));
				trips.add(new Trip("village", "bed" + (i + 1) + "_r" + round + "_out", beds.get(i), hub, true));
			}
		}
		int[][] dirs = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}, {1, 1}, {-1, 1}, {-1, -1}, {1, -1}};
		String[] names = {"east", "south", "west", "north", "se", "sw", "nw", "ne"};
		for (int i = 0; i < dirs.length; i++) {
			double scale = WILD_DISTANCE / Math.hypot(dirs[i][0], dirs[i][1]);
			int x = hub.getX() + (int) Math.round(dirs[i][0] * scale);
			int z = hub.getZ() + (int) Math.round(dirs[i][1] * scale);
			BlockPos wild = k.server.computeOnServer(s -> surfaceAt(s.overworld(), x, z));
			trips.add(new Trip("wild", names[i] + "_out", hub, wild, false));
			trips.add(new Trip("wild", names[i] + "_back", wild, hub, true));
		}
		captureTerrain(k, seed, trips.getFirst());
		for (Trip trip : trips) rows.add(walk(k, trip));

		k.ctx.waitTicks(20);
		int[] after = k.server.computeOnServer(s -> snapshot(s.overworld(), hub));
		write(seed, diff(before, after));
	}

	/** 一格在導航眼中的樣子：格子屬性加上守門員、危險與停留的規則。 */
	private record Seen(Cell cell, boolean canBreak, boolean canPlace, double danger, boolean plate, boolean stopAllowed) {
	}

	/**
	 * 把村莊中心周圍、導航在 {@code goto} 規則下看到的每一格存下來，離線可以在同一份地形上重跑搜尋：
	 * {@code terrain.bin.gz} 是範圍與每格的編號，{@code palette.json} 是各編號的格子(借用 {@link SearchDump} 的編碼，
	 * 第 i 種放在座標 (i, 0, 0))與當時的走路規則，{@code palette-flags.json} 是各編號有沒有壓力板、准不准停。
	 * 走路規則只在任務進行中才有，所以先開始第一趟、拿到規則就停下。簡化：鐵門開關不存(村莊裡沒有鐵門)。
	 */
	private void captureTerrain(TestKit k, String seed, Trip first) throws Exception {
		var go = k.ai.call(k.ctx, "goto", args("x", first.to().getX(), "y", first.to().getY(), "z", first.to().getZ(), "wait_sec", 0));
		check(go.ok(), "擷取地形前要先開始一趟 goto：" + go.text());
		k.ctx.waitTicks(2);
		int minX = hub.getX() - TERRAIN_RADIUS, minZ = hub.getZ() - TERRAIN_RADIUS, minY = hub.getY() - TERRAIN_BELOW;
		int side = 2 * TERRAIN_RADIUS + 1, height = TERRAIN_BELOW + TERRAIN_ABOVE + 1;
		short[] ids = new short[side * side * height];
		Map<Seen, Integer> palette = new LinkedHashMap<>();
		PathPolicy policy = k.ctx.computeOnClient(mc -> ((OwnNav) k.agent().nav).policy());
		k.ai.call(k.ctx, "stop");
		k.ctx.waitTicks(5);
		check(policy != null, "擷取地形時 goto 應該還在進行(才有走路規則)");
		int[] worldY = k.ctx.computeOnClient(mc -> new int[] {mc.level.getMinY(), mc.level.getMaxY()});
		// 客戶端只載入人附近的區塊：分成幾塊，人傳到每一塊的中央、等四個角都載入了再讀
		for (int tileX = 0; tileX < side; tileX += TERRAIN_TILE) {
			for (int tileZ = 0; tileZ < side; tileZ += TERRAIN_TILE) {
				int x0 = tileX, x1 = Math.min(side, tileX + TERRAIN_TILE), z0 = tileZ, z1 = Math.min(side, tileZ + TERRAIN_TILE);
				int centerX = minX + (x0 + x1) / 2, centerZ = minZ + (z0 + z1) / 2;
				BlockPos stand = k.server.computeOnServer(s -> surfaceAt(s.overworld(), centerX, centerZ));
				k.cmd("tp @p " + TestKit.pos(stand));
				boolean loaded = k.waitUntil(200, mc -> {
					for (int cx : new int[] {minX + x0, minX + x1 - 1}) {
						for (int cz : new int[] {minZ + z0, minZ + z1 - 1}) {
							if (!mc.level.getChunkSource().hasChunk(cx >> 4, cz >> 4)) return false;
						}
					}
					return true;
				});
				check(loaded, "擷取地形時區塊沒有載入：" + stand.toShortString());
				k.ctx.waitTicks(10);
				k.ctx.runOnClient(mc -> {
					NavWindow window = new NavWindow(mc.level, policy, k.agent().tracker, CellClassifier.snapshotTools(mc.player), null);
					for (int dx = x0; dx < x1; dx++) {
						for (int dz = z0; dz < z1; dz++) {
							for (int dy = 0; dy < height; dy++) {
								int x = minX + dx, y = minY + dy, z = minZ + dz;
								Seen seen = new Seen(window.cell(x, y, z), window.canBreak(x, y, z), window.canPlace(x, y, z),
									window.dangerMultiplier(x, y, z), window.hasPressurePlate(x, y, z), window.partialStopAllowed(x, y, z));
								Integer id = palette.get(seen);
								if (id == null) {
									id = palette.size();
									palette.put(seen, id);
								}
								ids[(dx * side + dz) * height + dy] = id.shortValue();
							}
						}
					}
				});
			}
		}
		check(palette.size() <= Short.MAX_VALUE, "格子種類超過編號上限：" + palette.size());

		SearchDump.RecordedGrid grid = new SearchDump.RecordedGrid();
		grid.worldHeight(worldY[0], worldY[1]);
		List<List<Boolean>> flags = new ArrayList<>();
		int unloaded = 0;
		for (Map.Entry<Seen, Integer> e : palette.entrySet()) {
			Seen seen = e.getKey();
			grid.put(e.getValue(), 0, 0, seen.cell(), seen.canBreak(), seen.canPlace(), seen.danger(), 0.0);
			flags.add(List.of(seen.plate(), seen.stopAllowed()));
			if (seen.cell().isUnloaded()) unloaded++;
		}
		Path dir = outDir(seed);
		Files.createDirectories(dir);
		try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(dir.resolve("terrain.bin.gz"))))) {
			for (int v : new int[] {minX, minY, minZ, side, height, side, worldY[0], worldY[1]}) out.writeInt(v);
			for (short id : ids) out.writeShort(id);
		}
		Files.writeString(dir.resolve("palette.json"), SearchDump.toJson(new SearchDump.Snapshot(1L, 0, 0, 0, new Goal.Near(0, 0, 0, 0),
			policy.rules(), 0, SearchConfig.defaults(), grid, "", 0)), StandardCharsets.UTF_8);
		Files.writeString(dir.resolve("palette-flags.json"), new GsonBuilder().create().toJson(flags) + "\n", StandardCharsets.UTF_8);
		System.out.println("[village] terrain " + side + "x" + height + "x" + side + " kinds=" + palette.size() + " unloaded_kinds=" + unloaded
			+ " rules=" + policy.rules());
		k.cmd("tp @p " + TestKit.pos(first.from()));
		k.ctx.waitTicks(20);
	}

	private static Path outDir(String seed) {
		return SmokeGameTest.projectRoot().resolve("build/village-walk").resolve(seed.replaceAll("[^A-Za-z0-9_-]", "_"));
	}

	/** 走一趟：人不在起點附近就先傳過去(上一趟沒走到時)。 */
	private Map<String, Object> walk(TestKit k, Trip trip) throws Exception {
		BlockPos at = k.ctx.computeOnClient(mc -> mc.player.blockPosition());
		boolean teleported = at.distManhattan(trip.from()) > 6;
		if (teleported) {
			k.cmd("tp @p " + TestKit.pos(trip.from()));
			k.ctx.waitTicks(20);
		}
		k.cmd("time set 1000");
		BlockPos start = k.ctx.computeOnClient(mc -> mc.player.blockPosition());
		int mark = mark(k);
		List<Boolean> doorsBefore = k.server.computeOnServer(s -> doorStates(s.overworld(), doors));
		double straight = Math.sqrt(start.distSqr(trip.to()));
		var go = trip.exactY()
			? k.ai.call(k.ctx, "goto", args("x", trip.to().getX(), "y", trip.to().getY(), "z", trip.to().getZ(), "range", trip.kind().equals("village") ? 1 : 2,
				"wait_sec", 0))
			: k.ai.call(k.ctx, "goto", args("x", trip.to().getX(), "z", trip.to().getZ(), "range", 2, "wait_sec", 0));
		long t0 = k.agent().tick();
		double walked = 0;
		BlockPos last = start;
		int maxTicks = (BASE_SECS + (int) straight * SECS_PER_BLOCK) * TestKit.TICKS_PER_SEC;
		boolean timedOut = true;
		List<String> drops = new ArrayList<>();
		int climbs = 0;
		BlockPos routeEnd = null;
		for (int waited = 0; waited < maxTicks; waited += SAMPLE_TICKS) {
			k.ctx.waitTicks(SAMPLE_TICKS);
			BlockPos now = k.ctx.computeOnClient(mc -> mc.player.blockPosition());
			walked += Math.sqrt(now.distSqr(last));
			last = now;
			// 換了一條新路線就數它的高低差：往下 2 格以上的落差走不回去，往上每步最多 1 格
			List<BlockPos> ahead = k.ctx.computeOnClient(mc -> k.agent().nav.routeAhead(ROUTE_STEPS));
			if (!ahead.isEmpty() && !ahead.getLast().equals(routeEnd)) {
				routeEnd = ahead.getLast();
				for (int i = 1; i < ahead.size(); i++) {
					int dy = ahead.get(i).getY() - ahead.get(i - 1).getY();
					if (dy > 0) climbs += dy;
					if (dy <= -ONE_WAY_DROP) drops.add(ahead.get(i - 1).toShortString() + " " + dy);
				}
			}
			if (!k.agent().tasks.hasActiveTask()) {
				timedOut = false;
				break;
			}
		}
		long ticks = k.agent().tick() - t0;
		if (timedOut) k.ai.call(k.ctx, "stop");
		k.ctx.waitTicks(5);
		BlockPos end = k.ctx.computeOnClient(mc -> mc.player.blockPosition());
		BlockPos navFeet = k.ctx.computeOnClient(mc -> k.agent().nav.feet());
		String log = since(k, mark);

		Map<String, Object> row = new LinkedHashMap<>();
		row.put("kind", trip.kind());
		row.put("name", trip.name());
		row.put("from", start.toShortString());
		row.put("to", trip.to().toShortString());
		row.put("teleported_to_start", teleported);
		row.put("accepted", go.ok());
		row.put("straight", Math.round(straight));
		row.put("walked", Math.round(walked));
		row.put("secs", Math.round(ticks / 2.0) / 10.0);
		row.put("timed_out", timedOut);
		row.put("end", end.toShortString());
		row.put("nav_feet", navFeet.toShortString());
		row.put("left", Math.round(Math.sqrt(navFeet.distSqr(trip.to())) * 10) / 10.0);
		List<String> searches = new ArrayList<>();
		List<String> steps = new ArrayList<>();
		List<String> guard = new ArrayList<>();
		String outcome = go.ok() ? "" : go.text();
		int searchWait = 0;
		Matcher m = RESULT.matcher(log);
		while (m.find()) {
			String text = m.group(2).replace("\\\"", "\"");
			switch (m.group(1)) {
				case "nav_search" -> {
					searches.add(text);
					Matcher w = Pattern.compile("\\bwait=(\\d+)").matcher(text);
					if (w.find()) searchWait += Integer.parseInt(w.group(1));
				}
				case "nav_step" -> steps.add(text);
				case "path_place", "path_break" -> guard.add(m.group(1) + " " + text);
				default -> outcome = m.group(1) + " " + text;
			}
		}
		row.put("outcome", outcome);
		row.put("route_climb_blocks", climbs);
		row.put("route_one_way_drops", drops);
		if (!outcome.startsWith("task_done")) row.put("surface_to_target", k.server.computeOnServer(s -> surfaceProfile(s.overworld(), end, trip.to())));
		row.put("search_wait_ticks", searchWait);
		row.put("searches", searches);
		row.put("edits", steps);
		row.put("guard_log", guard);
		List<Boolean> doorsAfter = k.server.computeOnServer(s -> doorStates(s.overworld(), doors));
		List<String> doorChanges = new ArrayList<>();
		for (int i = 0; i < doors.size(); i++) {
			if (doorsBefore.get(i).equals(doorsAfter.get(i))) continue;
			doorChanges.add(doors.get(i).toShortString() + (doorsAfter.get(i) ? " closed->open" : " open->closed"));
		}
		row.put("doors_changed", doorChanges);
		System.out.println("[village-trip] doors=" + doorChanges.size() + " " + trip.kind() + " " + trip.name() + " straight=" + row.get("straight") + " walked=" + row.get("walked")
			+ " secs=" + row.get("secs") + " left=" + row.get("left") + " edits=" + steps.size() + " " + outcome);
		return row;
	}

	private void write(String seed, List<String> changes) throws Exception {
		List<String> navCells = new ArrayList<>();
		for (Map<String, Object> row : rows) {
			for (Object step : (List<?>) row.get("edits")) {
				Matcher c = CELL.matcher(step.toString());
				while (c.find()) navCells.add(c.group(2) + "," + c.group(3) + "," + c.group(4));
			}
		}
		List<String> byNav = new ArrayList<>();
		List<String> others = new ArrayList<>();
		Map<String, Integer> otherKinds = new TreeMap<>();
		for (String change : changes) {
			String cell = change.substring(0, change.indexOf(' '));
			if (navCells.contains(cell)) {
				byNav.add(change);
			} else {
				others.add(change);
				otherKinds.merge(change.substring(change.indexOf(' ') + 1), 1, Integer::sum);
			}
		}
		Map<String, Object> doc = new LinkedHashMap<>();
		doc.put("seed", seed);
		doc.put("hub", hub.toShortString());
		doc.put("beds", beds.stream().map(BlockPos::toShortString).toList());
		doc.put("trips", rows);
		doc.put("changed_by_navigation", byNav);
		doc.put("changed_otherwise_by_kind", otherKinds);
		doc.put("changed_otherwise", others);
		Path dir = outDir(seed);
		Files.createDirectories(dir);
		Files.writeString(dir.resolve("trips.json"), new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(doc) + "\n",
			StandardCharsets.UTF_8);
		System.out.println("[village] wrote " + dir.resolve("trips.json") + " trips=" + rows.size() + " nav_changes=" + byNav.size()
			+ " other_changes=" + others.size());
	}

	private static BlockPos surfaceAt(ServerLevel level, int x, int z) {
		level.getChunk(x >> 4, z >> 4);
		return new BlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z);
	}

	/** 從停下的地方到目的地，直線上每一格的地表高度(沒走到時看前面是多陡的坡)。 */
	private static List<Integer> surfaceProfile(ServerLevel level, BlockPos from, BlockPos to) {
		List<Integer> heights = new ArrayList<>();
		int n = (int) Math.ceil(Math.hypot(to.getX() - from.getX(), to.getZ() - from.getZ()));
		for (int i = 0; i <= n; i++) {
			double t = n == 0 ? 0 : (double) i / n;
			int x = (int) Math.round(from.getX() + (to.getX() - from.getX()) * t);
			int z = (int) Math.round(from.getZ() + (to.getZ() - from.getZ()) * t);
			heights.add(surfaceAt(level, x, z).getY());
		}
		return heights;
	}

	/** 村莊中心：有鐘就站在鐘旁邊，沒有就用找到的位置。 */
	private static BlockPos findHub(ServerLevel level, BlockPos around) {
		for (BlockPos p : BlockPos.betweenClosed(around.offset(-BED_RADIUS, -12, -BED_RADIUS), around.offset(BED_RADIUS, 20, BED_RADIUS))) {
			if (level.getBlockState(p).getBlock() instanceof BellBlock) return surfaceAt(level, p.getX() + 2, p.getZ());
		}
		return around;
	}

	/** 村莊裡的床頭，取離中心最近、彼此相隔 {@link #BED_SPACING} 格以上的 {@link #BEDS} 張。 */
	private static List<BlockPos> findBeds(ServerLevel level, BlockPos hub) {
		List<BlockPos> all = new ArrayList<>();
		for (BlockPos p : BlockPos.betweenClosed(hub.offset(-BED_RADIUS, -12, -BED_RADIUS), hub.offset(BED_RADIUS, 20, BED_RADIUS))) {
			BlockState state = level.getBlockState(p);
			if (state.getBlock() instanceof BedBlock && state.getValue(BlockStateProperties.BED_PART) == BedPart.HEAD) all.add(p.immutable());
		}
		all.sort((a, b) -> Double.compare(a.distSqr(hub), b.distSqr(hub)));
		List<BlockPos> picked = new ArrayList<>();
		for (BlockPos bed : all) {
			if (picked.size() >= BEDS) break;
			if (picked.stream().allMatch(p -> p.distManhattan(bed) >= BED_SPACING)) picked.add(bed);
		}
		return picked;
	}

	/** 村莊裡每一扇門的下半格。 */
	private static List<BlockPos> findDoors(ServerLevel level, BlockPos hub) {
		List<BlockPos> all = new ArrayList<>();
		int r = BED_RADIUS + 8;
		for (BlockPos p : BlockPos.betweenClosed(hub.offset(-r, -12, -r), hub.offset(r, 20, r))) {
			BlockState state = level.getBlockState(p);
			if (state.getBlock() instanceof DoorBlock && !(level.getBlockState(p.below()).getBlock() instanceof DoorBlock)) all.add(p.immutable());
		}
		return all;
	}

	private static List<Boolean> doorStates(ServerLevel level, List<BlockPos> doors) {
		List<Boolean> open = new ArrayList<>();
		for (BlockPos p : doors) {
			BlockState state = level.getBlockState(p);
			open.add(state.getBlock() instanceof DoorBlock && state.getValue(DoorBlock.OPEN));
		}
		return open;
	}

	private static int[] snapshot(ServerLevel level, BlockPos hub) {
		int side = 2 * DIFF_RADIUS + 1;
		int height = DIFF_BELOW + DIFF_ABOVE + 1;
		int[] ids = new int[side * side * height];
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
		int i = 0;
		for (int dx = -DIFF_RADIUS; dx <= DIFF_RADIUS; dx++) {
			for (int dz = -DIFF_RADIUS; dz <= DIFF_RADIUS; dz++) {
				for (int dy = -DIFF_BELOW; dy <= DIFF_ABOVE; dy++) {
					ids[i++] = Block.getId(level.getBlockState(p.set(hub.getX() + dx, hub.getY() + dy, hub.getZ() + dz)));
				}
			}
		}
		return ids;
	}

	/** 前後不同的格子：{@code x,y,z 原本->後來 under=正上方的方塊}。同一種方塊只是狀態不同時，只留門的開關。 */
	private List<String> diff(int[] before, int[] after) {
		List<String> out = new ArrayList<>();
		int i = 0;
		for (int dx = -DIFF_RADIUS; dx <= DIFF_RADIUS; dx++) {
			for (int dz = -DIFF_RADIUS; dz <= DIFF_RADIUS; dz++) {
				for (int dy = -DIFF_BELOW; dy <= DIFF_ABOVE; dy++, i++) {
					if (before[i] == after[i]) continue;
					BlockState was = Block.stateById(before[i]);
					BlockState now = Block.stateById(after[i]);
					String cell = (hub.getX() + dx) + "," + (hub.getY() + dy) + "," + (hub.getZ() + dz);
					if (was.getBlock() != now.getBlock()) {
						String above = dy < DIFF_ABOVE ? id(Block.stateById(after[i + 1])) : "?";
						out.add(cell + " " + id(was) + "->" + id(now) + " under=" + above);
					} else if (was.getBlock() instanceof DoorBlock && was.getValue(DoorBlock.OPEN) != now.getValue(DoorBlock.OPEN)) {
						out.add(cell + " " + id(was) + (now.getValue(DoorBlock.OPEN) ? " closed->open" : " open->closed"));
					}
				}
			}
		}
		return out;
	}

	private static String id(BlockState state) {
		return BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath().toLowerCase(Locale.ROOT);
	}
}
