package blockagent.game.tasks.build;

import blockagent.core.Event;
import blockagent.core.nav.ActionRules;
import blockagent.core.nav.NavCosts;
import blockagent.core.nav.NavOutcome;
import blockagent.core.world.Hazards;
import blockagent.fake.FakeClient;
import blockagent.game.ActionLog;
import blockagent.game.nav.NavTrace;
import blockagent.game.nav.OwnNav;
import blockagent.game.nav.PathPolicy;
import blockagent.game.tasks.TaskHarness;
import blockagent.game.world.RuleGuard;
import blockagent.game.world.WorkSite;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link MakePathTask} 接上正式導航({@link OwnNav})不進遊戲跑：縮小版的場地(y=58–63 是石頭，人站在 y=64)。
 * 世界、玩家與伺服器的回應由 {@link FakeClient} 提供；導航准拆哪些方塊照正式程式({@code RuleGuard.canPathBreak})。
 *
 * <p>做完後沿著走過的每一格檢查路本身：相鄰兩格高度最多差 1，每一格腳下站得住、淨空 2 格，往下走進的那一格淨空 3 格
 * (回頭跳得上去)，往上走時較低那格頭頂多空 1 格。真的放置與尋路另由遊戲情境 {@code make_path_road}、{@code make_path_nether} 守。
 */
class MakePathTaskFlowTest {
	/** {@link #unlitTunnelsKeepTheirShape} 平的隧道走過的每一格 {@code x:y}：x=0–42 都在 y=64。 */
	private static final String FLAT_TUNNEL = IntStream.rangeClosed(0, 42).mapToObj(x -> x + ":64").collect(Collectors.joining(" "));
	/** {@link #unlitTunnelsKeepTheirShape} 往下的隧道走過的每一格 {@code x:y}：每 3 欄左右降一格的樓梯。 */
	private static final String DOWN_TUNNEL = "0:64 1:64 2:63 3:63 4:63 5:62 6:62 7:62 8:61 9:61 10:60 11:60 12:60 13:59 14:59 15:59 "
		+ "16:58 17:58 18:58 19:57 20:57 21:57 22:56 23:56 24:56 25:55 26:55 27:55 28:54 29:54 30:53 31:53 32:53 "
		+ "33:52 34:52 35:52 36:51 37:51 38:51 39:50 40:50";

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
		Map<BlockPos, Double> burnCosts = Map.of();
		/** 導航的紀錄(寫到暫存資料夾，數重算用)。 */
		private ActionLog log;
		MakePathTask task;

		Site(int x2) {
			h = new TaskHarness((claims, body, hands, guard, tracker, log) -> {
				this.log = log;
				try {
					log.open(Files.createTempDirectory("make-path-flow"));
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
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

				@Override
				public boolean ownRoad(int x, int y, int z) {
					return h.runner.policy().site().get().ownRoadAt(x, y, z);
				}

				@Override
				public String denial(int x, int y, int z, BlockState state) {
					return h.kit.guard.pathBreakDenial(h.runner.policy().site().get(), x, y, z, state);
				}
			};
			return new PathPolicy(h.runner.runningPolicy().path().get(), (_, _, _) -> false, breaks,
				List.of(), burnCosts, List.of(), false);
		}

		void box(int x1, int y1, int z1, int x2, int y2, int z2, Block b) {
			for (BlockPos p : BlockPos.betweenClosed(x1, y1, z1, x2, y2, z2)) c.block(p.immutable(), b);
		}

		Event run(int tx, Integer ty, int tz, int limit) {
			return run(null, tx, ty, tz, limit);
		}

		/** 從 {@code from}(null 是站的地方)開到目的地，跑到結案。 */
		Event run(BlockPos from, int tx, Integer ty, int tz, int limit) {
			begin(from, tx, ty, tz);
			for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
			return ended(limit);
		}

		void begin(BlockPos from, int tx, Integer ty, int tz) {
			task = new MakePathTask(h.kit, from, tx, ty, tz, Math.max(Math.abs(tx), Math.abs(tz)));
			assertTrue(h.start(task).isOk());
		}

		/** 開到路線走過 {@code x} 那一欄就打斷任務(反射接手而結束)，回結案的事件。 */
		Event interruptAt(int x) {
			for (int i = 0; i < 20 * 60 * 20 && h.runner.hasActiveTask() && (task.route().isEmpty() || task.route().getLast().getX() < x); i++) h.tick();
			assertTrue(h.runner.hasActiveTask(), "打斷時還在開：" + task.progress());
			h.runner.interrupt(blockagent.core.result.ErrorCode.INTERRUPTED, "test");
			return ended(0);
		}

		private Event ended(int limit) {
			assertFalse(h.runner.hasActiveTask(), "任務應在 " + limit + " tick 內結案：" + task.progress());
			List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
			assertEquals(1, ended.size(), "結案只回報一次：" + ended);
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

		/** 導航重算的紀錄({@code nav_replan}，含原因)。 */
		List<String> replans() {
			try {
				return Files.readAllLines(log.file()).stream().filter(l -> l.contains("\"nav_replan\"")).toList();
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}

		/** 導航紀錄({@code nav_} 開頭的動作)的結果，依序。 */
		List<String> navRows() {
			try {
				return Files.readAllLines(log.file()).stream()
					.map(line -> JsonParser.parseString(line).getAsJsonObject())
					.filter(row -> row.get("action").getAsString().startsWith("nav_"))
					.map(row -> row.get("result").getAsString()).toList();
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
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
			assertWalkable(false);
		}

		/** 同上；{@code torchesOk} 時淨空那幾格可以是火把(沒有碰撞箱，走得過去)。 */
		void assertWalkable(boolean torchesOk) {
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
				for (int k = 0; k < clear; k++) {
					BlockState c = at(b.above(k));
					assertTrue(c.isAir() || torchesOk && c.is(Blocks.TORCH), "淨空：" + b.above(k) + " " + c);
				}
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

	/**
	 * 橫過整片場地、底下是虛空的 4 格寬深谷：沒有別的走法，鋪橋過去。一腳踩空就掉進虛空，橋鋪成 3 格寬；
	 * 站在已經鋪好的路上把前面那一排放好再走過去，不蹲到邊上探出去放(實玩第 3 條路就是蹲到橋邊時掉下去的)。
	 */
	@Test
	void aRealGapIsBridged() {
		Site s = new Site(30);
		s.box(10, 58, -14, 13, 63, 14, Blocks.AIR);

		Event done = s.run(20, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true") && done.text().contains("hp=20/20"), done.text());
		for (int x = 10; x <= 13; x++) {
			BlockPos b = s.at(x);
			assertEquals(64, b.getY(), "橋和兩岸一樣高：" + b);
			for (int dz = -1; dz <= 1; dz++) assertFalse(s.at(b.below().offset(0, 0, dz)).isAir(), "橋 3 格寬：" + b.below().offset(0, 0, dz));
		}
		s.assertWalkable();
		s.assertRoadBlocksAreFormal(10, 13);
	}

	/**
	 * 目的地被一個上下左右都封死的基岩盒子包著，場地底下是 24 層挖得動的石頭，身上沒有填料：開路沿直線開到盒子的牆邊，
	 * 停在那裡回報走不通、被什麼擋住，不繞、不在盒子外面一直挖。
	 */
	@Test
	void aSealedDestinationStopsAtTheWall() {
		Site s = new Site(60);
		s.c.give(1, ItemStack.EMPTY);
		s.c.give(2, ItemStack.EMPTY);
		s.box(-3, 40, -14, 60, 57, 14, Blocks.STONE);
		s.box(36, 30, -5, 46, 75, 5, Blocks.BEDROCK);
		s.box(37, 31, -4, 45, 74, 4, Blocks.AIR);
		s.box(37, 58, -4, 45, 63, 4, Blocks.STONE);

		Event done = s.run(41, 64, 0, 20 * 60 * 20);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("PATH_BLOCKED") && done.text().contains("blocked at 36,64,0"), done.text());
		assertEquals(35, s.task.route().getLast().getX(), "開到盒子的牆邊：" + s.task.route().getLast() + " " + done.text());
		assertTrue(done.text().contains("dug=0 placed=0"), "沒有在盒子外面挖放：" + done.text());
		s.assertWalkable();
	}

	/**
	 * 人站在淺淺的流水裡(腳那一格是水，腳下是石頭)，前面一欄是 2 格高的石牆：水裡游不過去也跳不上岸，要挖開才過得去，
	 * 但站不住的地方排不出挖的那一步。停下的原因要指著腳那一格的水，不說腳下那塊石頭不是實地
	 * (實玩：人站在流水裡、前面是砂礫，回報卻說腳下的深板岩不是實心地面)。
	 */
	@Test
	void startingInShallowWaterBlamesTheWaterAtTheFeetNotTheFloor() {
		Site s = new Site(20);
		s.c.block(new BlockPos(0, 64, 0), Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 3));
		s.box(1, 64, -14, 1, 65, 14, Blocks.STONE);

		Event done = s.run(8, null, 0, 20 * 60);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("start to 0,64,0: water at the feet at 0,64,0 = water (flowing, level 5)"), "指著腳那一格的水：" + done.text());
		assertFalse(done.text().contains("at 0,63,0"), "不指腳下的石頭：" + done.text());
	}

	/**
	 * 直線上整面別人的磚牆(上下夠高、左右擋滿)：停在牆前，回報說是不准拆、哪一種保護(不是天然方塊也不是自己放的)、哪一格、什麼方塊，
	 * 不混成「受保護或別人的」；給 AI 的回報不附擋下的次數。
	 */
	@Test
	void someoneElsesWallSaysItIsNotNaturalAndNotOurs() {
		Site s = new Site(20);
		s.box(6, 58, -14, 6, 90, 14, Blocks.BRICKS);

		Event done = s.run(12, null, 0, 20 * 60 * 5);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("code=PATH_BLOCKED"), done.text());
		assertTrue(done.text().contains(": " + ActionRules.RULE_NOT_ALLOWED_TO_BREAK + ": " + RuleGuard.PATH_BREAK_OTHERS + " at 6,6"),
			"說是別人的、在牆上那一格：" + done.text());
		assertTrue(done.text().matches("(?s).* at 6,6[45],0 = bricks.*"), "擋下那一格是磚：" + done.text());
		assertFalse(done.text().contains(" protected="), "次數不寫進給 AI 的回報：" + done.text());
		assertEquals(5, s.task.route().getLast().getX(), "停在牆前：" + done.text());
	}

	/**
	 * 實機(2026-12-20 堡壘開路第 1 條，原本只說「要放的方塊沒有地方貼」)的佈置：路旁 z=1 那一欄(第 6 欄)岩漿從 y=75 一路往下流到 y=66(人頭上一格起)，底下是空的、地面挖不下去：頭上一層要封的那一格本身是往下流的岩漿，
	 * 六個鄰格是空氣或岩漿，沒有面可貼。回報說得出擋路的是流下來的岩漿、哪一欄、從多高到多高，擋下那一格是往下流的岩漿。
	 */
	@Test
	void aLavaFallBesideTheRoadIsNamedWithItsColumn() {
		Site s = new Site(20);
		// 地面頂層換成基岩：路鑽不下去，只能從岩漿旁邊平著過
		s.box(-3, 63, -14, 20, 63, 14, Blocks.BEDROCK);
		for (int y = 66; y <= 75; y++) s.c.block(new BlockPos(6, y, 1), Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, 8));

		Event done = s.run(12, null, 0, 20 * 60 * 5);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("code=PATH_BLOCKED"), done.text());
		assertTrue(done.text().contains("the seal over head height against lava coming down the column 6,1 (lava from y=66 up to y=75) "
			+ ActionRules.RULE_NOTHING_TO_ATTACH + " at 6,66,1 = lava (falling)"), "說是流下來的岩漿與它那一欄：" + done.text());
	}

	/**
	 * 實機(2026-12-21 堡壘開路第 1、4 條)的佈置：三格寬的基岩橋懸在空中(第 6 欄 z=1 的橋面缺一格)，旁邊 z=2 那一欄岩漿從 y=75
	 * 一路往下流過橋邊、流到 y=40(底下是空的)。路旁要填的岩漿格本身就是瀑布的一段，上下都是往下流的岩漿、沒有面可貼。
	 * 回報說得出那是一道流下來的岩漿、哪一欄、從多高流到多低，擋下那一格是往下流的岩漿。
	 */
	@Test
	void lavaToFillBesideTheRoadThatIsPartOfAFallIsNamedWithItsColumn() {
		Site s = new Site(20);
		s.box(-3, 58, -14, 20, 63, 14, Blocks.AIR);
		s.box(-3, 63, -1, 20, 63, 1, Blocks.BEDROCK);
		s.c.block(new BlockPos(6, 63, 1), Blocks.AIR);
		for (int y = 40; y <= 75; y++) s.c.block(new BlockPos(6, y, 2), Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, 8));

		Event done = s.run(12, null, 0, 20 * 60 * 5);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("code=PATH_BLOCKED"), done.text());
		assertTrue(done.text().matches("(?s).*the block filling lava beside the road, in lava coming down the column 6,2 \\(lava from y=40 up to y=75\\), "
			+ ActionRules.RULE_NOTHING_TO_ATTACH + " at 6,6[45],2 = lava \\(falling\\).*"), "說是路旁那一道流下來的岩漿與它那一欄：" + done.text());
	}

	/**
	 * 尋路不准拆時說得出是哪一種({@link RuleGuard#pathBreakDenial})：別人的(不在天然清單、不是自己放的)、傳送門框、任務標了不准拆的
	 * (接任務寫的原因)、自己正式放的、自己剛放還沒確認的；准拆的(天然方塊、自己墊腳的)沒有原因。
	 */
	@Test
	void eachKindOfPathBreakRefusalIsNamed() {
		Site s = new Site(20);
		RuleGuard guard = s.h.kit.guard;
		String dim = RuleGuard.currentDim();
		BlockPos bricks = new BlockPos(3, 64, 3);
		s.c.block(bricks, Blocks.BRICKS);
		assertEquals(RuleGuard.PATH_BREAK_OTHERS, guard.pathBreakDenial(WorkSite.NONE, 3, 64, 3, s.at(bricks)));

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
		assertEquals(RuleGuard.PATH_BREAK_PORTAL_FRAME, guard.pathBreakDenial(WorkSite.NONE, 8, 64, -2, s.at(new BlockPos(8, 64, -2))));

		BlockPos stone = new BlockPos(0, 63, 5);
		WorkSite keeping = WorkSite.keeping(java.util.Set.of(stone), "floor of the path this make_path already made");
		assertEquals(RuleGuard.PATH_BREAK_TASK_KEPT + "floor of the path this make_path already made", guard.pathBreakDenial(keeping, 0, 63, 5, s.at(stone)));
		assertNull(guard.pathBreakDenial(WorkSite.NONE, 0, 63, 5, s.at(stone)), "天然石頭准拆");

		BlockPos own = new BlockPos(5, 64, 5);
		s.c.block(own, Blocks.COBBLESTONE);
		String id = RuleGuard.blockId(Blocks.COBBLESTONE.defaultBlockState());
		s.h.ledger.expectPlacement(dim, own.asLong(), id, s.h.tick, false);
		s.h.ledger.onBlockUpdate(dim, own.asLong(), id, false, s.h.tick, true);
		assertEquals(RuleGuard.PATH_BREAK_OWN, guard.pathBreakDenial(WorkSite.NONE, 5, 64, 5, s.at(own)));

		BlockPos pending = new BlockPos(6, 64, 5);
		s.c.block(pending, Blocks.COBBLESTONE);
		s.h.ledger.expectPlacement(dim, pending.asLong(), id, s.h.tick, false);
		assertEquals(RuleGuard.PATH_BREAK_OWN_PENDING, guard.pathBreakDenial(WorkSite.NONE, 6, 64, 5, s.at(pending)));

		BlockPos scaffold = new BlockPos(7, 64, 5);
		s.pathScaffold(scaffold);
		assertNull(guard.pathBreakDenial(WorkSite.NONE, 7, 64, 5, s.at(scaffold)), "自己墊腳的准拆");
	}

	/**
	 * 身上沒有鎬子，直線上擋著一道 5 格寬、2 格高的天然石牆：石頭徒手挖太久，尋路不挖(牆旁邊走得過去，人沒被關住，
	 * 不放行徒手慢挖)，開路又不繞。開到牆前停下，以缺工具回報(要先做或拿一把對的工具)，不說成挖不動、受保護的方塊，
	 * 挖不動的次數也不記進 protected(實玩：鎬子在半路挖壞，回報說普通石頭是 unbreakable (bedrock-like)、protected=106、PATH_BLOCKED)。
	 */
	@Test
	void withoutAPickaxeAStoneWallIsAMissingToolNotAProtectedBlock() {
		Site s = new Site(20);
		s.c.give(0, ItemStack.EMPTY);
		s.box(4, 64, -2, 4, 65, 2, Blocks.STONE);

		Event done = s.run(10, null, 0, 20 * 60 * 5);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("code=MISSING_TOOL"), "缺工具：" + done.text());
		assertFalse(done.text().contains("bedrock"), "不說成基岩那種挖不動的方塊：" + done.text());
		assertTrue(done.text().contains(": " + ActionRules.RULE_NEEDS_TOOL + " at 4,6"), "擋下的是缺工具：" + done.text());
		assertFalse(done.text().contains(ActionRules.RULE_NOT_ALLOWED_TO_BREAK), "沒工具不算受保護：" + done.text());
		// 擋下的次數不寫進給 AI 的回報，留在導航紀錄：停下那一次的排路，缺工具不記進 protected
		List<String> stops = s.navRows().stream().filter(row -> row.contains(ActionRules.RULE_NEEDS_TOOL)).toList();
		assertTrue(!stops.isEmpty() && stops.stream().allMatch(row -> row.contains(" protected=0 missing_tool=")), "沒工具不算受保護：" + stops);
		assertFalse(done.text().contains("rejected_moves " + NavOutcome.REJECTED_MOVES_MEANING + " protected="), "沒工具不算受保護：" + done.text());
		assertEquals(3, s.task.route().getLast().getX(), "開到牆前：" + s.task.route().getLast() + " " + done.text());
		assertTrue(done.text().contains("dug=0"), "牆沒被徒手挖：" + done.text());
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
		assertEquals(List.of(), s.replans(), "換掉岩漿塊不用重算(挖了又放之後不再挖一次)");
		s.assertWalkable();
	}

	/**
	 * 鋪路面要先挖掉一排岩漿塊地板，伺服器落後：每一格都在 ack 之後幾個 tick 才挖掉(原版的延後挖)。
	 * ack 時岩漿塊回來不是伺服器拒絕，等到空氣回來就換成實心方塊接著鋪，不重算。
	 */
	@Test
	void aMagmaFloorTheServerBreaksAFewTicksLateIsStillReplaced() {
		Site s = new Site(20);
		s.box(9, 63, -14, 9, 63, 14, Blocks.MAGMA_BLOCK);
		for (int z = -14; z <= 14; z++) s.c.delaysDestroy(new BlockPos(9, 63, z), 6);

		Event done = s.run(16, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (BlockPos b : s.task.route()) assertFalse(s.at(b.below()).is(Blocks.MAGMA_BLOCK), "沒有站在岩漿塊上：" + b.below());
		assertEquals(List.of(), s.replans(), "晚幾個 tick 才挖掉不用重算");
		s.assertWalkable();
	}

	/**
	 * 一整片岩漿塊當地板、下面是岩漿、兩側是基岩牆繞不過去，起點的地板與整片天花板是基岩(往下開不了階梯：挖出來的階梯頭上要 4 格高)：
	 * 只能在同一個高度把岩漿塊挖掉換成實心方塊鋪過去。正式的 {@code NavWindow} 不能把還沒挖掉的岩漿塊當成不能放(曾經整段 PATH_BLOCKED、
	 * 完全不動工)。不站在岩漿塊上。
	 */
	@Test
	void aMagmaFloorOverLavaBetweenWallsIsReplaced() {
		Site s = new Site(24);
		s.lakeBetweenWalls();
		s.box(4, 63, -14, 36, 63, 14, Blocks.MAGMA_BLOCK);
		s.box(-20, 66, -14, 64, 66, 14, Blocks.BEDROCK);
		s.box(-3, 63, -14, 3, 63, 14, Blocks.BEDROCK);

		Event done = s.run(20, null, 0, 20 * 60 * 10);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (BlockPos b : s.task.route()) assertFalse(s.at(b.below()).is(Blocks.MAGMA_BLOCK), "沒有站在岩漿塊上：" + b.below());
		assertEquals(List.of(), s.replans(), "換掉岩漿塊不用重算(挖了又放之後不再挖一次)");
		assertTrue(s.h.tick < 20 * 60, "20 格路一分鐘內開完：" + s.h.tick + " tick");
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

	/** 目的地就在腳下這一欄、低 4 格(給了高度)：高低差比水平距離大，排不下台階，不動工，回報太陡。 */
	@Test
	void aDestinationStraightBelowIsTooSteep() {
		Site s = new Site(4);

		Event done = s.run(0, 60, 0, 20 * 60 * 2);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("PATH_BLOCKED") && done.text().contains("too_steep") && done.text().contains("blocks_left=4"), done.text());
		assertTrue(done.text().contains("at least 4 blocks away horizontally"), "說出水平至少要離目的地幾格：" + done.text());
	}

	/**
	 * 目的地在 3 格外、高 6 格的石柱頂上：每欄最多上一格，排不下，不動工(不原地往上疊)，回報太陡，
	 * 訊息與提示都寫出水平至少要離目的地 6 格。
	 */
	@Test
	void aDestinationHigherThanItIsFarIsTooSteepAndSaysHowFarToStart() {
		Site s = new Site(10);
		s.box(3, 64, -1, 5, 69, 1, Blocks.STONE);

		Event done = s.run(4, 70, 0, 20 * 60 * 2);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("PATH_BLOCKED") && done.text().contains("too_steep"), done.text());
		assertTrue(done.text().contains("6 blocks higher but only 4 blocks away horizontally"), done.text());
		assertTrue(done.text().contains("must start at least 6 blocks away horizontally"), done.text());
		assertTrue(done.text().contains("hint") && done.text().contains("at least 6 blocks away horizontally from the destination"), done.text());
		assertTrue(done.text().contains("dug=0 placed=0"), "不動工：" + done.text());
	}

	/**
	 * 目的地(連高度)在岩漿湖裡：從岸上鋪到湖內第三格，最後一步的兩側也要放完才算到(湖內 3 格各 3 格寬，
	 * 加上目的地的落腳處：前方那一排 3 格，共 12 格)。
	 */
	@Test
	void aDestinationOnLavaFinishesTheLastStepBeforeArriving() {
		Site s = new Site(44);
		s.lakeBetweenWalls();

		Event done = s.run(6, 64, 0, 20 * 60 * 5);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (int x = 4; x <= 7; x++) {
			for (int z = -1; z <= 1; z++) {
				BlockPos floor = new BlockPos(x, 63, z);
				assertTrue(s.at(floor).getFluidState().isEmpty(), "最後一步也鋪成 3 格寬，目的地周圍八格也補好：" + floor + " " + done.text());
			}
		}
		assertTrue(done.text().contains("placed=12"), done.text());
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
	 * 帶的填料不夠鋪過岩漿湖：路線照有料的情況選(仍然直直鋪過去，不因缺料改道)，缺料只算看得到的這一段，
	 * 用完就停在已經鋪好的 3 格寬路上(腳下與兩側都是實心，不是鋪到一半的一格寬)，回報這一段還缺幾個；
	 * 補足填料再呼叫一次，接著鋪到對岸。
	 */
	@Test
	void tooFewFillBlocksStopOnTheRoadMadeSoFarAndACallAfterRestockingPavesAcross() {
		Site s = new Site(44);
		s.c.give(1, ItemStack.EMPTY);
		s.c.give(2, Items.COBBLESTONE, 40);
		s.lakeBetweenWalls();

		Event short_ = s.run(40, null, 0, 20 * 60 * 20);

		assertEquals("task_failed", short_.type(), short_.text());
		assertTrue(short_.text().contains("MISSING_MATERIALS") && short_.text().contains("missing=fill_blocks:"), short_.text());
		BlockPos stop = s.task.route().getLast();
		assertTrue(stop.getX() < 36, "還沒過湖：" + s.task.route());
		for (int dz = -1; dz <= 1; dz++) {
			BlockPos under = stop.below().offset(0, 0, dz);
			assertTrue(s.at(under).getFluidState().isEmpty() && !s.at(under).isAir(), "停在 3 格寬的路上：" + under + " " + s.at(under));
		}

		List<BlockPos> walked = new java.util.ArrayList<>(s.task.route());
		s.c.give(3, Items.NETHERRACK, 64);
		s.c.give(4, Items.NETHERRACK, 64);
		Event done = s.run(40, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		walked.addAll(s.task.route());
		for (int x = 4; x <= 36; x++) {
			int column = x;
			BlockPos floor = walked.stream().filter(p -> p.getX() == column).findFirst().orElseThrow().below();
			for (int dz = -1; dz <= 1; dz++) assertTrue(s.at(floor.offset(0, 0, dz)).getFluidState().isEmpty(), "鋪成 3 格寬：" + floor);
		}
		s.assertWalkable();
	}

	/**
	 * 從 12 格高的高台開到深坑對岸的低地(堡壘驗收第 1 條結尾)：路在半空 3 格寬，往下開台階要挖開兩側補上的方塊。
	 * 走在 3 格寬的路上腳下那格會跨到兩側，那兩格不當成走過的路面保護起來，台階照樣開得下去，不在橋上來回繞。
	 */
	@Test
	void aHighRoadStepsDownToLowGroundAcrossAPitWithoutWandering() {
		Site s = new Site(44);
		s.c.give(3, Items.NETHERRACK, 64);
		s.c.give(4, Items.NETHERRACK, 64);
		s.c.give(5, Items.NETHERRACK, 64);
		s.box(-3, 64, -4, 1, 75, 4, Blocks.STONE);
		s.box(2, 40, -14, 36, 63, 14, Blocks.AIR);
		s.c.standAt(0.5, 76, 0.5);

		Event done = s.run(42, 64, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text() + " route=" + s.task.route());
		assertTrue(done.text().contains("arrived=true"), done.text());
		assertTrue(s.task.route().size() <= 42 + 12, "沒有在橋上來回繞：" + s.task.route().size() + " " + s.task.route());
		s.assertWalkable();
	}

	/**
	 * 從岩壁裡的小洞往下開一階，下一階的落腳格是岩石、底下是空的：一步要挖兩格再補路面的鋪路(往下一階)。
	 * 挖完上面那一格之後，下面那一格要接著挖完，不能每個 tick 從頭挖起(遊戲測試：地獄開路在終點附近每一步都挖到逾時才重算)。
	 * 頭頂除了下一階那一欄都是基岩(那一欄留 4 格高，開路挖的台階要這麼高；只留那一欄：整排留空就是一條 1 格寬的通道，
	 * 往下一階會挖斷它的地板，開路不准，見 {@code PassageGuard})，只能從這裡往下鋪；岩層底下是深谷，走到對岸。
	 */
	@Test
	void aPavingStepThatDigsTwoBlocksFinishesBoth() {
		Site s = new Site(20);
		s.box(-3, 58, -14, 0, 65, 14, Blocks.STONE);
		s.box(-3, 66, -14, 0, 67, 14, Blocks.AIR);
		s.box(-3, 68, -14, 0, 80, 14, Blocks.BEDROCK);
		s.box(1, 58, -14, 11, 64, 14, Blocks.AIR);
		s.box(1, 65, -14, 11, 66, 14, Blocks.NETHERRACK);
		s.box(1, 67, -14, 11, 80, 14, Blocks.BEDROCK);
		s.box(1, 67, 0, 1, 68, 0, Blocks.AIR);
		s.box(12, 58, -14, 20, 64, 14, Blocks.STONE);
		s.c.standAt(-0.5, 66, 0.5);

		Event done = s.run(15, 65, 0, 20 * 60 * 3);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		assertTrue(s.c.sent.stream().noneMatch(m -> m.contains("abort_break")), "挖到一半沒有放掉重挖：" + s.c.sent);
	}

	/**
	 * 兩座 6 格高的平台中間隔著 5 格寬的缺口(遊戲情境 {@code make_path_platform_gap})：橋和兩岸一樣高、3 格寬。
	 * 低一兩格走兩側落差仍超過 3 格，一樣要 3 格寬，還多上下台階；低三格才安全，要先挖三階下去再挖三階上來，不划算。
	 */
	@Test
	void aDeepGapBetweenTwoPlatformsIsBridgedAtTheBanksHeight() {
		Site s = gapBetweenPlatforms(6);

		Event done = s.run(10, 70, 0, 20 * 60 * 5);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (BlockPos b : s.task.route()) assertEquals(70, b.getY(), "和兩岸一樣高：" + s.task.route());
		for (int x = -2; x <= 2; x++) {
			for (int dz = -1; dz <= 1; dz++) assertFalse(s.at(new BlockPos(x, 69, dz)).isAir(), "缺口 x=" + x + " z=" + dz + " 有橋面(3 格寬)");
		}
	}

	/**
	 * 現況(只記行為，以後改規則時看得到差別)：同樣的平台只有 4 格高時，在缺口裡低一格走、1 格寬。
	 * 低一格時兩側落差剛好 3 格({@link NavCosts#DEFAULT_MAX_FALL})，不算危險、不補兩側，只放 5 格；和岸一樣高要補成 3 格寬放 15 格。
	 * 上下台階只算一次(開路只把水平長度乘上趟數)，所以凹下去再上來比較便宜。
	 */
	@Test
	void aShallowGapIsCrossedOneLowerAndOneWide() {
		Site s = gapBetweenPlatforms(4);

		Event done = s.run(10, 68, 0, 20 * 60 * 5);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true") && done.text().contains("placed=5"), done.text());
		for (int x = -2; x <= 2; x++) {
			assertEquals(67, s.at(x).getY(), "缺口裡低一格：" + s.task.route());
			for (int dz = -3; dz <= 3; dz++) assertEquals(dz != 0, s.at(new BlockPos(x, 66, dz)).isAir(), "缺口 x=" + x + " 只有中間那一格路面");
		}
	}

	/** 東西兩座 {@code height} 格高的石頭平台(x -14..-3 與 3..14，z -3..3)，中間 5 格寬的缺口底下是場地的地面；人站在西邊平台上。 */
	private static Site gapBetweenPlatforms(int height) {
		Site s = new Site(14);
		s.box(-14, 64, -3, -3, 63 + height, 3, Blocks.STONE);
		s.box(3, 64, -3, 14, 63 + height, 3, Blocks.STONE);
		s.c.standAt(-9.5, 64 + height, 0.5);
		return s;
	}

	/** 一道 3 格高的石牆(x=6)與一條淺溝(x=20–21)：路要挖要補。 */
	private static Site wallAndDitch() {
		Site s = new Site(44);
		s.box(6, 64, -14, 6, 66, 14, Blocks.STONE);
		s.box(20, 63, -14, 21, 63, 14, Blocks.AIR);
		return s;
	}

	/** 開路範圍內伺服器世界的方塊(比對兩次開出來的路用)。 */
	private static List<String> world(Site s) {
		List<String> out = new ArrayList<>();
		for (BlockPos p : BlockPos.betweenClosed(-3, 58, -6, 44, 70, 6)) out.add(p.toShortString() + "=" + s.at(p.immutable()));
		return out;
	}

	/**
	 * 開到一半人被推到線外 3 格(反射躲避、擊退)：任務自己用一般的走路導航走回這條路開好的最後一欄，接著開到終點；
	 * 最後的路(走過的每一格與世界的方塊)和一次開完的相同。
	 */
	@Test
	void pushedOffTheLineMidwayWalksBackAndFinishesTheSameRoad() {
		Site once = wallAndDitch();
		Event first = once.run(40, null, 0, 20 * 60 * 20);
		assertEquals("task_done", first.type(), first.text());
		List<BlockPos> route = once.task.route();
		List<String> built = world(once);
		FakeClient.release();

		Site s = wallAndDitch();
		s.begin(null, 40, null, 0);
		for (int i = 0; i < 20 * 60 * 20 && s.task.route().getLast().getX() < 12; i++) s.h.tick();
		assertTrue(s.h.runner.hasActiveTask(), "推開時還在開：" + s.task.progress());
		BlockPos at = s.task.route().getLast();
		s.c.standAt(at.getX() + 0.5, 64, 3.5);
		for (int i = 0; i < 20 * 60 * 20 && s.h.runner.hasActiveTask(); i++) s.h.tick();
		List<Event> ended = s.h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();

		assertEquals(1, ended.size(), "結案只回報一次：" + ended);
		assertEquals("task_done", ended.getFirst().type(), ended.getFirst().text());
		assertTrue(ended.getFirst().text().contains("arrived=true"), ended.getFirst().text());
		// 比對站過哪些格、依先後(衝刺跳進淺溝時可能衝過頭、退回一格再走，路線把那兩格各記兩次；走回線上之後重新起步，到溝邊的速度和一次開完時不同，不一定兩次都發生)
		assertEquals(route.stream().distinct().toList(), s.task.route().stream().distinct().toList(), "站過的每一格和一次開完的相同");
		assertEquals(built, world(s), "開出來的路和一次開完的相同");
	}

	/**
	 * 給起點續做：開到一半任務被打斷，人被移到線外；用同樣的起點與目的地再呼叫，先走回起點、沿原本那條線接著開：
	 * 已經開好的那一段不再挖放，最後的路和一次開完的相同。
	 */
	@Test
	void aRoadInterruptedMidwayIsResumedWithTheSameStartAndDestination() {
		Site once = wallAndDitch();
		Event first = once.run(40, null, 0, 20 * 60 * 20);
		assertEquals("task_done", first.type(), first.text());
		assertTrue(first.text().contains("from=0,64,0") && first.text().contains("to=40,?,0"), "完成的回報帶起點與目的地：" + first.text());
		List<String> built = world(once);
		FakeClient.release();

		Site s = wallAndDitch();
		s.begin(new BlockPos(0, 64, 0), 40, null, 0);
		Event cut = s.interruptAt(12);
		assertTrue(cut.text().contains("from=0,64,0") && cut.text().contains("to=40,?,0"), "中斷的回報帶起點與目的地：" + cut.text());
		int stopX = s.task.route().getLast().getX();
		s.c.standAt(stopX + 0.5, 64, 3.5);
		List<String> before = world(s);

		Event done = s.run(new BlockPos(0, 64, 0), 40, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		assertEquals(0, s.task.route().getFirst().getX(), "從起點接著開：" + s.task.route());
		List<String> after = world(s);
		for (int i = 0; i < before.size(); i++) {
			if (columnX(before.get(i)) <= stopX) assertEquals(before.get(i), after.get(i), "已經開好的那一段不再挖放");
		}
		assertEquals(built, after, "開出來的路和一次開完的相同");
	}

	/**
	 * 給起點續做、人還站在路上：開到一半任務被打斷，人留在路線上；用同樣的起點與目的地再呼叫，從站的地方接著開，不走回起點
	 * (站過的格子不往起點那一側退)，回報的起點仍是指定的起點；已經開好的那一段不再挖放，最後的路和一次開完的相同。
	 */
	@Test
	void aRoadInterruptedMidwayIsResumedFromWhereYouStandOnTheLine() {
		Site once = wallAndDitch();
		once.run(40, null, 0, 20 * 60 * 20);
		List<String> built = world(once);
		FakeClient.release();

		Site s = wallAndDitch();
		s.begin(new BlockPos(0, 64, 0), 40, null, 0);
		s.interruptAt(12);
		BlockPos stop = s.task.route().getLast();
		// 打斷時可能正在兩格之間：站回最後記下的那一格(路線上)
		s.c.standAt(stop.getX() + 0.5, stop.getY(), stop.getZ() + 0.5);
		List<String> before = world(s);

		s.begin(new BlockPos(0, 64, 0), 40, null, 0);
		int minX = stop.getX();
		for (int i = 0; i < 20 * 60 * 20 && s.h.runner.hasActiveTask(); i++) {
			s.h.tick();
			minX = Math.min(minX, s.h.kit.nav.feet().getX());
		}
		Event done = s.ended(20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true") && done.text().contains("from=0,64,0"), "回報的起點仍是指定的起點：" + done.text());
		assertEquals(stop, s.task.route().getFirst(), "從站的地方接著開：" + s.task.route());
		assertEquals(stop.getX(), minX, "不往起點那一側退");
		List<String> after = world(s);
		for (int i = 0; i < before.size(); i++) {
			if (columnX(before.get(i)) <= stop.getX()) assertEquals(before.get(i), after.get(i), "已經開好的那一段不再挖放");
		}
		assertEquals(built, after, "開出來的路和一次開完的相同");
	}

	/** 沒給起點、中途被打斷：回報裡的起點是開工時站的位置，拿它再呼叫一次就接上，最後的路和一次開完的相同。 */
	@Test
	void theStartInTheReportOfAnInterruptedRoadResumesIt() {
		Site once = wallAndDitch();
		once.run(40, null, 0, 20 * 60 * 20);
		List<String> built = world(once);
		FakeClient.release();

		Site s = wallAndDitch();
		s.begin(null, 40, null, 0);
		Event cut = s.interruptAt(25);
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("from=(-?\\d+),(-?\\d+),(-?\\d+)").matcher(cut.text());
		assertTrue(m.find(), "中斷的回報帶起點：" + cut.text());
		BlockPos from = new BlockPos(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
		assertEquals(new BlockPos(0, 64, 0), from);

		Event done = s.run(from, 40, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true") && done.text().contains("from=0,64,0"), done.text());
		assertEquals(built, world(s), "開出來的路和一次開完的相同");
	}

	/**
	 * 暗處開路、身上有火把(替身沒有光照，每一格都連白天都暗)：站到離線上每一支火把都超過它照得夠亮的距離(主世界 13 格)的格子就插一支，
	 * 第 1、15、29 欄；路照樣開到終點、走得通，回報插了幾支。
	 */
	@Test
	void aDarkRoadIsLitAlongTheWay() {
		Site s = wallAndDitch();
		s.c.give(3, Items.TORCH, 16);

		Event done = s.run(40, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true") && done.text().contains("torches_placed=3"), done.text());
		assertFalse(done.text().contains("unlit"), done.text());
		for (int x : new int[] {1, 15, 29}) assertTrue(s.at(s.at(x)).is(Blocks.TORCH), "第 " + x + " 欄插了火把：" + s.at(x));
		assertEquals(13, s.c.player.getInventory().countItem(Items.TORCH));
		s.assertWalkable(true);
	}

	/**
	 * 開好、沿路插過火把的路，反方向再開一次(from 與目的地對調，同一條線)：走過的每一格都已經照亮，不再插火把，也不挖不放；
	 * 身上的火把數不變。
	 */
	@Test
	void aLitRoadMadeTheOtherWayPlacesNoMoreTorchesAndBuildsNothing() {
		Site s = wallAndDitch();
		s.c.give(3, Items.TORCH, 16);
		Event there = s.run(40, null, 0, 20 * 60 * 20);
		assertEquals("task_done", there.type(), there.text());
		assertTrue(there.text().contains("arrived=true") && there.text().contains("torches_placed="), there.text());
		int torches = s.c.player.getInventory().countItem(Items.TORCH);

		Event back = s.run(new BlockPos(40, 64, 0), 0, 64, 0, 20 * 60 * 20);

		assertEquals("task_done", back.type(), back.text());
		assertTrue(back.text().contains("arrived=true"), back.text());
		assertFalse(back.text().contains("torches_placed=") || back.text().contains("unlit"), "反方向不再插火把：" + back.text());
		assertTrue(back.text().contains(" dug=0 placed=0 "), "反方向不挖不放：" + back.text());
		assertEquals(torches, s.c.player.getInventory().countItem(Items.TORCH), "火把數不變");
	}

	/**
	 * 一路挖穿岩石的暗路(x=3–40 整片 17 格高的石頭，翻過去離斜線太遠)：每一步都要挖，導航接下來那一步一直要用手。站到暗的格子時這一步還沒動手、
	 * 可以中斷，就停下來插火把，不等到不用手的路段(遊戲裡 97 格地獄路貼著岩漿海挖的那 26 格隧道，去程一支都沒插，回程沿著挖好的隧道
	 * 走時才補插了 4 支)。開完反方向再開一次，不再插。
	 */
	@Test
	void aTunnelDugAllTheWayIsLitOnTheWayInNotOnTheWayBack() {
		Site s = new Site(44);
		s.box(3, 64, -14, 40, 80, 14, Blocks.STONE);
		s.c.give(3, Items.TORCH, 16);
		Event there = s.run(42, 64, 0, 20 * 60 * 20);
		assertEquals("task_done", there.type(), there.text());
		assertTrue(there.text().contains("arrived=true") && there.text().contains("torches_placed="), "去程挖隧道時就插火把：" + there.text());
		int torches = s.c.player.getInventory().countItem(Items.TORCH);

		Event back = s.run(new BlockPos(42, 64, 0), 0, 64, 0, 20 * 60 * 20);

		assertEquals("task_done", back.type(), back.text());
		assertTrue(back.text().contains("arrived=true") && back.text().contains(" dug=0 placed=0 "), back.text());
		assertFalse(back.text().contains("torches_placed=") || back.text().contains("unlit"), "反方向不再插火把：" + back.text());
		assertEquals(torches, s.c.player.getInventory().countItem(Items.TORCH), "火把數不變");
	}

	/** 平的隧道：x=3–40 整片 17 格高的石頭，從 y=64 挖到同高的 (42,64,0)。 */
	private static Site flatTunnel(boolean torches) {
		Site s = new Site(44);
		s.box(3, 64, -14, 40, 80, 14, Blocks.STONE);
		if (torches) s.c.give(3, Items.TORCH, 16);
		return s;
	}

	/** 往下的隧道：y=40–63 整片石頭，上面再壓著和 {@link #flatTunnel} 一樣的石頭，從 y=64 挖到低 14 格的 (40,50,0)。 */
	private static Site downTunnel(boolean torches) {
		Site s = new Site(44);
		for (int y = 40; y <= 57; y++) s.box(-3, y, -14, 44, y, 14, Blocks.STONE);
		s.box(3, 64, -14, 40, 80, 14, Blocks.STONE);
		if (torches) s.c.give(3, Items.TORCH, 16);
		return s;
	}

	/** 路線每一格的 {@code x:y}(都在 z=0 上)。 */
	private static String profile(List<BlockPos> route) {
		for (BlockPos b : route) assertEquals(0, b.getZ(), "路線在 z=0 上：" + route);
		return String.join(" ", route.stream().map(b -> b.getX() + ":" + b.getY()).toList());
	}

	/**
	 * 每段插火把都會停下來重新規劃，這時腳下已經走過的路面不准拆。挖它旁邊的格子不因此加價，重排後的第一步就不會為了避開它
	 * 先往上挖一格(曾經平的隧道挖成 64→65→66→65→64 的起伏)。
	 */
	@Test
	void aLitFlatTunnelStaysLevel() {
		Site s = flatTunnel(true);
		Event done = s.run(42, 64, 0, 20 * 60 * 20);
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("torches_placed="), "中途停下來插過火把：" + done.text());
		for (BlockPos b : s.task.route()) assertEquals(64, b.getY(), "每一格一樣高：" + profile(s.task.route()));
	}

	/** 往下的隧道插火把重排後也一路往下，不先往上挖一格再下來(曾經在每支火把之後鼓起一格)。 */
	@Test
	void aLitDownwardTunnelNeverClimbs() {
		Site s = downTunnel(true);
		Event done = s.run(40, 50, 0, 20 * 60 * 20);
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("torches_placed="), "中途停下來插過火把：" + done.text());
		List<BlockPos> route = s.task.route();
		for (int i = 1; i < route.size(); i++) {
			assertTrue(route.get(i).getY() <= route.get(i - 1).getY(), "不往上：" + route.get(i) + " " + profile(route));
		}
	}

	/** 不插火把(中途不重排)的兩條隧道形狀固定：路面不算鄰格加價的例外只影響重排，不改一口氣排完的路線。 */
	@Test
	void unlitTunnelsKeepTheirShape() {
		Site flat = flatTunnel(false);
		Event flatDone = flat.run(42, 64, 0, 20 * 60 * 20);
		assertEquals("task_done", flatDone.type(), flatDone.text());
		assertEquals(FLAT_TUNNEL, profile(flat.task.route()), flatDone.text());
		assertTrue(flatDone.text().contains(" dug=76 "), flatDone.text());

		Site down = downTunnel(false);
		Event downDone = down.run(40, 50, 0, 20 * 60 * 20);
		assertEquals("task_done", downDone.type(), downDone.text());
		assertEquals(DOWN_TUNNEL, profile(down.task.route()), downDone.text());
		assertTrue(downDone.text().contains(" dug=103 "), downDone.text());
	}

	/** 平地上的暗路(替身沒有光照，每一格都暗)，伺服器 8 tick 才回；第一支火把點下去的下一個 tick 反射接手、再下一個 tick 交還。 */
	private static Site takeoverAsTheFirstTorchIsPlaced() {
		Site s = new Site(44);
		s.c.give(3, Items.TORCH, 16);
		s.c.serverDelay = 8;
		long[] lit = {-1};
		s.c.eachTick(() -> {
			if (lit[0] < 0 && s.c.sent.stream().anyMatch(op -> op.contains("use torch"))) lit[0] = s.h.tick;
			if (lit[0] >= 0 && s.h.tick == lit[0] + 1) s.h.reflexBegins(blockagent.core.body.Channel.ALL);
			if (lit[0] >= 0 && s.h.tick == lit[0] + 2) s.h.reflexEnds();
		});
		return s;
	}

	private static long torchClicks(Site s) {
		return s.c.sent.stream().filter(op -> op.contains("use torch")).count();
	}

	/**
	 * 第一支火把送出後被反射接手、交還時伺服器還沒回：回來先接回那一下等伺服器回報(人站的那一格還在等回送時，導航把它當成不知道的格子，
	 * 從那裡排路會以 {@code stopped=unloaded} 停在原地)，再接著開到終點。伺服器收下那一支：算插好、不再點，照常在第 15、29 欄插。
	 */
	@Test
	void aTakeoverRightAfterATorchIsSentStillFinishesTheRoad() {
		Site s = takeoverAsTheFirstTorchIsPlaced();

		Event done = s.run(40, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true") && done.text().contains("torches_placed=3"), done.text());
		assertEquals(3, torchClicks(s), s.c.sent.toString());
		for (int x : new int[] {1, 15, 29}) assertTrue(s.at(s.at(x)).is(Blocks.TORCH), "第 " + x + " 欄插了火把：" + s.at(x));
		s.assertWalkable(true);
	}

	/**
	 * 同上，但伺服器拒絕第一支(點在第 1 欄的地板上)：回來接回那一下，等到伺服器的回報才結算，不把客戶端的預測算成插好；
	 * 那一格記成插不了(回報 {@code torch_missing=1})，離它照得夠亮的距離內不再插，第 15、29 欄照常插，路開到終點。
	 * 第一格在兩邊最後都沒有火把，那一支只點一次。
	 */
	@Test
	void aTorchTheServerRefusesDuringATakeoverIsNotOnTheServer() {
		Site s = takeoverAsTheFirstTorchIsPlaced();
		BlockPos first = new BlockPos(1, 64, 0);
		s.c.refuse(first.below());

		Event done = s.run(40, null, 0, 20 * 60 * 20);
		s.h.ticks(s.c.serverDelay);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true") && done.text().contains("torches_placed=2") && done.text().contains("torch_missing=1"),
			done.text());
		assertEquals(1, s.c.sent.stream().filter(op -> op.contains("use torch on 1, 63, 0")).count(), s.c.sent.toString());
		assertEquals(3, torchClicks(s), s.c.sent.toString());
		assertTrue(s.c.serverBlock(first).isAir());
		assertTrue(s.c.clientBlock(first).isAir());
		for (int x : new int[] {15, 29}) assertTrue(s.at(s.at(x)).is(Blocks.TORCH), "第 " + x + " 欄插了火把：" + s.at(x));
	}

	/**
	 * 開路途中(走路、挖牆、填溝的時候，不是插火把時)被反射暫停 2 tick 再交還：接著開到終點，走過的每一格都走得回去。
	 * 每隔 37 tick 接手一次(這條路共 5 次)，落在挖牆、填溝與走路各段。
	 * 最後的路(走過的每一格與世界的方塊)和一次開完的相同：交還後從站的地方重排，腳下走過的路面不准拆，但不讓旁邊的格子加價，
	 * 重排的第一步不會為了離它遠一點踩上牆的第一層。
	 */
	@Test
	void aRoadPausedByReflexesMidwayFinishesTheSameRoad() {
		Site once = wallAndDitch();
		Event whole = once.run(40, null, 0, 20 * 60 * 20);
		assertEquals("task_done", whole.type(), whole.text());
		List<String> built = world(once);
		List<BlockPos> route = once.task.route();
		FakeClient.release();

		Site s = wallAndDitch();
		int[] takeovers = {0};
		s.c.eachTick(() -> {
			if (s.h.tick % 37 == 0 && s.h.tick > 0) {
				s.h.reflexBegins(blockagent.core.body.Channel.ALL);
				takeovers[0]++;
			}
			if (s.h.tick % 37 == 2 && s.h.tick > 2) s.h.reflexEnds();
		});

		Event done = s.run(40, null, 0, 20 * 60 * 20);

		assertTrue(takeovers[0] >= 3, "途中接手了幾次：" + takeovers[0]);
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		s.assertWalkable();
		assertEquals(route, s.task.route(), "走過的格子和一次開完的相同");
		assertEquals(built, world(s), "開出來的路和一次開完的相同");
	}

	/** 替身沒有方塊落下：每個 tick 讓 {@code x} 那一欄伺服器世界裡懸空的礫石往下掉一格(原版落下的方塊落地後放回同一種方塊)。 */
	private static void gravelFalls(Site s, int x, int z) {
		s.c.eachTick(() -> {
			for (int y = 58; y < 80; y++) {
				BlockPos at = new BlockPos(x, y, z);
				if (s.c.serverBlock(at).isAir() && s.c.serverBlock(at.above()).is(Blocks.GRAVEL)) {
					s.c.serverSets(at, Blocks.GRAVEL.defaultBlockState());
					s.c.serverSets(at.above(), Blocks.AIR.defaultBlockState());
				}
			}
		});
	}

	/**
	 * 一道 13 格高的石牆(x=5–9，翻過去離斜線太遠，只能挖穿)，x=7 那一欄頭頂上方 3 格是礫石(y=66–68)：挖開那一欄後礫石一格一格落下回填，
	 * 要再挖開才往前；開到終點，那一欄從路面到原本的礫石都是空的，走過的每一格都走得回去。
	 */
	@Test
	void gravelAboveATunnelThatFallsInIsDugAgainUntilTheWayIsClear() {
		Site s = new Site(20);
		s.box(5, 64, -14, 9, 76, 14, Blocks.STONE);
		s.box(7, 66, 0, 7, 68, 0, Blocks.GRAVEL);
		gravelFalls(s, 7, 0);

		Event done = s.run(14, 64, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		for (int y = 64; y <= 68; y++) assertTrue(s.at(new BlockPos(7, y, 0)).isAir(), "x=7 y=" + y + "：" + s.at(new BlockPos(7, y, 0)));
		long digs = s.c.sent.stream().filter(op -> op.contains("start_break 7, 6")).count();
		assertTrue(digs >= 4, "回填的礫石又挖了(兩格石頭之外)：" + s.c.sent);
		s.assertWalkable();
	}

	/**
	 * 排好路之後(人走到第 3 欄時)，第 8 欄的路上落下兩格礫石(腳那格與頭那格)：照樣開到終點、每一格走得回去。
	 * 應該把兩格都挖開、路面照原本的高度(y=64)走過去；現在只挖頭那一格、踩上腳那格的礫石走過去(第 8 欄 y=65)，礫石留在路上，
	 * 是已知缺陷 docs/KNOWN_ISSUES.md R185，先鎖定現況，修好時改成斷言兩格都挖開。
	 */
	@Test
	void gravelThatFallsOntoThePlannedRoadIsCrossed() {
		Site s = new Site(20);
		BlockPos feet = new BlockPos(8, 64, 0), head = feet.above();
		boolean[] fell = {false};
		s.c.eachTick(() -> {
			if (!fell[0] && !s.task.route().isEmpty() && s.task.route().getLast().getX() == 3) {
				s.c.serverSets(feet, Blocks.GRAVEL.defaultBlockState());
				s.c.serverSets(head, Blocks.GRAVEL.defaultBlockState());
				fell[0] = true;
			}
		});

		Event done = s.run(14, 64, 0, 20 * 60 * 20);

		assertTrue(fell[0]);
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		assertTrue(s.at(head).isAir(), "頭那一格挖開了");
		s.assertWalkable();
		// R185 的現況：腳那格的礫石留著，路踩上去
		assertTrue(s.at(feet).is(Blocks.GRAVEL), "R185 修好了：改成斷言腳那格也挖開");
		assertTrue(s.task.route().contains(head), "R185 修好了：改成斷言第 8 欄走 y=64");
	}

	/**
	 * 往下開階梯到地底的座標(東 12 格、往下 12 格，每往前一格下一格)：停在目的地那一格，每一階都走得回去；
	 * 暗處沿路插火把(第 1 欄與第 8 欄)，走過的每一格離一支火把都不超過它照得夠亮的距離(主世界 13 格，曼哈頓距離)。
	 */
	@Test
	void aStairDownToAnUndergroundPointEndsThereLitAndWalkableBack() {
		Site s = new Site(20);
		s.box(-3, 40, -14, 20, 57, 14, Blocks.STONE);
		s.c.give(3, Items.TORCH, 16);
		BlockPos target = new BlockPos(12, 52, 0);

		Event done = s.run(target.getX(), target.getY(), target.getZ(), 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		assertFalse(done.text().contains("unlit"), done.text());
		assertEquals(target, s.c.player.blockPosition());
		assertEquals(target, s.task.route().getLast());
		List<BlockPos> torches = new ArrayList<>();
		for (BlockPos p : BlockPos.betweenClosed(-1, 50, -2, 14, 66, 2)) if (s.at(p.immutable()).is(Blocks.TORCH)) torches.add(p.immutable());
		assertEquals(List.of(new BlockPos(8, 56, 0), new BlockPos(1, 63, 0)), torches);
		for (BlockPos p : s.task.route()) assertTrue(torches.stream().anyMatch(t -> t.distManhattan(p) <= 13), "照得到：" + p);
		s.assertWalkable(true);
	}

	/**
	 * 第 1 欄的地板是 7 層雪(頂面撐不住火把)：那一格插不了，記成插不了(回報 {@code torch_missing=1})，照樣開到終點；
	 * 插不了的那一格在照得夠亮的距離(13 格)內算處理過，下一支插在第 15 欄，之後第 29 欄。
	 * 結果第 0、1 欄離最近的火把(第 15 欄)超過 13 格、留著暗，回報也沒有 {@code unlit}，是已知缺陷 docs/KNOWN_ISSUES.md R186，先鎖定現況。
	 */
	@Test
	void aCellThatCannotTakeATorchIsReportedMissingAndTheNextTorchIsBeyondItsReach() {
		Site s = new Site(44);
		s.c.give(3, Items.TORCH, 16);
		s.c.block(new BlockPos(1, 63, 0), Blocks.SNOW.defaultBlockState().setValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS, 7));

		Event done = s.run(40, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true") && done.text().contains("torches_placed=2") && done.text().contains("torch_missing=1"),
			done.text());
		assertFalse(done.text().contains("unlit"), "R186 修好了：改成斷言回報沒照亮的範圍或補插：" + done.text());
		List<BlockPos> torches = new ArrayList<>();
		for (BlockPos p : BlockPos.betweenClosed(-1, 60, -2, 42, 66, 2)) if (s.at(p.immutable()).is(Blocks.TORCH)) torches.add(p.immutable());
		assertEquals(List.of(new BlockPos(15, 64, 0), new BlockPos(29, 64, 0)), torches);
	}

	/** 暗處開路、身上沒有火把：照樣開到終點，回報路上有幾處該插卻沒照亮、從哪到哪。 */
	@Test
	void aDarkRoadWithoutTorchesIsStillMadeAndReportedUnlit() {
		Site s = wallAndDitch();

		Event done = s.run(40, null, 0, 20 * 60 * 20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains("arrived=true"), done.text());
		assertTrue(done.text().contains("unlit=3 unlit_from=1,64,0 unlit_to=29,64,0"), done.text());
		s.assertWalkable();
	}

	/** {@link #world} 一行的 x。 */
	private static int columnX(String line) {
		return Integer.parseInt(line.substring(0, line.indexOf(',')).strip());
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

	// 在直線上先走幾步，再讓前方一格的危險成本升高。蕈柄在威脅後面，遠牆才是無法通過的障礙。
	private static final int TRIGGER_X = 3;
	private static final int STEM_X = TRIGGER_X + 5;
	private static final int WALL_X = STEM_X + 8;
	private static final int GOAL_X = WALL_X + 2;
	private static final int FEET_Y = 64;
	// 測試護欄：每欄給一秒，另留一倍給挖掘與重算，不用耗時判定進度。
	private static final int ROAD_TICKS = GOAL_X * 20 * 2;

	@Test
	void partialRoadWithoutReplanReachesTheBarrier() throws IOException {
		checkRoad(true, false);
	}

	@Test
	void completeRoadWithReplanReachesTheGoal() throws IOException {
		checkRoad(false, true);
	}

	@Test
	void partialRoadWithProgressStillReachesTheBarrierAfterReplan() throws IOException {
		checkRoad(true, true);
	}

	private static void checkRoad(boolean barrier, boolean replan) throws IOException {
		Site s = new Site(GOAL_X + 2);
		// 立柱高過能一步跨上的高度，牆上下封住所有可能的落腳高度。
		s.box(STEM_X, FEET_Y, 0, STEM_X, FEET_Y + 5, 0, Blocks.CRIMSON_STEM);
		if (barrier) s.box(WALL_X, FEET_Y - GOAL_X, 0, WALL_X, FEET_Y + GOAL_X, 0, Blocks.BEDROCK);
		s.begin(null, GOAL_X, FEET_Y, 0);
		while (s.h.tick < ROAD_TICKS && s.h.runner.hasActiveTask() && s.c.player.getX() < TRIGGER_X) s.h.tick();
		assertTrue(s.h.runner.hasActiveTask() && s.c.player.getX() >= TRIGGER_X && s.c.player.getX() < STEM_X, s.task.progress());
		assertEquals(1, s.nav.routesAdopted());
		if (replan) s.burnCosts = Map.of(new BlockPos(TRIGGER_X + 2, FEET_Y, 0), Hazards.BURN_COST);
		while (s.h.tick < ROAD_TICKS && s.h.runner.hasActiveTask()) s.h.tick();
		Event end = s.ended(ROAD_TICKS);
		List<String> trace = Files.readAllLines(s.log.file()).stream()
			.map(line -> JsonParser.parseString(line).getAsJsonObject())
			.filter(row -> row.get("action").getAsString().startsWith("nav_"))
			.map(row -> row.get("result").getAsString()).toList();
		// 只比同一趟的前兩次排路，走到牆邊後會另算一次確認受阻。
		List<String> plans = trace.stream().filter(row -> row.contains("goal=\"road ")).toList();
		String status = barrier ? "status=partial" : "status=reached";
		assertTrue(!plans.isEmpty() && plans.getFirst().contains(status), trace.toString());
		assertTrue(end.text().contains("from=0," + FEET_Y + ",0") && end.text().contains("to=" + GOAL_X + "," + FEET_Y + ",0"), end.text());
		if (replan) {
			assertTrue(plans.size() >= 2 && plans.get(1).contains(status), trace.toString());
			String trip = plans.getFirst().split(" ")[0];
			assertTrue(trip.startsWith("trip=") && plans.get(1).startsWith(trip + " "), trace.toString());
			assertTrue(trace.stream().anyMatch(row -> row.startsWith(trip + " reason=hazard_cost_increased ")), trace.toString());
		} else {
			assertTrue(s.replans().isEmpty(), trace.toString());
		}
		if (barrier) {
			assertEquals("task_failed", end.type(), end.text());
			assertTrue(s.at(new BlockPos(WALL_X, FEET_Y, 0)).is(Blocks.BEDROCK));
			assertFalse(end.text().contains("partial_segment_loop"), end.text());
			assertEquals(WALL_X - 1, s.task.route().getLast().getX(), end.text());
			assertTrue(end.text().contains("PATH_BLOCKED") && end.text().contains("blocked at " + WALL_X + ","), end.text());
		} else {
			assertEquals("task_done", end.type(), end.text());
			assertTrue(end.text().contains("arrived=true"), end.text());
		}
		assertTrue(s.at(new BlockPos(STEM_X, FEET_Y, 0)).isAir(), end.text());
		s.assertWalkable();
	}
}
