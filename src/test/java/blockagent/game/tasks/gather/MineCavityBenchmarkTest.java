package blockagent.game.tasks.gather;

import blockagent.core.Event;
import blockagent.core.nav.Goal;
import blockagent.fake.FakeClient;
import blockagent.game.nav.Goals;
import blockagent.game.nav.NavTrace;
import blockagent.game.nav.OwnNav;
import blockagent.game.nav.PathPolicy;
import blockagent.game.nav.StructureMap;
import blockagent.game.tasks.TaskHarness;
import blockagent.game.tasks.move.GotoTask;
import blockagent.game.world.WorkSite;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 採礦空間形狀與實收資源基準測試：使用正式 {@link OwnNav}、{@code RuleGuard} 與 {@link FakeClient}，
 * 在 8 類多樣地下地形(含固定隨機種子三維分布與實機擷取的天然洞穴)上記錄採掘前後剖面圖、
 * 目標/實收/額外挖掘/墊腳消耗/耗時、空間連通性與開闊度指標，以及採後 {@code goto} 返回起點結果。
 */
class MineCavityBenchmarkTest {
	private static final int MINE_TICK_LIMIT = 8000;
	private static final int RETURN_TICK_LIMIT = 2000;
	private static final Path NATURAL_CAVE_NBT = Path.of("src/test/resources/blockagent/mine/natural-cave.nbt");
	private static final Path NATURAL_CAVE_META = Path.of("src/test/resources/blockagent/mine/natural-cave.meta.json");

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private record Box(int x1, int y1, int z1, int x2, int y2, int z2) {
	}

	private record Diff(int targetDug, int extraDug, int placed, int exposedLava) {
	}

	private record CavityMetrics(int walkableCells, int components, double avgOpenNeighbors,
								 double narrowCorridorRatio, int thinDividersLeft) {
	}

	private static final class Rig {
		final TaskHarness h;
		final FakeClient c;
		OwnNav nav;
		final Map<BlockPos, Block> before = new LinkedHashMap<>();
		final Box bounds;
		final BlockPos origin;
		final List<Block> targetBlocks;
		final Set<Block> targetSet;
		final Set<Block> otherOres;

		Rig(Box bounds, BlockPos origin, List<Block> targetBlocks, Set<Block> otherOres) {
			this.bounds = bounds;
			this.origin = origin;
			this.targetBlocks = List.copyOf(targetBlocks);
			this.targetSet = Set.copyOf(targetBlocks);
			this.otherOres = otherOres;
			h = new TaskHarness((claims, body, hands, guard, tracker, actionLog) -> {
				try {
					actionLog.open(Files.createTempDirectory("mine-bench"));
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
				nav = new OwnNav(this::policy, () -> false, this::tickNow, claims, body, hands, guard, tracker, actionLog,
					_ -> false, _ -> { }, new NavTrace(null));
				return nav;
			});
			c = new FakeClient(h);
			h.afterTasks = () -> {
				nav.sync();
				nav.tick(c.mc);
				h.kit.hands.commit(c.mc);
			};
			c.drops(Blocks.STONE, Items.COBBLESTONE, 1);
			c.drops(Blocks.DEEPSLATE, Items.COBBLED_DEEPSLATE, 1);
			c.drops(Blocks.IRON_ORE, Items.RAW_IRON, 1);
			c.drops(Blocks.DEEPSLATE_IRON_ORE, Items.RAW_IRON, 1);
			c.drops(Blocks.COAL_ORE, Items.COAL, 1);
			c.drops(Blocks.DEEPSLATE_COAL_ORE, Items.COAL, 1);
			c.drops(Blocks.COPPER_ORE, Items.RAW_COPPER, 1);
			c.drops(Blocks.DEEPSLATE_COPPER_ORE, Items.RAW_COPPER, 1);
			c.drops(Blocks.GOLD_ORE, Items.RAW_GOLD, 1);
			c.drops(Blocks.DEEPSLATE_GOLD_ORE, Items.RAW_GOLD, 1);
			c.drops(Blocks.DIRT, Items.DIRT, 1);
			c.drops(Blocks.GRAVEL, Items.GRAVEL, 1);
			c.drops(Blocks.GRANITE, Items.GRANITE, 1);
			c.drops(Blocks.DIORITE, Items.DIORITE, 1);
			c.drops(Blocks.ANDESITE, Items.ANDESITE, 1);
			c.drops(Blocks.TUFF, Items.TUFF, 1);
			c.standAt(origin.getX() + 0.5, origin.getY(), origin.getZ() + 0.5);
		}

		private long tickNow() {
			return h.tick;
		}

		private PathPolicy policy() {
			WorkSite site = h.runner.policy().site().get();
			PathPolicy.BreakRule breaks = new PathPolicy.BreakRule() {
				@Override
				public boolean allows(int x, int y, int z, BlockState state) {
					return h.kit.guard.canPathBreak(site, x, y, z, state);
				}

				@Override
				public boolean ownScaffold(int x, int y, int z, BlockState state) {
					return h.kit.guard.isPathScaffold(x, y, z, state);
				}
			};
			Set<Item> excluded = new HashSet<>(site.protectedItems());
			excluded.addAll(h.kit.carry.recentHarvest());
			return new PathPolicy(h.runner.runningPolicy().path().get(), site::noScaffoldAt, breaks,
				List.of(), Map.of(), List.of(), false, excluded);
		}

		void fill(int x1, int y1, int z1, int x2, int y2, int z2, Block block) {
			for (BlockPos p : BlockPos.betweenClosed(x1, y1, z1, x2, y2, z2)) c.block(p.immutable(), block);
		}

		void snapshotBefore() {
			before.clear();
			for (int y = bounds.y1; y <= bounds.y2; y++) {
				for (int z = bounds.z1; z <= bounds.z2; z++) {
					for (int x = bounds.x1; x <= bounds.x2; x++) {
						BlockPos p = new BlockPos(x, y, z);
						before.put(p, c.serverBlock(p).getBlock());
					}
				}
			}
		}

		Event run(String name, String label, int count, int radius, List<Item> trackedItems,
				  int[] hSlices, Integer vSliceZ) {
			snapshotBefore();
			Map<Item, Integer> invBefore = new LinkedHashMap<>();
			for (Item item : trackedItems) invBefore.put(item, c.count(item));
			float hpBefore = c.player.getHealth();
			long startTick = h.tick;

			MineTask task = new MineTask(h.kit, targetBlocks, label, count, radius, false);
			assertTrue(h.start(task).isOk(), name + " 應能啟動");

			boolean enteredLava = false;
			for (int i = 0; i < MINE_TICK_LIMIT && h.runner.hasActiveTask(); i++) {
				h.tick();
				BlockPos bp = c.player.blockPosition();
				if (c.serverBlock(bp).is(Blocks.LAVA) || c.serverBlock(bp.above()).is(Blocks.LAVA)) {
					enteredLava = true;
				}
			}
			boolean timedOut = h.runner.hasActiveTask();
			if (timedOut) {
				h.runner.cancel("benchmark tick limit");
				h.tick();
			}
			List<Event> ended = h.drain().stream()
				.filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress"))
				.toList();
			assertEquals(1, ended.size(), name + " 結案應只回報一次：" + ended);
			Event endEvent = ended.getFirst();
			long mineTicks = h.tick - startTick;
			BlockPos endPos = c.player.blockPosition().immutable();
			float hpLost = Math.max(0f, hpBefore - c.player.getHealth());

			Diff diff = computeDiff();
			CavityMetrics metrics = measureCavity();
			Map<Item, Integer> invGain = new LinkedHashMap<>();
			for (Item item : trackedItems) invGain.put(item, c.count(item) - invBefore.get(item));
			AABB dropBox = new AABB(bounds.x1 - 4, Math.min(bounds.y1 - 4, c.level.getMinY()), bounds.z1 - 4,
				bounds.x2 + 5, bounds.y2 + 5, bounds.z2 + 5);
			List<ItemEntity> dropsLeft = c.level.getEntitiesOfClass(ItemEntity.class, dropBox);

			System.out.println("=== BENCHMARK: " + name + " ===");
			System.out.println("result=" + endEvent.type() + " " + endEvent.text() + (timedOut ? " [TIMED_OUT]" : ""));
			System.out.printf("time=%dt (%.1fs) endPos=%s enteredLava=%b exposedLava=%d hpLost=%.1f%n",
				mineTicks, mineTicks / 20.0, endPos.toShortString(), enteredLava, diff.exposedLava(), hpLost);
			System.out.printf("blocks: targetDug=%d/%d extraDug=%d (%.2f/target) scaffoldPlaced=%d%n",
				diff.targetDug(), count, diff.extraDug(),
				diff.targetDug() == 0 ? 0.0 : (double) diff.extraDug() / diff.targetDug(),
				diff.placed());
			System.out.printf("cavity: walkable=%d components=%d avgOpen=%.2f/4 narrowRatio=%.1f%% thinDividersLeft=%d%n",
				metrics.walkableCells(), metrics.components(), metrics.avgOpenNeighbors(),
				metrics.narrowCorridorRatio() * 100.0, metrics.thinDividersLeft());
			System.out.println("invGain=" + formatInv(invGain) + " dropsLeft=" + summarizeDrops(dropsLeft));

			for (int y : hSlices) {
				System.out.println("--- horizontal y=" + y + " (before | after) ---");
				printHorizontalPair(y, endPos);
			}
			if (vSliceZ != null) {
				System.out.println("--- vertical z=" + vSliceZ + " (before | after) ---");
				printVerticalPair(vSliceZ, endPos);
			}

			runReturnCheck(origin, trackedItems);
			System.out.println();
			return endEvent;
		}

		private void runReturnCheck(BlockPos returnTo, List<Item> trackedItems) {
			Map<BlockPos, Block> beforeReturn = new LinkedHashMap<>();
			for (int y = bounds.y1; y <= bounds.y2; y++) {
				for (int z = bounds.z1; z <= bounds.z2; z++) {
					for (int x = bounds.x1; x <= bounds.x2; x++) {
						BlockPos p = new BlockPos(x, y, z);
						beforeReturn.put(p, c.serverBlock(p).getBlock());
					}
				}
			}
			Map<Item, Integer> invBefore = new LinkedHashMap<>();
			for (Item item : trackedItems) invBefore.put(item, c.count(item));
			long start = h.tick;

			Goal goal = Goals.at(returnTo);
			GotoTask back = new GotoTask(h.kit, "goto", goal, returnTo.toShortString(), returnTo);
			assertTrue(h.start(back).isOk(), "回程 goto 應能啟動");
			for (int i = 0; i < RETURN_TICK_LIMIT && h.runner.hasActiveTask(); i++) h.tick();
			boolean timedOut = h.runner.hasActiveTask();
			if (timedOut) {
				h.runner.cancel("return limit");
				h.tick();
			}
			Event end = h.drain().stream()
				.filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress"))
				.findFirst().orElse(null);
			int retDug = 0, retPlaced = 0;
			for (var e : beforeReturn.entrySet()) {
				Block now = c.serverBlock(e.getKey()).getBlock();
				if (isSolid(e.getValue()) && !isSolid(now)) retDug++;
				if (!isSolid(e.getValue()) && isSolid(now)) retPlaced++;
			}
			Map<Item, Integer> retInvDelta = new LinkedHashMap<>();
			for (Item item : trackedItems) {
				int delta = c.count(item) - invBefore.get(item);
				if (delta != 0) retInvDelta.put(item, delta);
			}
			System.out.printf("return: ok=%b ticks=%d (%.1fs) dug=%d placed=%d invDelta=%s%s%n",
				end != null && "task_done".equals(end.type()),
				h.tick - start, (h.tick - start) / 20.0,
				retDug, retPlaced, formatInv(retInvDelta),
				timedOut ? " [TIMED_OUT]" : (end != null && !"task_done".equals(end.type()) ? " err=" + end.text() : ""));
		}

		private Diff computeDiff() {
			int targetDug = 0, extraDug = 0, placed = 0, exposedLava = 0;
			for (var e : before.entrySet()) {
				BlockPos p = e.getKey();
				Block oldB = e.getValue();
				Block nowB = c.serverBlock(p).getBlock();
				boolean wasSolid = isSolid(oldB);
				boolean nowSolid = isSolid(nowB);
				if (wasSolid && !nowSolid) {
					if (targetSet.contains(oldB)) targetDug++;
					else extraDug++;
					if (adjacentToBeforeLava(p)) exposedLava++;
				} else if (!wasSolid && nowSolid) {
					placed++;
				}
			}
			return new Diff(targetDug, extraDug, placed, exposedLava);
		}

		/** 統計採掘後範圍內可站空間格的連通分量數、水平平均開放鄰格數、1 格窄道比例與殘留薄隔牆數。 */
		private CavityMetrics measureCavity() {
			Set<BlockPos> walkable = new LinkedHashSet<>();
			int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
			int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
			int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
			for (int y = bounds.y1 + 1; y <= bounds.y2 - 1; y++) {
				for (int z = bounds.z1; z <= bounds.z2; z++) {
					for (int x = bounds.x1; x <= bounds.x2; x++) {
						BlockPos p = new BlockPos(x, y, z);
						if (!isOpen(p) || !isOpen(p.above()) || !isSolidNow(p.below())) continue;
						walkable.add(p);
						minX = Math.min(minX, x);
						maxX = Math.max(maxX, x);
						minY = Math.min(minY, y);
						maxY = Math.max(maxY, y);
						minZ = Math.min(minZ, z);
						maxZ = Math.max(maxZ, z);
					}
				}
			}
			if (walkable.isEmpty()) return new CavityMetrics(0, 0, 0.0, 0.0, 0);

			int components = 0;
			Set<BlockPos> seen = new HashSet<>();
			int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
			for (BlockPos seed : walkable) {
				if (!seen.add(seed)) continue;
				components++;
				Deque<BlockPos> q = new ArrayDeque<>();
				q.add(seed);
				while (!q.isEmpty()) {
					BlockPos cur = q.poll();
					for (int[] d : dirs) {
						for (int dy = -1; dy <= 1; dy++) {
							BlockPos n = cur.offset(d[0], dy, d[1]);
							if (walkable.contains(n) && seen.add(n)) q.add(n);
						}
					}
				}
			}

			int openSum = 0;
			int narrowCount = 0;
			for (BlockPos p : walkable) {
				boolean eOpen = isOpen(p.east()) && isOpen(p.east().above());
				boolean wOpen = isOpen(p.west()) && isOpen(p.west().above());
				boolean sOpen = isOpen(p.south()) && isOpen(p.south().above());
				boolean nOpen = isOpen(p.north()) && isOpen(p.north().above());
				if (eOpen) openSum++;
				if (wOpen) openSum++;
				if (sOpen) openSum++;
				if (nOpen) openSum++;
				boolean nsWall = !nOpen && !sOpen;
				boolean ewWall = !eOpen && !wOpen;
				if (nsWall || ewWall) narrowCount++;
			}

			// 統計採集空間包圍盒內的殘留薄隔牆/石柱(水平相對兩面為空，或三面以上為空，且該欄下方有實心地板)
			Set<BlockPos> visitedDividers = new HashSet<>();
			int thinDividers = 0;
			for (int y = minY; y <= maxY; y++) {
				for (int z = minZ; z <= maxZ; z++) {
					for (int x = minX; x <= maxX; x++) {
						BlockPos p = new BlockPos(x, y, z);
						if (!isSolidNow(p) || !visitedDividers.add(p)) continue;
						boolean eAir = isOpen(p.east());
						boolean wAir = isOpen(p.west());
						boolean sAir = isOpen(p.south());
						boolean nAir = isOpen(p.north());
						int airSides = (eAir ? 1 : 0) + (wAir ? 1 : 0) + (sAir ? 1 : 0) + (nAir ? 1 : 0);
						boolean opposite = (eAir && wAir) || (sAir && nAir);
						if (airSides >= 3 || opposite) thinDividers++;
					}
				}
			}

			double avgOpen = (double) openSum / walkable.size();
			double narrowRatio = (double) narrowCount / walkable.size();
			return new CavityMetrics(walkable.size(), components, avgOpen, narrowRatio, thinDividers);
		}

		private boolean isOpen(BlockPos p) {
			Block b = c.serverBlock(p).getBlock();
			return b == Blocks.AIR || b == Blocks.CAVE_AIR || b == Blocks.VOID_AIR;
		}

		private boolean isSolidNow(BlockPos p) {
			return isSolid(c.serverBlock(p).getBlock());
		}

		private static boolean isSolid(Block b) {
			return b != Blocks.AIR && b != Blocks.CAVE_AIR && b != Blocks.VOID_AIR && b != Blocks.LAVA && b != Blocks.WATER;
		}

		private boolean adjacentToBeforeLava(BlockPos p) {
			for (Direction d : Direction.values()) {
				if (before.getOrDefault(p.relative(d), Blocks.AIR) == Blocks.LAVA) return true;
			}
			return false;
		}

		private void printHorizontalPair(int y, BlockPos endPos) {
			StringBuilder hdr = new StringBuilder("    ");
			for (int x = bounds.x1; x <= bounds.x2; x++) hdr.append(Math.floorMod(x, 10));
			System.out.println(hdr + "  |  " + hdr.substring(4));
			for (int z = bounds.z1; z <= bounds.z2; z++) {
				StringBuilder left = new StringBuilder();
				StringBuilder right = new StringBuilder();
				for (int x = bounds.x1; x <= bounds.x2; x++) {
					BlockPos p = new BlockPos(x, y, z);
					left.append(glyph(before.get(p), p, true, endPos));
					right.append(glyph(c.serverBlock(p).getBlock(), p, false, endPos));
				}
				System.out.printf("%3d %s  |  %s%n", z, left, right);
			}
		}

		private void printVerticalPair(int z, BlockPos endPos) {
			StringBuilder hdr = new StringBuilder("    ");
			for (int x = bounds.x1; x <= bounds.x2; x++) hdr.append(Math.floorMod(x, 10));
			System.out.println(hdr + "  |  " + hdr.substring(4));
			for (int y = bounds.y2; y >= bounds.y1; y--) {
				StringBuilder left = new StringBuilder();
				StringBuilder right = new StringBuilder();
				for (int x = bounds.x1; x <= bounds.x2; x++) {
					BlockPos p = new BlockPos(x, y, z);
					left.append(glyph(before.get(p), p, true, endPos));
					right.append(glyph(c.serverBlock(p).getBlock(), p, false, endPos));
				}
				System.out.printf("%3d %s  |  %s%n", y, left, right);
			}
		}

		private char glyph(Block b, BlockPos p, boolean isBefore, BlockPos endPos) {
			if (isBefore && p.equals(origin)) return 'P';
			if (!isBefore && p.equals(endPos)) return '@';
			if (b == Blocks.AIR || b == Blocks.CAVE_AIR || b == Blocks.VOID_AIR) return '.';
			if (b == Blocks.LAVA) return '~';
			if (b == Blocks.WATER) return 'w';
			if (!isBefore && !isSolid(before.getOrDefault(p, Blocks.AIR))) return '+';
			if (targetSet.contains(b)) return 'I';
			if (otherOres.contains(b)) return 'C';
			if (b == Blocks.DIRT) return 'd';
			return '#';
		}

		private static String summarizeDrops(List<ItemEntity> drops) {
			if (drops.isEmpty()) return "none";
			Map<Item, Integer> counts = new LinkedHashMap<>();
			for (ItemEntity e : drops) counts.merge(e.getItem().getItem(), e.getItem().getCount(), Integer::sum);
			return formatInv(counts);
		}

		private static String formatInv(Map<Item, Integer> map) {
			if (map.isEmpty()) return "none";
			StringBuilder sb = new StringBuilder();
			for (var e : map.entrySet()) {
				if (!sb.isEmpty()) sb.append(',');
				sb.append(e.getKey()).append(':').append(e.getValue());
			}
			return sb.toString();
		}
	}

	/** 1. 多群相同礦物水平散布(4 群共 16 格)。 */
	@Test
	void s1_horizontalScatteredVeins() {
		Box b = new Box(-6, 62, -6, 10, 67, 6);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), List.of(Blocks.IRON_ORE), Set.of());
		r.fill(-10, 60, -10, 14, 70, 10, Blocks.STONE);
		r.fill(-1, 64, -1, 1, 66, 1, Blocks.AIR);
		// 四群鐵礦散布在不同象限(各 2×2 = 4 格)
		r.fill(4, 64, -4, 5, 65, -4, Blocks.IRON_ORE);
		r.fill(5, 64, 4, 6, 65, 4, Blocks.IRON_ORE);
		r.fill(8, 64, 0, 9, 65, 0, Blocks.IRON_ORE);
		r.fill(-4, 64, 3, -3, 65, 3, Blocks.IRON_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		Event end = r.run("s1_horizontalScatteredVeins", "iron_ore", 16, 16,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.DIRT), new int[]{64, 65}, 0);
		assertFalse(end.text().isEmpty());
	}

	/** 2. 多群礦物具有不同高度(下中上 3 層共 12 格)。 */
	@Test
	void s2_multiHeightVeins() {
		Box b = new Box(-3, 59, -4, 9, 71, 4);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), List.of(Blocks.IRON_ORE), Set.of());
		r.fill(-7, 57, -8, 13, 73, 8, Blocks.STONE);
		r.fill(-1, 64, -1, 1, 66, 1, Blocks.AIR);
		r.fill(3, 61, 0, 4, 62, 0, Blocks.IRON_ORE);
		r.fill(5, 64, -1, 6, 65, -1, Blocks.IRON_ORE);
		r.fill(6, 67, 1, 7, 68, 1, Blocks.IRON_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		Event end = r.run("s2_multiHeightVeins", "iron_ore", 12, 16,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.DIRT), new int[]{61, 64, 67}, 0);
		assertFalse(end.text().isEmpty());
	}

	/** 3. 多種礦物混雜(目標鐵礦 8 格與煤、銅、金交錯)。 */
	@Test
	void s3_mixedOresCluster() {
		Box b = new Box(-2, 62, -4, 9, 67, 4);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), List.of(Blocks.IRON_ORE),
			Set.of(Blocks.COAL_ORE, Blocks.COPPER_ORE, Blocks.GOLD_ORE));
		r.fill(-6, 60, -8, 13, 70, 8, Blocks.STONE);
		r.fill(-1, 64, -1, 1, 66, 1, Blocks.AIR);
		// 交錯排列的鐵(8)、煤(6)、銅(6)、金(4)
		int[][] iron = {{4, 64, 0}, {4, 65, 0}, {5, 64, -2}, {5, 65, -2}, {6, 64, 1}, {6, 65, 1}, {7, 64, -1}, {7, 65, -1}};
		int[][] coal = {{3, 64, 0}, {3, 65, 0}, {4, 64, -1}, {4, 65, -1}, {5, 64, 1}, {5, 65, 1}};
		int[][] copper = {{4, 64, 1}, {4, 65, 1}, {5, 64, -1}, {5, 65, -1}, {6, 64, -2}, {6, 65, -2}};
		int[][] gold = {{6, 64, 0}, {6, 65, 0}, {7, 64, 1}, {7, 65, 1}};
		for (int[] p : iron) r.c.block(new BlockPos(p[0], p[1], p[2]), Blocks.IRON_ORE);
		for (int[] p : coal) r.c.block(new BlockPos(p[0], p[1], p[2]), Blocks.COAL_ORE);
		for (int[] p : copper) r.c.block(new BlockPos(p[0], p[1], p[2]), Blocks.COPPER_ORE);
		for (int[] p : gold) r.c.block(new BlockPos(p[0], p[1], p[2]), Blocks.GOLD_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		Event end = r.run("s3_mixedOresCluster", "iron_ore", 8, 16,
			List.of(Items.RAW_IRON, Items.COAL, Items.RAW_COPPER, Items.RAW_GOLD, Items.COBBLESTONE, Items.DIRT),
			new int[]{64, 65}, 0);
		assertFalse(end.text().isEmpty());
	}

	/** 4. 礦物分布在同一直線上(沿 +X 軸三組共 12 格)。 */
	@Test
	void s4_collinearVeins() {
		Box b = new Box(-2, 62, -3, 14, 67, 3);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), List.of(Blocks.IRON_ORE), Set.of());
		r.fill(-6, 60, -7, 18, 70, 7, Blocks.STONE);
		r.fill(-1, 64, -1, 1, 66, 1, Blocks.AIR);
		r.fill(3, 64, 0, 4, 65, 0, Blocks.IRON_ORE);
		r.fill(7, 64, 0, 8, 65, 0, Blocks.IRON_ORE);
		r.fill(11, 64, 0, 12, 65, 0, Blocks.IRON_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		Event end = r.run("s4_collinearVeins", "iron_ore", 12, 20,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.DIRT), new int[]{64, 65}, 0);
		assertFalse(end.text().isEmpty());
	}

	/** 5. 兩群礦物中間只隔 1 格石牆(重現 mine_cavity_and_return 的隔牆雙窄道現象)。 */
	@Test
	void s5_thinDividerBetweenTwoVeins() {
		Box b = new Box(-2, 62, -4, 9, 68, 4);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), List.of(Blocks.IRON_ORE), Set.of());
		r.fill(-6, 60, -8, 13, 71, 8, Blocks.STONE);
		r.fill(-1, 64, -1, 3, 66, 1, Blocks.AIR);
		// 兩群鐵礦分居 z=-1 與 z=+1，中間 z=0 留 1 格石牆
		r.fill(5, 64, -1, 6, 65, -1, Blocks.IRON_ORE);
		r.fill(5, 64, 1, 6, 65, 1, Blocks.IRON_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		Event end = r.run("s5_thinDividerBetweenTwoVeins", "iron_ore", 8, 12,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.DIRT), new int[]{64, 65}, 0);
		assertFalse(end.text().isEmpty());
	}

	/** 6. 礦物分布在蜿蜒天然洞穴周圍(4 處共 14 格)。 */
	@Test
	void s6_naturalCavePerimeterVeins() {
		Box b = new Box(-4, 62, -6, 11, 69, 6);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), List.of(Blocks.IRON_ORE), Set.of());
		r.fill(-8, 60, -10, 15, 72, 10, Blocks.STONE);
		// 不規則蜿蜒洞穴
		r.fill(-2, 64, -2, 2, 66, 2, Blocks.AIR);
		r.fill(2, 64, -1, 6, 67, 1, Blocks.AIR);
		r.fill(5, 64, -4, 8, 66, 0, Blocks.AIR);
		r.fill(5, 64, 1, 8, 66, 4, Blocks.AIR);
		// 四處貼壁礦脈(左壁、北轉角、南轉角、洞頂)
		r.fill(-3, 64, 0, -3, 65, 1, Blocks.IRON_ORE); // 4
		r.fill(6, 64, -5, 7, 65, -5, Blocks.IRON_ORE); // 4
		r.fill(9, 64, 2, 9, 65, 3, Blocks.IRON_ORE); // 4
		r.fill(4, 68, 0, 5, 68, 0, Blocks.IRON_ORE); // 2
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		Event end = r.run("s6_naturalCavePerimeterVeins", "iron_ore", 14, 16,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.DIRT), new int[]{64, 65}, 0);
		assertFalse(end.text().isEmpty());
	}

	/** 7. 固定種子的隨機三維礦物分布(seed=2603L，5 團三維鐵礦脈)。 */
	@Test
	void s7_seededRandom3dVeins() {
		Box b = new Box(-6, 59, -7, 10, 69, 7);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), List.of(Blocks.IRON_ORE), Set.of());
		r.fill(-10, 57, -11, 14, 72, 11, Blocks.STONE);
		r.fill(-1, 64, -1, 1, 66, 1, Blocks.AIR);
		Random rng = new Random(2603L);
		Set<BlockPos> placedOres = new LinkedHashSet<>();
		for (int v = 0; v < 5; v++) {
			int cx = -3 + rng.nextInt(11);
			int cy = 62 + rng.nextInt(5);
			int cz = -5 + rng.nextInt(11);
			if (Math.abs(cx) <= 1 && Math.abs(cz) <= 1 && cy >= 64 && cy <= 66) cx = 4;
			for (int k = 0; k < 4; k++) {
				int ox = cx + rng.nextInt(2);
				int oy = cy + rng.nextInt(2);
				int oz = cz + rng.nextInt(2);
				BlockPos op = new BlockPos(ox, oy, oz);
				r.c.block(op, Blocks.IRON_ORE);
				placedOres.add(op);
			}
		}
		int total = placedOres.size();
		int ask = Math.min(16, total);
		System.out.println("[seed=2603L] generated " + total + " iron_ore blocks, requesting " + ask);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 24);

		Event end = r.run("s7_seededRandom3dVeins", "iron_ore", ask, 16,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.DIRT), new int[]{63, 64, 65}, 0);
		assertFalse(end.text().isEmpty());
	}

	/** 8. 實際遊戲擷取的天然地下洞穴地形(src/test/resources/blockagent/mine/natural-cave.nbt)。 */
	@Test
	void s8_capturedNaturalUnderground() throws IOException {
		JsonObject meta = JsonParser.parseString(Files.readString(NATURAL_CAVE_META, StandardCharsets.UTF_8)).getAsJsonObject();
		JsonArray o = meta.getAsJsonArray("origin");
		JsonArray sz = meta.getAsJsonArray("size");
		JsonArray st = meta.getAsJsonArray("start");
		BlockPos mapOrigin = new BlockPos(o.get(0).getAsInt(), o.get(1).getAsInt(), o.get(2).getAsInt());
		BlockPos start = new BlockPos(st.get(0).getAsInt(), st.get(1).getAsInt(), st.get(2).getAsInt());
		int ironCount = meta.get("ironOreCount").getAsInt();
		StructureMap map = StructureMap.read(NATURAL_CAVE_NBT, mapOrigin, BuiltInRegistries.BLOCK);

		Box b = new Box(mapOrigin.getX(), mapOrigin.getY(), mapOrigin.getZ(),
			mapOrigin.getX() + sz.get(0).getAsInt() - 1,
			mapOrigin.getY() + sz.get(1).getAsInt() - 1,
			mapOrigin.getZ() + sz.get(2).getAsInt() - 1);
		Rig r = new Rig(b, start, List.of(Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE),
			Set.of(Blocks.COAL_ORE, Blocks.COPPER_ORE, Blocks.GOLD_ORE,
				Blocks.DEEPSLATE_COAL_ORE, Blocks.DEEPSLATE_COPPER_ORE, Blocks.DEEPSLATE_GOLD_ORE));
		// 封住 NBT 擷取範圍底面以避免邊界外假虛空；真實深裂谷掉落無法撿取由 MineScenariosTest.undergroundChasmUncollectableDrops 另行驗證
		r.fill(b.x1, b.y1 - 1, b.z1, b.x2, b.y1 - 1, b.z2, Blocks.BEDROCK);
		List<BlockPos> ores = new ArrayList<>();
		for (var e : map.blocks().entrySet()) {
			r.c.block(e.getKey(), e.getValue());
			Block bl = e.getValue().getBlock();
			if (bl == Blocks.IRON_ORE || bl == Blocks.DEEPSLATE_IRON_ORE) ores.add(e.getKey());
		}
		int ask = Math.min(12, ironCount);
		System.out.println("[captured] origin=" + mapOrigin.toShortString() + " start=" + start.toShortString()
			+ " loadedBlocks=" + map.blocks().size() + " ironOresInBox=" + ores.size() + " asking=" + ask);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 32);

		Event end = r.run("s8_capturedNaturalUnderground", "iron_ore", ask, 14,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.COBBLED_DEEPSLATE, Items.DIRT),
			new int[]{start.getY(), start.getY() + 1}, start.getZ());
		assertFalse(end.text().isEmpty());
	}
}
