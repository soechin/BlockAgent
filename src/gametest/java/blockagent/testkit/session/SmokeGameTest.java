package blockagent.testkit.session;

import blockagent.testkit.McpTestClient;
import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.core.Session;
import blockagent.game.Agent;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

import static blockagent.testkit.TestKit.check;

/**
 * 模組載得起來：進世界是 READY、MCP 有回應、工具清單和快照一致、按鍵有翻譯、READY 時不接受動作、暫停鍵切換並通知。不呼叫 AI。
 */
@SuppressWarnings("UnstableApiUsage")
public class SmokeGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "SmokeGameTest");
		try (var arena = suite.arena(TestKit::myPos).freshOnRepeat()) {
			arena.test("loads", (k, c) -> loads(k.ctx));
		}
		suite.finish();
	}

	public static java.nio.file.Path projectRoot() {
		for (java.nio.file.Path p = java.nio.file.Path.of("").toAbsolutePath(); p != null; p = p.getParent()) {
			if (java.nio.file.Files.exists(p.resolve("settings.gradle"))) return p;
		}
		throw new AssertionError("找不到專案根目錄(settings.gradle)");
	}

	/** 簡化：進的是超平坦單人世界；MCP 由測試用戶端直接打 HTTP，不經過模型；按鍵用測試 API 送，不是真的鍵盤。 */
	private void loads(ClientGameTestContext ctx) throws Exception {
		Agent a = Agent.get();
		check(a != null, "Agent 沒有建立");
		check(a.session.state() == Session.State.READY, "進入世界後應該是 READY，實際是 " + a.session.state());

		McpTestClient c = McpTestClient.fromRuntimeFile();
		// 工具清單快照：CLI 測試用它來比對 Claude Code 和 Codex 實際看到的工具
		var tools = c.listTools();
		// 快照從專案根目錄找(遊戲測試的工作目錄在 build 底下)；找不到就失敗，不自己建一份
		java.nio.file.Path snap = projectRoot().resolve("src/test/resources/blockagent/tools-snapshot.json");
		check(java.nio.file.Files.exists(snap), "找不到工具清單快照：" + snap);
		String json = new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(tools.getAsJsonArray("tools")) + "\n";
		if (!java.nio.file.Files.readString(snap).equals(json)) {
			java.nio.file.Files.writeString(snap.resolveSibling("tools-snapshot.actual.json"), json);
			throw new AssertionError("工具清單和 " + snap + " 不同(新的寫在 tools-snapshot.actual.json)，確認後覆蓋快照");
		}

		// 按鍵要有翻譯，控制設定裡才不會顯示原始的 key.blockagent.*
		check(ctx.computeOnClient(mc -> net.minecraft.locale.Language.getInstance().has("key.blockagent.toggle")
			&& net.minecraft.locale.Language.getInstance().has("key.category.blockagent.main")), "BlockAgent 的按鍵沒有翻譯");

		var self = c.call(ctx, "get_self");
		check(self.ok(), "get_self 失敗：" + self.text());

		var paused = c.call(ctx, "goto", McpTestClient.args("x", 0, "y", 64, "z", 0));
		check(!paused.ok() && "PAUSED".equals(paused.code()), "READY 時動作工具應該回傳 PAUSED，實際：" + paused.text());

		ctx.getInput().pressKey(a.control.toggleKey);
		ctx.waitTicks(2);
		check(a.session.state() == Session.State.RUNNING, "按暫停鍵後應該是 RUNNING，實際是 " + a.session.state());

		ctx.getInput().pressKey(a.control.toggleKey);
		ctx.waitTicks(2);
		check(a.session.state() == Session.State.PAUSED, "再按一次應該是 PAUSED，實際是 " + a.session.state());
		var ev = c.call(ctx, "wait_events", McpTestClient.args("max_wait_sec", 3));
		check(ev.text().contains("[URGENT] user_paused:"), "應該收到 user_paused 事件：" + ev.text());
		System.out.println("[ok] SmokeGameTest");
	}
}
