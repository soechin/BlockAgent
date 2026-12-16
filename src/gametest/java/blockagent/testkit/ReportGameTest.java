package blockagent.testkit;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

import java.util.List;

/**
 * 單一入口：依世界類型分組依序執行所有遊戲測試類別，讓共享世界池在整輪中保持開啟不重複重開世界；
 * 結束時統一關閉世界池並集中回報所有失敗情境。
 */
@SuppressWarnings("UnstableApiUsage")
public class ReportGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		var wanted = TestKit.wantedCases();
		for (String name : TestKit.DEFERRED) {
			if (wanted == null || wanted.remove(name)) System.out.println("[defer] " + name);
		}
		if (wanted != null && !wanted.isEmpty()) System.out.println("[plan] " + TestKit.repeatCount() + " " + String.join(",", wanted));
		List<FabricClientGameTest> suites = List.of(
			new SmokeGameTest(),
			new ReflexGameTest(),
			new RangedGameTest(),
			new TaskGameTest(),
			new ItemGameTest(),
			new ObserveGameTest(),
			new RulesGameTest(),
			new MeleeGameTest(),
			new MobCombatGameTest(),
			new DragonGameTest(),
			new NetherEndGameTest(),
			new NaturalCombatGameTest(),
			new SessionGameTest(),
			new ServerAndCreativeGameTest(),
			new BaselineGameTest(),
			new VillageWalkGameTest()
		);
		try {
			for (FabricClientGameTest suite : suites) {
				suite.runTest(ctx);
			}
		} finally {
			NavBaseline.finish();
			TestKit.closeWorldPool();
		}
		for (String missing : TestKit.casesNotRun()) TestKit.FAILURES.add("-PtestCase 點名的情境沒有跑到：" + missing);
		System.out.println("[complete] failures=" + TestKit.FAILURES.size());
		if (TestKit.FAILURES.isEmpty()) {
			System.out.println("[report] 全部通過");
			return;
		}
		throw new AssertionError(TestKit.FAILURES.size() + " 個情境失敗：\n" + String.join("\n", TestKit.FAILURES));
	}
}
