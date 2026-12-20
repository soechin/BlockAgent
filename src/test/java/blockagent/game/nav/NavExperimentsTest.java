package blockagent.game.nav;

import blockagent.Vanilla;
import blockagent.core.nav.Cell;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavGrid;
import blockagent.core.nav.PathRules;
import blockagent.core.nav.PathStep;
import blockagent.core.nav.Pathfinder;
import blockagent.core.nav.RouteSearch;
import blockagent.core.nav.SearchConfig;
import blockagent.core.nav.SearchResult;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 尋路器的離線實驗與量測：
 * <ul>
 *   <li>M1：單執行緒吞吐量、每 tick 配額耗時(P50/P95/P99/Max)、視窗區段快取成本與等待上限量測。</li>
 *   <li>M2：{@code NavBaseline} 擷取的 10 份專案測試地圖(.nbt)離線搜尋驗證與材料計算。</li>
 *   <li>D16 實驗 1：只用既有通道時的繞路上限掃描(礦坑→正上方儲藏室 vs 開闊地隔壁洞穴採礦 vs 基地走廊延長)。</li>
 *   <li>D16 實驗 2：局部修整是否限於露天(露天山坡、橋下山坡、天然洞穴、室內矮牆)。</li>
 *   <li>D16 實驗 3：坍塌的礦道(暢通 vs 1/2/4 格坍塌，儲藏室有沒有箱子，清阻塞回礦道或直挖儲藏室地板)。</li>
 *   <li>全部 成對場景驗收。</li>
 * </ul>
 */
class NavExperimentsTest {
	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	/** 一張專案地圖離線搜尋的預期：結果、路線挖與放的格數。 */
	private record MapExpectation(SearchResult.Status status, int breaks, int places) {
		static MapExpectation walks() {
			return new MapExpectation(SearchResult.Status.REACHED, 0, 0);
		}
	}

	/**
	 * 每張地圖的預期。搜尋是決定性的，所以逐項比對；新增地圖沒登記預期時測試失敗。
	 * {@code hills_geared_trek} 的終點在擷取範圍外，只能走到範圍邊界(部分路徑)；別的原因造成的部分路徑不接受。
	 */
	private static final Map<String, MapExpectation> MAP_EXPECTATIONS = Map.ofEntries(
		Map.entry("blueprint_pitched_roof_high_cleanup", MapExpectation.walks()),
		Map.entry("farm_fenced_field_through_gate", MapExpectation.walks()),
		Map.entry("forest_geared_ambush", MapExpectation.walks()),
		Map.entry("goto_breaks_wall_with_tool", new MapExpectation(SearchResult.Status.REACHED, 2, 0)),
		Map.entry("goto_door_pressure_plate", MapExpectation.walks()),
		Map.entry("goto_iron_door_switches", MapExpectation.walks()),
		Map.entry("goto_out_of_water", MapExpectation.walks()),
		Map.entry("goto_past_lava", MapExpectation.walks()),
		Map.entry("hills_geared_trek", new MapExpectation(SearchResult.Status.PARTIAL, 0, 0)),
		Map.entry("path_prefers_gate_over_pillaring_and_tracks_scaffold", MapExpectation.walks()));

	/**
	 * 量測：真的方塊分類({@link NavWindow})上，腳下埋著礦、非挖不可的搜尋每 tick 的耗時(挖掘下界場分幾個 tick 建，
	 * 運算量照 {@code DigField.CELLS_PER_NODE} 換成節點算進配額)，對照只走不挖、繞過長牆的搜尋。
	 * 不設耗時門檻(看機器負載)，數字印在標準輸出；礦在地表下 2、5、8 格時都要在預算內找到。
	 */
	@Test
	void buriedOreTickLatency() {
		TaskHarness h = new TaskHarness();
		FakeClient fc = new FakeClient(h);
		try {
			for (int y = 30; y <= 63; y++) {
				fc.floor(-48, -48, 48, 48, y, y == 63 ? Blocks.GRASS_BLOCK : y > 59 ? Blocks.DIRT : Blocks.STONE);
			}
			fc.give(0, Items.IRON_PICKAXE, 1);
			fc.give(1, Items.IRON_SHOVEL, 1);
			PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false,
				(x, y, z, st) -> true, List.of(), Map.of(), List.of(), false);
			SearchConfig cfg = SearchConfig.defaults();
			for (int rep = 0; rep < 3; rep++) {
				for (int depth : new int[]{2, 5, 8}) {
					NavWindow win = new NavWindow(fc.level, policy, null, CellClassifier.snapshotTools(fc.player), Map.of());
					RouteSearch session = RouteSearch.start(win, 0, 64, 0, new Goal.Beside(0, 64 - depth, 0), PathRules.FREE, 64, cfg);
					double[] ms = new double[64];
					int ticks = 0;
					while (!session.isDone()) {
						long t0 = System.nanoTime();
						session.step(cfg.perTickNodeQuota());
						if (ticks < ms.length) ms[ticks] = (System.nanoTime() - t0) / 1_000_000.0;
						ticks++;
					}
					SearchResult res = session.result();
					assertEquals(SearchResult.Status.REACHED, res.status(), "depth=" + depth);
					// 站在礦上方那一格就碰得到礦：挖開深度少一格
					assertEquals(depth - 1, res.breakCount(), "depth=" + depth);
					if (rep == 2) {
						System.out.printf(Locale.ROOT, "[buried-ore] depth=%d exp=%d ticks=%d tick_ms=%s%n", depth, session.tally().forward(),
							ticks, Arrays.toString(Arrays.stream(ms, 0, Math.min(ticks, ms.length)).map(v -> Math.round(v * 100) / 100.0).toArray()));
					}
				}
			}
			for (int z = -48; z <= 48; z++) {
				for (int y = 64; y <= 66; y++) fc.block(new BlockPos(6, y, z), Blocks.STONE);
			}
			fc.block(new BlockPos(6, 64, 40), Blocks.AIR);
			fc.block(new BlockPos(6, 65, 40), Blocks.AIR);
			for (int rep = 0; rep < 3; rep++) {
				NavWindow win = new NavWindow(fc.level, policy, null, CellClassifier.snapshotTools(fc.player), Map.of());
				RouteSearch session = RouteSearch.start(win, 0, 64, 0, new Goal.Block(9, 64, 0), PathRules.FREE.walkOnly(), 0, cfg);
				double[] ms = new double[64];
				int ticks = 0;
				while (!session.isDone()) {
					long t0 = System.nanoTime();
					session.step(cfg.perTickNodeQuota());
					if (ticks < ms.length) ms[ticks] = (System.nanoTime() - t0) / 1_000_000.0;
					ticks++;
				}
				if (rep == 2) {
					System.out.printf(Locale.ROOT, "[buried-ore] walk_around_wall exp=%d ticks=%d tick_ms=%s%n", session.tally().forward(), ticks,
						Arrays.toString(Arrays.stream(ms, 0, Math.min(ticks, ms.length)).map(v -> Math.round(v * 100) / 100.0).toArray()));
				}
			}
		} finally {
			FakeClient.release();
		}
	}

	// ---- M1 & M2：專案地圖離線驗證 + 單執行緒吞吐量與每 tick 配額耗時量測 ----

	@Test
	void projectMapsAndThroughputBenchmark() throws Exception {
		Path mapsDir = Path.of("src/test/resources/blockagent/nav/maps");
		var lookup = Vanilla.registries().lookupOrThrow(Registries.BLOCK);

		// 預熱 JIT(涵蓋一、二階段與 NavWindow 分類)，避免首次編譯干擾吞吐量量測
		runSimpleWarmup();

		Set<String> mapsChecked = new HashSet<>();
		double[] tickDurationsMs = new double[200];
		int tickSampleCount = 0;

		try (var files = Files.list(mapsDir)) {
			for (Path nbt : files.filter(p -> p.toString().endsWith(".nbt")).sorted().toList()) {
				String baseName = nbt.getFileName().toString().replace(".nbt", "");
				Path metaFile = mapsDir.resolve(baseName + ".meta.json");
				JsonObject meta = JsonParser.parseString(Files.readString(metaFile, StandardCharsets.UTF_8)).getAsJsonObject();

				BlockPos origin = readPos(meta.getAsJsonArray("origin"));
				BlockPos start = readPos(meta.getAsJsonArray("start"));
				BlockPos routeEnd = meta.has("routeEnd") && !meta.get("routeEnd").isJsonNull()
					? readPos(meta.getAsJsonArray("routeEnd")) : null;
				int scaffold = meta.has("scaffoldCount") ? meta.get("scaffoldCount").getAsInt() : 0;
				PathRules rules = readRules(meta.getAsJsonObject("pathRules"));

				Set<Long> owned = new HashSet<>();
				if (meta.has("ownedBlocks")) {
					for (var el : meta.getAsJsonArray("ownedBlocks")) {
						BlockPos op = readPos(el.getAsJsonArray());
						owned.add(Goal.key(op.getX(), op.getY(), op.getZ()));
					}
				}

				StructureMap map = StructureMap.read(nbt, origin, lookup);
				TaskHarness h = new TaskHarness();
				FakeClient fc = new FakeClient(h);
				try {
					loadMapIntoFakeClient(fc, map);
					fc.give(0, Items.IRON_PICKAXE, 1);
					fc.give(1, Items.IRON_SHOVEL, 1);
					fc.give(2, Items.IRON_AXE, 1);

					PathPolicy policy = new PathPolicy(rules, (x, y, z) -> false,
						(x, y, z, st) -> !owned.contains(Goal.key(x, y, z)),
						List.of(), Map.of(), List.of(), false);
					NavWindow win = new NavWindow(fc.level, policy, null, CellClassifier.snapshotTools(fc.player), Map.of());
					NavGrid grid = boundedGrid(win, map);

					Goal goal = routeEnd != null ? new Goal.Block(routeEnd.getX(), routeEnd.getY(), routeEnd.getZ())
						: new Goal.Near(start.getX() + 6, start.getY(), start.getZ(), 1);
					SearchConfig cfg = SearchConfig.defaults();
					RouteSearch session = RouteSearch.start(grid, start.getX(), start.getY(), start.getZ(),
						goal, rules, scaffold, cfg);

					int ticks = 0;
					long totalNs = 0;
					while (!session.isDone()) {
						long t0 = System.nanoTime();
						session.step(cfg.perTickNodeQuota());
						long dt = System.nanoTime() - t0;
						totalNs += dt;
						if (tickSampleCount < tickDurationsMs.length) {
							tickDurationsMs[tickSampleCount++] = dt / 1_000_000.0;
						}
						ticks++;
					}
					SearchResult res = session.result();
					mapsChecked.add(baseName);
					System.out.printf(Locale.ROOT,
						"[map-bench] %-48s status=%-16s source=%-16s phase=%d exp=%-5d ticks=%-2d ms=%.2f sec=%d cells=%d len=%d brk=%d plc=%d%n",
						baseName, res.status(), session.tally().source(), res.phase(), res.stats().expandedNodes(), ticks,
						totalNs / 1_000_000.0, win.cachedSectionCount(), win.cachedCellCount(),
						res.steps().size(), res.breakCount(), res.placeCount());

					MapExpectation want = MAP_EXPECTATIONS.get(baseName);
					assertTrue(want != null, "地圖 " + baseName + " 沒有登記預期結果");
					assertEquals(want.status(), res.status(), baseName);
					assertEquals(want.breaks(), res.breakCount(), baseName + " 挖的格數");
					assertEquals(want.places(), res.placeCount(), baseName + " 放的格數");
					assertTrue(res.placeCount() <= scaffold, baseName + " 放的格數不能超過地圖記錄的墊腳材料 " + scaffold);
					if (want.status() == SearchResult.Status.PARTIAL) {
						assertTrue(routeEnd != null && !map.contains(routeEnd),
							baseName + " 的部分路徑只接受終點在擷取範圍外這一種原因");
						PathStep last = res.steps().get(res.steps().size() - 1);
						assertTrue(routeEnd.distManhattan(new BlockPos(last.toX(), last.toY(), last.toZ()))
							< routeEnd.distManhattan(start), baseName + " 的部分路徑要往終點靠近");
					}
				} finally {
					FakeClient.release();
				}
			}
		}
		assertEquals(MAP_EXPECTATIONS.keySet(), mapsChecked, "登記了預期的地圖都要驗到");

		// 大型 160 格礦道壓測每 tick 配額 (quota = 1000 nodes/tick)
		TaskHarness hBig = new TaskHarness();
		FakeClient fcBig = new FakeClient(hBig);
		try {
			buildMineAndStorage(fcBig, 160, 0);
			fcBig.give(0, Items.IRON_PICKAXE, 1);
			PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false,
				(x, y, z, st) -> true, List.of(), Map.of(), List.of(), false);
			NavWindow win = new NavWindow(fcBig.level, policy, null, CellClassifier.snapshotTools(fcBig.player), Map.of());
			SearchConfig cfg = SearchConfig.defaults();
			Pathfinder.Session s = Pathfinder.start(win, 0, 60, 0, new Goal.Block(0, 65, 0), PathRules.FREE, 16, cfg);
			int ticks = 0;
			long totalNs = 0;
			while (!s.isDone()) {
				long t0 = System.nanoTime();
				s.step(cfg.perTickNodeQuota());
				long dt = System.nanoTime() - t0;
				totalNs += dt;
				if (tickSampleCount < tickDurationsMs.length) tickDurationsMs[tickSampleCount++] = dt / 1_000_000.0;
				ticks++;
			}
			SearchResult res = s.result();
			System.out.printf(Locale.ROOT,
				"[big-tunnel-bench] len=160 status=%s phase=%d exp=%d ticks=%d ms=%.2f sec=%d cells=%d brk=%d plc=%d%n",
				res.status(), res.phase(), res.stats().expandedNodes(), ticks, totalNs / 1_000_000.0,
				win.cachedSectionCount(), win.cachedCellCount(), res.breakCount(), res.placeCount());
			assertEquals(SearchResult.Status.REACHED, res.status());
			assertEquals(0, res.breakCount());
			assertTrue(ticks <= 20, "160 格礦道應在 20 tick 內算完，實際 ticks=" + ticks);
		} finally {
			FakeClient.release();
		}

		// 封閉區域壓測每 tick 配額 (quota = DEFAULT_PER_TICK_QUOTA nodes/tick) 的穩定延遲
		TaskHarness hStress = new TaskHarness();
		FakeClient fcStress = new FakeClient(hStress);
		try {
			fcStress.floor(0, 0, 80, 80, 63, Blocks.STONE);
			for (int i = 0; i <= 80; i++) {
				for (int y = 64; y <= 66; y++) {
					fcStress.block(new BlockPos(i, y, 0), Blocks.BEDROCK);
					fcStress.block(new BlockPos(i, y, 80), Blocks.BEDROCK);
					fcStress.block(new BlockPos(0, y, i), Blocks.BEDROCK);
					fcStress.block(new BlockPos(80, y, i), Blocks.BEDROCK);
				}
			}
			// 目標在圍牆外但有合法站位，使預檢無法直接排除、強制完整展開整個封閉區
			fcStress.floor(95, 38, 105, 42, 63, Blocks.STONE);
			PathPolicy policy = new PathPolicy(PathRules.FREE.walkOnly(), (x, y, z) -> false,
				(x, y, z, st) -> false, List.of(), Map.of(), List.of(), false);
			NavWindow win = new NavWindow(fcStress.level, policy, null, CellClassifier::handBreakTicks, Map.of());
			SearchConfig cfg = SearchConfig.defaults();
			Pathfinder.Session s = Pathfinder.start(win, 40, 64, 40, new Goal.Block(100, 64, 40), PathRules.FREE.walkOnly(), 0, cfg);
			int stressTicks = 0;
			long stressNs = 0;
			while (!s.isDone()) {
				long t0 = System.nanoTime();
				s.step(cfg.perTickNodeQuota());
				long dt = System.nanoTime() - t0;
				stressNs += dt;
				if (tickSampleCount < tickDurationsMs.length) tickDurationsMs[tickSampleCount++] = dt / 1_000_000.0;
				stressTicks++;
			}
			System.out.printf(Locale.ROOT,
				"[stress-bench] status=%s exp=%d ticks=%d ms=%.2f sec=%d cells=%d%n",
				s.result().status(), s.result().stats().expandedNodes(), stressTicks, stressNs / 1_000_000.0,
				win.cachedSectionCount(), win.cachedCellCount());
			assertEquals(SearchResult.Status.NO_PATH, s.result().status());
			assertTrue(s.result().stats().expandedNodes() >= 5_000, "應展開整個 80×80 封閉區");
		} finally {
			FakeClient.release();
		}

		double[] samples = Arrays.copyOf(tickDurationsMs, tickSampleCount);
		Arrays.sort(samples);
		double p50 = samples[samples.length / 2];
		double p95 = samples[(int) (samples.length * 0.95)];
		double p99 = samples[Math.min(samples.length - 1, (int) (samples.length * 0.99))];
		double max = samples[samples.length - 1];
		System.out.printf(Locale.ROOT,
			"[tick-quota-latency] samples=%d quota=%d/tick P50=%.2fms P95=%.2fms P99=%.2fms Max=%.2fms%n",
			samples.length, SearchConfig.DEFAULT_PER_TICK_QUOTA, p50, p95, p99, max);

		assertTrue(p95 < 15.0, "單執行緒每 tick " + SearchConfig.DEFAULT_PER_TICK_QUOTA
			+ " 節點配額 P95 應遠低於單 tick(50ms)，實際 P95=" + p95 + "ms");
	}

	// ---- D16 實驗 1：只用既有通道時的繞路上限掃描 ----

	@Test
	void experiment1Phase1DetourCapSweep() {
		record CapSetting(String label, boolean enabled, double mult, double slack) {}
		List<CapSetting> settings = List.of(
			new CapSetting("2x+300", true, 2.0, 300.0),
			new CapSetting("3x+900", true, 3.0, 900.0),
			new CapSetting("4x+1500", true, 4.0, 1500.0),
			new CapSetting("unlimited", false, 1.0, Double.POSITIVE_INFINITY)
		);

		int[] tunnelLengths = {40, 100, 180, 260, 350};
		for (int len : tunnelLengths) {
			TaskHarness h = new TaskHarness();
			FakeClient fc = new FakeClient(h);
			try {
				buildMineAndStorage(fc, len, 0);
				fc.give(0, Items.IRON_PICKAXE, 1);
				PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false,
					(x, y, z, st) -> true, List.of(), Map.of(), List.of(), false);
				for (CapSetting cs : settings) {
					NavWindow win = new NavWindow(fc.level, policy, null, CellClassifier.snapshotTools(fc.player), Map.of());
					SearchConfig cfg = SearchConfig.defaults()
						.withBudget(40_000, 1_000)
						.withDetourCap(cs.enabled, cs.mult, cs.slack);
					SearchResult res = RouteSearch.find(win, 0, 60, 0, new Goal.Block(0, 65, 0), PathRules.FREE, 16, cfg);
					System.out.printf(Locale.ROOT,
						"[exp1-mine] tunnelLen=%-3d cap=%-9s status=%-16s phase=%d p1stop=%-16s exp=%-5d brk=%d plc=%d%n",
						len, cs.label, res.status(), res.phase(), String.valueOf(res.phase1StopReason()),
						res.stats().expandedNodes(), res.breakCount(), res.placeCount());
				}
			} finally {
				FakeClient.release();
			}
		}

		// 對照另一端：隔壁封閉洞穴的礦(只隔 3 格天然石壁)與開放地面長繞路(180 格)
		int[] caveDetours = {-1, 80, 220}; // -1 = 完全封閉只能挖
		for (int detour : caveDetours) {
			TaskHarness h = new TaskHarness();
			FakeClient fc = new FakeClient(h);
			try {
				buildAdjacentCaveOre(fc, detour);
				fc.give(0, Items.IRON_PICKAXE, 1);
				PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false,
					(x, y, z, st) -> true, List.of(), Map.of(), List.of(), false);
				for (CapSetting cs : settings) {
					NavWindow win = new NavWindow(fc.level, policy, null, CellClassifier.snapshotTools(fc.player), Map.of());
					SearchConfig cfg = SearchConfig.defaults()
						.withBudget(40_000, 1_000)
						.withDetourCap(cs.enabled, cs.mult, cs.slack);
					SearchResult res = RouteSearch.find(win, 0, 64, 0, new Goal.Block(5, 64, 0), PathRules.FREE, 16, cfg);
					System.out.printf(Locale.ROOT,
						"[exp1-cave] detour=%-4d cap=%-9s status=%-16s phase=%d p1stop=%-16s exp=%-5d brk=%d plc=%d%n",
						detour, cs.label, res.status(), res.phase(), String.valueOf(res.phase1StopReason()),
						res.stats().expandedNodes(), res.breakCount(), res.placeCount());
				}
			} finally {
				FakeClient.release();
			}
		}
	}

	// ---- D16 實驗 2：局部修整是否限於露天 ----

	@Test
	void experiment2LocalShapingOpenSkyComparison() {
		for (boolean openSkyOnly : new boolean[]{false, true}) {
			SearchConfig cfg = SearchConfig.defaults().withLocalShapingOpenSky(openSkyOnly);

			// (A) 露天山坡：削 1 格省 30 格繞路
			SearchResult exposed = runSlopeScenario(false, false, cfg);
			// (B) 同段山坡上方架橋(相同通行淨空，但非露天)
			SearchResult bridged = runSlopeScenario(true, false, cfg);
			// (C) 天然洞穴內單格突出岩石(非露天，繞路 30 格)
			SearchResult caveOverhang = runSlopeScenario(true, true, cfg);
			// (D) 室內天然石頭矮牆(1 格高，屋頂封頂非露天，旁邊門/走道多繞 25 格)
			SearchResult indoorLowWall = runIndoorLowWallScenario(cfg);

			System.out.printf(Locale.ROOT,
				"[exp2-opensky] openSkyOnly=%-5s | exposed(brk=%d,len=%d) bridged(brk=%d,len=%d) cave(brk=%d,len=%d) indoorLowWall(brk=%d,len=%d)%n",
				openSkyOnly,
				exposed.breakCount(), exposed.steps().size(),
				bridged.breakCount(), bridged.steps().size(),
				caveOverhang.breakCount(), caveOverhang.steps().size(),
				indoorLowWall.breakCount(), indoorLowWall.steps().size());
		}
	}

	// ---- D16 實驗 3：坍塌的礦道 ----

	/**
	 * 礦坑在 (0,60,0)，正上方隔 3 格天然石頭是儲藏室，礦道往東繞上去接回儲藏室；礦道中段有 0、1、2、4 格落石。
	 * 儲藏室裡放著別人的箱子時，不挖穿儲藏室的地板，只清落石接回礦道；房間是空的時往上挖穿是合理的走法(省下繞回去的路)。
	 * 尋路能拆的只有天然的石頭與礫石(遊戲裡守門員照天然方塊判斷)，箱子、門、樓梯都是別人的方塊。
	 */
	@Test
	void experiment3CollapsedMineTunnel() {
		int[] collapseSizes = {0, 1, 2, 4}; // 0=暢通, 1=1格落石, 2=2格高封死, 4=2深x2高封死
		for (boolean stocked : new boolean[]{true, false}) {
			for (int collapsed : collapseSizes) {
				TaskHarness h = new TaskHarness();
				FakeClient fc = new FakeClient(h);
				try {
					buildMineAndStorage(fc, 60, collapsed);
					if (stocked) {
						for (int x = -1; x <= 1; x++) fc.block(new BlockPos(x, 65, -1), Blocks.CHEST);
					}
					fc.give(0, Items.IRON_PICKAXE, 1);
					fc.give(1, Items.IRON_SHOVEL, 1);
					PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false,
						(x, y, z, st) -> st.isAir() || st.is(Blocks.STONE) || st.is(Blocks.GRAVEL), List.of(), Map.of(), List.of(), false);
					NavWindow win = new NavWindow(fc.level, policy, null, CellClassifier.snapshotTools(fc.player), Map.of());
					SearchResult res = RouteSearch.find(win, 0, 60, 0, new Goal.Block(0, 65, 0), PathRules.FREE, 16, SearchConfig.defaults());
					boolean dugStorageFloor = res.steps().stream()
						.flatMap(s -> s.changes().stream())
						.anyMatch(c -> c.kind() == PathStep.BlockChange.ChangeKind.BREAK
							&& c.x() >= -2 && c.x() <= 2 && c.z() >= -2 && c.z() <= 2 && c.y() >= 62 && c.y() <= 64);
					System.out.printf(Locale.ROOT,
						"[exp3-collapse] stocked=%s collapsed=%d status=%s phase=%d p1stop=%-16s exp=%-5d len=%-3d brk=%d plc=%d cost=%.1f dugStorageFloor=%s%n",
						stocked, collapsed, res.status(), res.phase(), String.valueOf(res.phase1StopReason()),
						res.stats().expandedNodes(), res.steps().size(), res.breakCount(), res.placeCount(), res.totalCost(), dugStorageFloor);
					assertEquals(SearchResult.Status.REACHED, res.status());
					if (stocked) {
						assertEquals(false, dugStorageFloor, "儲藏室裡有箱子，不挖穿它的地板(collapsed=" + collapsed + ")");
						assertEquals(collapsed, res.breakCount(), "只清掉落石並接回原礦道");
					} else {
						// 空房間照價錢選：清 4 格落石再繞 60 格回去，比挖穿 3 格地板、在挖開的豎井裡墊上去貴；落石少時清落石便宜
						assertEquals(collapsed == 4, dugStorageFloor, "空房間：往上挖穿只在比繞回去便宜時選(collapsed=" + collapsed + ")");
					}
				} finally {
					FakeClient.release();
				}
			}
		}
	}

	// ---- 成對場景驗收 ----

	@Test
	void pairedScenariosPreserveNormalPassagesAndShapeAppropriately() {
		checkDoorRoute(15);
		checkDoorRoute(16);
		checkIslandBridge();
	}

	private static void checkDoorRoute(int doorZ) {
		// 1. 基地入口有門(走門多走一段，牆是天然石頭且守門員放行) -> 走門、0 挖 0 放
		TaskHarness h1 = new TaskHarness();
		FakeClient fc1 = new FakeClient(h1);
		try {
			fc1.floor(-2, -2, 20, 20, 63, Blocks.STONE);
			// 天然石牆隔開起點 (0,64,0) 與目標 (4,64,0)，牆高 3 格，木門在區塊邊界的任一側
			for (int z = -2; z <= 18; z++) {
				for (int y = 64; y <= 66; y++) {
					fc1.block(new BlockPos(2, y, z), Blocks.STONE);
				}
			}
			// 屋頂封住防止墊高翻牆
			for (int x = -2; x <= 6; x++) {
				for (int z = -2; z <= 18; z++) fc1.block(new BlockPos(x, 67, z), Blocks.STONE);
			}
			BlockState doorLower = Blocks.OAK_DOOR.defaultBlockState()
				.setValue(DoorBlock.FACING, Direction.EAST).setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
			fc1.block(new BlockPos(2, 64, doorZ), doorLower);
			fc1.block(new BlockPos(2, 65, doorZ), doorLower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));

			fc1.give(0, Items.IRON_PICKAXE, 1);
			PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false,
				(x, y, z, st) -> true, List.of(), Map.of(), List.of(), false);
			NavWindow win = new NavWindow(fc1.level, policy, null, CellClassifier.snapshotTools(fc1.player), Map.of());
			SearchResult res = RouteSearch.find(win, 0, 64, 0, new Goal.Block(4, 64, 0), PathRules.FREE, 16, SearchConfig.defaults());
			assertEquals(SearchResult.Status.REACHED, res.status());
			assertEquals(0, res.breakCount(), "基地有門時不得挖天然石牆");
			assertTrue(res.steps().stream().anyMatch(s -> s.toX() == 2 && s.toZ() == doorZ), "應通過木門");
			assertEquals(0, res.placeCount(), "基地有門時不得墊腳");

			// 同一座基地縮小預算或卸載門口區塊 -> 絕不改挖牆：預算不夠時回報預算用完
			SearchResult tinyBudget = RouteSearch.find(win, 0, 64, 0, new Goal.Block(4, 64, 0), PathRules.FREE, 16,
				SearchConfig.defaults().withBudget(30, 30));
			assertEquals(SearchResult.Status.BUDGET_EXHAUSTED, tinyBudget.status());
			assertEquals(0, tinyBudget.breakCount());
			assertEquals(0, tinyBudget.placeCount());

			fc1.unload(new BlockPos(2, 64, 16));
			NavWindow winUnloaded = new NavWindow(fc1.level, policy, null, CellClassifier.snapshotTools(fc1.player), Map.of());
			assertTrue(winUnloaded.cell(0, 64, 0).isKnown() && winUnloaded.cell(4, 64, 0).isKnown());
			assertEquals(doorZ == 16 ? Cell.StateKind.UNLOADED : Cell.StateKind.KNOWN, winUnloaded.cell(2, 64, doorZ).state());
			SearchResult unloaded = RouteSearch.find(winUnloaded, 0, 64, 0, new Goal.Block(4, 64, 0), PathRules.FREE, 16, SearchConfig.defaults());
			if (doorZ == 16) {
				assertTrue(unloaded.stats().rejectedUnloaded() > 0);
				assertTrue(unloaded.steps().stream().noneMatch(s -> s.toX() == 2 && s.toZ() == doorZ));
			} else {
				assertEquals(SearchResult.Status.REACHED, unloaded.status());
			}
			assertEquals(0, unloaded.breakCount(), "卸載後不得改挖牆，doorZ=" + doorZ + " " + unloaded.status());
		} finally {
			FakeClient.release();
		}
	}

	private static void checkIslandBridge() {
		// 2. 終界兩島之間無通道：材料夠才搭橋，材料不夠報 MISSING_MATERIALS 且 0 動作
		TaskHarness h2 = new TaskHarness();
		FakeClient fc2 = new FakeClient(h2);
		try {
			fc2.floor(-2, -2, 0, 2, 63, Blocks.END_STONE);
			fc2.floor(5, -2, 7, 2, 63, Blocks.END_STONE); // 4 格虛空 x=1..4
			PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false,
				(x, y, z, st) -> true, List.of(), Map.of(), List.of(), false);
			NavWindow win = new NavWindow(fc2.level, policy, null, CellClassifier::handBreakTicks, Map.of());

			SearchResult enough = RouteSearch.find(win, 0, 64, 0, new Goal.Block(5, 64, 0), PathRules.FREE, 5, SearchConfig.defaults());
			assertEquals(SearchResult.Status.REACHED, enough.status());
			assertEquals(4, enough.placeCount());

			SearchResult shortMat = RouteSearch.find(win, 0, 64, 0, new Goal.Block(5, 64, 0), PathRules.FREE, 3, SearchConfig.defaults());
			assertEquals(SearchResult.Status.MISSING_MATERIALS, shortMat.status());
			assertTrue(shortMat.steps().isEmpty());
		} finally {
			FakeClient.release();
		}
	}

	// ---- 場景建構輔助 ----

	/**
	 * 建置「礦坑在 (0,60,0)，儲藏室在正上方 (0,65,0)」：
	 * 中間隔著 2 格厚天然石頭頂板(y=62..64)；暢通的礦道往東走 {@code len/2} 格、上樓梯 5 格再折返進門到儲藏室。
	 * {@code collapsedBlocks} > 0 時在礦道中段放落石阻塞(1=1格, 2=2格高封死, 4=2深x2高封死)。
	 */
	private static void buildMineAndStorage(FakeClient fc, int totalTunnelLen, int collapsedBlocks) {
		int half = Math.max(10, totalTunnelLen / 2);
		// 礦道底層地板 y=59，通道 y=60..61，實心天然石頂 y=62..64，儲藏室在 y=65..67
		for (int x = -2; x <= half + 6; x++) {
			for (int z = -2; z <= 3; z++) {
				for (int y = 59; y <= 68; y++) {
					fc.block(new BlockPos(x, y, z), Blocks.STONE);
				}
			}
		}
		// 挖空下層礦道 (x=0..half, y=60..61, z=0)；樓梯口 (half, 62, 0) 留標準 3 格淨空
		for (int x = 0; x <= half; x++) {
			fc.block(new BlockPos(x, 60, 0), Blocks.AIR);
			fc.block(new BlockPos(x, 61, 0), Blocks.AIR);
		}
		fc.block(new BlockPos(half, 62, 0), Blocks.AIR);
		// 東端樓梯從 y=60 爬升至 y=65 (x = half+1 .. half+5, z=0)
		BlockState stairEast = Blocks.COBBLESTONE_STAIRS.defaultBlockState()
			.setValue(StairBlock.FACING, Direction.EAST).setValue(StairBlock.HALF, Half.BOTTOM);
		for (int step = 0; step < 5; step++) {
			int sx = half + 1 + step;
			int sy = 60 + step;
			fc.block(new BlockPos(sx, sy, 0), stairEast);
			for (int clear = 1; clear <= 3; clear++) {
				fc.block(new BlockPos(sx, sy + clear, 0), Blocks.AIR);
			}
		}
		// 上層連接走廊回到 (0, 65, 0) (x = 0..half+5, y=65..66, z=0..1)
		for (int x = 0; x <= half + 5; x++) {
			fc.block(new BlockPos(x, 65, 1), Blocks.AIR);
			fc.block(new BlockPos(x, 66, 1), Blocks.AIR);
		}
		// 東端轉角從 z=0 接到 z=1
		fc.block(new BlockPos(half + 5, 65, 0), Blocks.AIR);
		fc.block(new BlockPos(half + 5, 66, 0), Blocks.AIR);
		// 西端儲藏室 (x=-1..1, y=65..66, z=-1..1)，門在 (1,65..66,1)
		for (int x = -1; x <= 1; x++) {
			for (int z = -1; z <= 1; z++) {
				fc.block(new BlockPos(x, 65, z), Blocks.AIR);
				fc.block(new BlockPos(x, 66, z), Blocks.AIR);
			}
		}
		BlockState door = Blocks.OAK_DOOR.defaultBlockState()
			.setValue(DoorBlock.FACING, Direction.WEST).setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
		fc.block(new BlockPos(2, 65, 1), door);
		fc.block(new BlockPos(2, 66, 1), door.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));

		// 中段坍塌(x = half/2)
		int mid = half / 2;
		if (collapsedBlocks >= 1) fc.block(new BlockPos(mid, 60, 0), Blocks.GRAVEL);
		if (collapsedBlocks >= 2) fc.block(new BlockPos(mid, 61, 0), Blocks.GRAVEL);
		if (collapsedBlocks >= 4) {
			fc.block(new BlockPos(mid + 1, 60, 0), Blocks.GRAVEL);
			fc.block(new BlockPos(mid + 1, 61, 0), Blocks.GRAVEL);
		}
	}

	/** 隔壁洞穴的礦：(0,64,0) 到 (5,64,0) 中間 x=2..3 是天然石壁；detour < 0 封死，> 0 留地面繞路。 */
	private static void buildAdjacentCaveOre(FakeClient fc, int detourLen) {
		int maxZ = detourLen < 0 ? 3 : detourLen / 2 + 2;
		fc.floor(-2, -2, 8, maxZ + 2, 63, Blocks.STONE);
		for (int z = -2; z <= maxZ + 2; z++) {
			for (int y = 64; y <= 67; y++) {
				fc.block(new BlockPos(2, y, z), Blocks.STONE);
				fc.block(new BlockPos(3, y, z), Blocks.STONE);
			}
		}
		if (detourLen < 0) {
			// 完全封死，只能挖穿 x=2..3
			for (int x = -2; x <= 8; x++) {
				for (int z = -2; z <= maxZ + 2; z++) {
					fc.block(new BlockPos(x, 67, z), Blocks.BEDROCK);
				}
			}
			for (int x = -2; x <= 8; x++) {
				for (int y = 64; y <= 66; y++) {
					fc.block(new BlockPos(x, y, -2), Blocks.BEDROCK);
					fc.block(new BlockPos(x, y, maxZ + 2), Blocks.BEDROCK);
				}
			}
		} else {
			// 在 z = detourLen / 2 開一個地面通道繞過石壁
			int opening = detourLen / 2;
			for (int x = 2; x <= 3; x++) {
				fc.block(new BlockPos(x, 64, opening), Blocks.AIR);
				fc.block(new BlockPos(x, 65, opening), Blocks.AIR);
			}
		}
	}

	private static SearchResult runSlopeScenario(boolean hasOverheadRoof, boolean caveWalls, SearchConfig cfg) {
		TaskHarness h = new TaskHarness();
		FakeClient fc = new FakeClient(h);
		try {
			fc.floor(0, -1, 6, 35, 63, Blocks.STONE);
			// 北側封死
			for (int x = 0; x <= 6; x++) {
				for (int y = 64; y <= 68; y++) fc.block(new BlockPos(x, y, -1), Blocks.BEDROCK);
			}
			// 高台 x=3..5, y=64；x=2 處 y=66 有一格泥土/石頭突出擋住跳上 (3,65,0)
			for (int z = 0; z <= 35; z++) {
				for (int x = 3; x <= 5; x++) fc.block(new BlockPos(x, 64, z), Blocks.DIRT);
			}
			fc.block(new BlockPos(2, 66, 0), Blocks.DIRT);
			// z=1..29 阻擋上坡，僅 z=30 留自然階梯
			for (int z = 1; z <= 29; z++) {
				for (int y = 64; y <= 67; y++) fc.block(new BlockPos(2, y, z), Blocks.BEDROCK);
			}
			if (hasOverheadRoof) {
				// 上方 y=69 架橋或洞穴頂板(保留相同通行淨空，但令 openSky=false)
				for (int x = 0; x <= 6; x++) {
					for (int z = -1; z <= 35; z++) fc.block(new BlockPos(x, 69, z), Blocks.STONE);
				}
			}
			if (caveWalls) {
				for (int z = -1; z <= 35; z++) {
					for (int y = 64; y <= 68; y++) fc.block(new BlockPos(0, y, z), Blocks.STONE);
				}
			}
			fc.give(0, Items.IRON_SHOVEL, 1);
			PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false,
				(x, y, z, st) -> true, List.of(), Map.of(), List.of(), false);
			NavWindow win = new NavWindow(fc.level, policy, null, CellClassifier.snapshotTools(fc.player), Map.of());
			return RouteSearch.find(win, 2, 64, 0, new Goal.Block(4, 65, 0), PathRules.FREE, 0, cfg);
		} finally {
			FakeClient.release();
		}
	}

	private static SearchResult runIndoorLowWallScenario(SearchConfig cfg) {
		TaskHarness h = new TaskHarness();
		FakeClient fc = new FakeClient(h);
		try {
			fc.floor(0, -1, 6, 30, 63, Blocks.STONE);
			// 封閉屋頂(室內，openSky = false)
			for (int x = 0; x <= 6; x++) {
				for (int z = -1; z <= 30; z++) fc.block(new BlockPos(x, 67, z), Blocks.OAK_PLANKS);
			}
			// 北側封死
			for (int x = 0; x <= 6; x++) {
				for (int y = 64; y <= 66; y++) fc.block(new BlockPos(x, y, -1), Blocks.BEDROCK);
			}
			// 室內天然材質矮牆/櫃台(x=2, y=64 單格高，上面是 65 空氣 + 66 整格拱門或空間，人要從 z=25 走道繞過去)
			for (int z = 0; z <= 24; z++) {
				fc.block(new BlockPos(2, 64, z), Blocks.STONE);
				fc.block(new BlockPos(2, 66, z), Blocks.STONE); // 僅 y=65 空 1 格(櫃台窗戶)，不能跳上去但削掉 y=64 就能走過
			}
			fc.give(0, Items.IRON_PICKAXE, 1);
			PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false,
				(x, y, z, st) -> true, List.of(), Map.of(), List.of(), false);
			NavWindow win = new NavWindow(fc.level, policy, null, CellClassifier.snapshotTools(fc.player), Map.of());
			return RouteSearch.find(win, 1, 64, 0, new Goal.Block(3, 64, 0), PathRules.FREE, 0, cfg);
		} finally {
			FakeClient.release();
		}
	}

	private static void runSimpleWarmup() {
		TaskHarness h = new TaskHarness();
		FakeClient fc = new FakeClient(h);
		try {
			fc.floor(0, 0, 20, 20, 63, Blocks.STONE);
			for (int z = 0; z <= 20; z++) {
				for (int y = 64; y <= 66; y++) fc.block(new BlockPos(10, y, z), Blocks.DIRT);
			}
			fc.give(0, Items.IRON_SHOVEL, 1);
			PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false,
				(x, y, z, st) -> true, List.of(), Map.of(), List.of(), false);
			for (int i = 0; i < 3; i++) {
				NavWindow win = new NavWindow(fc.level, policy, null, CellClassifier.snapshotTools(fc.player), Map.of());
				RouteSearch.find(win, 0, 64, 10, new Goal.Block(20, 64, 10), PathRules.FREE, 8, SearchConfig.defaults());
			}
		} finally {
			FakeClient.release();
		}
	}

	/** 專案裁切地圖的邊界視窗：裁切外回傳 UNLOADED(不補成空氣)。 */
	private static NavGrid boundedGrid(NavWindow win, StructureMap map) {
		int minX = map.origin().getX(), minY = map.origin().getY(), minZ = map.origin().getZ();
		int maxX = minX + map.size().getX() - 1;
		int maxY = minY + map.size().getY() - 1;
		int maxZ = minZ + map.size().getZ() - 1;
		return new NavGrid() {
			private boolean inBounds(int x, int y, int z) {
				return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
			}

			@Override
			public Cell cell(int x, int y, int z) {
				return inBounds(x, y, z) ? win.cell(x, y, z) : Cell.UNLOADED;
			}

			@Override
			public boolean canBreak(int x, int y, int z) {
				return inBounds(x, y, z) && win.canBreak(x, y, z);
			}

			@Override
			public boolean canPlace(int x, int y, int z) {
				return inBounds(x, y, z) && win.canPlace(x, y, z);
			}

			@Override
			public double dangerMultiplier(int x, int y, int z) {
				return inBounds(x, y, z) ? win.dangerMultiplier(x, y, z) : 1.0;
			}

			@Override
			public boolean breathBlocked(int ax, int ay, int az, int bx, int by, int bz) {
				return win.breathBlocked(ax, ay, az, bx, by, bz);
			}

			@Override
			public double transientPenalty(int x, int y, int z) {
				return win.transientPenalty(x, y, z);
			}

			@Override
			public boolean hasPressurePlate(int x, int y, int z) {
				return inBounds(x, y, z) && win.hasPressurePlate(x, y, z);
			}

			@Override
			public boolean hasIronDoorSwitch(int fromX, int fromY, int fromZ, int doorX, int doorY, int doorZ) {
				return inBounds(doorX, doorY, doorZ) && win.hasIronDoorSwitch(fromX, fromY, fromZ, doorX, doorY, doorZ);
			}
		};
	}

	private static void loadMapIntoFakeClient(FakeClient fc, StructureMap map) {
		for (var e : map.blocks().entrySet()) {
			fc.block(e.getKey(), e.getValue());
		}
		// 裁切範圍外的相鄰區塊標為未載入(裁切外是未知，不補成空氣)
		int minCx = map.origin().getX() >> 4;
		int maxCx = (map.origin().getX() + map.size().getX() - 1) >> 4;
		int minCz = map.origin().getZ() >> 4;
		int maxCz = (map.origin().getZ() + map.size().getZ() - 1) >> 4;
		for (int cx = minCx - 2; cx <= maxCx + 2; cx++) {
			for (int cz = minCz - 2; cz <= maxCz + 2; cz++) {
				if (cx < minCx || cx > maxCx || cz < minCz || cz > maxCz) {
					fc.unload(new BlockPos(cx << 4, map.origin().getY(), cz << 4));
				}
			}
		}
	}

	private static BlockPos readPos(JsonArray arr) {
		return new BlockPos(arr.get(0).getAsInt(), arr.get(1).getAsInt(), arr.get(2).getAsInt());
	}

	private static PathRules readRules(JsonObject o) {
		if (o == null) return PathRules.FREE;
		return new PathRules(
			o.get("breaks").getAsBoolean(),
			o.get("places").getAsBoolean(),
			o.get("sprints").getAsBoolean(),
			o.get("maxFall").getAsInt(),
			o.get("cheapScaffold").getAsBoolean(),
			o.get("portals").getAsBoolean(),
			false,
			PathRules.FREE.closesDoors(),
			false,
			false);
	}
}
