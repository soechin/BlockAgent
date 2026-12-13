package blockagent.game.tasks.gather;

import blockagent.core.Event;
import blockagent.core.body.Channel;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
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
 * 真正的 {@link PlantTask} 不進遊戲從開工跑到結案：泥土地上種一棵橡木樹苗，玩家站在搆得到的地方。
 * 世界與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 */
class PlantTaskFlowTest {
	private static final BlockPos CELL = new BlockPos(2, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/**
	 * 點下去的下一個 tick 反射接手、再下一個 tick 交還，伺服器 8 tick 後拒絕：任務回來時看到客戶端還留著的樹苗預測，
	 * 現在回報 {@code planted=1/1}，是 docs/REVIEW.md R154，這裡不驗回報，只驗只點了一次、那格在兩邊最後都是空的。
	 */
	@Test
	void aTakeoverBeforeTheServerRefusesTheSaplingLeavesTheCellEmpty() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 6, 4, 63, Blocks.DIRT);
		c.give(0, Items.OAK_SAPLING, 2);
		c.standAt(0.5, 64, 0.5);
		c.serverDelay = 8;
		c.refuse(CELL.below());
		long[] clicked = {-1};
		c.eachTick(() -> {
			if (clicked[0] < 0 && c.sent.stream().anyMatch(op -> op.contains(" use "))) clicked[0] = h.tick;
			if (clicked[0] >= 0 && h.tick == clicked[0] + 1) h.reflexBegins(Channel.ALL);
			if (clicked[0] >= 0 && h.tick == clicked[0] + 2) h.reflexEnds();
		});
		PlantTask task = new PlantTask(h.kit, c.level, Items.OAK_SAPLING, List.of(CELL));
		assertTrue(h.start(task).isOk());

		for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();
		h.ticks(c.serverDelay);

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
		assertEquals(1, ended.size(), "結案只回報一次");
		assertEquals(1, c.sent.size(), c.sent.toString());
		assertTrue(c.serverBlock(CELL).isAir());
		assertTrue(c.clientBlock(CELL).isAir());
	}
}
