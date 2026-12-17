package blockagent.game.tasks;

import blockagent.fake.FakeClient;
import blockagent.core.Event;
import blockagent.core.items.ItemMatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.world.SimpleContainer;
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
 * 真正的 {@link StationTask} 不進遊戲從開工跑到結案：石地上一個箱子，玩家帶著圓石站在幾格外。
 * 箱子畫面的客戶端與伺服器各一份(見 {@link FakeClient#chest})，其餘都是正式程式。
 */
class StationTaskFlowTest {
	private static final BlockPos CHEST = new BlockPos(3, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/**
	 * 伺服器把放進箱子的點擊彈回：箱子是空的，圓石還在伺服器那份背包。任務放完下一個 tick 就關畫面，
	 * 現在照預測回報 {@code moved=cobblestone:10 contents=cobblestone:10}，是 docs/KNOWN_ISSUES.md R157，這裡不驗回報與客戶端背包。
	 */
	@Test
	void putsTheServerBouncesStayInTheInventory() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
		SimpleContainer chest = c.chest(CHEST);
		c.give(0, Items.COBBLESTONE, 10);
		c.ticksPerBlock = 5;
		c.bounceClicks = true;
		StationTask task = new StationTask(h.kit, StationTask.Mode.CHEST_PUT, CHEST,
			List.of(new StationTask.ChestEntry("cobblestone", Items.COBBLESTONE, ItemMatcher.ANY, 10)), null);
		assertTrue(h.start(task).isOk());
		for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();
		h.ticks(c.serverDelay);

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
		assertEquals(1, ended.size(), "結案只回報一次");
		assertEquals(0, chest.countItem(Items.COBBLESTONE));
		assertEquals(10, c.serverCount(Items.COBBLESTONE));
	}
}
