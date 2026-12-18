package blockagent.testkit.session;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.Agent;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static blockagent.testkit.TestKit.check;

/**
 * 實玩基準(bin/baseline/README.md)：擺好場地，啟動真的遊玩模型照玩家的話做一次，再核對、截圖。
 * 會呼叫模型、每一題跑到時間上限，所以只在環境變數 {@value #CASE_ENV} 點名案例時才跑，平常的回歸跑不到。
 * 案例、玩家的話、時間上限與觀看點都來自 {@code gen.py} 產生的 {@code cases.json}，這裡不另外寫一份。
 */
@SuppressWarnings("UnstableApiUsage")
public class BaselineGameTest implements FabricClientGameTest {
	/** 要跑的案例名稱，逗號分隔。用環境變數而不用 -P：不必改建置設定就傳得進遊戲。 */
	static final String CASE_ENV = "BLOCKAGENT_BASELINE";
	/** 原版每秒 20 個 tick。 */
	private static final int TICKS_PER_SECOND = 20;
	/** 擺完場地、傳送之後等幾個 tick 再動作，讓方塊與區塊同步到客戶端。設計取捨，沒有量過。 */
	private static final int SETTLE_TICKS = 60;
	/** 暫停後等幾秒再關掉 AI 端。它收到暫停會照提示一直等到恢復，不會自己結束；等的是它把最後一行輸出寫完。設計取捨。 */
	private static final int AI_EXIT_SECONDS = 5;
	/** wait_events 等不到事件時的回覆開頭。有任務在跑時它回的是 WAIT task_running，所以這個開頭就代表沒有任務、也沒有事件。 */
	private static final String NO_EVENTS = "OK no_events";
	/** AI 結束回合被停止掛勾擋下時，Claude Code 寫進輸出的字樣。 */
	private static final String YIELDED = "Stop hook feedback";
	/** 模組的閒置提醒：沒有任務、一段時間內除了 wait_events 沒有呼叫任何工具時發一次。 */
	private static final String IDLE_REMINDER = "idle_reminder";
	/**
	 * AI 沒有結束回合、只是一直等的時候，閒置提醒要發過這麼多次才當它做完了。
	 * 設計取捨：等熔爐這類有意的等待，AI 會隔一陣子查看進度，一查就重新計算；連兩次提醒都沒有動作才收尾。
	 */
	private static final int IDLE_REMINDERS = 2;
	/** 工具呼叫的名稱；不動世界的(等事件、查看、記憶、計畫、狀態)不算開始下一步。 */
	private static final Pattern TOOL = Pattern.compile("\"name\":\"mcp__blockagent__(\\w+)\"");
	private static final Pattern QUIET_TOOL = Pattern.compile("wait_events|set_status|plan|memory_\\w+|get_\\w+|find_\\w+|inspect_\\w+|list_\\w+");
	/** 花費上限(美元／每分鐘時間上限)，只當 AI 端失控時的保險。設計取捨，沒有量過實際花費。 */
	private static final int BUDGET_USD_PER_MINUTE = 1;
	/**
	 * 回程核對每一趟 goto 最多等幾秒(設計取捨)：走路約每秒 4 格，100 格的路約半分鐘，留四倍給繞路與上下坡；
	 * 走不到就是路沒開通，不必等更久。
	 */
	private static final int WALK_SECONDS = 120;
	/** 在這個檔案出現時提前結束目前這一題(放在輸出資料夾裡)。 */
	private static final String STOP_FILE = "stop";

	private static final List<String> CHAT = new CopyOnWriteArrayList<>();
	private static boolean chatHooked;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		String wanted = System.getenv(CASE_ENV);
		if (wanted == null || wanted.isBlank()) return;
		Suite suite = new Suite(ctx, "BaselineGameTest");
		for (String name : wanted.split(",")) {
			suite.test("baseline_" + name.strip(), c -> play(c, name.strip()));
		}
		suite.finish();
	}

	private static void play(ClientGameTestContext ctx, String name) throws Exception {
		Path root = SmokeGameTest.projectRoot();
		Path made = root.resolve("build/baseline");
		check(Files.exists(made.resolve("cases.json")), "找不到 build/baseline/cases.json，先執行 python3 bin/baseline/gen.py");
		JsonObject all = JsonParser.parseString(Files.readString(made.resolve("cases.json"))).getAsJsonObject();
		JsonObject spec = all.getAsJsonObject("cases").getAsJsonObject(name);
		check(spec != null, "沒有這個基準案例：" + name);
		Path out = made.resolve("runs").resolve(name + "-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
		Files.createDirectories(out);
		hookChat();
		// 模組依世界名稱分開存記憶、計畫、所有權帳本與 ActionLog，而測試世界每次都叫同一個名字：
		// 先清掉測試執行目錄裡的這兩個資料夾，免得帶著上一輪的資料
		Agent agent = Agent.get();
		check(agent != null, "Agent 沒有建立");
		deleteTree(agent.dataDir.resolve("worlds"));
		deleteTree(agent.dataDir.resolve("logs"));

		// 先建世界、關掉、放進資料包再開：世界載入時會自動啟用新放進去的資料包，不必等 /reload。
		TestWorldSave save;
		try (TestSingleplayerContext first = ctx.worldBuilder().create()) {
			save = first.getWorldSave();
		}
		copyTree(made.resolve("datapack"), save.getSaveDirectory().resolve("datapacks/blockagent-baseline"));

		JsonObject result = new JsonObject();
		result.addProperty("case", name);
		result.addProperty("arena_version", all.get("version").getAsInt());
		JsonArray steps = new JsonArray();
		result.add("steps", steps);
		Path logDir;
		try (TestSingleplayerContext sp = save.open()) {
			TestKit k = new TestKit(ctx, sp);
			logDir = k.agent().dataDir.resolve("logs").resolve(k.agent().worldKey());
			result.addProperty("world", k.agent().worldKey());
			int n = 0;
			for (var el : spec.getAsJsonArray("steps")) {
				n++;
				steps.add(step(k, root, out, n, el.getAsJsonObject(), spec.getAsJsonArray("views"), all.get("version").getAsInt()));
				write(out, result);
			}
		}
		// 離開世界後 ActionLog 才寫完整
		if (Files.isDirectory(logDir)) copyTree(logDir, out.resolve("actionlog"));
		write(out, result);
		System.out.println("[baseline] " + name + " -> " + out);
	}

	private static JsonObject step(TestKit k, Path root, Path out, int n, JsonObject spec, JsonArray views, int version) throws Exception {
		ClientGameTestContext ctx = k.ctx;
		JsonObject r = new JsonObject();
		String words = spec.get("words").getAsString();
		int minutes = spec.get("minutes").getAsInt();
		r.addProperty("words", words);
		r.addProperty("minutes", minutes);
		if (!spec.get("setup").isJsonNull()) {
			String setup = spec.get("setup").getAsString();
			r.addProperty("setup", setup);
			List<String> said = function(k, setup, SETTLE_TICKS);
			check(said.stream().anyMatch(line -> line.contains("場地版本 " + version)), "場地沒有擺好(" + setup + ")：" + said);
		}

		Path stop = out.resolve(STOP_FILE);
		Files.deleteIfExists(stop);
		Agent a = k.agent();
		ctx.getInput().pressKey(a.control.toggleKey);
		ctx.waitTicks(2);
		check(a.session.isRunning(), "按暫停鍵後應該是 RUNNING，實際是 " + a.session.state());

		String stem = "step-" + n;
		Path said = out.resolve(stem + "-ai.jsonl");
		Process ai = launch(root, words, minutes, said, out.resolve(stem + "-ai.err"));
		long start = System.nanoTime();
		String endedBy;
		while (true) {
			ctx.waitTicks(TICKS_PER_SECOND);
			if (!ai.isAlive()) {
				endedBy = "AI 端結束(exit " + ai.exitValue() + ")";
			} else if (!a.session.isRunning()) {
				endedBy = "工作階段離開 RUNNING(" + a.session.state() + ")";
			} else if (Files.exists(stop)) {
				endedBy = "停止檔";
			} else if (waitingIdle(Files.readAllLines(said))) {
				endedBy = "AI 待命";
			} else if (TimeUnit.NANOSECONDS.toMinutes(System.nanoTime() - start) >= minutes) {
				endedBy = "時間上限";
			} else {
				continue;
			}
			break;
		}
		r.addProperty("seconds", TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start));
		r.addProperty("ended_by", endedBy);

		if (a.session.isRunning()) {
			ctx.getInput().pressKey(a.control.toggleKey);
			ctx.waitTicks(2);
		}
		for (int i = 0; i < AI_EXIT_SECONDS && ai.isAlive(); i++) ctx.waitTicks(TICKS_PER_SECOND);
		ai.destroyForcibly();
		// 暫停時不會自動重生：停在死亡畫面就先重生，核對指令的 @p 才找得到人
		ctx.runOnClient(mc -> {
			if (mc.player != null && mc.player.isDeadOrDying()) mc.player.respawn();
		});
		ctx.setScreen(() -> null);
		ctx.waitTicks(SETTLE_TICKS);

		JsonArray lines = new JsonArray();
		function(k, spec.get("check").getAsString(), TICKS_PER_SECOND).forEach(lines::add);
		r.add("check", lines);
		if (spec.has("walk")) r.add("walk", walk(k, spec.getAsJsonObject("walk")));
		r.add("shots", shots(k, out, stem, views));
		return r;
	}

	/**
	 * AI 做完在待命了嗎。從它最後一次動到世界的工具呼叫算起，模組回報閒置，而且
	 * 它結束過回合(把發言權交回玩家)，或閒置提醒已經發過 {@link #IDLE_REMINDERS} 次。
	 * 做完一步直接接下一步、等進行中的任務、等熔爐時回頭查進度，都不算做完。
	 */
	static boolean waitingIdle(List<String> said) {
		boolean yielded = false;
		boolean idle = false;
		int reminders = 0;
		for (String line : said) {
			if (line.contains(YIELDED)) {
				yielded = true;
				idle = false; // 交回發言權之後還要再等不到事件一次
			} else if (line.contains("\"tool_use\"")) {
				Matcher m = TOOL.matcher(line);
				while (m.find()) {
					if (QUIET_TOOL.matcher(m.group(1)).matches()) continue;
					yielded = false;
					idle = false;
					reminders = 0;
				}
			} else if (line.contains("\"tool_result\"")) {
				if (line.contains(IDLE_REMINDER)) reminders++;
				else if (line.contains(NO_EVENTS)) idle = true;
			}
		}
		return idle && (yielded || reminders >= IDLE_REMINDERS);
	}

	/**
	 * 回程核對：把人傳到起點，用 {@code goto} 走到終點、再走回起點。路開通了的話兩趟都到得了，回報也沒有 {@code placed}、{@code dug}
	 * (goto 只在真的放了或挖了方塊時才報這兩項)；goto 為了到達而挖或墊，就代表那段路還要動手才過得去。
	 * 暫停時工具不收，所以這段先切回 {@code RUNNING}，做完再暫停。
	 */
	private static JsonArray walk(TestKit k, JsonObject spec) {
		JsonArray from = spec.getAsJsonArray("from");
		JsonArray to = spec.getAsJsonArray("to");
		k.cmd("execute in " + spec.get("dim").getAsString() + " run tp @p " + (from.get(0).getAsInt() + 0.5) + " " + from.get(1) + " "
			+ (from.get(2).getAsInt() + 0.5));
		k.ctx.waitTicks(SETTLE_TICKS);
		Agent a = k.agent();
		k.ctx.getInput().pressKey(a.control.toggleKey);
		k.ctx.waitTicks(2);
		JsonArray trips = new JsonArray();
		for (JsonArray goal : List.of(to, from)) {
			long start = System.nanoTime();
			String said = TestKit.untilDone(k, k.ai.call(k.ctx, "goto", blockagent.testkit.McpTestClient.args("x", goal.get(0).getAsInt(),
				"y", goal.get(1).getAsInt(), "z", goal.get(2).getAsInt(), "wait_sec", 1)), WALK_SECONDS);
			JsonObject trip = new JsonObject();
			trip.addProperty("to", goal.toString());
			trip.addProperty("seconds", TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start));
			trip.addProperty("arrived", said.contains("task_done: task=goto"));
			trip.addProperty("walked_only", !said.contains("placed=") && !said.contains("dug="));
			trip.addProperty("result", said);
			trips.add(trip);
		}
		if (a.session.isRunning()) {
			k.ctx.getInput().pressKey(a.control.toggleKey);
			k.ctx.waitTicks(2);
		}
		return trips;
	}

	/** 以玩家的身分與位置執行基準的函式，回傳這段時間聊天欄印出的字。 */
	private static List<String> function(TestKit k, String name, int waitTicks) {
		CHAT.clear();
		k.cmd("execute as @p at @s run function baseline:" + name);
		k.ctx.waitTicks(waitTicks);
		return List.copyOf(CHAT);
	}

	/** 換成旁觀者從各個觀看點截圖，再把玩家放回原位，下一題接著現場做。 */
	private static JsonArray shots(TestKit k, Path out, String stem, JsonArray views) throws IOException {
		ClientGameTestContext ctx = k.ctx;
		String back = ctx.computeOnClient(mc -> String.format(Locale.ROOT, "%.3f %.3f %.3f %.1f %.1f",
			mc.player.getX(), mc.player.getY(), mc.player.getZ(), mc.player.getYRot(), mc.player.getXRot()));
		k.cmd("gamemode spectator @p");
		k.cmd("effect give @p minecraft:night_vision infinite 0 true");
		JsonArray files = new JsonArray();
		int i = 0;
		for (var view : views) {
			i++;
			k.cmd("execute as @p at @s run function baseline:" + view.getAsString());
			ctx.waitTicks(SETTLE_TICKS);
			String file = stem + "-view-" + i + ".png";
			Files.copy(ctx.takeScreenshot("baseline-" + stem + "-" + i), out.resolve(file), StandardCopyOption.REPLACE_EXISTING);
			files.add(file);
		}
		k.cmd("effect clear @p minecraft:night_vision");
		k.cmd("gamemode survival @p");
		k.cmd("tp @p " + back);
		ctx.waitTicks(SETTLE_TICKS);
		return files;
	}

	/** 用正式的啟動腳本開 AI 端(非互動模式，其餘參數與平常相同)，輸出寫到檔案。 */
	private static Process launch(Path root, String words, int minutes, Path stdout, Path stderr) throws IOException {
		ProcessBuilder pb = new ProcessBuilder(root.resolve("bin/blockagent-claude").toString(), "--test-print", words);
		pb.environment().put("BLOCKAGENT_HOME", blockagent.mcp.RuntimeFile.defaultHome().toString());
		pb.environment().put("BLOCKAGENT_PLANNER_MODEL", "none");
		pb.environment().put("BLOCKAGENT_TEST_STREAM", "1");
		pb.environment().put("BLOCKAGENT_TEST_MAX_BUDGET_USD", Integer.toString(minutes * BUDGET_USD_PER_MINUTE));
		// 不給標準輸入：非互動模式沒有輸入時會先空等幾秒才開始
		pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
		pb.redirectOutput(stdout.toFile());
		pb.redirectError(stderr.toFile());
		return pb.start();
	}

	private static synchronized void hookChat() {
		if (chatHooked) return;
		chatHooked = true;
		ClientReceiveMessageEvents.GAME.register((message, overlay) -> CHAT.add(message.getString()));
	}

	private static void write(Path out, JsonObject result) throws IOException {
		Files.writeString(out.resolve("result.json"), new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(result) + "\n");
	}

	private static void deleteTree(Path dir) throws IOException {
		if (!Files.exists(dir)) return;
		try (Stream<Path> walk = Files.walk(dir)) {
			for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
		}
	}

	private static void copyTree(Path from, Path to) throws IOException {
		try (Stream<Path> walk = Files.walk(from)) {
			for (Path src : (Iterable<Path>) walk::iterator) {
				Path dst = to.resolve(from.relativize(src).toString());
				if (Files.isDirectory(src)) Files.createDirectories(dst);
				else Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
			}
		}
	}
}
