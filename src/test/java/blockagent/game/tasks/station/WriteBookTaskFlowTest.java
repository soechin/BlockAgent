package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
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
 * 真正的 {@link WriteBookTask} 不進遊戲從事前檢查跑到結案：分頁用原版字型的字寬(見 {@code FakeFont})，
 * 伺服器收到書本編輯封包才改書(見 {@code FakeWriting})。
 */
class WriteBookTaskFlowTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void writesALongNoteOverTwoPagesAndSignsIt() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 4, 4, 63, Blocks.STONE);
		c.give(3, Items.WRITABLE_BOOK, 1);
		String note = "Iron vein at 120,16,-40. ";

		assertTrue(WriteBookTask.start(h.kit, h.runner, c.mc, note.repeat(20), "Notes", false, false).isOk());
		for (int i = 0; i < 100 && h.runner.hasActiveTask(); i++) h.tick();

		assertFalse(h.runner.hasActiveTask(), "sent=" + c.sent);
		Event done = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" item=written_book pages=2 chars=498 signed=true author=test "), done.text());
		// 書就在快捷列，一次送出全部頁面與書名；伺服器換成成書後才結案
		assertEquals(List.of("t1 edit_book slot 3 pages 2 sign Notes"), c.sent);
		var content = c.player.getInventory().getItem(3).get(DataComponents.WRITTEN_BOOK_CONTENT);
		assertEquals("Notes", content.title().raw());
		// 第一頁排滿 14 行(原版書頁 114×126 像素、行高 9)，換頁處的空白不留
		var pages = content.getPages(false).stream().map(Component::getString).toList();
		assertEquals(note.repeat(10) + "Iron vein", pages.get(0));
		assertEquals("at 120,16,-40. " + note.repeat(9).strip(), pages.get(1));
	}
}
