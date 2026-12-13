package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.core.body.Channel;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link StonecutTask} 不進遊戲從開工跑到結案：石地上一座切石機，伺服器認得石頭的三種切法
 * (客戶端只有選項清單，產物由伺服器算，見 {@link FakeClient#knows})。
 * <p>
 * 這裡驗放料、選切法、一次 Shift 切完整批的順序，以及取產物後被暫停、重開畫面照背包對帳。從背包放切石機、一切二、
 * 超過一組分批、成品只放得下一部分時停下由遊戲情境({@code stonecut_full_result} 等)守。
 */
class StonecutTaskFlowTest {
	private static final BlockPos CUTTER = new BlockPos(3, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void cutsTenStoneIntoBricksWithOneShiftClick() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
		c.stonecutter(CUTTER);
		Recipe.CommonInfo show = new Recipe.CommonInfo(true);
		// 原版 stone_slab_from_stonecutting、stone_bricks_from_stonecutting、stone_stairs_from_stonecutting
		c.knows(new StonecutterRecipe(show, Ingredient.of(Items.STONE), new ItemStackTemplate(Items.STONE_SLAB, 2)),
			new StonecutterRecipe(show, Ingredient.of(Items.STONE), new ItemStackTemplate(Items.STONE_BRICKS)),
			new StonecutterRecipe(show, Ingredient.of(Items.STONE), new ItemStackTemplate(Items.STONE_STAIRS)));
		c.give(0, Items.STONE, 10);
		c.ticksPerBlock = 5;
		StonecutTask task = new StonecutTask(h.kit, CUTTER, Items.STONE, Items.STONE_BRICKS, 1, 10);
		assertTrue(h.start(task).isOk());
		for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		Event done = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=stonecut item=stone_bricks input=stone cuts=10/10 cutter=3,64,0 result=stone_bricks:10 consumed=stone:10 "),
			done.text());
		// 放進整疊石頭，按第二個選項(石磚)，等伺服器算出產物，Shift 點一下：客戶端只切得到一個，其餘由伺服器接著切
		assertEquals(List.of("t1 use stone on 3, 64, 0 west", "t7 click slot 29 button 0 PICKUP", "t7 click slot 0 button 0 PICKUP",
			"t10 button 1", "t13 click slot 1 button 0 QUICK_MOVE", "t17 close"), c.sent);
		assertEquals(10, c.count(Items.STONE_BRICKS));
		assertEquals(0, c.count(Items.STONE));
	}

	@Test
	void aPauseRightAfterTheTakeIsSettledFromTheInventoryWhenItReopens() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
		c.stonecutter(CUTTER);
		Recipe.CommonInfo show = new Recipe.CommonInfo(true);
		c.knows(new StonecutterRecipe(show, Ingredient.of(Items.STONE), new ItemStackTemplate(Items.STONE_SLAB, 2)),
			new StonecutterRecipe(show, Ingredient.of(Items.STONE), new ItemStackTemplate(Items.STONE_BRICKS)),
			new StonecutterRecipe(show, Ingredient.of(Items.STONE), new ItemStackTemplate(Items.STONE_STAIRS)));
		c.give(0, Items.STONE, 10);
		c.ticksPerBlock = 5;
		// Shift 點產物格(t13)的下一個 tick 反射接手(例如吃東西)，二十個 tick 後還回來
		c.eachTick(() -> {
			if (h.tick == 14) h.reflexBegins(Channel.ALL);
			if (h.tick == 34) h.reflexEnds();
		});
		StonecutTask task = new StonecutTask(h.kit, CUTTER, Items.STONE, Items.STONE_BRICKS, 1, 10);
		assertTrue(h.start(task).isOk());
		for (int i = 0; i < 300 && (h.tick < 40 || h.runner.hasActiveTask()); i++) h.tick();

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		Event done = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		// 暫停時關畫面(t14)，伺服器早已切完；恢復後重開(t34)，照取出前後的石頭與石磚數量算出切了十次，不再切
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=stonecut item=stone_bricks input=stone cuts=10/10 cutter=3,64,0 result=stone_bricks:10 consumed=stone:10 "),
			done.text());
		assertEquals(List.of("t1 use stone on 3, 64, 0 west", "t7 click slot 29 button 0 PICKUP", "t7 click slot 0 button 0 PICKUP", "t10 button 1",
			"t13 click slot 1 button 0 QUICK_MOVE", "t14 close", "t34 use air on 3, 64, 0 west", "t41 close"), c.sent);
		assertEquals(10, c.count(Items.STONE_BRICKS));
		assertEquals(0, c.count(Items.STONE));
	}

	/**
	 * 只切一塊：客戶端預測切那一下就把材料格清空，任務等到材料格空了就計數、再一個 tick 關畫面，早於伺服器處理取產物。
	 * 伺服器把取產物那一下彈回時伺服器那份背包是一塊石頭、沒有石磚；任務現在照預測回報 {@code result=stone_bricks}，
	 * 是 docs/REVIEW.md R157，這裡不驗回報與客戶端背包。
	 */
	@Test
	void cuttingOneWhoseTakeTheServerBouncesLeavesTheStoneOnTheServer() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
		c.stonecutter(CUTTER);
		Recipe.CommonInfo show = new Recipe.CommonInfo(true);
		c.knows(new StonecutterRecipe(show, Ingredient.of(Items.STONE), new ItemStackTemplate(Items.STONE_SLAB, 2)),
			new StonecutterRecipe(show, Ingredient.of(Items.STONE), new ItemStackTemplate(Items.STONE_BRICKS)),
			new StonecutterRecipe(show, Ingredient.of(Items.STONE), new ItemStackTemplate(Items.STONE_STAIRS)));
		c.give(0, Items.STONE, 1);
		c.ticksPerBlock = 5;
		// 按下選項之後的點擊(取產物)伺服器不接受
		c.eachTick(() -> c.bounceClicks = c.sent.stream().anyMatch(op -> op.endsWith(" button 1")));
		StonecutTask task = new StonecutTask(h.kit, CUTTER, Items.STONE, Items.STONE_BRICKS, 1, 1);
		assertTrue(h.start(task).isOk());
		for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();
		h.ticks(c.serverDelay);

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		assertEquals(1, c.serverCount(Items.STONE));
		assertEquals(0, c.serverCount(Items.STONE_BRICKS));
	}
}
