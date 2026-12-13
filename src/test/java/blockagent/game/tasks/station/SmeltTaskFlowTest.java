package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.core.items.Recipes.FurnaceKind;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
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
 * 真正的 {@link SmeltTask} 不進遊戲從開工跑到結案：石地上一座熔爐，玩家背包裡有生鐵與煤炭。
 * 世界、玩家、熔爐畫面與伺服器的回應由 {@link FakeClient} 提供(熔爐不會自己燒)，其餘都是正式程式。
 * <p>
 * 這裡驗放原料與剛好夠的燃料、收成品的點擊順序、回報實際拿到的經驗。熔爐不會自己燒(爐裡的燃料格不驗)，
 * 經驗由測試在產物被取走時給({@link FakeClient#awardXp})；多座熔爐、高爐與煙燻爐優先、從背包放熔爐、暫停後重開、真的燒與經驗由遊戲情境({@code smelt_resume_after_pause} 等)守。
 */
class SmeltTaskFlowTest {
	private static final BlockPos FURNACE = new BlockPos(3, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void putsTheOreAndJustEnoughFuelInAndLeaves() {
		Kitchen k = new Kitchen();
		k.c.give(0, Items.RAW_IRON, 8);
		k.c.give(1, Items.COAL, 3);
		SmeltTask task = new SmeltTask(k.h.kit, Items.RAW_IRON, Items.IRON_INGOT, 8, Items.COAL, List.of(FURNACE), List.of(FurnaceKind.FURNACE), null);

		Event done = k.run(task);

		// 一塊煤燒 1600 tick、一個生鐵 200 tick(原版 FuelValues 與 SmeltingRecipe)：八個生鐵只放一塊煤
		assertTrue(done.text().startsWith("task=smelt input=raw_iron placed=raw_iron:8 fuel=coal:1 ready_in=80s furnaces=1 "), done.text());
		// 一次右鍵開爐，原料整疊放進原料格，煤炭用右鍵一次放一塊，關爐
		assertEquals(List.of("t1 use raw_iron on 3, 64, 0 west", "t7 click slot 30 button 0 PICKUP", "t7 click slot 0 button 0 PICKUP",
			"t7 click slot 31 button 0 PICKUP", "t7 click slot 1 button 1 PICKUP", "t7 click slot 31 button 0 PICKUP", "t7 close"), k.c.sent);
		// 爐子不會自己燒(原版放進去那一刻就把煤點著、燃料格變空)：爐裡剩多少不驗，背包留下兩塊
		assertEquals(8, k.furnace.slots().getItem(0).getCount());
		assertEquals(2, k.c.count(Items.COAL));
		assertEquals(0, k.c.count(Items.RAW_IRON));
	}

	@Test
	void takeCollectsTheIngotsAndReportsWhatIsStillCooking() {
		Kitchen k = new Kitchen();
		k.furnace.slots().setItem(0, new ItemStack(Items.RAW_IRON, 2));
		k.furnace.slots().setItem(1, new ItemStack(Items.COAL, 1));
		k.furnace.slots().setItem(2, new ItemStack(Items.IRON_INGOT, 6));
		// 產物被取走時伺服器給經驗(原版六個鐵錠 0.7 × 6 = 4.2，取 4；經驗球飛到身上才加，這裡直接加)
		boolean[] given = {false};
		k.c.eachTick(() -> {
			if (given[0] || !k.furnace.slots().getItem(2).isEmpty()) return;
			given[0] = true;
			k.c.awardXp(4);
		});

		Event done = k.run(new SmeltTask(k.h.kit, SmeltTask.Mode.TAKE, List.of(FURNACE), false));

		// 取完等經驗球吸收完才結案，回報的是實際拿到的經驗
		assertTrue(done.text().startsWith("task=smelt action=take pos=3,64,0 furnace=furnace took=iron_ingot:6 in=raw_iron:2 fuel=coal out=none lit=false xp=4 "),
			done.text());
		// 空手右鍵開爐，Shift 點產物格收進背包，關爐；還在燒的原料與燃料留著
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t7 click slot 2 button 0 QUICK_MOVE", "t7 close"), k.c.sent);
		assertEquals(6, k.c.count(Items.IRON_INGOT));
		assertEquals(2, k.furnace.slots().getItem(0).getCount());
		assertTrue(k.furnace.slots().getItem(2).isEmpty());
	}

	/** 石地上一座熔爐，玩家站在西邊三格。 */
	private static final class Kitchen {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		final FakeClient.Furnace furnace;

		Kitchen() {
			c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
			furnace = c.furnace(FURNACE);
			c.ticksPerBlock = 5;
		}

		Event run(SmeltTask task) {
			assertTrue(h.start(task).isOk());
			for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
			// 結案時最後幾下點擊還在路上：等伺服器收到再看爐子
			for (int i = 0; i < c.serverDelay; i++) h.tick();
			return h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		}
	}
}
