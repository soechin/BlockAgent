package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link DepositTask} 不進遊戲從開工跑到結案：石地上兩個箱子，一個已經放了鵝卵石，一個是空的，玩家背包裡有鵝卵石與小麥。
 * 世界、玩家、箱子畫面與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 * <p>
 * 這裡驗先看過每個箱子再分配、打不開的箱子按三次就略過、伺服器慢只延後、點擊被彈回不算存進、箱子滿了存不進或只放得下一部分，
 * 以及輪到時箱子已經不見或走不到就跳過、畫面中途被伺服器關掉就結案、只有一箱被彈回時只扣那一箱並再排一輪、雙箱只算一個與另一半被壓住、
 * 被接管後回來接著處理同一箱或接著存完。雙箱的畫面替身只開近的那一半(27 格，原版是 54 格)，雙箱的案例只驗開哪一格、算幾個箱子。案例一律把別人的箱子也算進來、
 * 不經工具層；彈回是伺服器不套用點擊、整包重送畫面的內容，{@code walksOverABankToTheChestsAStepAtATime} 只驗翻過土堤走到箱子(怎麼走是替身的)。只用自己的箱子、同類併箱、keep、改名物品不併入、走訪中所有權改變由遊戲情境 {@code deposit_sorts_into_own_chests}、
 * {@code deposit_uses_empty_chest_for_incompatible_stack}、{@code deposit_skips_chest_joined_during_scan} 守。
 */
class DepositTaskFlowTest {
	private static final BlockPos STONES = new BlockPos(4, 64, 0);
	private static final BlockPos EMPTY = new BlockPos(4, 64, 3);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static final class Store {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		final SimpleContainer stones;
		final SimpleContainer empty;
		DepositTask task;

		Store() {
			c.floor(-6, -6, 10, 8, 63, Blocks.STONE);
			stones = c.chest(STONES);
			empty = c.chest(EMPTY);
			stones.setItem(0, new ItemStack(Items.COBBLESTONE, 10));
			c.give(9, Items.COBBLESTONE, 40);
			c.give(10, Items.WHEAT, 12);
			c.ticksPerBlock = 5;
		}

		void start() {
			DepositTask.Found found = DepositTask.find(h.kit, c.mc, DepositTask.DEFAULT_RADIUS, true);
			task = new DepositTask(h.kit, found, List.of(), List.of(), true);
			assertTrue(h.start(task).isOk());
		}

		Event finish(int limit) {
			for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), "任務應在 " + limit + " tick 內結案：" + task.progress() + " sent=" + c.sent);
			List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
			assertEquals(1, ended.size(), "結案只回報一次");
			return ended.get(0);
		}

		static int count(SimpleContainer chest, Item item) {
			return chest.countItem(item);
		}
	}

	@Test
	void looksIntoEveryChestThenPutsEachItemWhereItBelongs() {
		Store s = new Store();
		s.start();

		Event done = s.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=deposit stored=cobblestone:40,wheat:12 left=none kept=none chests=2 "
			+ "per_chest=\"4,64,0 other cobblestone:40 free=26; 4,64,3 other wheat:12 free=26\" "), done.text());
		// 先各開一次看內容，再各開一次放東西，放完等伺服器沒有改回去才關；鵝卵石併進已經有鵝卵石的那一箱
		assertEquals(List.of("t1 use air on 4, 64, 0 west", "t7 close", "t8 use air on 4, 64, 3 west", "t14 close",
			"t15 use air on 4, 64, 0 west", "t21 click slot 27 button 0 PICKUP", "t21 click slot 0 button 0 PICKUP", "t32 close",
			"t33 use air on 4, 64, 3 west", "t39 click slot 28 button 0 PICKUP", "t39 click slot 0 button 0 PICKUP", "t50 close"), s.c.sent);
		assertEquals(50, Store.count(s.stones, Items.COBBLESTONE));
		assertEquals(12, Store.count(s.empty, Items.WHEAT));
		assertEquals(0, s.c.count(Items.COBBLESTONE) + s.c.count(Items.WHEAT));
	}

	@Test
	void walksOverABankToTheChestsAStepAtATime() {
		Store s = new Store();
		// 玩家在西邊，中間隔著一道土堤：先上一格(x=-3)、再上一格(x=-2)，再往下跳兩格回到地面
		s.c.floor(-14, -6, -1, 8, 63, Blocks.STONE);
		for (int z = -6; z <= 8; z++) {
			s.c.block(new BlockPos(-3, 64, z), Blocks.DIRT);
			s.c.block(new BlockPos(-2, 64, z), Blocks.DIRT);
			s.c.block(new BlockPos(-2, 65, z), Blocks.DIRT);
		}
		s.c.standAt(-6.5, 64, 0.5);
		s.start();
		double top = 0;
		for (int i = 0; i < 60; i++) {
			s.h.tick();
			top = Math.max(top, s.c.player.getY());
		}

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertEquals(50, Store.count(s.stones, Items.COBBLESTONE));
		// 翻過了堤頂(腳底 66)；每 tick 走多遠、怎麼上下是替身的走法，不驗
		assertTrue(top >= 66, "top=" + top);
	}

	@Test
	void aChestThatWillNotOpenIsSkippedAfterThreePresses() {
		Store s = new Store();
		s.c.refuse(STONES);
		s.start();

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" chests=1 per_chest=\"4,64,3 other cobblestone:40,wheat:12 free=25\" skipped=\"4,64,0 cannot_open\" "), done.text());
		assertEquals(List.of("t1 use air on 4, 64, 0 west", "t21 use air on 4, 64, 0 west", "t41 use air on 4, 64, 0 west"), s.c.sent.subList(0, 3));
		assertEquals(10, Store.count(s.stones, Items.COBBLESTONE));
		assertEquals(40, Store.count(s.empty, Items.COBBLESTONE));
	}

	@Test
	void aSlowServerOnlyDelaysTheVisits() {
		Store s = new Store();
		s.c.serverDelay = 8;
		s.start();

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertEquals(50, Store.count(s.stones, Items.COBBLESTONE));
		assertEquals(12, Store.count(s.empty, Items.WHEAT));
	}

	/** 彈回的點擊在路上走多久：同一個 tick 到最多到放完等的時間({@link DepositTask#STORE_SETTLE_TICKS})。 */
	static java.util.stream.IntStream bounceDelays() {
		return java.util.stream.IntStream.of(0, 1, 3, DepositTask.STORE_SETTLE_TICKS);
	}

	@ParameterizedTest
	@MethodSource("bounceDelays")
	void clicksTheServerBouncesAreNotCountedAsStored(int serverDelay) {
		Store s = new Store();
		s.c.bounceClicks = true;
		s.c.serverDelay = serverDelay;
		s.start();

		Event failed = s.finish(400);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=deposit code=NO_STATION stored=none "), failed.text());
		assertTrue(failed.text().contains("| stored nothing: the server put the items back; left=cobblestone:40,wheat:12 kept=none chests=2 "), failed.text());
		assertEquals(10, Store.count(s.stones, Items.COBBLESTONE));
		assertEquals(40, s.c.count(Items.COBBLESTONE));
		assertEquals(12, s.c.count(Items.WHEAT));
	}

	/** 兩個箱子都塞滿了泥土：什麼都存不進去，回報沒存到東西，背包不變。 */
	@Test
	void chestsFullOfSomethingElseStoreNothing() {
		Store s = new Store();
		fill(s.stones, 0);
		fill(s.empty, 0);
		s.start();

		Event failed = s.finish(300);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=deposit code=NO_STATION stored=none "), failed.text());
		assertTrue(failed.text().contains("| stored nothing; left=cobblestone:40,wheat:12 kept=none chests=2 "), failed.text());
		assertEquals(40, s.c.count(Items.COBBLESTONE));
		assertEquals(12, s.c.count(Items.WHEAT));
		assertEquals(0, Store.count(s.stones, Items.COBBLESTONE) + Store.count(s.empty, Items.COBBLESTONE));
	}

	/** 只有鵝卵石那一箱的鵝卵石堆還有空間，其他格子都塞滿泥土：鵝卵石存進去，小麥放不下列在 left。 */
	@Test
	void whatDoesNotFitIsListedAsLeft() {
		Store s = new Store();
		fill(s.stones, 1);
		fill(s.empty, 0);
		s.start();

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=deposit stored=cobblestone:40 left=wheat:12 kept=none chests=2 "
			+ "per_chest=\"4,64,0 other cobblestone:40 free=0\" "), done.text());
		assertEquals(50, Store.count(s.stones, Items.COBBLESTONE));
		assertEquals(0, s.c.count(Items.COBBLESTONE));
		assertEquals(12, s.c.count(Items.WHEAT));
	}

	/** 看完兩箱、開始存放後空箱子被別人拆了：走到那裡時跳過它(列為 {@code gone})，小麥第二輪改放進還在的那一箱。 */
	@Test
	void aChestGoneBeforeItsTurnIsSkippedAndTheRestGoesToTheOther() {
		Store s = new Store();
		s.c.eachTick(() -> {
			if (s.c.sent.stream().anyMatch(x -> x.contains("click")) && s.c.serverBlock(EMPTY).is(Blocks.CHEST)) {
				s.c.serverSets(EMPTY, Blocks.AIR.defaultBlockState());
			}
		});
		s.start();

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=deposit stored=cobblestone:40,wheat:12 left=none kept=none chests=1 "), done.text());
		assertTrue(done.text().contains(" skipped=\"4,64,3 gone\""), done.text());
		assertEquals(50, Store.count(s.stones, Items.COBBLESTONE));
		assertEquals(12, Store.count(s.stones, Items.WHEAT));
		assertEquals(0, s.c.count(Items.COBBLESTONE) + s.c.count(Items.WHEAT));
	}

	/** 第三個箱子在伸手範圍外、導航找不到路：列為 {@code unreachable} 跳過，東西照樣存進身邊的兩箱。 */
	@Test
	void aChestWithNoPathIsSkippedAsUnreachable() {
		Store s = new Store();
		BlockPos far = new BlockPos(9, 64, 6);
		s.c.chest(far);
		s.c.ticksPerBlock = -1;
		s.c.noPath = true;
		s.start();

		Event done = s.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=deposit stored=cobblestone:40,wheat:12 left=none kept=none chests=2 "), done.text());
		assertTrue(done.text().contains(" skipped=\"9,64,6 unreachable\""), done.text());
		assertTrue(s.c.sent.stream().noneMatch(x -> x.contains("on 9, 64, 6")), "走不到就不按：" + s.c.sent);
		assertEquals(50, Store.count(s.stones, Items.COBBLESTONE));
		assertEquals(12, Store.count(s.empty, Items.WHEAT));
	}

	/** 看內容時箱子畫面被伺服器關掉(別的外掛、指令)：整個任務以中斷結案，提示再呼叫一次，不再開下一箱。 */
	@Test
	void theChestScreenClosedByTheServerEndsTheTask() {
		Store s = new Store();
		s.start();
		for (int i = 0; i < 20 && !(s.c.player.containerMenu instanceof net.minecraft.world.inventory.ChestMenu); i++) s.h.tick();
		assertTrue(s.c.player.containerMenu instanceof net.minecraft.world.inventory.ChestMenu, "箱子開了");
		s.c.serverClosesScreen();

		Event failed = s.finish(20);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=deposit code=INTERRUPTED "), failed.text());
		assertTrue(failed.text().contains("| chest screen was closed at 4,64,0; left=cobblestone:40,wheat:12 "), failed.text());
		assertTrue(failed.text().contains("call deposit again"), failed.text());
		assertEquals(1, s.c.sent.stream().filter(x -> x.contains(" use ")).count(), "不再開下一箱：" + s.c.sent);
		assertEquals(40, s.c.count(Items.COBBLESTONE));
	}

	/**
	 * 伺服器只彈回放進空箱子的點擊(那一箱不准別人放)：鵝卵石照算，小麥不算存進、留在背包；
	 * 第二輪照重新讀到的內容再排一次空箱子，還是被彈回，就到輪數上限收工，回報成功並列出剩下的。
	 */
	@Test
	void onlyTheBouncedPartIsNotCountedAndIsTriedOnceMore() {
		Store s = new Store();
		s.c.eachTick(() -> {
			String lastUse = null;
			for (String x : s.c.sent) if (x.contains(" use ")) lastUse = x;
			s.c.bounceClicks = lastUse != null && lastUse.contains("on 4, 64, 3");
		});
		s.start();

		Event done = s.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=deposit stored=cobblestone:40 left=wheat:12 kept=none chests=2 "
			+ "per_chest=\"4,64,0 other cobblestone:40 free=26\""), done.text());
		assertEquals(3, s.c.sent.stream().filter(x -> x.contains("use air on 4, 64, 3")).count(), "看一次、放兩輪：" + s.c.sent);
		assertEquals(0, Store.count(s.empty, Items.WHEAT));
		assertEquals(12, s.c.count(Items.WHEAT));
		assertEquals(50, Store.count(s.stones, Items.COBBLESTONE));
	}

	/** 把空箱子那一格與旁邊一格接成雙箱({@code type} 是近的那一半)，回傳遠的那一半。 */
	private static BlockPos doubleChest(Store s, net.minecraft.world.level.block.state.properties.ChestType type) {
		var near = Blocks.CHEST.defaultBlockState().setValue(net.minecraft.world.level.block.ChestBlock.FACING, net.minecraft.core.Direction.WEST)
			.setValue(net.minecraft.world.level.block.ChestBlock.TYPE, type);
		BlockPos far = net.minecraft.world.level.block.ChestBlock.getConnectedBlockPos(EMPTY, near);
		s.c.chest(far);
		s.c.block(EMPTY, near);
		s.c.block(far, near.setValue(net.minecraft.world.level.block.ChestBlock.TYPE, type.getOpposite()));
		return far;
	}

	/** 開工前空箱子就是雙箱的一半：雙箱只算一個箱子、開近的那一半，不會兩半各開一次。 */
	@Test
	void aDoubleChestCountsOnceAndOpensFromTheNearerHalf() {
		Store s = new Store();
		BlockPos far = doubleChest(s, net.minecraft.world.level.block.state.properties.ChestType.RIGHT);
		s.start();

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" chests=2 "), done.text());
		assertEquals(4, s.c.sent.stream().filter(x -> x.contains(" use ")).count(), "看兩箱、放兩箱：" + s.c.sent);
		assertTrue(s.c.sent.stream().noneMatch(x -> x.contains("on " + far.getX() + ", " + far.getY() + ", " + far.getZ())),
			"遠的那一半不開：" + s.c.sent);
		assertEquals(12, Store.count(s.empty, Items.WHEAT));
	}

	/** 雙箱遠的那一半上面壓著石頭，整個雙箱打不開(原版 {@code ChestBlock.isChestBlockedAt})：開工時就列為 {@code lid_blocked}，不去按。 */
	@Test
	void aDoubleChestWithItsOtherHalfBlockedIsSkippedUpFront() {
		Store s = new Store();
		BlockPos far = doubleChest(s, net.minecraft.world.level.block.state.properties.ChestType.RIGHT);
		s.c.block(far.above(), Blocks.STONE);
		s.start();

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" chests=1 "), done.text());
		assertTrue(done.text().contains(" skipped=\"4,64,3 lid_blocked\""), done.text());
		assertTrue(s.c.sent.stream().noneMatch(x -> x.contains("on 4, 64, 3")), s.c.sent.toString());
		assertEquals(12, Store.count(s.stones, Items.WHEAT));
	}

	/** 第二箱的畫面開著時被反射接手(畫面由任務收掉)：交還後回來重新開同一箱看完，不跳過它也不從頭再看第一箱，最後照常存完。 */
	@Test
	void afterATakeoverItComesBackToTheSameChest() {
		Store s = new Store();
		s.start();
		for (int i = 0; i < 40 && !(!s.c.sent.isEmpty() && s.c.sent.getLast().contains("use air on 4, 64, 3") && s.c.player.containerMenu instanceof net.minecraft.world.inventory.ChestMenu); i++) {
			s.h.tick();
		}
		assertTrue(s.c.player.containerMenu instanceof net.minecraft.world.inventory.ChestMenu, s.c.sent.toString());
		s.h.reflexBegins(blockagent.core.body.Channel.ALL);
		s.h.ticks(20);
		int before = s.c.sent.size();
		s.h.reflexEnds();

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=deposit stored=cobblestone:40,wheat:12 left=none kept=none chests=2 "), done.text());
		List<String> uses = s.c.sent.subList(before, s.c.sent.size()).stream().filter(x -> x.contains(" use ")).toList();
		assertTrue(uses.getFirst().contains("on 4, 64, 3"), "回來先開同一箱：" + s.c.sent);
		assertEquals(3, uses.size(), "同一箱看完，再各開一次存放：" + uses);
		assertEquals(50, Store.count(s.stones, Items.COBBLESTONE));
		assertEquals(12, Store.count(s.empty, Items.WHEAT));
	}

	/**
	 * 鵝卵石放進第一箱後、等伺服器對齊的期間被反射接手：交還後照常把小麥存完，鵝卵石確實在箱子裡、背包空了。
	 * 那一箱已放進去的沒有算進回報的 {@code stored}(R146)，這裡不驗回報的數量。
	 */
	@Test
	void aTakeoverWhileWaitingOnTheServerAfterStoringStillFinishesTheRest() {
		Store s = new Store();
		s.start();
		for (int i = 0; i < 60 && s.c.sent.stream().noneMatch(x -> x.contains("click")); i++) s.h.tick();
		s.h.ticks(3);
		s.h.reflexBegins(blockagent.core.body.Channel.ALL);
		s.h.ticks(20);
		s.h.reflexEnds();

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" left=none "), done.text());
		assertEquals(50, Store.count(s.stones, Items.COBBLESTONE));
		assertEquals(12, Store.count(s.empty, Items.WHEAT));
		assertEquals(0, s.c.count(Items.COBBLESTONE) + s.c.count(Items.WHEAT));
	}

	/** 箱子從第 {@code from} 格起每格都放一組 64 個泥土。 */
	private static void fill(SimpleContainer chest, int from) {
		for (int i = from; i < chest.getContainerSize(); i++) chest.setItem(i, new ItemStack(Items.DIRT, 64));
	}
}
