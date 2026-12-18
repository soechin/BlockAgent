package blockagent.game.tasks.build;

import blockagent.core.Event;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import blockagent.game.world.RuleGuard;
import blockagent.core.world.CorridorPlanner;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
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
 * <p>做完後沿著任務走過的每一段檢查路本身：相鄰兩段高度最多差 1(一格的台階跳得上去)，上坡時較低那段頭頂多空 1 格，
 * 每一段腳下站得住、淨空 2 格(較低那段 3 格)都是空的(不必挖放)。真的放置與尋路由遊戲情境 {@code make_path_road}、{@code make_path_nether} 守。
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
			c.ticksPerBlock = 2;
		}

		void box(int x1, int y1, int z1, int x2, int y2, int z2, Block b) {
			for (BlockPos p : BlockPos.betweenClosed(x1, y1, z1, x2, y2, z2)) c.block(p.immutable(), b);
		}

		Event run(int tx, Integer ty, int tz, int limit) {
			return run(tx, ty, tz, CorridorPlanner.NARROW, limit);
		}

		Event run(int tx, Integer ty, int tz, int width, int limit) {
			task = new MakePathTask(h.kit, tx, ty, tz, width, Math.max(Math.abs(tx), Math.abs(tz)));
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

		/** 沿著任務走過的每一段：站得住、淨空是空的、上坡時較低那段頭頂也空著。 */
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
				if (dy > 0) assertTrue(at(a.above(2)).isAir(), "上坡時較低那段頭頂多 1 格：" + a.above(2));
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

		Event done = s.run(40, null, 4, CorridorPlanner.WIDE, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		s.assertWalkable();
		for (int z = -1; z <= 1; z++) {
			assertTrue(s.at(new BlockPos(4, 64, s.centerZ(4) + z)).isAir(), "天然石牆打通 3 格寬");
			assertFalse(s.at(new BlockPos(8, 63, s.centerZ(8) + z)).isAir(), "溝填平");
			assertTrue(s.at(new BlockPos(12, 63, s.centerZ(12) + z)).getFluidState().isEmpty(), "岩漿蓋掉");
		}
		for (BlockPos p : BlockPos.betweenClosed(30, 64, -2, 30, 67, 3)) assertEquals(Blocks.BRICKS, s.at(p).getBlock(), "別人的牆不動：" + p);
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

		Event done = s.run(28, null, 3, CorridorPlanner.WIDE, 20 * 60 * 20);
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
	 * 路要貼著地面，在高台裡往下切出坡道下到地面，不在半空平著搭橋；每一段路面底下都是實地。
	 */
	@Test
	void fromAHighPlateauTheRoadCutsDownToTheGroundInsteadOfBridging() {
		Site s = new Site(44);
		s.box(-3, 64, -3, 8, 68, 3, Blocks.STONE);
		s.c.standAt(0.5, 69, 0.5);

		Event done = s.run(28, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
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
		assertTrue(s.centerZ(11) != 0, "別人的木板繞開：" + s.task.route());
		assertEquals(Blocks.OAK_PLANKS, s.at(new BlockPos(11, 64, 0)).getBlock(), "別人的木板不動");
		assertEquals(Blocks.OAK_PLANKS, s.at(new BlockPos(11, 65, 0)).getBlock());
		s.assertWalkable();
	}

	/**
	 * 路面那一層有自己走路墊的木板(帳本記成尋路墊腳)：站得住就留作路面，做完改記成正式放置，之後尋路不會把路面拆掉。
	 * 身上只有泥土當填料。
	 */
	@Test
	void ownWalkingScaffoldInTheRoadSurfaceIsKeptAsAFormalBlock() {
		Site s = new Site(20);
		s.c.give(1, Items.DIRT, 64);
		s.c.give(2, Items.AIR, 0);
		String dim = RuleGuard.currentDim();
		String planks = RuleGuard.blockId(Blocks.OAK_PLANKS.defaultBlockState());
		for (int z = -1; z <= 1; z++) {
			BlockPos p = new BlockPos(6, 63, z);
			s.c.block(p, Blocks.OAK_PLANKS);
			s.h.ledger.expectPlacement(dim, p.asLong(), planks, 0, true);
			s.h.ledger.onBlockUpdate(dim, p.asLong(), planks, false, 0, true);
		}

		Event done = s.run(16, null, 0, CorridorPlanner.WIDE, 20 * 60 * 10);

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

	/** 一格高的台階：人跳上去，原地面不換、不放任何方塊；路寬預設 1 格，台階上那道牆只挖穿中間一格。 */
	@Test
	void aOneBlockClimbIsLeftAsAStepAndTheGroundIsKept() {
		Site s = new Site(20);
		s.box(6, 64, -14, 20, 64, 14, Blocks.STONE);
		s.box(10, 65, -14, 10, 66, 14, Blocks.STONE);

		Event done = s.run(16, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("placed=0"), done.text());
		assertEquals(Blocks.STONE, s.at(new BlockPos(6, 64, 0)).getBlock(), "台階還是原本的石頭");
		assertEquals(Blocks.STONE, s.at(new BlockPos(3, 63, 0)).getBlock(), "地面不換");
		assertTrue(s.at(new BlockPos(10, 65, 0)).isAir() && s.at(new BlockPos(10, 66, 0)).isAir(), "牆打通");
		for (int z : new int[]{-1, 1}) assertEquals(Blocks.STONE, s.at(new BlockPos(10, 65, z)).getBlock(), "1 格寬：旁邊不挖 " + z);
		s.assertWalkable();
	}

	/** 路上有火(地獄石上燒不完的那種)：先打熄再走進去；路面是岩漿塊：挖掉換填料，不站上去。 */
	@Test
	void fireOnThePathIsPutOutAndAMagmaSurfaceIsReplaced() {
		Site s = new Site(20);
		s.c.block(new BlockPos(5, 63, 0), Blocks.NETHERRACK);
		s.c.block(new BlockPos(5, 64, 0), Blocks.FIRE);
		s.c.block(new BlockPos(9, 63, 0), Blocks.MAGMA_BLOCK);

		Event done = s.run(16, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		assertEquals(0, s.centerZ(5), "火那一段沒繞路：" + s.task.route());
		assertTrue(s.at(new BlockPos(5, 64, 0)).isAir(), "火打熄了");
		for (BlockPos b : s.task.route()) assertFalse(s.at(b.below()).is(Blocks.MAGMA_BLOCK), "沒有站在岩漿塊上：" + b.below());
		s.assertWalkable();
	}

	/**
	 * 寬到繞不過的深岩漿湖(比側移上限寬、比橋長)：路面直接鋪在岩漿面上過去，高度不變，兩側也補成實心(鋪成 3 格寬)，
	 * 中線兩旁不再貼著岩漿；填料先用地獄石，圓石留著。沿路每一段腳下站得住、淨空裡沒有岩漿。
	 */
	@Test
	void aLavaLakeTooWideToWalkAroundIsCrossedOnItsSurfaceThreeWideWithNetherrackFirst() {
		Site s = new Site(44);
		s.c.give(3, Items.NETHERRACK, 64);
		s.c.give(4, Items.NETHERRACK, 64);
		s.box(4, 54, -14, 36, 63, 14, Blocks.LAVA);

		Event done = s.run(40, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (int x = 4; x <= 36; x++) {
			int z = s.centerZ(x);
			for (int dz = -1; dz <= 1; dz++) {
				BlockPos surface = new BlockPos(x, 63, z + dz);
				assertEquals(Blocks.NETHERRACK, s.at(surface).getBlock(), "鋪在岩漿面上的(含兩側)是地獄石：" + surface);
				assertTrue(s.at(surface.below()).getFluidState().isSource(), "底下還是岩漿，沒有往下填：" + surface.below());
			}
		}
		assertEquals(128, s.c.player.getInventory().countItem(Items.COBBLESTONE), "圓石留著");
		s.assertWalkable();
	}

	/** 填料不夠把岩漿上的路鋪成 3 格寬：不退回 1 格寬硬過，以缺料停下。 */
	@Test
	void tooFewFillBlocksForAThreeWideLavaCrossingStopsForMaterials() {
		Site s = new Site(44);
		s.c.give(1, ItemStack.EMPTY);
		s.c.give(2, Items.COBBLESTONE, 40);
		s.box(4, 54, -14, 36, 63, 14, Blocks.LAVA);

		Event done = s.run(40, null, 0, 20 * 60 * 20);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("MISSING_MATERIALS"), done.text());
		for (BlockPos b : s.task.route()) {
			if (b.getX() < 4) continue;
			for (int dz = -1; dz <= 1; dz++) {
				assertFalse(s.at(new BlockPos(b.getX(), 63, b.getZ() + dz)).getFluidState().isSource(), "走過的岩漿段兩側都補了：" + b);
			}
		}
	}

	/** 身上沒有填料：先挖穿地獄石牆，撿起挖下來的地獄石，後面的溝就用它填。 */
	@Test
	void dugNetherrackIsPickedUpAndUsedToFillWhenThereIsNothingElse() {
		Site s = new Site(30);
		s.c.give(1, ItemStack.EMPTY);
		s.c.give(2, ItemStack.EMPTY);
		s.box(3, 64, -14, 6, 65, 14, Blocks.NETHERRACK);
		s.box(18, 63, -14, 20, 63, 14, Blocks.AIR);

		Event done = s.run(26, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (BlockPos b : s.task.route()) {
			if (b.getX() < 18 || b.getX() > 20) continue;
			assertEquals(64, b.getY(), "溝那幾段沒有下去：" + b);
			assertEquals(Blocks.NETHERRACK, s.at(b.below()).getBlock(), "溝用挖下來的地獄石填：" + b.below());
		}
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
