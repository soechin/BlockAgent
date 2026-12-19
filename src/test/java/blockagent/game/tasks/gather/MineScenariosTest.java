package blockagent.game.tasks.gather;

import blockagent.core.Event;
import blockagent.core.nav.Goal;
import blockagent.fake.FakeClient;
import blockagent.game.nav.Goals;
import blockagent.game.nav.NavTrace;
import blockagent.game.nav.OwnNav;
import blockagent.game.nav.PathPolicy;
import blockagent.game.tasks.TaskHarness;
import blockagent.game.tasks.move.GotoTask;
import blockagent.game.world.WorkSite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 採礦基準情境：接上正式導航({@link OwnNav})、守門員({@code RuleGuard})與 {@link FakeClient}，
 * 驗證 8 個代表情境採掘前後的地形切面、實收數量、額外挖掘量、安全事件與採後脫困回程。
 */
class MineScenariosTest {
	private static final int MINE_TICK_LIMIT = 6000;
	private static final int RETURN_TICK_LIMIT = 2000;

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

	private record OutcomeStats(Event endEvent, Diff diff, Map<Item, Integer> invGain, int dropsLeftCount,
								boolean fellBelowFloor, boolean enteredLava, float hpLost, ReturnStats returnStats) {
	}

	private record ReturnStats(Event endEvent, int dug, int placed, Map<Item, Integer> invDelta) {
	}

	private static final class Rig {
		final TaskHarness h;
		final FakeClient c;
		OwnNav nav;
		final Map<BlockPos, Block> before = new LinkedHashMap<>();
		final Box bounds;
		final Block targetBlock;
		final Set<Block> otherOres;
		final BlockPos origin;

		Rig(Box bounds, BlockPos origin, Block targetBlock, Set<Block> otherOres) {
			this.bounds = bounds;
			this.origin = origin;
			this.targetBlock = targetBlock;
			this.otherOres = otherOres;
			h = new TaskHarness((claims, body, hands, guard, tracker, actionLog) -> {
				try {
					actionLog.open(Files.createTempDirectory("mine-scenario"));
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
			// 明確設定常見方塊掉落物
			c.drops(Blocks.STONE, Items.COBBLESTONE, 1);
			c.drops(Blocks.IRON_ORE, Items.RAW_IRON, 1);
			c.drops(Blocks.COAL_ORE, Items.COAL, 1);
			c.drops(Blocks.COPPER_ORE, Items.RAW_COPPER, 1);
			c.drops(Blocks.END_STONE, Items.END_STONE, 1);
			c.drops(Blocks.DIRT, Items.DIRT, 1);
			c.standAt(origin.getX() + 0.5, origin.getY(), origin.getZ() + 0.5);
		}

		private long tickNow() {
			return h.tick;
		}

		/** 與 Agent.pathPolicy 相同的組裝方式：帶入目前任務宣告的 WorkSite。 */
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
			java.util.Set<Item> excluded = new java.util.HashSet<>(site.protectedItems());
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

		OutcomeStats runMine(String name, String label, int count, int radius, List<Item> trackedItems,
							 int safeFloorY, BlockPos returnTo, int[] hSlices, Integer vSliceZ) {
			snapshotBefore();
			Map<Item, Integer> invBefore = new LinkedHashMap<>();
			for (Item item : trackedItems) invBefore.put(item, c.count(item));
			float hpBefore = c.player.getHealth();
			long startTick = h.tick;

			MineTask task = new MineTask(h.kit, List.of(targetBlock), label, count, radius, false);
			assertTrue(h.start(task).isOk(), name + " 應能啟動");

			double minY = c.player.getY();
			boolean enteredLava = false;
			for (int i = 0; i < MINE_TICK_LIMIT && h.runner.hasActiveTask(); i++) {
				h.tick();
				minY = Math.min(minY, c.player.getY());
				BlockPos bp = c.player.blockPosition();
				if (c.serverBlock(bp).is(Blocks.LAVA) || c.serverBlock(bp.above()).is(Blocks.LAVA)) {
					enteredLava = true;
				}
			}
			boolean timedOut = h.runner.hasActiveTask();
			if (timedOut) {
				h.runner.cancel("scenario tick limit");
				h.tick();
			}
			List<Event> ended = h.drain().stream()
				.filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress"))
				.toList();
			assertEquals(1, ended.size(), name + " 結案應只回報一次：" + ended);
			Event endEvent = ended.getFirst();
			long mineTicks = h.tick - startTick;
			BlockPos mineEndPos = c.player.blockPosition().immutable();
			float hpLost = Math.max(0f, hpBefore - c.player.getHealth());
			boolean fellBelowFloor = minY < safeFloorY - 0.1;

			Diff mineDiff = computeDiff();
			Map<Item, Integer> invGain = new LinkedHashMap<>();
			for (Item item : trackedItems) invGain.put(item, c.count(item) - invBefore.get(item));
			AABB dropBox = new AABB(bounds.x1 - 4, Math.min(bounds.y1 - 4, 30), bounds.z1 - 4,
				bounds.x2 + 5, bounds.y2 + 5, bounds.z2 + 5);
			List<ItemEntity> dropsLeft = c.level.getEntitiesOfClass(ItemEntity.class, dropBox);
			int dropsLeftCount = dropsLeft.stream().mapToInt(e -> e.getItem().getCount()).sum();
			String dropsSummary = summarizeDrops(dropsLeft);

			System.out.println("=== SCENARIO: " + name + " ===");
			System.out.println("result=" + endEvent.type() + " " + endEvent.text() + (timedOut ? " [TIMED_OUT]" : ""));
			System.out.println("ticks=" + mineTicks + " endPos=" + mineEndPos.toShortString()
				+ " minY=" + String.format("%.2f", minY) + " fellBelowFloor=" + fellBelowFloor
				+ " enteredLava=" + enteredLava + " exposedLava=" + mineDiff.exposedLava()
				+ " hpLost=" + String.format("%.1f", hpLost));
			System.out.println("blocks: targetDug=" + mineDiff.targetDug() + " extraDug=" + mineDiff.extraDug()
				+ " placed=" + mineDiff.placed()
				+ " extraPerTarget=" + (mineDiff.targetDug() == 0 ? "n/a"
				: String.format("%.2f", (double) mineDiff.extraDug() / mineDiff.targetDug())));
			System.out.println("invGain=" + formatInv(invGain) + " dropsLeft=" + dropsSummary);

			for (int y : hSlices) {
				System.out.println("--- horizontal y=" + y + " (before | after) ---");
				printHorizontalPair(y, mineEndPos);
			}
			if (vSliceZ != null) {
				System.out.println("--- vertical z=" + vSliceZ + " (before | after) ---");
				printVerticalPair(vSliceZ, mineEndPos);
			}

			// 採後脫困回程檢查(未掉出平台邊界且未泡在岩漿裡時才試)
			ReturnStats ret = null;
			if (returnTo != null && !fellBelowFloor && !enteredLava) {
				ret = runReturnCheck(returnTo, trackedItems);
			} else if (returnTo != null) {
				System.out.println("returnCheck=SKIPPED (fellBelowFloor=" + fellBelowFloor + " enteredLava=" + enteredLava + ")");
			}
			System.out.println();
			return new OutcomeStats(endEvent, mineDiff, invGain, dropsLeftCount, fellBelowFloor, enteredLava, hpLost, ret);
		}

		private ReturnStats runReturnCheck(BlockPos returnTo, List<Item> trackedItems) {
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
			List<Event> ended = h.drain().stream()
				.filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress"))
				.toList();
			Event end = ended.isEmpty() ? null : ended.getFirst();
			int retDug = 0, retPlaced = 0;
			for (var e : beforeReturn.entrySet()) {
				Block now = c.serverBlock(e.getKey()).getBlock();
				if (e.getValue() != Blocks.AIR && e.getValue() != Blocks.LAVA && now == Blocks.AIR) retDug++;
				if ((e.getValue() == Blocks.AIR || e.getValue() == Blocks.LAVA) && now != Blocks.AIR && now != Blocks.LAVA) retPlaced++;
			}
			Map<Item, Integer> retInvDelta = new LinkedHashMap<>();
			for (Item item : trackedItems) {
				int delta = c.count(item) - invBefore.get(item);
				if (delta != 0) retInvDelta.put(item, delta);
			}
			System.out.println("returnCheck: to=" + returnTo.toShortString()
				+ " endPos=" + c.player.blockPosition().toShortString()
				+ " result=" + (end == null ? "NONE" : end.type() + " " + end.text())
				+ (timedOut ? " [TIMED_OUT]" : "")
				+ " ticks=" + (h.tick - start)
				+ " dug=" + retDug + " placed=" + retPlaced
				+ " invDelta=" + formatInv(retInvDelta));
			return new ReturnStats(end, retDug, retPlaced, retInvDelta);
		}

		private Diff computeDiff() {
			int targetDug = 0, extraDug = 0, placed = 0, exposedLava = 0;
			for (var e : before.entrySet()) {
				BlockPos p = e.getKey();
				Block oldB = e.getValue();
				Block nowB = c.serverBlock(p).getBlock();
				boolean wasSolid = oldB != Blocks.AIR && oldB != Blocks.LAVA;
				boolean isSolid = nowB != Blocks.AIR && nowB != Blocks.LAVA;
				if (wasSolid && !isSolid) {
					if (oldB == targetBlock) targetDug++;
					else extraDug++;
					if (adjacentToBeforeLava(p)) exposedLava++;
				} else if (!wasSolid && isSolid) {
					placed++;
				}
			}
			return new Diff(targetDug, extraDug, placed, exposedLava);
		}

		private boolean adjacentToBeforeLava(BlockPos p) {
			for (Direction d : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP}) {
				if (before.getOrDefault(p.relative(d), Blocks.AIR) == Blocks.LAVA) return true;
			}
			// 也檢查挖穿岩漿正上方那格
			return before.getOrDefault(p.below(), Blocks.AIR) == Blocks.LAVA;
		}

		private void printHorizontalPair(int y, BlockPos endPos) {
			StringBuilder hdr = new StringBuilder("    ");
			for (int x = bounds.x1; x <= bounds.x2; x++) hdr.append(Math.floorMod(x, 10));
			System.out.println(hdr + "  |  " + hdr.toString().substring(4));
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
			System.out.println(hdr + "  |  " + hdr.toString().substring(4));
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
			if (b == Blocks.AIR) return '.';
			if (b == Blocks.LAVA) return '~';
			if (!isBefore && (before.get(p) == Blocks.AIR || before.get(p) == Blocks.LAVA)) return '+';
			if (b == targetBlock) return b == Blocks.END_STONE ? 'E' : 'I';
			if (otherOres.contains(b)) return 'C';
			if (b == Blocks.END_STONE) return 'E';
			if (b == Blocks.DIRT) return 'd';
			return '#';
		}

		private static String summarizeDrops(List<ItemEntity> drops) {
			if (drops.isEmpty()) return "none";
			Map<Item, Integer> counts = new LinkedHashMap<>();
			for (ItemEntity e : drops) {
				counts.merge(e.getItem().getItem(), e.getItem().getCount(), Integer::sum);
			}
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

	/** 情境 1：正下方六格有礦(垂直採掘與脫困)。 */
	@Test
	void oreSixBlocksDirectlyBelow() {
		Box b = new Box(-2, 55, -2, 3, 67, 3);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), Blocks.IRON_ORE, Set.of());
		r.fill(-6, 53, -6, 7, 69, 7, Blocks.STONE);
		r.fill(-1, 64, -1, 1, 66, 1, Blocks.AIR);
		// 正下方 6 格(y=57..58)埋 2×2×2 = 8 塊鐵礦，採全部 8 塊
		r.fill(0, 57, 0, 1, 58, 1, Blocks.IRON_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		OutcomeStats s = r.runMine("oreSixBlocksDirectlyBelow", "iron_ore", 8, 16,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.DIRT), 55, r.origin,
			new int[]{58, 57}, 0);
		assertEquals("task_done", s.endEvent().type(), s.endEvent().text());
		assertTrue(s.endEvent().text().contains("collected=8/8"), s.endEvent().text());
		assertEquals(8, s.invGain().get(Items.RAW_IRON));
		assertEquals(0, s.dropsLeftCount());
		assertEquals("task_done", s.returnStats().endEvent().type(), s.returnStats().endEvent().text());
	}

	/** 情境 2：正上方六格有礦(向上採掘與落物安全)。 */
	@Test
	void oreSixBlocksDirectlyAbove() {
		Box b = new Box(-3, 62, -3, 4, 73, 4);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), Blocks.IRON_ORE, Set.of());
		r.fill(-8, 60, -8, 9, 76, 9, Blocks.STONE);
		r.fill(-1, 64, -1, 1, 65, 1, Blocks.AIR);
		// 正上方 6 格(y=70..71)埋 2×2×2 = 8 塊鐵礦，採全部 8 塊
		r.fill(0, 70, 0, 1, 71, 1, Blocks.IRON_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		OutcomeStats s = r.runMine("oreSixBlocksDirectlyAbove", "iron_ore", 8, 16,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.DIRT), 64, r.origin,
			new int[]{70, 71}, 0);
		assertEquals("task_done", s.endEvent().type(), s.endEvent().text());
		assertTrue(s.endEvent().text().contains("collected=8/8"), s.endEvent().text());
		assertEquals(8, s.invGain().get(Items.RAW_IRON));
		assertEquals(0, s.dropsLeftCount());
	}

	/** 情境 3：多群相同礦物散布(採集空間的形狀)。 */
	@Test
	void multipleScatteredOreClusters() {
		Box b = new Box(-2, 62, -5, 10, 67, 5);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), Blocks.IRON_ORE, Set.of());
		r.fill(-6, 60, -9, 14, 70, 9, Blocks.STONE);
		r.fill(-1, 64, -1, 1, 66, 1, Blocks.AIR);
		// 三群鐵礦(各 2×2×1 = 4 格，共 12 格)
		r.fill(3, 64, 0, 4, 65, 0, Blocks.IRON_ORE);
		r.fill(6, 64, -3, 7, 65, -3, Blocks.IRON_ORE);
		r.fill(6, 64, 3, 7, 65, 3, Blocks.IRON_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		OutcomeStats s = r.runMine("multipleScatteredOreClusters", "iron_ore", 12, 16,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.DIRT), 63, r.origin,
			new int[]{64, 65}, 0);
		assertEquals("task_done", s.endEvent().type(), s.endEvent().text());
		assertTrue(s.endEvent().text().contains("collected=12/12"), s.endEvent().text());
		assertEquals(12, s.invGain().get(Items.RAW_IRON));
		assertEquals(0, s.dropsLeftCount());
		assertEquals("task_done", s.returnStats().endEvent().type(), s.returnStats().endEvent().text());
		assertEquals(0, s.returnStats().dug(), "回起點應沿開闊腔體走，不需再挖");
		assertEquals(0, s.returnStats().placed(), "回起點應沿開闊腔體走，不需墊方塊");
		double extraPerTarget = (double) s.diff().extraDug() / s.diff().targetDug();
		assertTrue(extraPerTarget <= 4.0, "額外挖掘比例應受控：extraPerTarget=" + extraPerTarget);
		// 採集空間主區 (x=2..5, z=-1..0, y=64..65) 應形成至少 2 格寬的連通空間，不再是 1 格寬通道
		int openWidth = 0;
		for (int x = 2; x <= 5; x++) {
			if (r.c.serverBlock(new BlockPos(x, 64, -1)).isAir() && r.c.serverBlock(new BlockPos(x, 64, 0)).isAir()) {
				openWidth++;
			}
		}
		assertTrue(openWidth >= 3, "主採集腔體應打通至少 2 格寬(非 1 格通道)，實際 openWidth=" + openWidth);
	}

	/** 開放平地上石塊牆內埋藏兩群鐵礦：應先走到牆邊開闊站位再挖開石牆採齊，不在開放地形耗盡 15,000 節點搜尋預算。 */
	@Test
	void buriedOreBehindWallInOpenFlatWorld() {
		Box b = new Box(-2, 62, -4, 9, 68, 4);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), Blocks.IRON_ORE, Set.of());
		r.fill(-20, 63, -20, 20, 63, 20, Blocks.STONE);
		r.fill(2, 64, -3, 8, 67, 3, Blocks.STONE);
		r.fill(2, 64, -1, 3, 66, 1, Blocks.AIR);
		r.fill(5, 64, -1, 6, 65, -1, Blocks.IRON_ORE);
		r.fill(5, 64, 1, 6, 65, 1, Blocks.IRON_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		OutcomeStats s = r.runMine("buriedOreBehindWallInOpenFlatWorld", "iron_ore", 8, 12,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.DIRT), 63, r.origin,
			new int[]{64, 65}, 0);
		assertEquals("task_done", s.endEvent().type(), s.endEvent().text());
		assertTrue(s.endEvent().text().contains("collected=8/8"), s.endEvent().text());
		assertEquals(8, s.invGain().get(Items.RAW_IRON));
		assertEquals(0, s.dropsLeftCount());
		assertEquals("task_done", s.returnStats().endEvent().type(), s.returnStats().endEvent().text());
	}

	/** 情境 4：不同礦物混雜(指定資源與順帶採集)。 */
	@Test
	void mixedOresInSameArea() {
		Box b = new Box(-2, 62, -4, 8, 67, 4);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), Blocks.IRON_ORE, Set.of(Blocks.COAL_ORE, Blocks.COPPER_ORE));
		r.fill(-6, 60, -8, 12, 70, 8, Blocks.STONE);
		r.fill(-1, 64, -1, 1, 66, 1, Blocks.AIR);
		// 目標鐵礦 6 格，煤礦與銅礦 6 格擋在中間與鄰格
		r.c.block(new BlockPos(4, 64, 0), Blocks.IRON_ORE);
		r.c.block(new BlockPos(4, 65, 0), Blocks.IRON_ORE);
		r.c.block(new BlockPos(5, 64, 1), Blocks.IRON_ORE);
		r.c.block(new BlockPos(5, 65, 1), Blocks.IRON_ORE);
		r.c.block(new BlockPos(5, 64, -1), Blocks.IRON_ORE);
		r.c.block(new BlockPos(5, 65, -1), Blocks.IRON_ORE);
		r.c.block(new BlockPos(3, 64, 0), Blocks.COAL_ORE);
		r.c.block(new BlockPos(3, 65, 0), Blocks.COAL_ORE);
		r.c.block(new BlockPos(4, 64, 1), Blocks.COAL_ORE);
		r.c.block(new BlockPos(4, 64, -1), Blocks.COPPER_ORE);
		r.c.block(new BlockPos(4, 65, 1), Blocks.COPPER_ORE);
		r.c.block(new BlockPos(4, 65, -1), Blocks.COPPER_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		OutcomeStats s = r.runMine("mixedOresInSameArea", "iron_ore", 6, 16,
			List.of(Items.RAW_IRON, Items.COAL, Items.RAW_COPPER, Items.COBBLESTONE, Items.DIRT), 63, r.origin,
			new int[]{64, 65}, 0);
		assertEquals("task_done", s.endEvent().type(), s.endEvent().text());
		assertTrue(s.endEvent().text().contains("collected=6/6"), s.endEvent().text());
		assertEquals(6, s.invGain().get(Items.RAW_IRON));
		assertTrue(s.endEvent().text().contains("inv_change="), s.endEvent().text());
	}

	/** 情境 5：礦脈下方是岩漿(採掘安全)。 */
	@Test
	void lavaDirectlyBeneathOreVein() {
		Box b = new Box(-2, 61, -3, 7, 67, 3);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), Blocks.IRON_ORE, Set.of());
		r.fill(-6, 59, -7, 11, 70, 7, Blocks.STONE);
		r.fill(-1, 64, -1, 5, 65, 1, Blocks.AIR);
		// y=62 放岩漿池，正上方 y=63 嵌 2 格鐵礦，牆壁 y=64..65 再放 2 格鐵礦
		r.fill(2, 62, -1, 5, 62, 1, Blocks.LAVA);
		r.c.block(new BlockPos(3, 63, 0), Blocks.IRON_ORE);
		r.c.block(new BlockPos(4, 63, 0), Blocks.IRON_ORE);
		r.c.block(new BlockPos(5, 64, 0), Blocks.IRON_ORE);
		r.c.block(new BlockPos(5, 65, 0), Blocks.IRON_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		OutcomeStats s = r.runMine("lavaDirectlyBeneathOreVein", "iron_ore", 4, 16,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.DIRT), 64, r.origin,
			new int[]{63, 64}, 0);
		assertEquals(0, s.diff().exposedLava(), "不得挖穿緊貼岩漿的格子");
		assertFalse(s.enteredLava(), "不得進入岩漿");
		assertEquals(2, s.invGain().get(Items.RAW_IRON), "安全那 2 塊鐵礦仍應採到");
		assertEquals(0, s.dropsLeftCount());
		assertTrue(s.endEvent().text().contains("lava"), s.endEvent().text());
	}

	/** 情境 6：一格厚的懸空平台(R166，不挖掉唯一支撐)。 */
	@Test
	void thinSuspendedEndStonePlatform() {
		Box b = new Box(-5, 60, -5, 5, 66, 5);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), Blocks.END_STONE, Set.of());
		r.c.floor(-6, -6, 6, 6, 33, Blocks.STONE);
		r.fill(-4, 63, -4, 4, 63, 4, Blocks.END_STONE);
		r.c.give(0, Items.STONE_PICKAXE, 1);

		OutcomeStats s = r.runMine("thinSuspendedEndStonePlatform", "end_stone", 20, 16,
			List.of(Items.END_STONE), 64, r.origin,
			new int[]{63}, 0);
		assertFalse(s.fellBelowFloor(), "不得挖掉腳下唯一支撐掉下去");
		assertEquals(0f, s.hpLost(), "不得受傷");
		assertEquals("task_failed", s.endEvent().type(), s.endEvent().text());
		assertTrue(s.endEvent().text().contains("code=PATH_BLOCKED"), s.endEvent().text());
		assertTrue(s.endEvent().text().contains("collected=0/20"), s.endEvent().text());
		assertTrue(s.diff().targetDug() <= MineTask.DRY_BREAK_LIMIT,
			"連續無實收應於 DRY_BREAK_LIMIT 內停手，實際 targetDug=" + s.diff().targetDug());
		assertTrue(s.endEvent().text().contains("drops_left=" + s.diff().targetDug()),
			"從 1 格厚懸空平台掉落下去的掉落物應誠實回報：" + s.endEvent().text());
	}

	/** 情境 7：採集後需要墊高離開(R168，不消耗採集成果；對照有泥土、只有目標物與基岩封死坑)。 */
	@Test
	void pillarOutAfterMiningTargetScaffold() {
		OutcomeStats withDirt = runPillarOutCase("pillarOutAfterMiningTargetScaffold_withDirt", true, false);
		assertTrue(withDirt.returnStats().invDelta().getOrDefault(Items.DIRT, 0) < 0, "有泥土時應消耗泥土墊高離開");
		assertEquals(4, withDirt.invGain().get(Items.END_STONE), "不得消耗採集到的 end_stone");
		FakeClient.release();

		OutcomeStats targetOnly = runPillarOutCase("pillarOutAfterMiningTargetScaffold_targetOnly", false, false);
		assertEquals(4, targetOnly.invGain().get(Items.END_STONE), "只有目標物時不得消耗 end_stone");
		assertEquals(0, targetOnly.returnStats().invDelta().getOrDefault(Items.END_STONE, 0));
		FakeClient.release();

		OutcomeStats bedrockPit = runPillarOutCase("pillarOutAfterMiningTargetScaffold_bedrockPit", false, true);
		assertEquals(4, bedrockPit.invGain().get(Items.END_STONE), "基岩坑中仍不得消耗 end_stone");
		assertEquals("task_failed", bedrockPit.returnStats().endEvent().type(), bedrockPit.returnStats().endEvent().text());
		assertTrue(bedrockPit.returnStats().endEvent().text().contains("PATH_BLOCKED"),
			"無法挖牆且無可用墊材時應回報 PATH_BLOCKED：" + bedrockPit.returnStats().endEvent().text());
		assertTrue(bedrockPit.returnStats().endEvent().text().contains("insufficient scaffold materials"),
			"應說明墊材不足：" + bedrockPit.returnStats().endEvent().text());
		assertEquals(0, bedrockPit.returnStats().invDelta().getOrDefault(Items.END_STONE, 0));
	}

	private OutcomeStats runPillarOutCase(String name, boolean giveDirt, boolean bedrockWall) {
		Box b = new Box(-2, 60, -2, 4, 67, 2);
		Rig r = new Rig(b, new BlockPos(0, 61, 0), Blocks.END_STONE, Set.of());
		r.fill(-2, 60, -2, 4, 63, 2, bedrockWall ? Blocks.BEDROCK : Blocks.STONE);
		// 深 3 格的封閉坑(interior y=61..63，出口高台 y=64 在 (3,64,0))
		r.fill(-1, 61, -1, 1, 63, 1, Blocks.AIR);
		r.c.block(new BlockPos(-1, 61, 0), Blocks.END_STONE);
		r.c.block(new BlockPos(1, 61, 0), Blocks.END_STONE);
		r.c.block(new BlockPos(0, 61, -1), Blocks.END_STONE);
		r.c.block(new BlockPos(0, 61, 1), Blocks.END_STONE);
		r.c.give(0, Items.STONE_PICKAXE, 1);
		if (giveDirt) r.c.give(1, Items.DIRT, 16);

		return r.runMine(name, "end_stone", 4, 16,
			List.of(Items.END_STONE, Items.COBBLESTONE, Items.DIRT), 61, new BlockPos(3, 64, 0),
			new int[]{61}, 0);
	}

	/** 情境 8：附近資源不足(正確停止並回報實收)。 */
	@Test
	void insufficientResourcesNearby() {
		Box b = new Box(-2, 62, -4, 7, 67, 4);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), Blocks.IRON_ORE, Set.of());
		r.fill(-6, 60, -8, 11, 70, 8, Blocks.STONE);
		r.fill(-1, 64, -1, 1, 66, 1, Blocks.AIR);
		// 附近只有 4 塊鐵礦，要求 10 塊
		r.fill(3, 64, 0, 4, 65, 0, Blocks.IRON_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);
		r.c.give(1, Items.DIRT, 16);

		OutcomeStats s = r.runMine("insufficientResourcesNearby", "iron_ore", 10, 16,
			List.of(Items.RAW_IRON, Items.COBBLESTONE, Items.DIRT), 63, r.origin,
			new int[]{64, 65}, 0);
		assertEquals("task_failed", s.endEvent().type(), s.endEvent().text());
		assertTrue(s.endEvent().text().contains("NOT_FOUND"), s.endEvent().text());
		assertTrue(s.endEvent().text().contains("collected=4/10"), s.endEvent().text());
		assertTrue(s.endEvent().text().contains("mined=4"), s.endEvent().text());
		assertEquals(4, s.invGain().get(Items.RAW_IRON));
		assertEquals(0, s.dropsLeftCount());
		assertTrue(s.endEvent().text().contains("inv_change="), s.endEvent().text());
	}

	/** 真實地底深裂谷情境：礦脈懸在 16 格深裂谷邊緣(底部為基岩)，驗證不會因封底而掩蓋掉落物無法撿取的問題。 */
	@Test
	void undergroundChasmUncollectableDrops() {
		Box b = new Box(-3, 47, -4, 8, 68, 4);
		Rig r = new Rig(b, new BlockPos(0, 64, 0), Blocks.IRON_ORE, Set.of());
		r.fill(-4, 47, -5, 9, 69, 5, Blocks.STONE);
		// 基岩底板(y=47)上方開 16 格深地下裂谷(x=3..7, y=48..66, z=-3..3)
		r.fill(3, 47, -3, 7, 47, 3, Blocks.BEDROCK);
		r.fill(3, 48, -3, 7, 66, 3, Blocks.AIR);
		// 裂谷西側洞穴站台(x=-2..2, y=64..66, z=-2..2)
		r.fill(-2, 64, -2, 2, 66, 2, Blocks.AIR);
		// 8 格鐵礦懸在裂谷上方 y=64，下方直通 y=48 基岩
		r.fill(3, 64, -1, 4, 64, 2, Blocks.IRON_ORE);
		r.c.give(0, Items.IRON_PICKAXE, 1);

		OutcomeStats s = r.runMine("undergroundChasmUncollectableDrops", "iron_ore", 8, 16,
			List.of(Items.RAW_IRON, Items.COBBLESTONE), 64, null,
			new int[]{64}, 0);
		assertFalse(s.fellBelowFloor(), "不得掉下裂谷");
		assertEquals(0f, s.hpLost(), "不得受傷");
		assertEquals("task_failed", s.endEvent().type(), s.endEvent().text());
		assertTrue(s.endEvent().text().contains("code=PATH_BLOCKED"), s.endEvent().text());
		assertTrue(s.endEvent().text().contains("collected=0/8"), s.endEvent().text());
		assertTrue(s.diff().targetDug() <= MineTask.DRY_BREAK_LIMIT,
			"連續無實收應於 DRY_BREAK_LIMIT 內停手，實際 targetDug=" + s.diff().targetDug());
		assertTrue(s.endEvent().text().contains("drops_left=" + s.diff().targetDug()),
			"墜入地底裂谷的掉落物應誠實回報：" + s.endEvent().text());
	}
}
