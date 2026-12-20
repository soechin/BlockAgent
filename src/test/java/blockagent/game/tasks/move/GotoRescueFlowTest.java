package blockagent.game.tasks.move;

import blockagent.Vanilla;
import blockagent.core.Event;
import blockagent.core.nav.NavOutcome;
import blockagent.core.result.ToolResult;
import blockagent.fake.FakeClient;
import blockagent.core.nav.MoveKind;
import blockagent.game.nav.Goals;
import blockagent.game.step.ShoreExit;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

	/** 開始走；導航每次被叫去走，走一個 tick 就以 {@code why} 停下(版本換成那一趟的)。跑到結案，回傳唯一的結案事件。 */
	private static Event navStops(TaskHarness h, NavOutcome why) {
		ToolResult started = h.start(new GotoTask(h.kit, "goto", Goals.near(TARGET, 0), "40,64,0", TARGET));
		assertTrue(started.isOk(), started.text());
		int answered = 0;
		for (int i = 0; i < 1200 && h.runner.hasActiveTask(); i++) {
			h.tick();
			if (h.nav.busy && h.nav.started > answered) {
				answered = h.nav.started;
				h.nav.outcome = new NavOutcome(h.nav.version, why.reason(), why.decidedBy(), why.expandedNodes(), why.phase(),
					why.missingDriver(), why.failedMove(), why.failedX(), why.failedY(), why.failedZ(), why.detail());
				h.nav.busy = false;
			}
		}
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

	/** 2026-12-19 地底那一次：游泳那一步逾時、導航以執行受阻結案(重算兩次之後)。 */
	private static final NavOutcome SWIM_TIMEOUT = NavOutcome.executionBlocked(1, MoveKind.SWIM, 1, FEET, 0, "step_timeout:SWIM ticks=50");

	/** 地底：石頭地板與 2 格高的屋頂(整片看不到天空)，人站在一格深的淺水裡。 */
	private static FakeClient underground(TaskHarness h) {
		FakeClient c = new FakeClient(h);
		c.floor(-6, -6, 10, 6, FEET - 1, Blocks.STONE);
		c.floor(-6, -6, 10, 6, FEET + 2, Blocks.STONE);
		for (int x = -1; x <= 1; x++) {
			for (int z = -1; z <= 1; z++) c.block(new BlockPos(x, FEET, z), Blocks.WATER);
		}
		c.standAt(0.5, FEET, 0.5);
		return c;
	}

	/** 地底的淺水旁邊就有乾地：照樣沿水面走上岸，再走還是走不到時回報導航的真正原因。 */
	@Test
	void undergroundShallowWaterStillWalksAshoreAndReportsTheRealCause() {
		TaskHarness h = new TaskHarness();
		FakeClient c = underground(h);
		assertFalse(c.level.canSeeSky(new BlockPos(0, FEET + 1, 0)), "佈置：屋頂要遮住天空");

		Event end = navStops(h, SWIM_TIMEOUT);

		assertEquals("task_failed", end.type(), end.text());
		assertTrue(end.text().contains("step_timeout:SWIM"), "回報導航停下的真正原因：" + end.text());
		assertTrue(ShoreExit.onDryGround(c.mc), "應已上岸：" + c.player.position() + " " + end.text());
		assertEquals(2, h.nav.started, "上岸後再走一次：" + end.text());
	}

	/** 地底的淺水四面是牆、沒有岸：回報導航的真正原因，也說上不了岸。 */
	@Test
	void undergroundWaterWithNoShoreReportsTheRealCauseAndThatItIsStuck() {
		TaskHarness h = new TaskHarness();
		FakeClient c = underground(h);
		for (int x = -2; x <= 2; x++) {
			for (int z = -2; z <= 2; z++) {
				if (Math.abs(x) == 2 || Math.abs(z) == 2) {
					c.block(new BlockPos(x, FEET, z), Blocks.STONE);
					c.block(new BlockPos(x, FEET + 1, z), Blocks.STONE);
				}
			}
		}

		Event end = navStops(h, SWIM_TIMEOUT);

		assertEquals("task_failed", end.type(), end.text());
		assertTrue(end.text().contains("step_timeout:SWIM"), "回報導航停下的真正原因：" + end.text());
		assertTrue(end.text().contains(ShoreExit.NO_ROUTE_REASON) && end.text().contains("hint=" + ShoreExit.NO_ROUTE_HINT), end.text());
	}

	/** 深水池：實心台地中間挖出 {@code half} 格半徑、4 格深的方形水池，人浮在正中央的水面上。 */
	private static FakeClient deepPool(TaskHarness h, int half) {
		FakeClient c = new FakeClient(h);
		int edge = half + 4;
		for (int y = FEET - 5; y < FEET; y++) c.floor(-edge, -edge, edge, edge, y, Blocks.STONE);
		for (int y = FEET - 4; y < FEET; y++) c.floor(-half, -half, half, half, y, Blocks.WATER);
		c.standAt(0.5, FEET - 1, 0.5);
		return c;
	}

	/** 開始走；往目的地的每一趟導航走一個 tick 就以 {@code why} 停下，上岸那一趟交給替身沿正式尋路器的路線游。跑到結案，回傳唯一的結案事件。 */
	private static Event onlyGotoLegsStop(TaskHarness h, NavOutcome why) {
		var gotoGoal = Goals.near(TARGET, 0);
		ToolResult started = h.start(new GotoTask(h.kit, "goto", gotoGoal, "40,64,0", TARGET));
		assertTrue(started.isOk(), started.text());
		int answered = 0;
		for (int i = 0; i < 1200 && h.runner.hasActiveTask(); i++) {
			h.tick();
			if (h.nav.busy && h.nav.started > answered && gotoGoal.equals(h.nav.goal)) {
				answered = h.nav.started;
				h.nav.outcome = new NavOutcome(h.nav.version, why.reason(), why.decidedBy(), why.expandedNodes(), why.phase(),
					why.missingDriver(), why.failedMove(), why.failedX(), why.failedY(), why.failedZ(), why.detail());
				h.nav.busy = false;
			}
		}
		List<Event> ended = h.drain().stream().filter(e -> e.type().equals("task_done") || e.type().equals("task_failed")).toList();
		assertEquals(1, ended.size(), "結案只回報一次：" + ended);
		return ended.getFirst();
	}

	/** 浮在深水池中央、岸在 5 格外：交給導航游到最近的站位，上了岸再走；還是走不到時回報導航停下的真正原因。 */
	@Test
	void deepWaterSwimsToTheNearestFootholdThenReportsTheRealCause() {
		TaskHarness h = new TaskHarness();
		FakeClient c = deepPool(h, 4);
		c.ticksPerBlock = 4;

		Event end = onlyGotoLegsStop(h, SWIM_TIMEOUT);

		assertEquals("task_failed", end.type(), end.text());
		assertTrue(end.text().contains("step_timeout:SWIM"), "回報導航停下的真正原因：" + end.text());
		assertTrue(ShoreExit.standing(c.mc) && !ShoreExit.inWater(c.mc), "應已游上岸：" + c.player.position() + " " + end.text());
		assertTrue(h.nav.started >= 3, "游上岸之後再走一次：started=" + h.nav.started + " " + end.text());
	}

	/** 四周到範圍外都是深水：回報導航停下的真正原因，也說範圍內沒有站位。 */
	@Test
	void deepWaterWithNoFootholdInRangeReportsIt() {
		TaskHarness h = new TaskHarness();
		FakeClient c = deepPool(h, ShoreExit.FOOTHOLD_RADIUS + 2);
		c.ticksPerBlock = 4;

		Event end = onlyGotoLegsStop(h, SWIM_TIMEOUT);

		assertEquals("task_failed", end.type(), end.text());
		assertTrue(end.text().contains("step_timeout:SWIM"), "回報導航停下的真正原因：" + end.text());
		assertTrue(end.text().contains(ShoreExit.NO_FOOTHOLD_REASON) && end.text().contains("hint=" + ShoreExit.NO_ROUTE_HINT), end.text());
		assertEquals(1, h.nav.started, "沒有站位就不叫導航游：" + end.text());
	}
}
