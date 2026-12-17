package blockagent.game.tasks.gather;

import blockagent.core.Event;
import blockagent.core.body.Channel;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link HarvestTask} 不進遊戲從開工跑到結案：泥土地上一格自己種的成熟小麥，玩家站在搆得到的地方、帶著種子。
 * 世界與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 */
class HarvestTaskFlowTest {
	private static final BlockPos CROP = new BlockPos(2, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/**
	 * 伺服器不讓收(領地插件)：小麥在兩邊都還在，背包沒有收成。任務現在照預測回報 {@code harvested=1/1 crops=wheat:1}，
	 * 是 docs/KNOWN_ISSUES.md R155，這裡不驗回報。
	 */
	@Test
	void aHarvestTheServerPutsBackLeavesTheWheatStanding() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 6, 4, 63, Blocks.DIRT);
		c.block(CROP.below(), Blocks.FARMLAND);
		BlockState ripe = Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, CropBlock.MAX_AGE);
		c.block(CROP, ripe);
		c.give(0, Items.WHEAT_SEEDS, 4);
		c.standAt(0.5, 64, 0.5);
		h.kit.tracker.markOwned(CROP, ripe);
		c.refuse(CROP);
		var survey = HarvestTask.survey(h.kit, c.level, List.of(CROP));
		HarvestTask task = new HarvestTask(h.kit, c.level, survey.targets(), true,
			HarvestTask.fences(c.level, survey.targets(), c.player.blockPosition()));
		assertTrue(h.start(task).isOk());

		for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();
		h.ticks(c.serverDelay);

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
		assertEquals(1, ended.size(), "結案只回報一次");
		assertEquals(ripe, c.serverBlock(CROP));
		assertEquals(ripe, c.clientBlock(CROP));
		assertEquals(0, c.count(Items.WHEAT));
	}

	/**
	 * 挖下去的下一個 tick 反射接手、再下一個 tick 交還，伺服器 8 tick 後拒絕：任務回來時 {@code sent} 還在、客戶端那格是預測的空氣，
	 * 就當成收到了，現在回報 {@code harvested=1/1 crops=wheat:1}(docs/KNOWN_ISSUES.md R154；不接手時同樣照預測算，是 R155)。
	 * 這裡不驗回報，只驗只挖了一下、小麥在兩邊都還在、背包沒有收成。
	 */
	@Test
	void aTakeoverBeforeTheServerRefusesTheHarvestLeavesTheWheatStanding() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 6, 4, 63, Blocks.DIRT);
		c.block(CROP.below(), Blocks.FARMLAND);
		BlockState ripe = Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, CropBlock.MAX_AGE);
		c.block(CROP, ripe);
		c.give(0, Items.WHEAT_SEEDS, 4);
		c.standAt(0.5, 64, 0.5);
		h.kit.tracker.markOwned(CROP, ripe);
		c.serverDelay = 8;
		c.refuse(CROP);
		long[] dug = {-1};
		c.eachTick(() -> {
			if (dug[0] < 0 && c.sent.stream().anyMatch(op -> op.contains("start_break"))) dug[0] = h.tick;
			if (dug[0] >= 0 && h.tick == dug[0] + 1) h.reflexBegins(Channel.ALL);
			if (dug[0] >= 0 && h.tick == dug[0] + 2) h.reflexEnds();
		});
		var survey = HarvestTask.survey(h.kit, c.level, List.of(CROP));
		HarvestTask task = new HarvestTask(h.kit, c.level, survey.targets(), true,
			HarvestTask.fences(c.level, survey.targets(), c.player.blockPosition()));
		assertTrue(h.start(task).isOk());

		for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();
		h.ticks(c.serverDelay);

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
		assertEquals(1, ended.size(), "結案只回報一次");
		assertEquals(1, c.sent.stream().filter(op -> op.contains("start_break")).count(), c.sent.toString());
		assertEquals(ripe, c.serverBlock(CROP));
		assertEquals(ripe, c.clientBlock(CROP));
		assertEquals(0, c.count(Items.WHEAT));
	}
}
