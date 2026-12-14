package blockagent.testkit;

import baritone.api.pathing.movement.IMovement;
import blockagent.core.OwnershipLedger;
import blockagent.core.nav.PathRules;
import blockagent.game.Agent;
import blockagent.game.nav.OwnNav;
import blockagent.game.nav.PathPolicy;
import blockagent.game.nav.baritone.BaritoneNav;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 導航基準量測與地形擷取：不新增 Mixin，從 {@link BaritoneNav} 與客戶端世界記錄
 * 每個情境的到達狀態、耗時、重算次數、實際使用的走法、挖放格數、非完整方塊接觸紀錄，
 * 並以原版結構檔({@code .nbt})與中繼資料({@code .meta.json})保存起訖一帶的地形。
 * 僅在設定 {@code -Dblockagent.test.navBaselineOut=<dir>} 時啟用。
 */
final class NavBaseline {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final int CAPTURE_PAD_XZ = 24;
	private static final int CAPTURE_PAD_DOWN = 6;
	private static final int CAPTURE_PAD_UP = 10;
	private static final int MAX_CAPTURE_XZ = 64;
	private static final int MAX_CAPTURE_Y = 32;
	private static final int LIVE_DIFF_RADIUS = 5;

	private static boolean registered;
	private static volatile ActiveCase active;
	private static final List<Map<String, Object>> RECORDS = new ArrayList<>();
	private static final Map<String, Integer> GLOBAL_MOVEMENTS = new TreeMap<>();
	private static final Map<String, Map<String, Object>> GLOBAL_NON_FULL = new LinkedHashMap<>();

	private NavBaseline() {
	}

	static Path outDir() {
		String raw = System.getProperty("blockagent.test.navBaselineOut");
		return raw == null || raw.isBlank() ? null : Path.of(raw.strip());
	}

	static boolean enabled() {
		return outDir() != null;
	}

	private static synchronized void ensureRegistered() {
		if (registered) return;
		registered = true;
		ClientTickEvents.END_CLIENT_TICK.register(NavBaseline::onClientTick);
	}

	static void beginCase(String caseName, TestKit k) {
		if (!enabled()) return;
		ensureRegistered();
		int logMark = 0;
		try {
			logMark = TestKit.mark(k);
		} catch (Exception ignored) {
		}
		active = new ActiveCase(caseName, NavAcceptance.CASES.contains(caseName), System.nanoTime(), logMark);
	}

	static void endCase(String caseName, TestKit k, boolean passed, String error) {
		ActiveCase cur = active;
		active = null;
		if (!enabled() || cur == null || !cur.caseName.equals(caseName)) return;

		long wallMs = (System.nanoTime() - cur.startNano) / 1_000_000L;
		int unstuckCount = 0;
		try {
			String log = TestKit.since(k, cur.logMark);
			unstuckCount = countOccurrences(log, "\"action\":\"unstuck_start\"");
		} catch (Exception ignored) {
		}

		int broken = 0;
		int placed = 0;
		if (cur.captured && k != null) {
			int[] diff = k.ctx.computeOnClient(mc -> cur.diffWorld(mc.level));
			broken = diff[0];
			placed = diff[1];
		}

		for (var e : cur.movements.entrySet()) {
			GLOBAL_MOVEMENTS.merge(e.getKey(), e.getValue(), Integer::sum);
		}
		for (var e : cur.nonFullSamples.entrySet()) {
			GLOBAL_NON_FULL.putIfAbsent(e.getKey(), e.getValue());
		}

		Map<String, Object> rec = new LinkedHashMap<>();
		rec.put("case", caseName);
		rec.put("inNavAcceptance", cur.inNavAcceptance);
		rec.put("passed", passed);
		if (error != null) rec.put("error", error);
		rec.put("wallMs", wallMs);
		rec.put("ticks", cur.ticks);
		rec.put("navBusyTicks", cur.navBusyTicks);
		rec.put("pathCount", cur.pathCount);
		rec.put("replanCount", Math.max(0, cur.pathCount - 1));
		rec.put("blocksBroken", cur.liveBroken.size());
		rec.put("blocksPlaced", cur.livePlaced.size());
		rec.put("worldDiffBroken", broken);
		rec.put("worldDiffPlaced", placed);
		rec.put("unstuckCount", unstuckCount);
		rec.put("damageTaken", Math.round(cur.damageTaken * 10.0) / 10.0);
		rec.put("minHp", cur.minHp == Float.MAX_VALUE ? null : Math.round(cur.minHp * 10.0) / 10.0);
		rec.put("movements", cur.movements);
		rec.put("nonFullContactCount", cur.nonFullSamples.size());
		rec.put("capturedMap", cur.capturedMapName);
		RECORDS.add(rec);

		if (cur.captured && cur.capturedTag != null) {
			writeCapture(cur, passed, broken, placed);
		}
	}

	static void finish() {
		Path dir = outDir();
		if (dir == null) return;
		try {
			Files.createDirectories(dir);
			List<Map<String, Object>> navOnly = RECORDS.stream()
				.filter(r -> Boolean.TRUE.equals(r.get("inNavAcceptance")))
				.toList();
			long navPassed = navOnly.stream().filter(r -> Boolean.TRUE.equals(r.get("passed"))).count();

			Map<String, Object> summary = new LinkedHashMap<>();
			summary.put("engine", System.getProperty("blockagent.nav", "baritone"));
			summary.put("totalCases", RECORDS.size());
			summary.put("navAcceptanceCount", navOnly.size());
			summary.put("navAcceptancePassed", navPassed);
			summary.put("movementsUsed", GLOBAL_MOVEMENTS);
			summary.put("nonFullDistinctCount", GLOBAL_NON_FULL.size());
			summary.put("navCases", navOnly);
			summary.put("allCases", RECORDS);
			Files.writeString(dir.resolve("baseline-summary.json"), GSON.toJson(summary) + "\n", StandardCharsets.UTF_8);

			Map<String, Object> nonFullDoc = new LinkedHashMap<>();
			nonFullDoc.put("count", GLOBAL_NON_FULL.size());
			nonFullDoc.put("entries", new ArrayList<>(GLOBAL_NON_FULL.values()));
			Files.writeString(dir.resolve("non-full-blocks.json"), GSON.toJson(nonFullDoc) + "\n", StandardCharsets.UTF_8);

			System.out.println("[nav-baseline] 已寫入 " + dir.toAbsolutePath()
				+ " (@nav=" + navPassed + "/" + navOnly.size()
				+ ", total=" + RECORDS.size()
				+ ", movements=" + GLOBAL_MOVEMENTS
				+ ", nonFullDistinct=" + GLOBAL_NON_FULL.size() + ")");
		} catch (IOException e) {
			System.out.println("[nav-baseline] 寫入基準報告失敗：" + e);
		}
	}

	private static void writeCapture(ActiveCase cur, boolean passed, int broken, int placed) {
		Path mapsDir = outDir().resolve("maps");
		try {
			Files.createDirectories(mapsDir);
			NbtIo.writeCompressed(cur.capturedTag, mapsDir.resolve(cur.capturedMapName + ".nbt"));
			Map<String, Object> meta = new LinkedHashMap<>();
			meta.put("case", cur.caseName);
			meta.put("inNavAcceptance", cur.inNavAcceptance);
			meta.put("passed", passed);
			meta.put("dimension", cur.dimension);
			meta.put("origin", posList(cur.captureOrigin));
			meta.put("size", List.of(cur.captureSize.getX(), cur.captureSize.getY(), cur.captureSize.getZ()));
			meta.put("start", posList(cur.captureStart));
			if (cur.captureGoal != null) meta.put("routeEnd", posList(cur.captureGoal));
			meta.put("scaffoldCount", cur.scaffoldCount);
			meta.put("pathRules", cur.pathRulesSummary);
			meta.put("ownedBlocks", cur.ownedPositions);
			meta.put("loadedChunks", cur.loadedChunks);
			meta.put("movements", cur.movements);
			meta.put("blocksBroken", broken);
			meta.put("blocksPlaced", placed);
			meta.put("visitedBoundsMin", posList(cur.minVisited));
			meta.put("visitedBoundsMax", posList(cur.maxVisited));
			Files.writeString(mapsDir.resolve(cur.capturedMapName + ".meta.json"), GSON.toJson(meta) + "\n", StandardCharsets.UTF_8);
		} catch (IOException e) {
			System.out.println("[nav-baseline] 寫入地圖 " + cur.capturedMapName + " 失敗：" + e);
		}
	}

	private static void onClientTick(Minecraft mc) {
		ActiveCase cur = active;
		if (cur == null || mc.player == null || mc.level == null) return;
		Agent agent = Agent.get();
		if (agent == null) return;

		cur.ticks++;
		float hp = mc.player.getHealth();
		if (hp < cur.minHp) cur.minHp = hp;
		if (cur.lastHp >= 0 && hp < cur.lastHp) cur.damageTaken += (cur.lastHp - hp);
		cur.lastHp = hp;

		BlockPos feet = mc.player.blockPosition();
		cur.recordVisited(feet);
		int dx = cur.lastFeet == null ? 0 : Integer.compare(feet.getX(), cur.lastFeet.getX());
		int dy = cur.lastFeet == null ? 0 : Integer.compare(feet.getY(), cur.lastFeet.getY());
		int dz = cur.lastFeet == null ? 0 : Integer.compare(feet.getZ(), cur.lastFeet.getZ());
		boolean moved = cur.lastFeet != null && !feet.equals(cur.lastFeet);
		cur.lastFeet = feet;

		boolean busy = agent.nav.busy();
		if (busy) cur.navBusyTicks++;

		var executor = agent.nav instanceof BaritoneNav ? BaritoneNav.baritone().getPathingBehavior().getCurrent() : null;
		if (executor != null) {
			var path = executor.getPath();
			int pathId = System.identityHashCode(path);
			if (pathId != cur.lastPathId) {
				cur.pathCount++;
				cur.lastPathId = pathId;
				cur.lastStepIndex = -1;
			}
			int posIdx = executor.getPosition();
			List<IMovement> moves = path.movements();
			if (posIdx >= 0 && posIdx < moves.size() && posIdx != cur.lastStepIndex) {
				cur.lastStepIndex = posIdx;
				String moveName = moves.get(posIdx).getClass().getSimpleName();
				cur.movements.merge(moveName, 1, Integer::sum);
			}
		} else if (agent.nav instanceof OwnNav own) {
			// 終點相同的重算也要數到，所以數引擎採用過的路線，不比終點座標
			if (cur.ownRoutesAtStart < 0) cur.ownRoutesAtStart = own.routesAdopted();
			cur.pathCount = own.routesAdopted() - cur.ownRoutesAtStart;
		}

		// 第一次導航啟動時擷取起始地形(此時測試場地的牆壁、門、水、岩漿都已佈置完成)
		if (!cur.captured && (busy || executor != null)) {
			BlockPos rawDest = executor != null ? executor.getPath().getDest() : agent.nav.routeEnd();
			BlockPos dest = rawDest == null ? null : new BlockPos(rawDest.getX(), rawDest.getY(), rawDest.getZ());
			cur.captureInitial(mc, agent, feet, dest);
		} else if (cur.captured && cur.captureGoal == null && executor != null) {
			BlockPos rawDest = executor.getPath().getDest();
			if (rawDest != null) cur.captureGoal = new BlockPos(rawDest.getX(), rawDest.getY(), rawDest.getZ());
		}

		if (cur.captured && busy) {
			cur.trackLiveChanges(mc.level, feet);
		}

		if (moved || busy) {
			cur.sampleNonFullBlocks(mc.level, feet, dx, dy, dz);
		}
	}

	private static List<Integer> posList(BlockPos p) {
		return p == null ? null : List.of(p.getX(), p.getY(), p.getZ());
	}

	private static int countOccurrences(String text, String needle) {
		int count = 0;
		int idx = 0;
		while ((idx = text.indexOf(needle, idx)) >= 0) {
			count++;
			idx += needle.length();
		}
		return count;
	}

	private static final class ActiveCase {
		final String caseName;
		final boolean inNavAcceptance;
		final long startNano;
		final int logMark;

		int ticks;
		int navBusyTicks;
		int pathCount;
		/** 自寫引擎在這個情境開始時已採用過的路線數；還沒記是 -1。 */
		int ownRoutesAtStart = -1;
		int lastPathId;
		int lastStepIndex = -1;
		float lastHp = -1;
		float minHp = Float.MAX_VALUE;
		double damageTaken;
		BlockPos lastFeet;
		BlockPos minVisited;
		BlockPos maxVisited;
		final Map<String, Integer> movements = new TreeMap<>();
		final Map<String, Map<String, Object>> nonFullSamples = new LinkedHashMap<>();

		boolean captured;
		String capturedMapName;
		String dimension;
		BlockPos captureOrigin;
		Vec3i captureSize;
		BlockPos captureStart;
		BlockPos captureGoal;
		int scaffoldCount;
		Map<String, Object> pathRulesSummary;
		List<List<Integer>> ownedPositions;
		List<List<Integer>> loadedChunks;
		CompoundTag capturedTag;
		Map<BlockPos, BlockState> initialSnapshot;
		Map<BlockPos, BlockState> lastSeen = new HashMap<>();
		final Set<BlockPos> liveBroken = new LinkedHashSet<>();
		final Set<BlockPos> livePlaced = new LinkedHashSet<>();

		ActiveCase(String caseName, boolean inNavAcceptance, long startNano, int logMark) {
			this.caseName = caseName;
			this.inNavAcceptance = inNavAcceptance;
			this.startNano = startNano;
			this.logMark = logMark;
		}

		void recordVisited(BlockPos p) {
			if (minVisited == null) {
				minVisited = p.immutable();
				maxVisited = p.immutable();
			} else {
				minVisited = new BlockPos(Math.min(minVisited.getX(), p.getX()), Math.min(minVisited.getY(), p.getY()), Math.min(minVisited.getZ(), p.getZ()));
				maxVisited = new BlockPos(Math.max(maxVisited.getX(), p.getX()), Math.max(maxVisited.getY(), p.getY()), Math.max(maxVisited.getZ(), p.getZ()));
			}
		}

		void captureInitial(Minecraft mc, Agent agent, BlockPos start, BlockPos dest) {
			captured = true;
			Level level = mc.level;
			dimension = level.dimension().identifier().toString();
			captureStart = start.immutable();
			captureGoal = dest == null ? null : dest.immutable();

			int minX = start.getX(), maxX = start.getX();
			int minY = start.getY(), maxY = start.getY();
			int minZ = start.getZ(), maxZ = start.getZ();
			if (dest != null) {
				minX = Math.min(minX, dest.getX());
				maxX = Math.max(maxX, dest.getX());
				minY = Math.min(minY, dest.getY());
				maxY = Math.max(maxY, dest.getY());
				minZ = Math.min(minZ, dest.getZ());
				maxZ = Math.max(maxZ, dest.getZ());
			}
			minX -= CAPTURE_PAD_XZ;
			maxX += CAPTURE_PAD_XZ;
			minY = Math.max(level.getMinY(), minY - CAPTURE_PAD_DOWN);
			maxY = Math.min(level.getMaxY(), maxY + CAPTURE_PAD_UP);
			minZ -= CAPTURE_PAD_XZ;
			maxZ += CAPTURE_PAD_XZ;

			if (maxX - minX + 1 > MAX_CAPTURE_XZ) {
				int mid = (minX + maxX) / 2;
				minX = mid - MAX_CAPTURE_XZ / 2;
				maxX = minX + MAX_CAPTURE_XZ - 1;
			}
			if (maxZ - minZ + 1 > MAX_CAPTURE_XZ) {
				int mid = (minZ + maxZ) / 2;
				minZ = mid - MAX_CAPTURE_XZ / 2;
				maxZ = minZ + MAX_CAPTURE_XZ - 1;
			}
			if (maxY - minY + 1 > MAX_CAPTURE_Y) {
				int mid = (minY + maxY) / 2;
				minY = Math.max(level.getMinY(), mid - MAX_CAPTURE_Y / 2);
				maxY = Math.min(level.getMaxY(), minY + MAX_CAPTURE_Y - 1);
			}

			captureOrigin = new BlockPos(minX, minY, minZ);
			captureSize = new Vec3i(maxX - minX + 1, maxY - minY + 1, maxZ - minZ + 1);

			StructureTemplate template = new StructureTemplate();
			template.fillFromWorld(level, captureOrigin, captureSize, false, List.of(Blocks.VOID_AIR));
			capturedTag = template.save(new CompoundTag());
			capturedMapName = caseName.replaceAll("[^a-zA-Z0-9._-]", "_");

			// 記錄範圍內初始狀態與已載入區塊，供收尾計算挖放格數
			initialSnapshot = new HashMap<>();
			Set<Long> seenChunks = new LinkedHashSet<>();
			loadedChunks = new ArrayList<>();
			ownedPositions = new ArrayList<>();
			for (int x = minX; x <= maxX; x++) {
				for (int z = minZ; z <= maxZ; z++) {
					int cx = x >> 4, cz = z >> 4;
					long ck = net.minecraft.world.level.ChunkPos.pack(cx, cz);
					if (seenChunks.add(ck) && level.hasChunk(cx, cz)) {
						loadedChunks.add(List.of(cx, cz));
					}
					if (!level.hasChunk(cx, cz)) continue;
					for (int y = minY; y <= maxY; y++) {
						BlockPos p = new BlockPos(x, y, z);
						BlockState s = level.getBlockState(p);
						initialSnapshot.put(p, s);
						lastSeen.put(p, s);
						if (agent.ledger.isOwned(dimension, OwnershipLedger.pack(x, y, z))) {
							ownedPositions.add(List.of(x, y, z));
						}
					}
				}
			}

			int sc = 0;
			for (Item item : agent.nav.scaffoldItems()) {
				sc += mc.player.getInventory().countItem(item);
			}
			scaffoldCount = sc;

			PathPolicy policy = agent.nav.policy();
			PathRules rules = policy == null ? PathRules.FREE : policy.rules();
			pathRulesSummary = new LinkedHashMap<>();
			pathRulesSummary.put("breaks", rules.breaks());
			pathRulesSummary.put("places", rules.places());
			pathRulesSummary.put("sprints", rules.sprints());
			pathRulesSummary.put("maxFall", rules.maxFall());
			pathRulesSummary.put("cheapScaffold", rules.cheapScaffold());
			pathRulesSummary.put("portals", rules.portals());
		}

		void trackLiveChanges(Level level, BlockPos feet) {
			if (level == null) return;
			for (int dx = -LIVE_DIFF_RADIUS; dx <= LIVE_DIFF_RADIUS; dx++) {
				for (int dy = -2; dy <= 4; dy++) {
					for (int dz = -LIVE_DIFF_RADIUS; dz <= LIVE_DIFF_RADIUS; dz++) {
						BlockPos p = feet.offset(dx, dy, dz);
						if (!level.hasChunk(p.getX() >> 4, p.getZ() >> 4)) continue;
						BlockState now = level.getBlockState(p);
						BlockState prev = lastSeen.put(p, now);
						if (prev == null || prev.equals(now)) continue;
						boolean prevAir = prev.isAir() || prev.canBeReplaced();
						boolean nowAir = now.isAir() || now.canBeReplaced();
						if (!prevAir && nowAir) liveBroken.add(p.immutable());
						else if (prevAir && !nowAir) livePlaced.add(p.immutable());
					}
				}
			}
		}

		int[] diffWorld(Level level) {
			if (initialSnapshot == null || level == null) return new int[]{0, 0};
			int broken = 0;
			int placed = 0;
			for (var e : initialSnapshot.entrySet()) {
				BlockPos p = e.getKey();
				if (!level.hasChunk(p.getX() >> 4, p.getZ() >> 4)) continue;
				BlockState before = e.getValue();
				BlockState after = level.getBlockState(p);
				if (before.equals(after)) continue;
				boolean beforeAir = before.isAir() || before.canBeReplaced();
				boolean afterAir = after.isAir() || after.canBeReplaced();
				if (!beforeAir && afterAir) broken++;
				else if (beforeAir && !afterAir) placed++;
			}
			return new int[]{broken, placed};
		}

		void sampleNonFullBlocks(Level level, BlockPos feet, int dx, int dy, int dz) {
			String moveDir = dx + "," + dy + "," + dz;
			checkContact(level, feet.below(), "floor", moveDir);
			checkContact(level, feet, "feet", moveDir);
			checkContact(level, feet.above(), "head", moveDir);
			checkContact(level, feet.above(2), "overhead", moveDir);
			for (Direction dir : Direction.Plane.HORIZONTAL) {
				checkContact(level, feet.relative(dir), "adj_feet_" + dir.getName(), moveDir);
				checkContact(level, feet.above().relative(dir), "adj_head_" + dir.getName(), moveDir);
			}
		}

		private void checkContact(Level level, BlockPos p, String role, String moveDir) {
			if (!level.hasChunk(p.getX() >> 4, p.getZ() >> 4)) return;
			BlockState state = level.getBlockState(p);
			if (state.isAir()) return;
			var shape = state.getCollisionShape(level, p);
			if (Block.isShapeFullBlock(shape)) return;

			String stateStr = state.toString();
			boolean highlight = state.getBlock() instanceof StairBlock || state.getBlock() instanceof ChestBlock;
			String key = caseName + "|" + role + "|" + stateStr + "|" + moveDir;
			if (nonFullSamples.containsKey(key)) return;

			Map<String, Object> entry = new LinkedHashMap<>();
			entry.put("case", caseName);
			entry.put("role", role);
			entry.put("state", stateStr);
			entry.put("moveDir", moveDir);
			entry.put("pos", posList(p));
			entry.put("collisionEmpty", shape.isEmpty());
			if (!shape.isEmpty()) {
				entry.put("minY", shape.min(Direction.Axis.Y));
				entry.put("maxY", shape.max(Direction.Axis.Y));
				entry.put("boxCount", shape.toAabbs().size());
			}
			if (highlight || role.equals("floor") || role.equals("feet") || role.equals("head") || role.equals("overhead")) {
				Map<String, String> adj = new LinkedHashMap<>();
				for (Direction d : Direction.values()) {
					BlockState ns = level.getBlockState(p.relative(d));
					if (!ns.isAir()) adj.put(d.getName(), ns.toString());
				}
				entry.put("adjacent", adj);
			}
			nonFullSamples.put(key, entry);
		}
	}
}
