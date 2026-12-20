package blockagent.game.tasks.move;

import blockagent.core.Event;
import blockagent.fake.FakeClient;
import blockagent.game.nav.NavTrace;
import blockagent.game.nav.OwnNav;
import blockagent.game.nav.PathPolicy;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;

import java.util.List;
import java.util.Map;

/** 接上正式導航({@link OwnNav})與 {@link FakeClient} 的 {@code goto} 任務骨架。 */
final class GotoRig implements AutoCloseable {
	final TaskHarness h;
	final FakeClient fc;
	/** 導航准拆哪些方塊(正式程式是 {@code RuleGuard.canPathBreak})；預設都不准。 */
	PathPolicy.BreakRule breaks = (_, _, _, _) -> false;
	/** 政策裡會燒到的格子與成本倍數(正式程式由 {@code BurnEdges} 算)；預設沒有，案例途中換掉就是危險出現在路上。 */
	Map<BlockPos, Double> burns = Map.of();
	private OwnNav nav;

	GotoRig() {
		h = new TaskHarness((claims, body, hands, guard, tracker, log) -> {
			nav = new OwnNav(this::policy, () -> false, this::tickNow, claims, body, hands, guard, tracker, log,
				_ -> false, _ -> { }, new NavTrace(null));
			return nav;
		});
		fc = new FakeClient(h);
		h.afterTasks = () -> {
			nav.sync();
			nav.tick(fc.mc);
			h.kit.hands.commit(fc.mc);
		};
	}

	private long tickNow() {
		return h.tick;
	}

	/** 與正式程式相同：導航照執行中的任務宣告的要求走；地圖沒有不准墊腳的格子，拆不拆照 {@link #breaks}，會燒到的格子照 {@link #burns}。 */
	private PathPolicy policy() {
		return new PathPolicy(h.runner.runningPolicy().path().get(), (_, _, _) -> false, breaks,
			List.of(), burns, List.of(), false);
	}

	/** 跑到任務結案，回傳結案事件的類型與內容。 */
	String runToEnd(int maxTicks) {
		for (int i = 0; i < maxTicks && h.runner.current() != null; i++) h.tick();
		if (h.runner.current() != null) return "still running at " + fc.player.blockPosition().toShortString();
		List<Event> ended = h.drain().stream().filter(e -> e.type().equals("task_done") || e.type().equals("task_failed")).toList();
		return ended.isEmpty() ? "no end event" : ended.get(0).type() + " " + ended.get(0).text();
	}

	@Override
	public void close() {
		FakeClient.release();
	}
}
