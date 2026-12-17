package blockagent.game.tasks.station;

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
 * 真正的 {@link EnchantTask} 不進遊戲從開工跑到結案：石地上一座附魔台，選項與附魔由伺服器照原版算(見 {@link FakeClient#enchantingTable})。
 * <p>
 * 這裡驗預覽的選項、附魔的點擊順序、等級不夠時物品收回。選項與附魔在點擊到了伺服器時算好，同一個 tick 同步到客戶端(回程沒有延遲)；
 * 書櫃決定的上限與真的容器同步由遊戲情境 {@code enchant} 守。
 */
class EnchantTaskFlowTest {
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
	void previewsTheOffersThenEnchantsWithTheFirstOne() {
		Table t = new Table();
		t.c.give(0, Items.IRON_PICKAXE, 1);
		t.c.give(1, Items.LAPIS_LAZULI, 3);
		t.c.player.experienceLevel = 5;

		Event preview = t.run(new EnchantTask(t.h.kit, EnchantTask.Mode.PREVIEW, TABLE, Items.IRON_PICKAXE, null, 0, null));

		// 沒有書櫃：三個選項照原版 EnchantmentHelper.getEnchantmentCost 與種子 0 算
		assertEquals("task_done", preview.type(), preview.text());
		assertTrue(preview.text().startsWith("task=enchant action=preview pos=3,64,0 item=\"iron_pickaxe[dur=250/250]\" "
			+ "offers=\"1:lv2(lapis=1,clue=unbreaking:1);2:lv2(lapis=2,clue=efficiency:1);3:lv6(lapis=3,clue=unbreaking:1)\" max_level=6 have_level=5 "),
			preview.text());
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t7 click slot 29 button 0 PICKUP", "t7 click slot 0 button 0 PICKUP",
			"t10 click slot 0 button 0 QUICK_MOVE", "t11 close"), t.c.sent, "放上去等伺服器送來選項，讀完收回");
		t.c.sent.clear();

		Event apply = t.run(new EnchantTask(t.h.kit, EnchantTask.Mode.APPLY, TABLE, Items.IRON_PICKAXE, null, 1, null));

		// 選項 1 花 1 級與 1 顆青金石(原版 clickMenuButton)，附魔內容照同一個種子
		assertEquals("task_done", apply.type(), apply.text());
		assertTrue(apply.text().startsWith("task=enchant action=apply pos=3,64,0 option=1 "
			+ "result=\"iron_pickaxe[dur=250/250;ench=efficiency:1+unbreaking:1]\" level=4 lapis_left=2 "), apply.text());
		assertEquals(List.of("t12 use air on 3, 64, 0 west", "t18 click slot 37 button 0 PICKUP", "t18 click slot 0 button 0 PICKUP",
			"t18 click slot 30 button 0 PICKUP", "t18 click slot 1 button 1 PICKUP", "t18 click slot 30 button 0 PICKUP",
			"t21 button 0", "t24 click slot 0 button 0 QUICK_MOVE", "t25 close"), t.c.sent);
		assertEquals(4, t.c.player.experienceLevel);
	}

	@Test
	void anOptionAboveTheLevelIsRefusedAndTheItemsComeBack() {
		Table t = new Table();
		t.c.give(0, Items.IRON_PICKAXE, 1);
		t.c.give(1, Items.LAPIS_LAZULI, 3);
		t.c.player.experienceLevel = 5;

		Event failed = t.run(new EnchantTask(t.h.kit, EnchantTask.Mode.APPLY, TABLE, Items.IRON_PICKAXE, null, 3, null));

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=enchant code=MISSING_MATERIALS "), failed.text());
		assertTrue(failed.text().contains("need_level=6 have_level=5 | not enough experience levels"), failed.text());
		t.h.ticks(5);
		assertEquals(1, t.c.count(Items.IRON_PICKAXE), "鎬子收回背包");
		assertEquals(3, t.c.count(Items.LAPIS_LAZULI), "青金石收回背包");
		assertEquals(5, t.c.player.experienceLevel);
	}

	/**
	 * 按下選項的下一個 tick 反射接手(關畫面)、十個 tick 後交還，背包裡還有第二把鐵鎬：伺服器早已附魔第一把、扣了 1 級。
	 * 任務回來從頭放料，把已附魔的那把放上去，現在以「already enchanted」失敗結案，是 docs/KNOWN_ISSUES.md R158，這裡不驗回報，
	 * 只驗按鈕只按了一次、等級只扣一次。
	 */
	@Test
	void aTakeoverRightAfterTheButtonDoesNotEnchantTwice() {
		Table t = new Table();
		t.c.give(0, Items.IRON_PICKAXE, 1);
		t.c.give(1, Items.LAPIS_LAZULI, 3);
		t.c.give(2, Items.IRON_PICKAXE, 1);
		t.c.player.experienceLevel = 5;
		long[] pressed = {-1};
		t.c.eachTick(() -> {
			if (pressed[0] < 0 && t.c.sent.stream().anyMatch(op -> op.endsWith(" button 0") && !op.contains("click"))) pressed[0] = t.h.tick;
			if (pressed[0] >= 0 && t.h.tick == pressed[0] + 1) t.h.reflexBegins(blockagent.core.body.Channel.ALL);
			if (pressed[0] >= 0 && t.h.tick == pressed[0] + 11) t.h.reflexEnds();
		});

		t.run(new EnchantTask(t.h.kit, EnchantTask.Mode.APPLY, TABLE, Items.IRON_PICKAXE, null, 1, null));
		t.h.ticks(t.c.serverDelay);

		assertEquals(1, t.c.sent.stream().filter(op -> op.endsWith(" button 0") && !op.contains("click")).count(), t.c.sent.toString());
		assertEquals(4, t.c.player.experienceLevel);
	}

	private static final class Table {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);

		Table() {
			c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
			c.enchantingTable(TABLE);
			c.enchantmentSeed(0);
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
