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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

	/** 伺服器不讓收(領地插件)：小麥在兩邊都還在，背包沒有收成；照回送回報沒收到、那一格是伺服器放回的，不補種。 */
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
		assertNotHarvested(task, ended.get(0));
		assertEquals(ripe, c.serverBlock(CROP));
		assertEquals(ripe, c.clientBlock(CROP));
		assertEquals(0, c.count(Items.WHEAT));
	}

	/**
	 * 挖下去的下一個 tick 反射接手、再下一個 tick 交還，伺服器 8 tick 後拒絕：任務回來時客戶端那格是預測的空氣，
	 * 接著等先前那一下的回送，照回送回報沒收到。只挖了一下、小麥在兩邊都還在、背包沒有收成。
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
		assertNotHarvested(task, ended.get(0));
		assertEquals(1, c.sent.stream().filter(op -> op.contains("start_break")).count(), c.sent.toString());
		assertEquals(ripe, c.serverBlock(CROP));
		assertEquals(ripe, c.clientBlock(CROP));
		assertEquals(0, c.count(Items.WHEAT));
	}

	/**
	 * 伺服器不讓收自己的甘蔗或竹子(領地插件)：底格上面那段在兩邊都還在，背包沒有收成；照回送回報沒收到、那一格是伺服器放回的。
	 * 竹子硬度 1，空手要挖 30 tick，伺服器放回後所有權追蹤先等它可能的延後挖才結算。
	 */
	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = {"sugar_cane", "bamboo"})
	void aColumnTheServerPutsBackStaysWhole(String crop) {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 6, 4, 63, Blocks.DIRT);
		boolean cane = crop.equals("sugar_cane");
		BlockState plant = (cane ? Blocks.SUGAR_CANE : Blocks.BAMBOO).defaultBlockState();
		if (cane) {
			c.block(CROP.below(), Blocks.SAND);
			c.block(CROP.below().west(), Blocks.WATER);
		}
		for (int dy = 0; dy < 3; dy++) c.block(CROP.above(dy), plant);
		c.standAt(0.5, 64, 1.5);
		h.kit.tracker.markOwned(CROP, plant);
		BlockPos cut = CROP.above();
		c.refuse(cut);
		HarvestTask task = start(h, c, cut);

		for (int i = 0; i < 400 && h.runner.hasActiveTask(); i++) h.tick();
		h.ticks(c.serverDelay);

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
		assertEquals(1, ended.size(), "結案只回報一次");
		assertEquals("harvested=0/1", task.progress(), ended.get(0).text());
		assertTrue(ended.get(0).text().contains("server_refused=2,65,0"), ended.get(0).text());
		assertFalse(ended.get(0).text().contains(crop + ":"), ended.get(0).text());
		assertEquals(1, c.sent.stream().filter(op -> op.contains("start_break")).count(), c.sent.toString());
		for (int dy = 0; dy < 3; dy++) {
			assertEquals(plant, c.serverBlock(CROP.above(dy)), "dy=" + dy);
			assertEquals(plant, c.clientBlock(CROP.above(dy)), "dy=" + dy);
		}
		assertEquals(0, c.count(plant.getBlock().asItem()));
	}

	/**
	 * 伺服器落後：挖竹子的停手那一下到伺服器時它自己數的進度還不夠，ack 時竹子回來、幾個 tick 後才挖掉(原版的延後挖)。
	 * 等那一格晚到的空氣才算收到，不說伺服器放回來了，也不再挖一次；底格留著。
	 */
	@Test
	void aBambooTheServerCutsAFewTicksLateCountsAsHarvested() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 6, 4, 63, Blocks.DIRT);
		BlockState bamboo = Blocks.BAMBOO.defaultBlockState();
		c.block(CROP, bamboo);
		c.block(CROP.above(), bamboo);
		c.standAt(0.5, 64, 1.5);
		h.kit.tracker.markOwned(CROP, bamboo);
		BlockPos cut = CROP.above();
		c.delaysDestroy(cut, 6);
		HarvestTask task = start(h, c, cut);

		for (int i = 0; i < 400 && h.runner.hasActiveTask(); i++) h.tick();
		h.ticks(c.serverDelay);

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
		assertEquals(1, ended.size(), "結案只回報一次");
		assertEquals("harvested=1/1", task.progress(), ended.get(0).text());
		assertTrue(ended.get(0).text().contains("crops=bamboo:1"), ended.get(0).text());
		assertFalse(ended.get(0).text().contains("server_refused"), ended.get(0).text());
		assertEquals(1, c.sent.stream().filter(op -> op.contains("start_break")).count(), c.sent.toString());
		assertTrue(c.serverBlock(cut).isAir());
		assertEquals(bamboo, c.serverBlock(CROP));
	}

	private static HarvestTask start(TaskHarness h, FakeClient c, BlockPos at) {
		var survey = HarvestTask.survey(h.kit, c.level, List.of(at));
		assertEquals(1, survey.targets().size(), survey.toString());
		HarvestTask task = new HarvestTask(h.kit, c.level, survey.targets(), true,
			HarvestTask.fences(c.level, survey.targets(), c.player.blockPosition()));
		assertTrue(h.start(task).isOk());
		return task;
	}

	/** 小麥沒收成：進度與回報都不算這一株，那一格記成伺服器放回的。 */
	private static void assertNotHarvested(HarvestTask task, Event ended) {
		assertEquals("harvested=0/1", task.progress(), ended.text());
		assertTrue(ended.text().contains("server_refused=2,64,0"), ended.text());
		assertFalse(ended.text().contains("wheat:"), ended.text());
	}
}
