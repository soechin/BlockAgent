package blockagent.game.tasks.build;

import blockagent.core.Event;
import blockagent.fake.FakeClient;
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
 * 真正的 {@link BreakTask} 不進遊戲從開工跑到結案。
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

	/** 石地上一塊石頭，玩家拿著石鎬站在搆得到的地方。 */
	private static FakeClient site(TaskHarness h) {
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 6, 4, 63, Blocks.STONE);
		c.block(SPOT, Blocks.STONE);
		c.give(0, Items.STONE_PICKAXE, 1);
		c.standAt(0.5, 64, 0.5);
		return c;
	}

	/** 跑到結案，回傳唯一的結案事件。 */
	private static Event finish(TaskHarness h, FakeClient c, int maxTicks) {
		for (int i = 0; i < maxTicks && h.runner.hasActiveTask(); i++) h.tick();
		h.ticks(c.serverDelay);
		assertFalse(h.runner.hasActiveTask());
		List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
		assertEquals(1, ended.size(), "結案只回報一次：" + ended);
		return ended.getFirst();
	}

	@Test
	void aBreakTheServerConfirmsIsReportedBroken() {
		TaskHarness h = new TaskHarness();
		FakeClient c = site(h);
		assertTrue(h.start(new BreakTask(h.kit, SPOT)).isOk());

		Event done = finish(h, c, 200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" state=broken"), done.text());
		assertTrue(c.serverBlock(SPOT).isAir());
	}

	/** 伺服器落後：ack 時石頭還在，幾個 tick 後才挖掉(原版的延後挖)。照晚到的空氣算挖掉，不說伺服器放回來了，也不再挖一次。 */
	@Test
	void aBreakTheServerFinishesAFewTicksLateIsReportedBroken() {
		TaskHarness h = new TaskHarness();
		FakeClient c = site(h);
		c.delaysDestroy(SPOT, 6);
		assertTrue(h.start(new BreakTask(h.kit, SPOT)).isOk());

		Event done = finish(h, c, 200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" state=broken"), done.text());
		assertEquals(1, c.sent.stream().filter(op -> op.contains("start_break")).count(), c.sent.toString());
		assertTrue(c.serverBlock(SPOT).isAir());
	}

	/** 伺服器不讓挖(領地插件)：客戶端預測挖掉，ack 到了才放回。照回送以失敗結案，石頭在兩邊都還在、只挖了一次。 */
	@Test
	void aBreakTheServerPutsBackLeavesTheStoneOnBothSides() {
		TaskHarness h = new TaskHarness();
		FakeClient c = site(h);
		c.refuse(SPOT);
		assertTrue(h.start(new BreakTask(h.kit, SPOT)).isOk());

		Event failed = finish(h, c, 200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertFalse(failed.text().contains("state=broken"), failed.text());
		assertTrue(failed.text().contains("the server put the block back"), failed.text());
		assertEquals(1, c.sent.stream().filter(op -> op.contains("start_break")).count(), c.sent.toString());
		assertTrue(c.serverBlock(SPOT).is(Blocks.STONE));
		assertTrue(c.clientBlock(SPOT).is(Blocks.STONE));
	}

	/**
	 * 伺服器 1 tick 就把方塊放回(ack 跟著到)：挖掉的那一下已經有回送，不再接著挖，照回送以失敗結案。
	 */
	@Test
	void aBreakTheServerPutsBackAtOnceIsNotDugAgain() {
		TaskHarness h = new TaskHarness();
		FakeClient c = site(h);
		c.serverDelay = 1;
		c.refuse(SPOT);
		assertTrue(h.start(new BreakTask(h.kit, SPOT)).isOk());

		Event failed = finish(h, c, 700);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("the server put the block back"), failed.text());
		assertEquals(1, c.sent.stream().filter(op -> op.contains("start_break")).count(), c.sent.toString());
		assertTrue(c.serverBlock(SPOT).is(Blocks.STONE));
	}

	/** 伺服器一直不回應：客戶端還留著預測的空氣，到期以沒確認回報，不說挖掉了。 */
	@Test
	void aBreakTheServerNeverAnswersIsNotReportedBroken() {
		TaskHarness h = new TaskHarness();
		FakeClient c = site(h);
		c.ignore(SPOT);
		assertTrue(h.start(new BreakTask(h.kit, SPOT)).isOk());

		Event failed = finish(h, c, 400);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains(" code=TIMEOUT "), failed.text());
		assertFalse(failed.text().contains("state=broken"), failed.text());
		assertEquals(1, c.sent.stream().filter(op -> op.contains("start_break")).count(), c.sent.toString());
		assertTrue(c.serverBlock(SPOT).is(Blocks.STONE));
	}
}
