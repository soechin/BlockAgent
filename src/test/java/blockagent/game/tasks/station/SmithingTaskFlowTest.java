package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.SmithingTransformRecipe;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link SmithingTask} 不進遊戲從開工跑到結案：石地上一座鍛造台，產物由伺服器照原版的鍛造配方算(見 {@link FakeClient#smithingTable})。
 * <p>
 * 這裡驗三格依序放料、取產物的順序與升級後的回報。沒有紋飾配方要的登錄表；
 * 預覽、紋飾、真的保留附魔與耐久、工具層的開工前檢查由遊戲情境({@code smithing_trim}、{@code smithing_netherite}、{@code smithing_missing})守。
 */
class SmithingTaskFlowTest {
	private static final BlockPos TABLE = new BlockPos(3, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void upgradesADiamondSwordToNetherite() {
		Forge f = new Forge();
		f.c.give(0, Items.DIAMOND_SWORD, 1);
		f.c.give(1, Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE, 1);
		f.c.give(2, Items.NETHERITE_INGOT, 1);

		Event done = f.run(new SmithingTask(f.h.kit, SmithingTask.Mode.APPLY, TABLE, Items.DIAMOND_SWORD, null,
			Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE, Items.NETHERITE_INGOT, false, null));

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=smithing action=apply item=diamond_sword pos=3,64,0 before=\"diamond_sword[dur=1561/1561]\" "
			+ "result=\"netherite_sword[dur=2031/2031]\" ench_kept=true damage_kept=true consumed=netherite_upgrade_smithing_template,netherite_ingot "), done.text());
		// 樣板、底材、材料依序放進三格，等伺服器算出產物再 Shift 取出
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t7 click slot 32 button 0 PICKUP", "t7 click slot 0 button 0 PICKUP",
			"t7 click slot 31 button 0 PICKUP", "t7 click slot 1 button 0 PICKUP", "t7 click slot 33 button 0 PICKUP", "t7 click slot 2 button 0 PICKUP",
			"t10 click slot 3 button 0 QUICK_MOVE", "t12 close"), f.c.sent);
		assertEquals(1, f.c.count(Items.NETHERITE_SWORD));
		assertEquals(0, f.c.count(Items.DIAMOND_SWORD));
		assertEquals(0, f.c.count(Items.NETHERITE_INGOT));
	}

	/**
	 * 放料照常，伺服器把取產物那一下彈回：伺服器那份背包還是鑽石劍，沒有獄髓劍。任務現在照預測回報升級成功、{@code consumed=…}，
	 * 是 docs/KNOWN_ISSUES.md R157，這裡不驗回報與客戶端背包。
	 */
	@Test
	void aTakeTheServerBouncesLeavesTheDiamondSwordOnTheServer() {
		Forge f = new Forge();
		f.c.give(0, Items.DIAMOND_SWORD, 1);
		f.c.give(1, Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE, 1);
		f.c.give(2, Items.NETHERITE_INGOT, 1);
		// 前七下是開台與放料，之後的點擊(取產物)伺服器不接受
		f.c.eachTick(() -> f.c.bounceClicks = f.c.sent.size() >= 7);

		f.run(new SmithingTask(f.h.kit, SmithingTask.Mode.APPLY, TABLE, Items.DIAMOND_SWORD, null,
			Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE, Items.NETHERITE_INGOT, false, null));
		f.h.ticks(f.c.serverDelay);

		assertEquals(1, f.c.serverCount(Items.DIAMOND_SWORD));
		assertEquals(0, f.c.serverCount(Items.NETHERITE_SWORD));
	}

	/** 石地上一座鍛造台，伺服器認得原版的 netherite_sword_smithing。 */
	private static final class Forge {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);

		Forge() {
			c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
			c.smithingTable(TABLE);
			c.knows(new SmithingTransformRecipe(new Recipe.CommonInfo(true), Optional.of(Ingredient.of(Items.NETHERITE_UPGRADE_SMITHING_TEMPLATE)),
				Ingredient.of(Items.DIAMOND_SWORD), Optional.of(Ingredient.of(Items.NETHERITE_INGOT)), new ItemStackTemplate(Items.NETHERITE_SWORD)));
			c.ticksPerBlock = 5;
		}

		Event run(SmithingTask task) {
			assertTrue(h.start(task).isOk());
			for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
			return h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		}
	}
}
