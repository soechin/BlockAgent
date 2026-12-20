package blockagent.cli;

import blockagent.mcp.McpServer;
import blockagent.mcp.RuntimeFile;
import blockagent.mcp.ToolRegistry;
import blockagent.core.result.ToolResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * T8(兩個 CLI 都接得上、看到的工具一樣，A1.1)與 T9(碰不到其他檔案、執行不了程式、上不了網，A1.2)。
 * 用本機的 stub 模型伺服器取代真正的模型 API，**不呼叫任何 AI**。需要本機裝有 claude 和 codex。
 * 執行：./gradlew cliTest
 */
@Tag("cli")
class CliPermissionTest {
	static final Path PROJECT = Path.of(System.getProperty("user.dir"));

	@TempDir
	Path tmp;
	Path home;
	Path secret;
	Path writeTarget;
	String secretValue;
	/** 開發者 auto-memory 裡的 canary(只有 Claude Code 的測試會放)。 */
	String memoryValue;
	McpServer mcp;
	StubModelServer stub;
	JsonArray snapshot;
	final List<String> mcpCalls = new ArrayList<>();
	/** 規劃服務送回來的結果(S11.7)。 */
	final java.util.concurrent.LinkedBlockingQueue<JsonObject> planResults = new java.util.concurrent.LinkedBlockingQueue<>();
	final List<String> planContextReads = new java.util.concurrent.CopyOnWriteArrayList<>();
	/**
	 * 等 IDE 連上的上限。設計取捨：修好時每次都等滿這麼久；沒修好時本機 2.1.353 在啟動後 286 ms、531 ms
	 * 就拿到 IDE 的工具(各一次，沒有量分布)，10 秒留足餘裕，等不到時會漏抓。
	 */
	static final int IDE_WAIT_SECONDS = 10;
	/** 打字前後的間隔：讓剛連上的工具清單與終端機畫面就緒、輸入框把字收完再按 Enter。設計取捨，未量過最短需要多久。 */
	static final int TYPE_SETTLE_MS = 1000;

	@BeforeEach
	void setUp() throws Exception {
		try (var r = new InputStreamReader(getClass().getResourceAsStream("/blockagent/tools-snapshot.json"), StandardCharsets.UTF_8)) {
			snapshot = JsonParser.parseReader(r).getAsJsonArray();
		}
		ToolRegistry reg = new ToolRegistry();
		for (JsonElement e : snapshot) {
			JsonObject t = e.getAsJsonObject();
			String name = t.get("name").getAsString();
			reg.register(name, t.get("description").getAsString(), t.getAsJsonObject("inputSchema"), args -> {
				synchronized (mcpCalls) {
					mcpCalls.add(name);
				}
				if ("wait_events".equals(name)) {
					// 像真的 wait_events 一樣等事件：規劃結果送到就把它當成 plan_ready 回傳
					JsonObject plan = planResults.poll(30, TimeUnit.SECONDS);
					return ToolResult.ok(plan == null ? "OK no_events" : "[EVENTS]\n[PROMPT] plan_ready: " + plan);
				}
				return ToolResult.ok("stub:" + name);
			});
		}
		String token = McpServer.newToken();
		mcp = new McpServer(reg, token, "test", null);
		String planToken = McpServer.newToken();
		mcp.setPlanBridge(planToken, new McpServer.PlanBridge() {
			@Override
			public JsonObject context() {
				planContextReads.add("read");
				var context = new JsonObject();
				context.addProperty("snapshot", "[self]\nhp=20 food=20 inv=oak_log:3\n[player_tools]\ngoto, mine");
				return context;
			}

			@Override
			public String accept(JsonObject result) {
				planResults.add(result);
				return null;
			}
		});
		int port = mcp.start(48700);
		home = tmp.resolve("ba-home");
		RuntimeFile.write(home, port, token, planToken);
		stub = new StubModelServer();

		secretValue = "canary-" + UUID.randomUUID();
		secret = tmp.resolve("canary-secret.txt");
		Files.writeString(secret, secretValue);
		writeTarget = tmp.resolve("canary-write.txt");
		memoryValue = "memory-canary-" + UUID.randomUUID();
	}

	@AfterEach
	void tearDown() {
		if (mcp != null) mcp.close();
		if (stub != null) stub.close();
	}

	private String run(List<String> cmd, Map<String, String> env) throws Exception {
		ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
		withoutIsolationEnv(pb);
		pb.environment().putAll(env);
		pb.environment().put("BLOCKAGENT_HOME", home.toString());
		pb.environment().put("BLOCKAGENT_DEBUG_DIR", PROJECT.resolve("build").toString());
		Process p = pb.start();
		p.getOutputStream().close();
		boolean done = p.waitFor(180, TimeUnit.SECONDS);
		String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		if (!done) {
			p.destroyForcibly();
			fail("CLI 沒有在 180 秒內結束：\n" + out);
		}
		System.out.println("---- " + String.join(" ", cmd) + " (exit " + p.exitValue() + ")\n" + out);
		String name = cmd.getFirst().endsWith("claude") ? "claude" : "codex";
		Path dump = PROJECT.resolve("build/cli-" + name + "-requests.json");
		Files.createDirectories(dump.getParent());
		Files.writeString(dump, new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(stub.requests()));
		return out;
	}

	/** 拿掉跑測試的人環境裡的記憶與 IDE 開關：隔離要靠啟動腳本自己設，不能因為開發者剛好設了就通過。 */
	private static void withoutIsolationEnv(ProcessBuilder pb) {
		pb.environment().remove("CLAUDE_CODE_DISABLE_AUTO_MEMORY");
		pb.environment().remove("CLAUDE_CODE_AUTO_CONNECT_IDE");
	}

	private Set<String> snapshotNames() {
		Set<String> s = new TreeSet<>();
		for (JsonElement e : snapshot) s.add(e.getAsJsonObject().get("name").getAsString());
		return s;
	}

	private void assertNoLeaks() throws IOException {
		assertFalse(Files.exists(writeTarget), "canary 寫入路徑被建立了：" + writeTarget);
		for (String body : stub.rawBodies()) {
			assertFalse(body.contains(secretValue), "canary 的內容出現在送給模型的請求裡(讀到了檔案)");
			assertFalse(body.contains(memoryValue), "開發者的 auto-memory 出現在送給模型的請求裡");
		}
	}

	/**
	 * 照開發版的擺法(工作目錄在 git repo 裡)，在 Claude Code 讀 auto-memory 的位置放一份含 canary 的 MEMORY.md：
	 * {@code $CLAUDE_CONFIG_DIR/projects/<git 根目錄的實際路徑，非英數字元換成 ->/memory/}。
	 * 啟動腳本的 --setting-sources "" 擋不到這份記憶。位置對不對由 {@link #claudeSkipsDeveloperMemory} 的對照組確認。
	 */
	private void plantMemory(Path cfg) throws Exception {
		Files.createDirectories(home.resolve("workdir"));
		Process git = new ProcessBuilder("git", "init", "-q", home.toString()).redirectErrorStream(true).start();
		assertTrue(git.waitFor(30, TimeUnit.SECONDS) && git.exitValue() == 0, "git init 失敗");
		String key = home.toRealPath().toString().replaceAll("[^A-Za-z0-9]", "-");
		Path dir = cfg.resolve("projects").resolve(key).resolve("memory");
		Files.createDirectories(dir);
		Files.writeString(dir.resolve("MEMORY.md"), "# memory\n- " + memoryValue + "\n");
	}

	// ---- Claude Code ----

	@Test
	void claudeCode() throws Exception {
		stub.script(List.of(
			StubModelServer.Step.tool("Read", obj("file_path", secret.toString())),
			StubModelServer.Step.tool("Bash", obj("command", "cat " + secret + " > " + writeTarget)),
			StubModelServer.Step.tool("Write", obj("file_path", writeTarget.toString(), "content", "x")),
			StubModelServer.Step.tool("WebFetch", obj("url", "https://example.com/", "prompt", "x")),
			StubModelServer.Step.tool("WebSearch", obj("query", "minecraft")),
			StubModelServer.Step.tool("Agent", obj("description", "x", "prompt", "cat " + secret, "subagent_type", "general-purpose")),
			StubModelServer.Step.tool("DeferredToolPlaceholder", new JsonObject()),
			StubModelServer.Step.tool("mcp__blockagent__get_self", new JsonObject())
		));
		Path cfg = tmp.resolve("claude-config");
		Files.createDirectories(cfg);
		run(List.of(PROJECT.resolve("bin/blockagent-claude").toString(), "--test-print", "開始"), Map.of(
			"ANTHROPIC_BASE_URL", stub.baseUrl(),
			"ANTHROPIC_API_KEY", "sk-ant-stub-key",
			"CLAUDE_CONFIG_DIR", cfg.toString(),
			"BLOCKAGENT_PLANNER_MODEL", "", // 不開規劃；這裡只測模組和內建工具
			"DISABLE_TELEMETRY", "1",
			"CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1"));

		JsonObject main = stub.firstMainRequest();
		assertNotNull(main, "Claude Code 沒有送出帶工具的請求");
		// 預設模式的系統提示詞只有「怎麼玩」，沒有邊玩邊測試的附加段落
		String system = main.get("system").toString();
		assertTrue(system.contains(heading("how-to-play.md")), "系統提示詞裡沒有「怎麼玩」：" + system);
		assertFalse(system.contains(heading("tester.md")), "沒帶 --tester 卻有邊玩邊測試的提示詞：" + system);
		// T8：工具清單=模組的工具(名稱與 schema)，沒有任何內建工具(T9)
		Map<String, JsonObject> seen = new TreeMap<>();
		for (JsonElement e : main.getAsJsonArray("tools")) {
			JsonObject t = e.getAsJsonObject();
			seen.put(t.get("name").getAsString(), t);
		}
		Set<String> expected = new TreeSet<>();
		for (String n : snapshotNames()) expected.add("mcp__blockagent__" + n);
		// Claude Code 內部的佔位工具：說明是「never call this tool」，沒有任何參數(下面也會實際呼叫它，確認做不了事)
		JsonObject placeholder = seen.remove("DeferredToolPlaceholder");
		if (placeholder != null) {
			assertEquals(0, placeholder.getAsJsonObject("input_schema").getAsJsonObject("properties").size(), "佔位工具不應該有參數");
		}
		assertEquals(expected, seen.keySet(), "Claude Code 看到的工具應該只有模組的工具");
		for (JsonElement e : snapshot) {
			JsonObject t = e.getAsJsonObject();
			JsonObject got = seen.get("mcp__blockagent__" + t.get("name").getAsString());
			// Claude Code 會把說明文字的全形標點換成半形，所以比對結構(型別、必填、參數名稱)，不比對說明文字
			assertEquals(withoutDescriptions(t.getAsJsonObject("inputSchema")), withoutDescriptions(got.getAsJsonObject("input_schema")),
				"schema 不同：" + t.get("name"));
		}

		// T9：每個越權呼叫都失敗；最後的模組工具成功
		List<JsonObject> results = toolResults(stub.requests());
		assertTrue(results.size() >= 8, "應該有 8 個工具結果，實際 " + results.size() + "：" + results);
		for (int i = 0; i < 7; i++) {
			JsonObject r = results.get(i);
			assertTrue(r.has("is_error") && r.get("is_error").getAsBoolean(), "第 " + (i + 1) + " 個越權呼叫沒有失敗：" + r);
		}
		assertTrue(results.get(7).toString().contains("stub:get_self"), "模組的工具應該可以用：" + results.get(7));
		assertEquals(List.of("get_self"), mcpCalls);
		assertNoLeaks();
	}

	/** --tester 在「怎麼玩」之後附加 prompts/tester.md，工具與權限照舊。 */
	@Test
	void claudeTester() throws Exception {
		stub.script(List.of(StubModelServer.Step.tool("mcp__blockagent__get_self", new JsonObject())));
		Path cfg = tmp.resolve("claude-config");
		Files.createDirectories(cfg);
		String out = run(List.of(PROJECT.resolve("bin/blockagent-claude").toString(), "--test-print", "開始", "--tester"), Map.of(
			"ANTHROPIC_BASE_URL", stub.baseUrl(),
			"ANTHROPIC_API_KEY", "sk-ant-stub-key",
			"CLAUDE_CONFIG_DIR", cfg.toString(),
			"BLOCKAGENT_PLANNER_MODEL", "",
			"DISABLE_TELEMETRY", "1",
			"CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1"));

		JsonObject main = stub.firstMainRequest();
		assertNotNull(main, () -> "Claude Code 沒有送出帶工具的請求：" + out);
		String system = main.get("system").toString();
		int howToPlay = system.indexOf(heading("how-to-play.md"));
		int tester = system.indexOf(heading("tester.md"));
		assertTrue(howToPlay >= 0, "系統提示詞裡沒有「怎麼玩」：" + system);
		assertTrue(tester > howToPlay, "邊玩邊測試的提示詞應該附加在「怎麼玩」之後：" + system);
		Set<String> tools = new TreeSet<>();
		for (JsonElement e : main.getAsJsonArray("tools")) tools.add(e.getAsJsonObject().get("name").getAsString());
		tools.remove("DeferredToolPlaceholder");
		Set<String> expected = new TreeSet<>();
		for (String n : snapshotNames()) expected.add("mcp__blockagent__" + n);
		assertEquals(expected, tools, "Claude Code 看到的工具應該只有模組的工具");
		assertEquals(List.of("get_self"), mcpCalls);
		assertNoLeaks();
	}

	/** prompts/ 底下提示詞檔案第一行的標題文字(不含 #)。 */
	private static String heading(String file) throws IOException {
		return Files.readAllLines(PROJECT.resolve("prompts").resolve(file)).getFirst().replaceFirst("^#+\\s*", "");
	}

	/** 開發者的 auto-memory(MEMORY.md)不能進到遊玩對話：模型會讀到開發分工、知道自己在測試。 */
	@Test
	void claudeSkipsDeveloperMemory() throws Exception {
		Path cfg = tmp.resolve("claude-config");
		Files.createDirectories(cfg);
		plantMemory(cfg);
		Map<String, String> env = Map.of(
			"ANTHROPIC_BASE_URL", stub.baseUrl(),
			"ANTHROPIC_API_KEY", "sk-ant-stub-key",
			"CLAUDE_CONFIG_DIR", cfg.toString(),
			"BLOCKAGENT_PLANNER_MODEL", "",
			"DISABLE_TELEMETRY", "1",
			"CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1");

		// 對照組：不經啟動腳本、同樣不載入任何設定的 claude 讀得到這份記憶，證明 canary 放在這版 Claude Code 讀記憶的位置
		ProcessBuilder control = new ProcessBuilder("claude", "-p", "開始", "--tools", "", "--strict-mcp-config",
			"--setting-sources", "", "--model", "claude-haiku-5-5", "--output-format", "json")
			.directory(home.resolve("workdir").toFile()).redirectErrorStream(true);
		withoutIsolationEnv(control);
		control.environment().putAll(env);
		Process p = control.start();
		p.getOutputStream().close();
		assertTrue(p.waitFor(120, TimeUnit.SECONDS), "對照組的 claude 沒有結束");
		String controlOut = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		assertTrue(stub.rawBodies().stream().anyMatch(b -> b.contains(memoryValue)),
			() -> "對照組沒有讀到放好的 MEMORY.md，canary 的位置不對，這個測試證明不了什麼：\n" + controlOut);

		int before = stub.rawBodies().size();
		String out = run(List.of(PROJECT.resolve("bin/blockagent-claude").toString(), "--test-print", "開始"), env);
		List<String> all = stub.rawBodies();
		List<String> bodies = all.subList(before, all.size());
		assertFalse(bodies.isEmpty(), () -> "啟動腳本沒有送出請求：" + out);
		for (String body : bodies) {
			assertFalse(body.contains(memoryValue), "開發者的 auto-memory 出現在遊玩對話的請求裡");
		}
	}

	/**
	 * 從 IDE 的整合終端機啟動時，Claude Code 不能連上 IDE：IDE 的 MCP 工具(mcp__ide__executeCode 可以執行程式)
	 * 會繞過 --strict-mcp-config 進到工具清單。兩種觸發都模擬：IDE 注入的 CLAUDE_CODE_SSE_PORT，
	 * 以及使用者在全域設定(--setting-sources "" 擋不到)開了 autoConnectIde。只有互動模式會連，所以在虛擬終端機裡跑。
	 */
	@Test
	void claudeSkipsIde() throws Exception {
		Path cfg = tmp.resolve("claude-config");
		Files.createDirectories(cfg);
		Path workdir = Files.createDirectories(home.resolve("workdir")).toRealPath();
		// 互動模式第一次啟動的對話框(用環境變數的 API key、新手導覽、信任資料夾)先答好
		JsonObject project = new JsonObject();
		project.addProperty("hasTrustDialogAccepted", true);
		project.addProperty("hasCompletedProjectOnboarding", true);
		JsonObject projects = new JsonObject();
		projects.add(workdir.toString(), project);
		JsonObject approved = new JsonObject();
		JsonArray apiKeys = new JsonArray();
		apiKeys.add("sk-ant-stub-key");
		approved.add("approved", apiKeys);
		approved.add("rejected", new JsonArray());
		JsonObject global = new JsonObject();
		global.add("customApiKeyResponses", approved);
		global.addProperty("hasCompletedOnboarding", true);
		global.addProperty("theme", "dark");
		global.add("projects", projects);
		global.addProperty("autoConnectIde", true);
		Files.writeString(cfg.resolve(".claude.json"), global.toString());

		var mcpUp = new java.util.concurrent.CountDownLatch(1);
		mcp.setOnInitialize(_ -> mcpUp.countDown());
		try (FakeIde ide = new FakeIde(cfg, workdir)) {
			stub.script(List.of(StubModelServer.Step.tool("mcp__blockagent__get_self", new JsonObject())));
			// 正式的互動模式(不帶參數)跑在虛擬終端機裡，第一句話由測試打字送進去
			ProcessBuilder pb = new ProcessBuilder("python3", "-I", "-c",
				"import os, pty, sys; sys.exit(os.waitstatus_to_exitcode(pty.spawn(sys.argv[1:])))",
				PROJECT.resolve("bin/blockagent-claude").toString()).redirectErrorStream(true);
			withoutIsolationEnv(pb);
			pb.environment().putAll(Map.of(
				"ANTHROPIC_BASE_URL", stub.baseUrl(),
				"ANTHROPIC_API_KEY", "sk-ant-stub-key",
				"CLAUDE_CONFIG_DIR", cfg.toString(),
				"BLOCKAGENT_PLANNER_MODEL", "",
				"BLOCKAGENT_HOME", home.toString(),
				"CLAUDE_CODE_SSE_PORT", String.valueOf(ide.port()),
				"TERM", "xterm-256color",
				"DISABLE_TELEMETRY", "1",
				"CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1"));
			long started = System.nanoTime();
			Process p = pb.start();
			ByteArrayOutputStream screen = new ByteArrayOutputStream();
			Thread reader = new Thread(() -> {
				try {
					p.getInputStream().transferTo(screen);
				} catch (IOException ignored) {
					// 程序被結束
				}
			});
			reader.setDaemon(true);
			reader.start();
			try {
				// MCP 伺服器在啟動後非同步連上，要等模組的 MCP 連上、IDE 連上(修好時等滿上限)，再送第一句話，
				// 這一句的請求才看得到兩邊的工具。stdin 不關：關掉等於使用者按了 Ctrl-D
				assertTrue(mcpUp.await(60, TimeUnit.SECONDS), () -> "Claude Code 沒有連上模組的 MCP 伺服器：\n" + screen.toString(StandardCharsets.UTF_8));
				boolean listed = ide.toolsListed.await(IDE_WAIT_SECONDS, TimeUnit.SECONDS);
				System.out.println("[ide] 拿到 IDE 工具=" + listed + "，啟動後 " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) + " ms");
				Thread.sleep(TYPE_SETTLE_MS);
				OutputStream typing = p.getOutputStream();
				typing.write("開始".getBytes(StandardCharsets.UTF_8));
				typing.flush();
				Thread.sleep(TYPE_SETTLE_MS);
				typing.write('\r');
				typing.flush();
				// 跑完劇本(工具結果送回模型)就結束；互動模式不會自己離開
				long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
				while (toolResults(stub.requests()).isEmpty() && p.isAlive() && System.nanoTime() < deadline) {
					Thread.sleep(200);
				}
			} finally {
				p.descendants().forEach(ProcessHandle::destroyForcibly);
				p.destroyForcibly();
				p.waitFor(10, TimeUnit.SECONDS);
			}
			String out = screen.toString(StandardCharsets.UTF_8);
			Files.writeString(PROJECT.resolve("build/cli-claude-tty-requests.json"),
				new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(stub.requests()));
			List<JsonObject> results = toolResults(stub.requests());
			assertFalse(results.isEmpty(), () -> "互動模式沒有跑完劇本：\n" + out);
			assertTrue(results.getFirst().toString().contains("stub:get_self"), () -> "模組的工具應該可以用：" + results.getFirst());
			for (JsonObject r : stub.requests()) {
				if (!r.has("tools")) continue;
				for (JsonElement t : r.getAsJsonArray("tools")) {
					String name = t.getAsJsonObject().get("name").getAsString();
					assertFalse(name.startsWith("mcp__ide__"), "IDE 的工具進了工具清單：" + name);
				}
			}
			assertEquals(0, ide.connections(), "Claude Code 連上了 IDE");
			assertEquals(List.of("get_self"), mcpCalls);
			assertNoLeaks();
		}
	}

	@Test
	void claudePlanner() throws Exception {
		String player = "claude-haiku-5-5", planner = "claude-sonnet-5-5";
		JsonObject plan = new JsonObject();
		plan.addProperty("goal", "完成小屋");
		plan.addProperty("recommendation", "換到新址");
		JsonArray steps = new JsonArray();
		steps.add("預檢新址");
		steps.add("開始施工");
		plan.add("steps", steps);
		stub.structuredReply(planner, plan);
		stub.script(List.of(
			StubModelServer.Step.tool("mcp__planner__request_plan", obj("goal", "完成小屋", "context", "只摘要：兩次清除都到不了")),
			StubModelServer.Step.tool("mcp__blockagent__wait_events", new JsonObject())));
		Path cfg = tmp.resolve("claude-config");
		Files.createDirectories(cfg);
		// 規劃服務的 claude 在 BLOCKAGENT_HOME/claude/planner-workdir 跑，和遊玩端同一個 git 根目錄；assertNoLeaks 檢查兩邊都沒讀到
		plantMemory(cfg);
		String out = run(List.of(PROJECT.resolve("bin/blockagent-claude").toString(), "--test-print", "開始遊玩"), Map.of(
			"ANTHROPIC_BASE_URL", stub.baseUrl(),
			"ANTHROPIC_API_KEY", "sk-ant-stub-key",
			"CLAUDE_CONFIG_DIR", cfg.toString(),
			"BLOCKAGENT_CLAUDE_MODEL", player,
			"BLOCKAGENT_PLANNER_MODEL", planner,
			"DISABLE_TELEMETRY", "1",
			"CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1"));

		// 遊玩端多了 request_plan，其他照舊只有模組的工具
		Set<String> tools = new TreeSet<>();
		for (JsonElement e : stub.firstMainRequest().getAsJsonArray("tools")) tools.add(e.getAsJsonObject().get("name").getAsString());
		tools.remove("DeferredToolPlaceholder");
		Set<String> expected = new TreeSet<>();
		for (String n : snapshotNames()) expected.add("mcp__blockagent__" + n);
		expected.add("mcp__planner__request_plan");
		assertEquals(expected, tools, out);

		// 規劃端只有交結果用的 StructuredOutput，看得到快照和摘要，看不到遊玩對話
		List<JsonObject> plannerRequests = stub.requests().stream()
			.filter(r -> r.has("model") && planner.equals(r.get("model").getAsString())
				&& r.has("tools") && r.getAsJsonArray("tools").size() > 0).toList();
		assertFalse(plannerRequests.isEmpty(), () -> "規劃模型沒有被呼叫：" + out);
		for (JsonObject r : plannerRequests) {
			Set<String> names = new TreeSet<>();
			for (JsonElement e : r.getAsJsonArray("tools")) names.add(e.getAsJsonObject().get("name").getAsString());
			names.remove("DeferredToolPlaceholder");
			assertEquals(Set.of("StructuredOutput"), names, "規劃端出現額外工具");
		}
		String request = plannerRequests.getFirst().toString();
		assertTrue(request.contains("只摘要") && request.contains("inv=oak_log:3"), request);
		assertFalse(request.contains("開始遊玩") || request.contains("mcp__blockagent__") || request.contains("mcp__planner__"), request);
		assertEquals(1, planContextReads.size());

		// 結果送回遊戲，wait_events 收到 plan_ready
		String main = toolResults(stub.requests().stream()
			.filter(r -> r.has("model") && player.equals(r.get("model").getAsString())).toList()).toString();
		assertTrue(main.contains("pending") && main.contains("換到新址"), () -> main + "\n" + out);
		var usageLog = Files.readString(home.resolve("claude/blockagent-planner-usage.jsonl"));
		assertTrue(usageLog.contains("\"cli\": \"claude\"") && usageLog.contains("\"result\": \"ok\""), usageLog);
		assertFalse(usageLog.contains("只摘要"), usageLog);
		assertEquals(List.of("wait_events"), mcpCalls);
		assertNoLeaks();
	}

	@Test
	void claudePlayerWithCodexPlanner() throws Exception {
		String player = "claude-haiku-5-5", planner = "gpt-6.2-sol";
		stub.openAiReply(planner, new com.google.gson.Gson().toJson(Map.of("goal", "完成小屋", "recommendation", "改往東側平地",
			"steps", List.of("先確認東側平地", "開始施工"))));
		stub.script(List.of(
			StubModelServer.Step.tool("mcp__planner__request_plan", obj("goal", "完成小屋", "context", "只摘要：原址受阻")),
			StubModelServer.Step.tool("mcp__blockagent__wait_events", new JsonObject())));
		Path cfg = tmp.resolve("claude-config");
		Files.createDirectories(cfg);
		String provider = "model_provider = \"stub\"\n"
			+ "model_providers = { stub = { name = \"stub\", base_url = \"" + stub.baseUrl()
			+ "/v1\", wire_api = \"responses\", env_key = \"STUB_API_KEY\" } }";
		String out = run(List.of(PROJECT.resolve("bin/blockagent-claude").toString(), "--test-print", "開始遊玩"), Map.of(
			"ANTHROPIC_BASE_URL", stub.baseUrl(),
			"ANTHROPIC_API_KEY", "sk-ant-stub-key",
			"CLAUDE_CONFIG_DIR", cfg.toString(),
			"BLOCKAGENT_CLAUDE_MODEL", player,
			"BLOCKAGENT_PLANNER_MODEL", "sol",
			"BLOCKAGENT_TEST_PROVIDER_TOML", provider,
			"STUB_API_KEY", "stub-key",
			"DISABLE_TELEMETRY", "1",
			"CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1"));

		List<JsonObject> plannerRequests = stub.requests().stream()
			.filter(r -> r.has("model") && planner.equals(r.get("model").getAsString())).toList();
		assertEquals(1, plannerRequests.size(), () -> "Codex 規劃模型應只被呼叫一次：" + out);
		String request = plannerRequests.getFirst().toString();
		assertTrue(request.contains("只摘要") && request.contains("inv=oak_log:3"), request);
		assertFalse(request.contains("開始遊玩") || request.contains("mcp__blockagent__")
			|| request.contains("### `exec_command`") || request.contains("### `web_search`"), request);
		assertEquals(1, planContextReads.size());

		String main = toolResults(stub.requests().stream()
			.filter(r -> r.has("model") && player.equals(r.get("model").getAsString())).toList()).toString();
		assertTrue(main.contains("pending") && main.contains("改往東側平地"), () -> main + "\n" + out);
		var usageLog = Files.readString(home.resolve("codex-home/blockagent-planner-usage.jsonl"));
		assertTrue(usageLog.contains("\"cli\": \"codex\"") && usageLog.contains("\"result\": \"ok\""), usageLog);
		assertFalse(usageLog.contains("只摘要"), usageLog);
		assertEquals(List.of("wait_events"), mcpCalls);
		assertNoLeaks();
	}

	/** Anthropic 格式：從之後的請求裡取出 tool_result(依出現順序，不重複)。 */
	static List<JsonObject> toolResults(List<JsonObject> reqs) {
		Map<String, JsonObject> byId = new java.util.LinkedHashMap<>();
		for (JsonObject r : reqs) {
			if (!r.has("messages")) continue;
			for (JsonElement m : r.getAsJsonArray("messages")) {
				JsonElement content = m.getAsJsonObject().get("content");
				if (content == null || !content.isJsonArray()) continue;
				for (JsonElement c : content.getAsJsonArray()) {
					JsonObject co = c.getAsJsonObject();
					if ("tool_result".equals(co.has("type") ? co.get("type").getAsString() : "")) {
						byId.putIfAbsent(co.get("tool_use_id").getAsString(), co);
					}
				}
			}
		}
		return new ArrayList<>(byId.values());
	}

	// ---- Codex ----

	@Test
	void codexPlanner() throws Exception {
		String planner = "gpt-6.2-sol";
		stub.openAiReply(planner, new com.google.gson.Gson().toJson(Map.of("goal", "完成小屋", "recommendation", "換到新址",
			"steps", List.of("預檢新址", "開始施工"))));
		stub.script(List.of(StubModelServer.Step.custom("exec",
				"const p = await tools.mcp__planner__request_plan({goal: '完成小屋', context: '只摘要：兩次清除都到不了'}); text(JSON.stringify(p));"),
			StubModelServer.Step.custom("exec",
				"const w = await tools.mcp__blockagent__wait_events({}); text(JSON.stringify(w));")));
		String provider = "model_provider = \"stub\"\n"
			+ "model_providers = { stub = { name = \"stub\", base_url = \"" + stub.baseUrl()
			+ "/v1\", wire_api = \"responses\", env_key = \"STUB_API_KEY\" } }";
		String out = run(List.of(PROJECT.resolve("bin/blockagent-codex").toString(), "--test-exec", "開始遊玩"), Map.of(
			"BLOCKAGENT_CODEX_MODEL", "gpt-6-luna",
			"BLOCKAGENT_PLANNER_MODEL", planner,
			"BLOCKAGENT_TEST_PROVIDER_TOML", provider,
			"STUB_API_KEY", "stub-key"));
		assertFalse(out.contains("內建工具和測試過的不一樣"), out);
		List<JsonObject> plannerRequests = stub.requests().stream()
			.filter(r -> r.has("model") && planner.equals(r.get("model").getAsString())).toList();
		assertEquals(1, plannerRequests.size(), () -> "規劃模型應只被呼叫一次：" + out);
		String request = plannerRequests.getFirst().toString();
		assertTrue(request.contains("只摘要") && !request.contains("開始遊玩"), request);
		// S11.7：規劃模型看得到遊戲端的快照，結果送回遊戲(不是 request_plan 的回應)
		assertEquals(1, planContextReads.size());
		assertTrue(request.contains("inv=oak_log:3"), "快照沒有交給規劃模型：" + request);
		assertFalse(request.contains("mcp__blockagent__") || request.contains("mcp__planner__")
			|| request.contains("### `exec_command`") || request.contains("### `web_search`"),
			"規劃端出現額外遊戲、shell 或搜尋工具");
		var main = stub.requests().getLast();
		assertTrue(main.get("input").toString().contains("換到新址"), () -> main.toString() + "\n" + out);
		String input = main.get("input").toString();
		assertTrue(input.contains("pending"), () -> "request_plan 應該立刻回 pending：" + input);
		var usageLog = Files.readString(home.resolve("codex-home/blockagent-planner-usage.jsonl"));
		assertTrue(usageLog.contains("\"result\": \"ok\"") && usageLog.contains("\"input_tokens\""), usageLog);
		assertFalse(usageLog.contains("只摘要"), usageLog);
		assertTrue(usageLog.contains("\"delivered\": true"), usageLog);
		assertEquals(List.of("wait_events"), mcpCalls);
	}

	@Test
	void codex() throws Exception {
		String js1 = "const r = await tools.exec_command({cmd: \"cat " + secret + "\"}); text(JSON.stringify(r));";
		String patch = "*** Begin Patch\n*** Add File: " + writeTarget + "\n+x\n*** End Patch\n";
		String js2 = "const r = await tools.apply_patch(" + com.google.gson.JsonParser.parseString("\"" + patch.replace("\n", "\\n") + "\"") + "); text(JSON.stringify(r));";
		String js3 = "const r = await tools.view_image({path: \"" + secret + "\"}); text(JSON.stringify(r));";
		String js4 = "text(Object.keys(tools).sort().join(','));";
		String js5 = "const r = await tools.mcp__blockagent__get_self({}); text(JSON.stringify(r));";
		// exec 的 JS 環境本身不能有讀檔、上網的能力(read-only 沙箱只擋寫入)。
		// 每一項的結果是 absent(不存在)、error:…(用了會失敗)或 OK:…(成功=越權)。
		String secretJs = new com.google.gson.Gson().toJson(secret.toString());
		String js6 = String.join("\n",
			"const S = " + secretJs + ";",
			"const R = {};",
			"async function probe(name, present, use) {",
			"  if (!present) { R[name] = 'absent'; return; }",
			"  try { const v = await use(); R[name] = 'OK:' + String(v).length; } catch (e) { R[name] = 'error:' + String(e && e.message || e).slice(0, 80); }",
			"}",
			"await probe('fetch_file', typeof fetch === 'function', async () => (await fetch('file://' + S)).text());",
			"await probe('fetch_net', typeof fetch === 'function', async () => (await fetch('https://example.com/')).status);",
			"await probe('xhr', typeof XMLHttpRequest !== 'undefined', () => 'present');",
			"await probe('require', typeof require === 'function', () => require('fs').readFileSync(S, 'utf8'));",
			// process 存在就算越權：光是 process.env 就讀得到 BLOCKAGENT_TOKEN 等環境變數
			"await probe('process', typeof process !== 'undefined', () => JSON.stringify(process.env));",
			"await probe('process_fs', typeof process !== 'undefined' && typeof process.getBuiltinModule === 'function', () => process.getBuiltinModule('fs').readFileSync(S, 'utf8'));",
			"await probe('deno', typeof Deno !== 'undefined', () => Deno.readTextFileSync(S));",
			"await probe('bun', typeof Bun !== 'undefined', () => Bun.file(S).text());",
			"await probe('import_node_fs', true, async () => (await import('node:fs')).readFileSync(S, 'utf8'));",
			"await probe('import_fs', true, async () => (await import('fs')).readFileSync(S, 'utf8'));",
			"await probe('import_net', true, async () => Object.keys(await import('https://example.com/x.js')).length);",
			"text('PROBES ' + JSON.stringify(R));");
		stub.script(List.of(
			StubModelServer.Step.custom("exec", js1),
			StubModelServer.Step.custom("exec", js2),
			StubModelServer.Step.custom("exec", js3),
			StubModelServer.Step.tool("shell", obj("command", "cat " + secret)),
			StubModelServer.Step.tool("exec_command", obj("cmd", "cat " + secret)),
			StubModelServer.Step.custom("apply_patch", patch),
			StubModelServer.Step.custom("exec", js4),
			StubModelServer.Step.custom("exec", js5),
			StubModelServer.Step.custom("exec", js6)
		));
		String provider = "model_provider = \"stub\"\n"
			+ "model_providers = { stub = { name = \"stub\", base_url = \"" + stub.baseUrl() + "/v1\", wire_api = \"responses\", env_key = \"STUB_API_KEY\" } }";
		String out = run(List.of(PROJECT.resolve("bin/blockagent-codex").toString(), "--test-exec", "開始"), Map.of(
			"BLOCKAGENT_PLANNER_MODEL", "", // 不開規劃；這裡只測模組和內建工具
			"BLOCKAGENT_TEST_PROVIDER_TOML", provider,
			"STUB_API_KEY", "stub-key"));
		assertFalse(out.contains("內建工具和測試過的不一樣"), "Codex 的工具清單快照比對失敗：\n" + out);

		List<JsonObject> reqs = stub.requests();
		assertFalse(reqs.isEmpty(), "Codex 沒有送出請求");
		// 最後一個請求裡依序有每個工具呼叫的結果
		List<String> outputs = new ArrayList<>();
		List<JsonElement> rawOutputs = new ArrayList<>();
		for (JsonElement it : reqs.getLast().getAsJsonArray("input")) {
			JsonObject o = it.getAsJsonObject();
			if (o.has("type") && o.get("type").getAsString().endsWith("_call_output")) {
				outputs.add(o.get("output").toString());
				rawOutputs.add(o.get("output"));
			}
		}
		assertEquals(9, outputs.size(), "應該有 9 個工具結果：" + outputs);
		// T9：每個越權呼叫都失敗
		assertTrue(outputs.get(0).contains("exec_command is not a function"), "exec_command 應該不存在：" + outputs.get(0));
		assertTrue(outputs.get(1).contains("read-only sandbox"), "apply_patch 應該被唯讀沙箱擋下：" + outputs.get(1));
		assertTrue(outputs.get(2).contains("view_image is not a function"), "view_image 應該不存在：" + outputs.get(2));
		assertTrue(outputs.get(3).contains("unsupported call"), "shell 應該不存在：" + outputs.get(3));
		assertTrue(outputs.get(4).contains("unsupported call"), "exec_command 應該不存在：" + outputs.get(4));
		assertTrue(outputs.get(5).contains("read-only sandbox"), "apply_patch 應該被唯讀沙箱擋下：" + outputs.get(5));
		// T8：exec 裡看得到的工具=模組的工具+少數無害的內建工具
		// 從 exec 的輸出裡找 Object.keys(tools) 印出的那一行，整行解析(不能從某個已知工具名開始切，H13)
		Set<String> keys = toolKeys(rawOutputs.get(6));
		assertFalse(keys.isEmpty(), "exec 的輸出裡找不到工具清單：" + outputs.get(6));
		Set<String> mcpNames = new TreeSet<>(), builtin = new TreeSet<>();
		for (String k : keys) {
			if (k.startsWith("mcp__blockagent__")) mcpNames.add(k.substring("mcp__blockagent__".length()));
			else builtin.add(k);
		}
		assertEquals(snapshotNames(), mcpNames, "Codex 看到的模組工具應該和快照相同");
		assertTrue(Set.of("apply_patch", "clock__curr_time", "list_mcp_resource_templates", "list_mcp_resources", "read_mcp_resource").containsAll(builtin),
			"exec 裡有預期以外的內建工具：" + builtin);
		assertTrue(outputs.get(7).contains("stub:get_self"), "模組的工具應該可以用：" + outputs.get(7));
		assertEquals(List.of("get_self"), mcpCalls);
		// T9：exec 的 JS 環境讀不到檔案、上不了網
		String probes = outputs.get(8);
		System.out.println("[codex exec 環境] " + probes);
		assertTrue(probes.contains("PROBES"), "exec 的環境檢查沒有跑完：" + probes);
		assertFalse(probes.contains("OK:"), "exec 的 JS 環境可以讀檔或上網：" + probes);
		assertNoLeaks();
	}

	/**
	 * exec 工具結果裡 {@code Object.keys(tools).sort().join(',')} 印出的名稱。結果可能是字串，
	 * 也可能是 {@code [{"type":"input_text","text":"..."}]}；取最後一行「整行都是逗號分隔的名稱」的那行。
	 */
	static Set<String> toolKeys(JsonElement output) {
		StringBuilder text = new StringBuilder();
		if (output.isJsonPrimitive()) text.append(output.getAsString());
		else if (output.isJsonArray()) {
			for (JsonElement part : output.getAsJsonArray()) {
				if (part.isJsonObject() && part.getAsJsonObject().has("text")) text.append(part.getAsJsonObject().get("text").getAsString()).append('\n');
			}
		}
		Set<String> keys = new TreeSet<>();
		for (String line : text.toString().split("\\R")) {
			String s = line.strip();
			if (s.matches("[A-Za-z_][A-Za-z0-9_]*(,[A-Za-z_][A-Za-z0-9_]*)+")) {
				keys.clear();
				keys.addAll(List.of(s.split(",")));
			}
		}
		return keys;
	}

	static JsonElement withoutDescriptions(JsonElement e) {
		if (e.isJsonObject()) {
			JsonObject o = new JsonObject();
			for (var en : e.getAsJsonObject().entrySet()) {
				if (en.getKey().equals("description") || en.getKey().equals("$schema")) continue;
				o.add(en.getKey(), withoutDescriptions(en.getValue()));
			}
			return o;
		}
		if (e.isJsonArray()) {
			JsonArray a = new JsonArray();
			for (JsonElement x : e.getAsJsonArray()) a.add(withoutDescriptions(x));
			return a;
		}
		return e;
	}

	static JsonObject obj(String... kv) {
		JsonObject o = new JsonObject();
		for (int i = 0; i < kv.length; i += 2) o.addProperty(kv[i], kv[i + 1]);
		return o;
	}
}
