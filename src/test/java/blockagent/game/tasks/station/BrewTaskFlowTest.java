package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.crafting.BrewingRecipe;
import net.minecraft.world.item.crafting.PotionIngredient;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link BrewTask} 不進遊戲從開工跑到結案：石地上一座釀造台，伺服器那側照原版每個 tick 釀(見 {@link FakeClient#brewingStand})。
 * <p>
 * 這裡驗補燃料、放瓶子與藥材、釀好取出的順序，沒有燃料與瓶子不夠時結案，不能頂替遊戲情境 {@code brew}
 * (從背包放釀造台、兩步釀到抗火、list 與 take、工具層的開工前檢查)。
 */
class BrewTaskFlowTest {
	private static final BlockPos STAND = new BlockPos(3, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void brewsThreeAwkwardPotionsFromWaterAndNetherWart() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
		c.brewingStand(STAND);
		// 原版的粗製藥水是水瓶加地獄疙瘩；這裡的配方不限瓶裡是哪種藥水(背包只有水瓶)
		c.knows(new BrewingRecipe(PotionIngredient.of(Items.POTION), PotionIngredient.of(Items.NETHER_WART),
			new ItemStackTemplate(Items.POTION, DataComponentPatch.builder().set(DataComponents.POTION_CONTENTS, new PotionContents(Potions.AWKWARD)).build())));
		for (int i = 0; i < 3; i++) c.give(i, water());
		c.give(3, Items.NETHER_WART, 1);
		c.give(4, Items.BLAZE_POWDER, 1);
		c.ticksPerBlock = 5;
		BrewTask task = new BrewTask(h.kit, STAND, Items.NETHER_WART, s -> s.is(Items.POTION), 3, null);
		assertTrue(h.start(task).isOk());
		for (int i = 0; i < 600 && h.runner.hasActiveTask(); i++) h.tick();

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		Event done = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" stand=3,64,0 brewed=\"potion[potion=awkward],potion[potion=awkward],potion[potion=awkward]\" fuel=19 "), done.text());
		// 先放烈焰粉，再放三個瓶子、藥材；點擊 t10 到伺服器，下一個 tick 花一次燃料開始釀，釀 400 tick 後三瓶一起變、同一個 tick 同步到客戶端，Shift 取出
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t7 click slot 36 button 0 PICKUP", "t7 click slot 4 button 0 PICKUP",
			"t7 click slot 32 button 0 PICKUP", "t7 click slot 0 button 0 PICKUP", "t7 click slot 33 button 0 PICKUP", "t7 click slot 1 button 0 PICKUP",
			"t7 click slot 34 button 0 PICKUP", "t7 click slot 2 button 0 PICKUP", "t7 click slot 35 button 0 PICKUP", "t7 click slot 3 button 0 PICKUP",
			"t411 click slot 0 button 0 QUICK_MOVE", "t411 click slot 1 button 0 QUICK_MOVE", "t411 click slot 2 button 0 QUICK_MOVE", "t412 close"), c.sent);
		assertEquals(3, c.count(Items.POTION));
		assertEquals(0, c.count(Items.NETHER_WART));
	}

	@Test
	void aStandWithNoFuelAndNoBlazePowderIsReported() {
		TaskHarness h = new TaskHarness();
		FakeClient c = lab(h);
		for (int i = 0; i < 3; i++) c.give(i, water());
		c.give(3, Items.NETHER_WART, 1);

		Event done = brew(h, c, 3);

		// 開了畫面看到燃料是 0、燃料格空、背包沒有烈焰粉：什麼都不放就關
		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("code=MISSING_MATERIALS action=brew pos=3,64,0 ingredient=nether_wart phase=fuel "), done.text());
		assertTrue(done.text().contains("| the brewing stand has no fuel and there is no blaze_powder in inventory |"), done.text());
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t7 close"), c.sent);
	}

	@Test
	void twoBottlesForThreeAreTakenBackAndReported() {
		TaskHarness h = new TaskHarness();
		FakeClient c = lab(h);
		for (int i = 0; i < 2; i++) c.give(i, water());
		c.give(3, Items.NETHER_WART, 1);
		c.give(4, Items.BLAZE_POWDER, 1);

		Event done = brew(h, c, 3);

		// 放了燃料與兩瓶，第三瓶沒有：兩瓶收回背包(燃料留在台上)，藥材不放
		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains(" phase=bottles "), done.text());
		assertTrue(done.text().contains("| could only put 2/3 bottles into the brewing stand |"), done.text());
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t7 click slot 36 button 0 PICKUP", "t7 click slot 4 button 0 PICKUP",
			"t7 click slot 32 button 0 PICKUP", "t7 click slot 0 button 0 PICKUP", "t7 click slot 33 button 0 PICKUP", "t7 click slot 1 button 0 PICKUP",
			"t7 click slot 0 button 0 QUICK_MOVE", "t7 click slot 1 button 0 QUICK_MOVE", "t7 close"), c.sent);
		assertEquals(2, c.count(Items.POTION));
		assertEquals(1, c.count(Items.NETHER_WART));
	}

	/** 石地上一座釀造台，伺服器認得粗製藥水的配方。 */
	private static FakeClient lab(TaskHarness h) {
		FakeClient c = new FakeClient(h);
		c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
		c.brewingStand(STAND);
		c.knows(new BrewingRecipe(PotionIngredient.of(Items.POTION), PotionIngredient.of(Items.NETHER_WART),
			new ItemStackTemplate(Items.POTION, DataComponentPatch.builder().set(DataComponents.POTION_CONTENTS, new PotionContents(Potions.AWKWARD)).build())));
		c.ticksPerBlock = 5;
		return c;
	}

	private static Event brew(TaskHarness h, FakeClient c, int bottles) {
		BrewTask task = new BrewTask(h.kit, STAND, Items.NETHER_WART, s -> s.is(Items.POTION), bottles, null);
		assertTrue(h.start(task).isOk());
		for (int i = 0; i < 600 && h.runner.hasActiveTask(); i++) h.tick();
		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		for (int i = 0; i < c.serverDelay; i++) h.tick();
		return h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
	}

	private static ItemStack water() {
		ItemStack bottle = new ItemStack(Items.POTION);
		bottle.set(DataComponents.POTION_CONTENTS, new PotionContents(Potions.WATER));
		return bottle;
	}

	/**
	 * 台上三瓶藥水，伺服器把取瓶的點擊彈回：瓶子留在台上，伺服器那份背包沒有。任務取完下一個 tick 就關畫面，
	 * 現在照預測回報 {@code took=potion,potion,potion}，客戶端背包也多了三瓶，是 docs/REVIEW.md R157，這裡不驗回報與客戶端背包。
	 */
	@Test
	void takingBottlesTheServerBouncesLeavesThemOnTheStand() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
		var stand = c.brewingStand(STAND);
		for (int i = 0; i < 3; i++) stand.setItem(i, new ItemStack(Items.POTION));
		c.ticksPerBlock = 5;
		c.bounceClicks = true;
		BrewTask task = new BrewTask(h.kit, BrewTask.Mode.TAKE, STAND);
		assertTrue(h.start(task).isOk());
		for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();
		h.ticks(c.serverDelay);

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		assertEquals(3, stand.countItem(Items.POTION));
		assertEquals(0, c.serverCount(Items.POTION));
	}
}
