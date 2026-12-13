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
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link DepositTask} 不進遊戲從開工跑到結案：石地上兩個箱子，一個已經放了鵝卵石，一個是空的，玩家背包裡有鵝卵石與小麥。
 * 世界、玩家、箱子畫面與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 * <p>
 * 這裡驗先看過每個箱子再分配、打不開的箱子按三次就略過、伺服器慢只延後、點擊被彈回不算存進、箱子滿了存不進或只放得下一部分。案例一律把別人的箱子也算進來、
 * 不經工具層；彈回是整包還原點擊前的內容，不是原版狀態編號過期的重送，{@code walksOverABankToTheChestsAStepAtATime} 的高度與位移
 * 驗的是替身的走法。只用自己的箱子、同類併箱、keep、改名物品不併入、走訪中所有權改變由遊戲情境 {@code deposit_sorts_into_own_chests}、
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
			"t15 use air on 4, 64, 0 west", "t21 click slot 27 button 0 PICKUP", "t21 click slot 0 button 0 PICKUP", "t27 close",
			"t28 use air on 4, 64, 3 west", "t34 click slot 28 button 0 PICKUP", "t34 click slot 0 button 0 PICKUP", "t40 close"), s.c.sent);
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
		double top = 0, longest = 0;
		Vec3 last = s.c.player.position();
		for (int i = 0; i < 60; i++) {
			s.h.tick();
			Vec3 at = s.c.player.position();
			top = Math.max(top, at.y);
			longest = Math.max(longest, at.distanceTo(last));
			last = at;
		}

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertEquals(50, Store.count(s.stones, Items.COBBLESTONE));
		// 翻過堤頂(腳底 66)，每 tick 最多走 1/5 格(上下也算)，沒有瞬間移動
		assertEquals(66, top, 1e-9);
		assertTrue(longest <= 0.2 + 1e-9, "longest=" + longest);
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

	@ParameterizedTest
	@ValueSource(ints = {0, 1, 3, DepositTask.STORE_SETTLE_TICKS})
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

	/** 箱子從第 {@code from} 格起每格都放一組 64 個泥土。 */
	private static void fill(SimpleContainer chest, int from) {
		for (int i = from; i < chest.getContainerSize(); i++) chest.setItem(i, new ItemStack(Items.DIRT, 64));
	}
}
