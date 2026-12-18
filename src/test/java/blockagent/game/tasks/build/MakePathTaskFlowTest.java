package blockagent.game.tasks.build;

import blockagent.core.Event;
import blockagent.fake.FakeClient;
import blockagent.game.nav.NavTrace;
import blockagent.game.nav.OwnNav;
import blockagent.game.nav.PathPolicy;
import blockagent.game.tasks.TaskHarness;
import blockagent.game.world.RuleGuard;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link MakePathTask} 接上正式導航({@link OwnNav})不進遊戲跑：縮小版的場地(y=58–63 是石頭，人站在 y=64)。
 * 世界、玩家與伺服器的回應由 {@link FakeClient} 提供；導航准拆哪些方塊照正式程式({@code RuleGuard.canPathBreak})。
 *
 * <p>做完後沿著走過的每一格檢查路本身：相鄰兩格高度最多差 1，每一格腳下站得住、淨空 2 格，往下走進的那一格淨空 3 格
 * (回頭跳得上去)，往上走時較低那格頭頂多空 1 格。真的放置與尋路另由遊戲情境 {@code make_path_road}、{@code make_path_nether} 守。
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
		final TaskHarness h;
		final FakeClient c;
		private OwnNav nav;
		MakePathTask task;

		Site(int x2) {
			h = new TaskHarness((claims, body, hands, guard, tracker, log) -> {
				nav = new OwnNav(this::policy, () -> false, this::tickNow, claims, body, hands, guard, tracker, log,
					_ -> false, _ -> { }, new NavTrace(null));
				return nav;
			});
			c = new FakeClient(h);
			h.afterTasks = () -> {
				nav.sync();
				nav.tick(c.mc);
				h.kit.hands.commit(c.mc);
			};
			for (int y = 58; y <= 63; y++) c.floor(-3, -14, x2, 14, y, Blocks.STONE);
			c.give(0, Items.STONE_PICKAXE, 1);
			c.give(1, Items.COBBLESTONE, 64);
			c.give(2, Items.COBBLESTONE, 64);
			c.ticksPerBlock = 2;
		}

		private long tickNow() {
			return h.tick;
		}

		/** 與正式程式相同：導航照任務宣告的要求走，拆不拆照守門員。 */
		private PathPolicy policy() {
			PathPolicy.BreakRule breaks = new PathPolicy.BreakRule() {
				@Override
				public boolean allows(int x, int y, int z, BlockState state) {
					return h.kit.guard.canPathBreak(x, y, z, state);
				}

				@Override
				public boolean ownScaffold(int x, int y, int z, BlockState state) {
					return h.kit.guard.isPathScaffold(x, y, z, state);
				}
			};
			return new PathPolicy(h.runner.runningPolicy().path().get(), (_, _, _) -> false, breaks,
				List.of(), Map.of(), List.of(), false);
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

		/**
		 * 橫過整片場地的深岩漿湖(x=4–36)，場地兩側立著又高又長的基岩牆：在場地外的虛空上搭一格寬的橋繞過去
		 * 要放的方塊比鋪湖多得多，照時間算比較慢。
		 */
		void lakeBetweenWalls() {
			box(4, 54, -14, 36, 63, 14, Blocks.LAVA);
			box(-20, 50, -15, 64, 80, -15, Blocks.BEDROCK);
			box(-20, 50, 15, 64, 80, 15, Blocks.BEDROCK);
		}

		/** 走路時自己墊腳留下的圓石：兩邊的世界都有，帳本記成尋路墊腳。 */
		void pathScaffold(BlockPos pos) {
			c.block(pos, Blocks.COBBLESTONE);
			String dim = RuleGuard.currentDim();
			String id = RuleGuard.blockId(Blocks.COBBLESTONE.defaultBlockState());
			h.ledger.expectPlacement(dim, pos.asLong(), id, 0, true);
			h.ledger.onBlockUpdate(dim, pos.asLong(), id, false, 0, true);
			assertTrue(h.kit.guard.isPathScaffold(pos.getX(), pos.getY(), pos.getZ(), c.clientBlock(pos)), "佈置：帳本要記成尋路墊腳");
		}

		/** 路線走過 {@code x} 那一欄時的格子(第一次)。 */
		BlockPos at(int x) {
			return task.route().stream().filter(p -> p.getX() == x).findFirst().orElseThrow();
		}

		BlockState at(BlockPos p) {
			return c.serverBlock(p);
		}

		/**
		 * 路線在 {@code x1..x2} 這幾欄腳下的方塊是開路放的：記成自己的正式方塊，不是尋路墊腳
		 * (墊腳會被之後的任務當成可以順手拆、可以收走的東西)。
		 */
		void assertRoadBlocksAreFormal(int x1, int x2) {
			for (int x = x1; x <= x2; x++) {
				BlockPos floor = at(x).below();
				BlockState state = at(floor);
				assertTrue(h.kit.guard.isOwned(floor), "路面記成自己的：" + floor + " " + state);
				assertFalse(h.kit.guard.isPathScaffold(floor.getX(), floor.getY(), floor.getZ(), state), "路面不是尋路墊腳：" + floor);
			}
		}

		/** 沿著走過的每一格：站得住、淨空是空的、高低差一格而且回頭跳得上去。 */
		void assertWalkable() {
			List<BlockPos> route = task.route();
			assertTrue(route.size() > 1, "route=" + route);
			for (int i = 1; i < route.size(); i++) {
				BlockPos a = route.get(i - 1);
				BlockPos b = route.get(i);
				int dy = b.getY() - a.getY();
				assertTrue(Math.abs(dy) <= 1, "一步最多升降 1 格：" + a + " → " + b);
				BlockState ground = at(b.below());
				assertFalse(ground.getCollisionShape(c.level, b.below()).isEmpty(), "站得住：" + b.below() + " " + ground);
				int clear = 2 + (dy < 0 ? 1 : 0);
				for (int k = 0; k < clear; k++) assertTrue(at(b.above(k)).isAir(), "淨空：" + b.above(k) + " " + at(b.above(k)));
				if (dy > 0) assertTrue(at(a.above(2)).isAir(), "上坡時較低那格頭頂多 1 格：" + a.above(2));
			}
		}
	}

	/** 天然石牆、淺溝、一條岩漿、別人的磚牆：路走得通也走得回來，別人的牆不動，沒有站在岩漿上方。 */
	@Test
	void roadThroughWallDitchLavaAndAroundSomeoneElsesWall() {
		Site s = new Site(44);
		s.box(4, 64, -14, 4, 66, 14, Blocks.STONE);
		s.box(8, 63, -14, 9, 63, 14, Blocks.AIR);
		s.box(12, 63, -14, 12, 63, 14, Blocks.LAVA);
		s.box(30, 64, -2, 30, 67, 3, Blocks.BRICKS);

		Event done = s.run(40, null, 4, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		s.assertWalkable();
		for (BlockPos b : s.task.route()) assertTrue(s.at(b.below()).getFluidState().isEmpty(), "腳下沒有岩漿：" + b.below());
		for (BlockPos p : BlockPos.betweenClosed(30, 64, -2, 30, 67, 3)) assertEquals(Blocks.BRICKS, s.at(p).getBlock(), "別人的牆不動：" + p);
	}

	/**
	 * 從 5 格高的天然石頭高台上出發，高台只往前延伸 8 格，目的地在 28 格外(和遊戲情境 {@code make_path_road} 第二段同樣的排法)：
	 * 路要在高台裡往下切到地面，不在半空平著搭橋；每一格路面底下都是實地。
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

	/** 橫過整片場地、底下是虛空的 4 格寬深谷：沒有別的走法，搭橋過去。 */
	@Test
	void aRealGapIsBridged() {
		Site s = new Site(30);
		s.box(10, 58, -14, 13, 63, 14, Blocks.AIR);

		Event done = s.run(20, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (int x = 10; x <= 13; x++) assertEquals(64, s.at(x).getY(), "橋和兩岸一樣高：" + s.at(x));
		assertFalse(done.text().contains("placed=0"), done.text());
		s.assertWalkable();
		s.assertRoadBlocksAreFormal(10, 13);
	}

	/**
	 * 目的地被一個上下左右都封死的基岩盒子包著，場地底下是 24 層挖得動的石頭(每次搜尋都把額度用完)，身上沒有填料：
	 * 開路一段段停在離目的地最近的地方，連續幾段都沒更近就停下回報走不通，不在盒子外面一直繞、一直挖。
	 */
	@Test
	void aSealedDestinationStopsAfterSegmentsStopGettingCloser() {
		Site s = new Site(60);
		s.c.give(1, ItemStack.EMPTY);
		s.c.give(2, ItemStack.EMPTY);
		s.box(-3, 40, -14, 60, 57, 14, Blocks.STONE);
		s.box(36, 30, -5, 46, 75, 5, Blocks.BEDROCK);
		s.box(37, 31, -4, 45, 74, 4, Blocks.AIR);
		s.box(37, 58, -4, 45, 63, 4, Blocks.STONE);

		Event done = s.run(41, 64, 0, 20 * 60 * 20);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("PATH_BLOCKED") && done.text().contains("partial_segment_stalled"), done.text());
		assertTrue(s.task.route().getLast().getX() >= 30, "先開到盒子旁邊：" + s.task.route().getLast() + " " + done.text());
		s.assertWalkable();
	}

	/**
	 * 路線穿過一座沒點燃的傳送門框(黑曜石，內部 2 寬 3 高)，身上有鑽石鎬：黑曜石在天然方塊清單裡、挖得動，
	 * 但門框四邊的一塊都不挖(守門員認得沒點燃的框)，路從框裡穿過或繞開。
	 */
	@Test
	void anUnlitPortalFrameOnTheRoadIsNotDugEvenWithADiamondPickaxe() {
		Site s = new Site(20);
		s.c.give(0, Items.DIAMOND_PICKAXE, 1);
		// 四個角不算框(原版 PortalShape 只看四邊)，挖了也點得燃
		List<BlockPos> frame = new ArrayList<>();
		for (int y = 64; y <= 66; y++) {
			frame.add(new BlockPos(8, y, -2));
			frame.add(new BlockPos(8, y, 1));
		}
		for (int z = -1; z <= 0; z++) {
			frame.add(new BlockPos(8, 63, z));
			frame.add(new BlockPos(8, 67, z));
		}
		for (BlockPos p : frame) s.c.block(p, Blocks.OBSIDIAN);
		s.c.block(new BlockPos(14, 64, 5), Blocks.OBSIDIAN);
		BlockState obsidian = Blocks.OBSIDIAN.defaultBlockState();
		for (BlockPos p : frame) assertTrue(RuleGuard.isPortalFrame(s.c.level, p.getX(), p.getY(), p.getZ(), obsidian), "認得是門框：" + p);
		assertFalse(RuleGuard.isPortalFrame(s.c.level, 14, 64, 5, obsidian), "單獨一塊黑曜石不是門框");
		assertFalse(s.h.kit.guard.canPathBreak(8, 64, -2, obsidian), "尋路不准挖門框");

		Event done = s.run(16, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		for (BlockPos p : frame) assertEquals(Blocks.OBSIDIAN, s.at(p).getBlock(), "門框不動：" + p);
		s.assertWalkable();
	}

	/** 一格高的台階上有一道擋滿整片、2 格高的牆：跳上台階、在直線上挖開過去(翻過去或打穿)，旁邊不挖，不放任何方塊，原地面不換。 */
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
		assertTrue(s.at(new BlockPos(10, 66, 0)).isAir(), "牆在直線上挖開了");
		for (int z : new int[]{-1, 1}) assertEquals(Blocks.STONE, s.at(new BlockPos(10, 66, z)).getBlock(), "旁邊不挖 " + z);
		s.assertWalkable();
	}

	/** 擋滿整片的一排火(地獄石上燒不完的那種)與一排岩漿塊地板：火打熄再走過去，岩漿塊挖掉換成實心方塊，不站上去。 */
	@Test
	void fireOnThePathIsPutOutAndAMagmaFloorIsReplaced() {
		Site s = new Site(20);
		s.box(5, 63, -14, 5, 63, 14, Blocks.NETHERRACK);
		s.box(5, 64, -14, 5, 64, 14, Blocks.FIRE);
		s.box(9, 63, -14, 9, 63, 14, Blocks.MAGMA_BLOCK);

		Event done = s.run(16, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		assertTrue(s.at(s.at(5)).isAir(), "火打熄了：" + s.at(5));
		for (BlockPos b : s.task.route()) {
			assertFalse(s.at(b.below()).is(Blocks.MAGMA_BLOCK), "沒有站在岩漿塊上：" + b.below());
			assertFalse(s.at(b).is(Blocks.FIRE), "沒有走進火裡：" + b);
		}
		s.assertWalkable();
	}

	/**
	 * 橫過整片場地的深岩漿湖：路面直接鋪在岩漿面上過去，高度不變，兩側也補成實心(鋪成 3 格寬；貼著場地邊的基岩牆走時，
	 * 牆那一側本來就是實心，少放一格比較快)；填料先用地獄石，圓石留著。
	 */
	/** 起點在一圈一層深的岩漿裡的小島上：鋪過去的每一格都是 3 格寬(落腳面加兩側)。 */
	@Test
	void aShallowLavaRingIsPavedThreeWide() {
		Site s = new Site(20);
		s.box(-6, 63, -6, 6, 63, 6, Blocks.LAVA);
		s.box(-1, 63, -1, 1, 63, 1, Blocks.STONE);
		s.c.standAt(0.5, 64, 0.5);

		Event done = s.run(12, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (BlockPos b : s.task.route()) {
			if (Math.abs(b.getX()) < 2 && Math.abs(b.getZ()) < 2 || Math.abs(b.getX()) > 6 || Math.abs(b.getZ()) > 6) continue;
			BlockPos floor = b.below();
			for (int d = -1; d <= 1; d++) {
				BlockPos side = Math.abs(b.getX()) >= 2 ? floor.offset(0, 0, d) : floor.offset(d, 0, 0);
				if (Math.abs(side.getX()) <= 6 && Math.abs(side.getZ()) <= 6) {
					assertTrue(s.at(side).getFluidState().isEmpty(), "鋪成 3 格寬：" + side + " route=" + s.task.route());
				}
			}
		}
	}

	/**
	 * 岩漿湖上已有一條自己走路時墊腳留下的一格寬圓石橋(帳本記成尋路墊腳)：開路沿著它走，落腳面留著、改記成正式路面，
	 * 兩側照樣補成 3 格寬(之後的導航不會把它當墊腳拆掉)。
	 */
	@Test
	void anOwnScaffoldBridgeOnTheRouteIsKeptAsFormalAndWidened() {
		Site s = new Site(44);
		s.lakeBetweenWalls();
		for (int x = 4; x <= 36; x++) s.pathScaffold(new BlockPos(x, 63, 0));

		Event done = s.run(40, 64, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		assertTrue(done.text().contains("dug=0"), "橋不拆：" + done.text());
		for (int x = 4; x <= 36; x++) {
			BlockPos floor = new BlockPos(x, 63, 0);
			assertEquals(Blocks.COBBLESTONE, s.at(floor).getBlock(), "原本的橋還在：" + floor);
			for (int dz = -1; dz <= 1; dz += 2) {
				assertTrue(s.at(floor.offset(0, 0, dz)).getFluidState().isEmpty(), "兩側補成 3 格寬：" + floor.offset(0, 0, dz) + " " + done.text() + " route=" + s.task.route());
			}
		}
		s.assertRoadBlocksAreFormal(4, 36);
	}

	/** 目的地就在腳下這一欄、低 4 格(給了高度)：往下開到那一格才算到，進度的剩餘格數算上下差。 */
	@Test
	void aDestinationStraightBelowIsDugDownTo() {
		Site s = new Site(4);

		Event done = s.run(0, 60, 0, 20 * 60 * 2);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true") && done.text().contains("pos=0,60,0") && done.text().contains("blocks_left=0"), done.text());
	}

	/** 目的地(連高度)在岩漿湖裡：從岸上鋪到湖內第三格，最後一步的兩側也要放完才算到(3 步各 3 格，共 9 格)。 */
	@Test
	void aDestinationOnLavaFinishesTheLastStepBeforeArriving() {
		Site s = new Site(44);
		s.lakeBetweenWalls();

		Event done = s.run(6, 64, 0, 20 * 60 * 5);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (int x = 4; x <= 6; x++) {
			for (int z = -1; z <= 1; z++) {
				BlockPos floor = new BlockPos(x, 63, z);
				assertTrue(s.at(floor).getFluidState().isEmpty(), "最後一步也鋪成 3 格寬：" + floor + " " + done.text());
			}
		}
		assertTrue(done.text().contains("placed=9"), done.text());
	}

	@Test
	void aLavaLakeIsCrossedOnItsSurfaceThreeWideWithNetherrackFirst() {
		Site s = new Site(44);
		s.c.give(3, Items.NETHERRACK, 64);
		s.c.give(4, Items.NETHERRACK, 64);
		s.lakeBetweenWalls();

		Event done = s.run(40, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (int x = 4; x <= 36; x++) {
			BlockPos b = s.at(x);
			assertEquals(64, b.getY(), "高度不變：" + b);
			BlockPos floor = b.below();
			assertEquals(Blocks.NETHERRACK, s.at(floor).getBlock(), "路面是地獄石：" + floor);
			assertTrue(s.at(floor.below()).getFluidState().isSource(), "底下還是岩漿，沒有往下填：" + floor.below());
			for (int dz = -1; dz <= 1; dz += 2) {
				BlockState side = s.at(floor.offset(0, 0, dz));
				assertTrue(side.is(Blocks.NETHERRACK) || side.is(Blocks.BEDROCK), "兩側補成實心(貼牆那側本來就是牆)：" + floor.offset(0, 0, dz) + " " + side);
			}
		}
		assertEquals(128, s.c.player.getInventory().countItem(Items.COBBLESTONE), "圓石留著");
		s.assertWalkable();
		s.assertRoadBlocksAreFormal(4, 36);
	}

	/**
	 * 帶的填料不夠鋪過岩漿湖：路線照有料的情況選(仍然直直鋪過去，不因缺料改道)，停在岸上、回報這一段還缺幾個，
	 * 一個方塊都沒放進岩漿；補足填料再呼叫一次，接著從岸上鋪到對岸。
	 */
	@Test
	void tooFewFillBlocksStopOnTheShoreAndACallAfterRestockingPavesAcross() {
		Site s = new Site(44);
		s.c.give(1, ItemStack.EMPTY);
		s.c.give(2, Items.COBBLESTONE, 40);
		s.lakeBetweenWalls();

		Event short_ = s.run(40, null, 0, 20 * 60 * 20);

		assertEquals("task_failed", short_.type(), short_.text());
		assertTrue(short_.text().contains("MISSING_MATERIALS") && short_.text().contains("missing=fill_blocks:")
			&& short_.text().contains("have=40"), short_.text());
		assertTrue(s.task.route().getLast().getX() < 4, "停在岸上：" + s.task.route());
		for (BlockPos p : BlockPos.betweenClosed(4, 63, -14, 36, 63, 14)) {
			assertTrue(s.at(p.immutable()).getFluidState().isSource(), "沒有放進岩漿：" + p);
		}

		s.c.give(3, Items.NETHERRACK, 64);
		s.c.give(4, Items.NETHERRACK, 64);
		Event done = s.run(40, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (int x = 4; x <= 36; x++) {
			BlockPos floor = s.at(x).below();
			for (int dz = -1; dz <= 1; dz++) assertTrue(s.at(floor.offset(0, 0, dz)).getFluidState().isEmpty(), "鋪成 3 格寬：" + floor);
		}
		s.assertWalkable();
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
