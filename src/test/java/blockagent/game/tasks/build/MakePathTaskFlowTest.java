package blockagent.game.tasks.build;

import blockagent.core.Event;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import blockagent.game.world.RuleGuard;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link MakePathTask} 不進遊戲跑：縮小版的道路場地(y=63 以下是石頭，人站在 y=64)，沿 +x 依序擺天然石牆、淺溝、
 * 路面上的岩漿、兩格高的高台、別人的磚牆，目的地斜向偏一點。世界、玩家、導航與伺服器的回應由 {@link FakeClient} 提供。
 *
 * <p>做完後沿著任務走過的每一段檢查路本身：相鄰兩段高度最多差 1，往上那一段的中線鋪著朝前的正放樓梯(不必跳)，
 * 每一段腳下站得住、淨空 2 格(較低那段 3 格)都是空的(不必挖放)。
 * 替身放樓梯照視角算朝向({@code FakeBlocks.shaped})，其他方塊放預設狀態；真的放置與尋路由遊戲情境 {@code make_path_road} 守。
 */
class MakePathTaskFlowTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static final class Site {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		MakePathTask task;

		Site(int x2) {
			for (int y = 58; y <= 63; y++) c.floor(-3, -14, x2, 14, y, Blocks.STONE);
			c.give(0, Items.STONE_PICKAXE, 1);
			c.give(1, Items.COBBLESTONE, 64);
			c.give(2, Items.COBBLESTONE, 64);
			c.give(3, Items.OAK_STAIRS, 64);
			c.give(4, Items.STONE_BRICKS, 64);
			c.give(5, Items.STONE_BRICKS, 64);
			c.ticksPerBlock = 2;
		}

		void box(int x1, int y1, int z1, int x2, int y2, int z2, Block b) {
			for (BlockPos p : BlockPos.betweenClosed(x1, y1, z1, x2, y2, z2)) c.block(p.immutable(), b);
		}

		Event run(int tx, Integer ty, int tz, int limit) {
			task = new MakePathTask(h.kit, tx, ty, tz, Math.max(Math.abs(tx), Math.abs(tz)));
			assertTrue(h.start(task).isOk());
			for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), "任務應在 " + limit + " tick 內結案：" + task.progress());
			List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
			assertEquals(1, ended.size(), "結案只回報一次");
			return ended.getFirst();
		}

		/** 路線在 {@code x} 那一段中線的 z。 */
		int centerZ(int x) {
			return task.route().stream().filter(p -> p.getX() == x).findFirst().orElseThrow().getZ();
		}

		BlockState at(BlockPos p) {
			return c.serverBlock(p);
		}

		/** 沿著任務走過的每一段：站得住、淨空是空的、上坡有朝前的樓梯。 */
		void assertWalkable() {
			List<BlockPos> route = task.route();
			assertTrue(route.size() > 1, "route=" + route);
			for (int i = 1; i < route.size(); i++) {
				BlockPos a = route.get(i - 1);
				BlockPos b = route.get(i);
				int dy = b.getY() - a.getY();
				assertTrue(Math.abs(dy) <= 1, "一段最多升降 1 格：" + a + " → " + b);
				BlockState ground = at(b.below());
				assertFalse(ground.getCollisionShape(c.level, b.below()).isEmpty(), "站得住：" + b.below() + " " + ground);
				int clear = 2 + (dy < 0 ? 1 : 0);
				for (int k = 0; k < clear; k++) assertTrue(at(b.above(k)).isAir(), "淨空：" + b.above(k) + " " + at(b.above(k)));
				if (dy > 0) {
					assertTrue(at(a.above(2)).isAir(), "上坡時較低那段頭頂多 1 格：" + a.above(2));
					assertTrue(ground.getBlock() instanceof StairBlock, "上坡鋪樓梯：" + b.below() + " " + ground);
					Direction travel = Direction.getApproximateNearest(b.getX() - a.getX(), 0, b.getZ() - a.getZ());
					assertEquals(Half.BOTTOM, ground.getValue(StairBlock.HALF));
					assertEquals(travel, ground.getValue(StairBlock.FACING), "樓梯朝前：" + b.below());
				}
			}
		}
	}

	@Test
	void roadThroughWallDitchLavaPlateauAndAroundSomeoneElsesWall() {
		Site s = new Site(44);
		s.box(4, 64, -6, 4, 66, 6, Blocks.STONE);
		s.box(8, 63, -6, 9, 63, 6, Blocks.AIR);
		s.box(12, 63, -6, 12, 63, 6, Blocks.LAVA);
		s.box(17, 64, -14, 24, 65, 14, Blocks.STONE);
		s.box(30, 64, -2, 30, 67, 3, Blocks.BRICKS);

		Event done = s.run(40, null, 4, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		s.assertWalkable();
		for (int z = -1; z <= 1; z++) {
			assertTrue(s.at(new BlockPos(4, 64, s.centerZ(4) + z)).isAir(), "天然石牆打通 3 格寬");
			assertFalse(s.at(new BlockPos(8, 63, s.centerZ(8) + z)).isAir(), "溝填平");
			assertTrue(s.at(new BlockPos(12, 63, s.centerZ(12) + z)).getFluidState().isEmpty(), "岩漿蓋掉");
		}
		for (BlockPos p : BlockPos.betweenClosed(30, 64, -2, 30, 67, 3)) assertEquals(Blocks.BRICKS, s.at(p).getBlock(), "別人的牆不動：" + p);
		assertTrue(done.text().contains("paved="), "露天鋪路面：" + done.text());
	}

	/**
	 * 遊戲情境 {@code make_path_road} 的排法(目的地只有 28 段遠)：別人的磚牆在前段，繞過後要留夠段數回到目的地；
	 * 高台的出口外是平地，下坡的段不搭橋(搭橋的同時升降，新路面只在斜對角貼著上一段，放不上去)。
	 */
	@Test
	void theGameRoadLayoutArrivesWithoutBridgingWhileChangingHeight() {
		Site s = new Site(44);
		s.c.give(0, Items.IRON_PICKAXE, 1);
		s.box(3, 64, -6, 3, 66, 6, Blocks.STONE);
		s.box(5, 63, -6, 6, 63, 6, Blocks.AIR);
		s.box(8, 63, -6, 8, 63, 6, Blocks.LAVA);
		s.box(12, 64, -1, 12, 67, 3, Blocks.BRICKS);
		s.box(18, 64, -8, 23, 65, 8, Blocks.STONE);

		Event done = s.run(28, null, 3, 20 * 60 * 20);
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (int z = -1; z <= 1; z++) {
			assertTrue(s.at(new BlockPos(3, 64, s.centerZ(3) + z)).isAir(), "wall " + z);
			assertFalse(s.at(new BlockPos(6, 63, s.centerZ(6) + z)).isAir(), "ditch " + z);
			assertTrue(s.at(new BlockPos(8, 63, s.centerZ(8) + z)).getFluidState().isEmpty(), "lava " + z);
		}
		for (BlockPos p : BlockPos.betweenClosed(12, 64, -1, 12, 67, 3)) assertEquals(Blocks.BRICKS, s.at(p).getBlock(), "別人的牆不動：" + p);
		s.assertWalkable();
	}

	/**
	 * 從 5 格高的天然石頭高台上出發，高台只往前延伸 8 段，目的地在 28 段外的地面(和遊戲情境 {@code make_path_road} 第二段同樣的排法)：
	 * 路要貼著地面，在高台裡往下切出坡道下到地面，不在半空平著搭橋；每一段路面底下都是實地，沿路不用跳。
	 */
	@Test
	void fromAHighPlateauTheRoadCutsDownToTheGroundInsteadOfBridging() {
		Site s = new Site(44);
		s.box(-3, 64, -3, 8, 68, 3, Blocks.STONE);
		s.c.standAt(0.5, 69, 0.5);

		Event done = s.run(28, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		assertFalse(done.text().contains("jump_steps"), done.text());
		for (BlockPos b : s.task.route()) {
			for (int k = 1; k <= 2; k++) assertFalse(s.at(b.below(k)).isAir(), "路面底下是實地：" + b.below(k) + " route=" + s.task.route());
		}
		s.assertWalkable();
	}

	/** 自己走路墊的腳(帳本記成尋路墊腳的木板)擋在路上：直接挖掉，路照直線開；沒記成墊腳的同樣木板是別人的，不動。 */
	@Test
	void ownWalkingScaffoldOnTheRoadIsClearedButTheSameBlockOfSomeoneElseIsNot() {
		Site s = new Site(20);
		String dim = RuleGuard.currentDim();
		String planks = RuleGuard.blockId(Blocks.OAK_PLANKS.defaultBlockState());
		for (int y = 64; y <= 65; y++) {
			BlockPos p = new BlockPos(5, y, 0);
			s.c.block(p, Blocks.OAK_PLANKS);
			s.h.ledger.expectPlacement(dim, p.asLong(), planks, 0, true);
			s.h.ledger.onBlockUpdate(dim, p.asLong(), planks, false, 0, true);
		}
		s.c.block(new BlockPos(11, 64, 0), Blocks.OAK_PLANKS);
		s.c.block(new BlockPos(11, 65, 0), Blocks.OAK_PLANKS);

		Event done = s.run(16, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		assertEquals(0, s.centerZ(5), "墊腳那段沒有繞路：" + s.task.route());
		assertTrue(s.at(new BlockPos(5, 64, 0)).isAir() && s.at(new BlockPos(5, 65, 0)).isAir(), "墊腳清掉");
		assertTrue(Math.abs(s.centerZ(11)) >= 2, "別人的木板繞開：" + s.task.route());
		assertEquals(Blocks.OAK_PLANKS, s.at(new BlockPos(11, 64, 0)).getBlock(), "別人的木板不動");
		assertEquals(Blocks.OAK_PLANKS, s.at(new BlockPos(11, 65, 0)).getBlock());
		s.assertWalkable();
	}

	/**
	 * 路面那一層有自己走路墊的木板(帳本記成尋路墊腳)：站得住就留作路面，做完改記成正式放置，之後尋路不會把路面拆掉。
	 * 身上只有泥土當填料、沒有鋪路材料(圓石也是鋪路材料，所以拿掉)，不會換掉原地面。
	 */
	@Test
	void ownWalkingScaffoldInTheRoadSurfaceIsKeptAsAFormalBlock() {
		Site s = new Site(20);
		s.c.give(1, Items.DIRT, 64);
		s.c.give(2, Items.AIR, 0);
		s.c.give(4, Items.AIR, 0);
		s.c.give(5, Items.AIR, 0);
		String dim = RuleGuard.currentDim();
		String planks = RuleGuard.blockId(Blocks.OAK_PLANKS.defaultBlockState());
		for (int z = -1; z <= 1; z++) {
			BlockPos p = new BlockPos(6, 63, z);
			s.c.block(p, Blocks.OAK_PLANKS);
			s.h.ledger.expectPlacement(dim, p.asLong(), planks, 0, true);
			s.h.ledger.onBlockUpdate(dim, p.asLong(), planks, false, 0, true);
		}

		Event done = s.run(16, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		assertFalse(done.text().contains("others"), done.text());
		for (int z = -1; z <= 1; z++) {
			BlockPos p = new BlockPos(6, 63, z);
			assertEquals(Blocks.OAK_PLANKS, s.at(p).getBlock(), "墊腳留作路面：" + p);
			assertFalse(s.h.kit.guard.isPathScaffold(6, 63, z, s.c.clientBlock(p)), "改記成正式放置：" + p);
			assertTrue(s.h.kit.guard.isOwned(s.c.level, p, s.c.clientBlock(p)), "仍是自己的：" + p);
		}
		s.assertWalkable();
	}

	/**
	 * 路線穿過一座沒點燃的傳送門框(黑曜石，內部 2 寬 3 高)，身上有鑽石鎬：黑曜石在天然方塊清單裡、挖得動，
	 * 但門框形狀的一塊都不挖，路從框裡穿過或繞開。
	 */
	@Test
	void anUnlitPortalFrameOnTheRoadIsNotDugEvenWithADiamondPickaxe() {
		Site s = new Site(20);
		s.c.give(0, Items.DIAMOND_PICKAXE, 1);
		java.util.List<BlockPos> frame = new java.util.ArrayList<>();
		for (int y = 63; y <= 67; y++) {
			frame.add(new BlockPos(8, y, -2));
			frame.add(new BlockPos(8, y, 1));
		}
		for (int z = -1; z <= 0; z++) {
			frame.add(new BlockPos(8, 63, z));
			frame.add(new BlockPos(8, 67, z));
		}
		for (BlockPos p : frame) s.c.block(p, Blocks.OBSIDIAN);

		Event done = s.run(16, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		for (BlockPos p : frame) assertEquals(Blocks.OBSIDIAN, s.at(p).getBlock(), "門框不動：" + p);
		s.assertWalkable();
	}

	@Test
	void withoutStairsTheClimbIsLeftAsJumpSteps() {
		Site s = new Site(20);
		s.c.give(3, Items.AIR, 0);
		s.box(6, 64, -14, 20, 64, 14, Blocks.STONE);

		Event done = s.run(16, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("jump_steps=1"), done.text());
	}

	@Test
	void destinationInAnUnloadedChunkStillStartsAndStopsAtTheEdge() {
		Site s = new Site(60);
		s.c.unload(new BlockPos(48, 64, 0));
		s.c.unload(new BlockPos(64, 64, 0));

		Event done = s.run(70, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=false") && done.text().contains("stopped=unloaded"), done.text());
		assertTrue(s.task.route().getLast().getX() >= 46, "開到沒載入的區塊邊上：" + s.task.route().getLast());
		s.assertWalkable();
	}
}
