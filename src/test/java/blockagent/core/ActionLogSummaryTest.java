package blockagent.core;


import blockagent.core.items.BookReader;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ActionLogSummaryTest {
	@Test
	void preservesImmediateReturnValuesAndErrorDetails() {
		String eq = ActionLogSummary.formatToolCall("equip", true,
			"OK equipped item=iron_sword slot=mainhand match=sharpness:2", null, null, null);
		assertEquals("OK equipped item=iron_sword slot=mainhand match=sharpness:2", eq);

		String shoot = ActionLogSummary.formatToolCall("shoot", true,
			"OK started task=shoot target=end_crystal id=42 dist=38.5 arc=high",
			"[EVENTS]\n[PROMPT] task_done: task=shoot shots=1",
			"via=task_wait tool=shoot count=1 types=task_done:1 dropped=0", null);
		assertTrue(shoot.contains("target=end_crystal id=42 dist=38.5 arc=high"), shoot);
		assertTrue(shoot.contains("wait_events(via=task_wait tool=shoot count=1 types=task_done:1 dropped=0)"), shoot);
		assertFalse(shoot.contains("[EVENTS]"), shoot);

		String err = ActionLogSummary.formatToolCall("place_block", false,
			"ERR TIMEOUT item=cobblestone pos=10,64,20 | no server confirmation for the placement | hint=inspect_area to check",
			null, null, "confirm_sent=100 confirm_recv=200 confirm_outcome=timeout expected=cobblestone");
		assertTrue(err.contains("pos=10,64,20"), err);
		assertTrue(err.contains("hint=inspect_area to check"), err);
		assertTrue(err.contains("confirm_sent=100 confirm_recv=200 confirm_outcome=timeout expected=cobblestone"), err);
	}

	@Test
	void summarizesReadOnlyOutputsWithoutLeakingPlayerOrBookText() {
		String surroundings = """
			under=grass_block light=15 terrain=surface y=64 face=north
			biome=plains nearby=forest:32:birch_forest
			time=day dusk_in=5min weather=clear
			blocks r=16
			- log n=4 nearest=oak_log pos=10,64,12 dist=5.0 dir=N owner=natural
			- sign block=oak_sign pos=12,64,12 dist=6.0 dir=E owner=other front="SECRET_SIGN_FRONT" back="SECRET_SIGN_BACK"
			mobs
			- hostile zombie id=101 pos=14,64,12 dist=8.0 dir=E
			- dragon id=200 hp=200/200 phase=circling pos=0,80,0
			- end_crystal id=201 pos=42,90,0 caged=true
			players=2 hint=get_players
			truncated=true hidden=3 | hint=detail=true lists more""";
		String s = ActionLogSummary.formatToolCall("get_surroundings", true, surroundings, null, null, null);
		assertTrue(s.contains("terrain=surface"), s);
		assertTrue(s.contains("biome=plains"), s);
		assertTrue(s.contains("blocks=2(log,sign)"), s);
		assertTrue(s.contains("mobs=1(hostile:zombie)"), s);
		assertTrue(s.contains("dragon=true"), s);
		assertTrue(s.contains("end_crystals=1"), s);
		assertTrue(s.contains("players=2"), s);
		assertTrue(s.contains("truncated=true hidden=3"), s);
		assertFalse(s.contains("SECRET_SIGN_FRONT"), s);
		assertFalse(s.contains("SECRET_SIGN_BACK"), s);

		String chat = "- 10:00:00 Ming=\"秘密聊天內容\"\n- 10:00:01 Amy=\"另一句\"";
		String cs = ActionLogSummary.formatToolCall("get_chat", true, chat, null, null, null);
		assertTrue(cs.startsWith("lines=2 chars="), cs);
		assertFalse(cs.contains("秘密聊天內容"), cs);
		assertFalse(cs.contains("Ming"), cs);

		String players = "- player=Alice pos=1,64,2 dist=3.0 dir=N hand=diamond_sword activity=idle\ntruncated=true | hint=output truncated";
		String ps = ActionLogSummary.formatToolCall("get_players", true, players, null, null, null);
		assertTrue(ps.startsWith("players=1 truncated=true chars="), ps);
		assertFalse(ps.contains("Alice"), ps);

		String bookRead = "OK read item=written_book title=\"私密日記\" author=Alice pages=3 page=2 next_page=3 truncated=true text=\"不該落盤的書本正文\"";
		String bs = ActionLogSummary.formatToolCall("use_item", true, bookRead, null, null, null);
		assertTrue(bs.contains("OK read item=written_book pages=3 page=2 next_page=3 truncated=true chars="), bs);
		assertFalse(bs.contains("私密日記"), bs);
		assertFalse(bs.contains("Alice"), bs);
		assertFalse(bs.contains("不該落盤的書本正文"), bs);

		BookReader.BookView view = new BookReader.BookView("日記", "Bob", 4, 1, 2, true, "機密內容");
		String lecternSummary = ActionLogSummary.bookSummary("written_book", view);
		assertEquals("item=written_book pages=4 next_page=2 truncated=true chars=4", lecternSummary);
		assertFalse(lecternSummary.contains("日記") || lecternSummary.contains("Bob") || lecternSummary.contains("機密內容"));
	}

	@Test
	void summarizesFindBlocksInspectAreaAndDryRunWithTruncation() {
		String findOut = """
			type=iron_ore found=3
			- iron_ore pos=10,20,30 dist=5.0 dir=N owner=natural
			- iron_ore pos=11,20,30 dist=6.0 dir=N owner=natural
			not_found=diamond_ore radius=48""";
		String fs = ActionLogSummary.formatToolCall("find_blocks", true, findOut, null, null, null);
		assertTrue(fs.contains("found=iron_ore:3@10,20,30"), fs);
		assertTrue(fs.contains("not_found=diamond_ore"), fs);
		assertTrue(fs.contains("truncated=false"), fs);

		String inspectBlocks = """
			from=0,64,0 to=3,64,3 dim=overworld volume=16 loaded=16
			- 0,64,0 oak_sign owner=other front="SIGN_SECRET"
			- 1,64,0 stone owner=natural
			next_offset=2""";
		String is = ActionLogSummary.formatToolCall("inspect_area", true, inspectBlocks, null, null, null);
		assertTrue(is.contains("volume=16 loaded=16"), is);
		assertTrue(is.contains("shown=2 truncated=true next_offset=2"), is);
		assertFalse(is.contains("SIGN_SECRET"), is);

		String dryRun = """
			DRY_RUN design=wall method=baritone existing=2 buildable=10 blocked=1
			work place=10
			layer y=64 existing=2 buildable=10 occupied=1
			missing=cobblestone:4
			- 5,64,5 block=oak_planks why=protected
			next_offset=32""";
		String ds = ActionLogSummary.formatToolCall("build_wall", true, dryRun, null, null, null);
		assertTrue(ds.contains("DRY_RUN design=wall method=baritone existing=2 buildable=10 blocked=1"), ds);
		assertTrue(ds.contains("work place=10 missing=cobblestone:4 truncated=true next_offset=32"), ds);
	}

	@Test
	void summarizesEventDeliveryAndWaitEventsWithoutChatBodies() {
		Event e1 = new Event(10, "task_done", Event.Level.PROMPT, "task=mine mined=8/8", null, 100);
		Event e2 = new Event(11, "chat", Event.Level.BATCH, "Ming=\"不要寫進紀錄\"", "chat", 101);
		Event e3 = new Event(12, "chat", Event.Level.BATCH, "Amy=\"這句也不要\"", "chat", 102);
		var delivery = new EventQueue.Delivery(List.of(e1, e2, e3), 2);
		String summary = ActionLogSummary.formatEventDelivery("wait_events", "wait_events", delivery);
		assertEquals("via=wait_events tool=wait_events count=3 types=task_done:1,chat:2 dropped=2", summary);
		assertFalse(summary.contains("不要寫進紀錄"), summary);

		String waitRes = ActionLogSummary.formatToolCall("wait_events", true,
			"[EVENTS]\n[BATCH] chat(2): Ming=\"不要寫進紀錄\"\nWAIT task_running task=mine mined=4/8 | hint=task still running",
			null, summary, null);
		assertTrue(waitRes.contains("OK events via=wait_events tool=wait_events count=3 types=task_done:1,chat:2 dropped=2"), waitRes);
		assertTrue(waitRes.contains("WAIT task_running task=mine mined=4/8"), waitRes);
		assertFalse(waitRes.contains("不要寫進紀錄"), waitRes);
	}

	@Test
	void redactsSignAndBookTextFromLoggedArgs() {
		var args = new com.google.gson.JsonObject();
		args.addProperty("text", "給小明：鐵礦在左邊");
		args.addProperty("title", "日記");
		args.addProperty("append", true);
		var book = ActionLogSummary.redactWrittenText("write_book", args);
		assertEquals("<9 chars>", book.get("text").getAsString());
		assertEquals("<2 chars>", book.get("title").getAsString());
		assertTrue(book.get("append").getAsBoolean());
		assertEquals("給小明：鐵礦在左邊", args.get("text").getAsString(), "呼叫端的參數不能被改到");

		var sign = ActionLogSummary.redactWrittenText("write_sign", args);
		assertEquals("<9 chars>", sign.get("text").getAsString());
		assertEquals("日記", sign.get("title").getAsString(), "write_sign 沒有 title 參數，不必遮");
		assertSame(args, ActionLogSummary.redactWrittenText("say", args), "其他工具原樣記錄");
	}
}
