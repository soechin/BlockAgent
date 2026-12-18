package blockagent.testkit.build;

import blockagent.core.nav.ActionRules;
import blockagent.core.nav.NavGrid;
import blockagent.core.nav.PathRules;
import blockagent.game.nav.NavWindow;
import blockagent.testkit.Screenshots;
import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.datafixers.util.Pair;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;

/**
 * 地獄門到真實的地獄堡壘開路(驗收用，只在點名時跑：{@code bin/verify cases nether_fortress_roads})。另一個點名才跑的情境把前三條路的地形存下來給離線重放(見 {@link #captureTerrain})。
 * <p>
 * 世界：測試世界的預設設定(超平坦主世界、種子 1)打開結構生成，地獄照原版生成，有堡壘與堡壘遺跡；和平難度、不生怪(使用者指定「沒怪的地獄」)。
 * 起點：在主世界出生點旁用指令立一座點燃的傳送門、把人放進去，地獄那一側的門由原版找位置生成；人放到門前站得住的那一格(從門走出來那一步省略)。
 * 終點：原版 {@code /locate} 用的同一個查詢({@code ChunkGenerator.findNearestMapStructure})從起點與八個方向各 {@link #PROBE_STEPS} 的點找堡壘，
 * 依下面的固定規則挑幾座(不看地形挑好到的)：先取離起點最近的，接著每次取離起點最近、方位和已挑的都差至少 {@link #MIN_BEARING_GAP} 度的，最多
 * {@link #ROADS} 座。每座的目的地是它離起點最近的那一段橋(直橋或十字橋)的中心那一欄、橋面上站得住的那一格(準備時先生成那幾個區塊才讀得到)。
 * <p>
 * 同一張地圖、同一座門，照順序各開一次(不重建世界，後面的路會遇到前面開好的)。缺料時把填料補到 {@link #FULL_LOAD} 個再呼叫一次(代表玩家回家拿了一趟)，
 * 記下回家幾趟、整條路用掉多少填料；
 * 停在未載入的地方也再呼叫一次；開不到(停滯、走不通、逾時)就記下停在哪、為什麼、離終點多遠，接著跑下一條。每一條開完後沿著開路時站過的格子
 * 一段一段 goto 回起點、再一段一段 goto 回終點(見 {@link #walkTheRoad})，記下路上每一段懸空的路(見 {@link #suspendedSections})，
 * 檢查挖出來的每一階頭上 4 格高(見 {@link #lowStairs})、岩石裡沒有垂直轉彎(見 {@link #turns})，最後檢查地獄門沒被動到。每一條的數字(含上下台階、垂直與 45 度轉彎的次數)、截圖與平面圖寫到 {@code build/nether-fortress/}；最後有任何一條沒過才判失敗。挖到堡壘的方塊只記數，不算失敗。
 * <p>
 * 同一個世界跑兩次結果可能不同：搜尋本身是確定的(離線重放同一塊地形每次一樣)，差在遊戲裡每次重算時人站在哪、看得到哪些區塊。
 * 撿回多少挖下來的方塊(掉進岩漿、滾遠的撿不到)會決定填料在哪裡不夠、在哪裡停下重算；區塊載入的快慢決定搜尋在哪裡碰到未載入而分段；
 * 前一條路開出來的方塊又是後一條的地形，所以差異會往後面的路傳。
 */
public class FortressRoadGameTest implements FabricClientGameTest {
	/** 最多開幾條(設計取捨：使用者要三到四座不同方向與距離的堡壘)。 */
	private static final int ROADS = 4;
	/** 挑堡壘時方位至少差幾度(設計取捨：四座平均分開是 90 度，取 60 度讓近的那幾座有機會入選又不擠在同一邊)。 */
	private static final double MIN_BEARING_GAP = 60.0;
	/** 從起點往八個方向各取幾個找堡壘的點(格)：堡壘與遺跡排在每 27 區塊(432 格)一格的網格上，取一倍到三倍。 */
	private static final int[] PROBE_STEPS = {450, 900, 1350};
	/** 每個點往外找幾個區塊(同 {@code /locate} 的預設 100)。 */
	private static final int LOCATE_RADIUS_CHUNKS = 100;
	/** 堡壘最遠取多遠(格)：找堡壘的點最遠 1350 格，再遠就不是同一張圖上的「附近」。 */
	private static final double MAX_FORTRESS_DISTANCE = 2000.0;
	/**
	 * 一條路最多等幾秒：每格 {@link #SECONDS_PER_BLOCK} 秒再加 {@link #BASE_SECONDS}(設計取捨：種子 1 地獄 97 格開了 11 秒，約每格 0.1 秒，
	 * 留二十倍給長路上的岩漿與重算)。
	 */
	private static final int SECONDS_PER_BLOCK = 2;
	private static final int BASE_SECONDS = 120;
	/** 缺料時一趟補到幾個填料(設計取捨：主管定的「回家拿一趟」，9 組 64 個，背包四分之一)。 */
	private static final int FULL_LOAD = 9 * 64;
	/** 一條路最多呼叫幾次 make_path(缺料補給、停在未載入處再叫)：超過就當卡住。 */
	private static final int MAX_CALLS = 60;
	/**
	 * 開好之後沿路來回走，每隔幾個站過的格子 goto 一次(設計取捨：同 {@code RoadLegs.LEG}，開路時一段的長度；這麼短的一段，開好的路就是最近的走法。
	 * 整段 goto 走長路會另找路線、半路動工，記在已知問題)。
	 */
	private static final int WALK_SEGMENT = 16;
	/** 記堡壘方塊的範圍水平往外推幾格(路離起點到目的地的直線最遠 {@code RoadLegs.HALF_WIDTH} 格，再加兩側補的路面)。 */
	private static final int PIECES_MARGIN = blockagent.core.nav.RoadLegs.HALF_WIDTH + 2;
	/** 記堡壘方塊的範圍上下往外推幾格(設計取捨：量到的路最多比兩端高低 12 格，留一倍餘裕)。 */
	private static final int PIECES_MARGIN_Y = 24;
	/** 一段 goto 最多等幾秒(設計取捨：16 格走路約 4 秒，留給轉彎、上下坡與重算)。 */
	private static final int WALK_SEGMENT_SECONDS = 30;
	/** 量懸空的路離下面多高時，最多往下看幾格(地獄的岩漿海在 y=31，路多半在 y=32 到 80)。 */
	private static final int MAX_DROP_SCAN = 64;
	/** 截圖前等地形畫好的 tick 數(同基準)。 */
	private static final int SETTLE_TICKS = 60;
	/** 平面圖在路線外圍多留幾格。 */
	private static final int MAP_MARGIN = 24;
	/** 平面圖每欄從路面往上、往下看幾格找第一個方塊。 */
	private static final int MAP_ABOVE = 3, MAP_BELOW = 16;
	/** 岩漿段最多拍幾張(取最長的幾段)。 */
	private static final int LAVA_SHOTS = 3;

	private static final Pattern NAV_STEP = Pattern.compile("\"nav_step\"[^}]*?kind=(\\w+) cells=\\\\\"([^\\\\\"]*)\\\\\" ticks=(\\d+)");
	private static final Pattern CELL = Pattern.compile("(place|break)@(-?\\d+),(-?\\d+),(-?\\d+)");
	private static final Pattern SEARCH = Pattern.compile("\"nav_search\"[^}]*?expanded=(\\d+) budget=(\\d+)");
	private static final Pattern MISSING = Pattern.compile("have=(\\d+) need=(\\d+)");
	private static final Pattern STOPPED_AT = Pattern.compile("stopped at (-?\\d+),(-?\\d+),(-?\\d+)");
	private static final Pattern CODE = Pattern.compile("code=(\\w+)");

	private static final String CASE = "nether_fortress_roads";
	private static final String CAPTURE_CASE = "nether_fortress_terrain";
	/**
	 * 只開其中幾條路：點名 {@code nether_fortress_roads@1}(多條就點多次，{@code nether_fortress_roads@1,nether_fortress_roads@3})。
	 * 編號和整題跑時一樣，在遊戲裡確認某一條的修正時不必等四條都開完。
	 */
	private static final String ONLY_ROAD = "@";
	/** 地獄的岩漿從源頭往旁邊流幾格(原版 LavaFluid.getDropOff 在地獄是 1，流體等級 8 一格降 1，流到第 7 格為止)。 */
	private static final int LAVA_FLOW = 7;
	/** 目的地上面幾層的岩漿也算(設計取捨：流下來落地後又能往旁邊流滿 {@link #LAVA_FLOW} 格；橋的走道約 4 格高)。 */
	private static final int LAVA_ABOVE = 4;
	/** 存地形的路有幾條(第 1 條短路、第 2 條停在半路、第 3 條快到堡壘的陡坡用完搜尋額度)。 */
	private static final int CAPTURED_ROADS = 3;
	/** 存地形時起點到目的地的外框往外多留幾格(設計取捨：上一輪第 3 條偏離直線最多約 60 格，短路留 45 格夠繞)。 */
	private static final int CAPTURE_MARGIN = 45;
	/** 存地形的高度範圍：岩漿海(y=31)以下到頂層基岩(y=123)以下，路會往下挖、往上爬的高度都在裡面。 */
	private static final int CAPTURE_MIN_Y = 10, CAPTURE_HEIGHT = 113;
	/** 擷取地獄地形時人站的高度：頂層基岩(y=123–127)的上面，不會卡在石頭裡、也不會往下摔。 */
	private static final int NETHER_ROOF_TOP = 128;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		// 只在點名時跑：完整回歸會帶 -PcombatTest=true 開所有耗時情境，這題跑一次十幾分鐘，又是驗收用的，不放進去
		String named = System.getProperty("blockagent.test.case");
		List<String> wanted = named == null ? List.of() : List.of(named.split(","));
		Set<Integer> only = new HashSet<>();
		for (String w : wanted) {
			if (w.startsWith(CASE + ONLY_ROAD)) only.add(Integer.parseInt(w.substring(CASE.length() + ONLY_ROAD.length())));
		}
		boolean roadsWanted = wanted.contains(CASE) || !only.isEmpty();
		if (!roadsWanted && !wanted.contains(CAPTURE_CASE)) return;
		Suite suite = new Suite(ctx, "FortressRoadGameTest");
		try (var arena = suite.arena(w -> w.worldBuilder().adjustSettings(c -> c.setGenerateStructures(true)).create(),
			FortressRoadGameTest::setup)) {
			if (wanted.contains(CAPTURE_CASE)) arena.test(CAPTURE_CASE, (k, c) -> captureTerrain(k, c));
			if (roadsWanted) arena.test(CASE, (k, c) -> run(k, c, only));
		}
		suite.finish();
	}

	/**
	 * 存給離線重放的地形(只在點名時跑：{@code bin/verify cases nether_fortress_terrain})：同一個世界、同一座門、同樣挑出來的堡壘，
	 * 前 {@link #CAPTURED_ROADS} 條路各存一塊，範圍是起點到目的地的外框往外 {@link #CAPTURE_MARGIN} 格，高度 {@link #CAPTURE_MIN_Y} 起
	 * {@link #CAPTURE_HEIGHT} 格。照 make_path 的規則與 {@link BuildGameTest#giveNetherKit} 的工具擷取，寫到
	 * {@code build/nether-fortress-terrain/road-N}，確認後整個資料夾複製到 {@code src/test/resources/blockagent/nav/nether-fortress/}
	 * (離線重放在 {@code FortressRoadReplayTest})。規則只在任務進行中才有，所以每條先開始開路、拿到規則就停下。
	 */
	private static void captureTerrain(TestKit k, BlockPos spawn) throws Exception {
		BuildGameTest.giveNetherKit(k);
		Map<BlockPos, BlockState> portal = enterPortal(k, spawn);
		BlockPos start = stepOut(k, portal);
		List<Fortress> fortresses = k.server.computeOnServer(s -> pickFortresses(s.getLevel(Level.NETHER), start));
		Path root = blockagent.testkit.session.SmokeGameTest.projectRoot().resolve("build/nether-fortress-terrain");
		for (int i = 0; i < Math.min(CAPTURED_ROADS, fortresses.size()); i++) {
			BlockPos to = fortresses.get(i).target();
			k.cmd("execute in minecraft:the_nether run tp @p " + (start.getX() + 0.5) + " " + start.getY() + " " + (start.getZ() + 0.5));
			check(k.waitUntil(20 * 30, mc -> mc.level.dimension().equals(Level.NETHER) && mc.player.blockPosition().equals(start)), "應站在地獄的起點");
			k.ctx.waitTicks(40);
			var go = k.ai.call(k.ctx, "make_path", args("x", to.getX(), "y", to.getY(), "z", to.getZ(), "wait_sec", 0));
			check(go.ok(), "擷取地形前要先開始開路：" + go.text());
			k.ctx.waitTicks(2);
			blockagent.game.nav.PathPolicy policy = k.ctx.computeOnClient(mc -> ((blockagent.game.nav.OwnNav) k.agent().nav).policy());
			k.ai.call(k.ctx, "stop");
			k.ctx.waitTicks(5);
			check(policy != null && policy.rules().builds(), "擷取地形時開路應該還在進行(才有開路規則)：" + policy);
			int minX = Math.min(start.getX(), to.getX()) - CAPTURE_MARGIN, minZ = Math.min(start.getZ(), to.getZ()) - CAPTURE_MARGIN;
			int sizeX = Math.abs(start.getX() - to.getX()) + 2 * CAPTURE_MARGIN + 1, sizeZ = Math.abs(start.getZ() - to.getZ()) + 2 * CAPTURE_MARGIN + 1;
			blockagent.testkit.nav.TerrainCapture.capture(k, policy, Level.NETHER, minX, CAPTURE_MIN_Y, minZ, sizeX, CAPTURE_HEIGHT, sizeZ,
				(level, x, z) -> new BlockPos(x, NETHER_ROOF_TOP, z), root.resolve("road-" + (i + 1)));
			Files.writeString(root.resolve("road-" + (i + 1)).resolve("road.txt"),
				"from=" + start.getX() + "," + start.getY() + "," + start.getZ() + "\nto=" + to.getX() + "," + to.getY() + "," + to.getZ() + "\n");
		}
	}

	private static BlockPos setup(TestKit k) {
		k.cmd("difficulty peaceful");
		k.start();
		return k.myPos();
	}

	/** 一座要開過去的堡壘：目的地與堡壘各段的範圍。 */
	private record Fortress(BlockPos target, List<BoundingBox> pieces) {
	}

	/** 一條路的結果。 */
	private static final class Road {
		final int index;
		final BlockPos target;
		boolean arrived;
		String stopReason = "";
		BlockPos stoppedAt;
		int length, dug, placed, calls, unloadedStops, searches, exhausted, maxNodes, paveSteps, paveBlocks;
		long totalNodes;
		double seconds, damage;
		/** 缺料回家拿的每一趟補了幾個。 */
		final List<Integer> trips = new ArrayList<>();
		/** 整條路用掉的填料：開始時身上的加上補的，減掉結束時身上的(挖下來撿回的也算進身上的)。 */
		int fillUsed;
		final List<BlockPos> route = new ArrayList<>();
		final Set<BlockPos> placedCells = new HashSet<>(), dugCells = new HashSet<>();
		final List<List<BlockPos>> lavaRuns = new ArrayList<>();
		/** 開路挖掉的格子裡在堡壘範圍內、開路前不是空氣的：位置與原本的方塊(範圍是結構件的外框，裡面也有地獄岩)。 */
		final List<String> fortressDug = new ArrayList<>();
		/** 每一步鋪路(PAVE)花的 tick。 */
		final List<Integer> paveTicks = new ArrayList<>();
		final List<Section> suspended = new ArrayList<>();
		/** 沿路來回 goto 了幾段、哪幾段沒有只用走的走到。 */
		int walkSegments;
		final List<String> walkProblems = new ArrayList<>();
		double walkDamage;
		/** 開完之後，起點與終點周圍八格裡踩出去會出事的格子(開路的「掉下去的後果」規則)。 */
		final List<String> unsafeEnds = new ArrayList<>();
		/** 開完之後，挖出來的階梯裡頭上不到 4 格的(開路的規格：每一階比剛好過得去多留一格)。 */
		final List<String> lowStairs = new ArrayList<>();
		/** 開完之後轉彎的次數(見 {@link #turns})。 */
		int[] turns = new int[3];

		Road(int index, BlockPos target) {
			this.index = index;
			this.target = target;
		}
	}

	/**
	 * 一段懸空的路(開路時連續站過的格子，腳下的方塊底下是空的)：起訖、寬度照順序的變化(3 是腳下那格四邊都是方塊，1 是有一邊空著)、
	 * 最高的地方離下面多高、下面是什麼。
	 */
	private record Section(BlockPos from, BlockPos to, List<Integer> widths, int height, String below) {
		/** 1 格寬夾在兩段 3 格寬中間。 */
		boolean sandwiched() {
			for (int i = 1; i + 1 < widths.size(); i++) {
				if (widths.get(i) == 1 && widths.get(i - 1) == 3 && widths.get(i + 1) == 3) return true;
			}
			return false;
		}

		@Override
		public String toString() {
			return from.toShortString() + ".." + to.toShortString() + " widths=" + widths + " height=" + height + " below=" + below;
		}
	}

	private static void run(TestKit k, BlockPos spawn, Set<Integer> only) throws IOException {
		Path out = blockagent.testkit.session.SmokeGameTest.projectRoot().resolve("build/nether-fortress");
		if (Files.isDirectory(out)) {
			try (Stream<Path> old = Files.list(out)) {
				// 只清這個情境寫的圖與文字檔，其他東西不動
				for (Path p : old.toList()) {
					String name = p.getFileName().toString();
					if (Files.isRegularFile(p) && (name.endsWith(".png") || name.endsWith(".txt"))) Files.delete(p);
				}
			}
		}
		Files.createDirectories(out);
		BuildGameTest.giveNetherKit(k);
		Map<BlockPos, BlockState> portal = enterPortal(k, spawn);
		BlockPos start = stepOut(k, portal);
		System.out.println("[fortress] 地獄門 " + portal.size() + " 格，起點 " + start.toShortString());
		List<Fortress> fortresses = k.server.computeOnServer(s -> pickFortresses(s.getLevel(Level.NETHER), start));
		check(!fortresses.isEmpty(), "應找得到地獄堡壘");
		List<BoundingBox> allPieces = fortresses.stream().flatMap(f -> f.pieces().stream()).toList();

		List<Road> roads = new ArrayList<>();
		for (int i = 0; i < fortresses.size(); i++) {
			Road road = new Road(i + 1, fortresses.get(i).target());
			if (!only.isEmpty() && !only.contains(road.index)) continue;
			System.out.println("[fortress] 第 " + road.index + " 條 → " + road.target.toShortString() + "，直線 " + Math.round(straight(start, road.target)) + " 格");
			k.cmd("execute in minecraft:the_nether run tp @p " + (start.getX() + 0.5) + " " + start.getY() + " " + (start.getZ() + 0.5));
			check(k.waitUntil(20 * 30, mc -> mc.level.dimension().equals(Level.NETHER) && mc.player.blockPosition().equals(start)),
				"第 " + road.index + " 條開始前應站在地獄的起點");
			k.ctx.waitTicks(40);
			open(k, start, road, allPieces);
			road.suspended.addAll(k.server.computeOnServer(s -> suspendedSections(s.getLevel(Level.NETHER), road.route)));
			road.suspended.forEach(sec -> System.out.println("[fortress] 第 " + road.index + " 條懸空段 " + sec));
			road.lowStairs.addAll(k.server.computeOnServer(s -> lowStairs(s.getLevel(Level.NETHER), road)));
			road.turns = k.server.computeOnServer(s -> turns(s.getLevel(Level.NETHER), road));
			road.unsafeEnds.addAll(unsafeAround(k, "start", start));
			if (road.arrived) road.unsafeEnds.addAll(unsafeAround(k, "end", road.route.getLast()));
			if (road.arrived) walkTheRoad(k, road);
			List<String> shots = Screenshots.take(k, out, String.format(Locale.ROOT, "%d", road.index), views(start, road), SETTLE_TICKS);
			writeMap(k, out.resolve(road.index + "-map.png"), start, road, portal.keySet(), allPieces);
			Files.writeString(out.resolve(road.index + "-map.txt"), summary(start, road, shots));
			System.out.println("[fortress] " + summary(start, road, shots).replace('\n', ' '));
			roads.add(road);
		}

		List<String> portalChanged = k.server.computeOnServer(s -> {
			ServerLevel nether = s.getLevel(Level.NETHER);
			List<String> changed = new ArrayList<>();
			portal.forEach((pos, state) -> {
				if (!nether.getBlockState(pos).equals(state)) changed.add(pos.toShortString());
			});
			return changed;
		});
		List<String> failures = new ArrayList<>();
		for (Road r : roads) {
			if (!r.arrived) failures.add(r.index + "：沒開到(" + r.stopReason + ")");
			if (r.damage > 0) failures.add(r.index + "：開路時受傷 " + r.damage + " 點");
			if (!r.walkProblems.isEmpty()) failures.add(r.index + "：沿路 goto 有 " + r.walkProblems.size() + " 段沒有只用走的走到：" + r.walkProblems);
			if (r.walkDamage > 0) failures.add(r.index + "：沿路 goto 受傷 " + r.walkDamage + " 點");
			if (!r.unsafeEnds.isEmpty()) failures.add(r.index + "：路的兩頭旁邊有踩出去會出事的格子：" + r.unsafeEnds);
			if (!r.lowStairs.isEmpty()) failures.add(r.index + "：挖出來的階梯頭上不到 4 格：" + r.lowStairs);
			if (r.turns[1] > 0) failures.add(r.index + "：岩石裡有垂直轉彎 " + r.turns[1] + " 次");
			List<Section> sandwiched = r.suspended.stream().filter(Section::sandwiched).toList();
			if (!sandwiched.isEmpty()) failures.add(r.index + "：懸空段有 1 格寬夾在 3 格寬中間：" + sandwiched);
		}
		if (!portalChanged.isEmpty()) failures.add("地獄門被動到：" + portalChanged);
		Files.writeString(out.resolve("summary.txt"), String.join("\n", failures.isEmpty() ? List.of("全部通過") : failures) + "\n");
		check(failures.isEmpty(), String.join("；", failures));
	}

	/** 人站在 {@code feet} 時，周圍八格(腳下那一層)裡踩出去會出事的格子，照開路用的同一條規則({@code ActionRules.dangerousEdge})。 */
	private static List<String> unsafeAround(TestKit k, String which, BlockPos feet) {
		// 在伺服器上看：開到終點時起點離人幾百格，客戶端已經卸載，讀到的都是未知格
		return k.server.computeOnServer(s -> {
			ServerLevel nether = s.getLevel(Level.NETHER);
			NavGrid grid = NavWindow.liveGrid(nether);
			PathRules rules = PathRules.FREE.builds(true);
			List<String> unsafe = new ArrayList<>();
			for (int[][] dirs : new int[][][] {ActionRules.CARDINALS, ActionRules.DIAGONALS}) {
				for (int[] d : dirs) {
					BlockPos c = feet.offset(d[0], -1, d[1]);
					nether.getChunk(c.getX() >> 4, c.getZ() >> 4);
					if (ActionRules.dangerousEdge(grid, rules, c.getX(), c.getY(), c.getZ())) unsafe.add(which + " " + c.toShortString());
				}
			}
			return unsafe;
		});
	}

	/** 在出生點旁立一座點燃的傳送門、把人放進去，等原版送到地獄；回傳地獄那一側的門(傳送門方塊與框)。 */
	private static Map<BlockPos, BlockState> enterPortal(TestKit k, BlockPos spawn) {
		int bx = spawn.getX() + 3, fy = spawn.getY(), bz = spawn.getZ();
		k.cmd("fill " + bx + " " + (fy - 1) + " " + bz + " " + (bx + 3) + " " + (fy + 3) + " " + bz + " minecraft:obsidian");
		k.cmd("fill " + (bx + 1) + " " + fy + " " + bz + " " + (bx + 2) + " " + (fy + 2) + " " + bz + " minecraft:nether_portal[axis=x]");
		k.cmd("tp @p " + (bx + 1.5) + " " + fy + " " + (bz + 0.5));
		check(k.waitUntil(20 * 30, mc -> mc.level.dimension().equals(Level.NETHER)), "應從傳送門進到地獄");
		k.ctx.waitTicks(40);
		return k.server.computeOnServer(s -> {
			ServerLevel nether = s.getLevel(Level.NETHER);
			BlockPos at = k.me(s).blockPosition();
			Map<BlockPos, BlockState> found = new LinkedHashMap<>();
			for (BlockPos p : BlockPos.betweenClosed(at.offset(-6, -6, -6), at.offset(6, 6, 6))) {
				BlockState st = nether.getBlockState(p);
				if (st.is(Blocks.NETHER_PORTAL)) found.put(p.immutable(), st);
			}
			Map<BlockPos, BlockState> frame = new LinkedHashMap<>(found);
			for (BlockPos p : found.keySet()) {
				for (Direction d : Direction.values()) {
					BlockPos n = p.relative(d);
					if (nether.getBlockState(n).is(Blocks.OBSIDIAN)) frame.put(n, nether.getBlockState(n));
				}
			}
			return frame;
		});
	}

	/** 把人放到門前站得住的那一格(門最底下一格往門面的兩側各看一格，先看正向)；回傳那一格。 */
	private static BlockPos stepOut(TestKit k, Map<BlockPos, BlockState> portal) {
		BlockPos cell = k.server.computeOnServer(s -> {
			ServerLevel nether = s.getLevel(Level.NETHER);
			BlockPos low = portal.entrySet().stream().filter(e -> e.getValue().is(Blocks.NETHER_PORTAL)).map(Map.Entry::getKey)
				.min(Comparator.comparingInt((BlockPos p) -> p.getY()).thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ)).orElseThrow();
			Direction.Axis axis = portal.get(low).getValue(NetherPortalBlock.AXIS);
			Direction face = axis == Direction.Axis.X ? Direction.SOUTH : Direction.EAST;
			for (int reach = 1; reach <= 2; reach++) {
				for (Direction d : List.of(face, face.getOpposite())) {
					BlockPos c = low.relative(d, reach);
					boolean open = nether.getBlockState(c).isAir() && nether.getBlockState(c.above()).isAir();
					if (open && nether.getBlockState(c.below()).isSolidRender()) return c;
				}
			}
			return null;
		});
		check(cell != null, "地獄那一側的門前應有站得住的格子");
		k.cmd("execute in minecraft:the_nether run tp @p " + (cell.getX() + 0.5) + " " + cell.getY() + " " + (cell.getZ() + 0.5));
		k.ctx.waitTicks(40);
		return cell;
	}

	/** 照類別說明的固定規則挑堡壘並定出目的地。在伺服器執行緒上跑(會生成目的地那幾個區塊)。 */
	private static List<Fortress> pickFortresses(ServerLevel nether, BlockPos start) {
		Holder<Structure> fortress = nether.registryAccess().lookupOrThrow(Registries.STRUCTURE).getOrThrow(BuiltinStructures.FORTRESS);
		HolderSet<Structure> set = HolderSet.direct(fortress);
		List<BlockPos> probes = new ArrayList<>(List.of(start));
		for (int step : PROBE_STEPS) {
			for (int a = 0; a < 8; a++) {
				double rad = Math.toRadians(a * 45.0);
				probes.add(start.offset((int) Math.round(Math.cos(rad) * step), 0, (int) Math.round(Math.sin(rad) * step)));
			}
		}
		Map<Long, BlockPos> found = new LinkedHashMap<>();
		for (BlockPos probe : probes) {
			Pair<BlockPos, Holder<Structure>> hit = nether.getChunkSource().getGenerator().findNearestMapStructure(nether, set, probe, LOCATE_RADIUS_CHUNKS, false);
			if (hit == null) continue;
			BlockPos p = hit.getFirst();
			found.putIfAbsent(net.minecraft.world.level.ChunkPos.pack(p.getX() >> 4, p.getZ() >> 4), p);
		}
		List<BlockPos> candidates = found.values().stream().filter(p -> straight(start, p) <= MAX_FORTRESS_DISTANCE)
			.sorted(Comparator.comparingDouble((BlockPos p) -> straight(start, p)).thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ)).toList();
		List<Fortress> picked = new ArrayList<>();
		List<Double> bearings = new ArrayList<>();
		for (BlockPos p : candidates) {
			if (picked.size() >= ROADS) break;
			double bearing = Math.toDegrees(Math.atan2(p.getZ() - start.getZ(), p.getX() - start.getX()));
			if (bearings.stream().anyMatch(b -> angleGap(b, bearing) < MIN_BEARING_GAP)) continue;
			Fortress f = fortressAt(nether, fortress.value(), p, start);
			if (f == null) continue;
			picked.add(f);
			bearings.add(bearing);
			System.out.println("[fortress] 堡壘 " + p.toShortString() + " 方位 " + Math.round(bearing) + " 度，目的地 " + f.target().toShortString());
		}
		System.out.println("[fortress] 找到 " + candidates.size() + " 座(" + candidates.stream().map(BlockPos::toShortString).toList() + ")，挑 " + picked.size() + " 座");
		return picked;
	}

	private static double angleGap(double a, double b) {
		double d = Math.abs(a - b) % 360.0;
		return d > 180.0 ? 360.0 - d : d;
	}

	/**
	 * 流得到 {@code feet} 的岩漿(沒有回 null)：同一層到上面 {@link #LAVA_ABOVE} 層，水平(東南西北走的步數){@link #LAVA_FLOW} 格內有岩漿。
	 * 堡壘的橋上常有從崖壁流下來的岩漿，挑的時候是空氣的那一格，開到時可能已經流滿(上一輪第 2 條)。
	 */
	private static BlockPos lavaThatCanReach(ServerLevel nether, BlockPos feet) {
		for (int dy = 0; dy <= LAVA_ABOVE; dy++) {
			for (int dx = -LAVA_FLOW; dx <= LAVA_FLOW; dx++) {
				for (int dz = -LAVA_FLOW + Math.abs(dx); dz <= LAVA_FLOW - Math.abs(dx); dz++) {
					BlockPos at = feet.offset(dx, dy, dz);
					if (nether.getFluidState(at).is(net.minecraft.tags.FluidTags.LAVA)) return at;
				}
			}
		}
		return null;
	}

	/** 堡壘離起點最近、岩漿流不到的那一段橋(直橋或十字橋)的中心那一欄，橋面上站得住的那一格；橋都找不到這種地方回 null。 */
	private static Fortress fortressAt(ServerLevel nether, Structure structure, BlockPos at, BlockPos start) {
		StructureStart st = nether.getChunk(at.getX() >> 4, at.getZ() >> 4, ChunkStatus.STRUCTURE_STARTS, true).getStartForStructure(structure);
		if (st == null || !st.isValid()) return null;
		List<BoundingBox> boxes = st.getPieces().stream().map(StructurePiece::getBoundingBox).toList();
		List<StructurePiece> bridges = st.getPieces().stream()
			.filter(p -> Set.of("BridgeStraight", "BridgeCrossing").contains(p.getClass().getSimpleName()))
			.sorted(Comparator.comparingDouble((StructurePiece p) -> straight(start, p.getBoundingBox().getCenter()))).toList();
		for (StructurePiece piece : bridges) {
			BoundingBox box = piece.getBoundingBox();
			BlockPos c = box.getCenter();
			nether.getChunk(c.getX() >> 4, c.getZ() >> 4);
			for (int y = box.maxY(); y >= box.minY(); y--) {
				BlockPos floor = new BlockPos(c.getX(), y, c.getZ());
				if (nether.getBlockState(floor).is(Blocks.NETHER_BRICKS) && nether.getBlockState(floor.above()).isAir()
					&& nether.getBlockState(floor.above(2)).isAir()) {
					BlockPos lava = lavaThatCanReach(nether, floor.above());
					if (lava == null) return new Fortress(floor.above(), boxes);
					// 記下挑的當下岩漿已經在哪裡(源頭或流動)：只開這一條時還沒挖過任何東西，有就是天然的
					System.out.println("[fortress] 略過橋 " + floor.above().toShortString() + "：岩漿已在 " + lava.toShortString()
						+ (nether.getFluidState(lava).isSource() ? " 源頭" : " 流動") + " tick=" + nether.getGameTime());
					break;
				}
			}
		}
		return null;
	}

	/** 開一條路：照回報補料、停在未載入的地方再叫，直到開到、開不到或逾時。 */
	private static void open(TestKit k, BlockPos start, Road road, List<BoundingBox> pieces) {
		int[] before = k.server.computeOnServer(s -> BuildGameTest.hurtAndDeaths(k.me(s)));
		int mark = TestKit.mark(k);
		long deadline = System.nanoTime() + (BASE_SECONDS + (long) (SECONDS_PER_BLOCK * straight(start, road.target))) * 1_000_000_000L;
		long t0 = System.nanoTime();
		road.route.add(start);
		int fillBefore = fill(k);
		Map<BlockPos, String> inPieces = k.server.computeOnServer(s -> piecesBlocks(s.getLevel(Level.NETHER), start, road.target, pieces));
		while (road.calls < MAX_CALLS) {
			long left = (deadline - System.nanoTime()) / 1_000_000_000L;
			if (left <= 0) {
				road.stopReason = "逾時";
				break;
			}
			road.calls++;
			var reply = k.ai.call(k.ctx, "make_path", args("x", road.target.getX(), "y", road.target.getY(), "z", road.target.getZ(), "wait_sec", 1));
			if (!reply.ok()) {
				road.stopReason = "開不了工：" + reply.text().lines().findFirst().orElse("");
				break;
			}
			for (BuildGameTest.Stood f : BuildGameTest.feetWhileBusy(k, (int) left * 20)) {
				if (!f.pos().equals(road.route.getLast())) road.route.add(f.pos());
			}
			if (k.ctx.computeOnClient(mc -> k.agent().tasks.hasActiveTask())) {
				k.ai.call(k.ctx, "stop");
				road.stopReason = "逾時";
				break;
			}
			String text = TestKit.untilEnds(k, reply.text(), 60);
			road.length += number(text, "length");
			road.dug += number(text, "dug");
			road.placed += number(text, "placed");
			if (text.contains("task_done: task=make_path") && text.contains("arrived=true")) {
				road.arrived = true;
				break;
			}
			if (text.contains("stopped=unloaded")) {
				road.unloadedStops++;
				continue;
			}
			if (text.contains("MISSING_MATERIALS")) {
				check(MISSING.matcher(text).find(), "缺料的回報應有 have 與 need：" + text);
				int give = Math.max(1, FULL_LOAD - fill(k));
				road.trips.add(give);
				k.give("minecraft:netherrack", give);
				k.ctx.waitTicks(5);
				continue;
			}
			Matcher code = CODE.matcher(text);
			road.stopReason = code.find() ? code.group(1) : text.lines().filter(l -> l.contains("task_")).findFirst().orElse(text);
			Matcher at = STOPPED_AT.matcher(text);
			if (at.find()) road.stoppedAt = new BlockPos(Integer.parseInt(at.group(1)), Integer.parseInt(at.group(2)), Integer.parseInt(at.group(3)));
			break;
		}
		if (!road.arrived && road.stopReason.isEmpty()) road.stopReason = "呼叫 " + MAX_CALLS + " 次還沒到";
		road.fillUsed = fillBefore + road.trips.stream().mapToInt(Integer::intValue).sum() - fill(k);
		road.seconds = (System.nanoTime() - t0) / 1e9;
		if (!road.arrived && road.stoppedAt == null) road.stoppedAt = k.myPos().immutable();
		int[] after = k.server.computeOnServer(s -> BuildGameTest.hurtAndDeaths(k.me(s)));
		road.damage = (after[0] - before[0]) / 10.0;
		readLog(TestKit.since(k, mark), road, inPieces);
	}

	/**
	 * 起點到目的地這一帶(兩端圍成的方框，水平外推 {@link #PIECES_MARGIN}、上下外推 {@link #PIECES_MARGIN_Y})裡，堡壘結構件外框內每一格
	 * 開路前的方塊。拿來說開路挖掉的堡壘格子原本是什麼；讀到還沒生成的區塊會在伺服器端先生成。
	 */
	private static Map<BlockPos, String> piecesBlocks(ServerLevel level, BlockPos start, BlockPos target, List<BoundingBox> pieces) {
		BoundingBox area = BoundingBox.fromCorners(start, target).inflatedBy(PIECES_MARGIN, PIECES_MARGIN_Y, PIECES_MARGIN);
		Map<BlockPos, String> out = new HashMap<>();
		for (BoundingBox b : pieces) {
			if (!b.intersects(area)) continue;
			for (BlockPos p : BlockPos.betweenClosed(Math.max(b.minX(), area.minX()), Math.max(b.minY(), area.minY()), Math.max(b.minZ(), area.minZ()),
				Math.min(b.maxX(), area.maxX()), Math.min(b.maxY(), area.maxY()), Math.min(b.maxZ(), area.maxZ()))) {
				BlockState st = level.getBlockState(p);
				out.put(p.immutable(), net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath());
			}
		}
		return out;
	}

	/** 從動作紀錄讀出搜尋次數與節點、鋪岩漿的段落、挖放的格子。 */
	private static void readLog(String log, Road road, Map<BlockPos, String> inPieces) {
		Matcher s = SEARCH.matcher(log);
		while (s.find()) {
			int expanded = Integer.parseInt(s.group(1));
			road.searches++;
			road.totalNodes += expanded;
			road.maxNodes = Math.max(road.maxNodes, expanded);
			if (expanded >= Integer.parseInt(s.group(2))) road.exhausted++;
		}
		Matcher step = NAV_STEP.matcher(log);
		List<BlockPos> run = null;
		while (step.find()) {
			boolean pave = step.group(1).equals("PAVE");
			if (pave) {
				road.paveSteps++;
				road.paveTicks.add(Integer.parseInt(step.group(3)));
			}
			if (pave && run == null) {
				run = new ArrayList<>();
				road.lavaRuns.add(run);
			} else if (!pave) {
				run = null;
			}
			Matcher cell = CELL.matcher(step.group(2));
			while (cell.find()) {
				BlockPos p = new BlockPos(Integer.parseInt(cell.group(2)), Integer.parseInt(cell.group(3)), Integer.parseInt(cell.group(4)));
				if (cell.group(1).equals("place")) {
					road.placedCells.add(p);
					if (pave) {
						road.paveBlocks++;
						run.add(p);
					}
				} else {
					String was = inPieces.get(p);
					// 原本是空氣的是開路自己補上又挖開的(往下一階要挖開前一步補在前方的那一格)，不是堡壘的方塊
					if (road.dugCells.add(p) && was != null && !was.endsWith("air")) road.fortressDug.add(p.toShortString() + "=" + was);
				}
			}
		}
	}

	/**
	 * 開到之後沿著開路時站過的格子，每 {@link #WALK_SEGMENT} 格取一個點，一段一段 goto 回起點、再一段一段 goto 回終點：
	 * 每一段都只用走的(不挖不放)，整趟不受傷。驗的是開好的路本身來回走得通。
	 */
	private static void walkTheRoad(TestKit k, Road road) {
		List<BlockPos> points = new ArrayList<>();
		for (int i = 0; i < road.route.size(); i += WALK_SEGMENT) points.add(road.route.get(i));
		if (!points.getLast().equals(road.route.getLast())) points.add(road.route.getLast());
		List<BlockPos> order = new ArrayList<>(points.reversed().subList(1, points.size()));
		order.addAll(points.subList(1, points.size()));
		int[] before = k.server.computeOnServer(s -> BuildGameTest.hurtAndDeaths(k.me(s)));
		for (BlockPos p : order) {
			road.walkSegments++;
			String text = TestKit.untilDone(k, k.ai.call(k.ctx, "goto", TestKit.gotoArgs(p, 1)), WALK_SEGMENT_SECONDS);
			boolean walked = text.contains("task_done: task=goto") && !text.contains("placed=") && !text.contains("dug=");
			if (!walked) road.walkProblems.add(p.toShortString() + " " + firstLine(text));
		}
		int[] after = k.server.computeOnServer(s -> BuildGameTest.hurtAndDeaths(k.me(s)));
		road.walkDamage = (after[0] - before[0]) / 10.0;
	}

	/**
	 * 開完之後走過的路轉彎的次數 {垂直轉彎, 岩石裡的垂直轉彎, 45 度轉彎}：相鄰兩段水平移動的方向夾 90 度(含以上)或 45 度。
	 * 岩石裡的是轉彎處(腳或頭)是這條路挖開的，而且開路的規則不放行：轉彎內側的另一個轉角有實心方塊(人沒辦法斜切過去)，
	 * 也沒有水、岩漿或挖不動的方塊(同導航的 {@code Pathfinder.zigzagInRock}；開路的規格：必須是 0)。
	 */
	private static int[] turns(ServerLevel level, Road r) {
		int[] n = new int[3];
		int[] prev = null;
		BlockPos before = null;
		for (int i = 1; i < r.route.size(); i++) {
			BlockPos a = r.route.get(i - 1);
			BlockPos b = r.route.get(i);
			int[] dir = {Integer.signum(b.getX() - a.getX()), Integer.signum(b.getZ() - a.getZ())};
			if (dir[0] == 0 && dir[1] == 0) continue;
			if (prev != null && (dir[0] != prev[0] || dir[1] != prev[1])) {
				if (dir[0] * prev[0] + dir[1] * prev[1] > 0) {
					n[2]++;
				} else {
					n[0]++;
					boolean dug = r.dugCells.contains(a) || r.dugCells.contains(a.above());
					BlockPos corner = before.offset(dir[0], 0, dir[1]);
					boolean open = true, exempt = false;
					for (int y = Math.min(before.getY(), b.getY()); y <= Math.max(before.getY(), b.getY()) + 1; y++) {
						BlockPos c = new BlockPos(corner.getX(), y, corner.getZ());
						open &= !solid(level, c);
						exempt |= undiggable(level, c);
					}
					if (dug && !open && !exempt) n[1]++;
				}
			}
			prev = dir;
			before = a;
		}
		return n;
	}

	/**
	 * 走過的相鄰兩格差一層、而且這一階是挖出來的(較低那一欄腳到頭上第 4 格裡有開路挖掉的格子)：較低那一欄從腳往上 4 格都要是空的
	 * (往下挖是下一階那一欄，往上挖是起點那一欄，都是較低的那一欄)。回傳不到 4 格的那幾階。
	 */
	private static List<String> lowStairs(ServerLevel level, Road road) {
		List<String> low = new ArrayList<>();
		for (int i = 1; i < road.route.size(); i++) {
			BlockPos a = road.route.get(i - 1), b = road.route.get(i);
			if (Math.abs(a.getY() - b.getY()) != 1 || Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ()) != 1) continue;
			BlockPos lower = a.getY() < b.getY() ? a : b;
			boolean dug = false;
			for (int h = 0; h < 4; h++) dug |= road.dugCells.contains(lower.above(h));
			if (!dug) continue;
			for (int h = 0; h < 4; h++) {
				if (solid(level, lower.above(h))) {
					low.add(lower.toShortString() + " headroom=" + h);
					break;
				}
			}
		}
		return low;
	}

	/** (pos) 有碰撞箱(站得上去、擋得住人)。 */
	/** 開路不准挖的轉角：有水或岩漿，或挖不動(基岩這類)。 */
	private static boolean undiggable(ServerLevel level, BlockPos pos) {
		BlockState state = level.getBlockState(pos);
		return !state.getFluidState().isEmpty() || state.getDestroySpeed(level, pos) < 0;
	}

	private static boolean solid(ServerLevel level, BlockPos pos) {
		return !level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
	}

	/** 開路時站過的格子裡，腳下的方塊底下是空的，連成的段({@link Section})。 */
	private static List<Section> suspendedSections(ServerLevel level, List<BlockPos> route) {
		List<Section> out = new ArrayList<>();
		BlockPos from = null, to = null;
		List<Integer> widths = new ArrayList<>();
		int height = 0;
		String below = "";
		for (BlockPos feet : route) {
			BlockPos floor = feet.below();
			boolean suspended = solid(level, floor) && !solid(level, floor.below())
				&& level.getFluidState(floor.below()).isEmpty();
			if (!suspended) {
				if (from != null) out.add(new Section(from, to, List.copyOf(widths), height, below));
				from = null;
				widths.clear();
				height = 0;
				continue;
			}
			if (from == null) from = feet;
			to = feet;
			boolean wide = true;
			for (Direction d : Direction.Plane.HORIZONTAL) {
				if (!solid(level, floor.relative(d))) wide = false;
			}
			int w = wide ? 3 : 1;
			if (widths.isEmpty() || widths.getLast() != w) widths.add(w);
			int drop = 1;
			BlockPos under = floor.below();
			while (drop < MAX_DROP_SCAN && !solid(level, under) && level.getFluidState(under).isEmpty()) {
				under = under.below();
				drop++;
			}
			if (drop >= height) {
				height = drop;
				BlockState st = level.getBlockState(under);
				below = st.isAir() ? "air" : net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
			}
		}
		if (from != null) out.add(new Section(from, to, List.copyOf(widths), height, below));
		return out;
	}

	/** 截圖的觀看點：起點沿路看出去、最長的幾段岩漿從斜上方、路尾看向堡壘。 */
	private static List<String> views(BlockPos start, Road road) {
		List<String> views = new ArrayList<>();
		BlockPos ahead = road.route.get(Math.min(road.route.size() - 1, 20));
		views.add(Screenshots.lookFrom(start.getX() + 0.5, start.getY() + 2.6, start.getZ() + 0.5, ahead.getX() + 0.5, ahead.getY() + 1, ahead.getZ() + 0.5));
		double dx = road.target.getX() - start.getX(), dz = road.target.getZ() - start.getZ();
		double len = Math.max(1.0, Math.hypot(dx, dz));
		double px = -dz / len, pz = dx / len;
		road.lavaRuns.stream().sorted(Comparator.comparingInt((List<BlockPos> r) -> -r.size())).limit(LAVA_SHOTS).forEach(run -> {
			BlockPos mid = run.get(run.size() / 2);
			views.add(Screenshots.lookFrom(mid.getX() + 0.5 + px * 7, mid.getY() + 7, mid.getZ() + 0.5 + pz * 7, mid.getX() + 0.5, mid.getY() + 1, mid.getZ() + 0.5));
		});
		BlockPos tail = road.route.get(Math.max(0, road.route.size() - 12));
		views.add(Screenshots.lookFrom(tail.getX() + 0.5, tail.getY() + 3.6, tail.getZ() + 0.5, road.target.getX() + 0.5, road.target.getY() + 1, road.target.getZ() + 0.5));
		return views;
	}

	/**
	 * 平面圖(每格一個像素，太小時放大)：每一欄從路面往上 {@link #MAP_ABOVE}、往下 {@link #MAP_BELOW} 格找第一個方塊上色(路面的高度取這一欄投影到
	 * 起點終點連線上最近的那個站位)，再疊上堡壘各段的外框、起點到終點的直線、走過的格子、放下與挖掉的方塊、地獄門與目的地。
	 */
	private static void writeMap(TestKit k, Path file, BlockPos start, Road road, Set<BlockPos> portal, List<BoundingBox> pieces) throws IOException {
		List<BlockPos> marks = new ArrayList<>(road.route);
		marks.add(start);
		marks.add(road.target);
		int minX = marks.stream().mapToInt(BlockPos::getX).min().orElseThrow() - MAP_MARGIN;
		int maxX = marks.stream().mapToInt(BlockPos::getX).max().orElseThrow() + MAP_MARGIN;
		int minZ = marks.stream().mapToInt(BlockPos::getZ).min().orElseThrow() - MAP_MARGIN;
		int maxZ = marks.stream().mapToInt(BlockPos::getZ).max().orElseThrow() + MAP_MARGIN;
		int w = maxX - minX + 1, h = maxZ - minZ + 1;
		double dx = road.target.getX() - start.getX(), dz = road.target.getZ() - start.getZ();
		double len2 = Math.max(1.0, dx * dx + dz * dz);
		List<double[]> along = road.route.stream().map(p -> new double[]{((p.getX() - start.getX()) * dx + (p.getZ() - start.getZ()) * dz) / len2, p.getY()})
			.sorted(Comparator.comparingDouble(a -> a[0])).toList();
		int[] colors = k.server.computeOnServer(s -> {
			ServerLevel nether = s.getLevel(Level.NETHER);
			int[] c = new int[w * h];
			BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
			for (int x = 0; x < w; x++) {
				for (int z = 0; z < h; z++) {
					double t = ((minX + x - start.getX()) * dx + (minZ + z - start.getZ()) * dz) / len2;
					int ref = (int) nearest(along, t);
					c[z * w + x] = 0xFF000000;
					for (int y = ref + MAP_ABOVE; y >= ref - MAP_BELOW; y--) {
						BlockState st = nether.getBlockState(p.set(minX + x, y, minZ + z));
						if (st.isAir()) continue;
						c[z * w + x] = colorOf(st, ref - y);
						break;
					}
				}
			}
			return c;
		});
		Map<Long, Integer> over = new HashMap<>();
		for (BoundingBox b : pieces) {
			for (int x = b.minX(); x <= b.maxX(); x++) {
				put(over, x, b.minZ(), 0xFFFF2020);
				put(over, x, b.maxZ(), 0xFFFF2020);
			}
			for (int z = b.minZ(); z <= b.maxZ(); z++) {
				put(over, b.minX(), z, 0xFFFF2020);
				put(over, b.maxX(), z, 0xFFFF2020);
			}
		}
		int steps = (int) Math.ceil(Math.sqrt(len2));
		for (int i = 0; i <= steps; i++) put(over, (int) Math.round(start.getX() + dx * i / steps), (int) Math.round(start.getZ() + dz * i / steps), 0xFFFFFFFF);
		for (BlockPos p : road.dugCells) put(over, p.getX(), p.getZ(), 0xFFFF40FF);
		for (BlockPos p : road.placedCells) put(over, p.getX(), p.getZ(), 0xFF00E0FF);
		for (BlockPos p : road.route) put(over, p.getX(), p.getZ(), 0xFFFFE000);
		for (BlockPos p : portal) put(over, p.getX(), p.getZ(), 0xFFB040FF);
		for (int ox = -1; ox <= 1; ox++) {
			for (int oz = -1; oz <= 1; oz++) put(over, road.target.getX() + ox, road.target.getZ() + oz, 0xFF20FF20);
		}
		int scale = Math.max(1, Math.min(4, 1200 / Math.max(w, h)));
		try (NativeImage img = new NativeImage(w * scale, h * scale, false)) {
			for (int x = 0; x < w; x++) {
				for (int z = 0; z < h; z++) {
					int color = over.getOrDefault(net.minecraft.world.level.ChunkPos.pack(minX + x, minZ + z), colors[z * w + x]);
					for (int sx = 0; sx < scale; sx++) {
						for (int sz = 0; sz < scale; sz++) img.setPixel(x * scale + sx, z * scale + sz, color);
					}
				}
			}
			img.writeToFile(file);
		}
	}

	private static void put(Map<Long, Integer> over, int x, int z, int color) {
		over.put(net.minecraft.world.level.ChunkPos.pack(x, z), color);
	}

	/** 依投影位置 {@code t} 找最近的站位高度。 */
	private static double nearest(List<double[]> along, double t) {
		int lo = 0, hi = along.size() - 1;
		while (lo < hi) {
			int mid = (lo + hi) >>> 1;
			if (along.get(mid)[0] < t) lo = mid + 1;
			else hi = mid;
		}
		if (lo > 0 && Math.abs(along.get(lo - 1)[0] - t) < Math.abs(along.get(lo)[0] - t)) lo--;
		return along.get(lo)[1];
	}

	/** 平面圖的底色：岩漿橘、地獄磚暗紅、黑曜石紫、其他方塊灰(越低越暗)。 */
	private static int colorOf(BlockState st, int depth) {
		if (st.is(Blocks.LAVA) || st.is(Blocks.MAGMA_BLOCK)) return 0xFFFF7A00;
		if (st.is(Blocks.NETHER_BRICKS) || st.is(Blocks.NETHER_BRICK_FENCE) || st.is(Blocks.NETHER_BRICK_STAIRS)) return 0xFF6A1010;
		if (st.is(Blocks.OBSIDIAN)) return 0xFF301050;
		int g = Math.max(40, 170 - depth * 8);
		return 0xFF000000 | g << 16 | g << 8 | g;
	}

	/** 一條路的數字(寫在平面圖旁邊的同名文字檔)。 */
	private static String summary(BlockPos start, Road r, List<String> shots) {
		double straight = straight(start, r.target);
		StringBuilder sb = new StringBuilder();
		line(sb, "road", r.index);
		line(sb, "from", start.toShortString());
		line(sb, "to", r.target.toShortString());
		line(sb, "arrived", r.arrived);
		if (!r.arrived) {
			line(sb, "stop_reason", r.stopReason);
			line(sb, "stopped_at", r.stoppedAt == null ? "" : r.stoppedAt.toShortString());
			line(sb, "left_to_target", r.stoppedAt == null ? "" : Math.round(straight(r.stoppedAt, r.target)));
		}
		line(sb, "straight", Math.round(straight));
		line(sb, "length", r.length);
		line(sb, "length_over_straight", String.format(Locale.ROOT, "%.2f", r.length / Math.max(1.0, straight)));
		line(sb, "dug", r.dug);
		line(sb, "placed", r.placed);
		line(sb, "fortress_blocks_dug", r.fortressDug.size() + (r.fortressDug.isEmpty() ? "" : " " + r.fortressDug));
		line(sb, "pave_steps", r.paveSteps);
		// 走過的每一格之間往上、往下的次數(每趟都要再跳一次、再下一階)
		int ups = 0;
		int downs = 0;
		for (int i = 1; i < r.route.size(); i++) {
			int dy = r.route.get(i).getY() - r.route.get(i - 1).getY();
			if (dy > 0) ups++;
			if (dy < 0) downs++;
		}
		line(sb, "ups", ups);
		line(sb, "downs", downs);
		line(sb, "right_turns", r.turns[0]);
		line(sb, "dug_right_turns", r.turns[1]);
		line(sb, "diagonal_turns", r.turns[2]);
		line(sb, "low_stairs", r.lowStairs);
		line(sb, "pave_blocks", r.paveBlocks);
		List<Integer> ticks = r.paveTicks.stream().sorted().toList();
		line(sb, "pave_ticks_median", ticks.isEmpty() ? "" : ticks.get(ticks.size() / 2));
		line(sb, "pave_ticks_mean", ticks.isEmpty() ? "" : String.format(Locale.ROOT, "%.1f", ticks.stream().mapToInt(Integer::intValue).average().orElse(0)));
		line(sb, "lava_runs", r.lavaRuns.size());
		line(sb, "seconds", Math.round(r.seconds));
		line(sb, "make_path_calls", r.calls);
		line(sb, "unloaded_stops", r.unloadedStops);
		line(sb, "trips_home", r.trips.size());
		line(sb, "trip_amounts", r.trips);
		line(sb, "fill_used", r.fillUsed);
		line(sb, "searches", r.searches);
		line(sb, "nodes_avg", r.searches == 0 ? 0 : r.totalNodes / r.searches);
		line(sb, "nodes_max", r.maxNodes);
		line(sb, "budget_exhausted", r.exhausted);
		line(sb, "damage", r.damage);
		line(sb, "suspended_sections", r.suspended.size());
		line(sb, "suspended", r.suspended);
		line(sb, "walk_segments", r.walkSegments);
		line(sb, "walk_problems", r.walkProblems);
		line(sb, "walk_damage", r.walkDamage);
		line(sb, "unsafe_ends", r.unsafeEnds);
		line(sb, "shots", shots);
		return sb.toString();
	}

	/** 身上的填料(導航拿來墊腳、開路的那幾種)有幾個。 */
	private static int fill(TestKit k) {
		return k.ctx.computeOnClient(mc -> {
			int n = 0;
			for (int i = 0; i < blockagent.game.Inv.MAIN_SIZE; i++) {
				var st = mc.player.getInventory().getItem(i);
				if (blockagent.game.nav.Nav.SCAFFOLD_ITEMS.contains(st.getItem())) n += st.getCount();
			}
			return n;
		});
	}

	private static String firstLine(String text) {
		return text.lines().filter(l -> l.contains("task_done") || l.contains("task_failed")).findFirst().orElse(text.lines().findFirst().orElse(""));
	}

	private static void line(StringBuilder sb, String key, Object value) {
		sb.append(key).append('=').append(value).append('\n');
	}

	/** 結案那一行(task_done 或 task_failed)裡 {@code key=數字}；沒有就是 0。 */
	private static int number(String text, String key) {
		Matcher m = Pattern.compile("task_(?:done|failed): task=make_path[^\\n]*? " + key + "=(\\d+)").matcher(text);
		return m.find() ? Integer.parseInt(m.group(1)) : 0;
	}

	private static double straight(BlockPos a, BlockPos b) {
		return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
	}
}
