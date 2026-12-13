package blockagent.game.tasks.station;

import blockagent.core.Event;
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
 * 真正的 {@link AnvilTask} 與 {@link GrindstoneTask} 不進遊戲從開工跑到結案：石地上一座鐵砧與一座砂輪，
 * 產物與花費照原版畫面在客戶端算(見 {@link FakeClient#anvil}、{@link FakeClient#grindstone})。
 * <p>
 * 這裡驗放料、取產物、關畫面的順序，以及等級不夠時材料收回。客戶端與伺服器共用同一個畫面，鐵砧不會碎、砂輪沒有經驗，
 * 不能頂替遊戲情境 {@code anvil}、{@code grindstone}(真的容器同步、合書、太貴拒絕、拆附魔得經驗)。
 */
class AnvilAndGrindstoneFlowTest {
	private static final BlockPos ANVIL = new BlockPos(3, 64, 0);
	private static final BlockPos GRINDSTONE = new BlockPos(3, 64, 2);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void repairsAndRenamesASwordWithIronAtTheAnvil() {
		Shop s = new Shop();
		s.c.give(0, worn(Items.IRON_SWORD, 200));
		s.c.give(1, Items.IRON_INGOT, 4);
		s.c.player.experienceLevel = 5;

		Event done = s.run(new AnvilTask(s.h.kit, AnvilTask.Mode.APPLY, ANVIL, Items.IRON_SWORD, null, Items.IRON_INGOT, null, "Edge", null));

		// 一個鐵錠補四分之一耐久(原版 AnvilMenu.createResult)：200 點磨損要四個，花費 4 級加改名 1 級
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=anvil action=apply pos=3,64,0 result=\"iron_sword[dur=250/250;name=\\\"Edge\\\"]\" cost=5 level=0 "), done.text());
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t7 click slot 30 button 0 PICKUP", "t7 click slot 0 button 0 PICKUP",
			"t7 click slot 31 button 0 PICKUP", "t7 click slot 1 button 0 PICKUP", "t10 click slot 2 button 0 QUICK_MOVE", "t12 close"), s.c.sent);
		assertEquals(0, s.c.count(Items.IRON_INGOT));
		assertEquals(0, s.c.player.experienceLevel);
	}

	@Test
	void aRepairItCannotAffordIsReportedAndTheSwordComesBack() {
		Shop s = new Shop();
		s.c.give(0, worn(Items.IRON_SWORD, 200));
		s.c.give(1, Items.IRON_INGOT, 4);
		s.c.player.experienceLevel = 3;

		Event done = s.run(new AnvilTask(s.h.kit, AnvilTask.Mode.APPLY, ANVIL, Items.IRON_SWORD, null, Items.IRON_INGOT, null, null, null));

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("code=MISSING_MATERIALS "), done.text());
		assertTrue(done.text().contains("need_level=4 have_level=3 | not enough experience levels"), done.text());
		// 放進去的劍與鐵錠收回背包
		assertEquals(1, s.c.count(Items.IRON_SWORD));
		assertEquals(4, s.c.count(Items.IRON_INGOT));
		assertEquals(3, s.c.player.experienceLevel);
	}

	@Test
	void mergesTwoWornSwordsAtTheGrindstone() {
		Shop s = new Shop();
		s.c.give(0, worn(Items.IRON_SWORD, 200));
		s.c.give(1, worn(Items.IRON_SWORD, 150));

		Event done = s.run(new GrindstoneTask(s.h.kit, GRINDSTONE, Items.IRON_SWORD, null, Items.IRON_SWORD, null, null));

		// 兩把的剩餘耐久相加再加上限的 5%(原版 GrindstoneMenu.mergeItems)：50 + 100 + 12
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=grindstone pos=3,64,2 item=iron_sword result=\"iron_sword[dur=162/250]\" level=0 xp_gained=0 "), done.text());
		assertEquals(List.of("t1 use air on 3, 64, 2 west", "t7 click slot 30 button 0 PICKUP", "t7 click slot 0 button 0 PICKUP",
			"t7 click slot 31 button 0 PICKUP", "t7 click slot 1 button 0 PICKUP", "t9 click slot 2 button 0 QUICK_MOVE", "t10 close"), s.c.sent);
		assertEquals(1, s.c.count(Items.IRON_SWORD));
	}

	private static ItemStack worn(net.minecraft.world.item.Item item, int damage) {
		ItemStack stack = new ItemStack(item);
		stack.setDamageValue(damage);
		return stack;
	}

	/** 石地上一座鐵砧、一座砂輪，玩家站在西邊。 */
	private static final class Shop {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);

		Shop() {
			c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
			c.anvil(ANVIL);
			c.grindstone(GRINDSTONE);
			c.ticksPerBlock = 5;
		}

		Event run(blockagent.game.tasks.Task task) {
			assertTrue(h.start(task).isOk());
			for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
			return h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		}
	}
}
