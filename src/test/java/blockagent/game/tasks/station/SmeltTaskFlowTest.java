package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.core.result.ToolResult;
import blockagent.game.world.RuleGuard;
import blockagent.core.items.Recipes.FurnaceKind;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link SmeltTask} 不進遊戲從開工跑到結案：石地上一座熔爐，玩家背包裡有生鐵與煤炭。
 * 世界、玩家、熔爐畫面與伺服器的回應由 {@link FakeClient} 提供(熔爐不會自己燒)，其餘都是正式程式。
 * <p>
 * 這裡驗放原料與剛好夠的燃料、收成品的點擊順序、回報實際拿到的經驗(由測試在產物被取走時給，見 {@link FakeClient#awardXp})，
 * 點完等伺服器處理完才關畫面、數量照伺服器處理後的爐子與背包算(伺服器沒照做時不算、客戶端背包與伺服器一致；等待中被接手時重開照爐裡的實況算)，
 * 以及畫面被伺服器關掉、開不了或走不到的爐子換下一座、背包滿收不走、自己的爐子先清掉別種燃料、副手的原料先換回主背包
 * (換不出空位就不開工)。熔爐不會自己燒，爐裡的燃料格不驗；高爐與煙燻爐優先、從背包放熔爐、暫停後重開、真的燒與經驗
 * 由遊戲情境({@code smelt_resume_after_pause} 等)守。
 */
class SmeltTaskFlowTest {
	private static final BlockPos FURNACE = new BlockPos(3, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void putsTheOreAndJustEnoughFuelInAndLeaves() {
		Kitchen k = new Kitchen();
		k.c.give(0, Items.RAW_IRON, 8);
		k.c.give(1, Items.COAL, 3);
		SmeltTask task = new SmeltTask(k.h.kit, Items.RAW_IRON, Items.IRON_INGOT, 8, Items.COAL, List.of(FURNACE), List.of(FurnaceKind.FURNACE), null);

		Event done = k.run(task);

		// 一塊煤燒 1600 tick、一個生鐵 200 tick(原版 FuelValues 與 SmeltingRecipe)：八個生鐵只放一塊煤
		assertTrue(done.text().startsWith("task=smelt input=raw_iron placed=raw_iron:8 fuel=coal:1 ready_in=80s furnaces=1 "), done.text());
		// 一次右鍵開爐，原料整疊放進原料格，煤炭用右鍵一次放一塊，等伺服器處理完一個來回(Confirm.CLICK_ROUND_TRIP)再關爐
		assertEquals(List.of("t1 use raw_iron on 3, 64, 0 west", "t7 click slot 30 button 0 PICKUP", "t7 click slot 0 button 0 PICKUP",
			"t7 click slot 31 button 0 PICKUP", "t7 click slot 1 button 1 PICKUP", "t7 click slot 31 button 0 PICKUP", "t13 close"), k.c.sent);
		// 爐子不會自己燒(原版放進去那一刻就把煤點著、燃料格變空)：爐裡剩多少不驗，背包留下兩塊
		assertEquals(8, k.furnace.slots().getItem(0).getCount());
		assertEquals(2, k.c.count(Items.COAL));
		assertEquals(0, k.c.count(Items.RAW_IRON));
	}

	@Test
	void takeCollectsTheIngotsAndReportsWhatIsStillCooking() {
		Kitchen k = new Kitchen();
		k.furnace.slots().setItem(0, new ItemStack(Items.RAW_IRON, 2));
		k.furnace.slots().setItem(1, new ItemStack(Items.COAL, 1));
		k.furnace.slots().setItem(2, new ItemStack(Items.IRON_INGOT, 6));
		// 產物被取走時伺服器給經驗(原版六個鐵錠 0.7 × 6 = 4.2，取 4；經驗球飛到身上才加，這裡直接加)
		boolean[] given = {false};
		k.c.eachTick(() -> {
			if (given[0] || !k.furnace.slots().getItem(2).isEmpty()) return;
			given[0] = true;
			k.c.awardXp(4);
		});

		Event done = k.run(new SmeltTask(k.h.kit, SmeltTask.Mode.TAKE, List.of(FURNACE), false));

		// 取完等經驗球吸收完才結案，回報的是實際拿到的經驗
		assertTrue(done.text().startsWith("task=smelt action=take pos=3,64,0 furnace=furnace took=iron_ingot:6 in=raw_iron:2 fuel=coal out=none lit=false xp=4 "),
			done.text());
		// 空手右鍵開爐，Shift 點產物格收進背包，等一個來回再關爐；還在燒的原料與燃料留著
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t7 click slot 2 button 0 QUICK_MOVE", "t13 close"), k.c.sent);
		assertEquals(6, k.c.count(Items.IRON_INGOT));
		assertEquals(2, k.furnace.slots().getItem(0).getCount());
		assertTrue(k.furnace.slots().getItem(2).isEmpty());
	}

	@Test
	void ingotsTakenFromTheFurnaceBeforeTheClickArrivesAreNotCounted() {
		Kitchen k = new Kitchen();
		k.furnace.slots().setItem(2, new ItemStack(Items.IRON_INGOT, 6));
		// Shift 點產物格送出後、到伺服器前，產物被別人收走(漏斗、另一個玩家)
		boolean[] taken = {false};
		k.c.eachTick(() -> {
			if (taken[0] || k.c.sent.stream().noneMatch(s -> s.endsWith("click slot 2 button 0 QUICK_MOVE"))) return;
			taken[0] = true;
			k.furnace.slots().setItem(2, ItemStack.EMPTY);
		});

		Event done = k.run(new SmeltTask(k.h.kit, SmeltTask.Mode.TAKE, List.of(FURNACE), false));

		// 伺服器套用時產物格已經空了，送回更正：回報沒拿到，客戶端背包照伺服器的改回去
		assertTrue(taken[0]);
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" took=none in=none fuel=none out=none "), done.text());
		assertEquals(0, k.c.serverCount(Items.IRON_INGOT));
		assertEquals(0, k.c.count(Items.IRON_INGOT));
	}

	@Test
	void oreTheServerWillNotTakeIsNotCountedAsPlaced() {
		Kitchen k = new Kitchen();
		k.c.give(0, Items.RAW_IRON, 8);
		k.c.give(1, Items.COAL, 3);
		// 伺服器不接受這座爐子的點擊(例如受保護)：每一下都整包重送，把客戶端的預測改回去
		k.c.bounceClicks = true;
		SmeltTask task = new SmeltTask(k.h.kit, Items.RAW_IRON, Items.IRON_INGOT, 8, Items.COAL, List.of(FURNACE), List.of(FurnaceKind.FURNACE), null);

		Event done = k.run(task);

		// 爐子是空的：不算已放，也不登記批次；生鐵與煤都還在背包，兩邊一致
		assertEquals("task_failed", done.type(), done.text());
		assertFalse(done.text().contains("placed="), done.text());
		assertTrue(done.text().contains("3,64,0 input_rejected"), done.text());
		assertTrue(k.furnace.slots().getItem(0).isEmpty());
		assertTrue(k.furnace.slots().getItem(1).isEmpty());
		assertNull(k.h.kit.carry.smelting.get(RuleGuard.dim(k.c.level), FURNACE.asLong()));
		assertEquals(8, k.c.serverCount(Items.RAW_IRON));
		assertEquals(3, k.c.serverCount(Items.COAL));
		assertEquals(8, k.c.count(Items.RAW_IRON));
		assertEquals(3, k.c.count(Items.COAL));
	}

	@Test
	void aTakeoverWhileWaitingOnTheServerAfterLoadingCountsWhatTheFurnaceHolds() {
		Kitchen k = new Kitchen();
		k.c.give(0, Items.RAW_IRON, 8);
		k.c.give(1, Items.COAL, 3);
		SmeltTask task = new SmeltTask(k.h.kit, Items.RAW_IRON, Items.IRON_INGOT, 8, Items.COAL, List.of(FURNACE), List.of(FurnaceKind.FURNACE), null);
		assertTrue(k.h.start(task).isOk());
		for (int i = 0; i < 60 && k.c.sent.stream().noneMatch(s -> s.contains(" click ")); i++) k.h.tick();
		// 放完料、還沒等到伺服器處理完就被反射接手(畫面由任務收掉)
		k.h.tick();
		k.h.reflexBegins(blockagent.core.body.Channel.ALL);
		k.h.ticks(20);
		k.h.reflexEnds();

		Event done = k.finish();

		// 回來重開同一座：爐裡已經是自己剛放的生鐵，照伺服器送來的內容記成一批，不當成別人在用而略過，也不再放一次
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=smelt input=raw_iron placed=raw_iron:8 fuel=coal:1 ready_in=80s furnaces=1 "), done.text());
		assertEquals(5, k.c.sent.stream().filter(s -> s.contains(" click ")).count(), k.c.sent.toString());
		assertEquals(8, k.furnace.slots().getItem(0).getCount());
		assertEquals(2, k.c.count(Items.COAL));
		assertEquals(2, k.c.serverCount(Items.COAL));
	}

	@Test
	void aScreenTheServerClosesMidwayEndsTheTaskAsInterrupted() {
		Kitchen k = new Kitchen();
		k.c.give(0, Items.RAW_IRON, 8);
		k.c.give(1, Items.COAL, 3);
		// 畫面一開(t4 伺服器開、客戶端同一 tick 收到)，伺服器就把它關掉
		k.c.eachTick(() -> {
			if (k.h.tick == 5) k.c.serverClosesScreen();
		});
		SmeltTask task = new SmeltTask(k.h.kit, Items.RAW_IRON, Items.IRON_INGOT, 8, Items.COAL, List.of(FURNACE), List.of(FurnaceKind.FURNACE), null);

		Event done = k.run(task);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("code=INTERRUPTED "), done.text());
		assertTrue(done.text().endsWith("| furnace screen was closed at 3,64,0"), done.text());
		assertEquals(List.of("t1 use raw_iron on 3, 64, 0 west"), k.c.sent);
		assertEquals(8, k.c.count(Items.RAW_IRON));
	}

	@Test
	void aFurnaceThatWillNotOpenIsSkippedForTheNextOne() {
		Kitchen k = new Kitchen();
		BlockPos second = new BlockPos(3, 64, 2);
		k.c.furnace(second);
		k.c.refuse(FURNACE);
		k.c.give(0, Items.RAW_IRON, 8);
		k.c.give(1, Items.COAL, 3);
		SmeltTask task = new SmeltTask(k.h.kit, Items.RAW_IRON, Items.IRON_INGOT, 8, Items.COAL, List.of(FURNACE, second), List.of(FurnaceKind.FURNACE),
			null);

		Event done = k.run(task);

		// 第一座右鍵三次都沒開(OpenMenu 每 20 tick 重試)，記下 cannot_open 換第二座
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" furnaces=1 per_furnace=\"3,64,2 furnace other raw_iron:8 coal:1 ready_in=80s\" skipped=\"3,64,0 cannot_open\" "),
			done.text());
		assertEquals(List.of("t1 use raw_iron on 3, 64, 0 west", "t21 use raw_iron on 3, 64, 0 west", "t41 use raw_iron on 3, 64, 0 west",
			"t62 use raw_iron on 3, 64, 2 west", "t68 click slot 30 button 0 PICKUP", "t68 click slot 0 button 0 PICKUP", "t68 click slot 31 button 0 PICKUP",
			"t68 click slot 1 button 1 PICKUP", "t68 click slot 31 button 0 PICKUP", "t74 close"), k.c.sent);
	}

	@Test
	void ingotsThatDoNotFitInAFullInventoryAreLeftAndNoted() {
		Kitchen k = new Kitchen();
		for (int i = 0; i < 36; i++) k.c.give(i, Items.DIRT, 64);
		k.furnace.slots().setItem(2, new ItemStack(Items.IRON_INGOT, 6));

		Event done = k.run(new SmeltTask(k.h.kit, SmeltTask.Mode.TAKE, List.of(FURNACE), false));

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" took=none in=none fuel=none out=iron_ingot:6 lit=false note=\"inventory full; some output remains\" "), done.text());
		assertEquals(6, k.furnace.slots().getItem(2).getCount());
		assertEquals(0, k.c.count(Items.IRON_INGOT));
	}

	@Test
	void leftoverPlanksInItsOwnFurnaceAreTakenOutBeforeTheCoalGoesIn() {
		Kitchen k = new Kitchen();
		// 這座是自己放的，上次留下兩塊木板當燃料：沒在燒、原料與產物都空，可以清掉換成要用的煤
		String dim = RuleGuard.dim(k.c.level);
		k.h.ledger.expectPlacement(dim, FURNACE.asLong(), RuleGuard.blockId(k.c.level.getBlockState(FURNACE)), 0);
		k.h.ledger.onBlockUpdate(dim, FURNACE.asLong(), RuleGuard.blockId(k.c.level.getBlockState(FURNACE)), false, 0, true);
		k.furnace.slots().setItem(1, new ItemStack(Items.OAK_PLANKS, 2));
		k.c.give(0, Items.RAW_IRON, 8);
		k.c.give(1, Items.COAL, 3);
		SmeltTask task = new SmeltTask(k.h.kit, Items.RAW_IRON, Items.IRON_INGOT, 8, Items.COAL, List.of(FURNACE), List.of(FurnaceKind.FURNACE), null);

		Event done = k.run(task);

		// 先 Shift 把木板收回背包，等一個來回確認收走了，再照常放原料與一塊煤
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" per_furnace=\"3,64,0 furnace own raw_iron:8 coal:1 ready_in=80s\" "), done.text());
		assertEquals(List.of("t1 use raw_iron on 3, 64, 0 west", "t7 click slot 1 button 0 QUICK_MOVE", "t13 click slot 30 button 0 PICKUP",
			"t13 click slot 0 button 0 PICKUP", "t13 click slot 31 button 0 PICKUP", "t13 click slot 1 button 1 PICKUP", "t13 click slot 31 button 0 PICKUP",
			"t19 close"), k.c.sent);
		assertEquals(2, k.c.count(Items.OAK_PLANKS));
		assertTrue(k.furnace.slots().getItem(1).is(Items.COAL));
	}

	@Test
	void oreInTheOffhandIsSwappedIntoTheMainInventoryFirst() {
		Kitchen k = new Kitchen();
		k.c.give(Inventory.SLOT_OFFHAND, new ItemStack(Items.RAW_IRON, 8));
		k.c.give(0, Items.COAL, 3);
		SmeltTask task = new SmeltTask(k.h.kit, Items.RAW_IRON, Items.IRON_INGOT, 8, Items.COAL, List.of(FURNACE), List.of(FurnaceKind.FURNACE),
			Set.of(Items.RAW_IRON, Items.COAL));

		Event done = k.run(task);

		// 開工前先用 SWAP 把副手的生鐵換到主背包第一個空格(背包畫面第 37 格)，之後照常放料
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=smelt input=raw_iron placed=raw_iron:8 fuel=coal:1 "), done.text());
		assertEquals(List.of("t0 click slot 37 button 40 SWAP", "t1 use coal on 3, 64, 0 west", "t7 click slot 31 button 0 PICKUP",
			"t7 click slot 0 button 0 PICKUP", "t7 click slot 30 button 0 PICKUP", "t7 click slot 1 button 1 PICKUP", "t7 click slot 30 button 0 PICKUP",
			"t13 close"), k.c.sent);
		assertTrue(k.c.player.getOffhandItem().isEmpty());
		assertEquals(8, k.furnace.slots().getItem(0).getCount());
	}

	@Test
	void oreInTheOffhandWithNoRoomToSwapIsReportedBeforeLeaving() {
		Kitchen k = new Kitchen();
		k.c.give(Inventory.SLOT_OFFHAND, new ItemStack(Items.RAW_IRON, 8));
		for (int i = 0; i < 36; i++) k.c.give(i, Items.COAL, 64);
		SmeltTask task = new SmeltTask(k.h.kit, Items.RAW_IRON, Items.IRON_INGOT, 8, Items.COAL, List.of(FURNACE), List.of(FurnaceKind.FURNACE),
			Set.of(Items.RAW_IRON, Items.COAL));

		ToolResult started = k.h.start(task);

		// 主背包每一格都是要留著的東西，換不出空位：開工就失敗，不走路、不點
		assertFalse(started.isOk());
		assertTrue(started.text().startsWith("ERR MISSING_MATERIALS task=smelt task_id=1 input=raw_iron | a needed item is in the offhand and the main inventory is full | "),
			started.text());
		assertFalse(k.h.runner.hasActiveTask());
		assertEquals(List.of(), k.c.sent);
	}

	@Test
	void aFurnaceOnAnIslandItCannotReachIsSkippedForTheNextOne() {
		Kitchen k = new Kitchen();
		// 第一座在虛空裡的一根石柱上，四周沒有地可以站
		BlockPos island = new BlockPos(20, 64, 0);
		for (int y = 0; y < 64; y++) k.c.block(new BlockPos(20, y, 0), Blocks.STONE);
		k.c.furnace(island);
		k.c.give(0, Items.RAW_IRON, 8);
		k.c.give(1, Items.COAL, 3);
		SmeltTask task = new SmeltTask(k.h.kit, Items.RAW_IRON, Items.IRON_INGOT, 8, Items.COAL, List.of(island, FURNACE), List.of(FurnaceKind.FURNACE),
			null);

		Event done = k.run(task);

		// 導航找不到路(OpenMenu 的 unreachable)：記下 unreachable，下一座照常放
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" furnaces=1 per_furnace=\"3,64,0 furnace other raw_iron:8 coal:1 ready_in=80s\" skipped=\"20,64,0 unreachable\" "),
			done.text());
		assertEquals(List.of("t43 use raw_iron on 3, 64, 0 west", "t49 click slot 30 button 0 PICKUP", "t49 click slot 0 button 0 PICKUP",
			"t49 click slot 31 button 0 PICKUP", "t49 click slot 1 button 1 PICKUP", "t49 click slot 31 button 0 PICKUP", "t55 close"), k.c.sent);
	}

	/** 石地上一座熔爐，玩家站在西邊三格。 */
	private static final class Kitchen {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		final FakeClient.Furnace furnace;

		Kitchen() {
			c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
			furnace = c.furnace(FURNACE);
			c.ticksPerBlock = 5;
		}

		Event run(SmeltTask task) {
			assertTrue(h.start(task).isOk());
			return finish();
		}

		/** 跑到結案，等最後幾下點擊到伺服器，回傳結案事件。 */
		Event finish() {
			for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), "sent=" + c.sent);
			// 結案時最後幾下點擊還在路上：等伺服器收到再看爐子
			for (int i = 0; i < c.serverDelay; i++) h.tick();
			return h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		}
	}
}
