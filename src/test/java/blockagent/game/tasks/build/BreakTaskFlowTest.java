package blockagent.game.tasks.build;

import blockagent.core.Event;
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
 * 真正的 {@link BreakTask} 不進遊戲從開工跑到結案：石地上一塊石頭，玩家拿著石鎬站在搆得到的地方。
 * 世界與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 */
class BreakTaskFlowTest {
	private static final BlockPos SPOT = new BlockPos(2, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/**
	 * 伺服器不讓挖(領地插件)：客戶端預測挖掉，ack 到了才放回。任務現在照預測以 {@code task_done state=broken} 結案，
	 * 那是 docs/REVIEW.md R151，這裡不驗回報，只驗石頭在兩邊都還在、只挖了一次。
	 */
	@Test
	void aBreakTheServerPutsBackLeavesTheStoneOnBothSides() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 6, 4, 63, Blocks.STONE);
		c.block(SPOT, Blocks.STONE);
		c.give(0, Items.STONE_PICKAXE, 1);
		c.standAt(0.5, 64, 0.5);
		c.refuse(SPOT);
		assertTrue(h.start(new BreakTask(h.kit, SPOT)).isOk());

		for (int i = 0; i < 200 && h.runner.hasActiveTask(); i++) h.tick();
		h.ticks(c.serverDelay);

		assertFalse(h.runner.hasActiveTask());
		List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
		assertEquals(1, ended.size(), "結案只回報一次");
		assertEquals(1, c.sent.stream().filter(op -> op.contains("start_break")).count(), c.sent.toString());
		assertTrue(c.serverBlock(SPOT).is(Blocks.STONE));
		assertTrue(c.clientBlock(SPOT).is(Blocks.STONE));
	}
}
