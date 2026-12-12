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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link DepositTask} 不進遊戲從開工跑到結案：石地上兩個箱子，一個已經放了鵝卵石，一個是空的，玩家背包裡有鵝卵石與小麥。
 * 世界、玩家、箱子畫面與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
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
		// 先各開一次看內容，再各開一次放東西；鵝卵石併進已經有鵝卵石的那一箱
		assertEquals(List.of("t1 use air on 4, 64, 0 west", "t7 close", "t8 use air on 4, 64, 3 west", "t14 close",
			"t15 use air on 4, 64, 0 west", "t21 click slot 27 button 0 PICKUP", "t21 click slot 0 button 0 PICKUP", "t21 close",
			"t22 use air on 4, 64, 3 west", "t28 click slot 28 button 0 PICKUP", "t28 click slot 0 button 0 PICKUP", "t28 close"), s.c.sent);
		assertEquals(50, Store.count(s.stones, Items.COBBLESTONE));
		assertEquals(12, Store.count(s.empty, Items.WHEAT));
		assertEquals(0, s.c.count(Items.COBBLESTONE) + s.c.count(Items.WHEAT));
	}

	@Test
	void aChestThatWillNotOpenIsSkippedAfterThreePresses() {
		Store s = new Store();
		s.c.refuse(STONES);
		s.start();

		Event done = s.finish(300);

		assertEquals("task_done", done.type(), done.text());
		// 同一箱裡兩種物品的先後不固定，只比箱數、空格與跳過的原因
		assertTrue(done.text().contains(" chests=1 per_chest=\"4,64,3 other "), done.text());
		assertTrue(done.text().contains(" free=25\" skipped=\"4,64,0 cannot_open\" "), done.text());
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
}
