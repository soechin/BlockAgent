package blockagent.game.tasks.station;

import blockagent.core.Event;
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
 * 這裡驗放料、選切法、一次 Shift 切完整批的順序。伺服器的切法直接改共用的畫面；從背包放切石機、一切二、
 * 超過一組分批、成品只放得下一部分時停下、暫停後對帳由遊戲情境({@code stonecut_full_result} 等)守。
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
}
