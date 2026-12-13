package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.core.result.ToolResult;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WritableBookContent;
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
 * <p>
 * 這裡驗照原版字寬分頁、換頁丟掉空白、只送一個封包、開工前檢查、書不在快捷列先換進來、有空白與寫過的書時挑哪一本(接著寫時舊頁留著)、
 * 伺服器沒把書同步回來就逾時。伺服器收下與背包同步在同一刻，不做文字過濾；
 * 書名過長、明確換頁、伺服器上的作者由遊戲情境 {@code write_sign_and_book} 守。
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

	/** 背包裡沒有書與羽毛筆：開工前就回缺材料，什麼都不送。 */
	@Test
	void noWritableBookIsRefusedBeforeStarting() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 4, 4, 63, Blocks.STONE);
		c.give(3, Items.BOOK, 1);

		ToolResult r = WriteBookTask.start(h.kit, h.runner, c.mc, "Iron vein", "Notes", false, false);

		assertTrue(r.text().startsWith("ERR MISSING_MATERIALS need=writable_book | no writable_book in inventory | "), r.text());
		assertFalse(h.runner.hasActiveTask());
		assertEquals(List.of(), c.sent);
	}

	/** 分頁後超過一本書的 100 頁：開工前就回放不下，書不變、什麼都不送。 */
	@Test
	void textLongerThanOneBookIsRefusedBeforeStarting() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 4, 4, 63, Blocks.STONE);
		c.give(3, Items.WRITABLE_BOOK, 1);

		// 每段後面單獨一行 --- 強制換頁，101 段就是 101 頁
		ToolResult r = WriteBookTask.start(h.kit, h.runner, c.mc, "Iron vein\n---\n".repeat(101), null, false, false);

		assertTrue(r.text().startsWith("ERR INVALID_ARGUMENT pages=101 max=100 | text does not fit in one book | "), r.text());
		assertFalse(h.runner.hasActiveTask());
		assertEquals(List.of(), c.sent);
		assertEquals(Items.WRITABLE_BOOK, c.player.getInventory().getItem(3).getItem());
	}

	/** 沒有內文也沒有書名：沒有東西可寫，開工前就回文字是空的，什麼都不送。 */
	@Test
	void noTextAndNoTitleIsRefusedBeforeStarting() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 4, 4, 63, Blocks.STONE);
		c.give(3, Items.WRITABLE_BOOK, 1);

		ToolResult r = WriteBookTask.start(h.kit, h.runner, c.mc, "", null, false, false);

		assertTrue(r.text().startsWith("ERR INVALID_ARGUMENT | text is empty | "), r.text());
		assertFalse(h.runner.hasActiveTask());
		assertEquals(List.of(), c.sent);
	}

	/** 書在背包裡、不在快捷列：伺服器只收快捷列與副手的書，先換到快捷列再送，送的是換過去的那一格。 */
	@Test
	void aBookOutsideTheHotbarIsSwappedInBeforeSending() {
		Desk d = new Desk();
		d.c.give(20, Items.WRITABLE_BOOK, 1);

		Event done = d.write("Iron vein", null, false);

		assertEquals("task_done", done.type(), done.text());
		assertEquals(List.of("t1 click slot 20 button 0 SWAP", "t1 edit_book slot 0 pages 1"), d.c.sent);
		assertEquals(Items.WRITABLE_BOOK, d.c.player.getInventory().getItem(0).getItem());
		assertEquals(List.of("Iron vein"), d.c.player.getInventory().getItem(0).get(DataComponents.WRITABLE_BOOK_CONTENT).getPages(false).toList());
	}

	/** 有一本寫過的與一本空白的：不是接著寫就挑空白的那本，寫過的不動。 */
	@Test
	void aBlankBookIsPickedOverAWrittenOne() {
		Desk d = new Desk();
		d.c.give(1, Items.WRITABLE_BOOK, 1);
		d.c.player.getInventory().getItem(1).set(DataComponents.WRITABLE_BOOK_CONTENT,
			new WritableBookContent(List.of(Filterable.passThrough("Old notes"))));
		d.c.give(5, Items.WRITABLE_BOOK, 1);

		Event done = d.write("Iron vein", null, false);

		assertEquals("task_done", done.type(), done.text());
		assertEquals(List.of("t1 edit_book slot 5 pages 1"), d.c.sent);
		assertEquals(List.of("Old notes"), d.c.player.getInventory().getItem(1).get(DataComponents.WRITABLE_BOOK_CONTENT).getPages(false).toList());
	}

	/** 同上，但是接著寫：挑寫過的那本，舊的頁面留著、新的接在後面。 */
	@Test
	void appendingPicksTheWrittenBookAndKeepsItsPages() {
		Desk d = new Desk();
		d.c.give(1, Items.WRITABLE_BOOK, 1);
		d.c.give(5, Items.WRITABLE_BOOK, 1);
		d.c.player.getInventory().getItem(5).set(DataComponents.WRITABLE_BOOK_CONTENT,
			new WritableBookContent(List.of(Filterable.passThrough("Old notes"))));

		Event done = d.write("Iron vein", null, true);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" pages=2 chars=9 "), done.text());
		assertEquals(List.of("t1 edit_book slot 5 pages 2"), d.c.sent);
		assertEquals(List.of("Old notes", "Iron vein"), d.c.player.getInventory().getItem(5).get(DataComponents.WRITABLE_BOOK_CONTENT).getPages(false).toList());
		assertTrue(d.c.player.getInventory().getItem(1).get(DataComponents.WRITABLE_BOOK_CONTENT).pages().isEmpty(), "空白的那本不動");
	}

	/** 伺服器一直沒把改好的書同步回來(來回超過 2 秒)：等滿 {@code TEXT_SAVED}(40 tick)以逾時結案，不重送。 */
	@Test
	void aBookTheServerNeverConfirmsTimesOut() {
		Desk d = new Desk();
		d.c.give(3, Items.WRITABLE_BOOK, 1);
		d.c.serverDelay = 100;

		Event failed = d.write("Iron vein", "Notes", false);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("code=TIMEOUT"), failed.text());
		assertTrue(failed.text().contains("| the server did not confirm the book | hint=check the book with use_item"), failed.text());
		assertEquals(List.of("t1 edit_book slot 3 pages 1 sign Notes"), d.c.sent, "只送一次");
		assertEquals(41, d.h.tick, "第 1 tick 送出，等 40 tick");
	}

	private static final class Desk {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);

		Desk() {
			c.floor(-4, -4, 4, 4, 63, Blocks.STONE);
		}

		Event write(String text, String title, boolean append) {
			assertTrue(WriteBookTask.start(h.kit, h.runner, c.mc, text, title, append, false).isOk());
			for (int i = 0; i < 200 && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), "sent=" + c.sent);
			return h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		}
	}
}
