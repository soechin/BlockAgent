package blockagent.game.tasks.move;

import blockagent.Vanilla;
import blockagent.core.Event;
import blockagent.core.nav.NavOutcome;
import blockagent.core.result.ToolResult;
import blockagent.fake.FakeClient;
import blockagent.game.nav.Goals;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 導航走不下去之後 {@code goto} 怎麼收尾、怎麼回報：導航由測試指定停在哪、為什麼停({@code FakeNav})，
 * 之後的補救(上岸)與回報是正式程式，世界與按鍵移動由 {@link FakeClient} 提供。
 */
class GotoRescueFlowTest {
	private static final int FEET = 64;
	private static final BlockPos TARGET = new BlockPos(40, FEET, 0);

	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** 開始走，導航走了一個 tick 就以 {@code why} 停下；跑到結案，回傳唯一的結案事件。 */
	private static Event navStops(TaskHarness h, NavOutcome why) {
		ToolResult started = h.start(new GotoTask(h.kit, "goto", Goals.near(TARGET, 0), "40,64,0", TARGET));
		assertTrue(started.isOk(), started.text());
		h.tick();
		h.nav.outcome = why;
		h.nav.busy = false;
		for (int i = 0; i < 600 && h.runner.hasActiveTask(); i++) h.tick();
		List<Event> ended = h.drain().stream().filter(e -> e.type().equals("task_done") || e.type().equals("task_failed")).toList();
		assertEquals(1, ended.size(), "結案只回報一次：" + ended);
		return ended.getFirst();
	}

	/** 分段循環：回報說得出是部分路徑繞回原處，提示改用開路，不是叫人清障礙或換個近一點的點。 */
	@Test
	void aPartialLoopSaysSoAndPointsToMakePath() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 8, 4, FEET - 1, Blocks.STONE);
		c.standAt(0.5, FEET, 0.5);
		NavOutcome loop = new NavOutcome(1, NavOutcome.Reason.PARTIAL_LOOP, "pathfinder", 15000, 1, null, null, 6, FEET, 0,
			"partial_segment_loop: the partial routes came back to a stop already tried without getting closer (search budget 15000/15000)");

		Event end = navStops(h, loop);

		assertEquals("task_failed", end.type(), end.text());
		assertTrue(end.text().contains("code=PATH_BLOCKED") && end.text().contains("partial_segment_loop"), end.text());
		assertTrue(end.text().contains("hint=" + GotoTask.LOOP_HINT), end.text());
	}
}
