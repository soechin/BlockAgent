package blockagent.game.nav;

import blockagent.Vanilla;
import blockagent.core.StuckPolicy;
import blockagent.core.combat.DragonPolicy;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.core.nav.SearchDump;
import blockagent.core.nav.SearchResult;
import blockagent.core.world.Hazards;
import blockagent.game.scan.DangerZones;
import blockagent.fake.FakeClient;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 離線執行器的搜尋與重算(共用 {@link FakeClient} 真實原版碰撞與 {@code FakeWalking} 按鍵物理)：前瞻範圍外的龍息與燃燒代價、
 * 預算用完時先靠近、長牆後的移動目標、換目標丟掉舊搜尋、威脅區移動時重算、跨多個 tick 的搜尋。
 */
class OwnNavSearchTest {
	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	private static PathPolicy walkOnlyPolicy(Map<BlockPos, Double> burnCosts, List<DragonPolicy.Cloud> clouds) {
		return new PathPolicy(PathRules.FREE.walkOnly(), (_, _, _) -> false, (_, _, _, _) -> false,
			List.of(), burnCosts, clouds, false);
	}

	private static PathPolicy walkOnlyPolicy(boolean approach) {
		return new PathPolicy(PathRules.FREE.walkOnly().approach(approach), (_, _, _) -> false, (_, _, _, _) -> false,
			List.of(), Map.of(), List.of(), false);
	}

	/**
	 * 人記著站在地上，腳下與碰撞箱底下卻都沒有站得住的格子，正下方那格站得住(堡壘驗收第 2 條走下台階時：搜尋從底下是
	 * 空氣的那一格起算，那一格展不出任何一步，只展開起點就說無路，開路停在半路回報走不通)：從正下方那格起算，照常走到。
	 */
	@Test
	void aStartWithNothingUnderfootIsTakenFromTheCellBelow() {
		try (NavRig r = new NavRig()) {
			r.fc.floor(-2, -8, 14, 8, 63, Blocks.STONE);
			r.fc.standAt(0.5, 65.5, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(10, 64, 0));
			for (int i = 0; i < 200 && r.nav.state().active(); i++) r.stepOneTick();
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
		}
	}

	/**
	 * 開路排路在遊戲主執行緒上同步排完：nav_search 紀錄帶這次排路花的毫秒數({@code plan_ms}，牆上時間)；
	 * 一般的搜尋分次推進，看 {@code wait} 的 tick 數，不帶 {@code plan_ms}。
	 */
	@Test
	void aRoadPlanLogsItsMillisecondsAndAnOrdinarySearchDoesNot(@TempDir Path dir) throws IOException {
		try (NavRig r = new NavRig()) {
			r.h.kit.log.open(dir);
			r.fc.floor(-2, -8, 24, 8, 63, Blocks.STONE);
			r.fc.standAt(0.5, 64.0, 0.5);
			// 每讀一次時鐘過 7 毫秒：排路前後各讀一次
			long[] nanos = {0};
			r.nav.setWallClock(() -> nanos[0] += 7_000_000L);
			r.policyRef.set(new PathPolicy(PathRules.FREE.builds(true).fallAtMost(1), (_, _, _) -> false, (_, _, _, _) -> false,
				List.of(), Map.of(), List.of(), false));
			Walk road = r.walks.open();
			r.startAsTask(road, new Goal.Road(0, 64, 0, 20, null, 0));
			for (int i = 0; i < 400 && r.nav.state().active(); i++) r.stepOneTick();
			assertEquals(NavOutcome.Reason.ARRIVED, road.outcome().reason(), road.outcome().toString());

			r.policyRef.set(walkOnlyPolicy(false));
			Walk back = r.walks.open();
			r.startAsTask(back, new Goal.Block(0, 64, 0));
			for (int i = 0; i < 400 && r.nav.state().active(); i++) r.stepOneTick();
			assertEquals(NavOutcome.Reason.ARRIVED, back.outcome().reason(), back.outcome().toString());

			List<String> searches = Files.readAllLines(r.h.kit.log.file()).stream().filter(l -> l.contains("\"nav_search\""))
				.map(l -> com.google.gson.JsonParser.parseString(l).getAsJsonObject().get("result").getAsString()).toList();
			List<String> roads = searches.stream().filter(l -> l.contains("road 0,64,0>")).toList();
			assertFalse(roads.isEmpty(), "開路有 nav_search 紀錄：" + searches);
			assertTrue(roads.stream().allMatch(l -> l.contains(" plan_ms=7")), "開路的紀錄帶排路毫秒數：" + roads);
			List<String> walks = searches.stream().filter(l -> !l.contains("road 0,64,0>")).toList();
			assertFalse(walks.isEmpty(), "走回起點有 nav_search 紀錄：" + searches);
			assertTrue(walks.stream().noneMatch(l -> l.contains("plan_ms=")), "一般的搜尋不帶排路毫秒數：" + walks);
		}
	}

	@Test
	void breathCloudBeyondLookaheadIsAvoidedOnceThePlayerGetsNear() {
		try (NavRig r = new NavRig()) {
			r.fc.floor(-2, -8, 34, 8, 63, Blocks.STONE);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(30, 64, 0));
			for (int i = 0; i < 8; i++) r.stepOneTick();
			assertTrue(r.fc.player.getX() < 4.0, "還在起點附近：x=" + r.fc.player.getX());

			// 路走到一半才出現龍息雲，落在前方十幾步之外；之後政策不再變
			List<DragonPolicy.Cloud> clouds = List.of(new DragonPolicy.Cloud(20.5, 64.0, 0.5, 3.0));
			r.policyRef.set(walkOnlyPolicy(Map.of(), clouds));
			double closest = Double.POSITIVE_INFINITY;
			for (int i = 0; i < 400 && r.nav.state().active(); i++) {
				r.stepOneTick();
				closest = Math.min(closest, Hazards.breathEdge(r.fc.player.getX(), r.fc.player.getY(), r.fc.player.getZ(), clouds));
			}

			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			assertTrue(closest > 0, "人不該走進龍息雲，離雲邊最近 " + closest);
		}
	}

	@Test
	void burnCostAddedBeyondLookaheadIsAvoidedOnceThePlayerGetsNear() {
		try (NavRig r = new NavRig()) {
			r.fc.floor(-2, -8, 34, 8, 63, Blocks.STONE);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(30, 64, 0));
			for (int i = 0; i < 8; i++) r.stepOneTick();

			// 直線上十幾步之外的一格變成貼著火的落腳格；之後政策不再變
			BlockPos hot = new BlockPos(20, 64, 0);
			r.policyRef.set(walkOnlyPolicy(Map.of(hot, 10.0), List.of()));
			boolean steppedOnHot = false;
			for (int i = 0; i < 400 && r.nav.state().active(); i++) {
				r.stepOneTick();
				steppedOnHot |= r.fc.player.blockPosition().equals(hot);
			}

			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			assertFalse(steppedOnHot, "走近後要重算，繞開貼著火的那一格");
		}
	}

	/** 一大片平地，x ≥ 100 是三格高、沒有坡道的高台，寬到搜尋預算內繞不完也查不完。 */
	private static void plateauAcrossTheField(FakeClient fc) {
		fc.floor(-10, -75, 150, 75, 63, Blocks.STONE);
		for (int x = 100; x <= 150; x++) {
			for (int z = -75; z <= 75; z++) {
				for (int y = 64; y <= 66; y++) fc.block(new BlockPos(x, y, z), Blocks.STONE);
			}
		}
	}

	/** 准許先靠近的一趟：算不出完整路線時先走到高台腳下，之後照實回報預算用完；靠近不算抵達，也不來回走。 */
	@Test
	void approachWalksCloserThenReportsTheBudgetRanOut() {
		try (NavRig r = new NavRig()) {
			plateauAcrossTheField(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			r.policyRef.set(walkOnlyPolicy(true));
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(105, 67, 0));
			int firstMoveTick = -1;
			double farthest = 0.0;
			for (int i = 0; i < 2000 && r.nav.state().active(); i++) {
				r.stepOneTick();
				if (firstMoveTick < 0 && r.fc.player.getX() > 1.5) firstMoveTick = i + 1;
				farthest = Math.max(farthest, r.fc.player.getX());
			}
			System.out.printf(Locale.ROOT, "[approach] first_move_tick=%d end_x=%.1f routes=%d outcome=%s%n",
				firstMoveTick, r.fc.player.getX(), r.nav.routesAdopted(), walk.outcome());

			assertFalse(r.nav.state().active(), "要有結論");
			assertEquals(NavOutcome.Reason.BUDGET_EXHAUSTED, walk.outcome().reason(), walk.outcome().toString());
			assertEquals(1, r.nav.routesAdopted(), "只靠近一次，不來回走");
			assertTrue(r.fc.player.getX() > 97.0, "要走到高台腳下：x=" + r.fc.player.getX());
			assertEquals(r.fc.player.getX(), farthest, 1.0, "停在走到的最近處，沒有折返");
			assertTrue(firstMoveTick > 0 && firstMoveTick < StuckPolicy.Category.WALK.ticks(), "踏出第一步前等了 " + firstMoveTick + " tick");
		}
	}

	/** 沒有准許先靠近的一趟：同一張地圖，預算用完就停在原地。 */
	@Test
	void withoutApproachTheWalkStopsWhereItIs() {
		try (NavRig r = new NavRig()) {
			plateauAcrossTheField(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			r.policyRef.set(walkOnlyPolicy(false));
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(105, 67, 0));
			r.runUntilDone(400);

			assertEquals(NavOutcome.Reason.BUDGET_EXHAUSTED, walk.outcome().reason(), walk.outcome().toString());
			assertEquals(0, r.nav.routesAdopted());
			assertTrue(r.fc.player.getX() < 1.5, "沒有路線就不動：x=" + r.fc.player.getX());
		}
	}

	/** 一道 241 格長、兩格高的牆擋在正前方：繞過去的搜尋要算 5 tick 以上。 */
	private static void wallAcross241(FakeClient fc) {
		fc.floor(-2, -126, 24, 126, 63, Blocks.STONE);
		for (int z = -120; z <= 120; z++) {
			fc.block(new BlockPos(10, 64, z), Blocks.STONE);
			fc.block(new BlockPos(10, 65, z), Blocks.STONE);
		}
	}

	/**
	 * 任務身分追會動的對象時，對象每換一格、最快每 {@link Walk#REPATH_TICKS} tick 就重新下達目標。
	 * 繞過這道牆的搜尋要算超過 5 tick：進行中的搜尋不跟著丟掉，算出來的路線也不是走幾個 tick 就丟掉重算，人照樣繞到牆後。
	 */
	@Test
	void movingTargetBehindALongWallIsStillReached() {
		try (NavRig r = new NavRig()) {
			wallAcross241(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(16, 64, 0));
			int firstRouteTick = -1;
			for (int i = 1; i <= 200 && firstRouteTick < 0; i++) {
				r.stepOneTick();
				if (r.nav.routesAdopted() > 0) firstRouteTick = i;
			}
			System.out.printf(Locale.ROOT, "[moving-target] static target: first route at tick %d%n", firstRouteTick);
			assertTrue(firstRouteTick > Walk.REPATH_TICKS, "前提：不動的對象要算超過 5 tick 才有路線：" + firstRouteTick);
		}
		try (NavRig r = new NavRig()) {
			wallAcross241(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			int ticks = 0;
			for (; ticks < 3000 && (ticks == 0 || r.nav.state().active()); ticks++) {
				if (ticks % Walk.REPATH_TICKS == 0) {
					r.startAsTask(walk, new Goal.Block(16, 64, (ticks / Walk.REPATH_TICKS) % 2));
				}
				r.stepOneTick();
			}
			System.out.printf(Locale.ROOT, "[moving-target] moving target: ticks=%d routes=%d pos=(%.2f,%.2f) out=%s%n",
				ticks, r.nav.routesAdopted(), r.fc.player.getX(), r.fc.player.getZ(), walk.outcome());
			assertNotNull(walk.outcome(), "對象在牆後每 5 tick 換一格，人也要繞得過去：x=" + r.fc.player.getX());
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			assertTrue(r.fc.player.getX() > 15.0, "人到了牆後：x=" + r.fc.player.getX());
			// 繞牆那一條路線照走到底，只有靠近對象之後才為它挪的那一格重算；每 5 tick 重算一次的話會是幾百條
			assertTrue(r.nav.routesAdopted() <= 10, "採用了 " + r.nav.routesAdopted() + " 條路線");
		}
	}

	/** 同一個任務把目標換到別的方向：算到一半的結果不採用、走到一半的路線不照走，立刻照新目標算。 */
	@Test
	void sameTaskTurningElsewhereDropsTheStaleSearchAndRoute() {
		// 搜尋還在算的時候換目標：舊目標的結果算出來也不走
		try (NavRig r = new NavRig()) {
			wallAcross241(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(16, 64, 0));
			r.stepOneTick();
			r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：換目標時搜尋還沒算完");
			r.startAsTask(walk, new Goal.Block(0, 64, -40));
			int ticks = r.runUntilDone(600);
			assertNotNull(walk.outcome(), "ticks=" + ticks);
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			assertEquals(new BlockPos(0, 64, -40), r.nav.feet());
			assertEquals(1, r.nav.routesAdopted(), "往牆後那條過期的路線不該被採用");
		}
		// 繞牆的路走到一半，目標換回起點：不把繞牆的路走完
		try (NavRig r = new NavRig()) {
			wallAcross241(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(16, 64, 0));
			for (int i = 0; i < 400 && Math.abs(r.fc.player.getZ()) < 12.0; i++) r.stepOneTick();
			assertTrue(Math.abs(r.fc.player.getZ()) >= 12.0, "前提：已經沿著牆走出去一段：z=" + r.fc.player.getZ());
			r.startAsTask(walk, new Goal.Block(0, 64, 0));
			int ticks = r.runUntilDone(200);
			assertNotNull(walk.outcome(), "200 tick 內要走回起點(繞牆的路還剩一千多 tick)：ticks=" + ticks);
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			assertEquals(new BlockPos(0, 64, 0), r.nav.feet());
		}
	}

	/** 路線不到 8 步：採用之後怪物的威脅圈才移到路上，走完第一步就要重算，不能照原路走進去。 */
	@Test
	void shortRouteReplansWhenAThreatZoneMovesOntoIt() {
		try (NavRig r = new NavRig()) {
			r.fc.floor(-2, -6, 10, 6, 63, Blocks.STONE);
			r.fc.standAt(0.5, 64.0, 0.5);
			r.policyRef.set(walkOnlyPolicy(false));
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(6, 64, 0));
			for (int i = 0; i < 40 && r.fc.player.getX() < 1.6; i++) r.stepOneTick();
			assertEquals(1, r.nav.routesAdopted(), "前提：第一條路線走完第一步，還沒重算過");
			assertTrue(r.nav.state().active(), "前提：還在路上");

			r.policyRef.set(new PathPolicy(PathRules.FREE.walkOnly(), (_, _, _) -> false, (_, _, _, _) -> false,
				List.of(new DangerZones.Zone(7, new BlockPos(4, 64, 0), 1, "zombie", "overworld", Long.MAX_VALUE)),
				Map.of(), List.of(), false));
			for (int i = 0; i < 3; i++) r.stepOneTick();
			assertEquals(2, r.nav.routesAdopted(), "威脅圈蓋到前方的路，要重算一條");

			int ticks = r.runUntilDone(200);
			assertNotNull(walk.outcome(), "ticks=" + ticks);
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
		}
	}

	/** 一道長牆擋在起點與終點之間：繞過去的搜尋要展開的節點超過一個 tick 的配額。 */
	private static void longWallDetour(FakeClient fc) {
		fc.floor(-2, -30, 24, 30, 63, Blocks.STONE);
		for (int z = -28; z <= 28; z++) {
			fc.block(new BlockPos(10, 64, z), Blocks.STONE);
			fc.block(new BlockPos(10, 65, z), Blocks.STONE);
		}
	}

	@Test
	void searchSpanningSeveralTicksFinishesWhileBreathCloudKeepsGrowing() {
		try (NavRig r = new NavRig()) {
			longWallDetour(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(20, 64, 0));
			r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：這次搜尋一個 tick 算不完");

			// 遠處的龍息雲每個 tick 變大一點，從頭到尾不擋路
			for (int i = 0; i < 1500 && r.nav.state().active(); i++) {
				r.policyRef.set(walkOnlyPolicy(Map.of(),
					List.of(new DragonPolicy.Cloud(-40.5, 64.0, 0.5, 3.0 + i * 0.005))));
				r.stepOneTick();
			}

			assertNotNull(walk.outcome(), "雲每個 tick 都在變，搜尋不能每個 tick 從頭來：x=" + r.fc.player.getX());
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
		}
	}

	@Test
	void routeKeepsMovingWhileThreatZonesKeepShifting() {
		try (NavRig r = new NavRig()) {
			longWallDetour(r.fc);
			// 起點在一格寬的走廊裡：頭幾步只有一種走法，繞不開威脅圈
			for (int x = -1; x <= 6; x++) {
				for (int y = 64; y <= 65; y++) {
					r.fc.block(new BlockPos(x, y, -1), Blocks.STONE);
					r.fc.block(new BlockPos(x, y, 1), Blocks.STONE);
				}
			}
			r.fc.block(new BlockPos(-1, 64, 0), Blocks.STONE);
			r.fc.block(new BlockPos(-1, 65, 0), Blocks.STONE);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(20, 64, 0));
			r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：這次搜尋一個 tick 算不完");

			// 威脅圈每個 tick 換到走廊裡的另一格：算路那一刻沒蓋到的格子，算完時多半已經蓋到
			for (int i = 0; i < 1500 && r.nav.state().active(); i++) {
				BlockPos center = new BlockPos(2 + i % 3, 64, 0);
				r.policyRef.set(new PathPolicy(PathRules.FREE.walkOnly(), (_, _, _) -> false, (_, _, _, _) -> false,
					List.of(new DangerZones.Zone(7, center, 0, "zombie", "overworld", Long.MAX_VALUE)),
					Map.of(), List.of(), false));
				r.stepOneTick();
			}

			assertNotNull(walk.outcome(), "成本一直在變，也不能一直重算而原地不動：x=" + r.fc.player.getX());
			assertEquals(NavOutcome.Reason.ARRIVED, walk.outcome().reason(), walk.outcome().toString());
			// 威脅圈只落在 x=2–4：人從 x=0 走到 x=4 是四步，每走完一步最多重算一次，加上第一條路線
			assertTrue(r.nav.routesAdopted() <= 5, "每條路線至少要走完一步才再因成本重算，採用了 " + r.nav.routesAdopted() + " 條");
		}
	}

	@Test
	void partialPathsMayNotStopBesideBreathOrFire() {
		try (NavRig r = new NavRig()) {
			r.fc.floor(-2, -2, 20, 2, 63, Blocks.STONE);
			PathPolicy policy = walkOnlyPolicy(Map.of(new BlockPos(3, 64, 0), 10.0),
				List.of(new DragonPolicy.Cloud(10.5, 64.0, 0.5, 2.0)));
			NavWindow window = new NavWindow(r.fc.level, policy, r.h.kit.tracker,
				CellClassifier.snapshotTools(r.fc.player), Map.of());

			assertFalse(window.partialStopAllowed(3, 64, 0), "貼著火的落腳格");
			assertFalse(window.partialStopAllowed(13, 64, 0), "離雲邊 1 格，不到落腳要的 1.5 格");
			assertTrue(window.partialStopAllowed(15, 64, 0), "離雲邊 3 格");
			assertTrue(window.partialStopAllowed(0, 64, 0));
		}
	}

	@Test
	void searchBlockedByBreathReplaysToSameResult(@TempDir Path dir) throws IOException {
		try (NavRig r = new NavRig(new NavTrace(dir, Runnable::run))) {
			// 兩側是牆的走道，中段被龍息雲整個擋住
			r.fc.floor(-1, -1, 12, 1, 63, Blocks.STONE);
			for (int x = -1; x <= 12; x++) {
				for (int y = 64; y <= 65; y++) {
					r.fc.block(new BlockPos(x, y, -1), Blocks.STONE);
					r.fc.block(new BlockPos(x, y, 1), Blocks.STONE);
				}
			}
			for (int y = 64; y <= 65; y++) r.fc.block(new BlockPos(-1, y, 0), Blocks.STONE);
			r.policyRef.set(walkOnlyPolicy(Map.of(), List.of(new DragonPolicy.Cloud(6.5, 64.0, 0.5, 2.0))));
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(11, 64, 0));
			r.runUntilDone(60);
			assertEquals(NavOutcome.Reason.NO_PATH, walk.outcome().reason(), walk.outcome().toString());

			Path search;
			try (Stream<Path> listed = Files.list(dir)) {
				search = listed.filter(f -> f.getFileName().toString().endsWith(".search.json")).findFirst().orElseThrow();
			}
			String json = Files.readString(search);
			assertTrue(json.contains("\"breathBlocked\""), "傾印要記下被龍息擋住的移動");
			SearchDump.Snapshot snapshot = SearchDump.fromJson(json);
			SearchResult replayed = snapshot.replay();
			assertEquals(SearchResult.Status.NO_PATH, replayed.status(), "少了龍息的阻擋，離線會算出一條遊戲裡不存在的路");
			assertEquals(snapshot.expectedExpanded(), replayed.stats().expandedNodes());
		}
	}

	/** 兩道 241 格長牆夾住起點：左右牆後目標各自都要搜尋數個 tick 才能繞過。 */
	private static void twoLongWalls(FakeClient fc) {
		fc.floor(-24, -126, 24, 126, 63, Blocks.STONE);
		for (int z = -120; z <= 120; z++) {
			fc.block(new BlockPos(10, 64, z), Blocks.STONE);
			fc.block(new BlockPos(10, 65, z), Blocks.STONE);
			fc.block(new BlockPos(-10, 64, z), Blocks.STONE);
			fc.block(new BlockPos(-10, 65, z), Blocks.STONE);
		}
	}

	/**
	 * 搜尋期間連續把目標換到完全不同的方向：
	 * (A) 具座標的目標應立即捨棄不相關的舊搜尋並直接走到最新目標 (0, 64, 3)；
	 * (B) 非單點目標連續兩次算出對新目標沒用的結果時，不採用往錯方向繞牆的路線，再替最新的目標搜一次並走到；
	 * (C) 連最後那一次也在途中換了目標、結果仍然沒有用，才以路徑失效交還呼叫端。
	 */
	@Test
	void repeatedTargetSwitchesNeverAdoptStaleWrongDirectionRoute() {
		// 先量一次繞過單側長牆的搜尋需要幾個 tick，確保後續換目標都落在搜尋進行中
		int wallSearchTicks = -1;
		try (NavRig r = new NavRig()) {
			twoLongWalls(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(16, 64, 0));
			for (int i = 1; i <= 200 && wallSearchTicks < 0; i++) {
				r.stepOneTick();
				if (r.nav.routesAdopted() > 0) wallSearchTicks = i;
			}
			assertTrue(wallSearchTicks > Walk.REPATH_TICKS,
				"前提：繞長牆搜尋要超過 Walk.REPATH_TICKS tick：" + wallSearchTicks);
		}

		// (A) 依序下達三個目標：右牆後 → 左牆後 → 正前方三格 (0, 64, 3)
		try (NavRig r = new NavRig()) {
			twoLongWalls(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.Block(16, 64, 0));
			for (int i = 0; i < Walk.REPATH_TICKS; i++) r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：第一次換目標時搜尋尚未完成");

			r.startAsTask(walk, new Goal.Block(-16, 64, 0));
			for (int i = 0; i < Walk.REPATH_TICKS; i++) r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：第二次換目標時左牆搜尋尚未完成");

			r.startAsTask(walk, new Goal.Block(0, 64, 3));
			double maxAbsX = 0.0;
			double maxZ = 0.0;
			int ticks = 0;
			for (; ticks < 120 && r.nav.state().active(); ticks++) {
				r.stepOneTick();
				maxAbsX = Math.max(maxAbsX, Math.abs(r.fc.player.getX() - 0.5));
				maxZ = Math.max(maxZ, r.fc.player.getZ());
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[retarget-3-goals] ticks=%d routes=%d maxAbsX=%.2f maxZ=%.2f pos=(%.2f,%.2f) out=%s%n",
				ticks, r.nav.routesAdopted(), maxAbsX, maxZ, r.fc.player.getX(), r.fc.player.getZ(), out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "換成正前方三格後應直接抵達：" + out);
			assertEquals(new BlockPos(0, 64, 3), r.nav.feet());
			assertTrue(maxAbsX < 1.5 && maxZ <= 4.5,
				"絕不可走上往左牆繞路的過期路線：maxAbsX=" + maxAbsX + " maxZ=" + maxZ);
		}

		// (B) 用 Goal.AnyOf 讓進行中的搜尋留到算完，連續兩次算出對新目標沒用的結果：
		// 不採用往錯方向繞牆的路線，再替最新的目標搜最後一次，走到正前方三格
		try (NavRig r = new NavRig()) {
			twoLongWalls(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(16, 64, 0))));
			for (int i = 0; i < Walk.REPATH_TICKS; i++) r.stepOneTick();
			// 第 1 次換目標：右牆後 → 左牆後(右牆搜尋算完後會觸發第 1 次重搜)
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(-16, 64, 0))));
			// 多等 2 tick 確保第一次過期重搜已經啟動，第二次換目標才落在第二輪搜尋期間
			int waitUntilSecondSearch = wallSearchTicks - Walk.REPATH_TICKS + 2;
			for (int i = 0; i < waitUntilSecondSearch; i++) r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：右牆搜尋結果過期未採用，正重搜左牆");

			// 第 2 次換目標：左牆後 → 正前方三格 (0, 64, 3)
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(0, 64, 3))));
			double maxAbsX = 0.0;
			double maxZ = 0.0;
			int ticks = 0;
			for (; ticks < 120 && r.nav.state().active(); ticks++) {
				r.stepOneTick();
				maxAbsX = Math.max(maxAbsX, Math.abs(r.fc.player.getX() - 0.5));
				maxZ = Math.max(maxZ, r.fc.player.getZ());
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[retarget-latest-goal] ticks=%d routes=%d maxAbsX=%.2f maxZ=%.2f out=%s%n",
				ticks, r.nav.routesAdopted(), maxAbsX, maxZ, out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.ARRIVED, out.reason(), "最新的目標就在正前方三格，應該替它搜一次並走到：" + out);
			assertEquals(new BlockPos(0, 64, 3), r.nav.feet());
			assertEquals(1, r.nav.routesAdopted(), "只採用替最新目標算的那一條路線");
			assertTrue(maxAbsX < 1.5 && maxZ <= 4.5,
				"不可走上往左右牆繞路的過期路線：maxAbsX=" + maxAbsX + " maxZ=" + maxZ);
		}

		// (C) 替最新目標搜的最後一次途中目標又換、結果仍然沒有用：交還呼叫端，一步都不往錯的方向走
		try (NavRig r = new NavRig()) {
			twoLongWalls(r.fc);
			r.fc.standAt(0.5, 64.0, 0.5);
			Walk walk = r.walks.open();
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(16, 64, 0))));
			for (int i = 0; i < Walk.REPATH_TICKS; i++) r.stepOneTick();
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(-16, 64, 0))));
			for (int i = 0; i < wallSearchTicks - Walk.REPATH_TICKS + 2; i++) r.stepOneTick();
			// 第 2 次換目標：左牆後 → 又回到右牆後(左牆搜尋算完後觸發第 2 次、也是最後一次重搜)
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(16, 64, 0))));
			for (int i = 0; i < wallSearchTicks; i++) r.stepOneTick();
			assertEquals(0, r.nav.routesAdopted(), "前提：左牆搜尋結果過期未採用，正替右牆搜最後一次");

			// 第 3 次換目標落在最後一次搜尋途中
			r.startAsTask(walk, new Goal.AnyOf(List.of(new Goal.Block(0, 64, 3))));
			double maxAbsX = 0.0;
			double maxAbsZ = 0.0;
			int ticks = 0;
			for (; ticks < 120 && r.nav.state().active(); ticks++) {
				r.stepOneTick();
				maxAbsX = Math.max(maxAbsX, Math.abs(r.fc.player.getX() - 0.5));
				maxAbsZ = Math.max(maxAbsZ, Math.abs(r.fc.player.getZ() - 0.5));
			}
			NavOutcome out = walk.outcome();
			System.out.printf(Locale.ROOT, "[retarget-stale-cap] ticks=%d routes=%d maxAbsX=%.2f maxAbsZ=%.2f out=%s%n",
				ticks, r.nav.routesAdopted(), maxAbsX, maxAbsZ, out);
			assertNotNull(out);
			assertEquals(NavOutcome.Reason.PATH_INVALIDATED, out.reason(),
				"最後一次搜尋的結果對又換過的目標沒有用，應拒絕並交還呼叫端：" + out);
			assertEquals(0, r.nav.routesAdopted(), "不可採用朝舊目標繞牆的路線");
			assertTrue(maxAbsX < 1.0 && maxAbsZ < 1.0,
				"拒絕過期路線時不應朝錯誤方向移動：maxAbsX=" + maxAbsX + " maxAbsZ=" + maxAbsZ);
		}
	}
}
