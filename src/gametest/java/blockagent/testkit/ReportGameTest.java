package blockagent.testkit;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

/**
 * 最後一個入口：前面每個類別失敗的情境都在這裡一起報。各類別自己不丟錯，一個類別失敗後面的類別照跑。
 */
@SuppressWarnings("UnstableApiUsage")
public class ReportGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		if (TestKit.FAILURES.isEmpty()) {
			System.out.println("[report] 全部通過");
			return;
		}
		throw new AssertionError(TestKit.FAILURES.size() + " 個情境失敗：\n" + String.join("\n", TestKit.FAILURES));
	}
}
