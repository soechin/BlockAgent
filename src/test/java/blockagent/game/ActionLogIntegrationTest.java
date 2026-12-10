package blockagent.game;

import blockagent.Config;
import blockagent.core.Event;
import blockagent.core.EventQueue;
import blockagent.mcp.McpServer;
import blockagent.mcp.Schema;
import blockagent.mcp.ToolRegistry;
import blockagent.core.result.ToolResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ActionLogIntegrationTest {
	@TempDir
	Path tmp;

	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	private static List<JsonObject> readLog(ActionLog log) throws Exception {
		return Files.readAllLines(log.file()).stream()
			.map(l -> JsonParser.parseString(l).getAsJsonObject())
			.toList();
	}

	@Test
	void logsReadOnlyUnknownBadArgAndEventDeliveriesWithCorrelationIds() throws Exception {
		Agent a = new Agent(new Config(), tmp);
		a.log.open(tmp.resolve("logs"));
		try {
			// 透過真正 MCP HTTP 呼叫未知工具、參數錯誤、唯讀工具與事件送達
			String token = McpServer.newToken();
			try (McpServer server = new McpServer(a.tools, token, "test", "inst")) {
				int port = server.start(47750);
				URI uri = URI.create("http://127.0.0.1:" + port + "/mcp");
				HttpClient http = HttpClient.newHttpClient();
				String sid = init(http, uri, token);

				// 1. 未知工具：MCP 仍回 -32602，ActionLog 有 call_id、args 與錯誤訊息
				var unknown = rpc(http, uri, token, sid, 2, "tools/call", "{\"name\":\"ghost_tool\",\"arguments\":{\"k\":1}}");
				assertEquals(-32602, unknown.getAsJsonObject("error").get("code").getAsInt());

				// 2. 參數錯誤：ActionLog 記錄 call_id、args 與完整錯誤文字
				var badArg = rpc(http, uri, token, sid, 3, "tools/call", "{\"name\":\"set_reflex\",\"arguments\":{\"name\":\"nope\",\"enabled\":false}}");
				assertTrue(badArg.getAsJsonObject("result").get("isError").getAsBoolean());

				// 3. 寫入事件並經 response_suffix 送出：events_delivered 與工具列共用 call_id 與 event_ids，且不洩漏聊天文字
				long chatEventId = a.events.add(new Event("chat", Event.Level.BATCH, "Ming=\"不可寫入紀錄的聊天\"", "chat", System.currentTimeMillis()));
				long taskEventId = a.events.add("task_done", Event.Level.PROMPT, "task=mine mined=8/8");
				var readRes = rpc(http, uri, token, sid, 4, "tools/call", "{\"name\":\"list_reflexes\",\"arguments\":{}}");
				assertFalse(readRes.getAsJsonObject("result").get("isError").getAsBoolean());
				String mcpText = readRes.getAsJsonObject("result").getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
				assertTrue(mcpText.contains("task_done: task=mine mined=8/8"), mcpText);

				// 4. wait_events 送出事件並驗證不洩漏聊天
				long waitChatId = a.events.add(new Event("chat", Event.Level.URGENT, "Amy=\"第二段聊天\"", "chat", System.currentTimeMillis()));
				var waitRes = rpc(http, uri, token, sid, 5, "tools/call", "{\"name\":\"wait_events\",\"arguments\":{\"max_wait_sec\":1}}");
				assertFalse(waitRes.getAsJsonObject("result").get("isError").getAsBoolean());

				// 5. 佇列溢位丟棄事件也會寫 event_dropped 且不洩漏聊天
				for (int i = 0; i < EventQueue.CAPACITY + 2; i++) {
					a.events.add(new Event("chat", Event.Level.BATCH, "Player=\"spam_" + i + "\"", "chat", System.currentTimeMillis()));
				}
				a.events.drain();

				List<JsonObject> entries = readLog(a.log);
				String rawFile = Files.readString(a.log.file());
				assertFalse(rawFile.contains("不可寫入紀錄的聊天"), rawFile);
				assertFalse(rawFile.contains("第二段聊天"), rawFile);
				assertFalse(rawFile.contains("spam_0"), rawFile);

				JsonObject ghost = findAction(entries, "ghost_tool");
				assertTrue(ghost.get("call_id").getAsLong() > 0);
				assertEquals(1, ghost.getAsJsonObject("args").get("k").getAsInt());
				assertTrue(ghost.get("result").getAsString().contains("unknown tool: ghost_tool"));

				JsonObject bad = findAction(entries, "set_reflex");
				assertTrue(bad.get("call_id").getAsLong() > ghost.get("call_id").getAsLong());
				assertEquals("nope", bad.getAsJsonObject("args").get("name").getAsString());
				assertTrue(bad.get("result").getAsString().contains("ERR INVALID_ARGUMENT"));

				JsonObject listEntry = findAction(entries, "list_reflexes");
				long listCallId = listEntry.get("call_id").getAsLong();
				assertEquals(List.of(chatEventId, taskEventId), longList(listEntry.getAsJsonArray("event_ids")));
				JsonObject suffixDelivered = entries.stream()
					.filter(e -> "events_delivered".equals(e.get("action").getAsString())
						&& e.has("call_id") && e.get("call_id").getAsLong() == listCallId)
					.findFirst().orElseThrow();
				assertEquals(List.of(chatEventId, taskEventId), longList(suffixDelivered.getAsJsonArray("event_ids")));
				assertTrue(suffixDelivered.get("result").getAsString().contains("via=response_suffix tool=list_reflexes count=2"));

				JsonObject waitEntry = findAction(entries, "wait_events");
				assertEquals(List.of(waitChatId), longList(waitEntry.getAsJsonArray("event_ids")));
				assertTrue(waitEntry.get("result").getAsString().contains("via=wait_events tool=wait_events count=1 types=chat:1 dropped=0"));

				assertTrue(entries.stream().anyMatch(e -> "event_dropped".equals(e.get("action").getAsString())
					&& e.get("event_id").getAsLong() > 0
					&& e.get("result").getAsString().equals("type=chat level=BATCH")));
			}
		} finally {
			a.log.close();
		}
	}

	@Test
	void concurrentSameNamedToolsHaveDistinctCallIdsAndIsolatedContexts() throws Exception {
		ToolRegistry reg = new ToolRegistry();
		ActionLog log = new ActionLog();
		log.open(tmp.resolve("concurrent"));
		CountDownLatch bothEntered = new CountDownLatch(2);
		CountDownLatch release = new CountDownLatch(1);
		reg.register("probe", "Concurrent probe", Schema.object().string("tag", null, true).build(), args -> {
			String tag = args.get("tag").getAsString();
			ToolRegistry.setCurrentTaskId("A".equals(tag) ? 101 : 202);
			ToolRegistry.addCurrentNote("tag=" + tag);
			bothEntered.countDown();
			assertTrue(release.await(5, TimeUnit.SECONDS));
			return ToolResult.ok("OK probe tag=" + tag);
		});
		reg.setCallObserver(o -> log.log(ActionLog.Source.ai, o.toolName(),
			ActionLog.Ids.of(o.callId(), o.taskId(), 0, o.eventIds()), o.args(),
			o.baseText() + (o.note() == null ? "" : " | " + o.note())));
		try (var pool = Executors.newFixedThreadPool(2)) {
			JsonObject aArgs = new JsonObject();
			aArgs.addProperty("tag", "A");
			JsonObject bArgs = new JsonObject();
			bArgs.addProperty("tag", "B");
			var f1 = pool.submit(() -> reg.call("probe", aArgs));
			var f2 = pool.submit(() -> reg.call("probe", bArgs));
			assertTrue(bothEntered.await(5, TimeUnit.SECONDS));
			release.countDown();
			assertTrue(f1.get(5, TimeUnit.SECONDS).isOk());
			assertTrue(f2.get(5, TimeUnit.SECONDS).isOk());
		} finally {
			log.close();
		}
		List<JsonObject> entries = readLog(log);
		assertEquals(2, entries.size());
		assertNotEquals(entries.get(0).get("call_id").getAsLong(), entries.get(1).get("call_id").getAsLong());
		for (JsonObject e : entries) {
			String tag = e.getAsJsonObject("args").get("tag").getAsString();
			long expectedTask = "A".equals(tag) ? 101 : 202;
			assertEquals(expectedTask, e.get("task_id").getAsLong(), e.toString());
			assertTrue(e.get("result").getAsString().contains("OK probe tag=" + tag + " | tag=" + tag), e.toString());
		}
	}

	@Test
	void actionLogKeepsResultLastForBackwardCompatibleLineParsing() throws Exception {
		ActionLog log = new ActionLog();
		log.open(tmp.resolve("order"));
		try {
			log.log(ActionLog.Source.ai, "fight_summary", ActionLog.Ids.of(7, 3, 9, List.of(11L, 12L)),
				new JsonObject(), "targets=zombie secs=2.0 crits=1/2");
		} finally {
			log.close();
		}
		String line = Files.readAllLines(log.file()).getFirst().replace("\\u003d", "=");
		int idx = line.indexOf("\"result\":\"");
		assertTrue(idx > 0, line);
		assertEquals("targets=zombie secs=2.0 crits=1/2", line.substring(idx + 10, line.lastIndexOf('"')));
	}

	private static String init(HttpClient http, URI uri, String token) throws Exception {
		var req = HttpRequest.newBuilder(uri)
			.header("Content-Type", "application/json")
			.header("Accept", "application/json, text/event-stream")
			.header("Authorization", "Bearer " + token)
			.POST(HttpRequest.BodyPublishers.ofString(
				"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}"))
			.build();
		HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
		assertEquals(200, r.statusCode());
		return r.headers().firstValue("Mcp-Session-Id").orElseThrow();
	}

	private static JsonObject rpc(HttpClient http, URI uri, String token, String sid, int id, String method, String paramsJson) throws Exception {
		var req = HttpRequest.newBuilder(uri)
			.header("Content-Type", "application/json")
			.header("Accept", "application/json, text/event-stream")
			.header("Authorization", "Bearer " + token)
			.header("Mcp-Session-Id", sid)
			.POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":" + paramsJson + "}"))
			.build();
		HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
		assertEquals(200, r.statusCode());
		return JsonParser.parseString(r.body()).getAsJsonObject();
	}

	private static JsonObject findAction(List<JsonObject> entries, String action) {
		return entries.stream().filter(e -> action.equals(e.get("action").getAsString())).findFirst().orElseThrow();
	}

	private static List<Long> longList(JsonArray arr) {
		var out = new java.util.ArrayList<Long>();
		for (var el : arr) out.add(el.getAsLong());
		return out;
	}
}
