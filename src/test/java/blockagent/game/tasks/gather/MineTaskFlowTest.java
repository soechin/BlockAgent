package blockagent.game.tasks.gather;

import blockagent.core.Event;
import blockagent.core.nav.NavOutcome;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import blockagent.core.items.ItemMatcher;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link MineTask} 不進遊戲從開工跑到結案：石頭平地上露著一塊鐵礦，玩家拿著石鎬站在幾格外。
 * 任務、動作與所有權追蹤走正式程式，導航使用 {@link TaskHarness} 預設的 FakeNav。
 * 世界、玩家、掉落物與伺服器的回應由 {@link FakeClient} 提供。要驗正式 OwnNav 整合見 {@link MineScenariosTest}。
 * <p>
 * 這裡驗走近、挖、撿的順序、連挖兩格的間隔、被接管時放開左鍵並重挖、取消時放開左鍵後不再出手、缺工具、伺服器放回或不回應挖掉的方塊、不挖別人放的方塊，
 * 以及一格挖太久就放手、連續幾個目標走不到以受困結案(搜尋預算用完的不算)、走到一半目標被別人挖走就換下一個、{@code tool_match} 指定的工具挖完一塊就壞掉、
 * 收尾時背包滿了不去撿、撿不到的掉落物到時限就留下、走不到的掉落物列出位置與原因、先前沒撿到的掉落物在挖新目標之前再撿一次。
 * 導航往下挖與墊高靠替身自訂的挖墊代價，而且不受重力，走到的 tick 只代表替身；工具層的開工前檢查與提醒、真的工具耐久與附魔、
 * 原版的樹與掉落物、真的導航被別人的牆擋住、被傳送走後走回來、暫停鍵由驗收題庫 {@code @mine} 守。
 */
class MineTaskFlowTest {
	private static final BlockPos ORE = new BlockPos(6, 64, 0);
	private static final BlockPos BURIED = new BlockPos(6, 61, 0);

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
		MineTask task;

		Site() {
			c.floor(-8, -8, 12, 8, 63, Blocks.STONE);
			c.block(ORE, Blocks.IRON_ORE);
			c.drops(Blocks.IRON_ORE, Items.RAW_IRON, 1);
			c.give(0, Items.STONE_PICKAXE, 1);
			c.ticksPerBlock = 5;
		}

		void start(int count) {
			task = new MineTask(h.kit, List.of(Blocks.IRON_ORE), "iron_ore", count, 16, false);
			assertTrue(h.start(task).isOk());
		}

		Event finish(int limit) {
			for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), "任務應在 " + limit + " tick 內結案：" + task.progress() + " sent=" + c.sent);
			List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
			assertEquals(1, ended.size(), "結案只回報一次");
			return ended.get(0);
		}
	}

	@Test
	void walksToTheOreDigsItAndPicksUpTheDrop() {
		Site s = new Site();
		s.start(1);

		Event done = s.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=1/1 mined=1 extra_dug=0 "), done.text());
		// 石鎬挖鐵礦每 tick 4 / 3 / 30，第 23 下挖掉
		assertEquals(List.of("t8 start_break 6, 64, 0", "t31 stop_break 6, 64, 0"), s.c.sent);
		assertEquals(2, s.h.nav.started, "走近一次、走去撿一次");
		assertEquals(1, s.c.count(Items.RAW_IRON));
		assertTrue(s.c.dropsOnGround().isEmpty());
	}

	/** 地表下四層石頭，鐵礦埋在 {@code (6, 61, 0)}，四周都是石頭；{@code cover} 不是 null 時最上面兩層(地表與它下面一層)換成它。 */
	private static Site buried(net.minecraft.world.level.block.Block cover) {
		Site s = new Site();
		s.c.block(ORE, Blocks.STONE);
		for (int y = 59; y <= 62; y++) s.c.floor(-8, -8, 12, 8, y, Blocks.STONE);
		if (cover != null) {
			s.c.floor(-8, -8, 12, 8, 62, cover);
			s.c.floor(-8, -8, 12, 8, 63, cover);
		}
		s.c.block(BURIED, Blocks.IRON_ORE);
		return s;
	}

	@Test
	void theNavigationDigsDownToABuriedOre() {
		Site s = buried(null);
		s.start(1);

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=1/1 mined=1 "), done.text());
		// 導航走到礦上方旁邊(5, 64)，往下挖穿腳下的地表石頭(5, 63；石鎬每 tick 4 / 1.5 / 30，第 12 下挖掉)掉下一格，站在 5, 62 上。
		// 這時礦已在伸手距離內，任務停下導航，從上面先挖掉擋視線的 6, 63、6, 62 再挖礦(挖掉一格後原版停 5 tick，左鍵沒放開接著累積)。
		// 礦掉在坑底，走過去撿會往下開一格台階(5, 62, 0)進坑
		assertEquals(List.of("t27 start_break 5, 63, 0", "t39 stop_break 5, 63, 0", "t44 start_break 6, 63, 0", "t60 stop_break 6, 63, 0",
			"t61 start_break 6, 62, 0", "t78 stop_break 6, 62, 0", "t79 start_break 6, 61, 0", "t107 stop_break 6, 61, 0",
			"t116 start_break 5, 62, 0", "t133 stop_break 5, 62, 0"), s.c.sent);
		assertEquals(1, s.c.count(Items.RAW_IRON));
		assertTrue(s.c.clientBlock(new BlockPos(5, 63, 0)).isAir() && s.c.clientBlock(new BlockPos(6, 63, 0)).isAir());
	}

	@Test
	void theNavigationDoesNotDigThroughBlocksSomeoneElsePlaced() {
		Site s = buried(Blocks.STONE_BRICKS);
		s.start(1);

		Event done = s.finish(300);

		// 礦在石頭裡，但要下去得先挖穿地表的磚(別人放的，規矩不准尋路拆)，導航找不到路就立即放棄
		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine code=PATH_BLOCKED block=iron_ore collected=0/1 mined=0 "), done.text());
		assertEquals(2, s.h.tick);
		assertTrue(s.c.sent.isEmpty(), "別人的方塊不挖：" + s.c.sent);
	}

	@Test
	void aLogOutOfReachIsReachedByPillaringUpAndThePillarIsTakenDownAfterwards() {
		Site s = new Site();
		BlockPos log = new BlockPos(6, 72, 0);
		s.c.block(log, Blocks.OAK_LOG);
		s.c.give(1, Items.DIRT, 16);
		s.c.give(2, Items.IRON_AXE, 1);
		s.task = new MineTask(s.h.kit, List.of(Blocks.OAK_LOG), "oak_log", 1, 16, false);
		assertTrue(s.h.start(s.task).isOk());

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=oak_log collected=1/1 mined=1 "), done.text());
		// 站在地上搆不到：導航每段最多墊兩格(在腳下放泥土)，墊兩段後伸手砍原木(鐵斧每 tick 6 / 2 / 30，第 10 下)；
		// 收尾由上往下拆掉自己墊的四格(泥土每 tick 1 / 0.5 / 30，15 下，加上原版挖掉前一格後的 5 tick 冷卻)
		assertEquals(List.of("t27 use dirt on 4, 63, 0 up", "t32 use dirt on 4, 64, 0 up", "t39 use dirt on 4, 65, 0 up", "t44 use dirt on 4, 66, 0 up",
			"t45 start_break 6, 72, 0", "t55 stop_break 6, 72, 0",
			"t58 start_break 4, 67, 0", "t78 stop_break 4, 67, 0", "t83 start_break 4, 66, 0", "t103 stop_break 4, 66, 0",
			"t108 start_break 4, 65, 0", "t128 stop_break 4, 65, 0", "t133 start_break 4, 64, 0", "t153 stop_break 4, 64, 0"), s.c.sent);
		assertEquals(1, s.c.count(Items.OAK_LOG));
		for (int y = 64; y <= 67; y++) assertTrue(s.c.clientBlock(new BlockPos(4, y, 0)).isAir(), "鷹架拆乾淨：y=" + y);
		assertEquals(java.util.Set.of(), s.h.kit.carry.takeScaffolds(s.c.level.dimension().identifier().toString()));
	}

	/**
	 * 同上，但伺服器對拆最上面那格鷹架一直不回應：客戶端預測挖掉、人照樣往下掉，其餘三格照常拆掉。
	 * 等到期限沒有那一格的回送就不算拆掉，交給下一個建造任務接手；伺服器上那格泥土還在，回報列出那一格。
	 */
	@Test
	void aPillarBlockTheServerNeverAnswersIsLeftForTheNextTask() {
		Site s = new Site();
		BlockPos log = new BlockPos(6, 72, 0);
		BlockPos top = new BlockPos(4, 67, 0);
		s.c.block(log, Blocks.OAK_LOG);
		s.c.give(1, Items.DIRT, 16);
		s.c.give(2, Items.IRON_AXE, 1);
		s.c.ignore(top);
		s.task = new MineTask(s.h.kit, List.of(Blocks.OAK_LOG), "oak_log", 1, 16, false);
		assertTrue(s.h.start(s.task).isOk());

		Event done = s.finish(600);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" scaffold_left=4,67,0 "), done.text());
		assertTrue(s.c.serverBlock(top).is(Blocks.DIRT));
		for (int y = 64; y <= 66; y++) assertTrue(s.c.serverBlock(new BlockPos(4, y, 0)).isAir(), "其餘鷹架拆掉：y=" + y);
		assertEquals(java.util.Set.of(top), s.h.kit.carry.takeScaffolds(s.c.level.dimension().identifier().toString()));
	}

	/**
	 * 水池底的黑曜石：玩家站在兩格深的水底，頭在水裡，挖掘慢 5 倍(原版 {@code Player.getDestroySpeed} 乘水下挖掘速度 0.2)。
	 * 鑽石鎬站穩時每 tick 8 / 50 / 30，188 下；在水裡要 938 tick，超過挖一格與等確認的期限，但這兩個期限照當下的挖掘速度計時，照樣挖完。
	 */
	@Test
	void obsidianUnderWaterTakesFiveTimesLongerAndIsStillDug() {
		Site s = new Site();
		BlockPos obsidian = new BlockPos(2, 63, 0);
		s.c.block(ORE, Blocks.STONE);
		s.c.floor(-8, -8, 12, 8, 62, Blocks.STONE);
		s.c.block(obsidian, Blocks.OBSIDIAN);
		s.c.drops(Blocks.OBSIDIAN, Items.OBSIDIAN, 1);
		for (int y = 64; y <= 65; y++) s.c.floor(-8, -8, 12, 8, y, Blocks.WATER);
		s.c.give(0, Items.DIAMOND_PICKAXE, 1);
		s.task = new MineTask(s.h.kit, List.of(Blocks.OBSIDIAN), "obsidian", 1, 16, false);
		assertTrue(s.h.start(s.task).isOk());

		Event done = s.finish(1200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=obsidian collected=1/1 mined=1 "), done.text());
		assertEquals(List.of("t1 start_break 2, 63, 0", "t939 stop_break 2, 63, 0"), s.c.sent.subList(0, 2));
		assertEquals(1, s.c.count(Items.OBSIDIAN));
	}

	@Test
	void minesASecondOreAfterTheBreakDelay() {
		Site s = new Site();
		s.c.block(new BlockPos(6, 64, 3), Blocks.IRON_ORE);
		s.start(2);

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=2/2 mined=2 extra_dug=0 "), done.text());
		// 挖掉一格後原版停 5 tick 才累積下一格的進度
		assertEquals(List.of("t8 start_break 6, 64, 0", "t31 stop_break 6, 64, 0", "t37 start_break 6, 64, 3", "t65 stop_break 6, 64, 3"), s.c.sent);
		assertEquals(2, s.c.count(Items.RAW_IRON));
	}

	@Test
	void aReflexMidDigLetsGoAndTheDigStartsOverAfterwards() {
		Site s = new Site();
		s.start(1);
		s.h.ticks(20);
		s.h.reflexBegins(blockagent.core.body.Channel.ALL);
		s.h.ticks(30);
		assertEquals(List.of("t8 start_break 6, 64, 0", "t20 abort_break 6, 64, 0"), s.c.sent, "被接手時放開左鍵");
		assertTrue(s.c.clientBlock(ORE).is(Blocks.IRON_ORE));
		s.h.reflexEnds();

		Event done = s.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertEquals(List.of("t51 start_break 6, 64, 0", "t74 stop_break 6, 64, 0"), s.c.sent.subList(2, 4), "進度不保留，重新挖 23 下");
		assertEquals(1, s.c.count(Items.RAW_IRON));
	}

	@Test
	void withoutAToolThatYieldsTheDropItDoesNotDig() {
		Site s = new Site();
		s.c.give(0, Items.AIR, 0);
		s.start(1);

		Event failed = s.finish(20);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=MISSING_TOOL block=iron_ore collected=0/1 mined=0 "), failed.text());
		assertTrue(s.c.sent.isEmpty());
	}

	@Test
	void anOreTheServerPutsBackIsNotCounted() {
		Site s = new Site();
		s.c.refuse(ORE);
		s.start(1);

		Event failed = s.finish(200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=PATH_BLOCKED block=iron_ore collected=0/1 mined=0 "), failed.text());
		assertTrue(failed.text().contains("| the server put 1 broken iron_ore back"), failed.text());
		assertTrue(s.c.clientBlock(ORE).is(Blocks.IRON_ORE));
		assertEquals(2, s.c.sent.size(), "放回來的那一格不再挖：" + s.c.sent);
	}

	/** 伺服器落後：ack 時礦還在，幾個 tick 後才挖掉、掉出粗鐵(原版的延後挖)。不當成放回來，照樣算挖到、撿起來。 */
	@Test
	void anOreTheServerBreaksAFewTicksLateIsCounted() {
		Site s = new Site();
		s.c.delaysDestroy(ORE, 6);
		s.start(1);

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=1/1 mined=1 "), done.text());
		assertEquals(1, s.c.count(Items.RAW_IRON));
		assertEquals(2, s.c.sent.size(), "只挖一次：" + s.c.sent);
	}

	@Test
	void anOreTheServerPutsBackIsSkippedForTheNextOne() {
		Site s = new Site();
		BlockPos other = new BlockPos(6, 64, 3);
		s.c.block(other, Blocks.IRON_ORE);
		s.c.refuse(ORE);
		s.start(1);

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=1/1 mined=1 "), done.text());
		assertEquals(1, s.c.count(Items.RAW_IRON));
		assertTrue(s.c.clientBlock(ORE).is(Blocks.IRON_ORE));
		assertTrue(s.c.clientBlock(other).isAir());
	}

	/** R153：伺服器對挖除一直不回應時，超過確認期限必須退掉預測次數、記進 unconfirmed，不得照預測算成功。 */
	@Test
	void whenTheServerNeverAnswersTheBreakItIsUnconfirmedAfterTheWindow() {
		Site s = new Site();
		s.c.ignore(ORE);
		s.start(1);

		Event failed = s.finish(300);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=TIMEOUT block=iron_ore collected=0/1 mined=0 "), failed.text());
		assertTrue(failed.text().contains("unconfirmed=1"), failed.text());
		assertTrue(failed.text().contains("the server did not confirm 1 broken iron_ore"), failed.text());
	}

	/** R103：採集途中被外力帶離超過 radius，回到下一輪時仍以 origin ± radius 掃描並完成剩餘目標。 */
	@Test
	void afterBeingTakenAwayBeyondRadiusItStillMinesTheRemainingOreNearOrigin() {
		Site s = new Site();
		s.c.floor(-20, -8, 12, 8, 63, Blocks.STONE);
		BlockPos second = new BlockPos(6, 64, 3);
		s.c.block(second, Blocks.IRON_ORE);
		boolean[] moved = {false};
		s.c.eachTick(() -> {
			if (!moved[0] && s.c.sent.stream().anyMatch(x -> x.contains("stop_break 6, 64, 0"))) {
				moved[0] = true;
				s.c.standAt(-15.5, 64, 0.5);
			}
		});
		s.task = new MineTask(s.h.kit, List.of(Blocks.IRON_ORE), "iron_ore", 2, 12, false);
		assertTrue(s.h.start(s.task).isOk());

		Event done = s.finish(500);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=2/2 mined=2 "), done.text());
		assertEquals(2, s.c.count(Items.RAW_IRON));
		assertTrue(s.c.dropsOnGround().isEmpty());
	}

	/** R103：浮在水面上的掉落物不算「還在半空下墜」，收尾會直接游過去撿起。 */
	@Test
	void dropFloatingOnWaterSurfaceIsPickedUp() {
		Site s = new Site();
		s.c.block(ORE, Blocks.STONE);
		// 在 (5..7, 63, -1..1) 挖出 1 格深水池，鐵礦放在 (6, 64, 0) 水面上方一格
		s.c.floor(5, -1, 7, 1, 62, Blocks.STONE);
		s.c.floor(5, -1, 7, 1, 63, Blocks.WATER);
		s.c.block(new BlockPos(6, 64, 0), Blocks.IRON_ORE);
		s.start(1);

		Event done = s.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=1/1 mined=1 "), done.text());
		assertEquals(1, s.c.count(Items.RAW_IRON));
		assertTrue(s.c.dropsOnGround().isEmpty(), "水池上的掉落物應被收尾撿乾淨");
	}

	/**
	 * 掉落物停在洞口邊上：中心在洞的上方，盒子壓著旁邊的地板(原版掉落物寬 0.25 格)，是停著不是在掉。
	 * 只看中心正下方那一格會把它當成還在空中而一直等，等到撿取時限用完才放棄，之後多挖一格補數量。
	 */
	@Test
	void aDropRestingOnTheEdgeOfAHoleIsPickedUp() {
		Site s = new Site();
		// 鐵礦東邊三格的地板挖成 3 格深的洞
		for (int y = 61; y <= 63; y++) s.c.block(new BlockPos(9, y, 0), Blocks.AIR);
		s.start(1);
		ItemEntity drop = null;
		for (int i = 0; i < 200 && drop == null; i++) {
			s.h.tick();
			drop = s.c.world.entities.stream().filter(e -> e instanceof ItemEntity).map(e -> (ItemEntity) e).findFirst().orElse(null);
		}
		assertNotNull(drop, "鐵礦應被挖掉並掉出粗鐵");
		// 換成同一顆粗鐵停在洞口邊上(替身的掉落物要經由 dropAt 擺位置)
		s.c.world.entities.remove(drop);
		s.c.dropAt(new ItemStack(Items.RAW_IRON), new net.minecraft.world.phys.Vec3(9.06, 64, 0.5));

		// 撿取時限是 300 tick；直接走過去撿用不到 100
		Event done = s.finish(100);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=1/1 mined=1 "), done.text());
		assertEquals(1, s.c.count(Items.RAW_IRON));
		assertTrue(s.c.dropsOnGround().isEmpty(), "洞口邊上的掉落物應被撿起");
	}

	/** R103：懸空孤立、沒有墊腳方塊可搭上去的目標，回報應明確區分為 no place to stand near 而非 unreachable。 */
	@Test
	void exhaustedDistinguishesNoPlaceToStandFromUnreachable() {
		Site s = new Site();
		s.c.block(ORE, Blocks.STONE);
		// 在空中 (6, 74, 0) 放一塊懸空原木，給鐵斧但不給墊腳方塊(砍樹模式找不到站位也不退回 Goals.beside)
		s.c.block(new BlockPos(6, 74, 0), Blocks.OAK_LOG);
		s.c.give(0, Items.IRON_AXE, 1);
		s.task = new MineTask(s.h.kit, List.of(Blocks.OAK_LOG), "oak_log", 1, 16, false);
		assertTrue(s.h.start(s.task).isOk());

		Event failed = s.finish(200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=PATH_BLOCKED block=oak_log collected=0/1 mined=0 "), failed.text());
		assertTrue(failed.text().contains("no place to stand near"), failed.text());
		assertFalse(failed.text().contains("is unreachable"), failed.text());
	}

	@ParameterizedTest
	@ValueSource(ints = {0, 3, 8})
	void theLastOreAroundIsNotCountedWhenTheServerPutsItBack(int serverDelay) {
		Site s = new Site();
		s.c.serverDelay = serverDelay;
		s.c.refuse(ORE);
		s.start(10);

		Event failed = s.finish(400);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=PATH_BLOCKED block=iron_ore collected=0/10 mined=0 "), failed.text());
		assertTrue(failed.text().contains("| the server put 1 broken iron_ore back"), failed.text());
	}

	@ParameterizedTest
	@ValueSource(ints = {0, 1, 3, 8})
	void finishingDoesNotWaitLongerThanTheServerTakesToAnswer(int serverDelay) {
		Site s = new Site();
		s.c.serverDelay = serverDelay;
		s.start(1);

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		// 挖完(35)、撿起來、等回送：伺服器慢幾個 tick 就晚幾個 tick，不會等到確認期限
		assertTrue(s.h.tick <= 58 + serverDelay, "tick=" + s.h.tick);
		assertEquals(2, s.c.sent.size(), "只挖一次：" + s.c.sent);
	}

	/** 挖到一半被取消：放開左鍵，之後不再出手，礦還在，結案只回報一次。 */
	@Test
	void cancellingMidDigLetsGoAndDoesNothingMore() {
		Site s = new Site();
		s.start(1);
		s.h.ticks(20);

		s.h.runner.cancel("stopped by the user");
		Event ended = s.finish(1);

		assertEquals("task_cancelled", ended.type(), ended.text());
		s.h.ticks(20);
		assertTrue(s.h.drain().stream().noneMatch(e -> e.type().startsWith("task_")));
		assertEquals(List.of("t8 start_break 6, 64, 0", "t20 abort_break 6, 64, 0"), s.c.sent, "放開左鍵後不再出手");
		assertTrue(s.c.clientBlock(ORE).is(Blocks.IRON_ORE));
		assertTrue(s.c.serverBlock(ORE).is(Blocks.IRON_ORE));
		assertEquals(0, s.c.count(Items.RAW_IRON));
	}
	/**
	 * 中了挖礦疲勞 III(海底神殿的遠古守衛者給的)的石鎬挖鐵礦：原版挖掘速度乘 0.3⁴，要幾千下，超過一格的挖掘期限 {@code MAX_DIG_TICKS}(300 tick)。
	 * 期限到了放開左鍵、這一格不再挖，礦還在，結案回報挖太久與換工具的提示。期限沒算進疲勞(R144)。
	 */
	@Test
	void aBlockThatTakesTooLongIsLetGoAtTheDigDeadline() {
		Site s = new Site();
		s.c.player.addEffect(new net.minecraft.world.effect.MobEffectInstance(net.minecraft.world.effect.MobEffects.MINING_FATIGUE, 100_000, 2));
		s.start(1);

		Event failed = s.finish(600);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=TIMEOUT "), failed.text());
		assertTrue(failed.text().contains(" collected=0/1 mined=0 "), failed.text());
		// 回報挖太久與換工具的提示，不說成走不到
		assertTrue(failed.text().contains("| iron_ore at 6,64,0 did not break within the dig deadline"), failed.text());
		assertTrue(failed.text().contains("hint=use a faster tool"), failed.text());
		assertEquals(2, s.c.sent.size(), "挖一次、到期放開，不再挖：" + s.c.sent);
		assertTrue(s.c.sent.get(1).contains("abort_break 6, 64, 0"), s.c.sent.toString());
		// 開挖那一 tick 算第 1 個，第 300 個 tick(站穩時的 MAX_DIG_TICKS)放手
		assertEquals(299, tickOf(s.c.sent.get(1)) - tickOf(s.c.sent.get(0)));
		assertTrue(s.c.serverBlock(ORE).is(Blocks.IRON_ORE));
	}

	private static long tickOf(String sent) {
		return Long.parseLong(sent.substring(1, sent.indexOf(' ')));
	}

	/**
	 * 附近五塊鐵礦都走不到(導航找不到路)，人一直沒離開原地：連續 {@link MineTask#STRANDED_TARGETS} 個目標走不到就以受困結案，
	 * 不再一個一個試、也不回報成「最近那塊走不到」。
	 */
	@Test
	void fiveTargetsInARowWithNoPathEndAsTrapped() {
		Site s = new Site();
		for (int z = 1; z < MineTask.STRANDED_TARGETS; z++) s.c.block(new BlockPos(6, 64, 2 * z), Blocks.IRON_ORE);
		s.c.ticksPerBlock = -1;
		s.c.noPath = true;
		s.start(MineTask.STRANDED_TARGETS);

		Event failed = s.finish(600);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=PATH_BLOCKED block=iron_ore collected=0/5 mined=0 "), failed.text());
		assertTrue(failed.text().contains("trapped with no path to iron_ore"), failed.text());
		assertEquals(MineTask.STRANDED_TARGETS, s.h.nav.started, "每個目標試走一次");
		assertTrue(s.c.sent.isEmpty());
	}

	/**
	 * 附近五塊鐵礦都算不出路，但每一次都是搜尋預算用完(要挖太多或太遠)，不是證明沒有路：不算受困、不叫 AI 先去出口，
	 * 試完五塊後回報要挖太多或太遠、最近的是哪一塊(對照上一個案例)。
	 */
	@Test
	void fiveTargetsWhoseSearchRanOutOfBudgetAreNotReportedAsTrapped() {
		Site s = new Site();
		for (int z = 1; z < MineTask.STRANDED_TARGETS; z++) s.c.block(new BlockPos(6, 64, 2 * z), Blocks.IRON_ORE);
		s.c.ticksPerBlock = -1;
		s.c.noPath = true;
		s.c.noPathBecause = NavOutcome.Reason.BUDGET_EXHAUSTED;
		s.start(MineTask.STRANDED_TARGETS);

		Event failed = s.finish(600);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=PATH_BLOCKED block=iron_ore collected=0/5 mined=0 "), failed.text());
		assertFalse(failed.text().contains("trapped"), failed.text());
		assertFalse(failed.text().contains("open exit"), failed.text());
		assertTrue(failed.text().contains("iron_ore needs too much digging or is too far for the path search; nearest=6,64,0"), failed.text());
		assertEquals(MineTask.STRANDED_TARGETS, s.h.nav.started, "每個目標試走一次");
		assertTrue(s.c.sent.isEmpty());
	}

	/** 只有四塊走不到時沒到受困的次數：試完四塊，回報最近那塊走不到(對照上一個案例)。 */
	@Test
	void fewerUnreachableTargetsThanTheTrappedCountReportTheNearestOne() {
		Site s = new Site();
		for (int z = 1; z < MineTask.STRANDED_TARGETS - 1; z++) s.c.block(new BlockPos(6, 64, 2 * z), Blocks.IRON_ORE);
		s.c.ticksPerBlock = -1;
		s.c.noPath = true;
		s.start(MineTask.STRANDED_TARGETS);

		Event failed = s.finish(600);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("iron_ore is unreachable"), failed.text());
		assertFalse(failed.text().contains("trapped"), failed.text());
		assertEquals(MineTask.STRANDED_TARGETS - 1, s.h.nav.started);
	}

	/** 走向最近那塊鐵礦的途中它被別人挖走：這一輪就到這裡，回頭去挖另一邊那塊，不再往原本的方向走。 */
	@Test
	void anOreSomeoneElseDigsMidWalkIsDroppedForTheNextOne() {
		Site s = new Site();
		BlockPos near = new BlockPos(11, 64, 0);
		BlockPos other = new BlockPos(-7, 64, 0);
		s.c.standAt(3.5, 64, 0.5);
		s.c.block(ORE, Blocks.STONE);
		s.c.block(near, Blocks.IRON_ORE);
		s.c.block(other, Blocks.IRON_ORE);
		double[] farthest = {0};
		s.c.eachTick(() -> farthest[0] = Math.max(farthest[0], s.c.player.getX()));
		s.start(1);
		for (int i = 0; i < 40 && s.c.player.getX() < 4.5; i++) s.h.tick();
		assertTrue(s.c.sent.isEmpty() && s.c.player.getX() >= 4.5, "先往近的那塊走：x=" + s.c.player.getX() + " " + s.c.sent);
		s.c.serverSets(near, Blocks.AIR.defaultBlockState());

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=1/1 mined=1 "), done.text());
		assertTrue(s.c.clientBlock(other).isAir(), "挖的是另一塊");
		assertTrue(s.c.sent.stream().noneMatch(x -> x.contains("11, 64, 0")), s.c.sent.toString());
		assertTrue(farthest[0] < 5.5, "被挖走後就不再往那邊走：最遠到 x=" + farthest[0]);
	}

	/** {@code tool_match} 指定的鎬子挖完第一塊就壞了：第二塊不改用背包裡的石鎬，以缺工具結案，挖到的那一塊照算。 */
	@Test
	void theMatchingToolBreakingAfterTheFirstOreEndsAsMissingTool() {
		Site s = new Site();
		BlockPos second = new BlockPos(6, 64, 3);
		s.c.block(second, Blocks.IRON_ORE);
		ItemStack lucky = new ItemStack(Items.IRON_PICKAXE);
		lucky.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("Lucky"));
		s.c.give(0, lucky);
		s.c.give(1, Items.STONE_PICKAXE, 1);
		boolean[] broke = {false};
		s.c.eachTick(() -> {
			if (!broke[0] && s.c.sent.stream().anyMatch(x -> x.contains("stop_break"))) {
				broke[0] = true;
				s.c.give(0, Items.AIR, 0);
			}
		});
		s.task = new MineTask(s.h.kit, List.of(Blocks.IRON_ORE), "iron_ore", 2, 16, false, ItemMatcher.parse("name=lucky"));
		assertTrue(s.h.start(s.task).isOk());

		Event failed = s.finish(200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=MISSING_TOOL block=iron_ore collected=1/2 mined=1 "), failed.text());
		assertTrue(failed.text().contains("matching name=lucky"), failed.text());
		assertEquals(2, s.c.sent.size(), "第二塊不挖：" + s.c.sent);
		assertTrue(s.c.serverBlock(second).is(Blocks.IRON_ORE));
	}

	/** 背包滿了且無法疊進目標物：開挖前即回報 INVENTORY_FULL，不走過去也不白挖。 */
	@Test
	void aFullInventoryDoesNotWalkToTheDrop() {
		Site s = new Site();
		for (int slot = 1; slot < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; slot++) s.c.give(slot, Items.COBBLESTONE, 64);
		s.start(1);

		Event failed = s.finish(200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=INVENTORY_FULL block=iron_ore collected=0/1 mined=0 "), failed.text());
		assertEquals(0, s.h.nav.started, "背包已滿不走去挖或撿");
		assertTrue(s.c.sent.isEmpty(), "背包已滿不開挖：" + s.c.sent);
		assertEquals(0, s.c.count(Items.RAW_IRON));
		assertEquals(0, s.c.dropsOnGround().size());
	}

	/** 背包無空格但已有未滿的粗鐵堆疊：仍可繼續採集並疊進該格。 */
	@Test
	void partialTargetStackCanBePickedUpWhenNoFreeSlots() {
		Site s = new Site();
		for (int slot = 1; slot < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; slot++) s.c.give(slot, Items.COBBLESTONE, 64);
		s.c.give(1, Items.RAW_IRON, 1);
		s.start(1);

		Event done = s.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=1/1 mined=1 "), done.text());
		assertEquals(2, s.c.count(Items.RAW_IRON));
		assertTrue(s.c.dropsOnGround().isEmpty());
	}

	/** 多重掉落(例如銅礦或時運)：挖 1 格就掉 4 個目標物時，達到 count=4 立刻收手撿齊，不多挖旁邊的礦。 */
	@Test
	void multiDropStopsWithoutOvermining() {
		Site s = new Site();
		s.c.block(ORE, Blocks.COPPER_ORE);
		s.c.block(new BlockPos(6, 64, 2), Blocks.COPPER_ORE);
		s.c.block(new BlockPos(6, 64, -2), Blocks.COPPER_ORE);
		s.c.drops(Blocks.COPPER_ORE, Items.RAW_COPPER, 4);
		s.task = new MineTask(s.h.kit, List.of(Blocks.COPPER_ORE), "copper_ore", 4, 16, false);
		assertTrue(s.h.start(s.task).isOk());

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=copper_ore collected=4/4 mined=1 "), done.text());
		assertEquals(4, s.c.count(Items.RAW_COPPER));
		assertTrue(s.c.serverBlock(new BlockPos(6, 64, 2)).is(Blocks.COPPER_ORE), "不應多挖第二格");
		assertTrue(s.c.serverBlock(new BlockPos(6, 64, -2)).is(Blocks.COPPER_ORE), "不應多挖第三格");
	}

	/** 絲綢之觸掉落方塊本身(iron_ore)：也計入實收目標數量並正常完成。 */
	@Test
	void silkTouchBlockDropCountsAsCollected() {
		Site s = new Site();
		s.c.drops(Blocks.IRON_ORE, Items.IRON_ORE, 1);
		s.start(1);

		Event done = s.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=1/1 mined=1 "), done.text());
		assertEquals(1, s.c.count(Items.IRON_ORE));
	}

	/** 採集途中部分掉落物遺失(例如被沖走)：即使 mined 已達 count，只要仍有進展且附近還有礦，應繼續挖直到實收達標。 */
	@Test
	void partialLostDropContinuesPastMinedCount() {
		Site s = new Site();
		BlockPos second = new BlockPos(6, 64, 2);
		BlockPos third = new BlockPos(6, 64, 4);
		s.c.block(second, Blocks.IRON_ORE);
		s.c.block(third, Blocks.IRON_ORE);
		boolean[] removedFirst = {false};
		s.c.eachTick(() -> {
			if (!removedFirst[0] && s.c.sent.stream().anyMatch(x -> x.contains("stop_break 6, 64, 0"))) {
				for (ItemEntity drop : s.c.level.getEntitiesOfClass(ItemEntity.class, new net.minecraft.world.phys.AABB(-8, 60, -8, 12, 70, 8))) {
					if (drop.getItem().is(Items.RAW_IRON) && Math.abs(drop.getZ() - 0.5) < 0.8) {
						s.c.move(drop, 50.5, 64, 50.5);
						removedFirst[0] = true;
					}
				}
			}
		});
		s.start(2);

		Event done = s.finish(600);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=2/2 mined=3 "), done.text());
		assertEquals(2, s.c.count(Items.RAW_IRON));
	}

	/** 採集中途背包被塞滿且目標堆疊已滿：應以 INVENTORY_FULL 停下，不繼續挖剩下的礦。 */
	@Test
	void midMineFullInventoryStopsWithInventoryFull() {
		Site s = new Site();
		BlockPos second = new BlockPos(6, 64, 2);
		BlockPos third = new BlockPos(6, 64, 4);
		s.c.block(second, Blocks.IRON_ORE);
		s.c.block(third, Blocks.IRON_ORE);
		for (int slot = 1; slot < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; slot++) s.c.give(slot, Items.COBBLESTONE, 64);
		s.c.give(1, Items.RAW_IRON, 63);
		s.start(3);

		Event failed = s.finish(400);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=INVENTORY_FULL block=iron_ore collected=1/3 mined=1 "), failed.text());
		assertEquals(64, s.c.count(Items.RAW_IRON));
		assertTrue(s.c.serverBlock(second).is(Blocks.IRON_ORE), "背包滿了應停手不挖第二格");
		assertTrue(s.c.serverBlock(third).is(Blocks.IRON_ORE), "背包滿了應停手不挖第三格");
	}

	/** R166：地面下緊接著實心地板時，站在上面的唯一目標格仍須視為腳下支撐而跳過不挖，並明確回報原因。 */
	@Test
	void underfootTargetOverSolidFloorIsSkippedForSafety() {
		Site s = new Site();
		s.c.block(ORE, Blocks.STONE);
		s.c.floor(-2, -2, 2, 2, 62, Blocks.STONE);
		s.c.floor(-2, -2, 2, 2, 63, Blocks.STONE);
		BlockPos under = new BlockPos(0, 63, 0);
		s.c.block(under, Blocks.IRON_ORE);
		s.c.standAt(0.5, 64.0, 0.5);
		s.start(1);

		Event failed = s.finish(200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=PATH_BLOCKED block=iron_ore collected=0/1 mined=0 "), failed.text());
		assertTrue(failed.text().contains("skipped for safety (underfoot near 0,63,0)"), failed.text());
		assertTrue(s.c.serverBlock(under).is(Blocks.IRON_ORE), "腳下支撐目標格不應被挖掉");
		assertEquals(64.0, s.c.player.getY(), 0.01, "玩家不應往下掉");
	}

	/**
	 * 掉落物一直撿不到(玩家走近就被移到另一邊，像被水流或別的玩家撥走)：地面撿東西最多 {@code PICKUP_TICKS}(300 tick)，
	 * 時間到就停下並回報 {@code PATH_BLOCKED} 與 {@code drops_left=1}。
	 */
	@Test
	void aDropThatKeepsGettingAwayIsLeftAfterThePickupDeadline() {
		Site s = new Site();
		long[] brokenAt = {-1};
		s.c.eachTick(() -> {
			if (brokenAt[0] < 0 && s.c.sent.stream().anyMatch(x -> x.contains("stop_break"))) brokenAt[0] = s.h.tick;
			for (ItemEntity drop : s.c.level.getEntitiesOfClass(ItemEntity.class, new net.minecraft.world.phys.AABB(-8, 60, -8, 12, 70, 8))) {
				if (Math.abs(drop.getX() - s.c.player.getX()) < 2.5) s.c.move(drop, s.c.player.getX() < 6.5 ? 9.5 : 3.5, 64, 0.5);
			}
		});
		s.start(1);

		Event failed = s.finish(800);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=PATH_BLOCKED block=iron_ore collected=0/1 mined=1 "), failed.text());
		assertTrue(failed.text().contains("drops_left=1"), failed.text());
		assertTrue(failed.text().contains(":pickup_timeout"), failed.text());
		assertEquals(0, s.c.count(Items.RAW_IRON));
		assertEquals(1, s.c.dropsOnGround().size());
		long spent = s.h.tick - brokenAt[0];
		assertTrue(spent >= 300 && spent <= 300 + 20, "挖掉後在地面撿了 " + spent + " tick");
	}

	/**
	 * 挖掉後掉落物滾到另一邊，導航去撿時搜尋預算用完：這一個留著不撿，回報除了 {@code drops_left} 的數量，
	 * 另外列出它在哪裡、為什麼沒撿到({@code drops_missed})。
	 */
	@Test
	void aDropTheSearchCannotReachIsListedWithItsPositionAndReason() {
		Site s = new Site();
		boolean[] moved = {false};
		s.c.eachTick(() -> {
			if (moved[0] || s.c.sent.stream().noneMatch(x -> x.contains("stop_break"))) return;
			for (ItemEntity drop : s.c.level.getEntitiesOfClass(ItemEntity.class, new net.minecraft.world.phys.AABB(-8, 60, -8, 12, 70, 8))) {
				s.c.move(drop, 10.5, 64, 0.5);
				moved[0] = true;
				s.c.noPath = true;
				s.c.noPathBecause = NavOutcome.Reason.BUDGET_EXHAUSTED;
			}
		});
		s.start(1);

		Event failed = s.finish(800);

		assertTrue(moved[0], "掉落物出現後才把它移走");
		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=PATH_BLOCKED block=iron_ore collected=0/1 mined=1 "), failed.text());
		assertTrue(failed.text().contains("drops_left=1"), failed.text());
		assertTrue(failed.text().contains("drops_missed=raw_iron@10,64,0:budget_exhausted"), failed.text());
		assertEquals(1, s.c.dropsOnGround().size());
	}

	/**
	 * R188：8 格鐵礦疊成 2×2×2 的一群，遠一點另有 2 格。最先挖的 2 格，掉落物彈進礦群旁一格深的坑；
	 * 第一次走去坑裡撿時搜尋額度用完(之後再挖一格就找得到路)。任務先把礦群挖完，
	 * 再回去撿坑裡那 2 個湊滿 8 個，不挖外圍那 2 格；動作紀錄有挑目標與每次撿取的結果。
	 */
	@Test
	void dropsLeftEarlierAreFetchedBeforeMiningPastTheCluster(@org.junit.jupiter.api.io.TempDir java.nio.file.Path logs) throws java.io.IOException {
		Site s = new Site();
		List<BlockPos> cluster = new java.util.ArrayList<>();
		for (int x = 6; x <= 7; x++) {
			for (int y = 64; y <= 65; y++) {
				for (int z = 0; z <= 1; z++) cluster.add(new BlockPos(x, y, z));
			}
		}
		cluster.forEach(p -> s.c.block(p, Blocks.IRON_ORE));
		List<BlockPos> outer = List.of(new BlockPos(-7, 64, -7), new BlockPos(-7, 64, -6));
		outer.forEach(p -> s.c.block(p, Blocks.IRON_ORE));
		BlockPos pit = new BlockPos(9, 63, 3);
		s.c.block(pit, Blocks.AIR);
		s.c.block(pit.below(), Blocks.STONE);
		java.util.Set<Integer> seen = new java.util.HashSet<>();
		int[] intoPit = {0};
		// 擋住坑的那一刻已經送出幾次 stop_break；-1 是還沒擋過
		int[] blockedAtBreaks = {-1};
		s.c.eachTick(() -> {
			for (ItemEntity drop : s.c.level.getEntitiesOfClass(ItemEntity.class, new net.minecraft.world.phys.AABB(-8, 60, -8, 12, 70, 8))) {
				if (seen.add(drop.getId()) && intoPit[0] < 2) {
					s.c.move(drop, pit.getX() + 0.5, pit.getY(), pit.getZ() + 0.5);
					intoPit[0]++;
				}
			}
			long breaks = s.c.sent.stream().filter(x -> x.contains("stop_break")).count();
			boolean toPit = s.h.nav.busy && s.h.nav.goal != null && s.h.nav.goal.reached(pit.getX(), pit.getY(), pit.getZ());
			if (toPit && blockedAtBreaks[0] < 0) blockedAtBreaks[0] = (int) breaks;
			s.c.noPath = toPit && blockedAtBreaks[0] == breaks;
			s.c.noPathBecause = NavOutcome.Reason.BUDGET_EXHAUSTED;
		});
		s.h.kit.log.open(logs);
		s.start(8);

		Event done = s.finish(4000);

		assertTrue(blockedAtBreaks[0] >= 0, "第一次走去坑裡撿時被擋過");
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=8/8 mined=8 "), done.text());
		for (BlockPos p : outer) assertTrue(s.c.serverBlock(p).is(Blocks.IRON_ORE), "不挖外圍的 " + p.toShortString());
		assertEquals(8, s.c.count(Items.RAW_IRON));
		List<String> log = java.nio.file.Files.readAllLines(s.h.kit.log.file()).stream()
			.map(line -> com.google.gson.JsonParser.parseString(line).getAsJsonObject())
			.filter(o -> o.get("action").getAsString().startsWith("mine_"))
			.map(o -> o.get("action").getAsString() + " " + o.get("result").getAsString()).toList();
		// 第一次撿完：4 個到手、坑裡 2 個沒撿到，還不夠，接著挖礦群剩下的
		assertTrue(log.stream().anyMatch(l -> l.startsWith("mine_target ") && l.endsWith(" collected=4 mined=6 drops_nearby=0 drops_awaited=0 drops_left=2")),
			String.join("\n", log));
		assertEquals(2, log.stream().filter(l -> l.equals("mine_pickup drop=raw_iron count=1 at=9.50,63.00,3.50 result=budget_exhausted")).count(),
			String.join("\n", log));
		assertTrue(log.contains("mine_pickup drop=raw_iron count=1 at=9.50,63.00,3.50 result=picked_up"), String.join("\n", log));
	}

	private static ItemStack enchanted(Site s, net.minecraft.world.item.Item item,
									   net.minecraft.resources.ResourceKey<net.minecraft.world.item.enchantment.Enchantment> key,
									   int level) {
		ItemStack stack = new ItemStack(item);
		var reg = s.c.level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT);
		stack.enchant(reg.getOrThrow(key), level);
		return stack;
	}

	/** 背包無空格且只有鐵礦石方塊未滿，但使用普通鐵鎬(實際掉粗鐵)：預檢即以 INVENTORY_FULL 拒絕，不誤判為可容納。 */
	@Test
	void fullInventoryWithMismatchedBlockStackFailsInventoryFull() {
		Site s = new Site();
		for (int slot = 1; slot < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; slot++) s.c.give(slot, Items.COBBLESTONE, 64);
		s.c.give(0, Items.IRON_PICKAXE, 1);
		s.c.give(1, Items.IRON_ORE, 10);
		s.start(1);

		Event failed = s.finish(100);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=INVENTORY_FULL block=iron_ore collected=0/1 mined=0 "), failed.text());
		assertEquals(0, s.h.nav.started, "不符預期掉落物時不應開始移動");
		assertTrue(s.c.sent.isEmpty(), "不應開挖：" + s.c.sent);
	}

	/** 背包無空格但已有未滿鐵礦石方塊，且指定絲綢之觸鐵鎬(實際掉鐵礦石方塊)：應可正常開採並疊進該格。 */
	@Test
	void fullInventoryWithSilkTouchMatchesOreBlockStack() {
		Site s = new Site();
		for (int slot = 1; slot < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; slot++) s.c.give(slot, Items.COBBLESTONE, 64);
		s.c.give(0, enchanted(s, Items.IRON_PICKAXE, net.minecraft.world.item.enchantment.Enchantments.SILK_TOUCH, 1));
		s.c.give(1, Items.IRON_ORE, 10);
		s.c.drops(Blocks.IRON_ORE, Items.IRON_ORE, 1);
		s.task = new MineTask(s.h.kit, List.of(Blocks.IRON_ORE), "iron_ore", 1, 16, false, ItemMatcher.parse("silk_touch"));
		assertTrue(s.h.start(s.task).isOk());

		Event done = s.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=iron_ore collected=1/1 mined=1 "), done.text());
		assertEquals(11, s.c.count(Items.IRON_ORE));
	}

	/** 背包無空格但只有未滿粗鐵堆疊，且指定絲綢之觸鐵鎬(實際掉鐵礦石方塊)：應回報 INVENTORY_FULL。 */
	@Test
	void fullInventoryWithSilkTouchRejectsRawOreStack() {
		Site s = new Site();
		for (int slot = 1; slot < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; slot++) s.c.give(slot, Items.COBBLESTONE, 64);
		s.c.give(0, enchanted(s, Items.IRON_PICKAXE, net.minecraft.world.item.enchantment.Enchantments.SILK_TOUCH, 1));
		s.c.give(1, Items.RAW_IRON, 10);
		s.c.drops(Blocks.IRON_ORE, Items.IRON_ORE, 1);
		s.task = new MineTask(s.h.kit, List.of(Blocks.IRON_ORE), "iron_ore", 1, 16, false, ItemMatcher.parse("silk_touch"));
		assertTrue(s.h.start(s.task).isOk());

		Event failed = s.finish(100);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=INVENTORY_FULL block=iron_ore collected=0/1 mined=0 "), failed.text());
		assertTrue(s.c.sent.isEmpty(), "不應開挖：" + s.c.sent);
	}

	/** 時運 III 採青金石礦(單格掉 6 個)：正確計數、回報 inv_change 且不超挖其餘兩格。 */
	@Test
	void fortuneLapisMultiDropCountsAndReportsAccurately() {
		Site s = new Site();
		BlockPos second = new BlockPos(6, 64, 2);
		BlockPos third = new BlockPos(6, 64, -2);
		s.c.block(ORE, Blocks.LAPIS_ORE);
		s.c.block(second, Blocks.LAPIS_ORE);
		s.c.block(third, Blocks.LAPIS_ORE);
		s.c.drops(Blocks.LAPIS_ORE, Items.LAPIS_LAZULI, 6);
		s.c.give(0, enchanted(s, Items.DIAMOND_PICKAXE, net.minecraft.world.item.enchantment.Enchantments.FORTUNE, 3));
		s.task = new MineTask(s.h.kit, List.of(Blocks.LAPIS_ORE), "lapis_ore", 6, 16, false, ItemMatcher.parse("fortune"));
		assertTrue(s.h.start(s.task).isOk());

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=lapis_ore collected=6/6 mined=1 extra_dug=0 "), done.text());
		assertTrue(done.text().contains("inv_change=lapis_lazuli:+6"), done.text());
		assertEquals(6, s.c.count(Items.LAPIS_LAZULI));
		assertTrue(s.c.serverBlock(second).is(Blocks.LAPIS_ORE));
		assertTrue(s.c.serverBlock(third).is(Blocks.LAPIS_ORE));
	}

	/** 普通鐵鎬採石頭(掉圓石)：背包無空格且只有未滿原石(stone)堆疊時回報 INVENTORY_FULL；有未滿圓石堆疊時成功。 */
	@Test
	void stoneDropMatchesCobblestoneNotStoneWithPlainPickaxe() {
		Site sFail = new Site();
		sFail.c.floor(-8, -8, 12, 8, 63, Blocks.DIRT);
		sFail.c.block(ORE, Blocks.STONE);
		sFail.c.drops(Blocks.STONE, Items.COBBLESTONE, 1);
		for (int slot = 1; slot < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; slot++) sFail.c.give(slot, Items.DIRT, 64);
		sFail.c.give(0, Items.IRON_PICKAXE, 1);
		sFail.c.give(1, Items.STONE, 10);
		sFail.task = new MineTask(sFail.h.kit, List.of(Blocks.STONE), "stone", 1, 16, false);
		assertTrue(sFail.h.start(sFail.task).isOk());
		Event failed = sFail.finish(100);
		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=mine code=INVENTORY_FULL block=stone collected=0/1 mined=0 "), failed.text());
		FakeClient.release();

		Site sOk = new Site();
		sOk.c.floor(-8, -8, 12, 8, 63, Blocks.DIRT);
		sOk.c.block(ORE, Blocks.STONE);
		sOk.c.drops(Blocks.STONE, Items.COBBLESTONE, 1);
		for (int slot = 1; slot < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; slot++) sOk.c.give(slot, Items.DIRT, 64);
		sOk.c.give(0, Items.IRON_PICKAXE, 1);
		sOk.c.give(1, Items.COBBLESTONE, 10);
		sOk.task = new MineTask(sOk.h.kit, List.of(Blocks.STONE), "stone", 1, 16, false);
		assertTrue(sOk.h.start(sOk.task).isOk());
		Event done = sOk.finish(200);
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=stone collected=1/1 mined=1 "), done.text());
		assertEquals(11, sOk.c.count(Items.COBBLESTONE));
	}

	/** 驗證 expectedDropItems 在非絲綢之觸與絲綢之觸下的常見礦物與方塊映射。 */
	@Test
	void expectedDropItemsMatchesVanillaAndSilkTouchMapping() {
		assertEquals(java.util.Set.of(Items.RAW_IRON), MineTask.expectedDropItems(List.of(Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE), false));
		assertEquals(java.util.Set.of(Items.IRON_ORE, Items.DEEPSLATE_IRON_ORE),
			MineTask.expectedDropItems(List.of(Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE), true));
		assertEquals(java.util.Set.of(Items.RAW_COPPER), MineTask.expectedDropItems(List.of(Blocks.COPPER_ORE), false));
		assertEquals(java.util.Set.of(Items.RAW_GOLD), MineTask.expectedDropItems(List.of(Blocks.GOLD_ORE), false));
		assertEquals(java.util.Set.of(Items.DIAMOND), MineTask.expectedDropItems(List.of(Blocks.DIAMOND_ORE), false));
		assertEquals(java.util.Set.of(Items.LAPIS_LAZULI), MineTask.expectedDropItems(List.of(Blocks.LAPIS_ORE), false));
		assertEquals(java.util.Set.of(Items.REDSTONE), MineTask.expectedDropItems(List.of(Blocks.REDSTONE_ORE), false));
		assertEquals(java.util.Set.of(Items.COAL), MineTask.expectedDropItems(List.of(Blocks.COAL_ORE), false));
		assertEquals(java.util.Set.of(Items.COBBLESTONE), MineTask.expectedDropItems(List.of(Blocks.STONE), false));
		assertEquals(java.util.Set.of(Items.COBBLED_DEEPSLATE), MineTask.expectedDropItems(List.of(Blocks.DEEPSLATE), false));
		assertEquals(java.util.Set.of(Items.FLINT, Items.GRAVEL), MineTask.expectedDropItems(List.of(Blocks.GRAVEL), false));
		assertEquals(java.util.Set.of(Items.GOLD_NUGGET, Items.GILDED_BLACKSTONE),
			MineTask.expectedDropItems(List.of(Blocks.GILDED_BLACKSTONE), false));
		assertEquals(java.util.Set.of(Items.OAK_LOG), MineTask.expectedDropItems(List.of(Blocks.OAK_LOG), false));
		assertEquals(java.util.Set.of(Items.OAK_LOG), MineTask.expectedDropItems(List.of(Blocks.OAK_LOG), true));
	}

	/**
	 * 草方塊不用絲綢之觸只掉泥土(26.3 {@code loot_table/blocks/grass_block.json})：挖到的泥土算收到。
	 * 2026-12-19 那次把泥土當成沒收到，挖了 6 格就以掉落物撿不到(PATH_BLOCKED)結案。
	 */
	@Test
	void grassBlockCountsTheDirtItDrops() {
		Site s = new Site();
		for (int z = -4; z <= 4; z++) s.c.block(new BlockPos(6, 64, z), Blocks.GRASS_BLOCK);
		s.c.drops(Blocks.GRASS_BLOCK, Items.DIRT, 1);
		s.c.give(0, Items.IRON_SHOVEL, 1);
		s.task = new MineTask(s.h.kit, List.of(Blocks.GRASS_BLOCK), "grass_block", 8, 16, false);
		assertTrue(s.h.start(s.task).isOk());

		Event done = s.finish(2000);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=mine block=grass_block collected=8/8 mined=8 "), done.text());
		assertEquals(8, s.c.count(Items.DIRT));
	}

	/** 掉落照原版方塊掉落表：會掉別的東西、只有剪刀或絲綢之觸才掉自己、看運氣才掉的都列進來。 */
	@Test
	void expectedDropItemsFollowTheVanillaLootTables() {
		assertEquals(java.util.Set.of(Items.DIRT), MineTask.expectedDropItems(List.of(Blocks.GRASS_BLOCK), false));
		assertEquals(java.util.Set.of(Items.GRASS_BLOCK), MineTask.expectedDropItems(List.of(Blocks.GRASS_BLOCK), true));
		// 剪刀掉草本身，其他工具 1/8 掉小麥種子
		assertEquals(java.util.Set.of(Items.SHORT_GRASS, Items.WHEAT_SEEDS), MineTask.expectedDropItems(List.of(Blocks.SHORT_GRASS), false));
		assertEquals(java.util.Set.of(Items.DIRT), MineTask.expectedDropItems(List.of(Blocks.MYCELIUM, Blocks.PODZOL, Blocks.DIRT_PATH), false));
		assertEquals(java.util.Set.of(Items.NETHERRACK), MineTask.expectedDropItems(List.of(Blocks.CRIMSON_NYLIUM), false));
		assertEquals(java.util.Set.of(), MineTask.expectedDropItems(List.of(Blocks.GLASS), false));
		assertEquals(java.util.Set.of(Items.GLASS), MineTask.expectedDropItems(List.of(Blocks.GLASS), true));
		assertEquals(java.util.Set.of(Items.STRING, Items.COBWEB), MineTask.expectedDropItems(List.of(Blocks.COBWEB), false));
	}
}
