package blockagent.testkit.build;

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
 * 地獄門到真實的地獄堡壘開路(驗收用，只在點名時跑：{@code bin/verify cases nether_fortress_roads})。
 * <p>
 * 世界：測試世界的預設設定(超平坦主世界、種子 1)打開結構生成，地獄照原版生成，有堡壘與堡壘遺跡；和平難度、不生怪(使用者指定「沒怪的地獄」)。
 * 起點：在主世界出生點旁用指令立一座點燃的傳送門、把人放進去，地獄那一側的門由原版找位置生成；人放到門前站得住的那一格(從門走出來那一步省略)。
 * 終點：原版 {@code /locate} 用的同一個查詢({@code ChunkGenerator.findNearestMapStructure})從起點與八個方向各 {@link #PROBE_STEPS} 的點找堡壘，
 * 依下面的固定規則挑幾座(不看地形挑好到的)：先取離起點最近的，接著每次取離起點最近、方位和已挑的都差至少 {@link #MIN_BEARING_GAP} 度的，最多
 * {@link #ROADS} 座。每座的目的地是它離起點最近的那一段橋(直橋或十字橋)的中心那一欄、橋面上站得住的那一格(準備時先生成那幾個區塊才讀得到)。
 * <p>
 * 同一張地圖、同一座門，照順序各開一次(不重建世界，後面的路會遇到前面開好的)。缺料時照回報的 {@code need} 補到剛好夠這一段再呼叫一次；
 * 停在未載入的地方也再呼叫一次；開不到(停滯、走不通、逾時)就記下停在哪、為什麼、離終點多遠，接著跑下一條。每一條開完後 goto 去回各一趟，
 * 最後檢查地獄門沒被動到。每一條的數字、截圖與平面圖寫到 {@code build/nether-fortress/}；最後有任何一條沒過才判失敗。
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
	/** 一條路最多呼叫幾次 make_path(缺料補給、停在未載入處再叫)：超過就當卡住。 */
	private static final int MAX_CALLS = 60;
	/** goto 單趟每格最多等幾秒(設計取捨：走路每秒約 4 格，留四倍)。 */
	private static final double WALK_SECONDS_PER_BLOCK = 1.0;
	/** 截圖前等地形畫好的 tick 數(同基準)。 */
	private static final int SETTLE_TICKS = 60;
	/** 平面圖在路線外圍多留幾格。 */
	private static final int MAP_MARGIN = 24;
	/** 平面圖每欄從路面往上、往下看幾格找第一個方塊。 */
	private static final int MAP_ABOVE = 3, MAP_BELOW = 16;
	/** 岩漿段最多拍幾張(取最長的幾段)。 */
	private static final int LAVA_SHOTS = 3;

	private static final Pattern NAV_STEP = Pattern.compile("\"nav_step\"[^}]*?kind=(\\w+) cells=\\\\\"([^\\\\\"]*)");
	private static final Pattern CELL = Pattern.compile("(place|break)@(-?\\d+),(-?\\d+),(-?\\d+)");
	private static final Pattern SEARCH = Pattern.compile("\"nav_search\"[^}]*?expanded=(\\d+) budget=(\\d+)");
	private static final Pattern MISSING = Pattern.compile("have=(\\d+) need=(\\d+)");
	private static final Pattern STOPPED_AT = Pattern.compile("stopped at (-?\\d+),(-?\\d+),(-?\\d+)");
	private static final Pattern CODE = Pattern.compile("code=(\\w+)");

	private static final String CASE = "nether_fortress_roads";

	@Override
	public void runTest(ClientGameTestContext ctx) {
		// 只在點名時跑：完整回歸會帶 -PcombatTest=true 開所有耗時情境，這題跑一次十幾分鐘，又是驗收用的，不放進去
		String named = System.getProperty("blockagent.test.case");
		if (named == null || !List.of(named.split(",")).contains(CASE)) return;
		Suite suite = new Suite(ctx, "FortressRoadGameTest");
		try (var arena = suite.arena(w -> w.worldBuilder().adjustSettings(c -> c.setGenerateStructures(true)).create(),
			FortressRoadGameTest::setup)) {
			arena.test(CASE, (k, c) -> run(k, c));
		}
		suite.finish();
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
		int length, dug, placed, calls, unloadedStops, searches, exhausted, maxNodes, paveSteps, paveBlocks, fortressBlocksDug;
		long totalNodes;
		double seconds, damage;
		final List<Integer> shortages = new ArrayList<>();
		final List<BlockPos> route = new ArrayList<>();
		final Set<BlockPos> placedCells = new HashSet<>(), dugCells = new HashSet<>();
		final List<List<BlockPos>> lavaRuns = new ArrayList<>();
		String gotoBack = "", gotoThere = "";
		boolean gotoClean;
		double gotoDamage;

		Road(int index, BlockPos target) {
			this.index = index;
			this.target = target;
		}
	}

	private static void run(TestKit k, BlockPos spawn) throws IOException {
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
			System.out.println("[fortress] 第 " + road.index + " 條 → " + road.target.toShortString() + "，直線 " + Math.round(straight(start, road.target)) + " 格");
			k.cmd("execute in minecraft:the_nether run tp @p " + (start.getX() + 0.5) + " " + start.getY() + " " + (start.getZ() + 0.5));
			check(k.waitUntil(20 * 30, mc -> mc.level.dimension().equals(Level.NETHER) && mc.player.blockPosition().equals(start)),
				"第 " + road.index + " 條開始前應站在地獄的起點");
			k.ctx.waitTicks(40);
			open(k, start, road, allPieces);
			if (road.arrived) walkBothWays(k, start, road);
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
			if (r.arrived && !r.gotoClean) failures.add(r.index + "：goto 來回有挖放或受傷");
		}
		if (!portalChanged.isEmpty()) failures.add("地獄門被動到：" + portalChanged);
		Files.writeString(out.resolve("summary.txt"), String.join("\n", failures.isEmpty() ? List.of("全部通過") : failures) + "\n");
		check(failures.isEmpty(), String.join("；", failures));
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

	/** 堡壘離起點最近的那一段橋(直橋或十字橋)的中心那一欄，橋面上站得住的那一格；橋都找不到站的地方回 null。 */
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
					return new Fortress(floor.above(), boxes);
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
				Matcher m = MISSING.matcher(text);
				check(m.find(), "缺料的回報應有 have 與 need：" + text);
				int give = Math.max(1, Integer.parseInt(m.group(2)) - Integer.parseInt(m.group(1)));
				road.shortages.add(give);
				k.give("minecraft:netherrack", give);
				continue;
			}
			Matcher code = CODE.matcher(text);
			road.stopReason = code.find() ? code.group(1) : text.lines().filter(l -> l.contains("task_")).findFirst().orElse(text);
			Matcher at = STOPPED_AT.matcher(text);
			if (at.find()) road.stoppedAt = new BlockPos(Integer.parseInt(at.group(1)), Integer.parseInt(at.group(2)), Integer.parseInt(at.group(3)));
			break;
		}
		if (!road.arrived && road.stopReason.isEmpty()) road.stopReason = "呼叫 " + MAX_CALLS + " 次還沒到";
		road.seconds = (System.nanoTime() - t0) / 1e9;
		if (!road.arrived && road.stoppedAt == null) road.stoppedAt = k.myPos().immutable();
		int[] after = k.server.computeOnServer(s -> BuildGameTest.hurtAndDeaths(k.me(s)));
		road.damage = (after[0] - before[0]) / 10.0;
		readLog(TestKit.since(k, mark), road, pieces);
	}

	/** 從動作紀錄讀出搜尋次數與節點、鋪岩漿的段落、挖放的格子。 */
	private static void readLog(String log, Road road, List<BoundingBox> pieces) {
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
			if (pave) road.paveSteps++;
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
					road.dugCells.add(p);
					if (pieces.stream().anyMatch(b -> b.isInside(p))) road.fortressBlocksDug++;
				}
			}
		}
	}

	/** 開到之後 goto 回起點、再 goto 回終點：沿著開好的路只用走的，不挖不放不受傷。 */
	private static void walkBothWays(TestKit k, BlockPos start, Road road) {
		int[] before = k.server.computeOnServer(s -> BuildGameTest.hurtAndDeaths(k.me(s)));
		int seconds = BASE_SECONDS + (int) (WALK_SECONDS_PER_BLOCK * road.length);
		road.gotoBack = TestKit.untilDone(k, k.ai.call(k.ctx, "goto", TestKit.gotoArgs(start, 1)), seconds);
		road.gotoThere = TestKit.untilDone(k, k.ai.call(k.ctx, "goto", TestKit.gotoArgs(road.target, 1)), seconds);
		int[] after = k.server.computeOnServer(s -> BuildGameTest.hurtAndDeaths(k.me(s)));
		road.gotoDamage = (after[0] - before[0]) / 10.0;
		road.gotoClean = Stream.of(road.gotoBack, road.gotoThere).allMatch(t -> t.contains("task_done: task=goto") && !t.contains("placed=") && !t.contains("dug="))
			&& road.gotoDamage == 0;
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
		line(sb, "fortress_blocks_dug", r.fortressBlocksDug);
		line(sb, "pave_steps", r.paveSteps);
		line(sb, "pave_blocks", r.paveBlocks);
		line(sb, "lava_runs", r.lavaRuns.size());
		line(sb, "seconds", Math.round(r.seconds));
		line(sb, "make_path_calls", r.calls);
		line(sb, "unloaded_stops", r.unloadedStops);
		line(sb, "shortages", r.shortages.size());
		line(sb, "shortage_amounts", r.shortages);
		line(sb, "searches", r.searches);
		line(sb, "nodes_avg", r.searches == 0 ? 0 : r.totalNodes / r.searches);
		line(sb, "nodes_max", r.maxNodes);
		line(sb, "budget_exhausted", r.exhausted);
		line(sb, "damage", r.damage);
		line(sb, "goto_back", firstLine(r.gotoBack));
		line(sb, "goto_there", firstLine(r.gotoThere));
		line(sb, "goto_clean", r.gotoClean);
		line(sb, "goto_damage", r.gotoDamage);
		line(sb, "shots", shots);
		return sb.toString();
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
