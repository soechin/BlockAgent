package blockagent.game.tasks;

import blockagent.core.Event;
import blockagent.core.EventQueue;
import blockagent.core.body.Channel;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.core.result.ToolResult;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 任務排程的生命週期：開始、結案、暫停與恢復、逾時、取消、換任務，以及與反射交接通道。 */
class TaskRunnerTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	private static List<Event> conclusions(TaskHarness h) {
		return h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals(EventQueue.TASK_PROGRESS)).toList();
	}

	@Test
	void reportsDoneOneTickAfterTheLastStep() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		t.step = n -> n < 3 ? Outcome.PENDING : Outcome.OK;
		t.result = "got=1";

		ToolResult started = h.start(t);
		assertTrue(started.isOk());
		assertTrue(started.text().startsWith("OK started task=probe task_id=1"), started.text());

		h.ticks(3);
		assertTrue(h.runner.hasActiveTask(), "最後一步做完的那個 tick 還不回報，讓送出的點擊先到伺服器");
		assertTrue(conclusions(h).isEmpty());

		h.tick();
		assertFalse(h.runner.hasActiveTask());
		List<Event> done = conclusions(h);
		assertEquals(1, done.size());
		assertEquals("task_done", done.get(0).type());
		assertEquals(Event.Level.PROMPT, done.get(0).level());
		assertEquals("task=probe ticks=3 got=1 task_id=1", done.get(0).text());
		assertEquals("task_done", h.runner.result(1).type());
		assertEquals(3, t.stepTicks, "結案的那個 tick 不再推進步驟");

		h.ticks(5);
		assertTrue(conclusions(h).isEmpty(), "結果只回報一次");
	}

	@Test
	void finishingReleasesStepsThenTidiesThenHandsTheBodyOver() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		t.step = _ -> Outcome.OK;
		h.start(t);
		h.calls.clear();

		h.ticks(2);

		assertEquals(List.of("probe.tick", "probe.release", "probe.tidy", "handOver " + Channel.ALL), h.calls);
	}

	@Test
	void stepFailureKeepsItsCodeReasonAndHint() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		t.step = _ -> Outcome.unmet(ErrorCode.PATH_BLOCKED, "cannot reach the field").hint("check the way with inspect_area");
		h.start(t);

		h.tick();

		List<Event> failed = conclusions(h);
		assertEquals(1, failed.size());
		assertEquals("task_failed", failed.get(0).type());
		assertEquals("task=probe code=PATH_BLOCKED ticks=1 task_id=1 | cannot reach the field | hint=check the way with inspect_area",
			failed.get(0).text());
		assertEquals(List.of("task_failed probe PATH_BLOCKED cannot reach the field"), h.problems);
	}

	@Test
	void stepThatThrowsEndsTheTaskAsInternal() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		t.step = _ -> {
			throw new IllegalStateException("boom");
		};
		h.start(t);

		h.tick();

		assertEquals(ErrorCode.INTERNAL, t.failCode());
		assertFalse(h.runner.hasActiveTask());
		assertEquals(1, conclusions(h).size());
	}

	@Test
	void tidyThatThrowsStillConcludesAndClearsTheTask() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		t.step = _ -> Outcome.OK;
		t.onTidy = () -> {
			throw new IllegalStateException("menu gone");
		};
		h.start(t);

		h.ticks(2);

		assertNull(h.runner.current());
		assertNull(h.runner.pendingResult());
		assertEquals("task_done", conclusions(h).get(0).type());
		assertEquals("handOver " + Channel.ALL, h.calls.getLast(), "收拾失敗也要把身體交還");
	}

	@Test
	void suspendReleasesAndTidiesThenStopsTickingUntilResumed() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		h.start(t);
		h.ticks(2);
		h.calls.clear();

		h.reflexBegins(EnumSet.of(Channel.MOVE));
		assertFalse(h.runner.hasRunningTask());
		assertTrue(h.runner.hasActiveTask());
		assertEquals(List.of("probe.release", "probe.tidy", "handOver " + EnumSet.of(Channel.LOOK, Channel.HANDS)), h.calls,
			"反射拿走的通道是它在用，不替它收");

		h.ticks(10);
		assertEquals(2, t.stepTicks, "暫停期間不推進");

		h.reflexEnds();
		h.tick();
		assertEquals(3, t.stepTicks);
		assertEquals(1, t.flowsBuilt, "恢復後沿用同一份流程，從第一步照當下狀態重走");
	}

	@Test
	void pausedTimeDoesNotCountTowardTheTimeout() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h).timeout(10);
		h.start(t);
		h.ticks(6);

		h.reflexBegins(Channel.ALL);
		h.tick += 500;
		h.reflexEnds();

		h.ticks(4);
		assertTrue(t.running(), "已經過 10 tick(不含暫停的 500)，還在期限內");
		h.tick();
		assertEquals(ErrorCode.TIMEOUT, t.failCode());
	}

	@Test
	void pausedTimeDoesNotCountAsTimeWithoutProgress() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		h.start(t);
		h.ticks(3);
		t.markProgress();
		h.ticks(2);

		h.reflexBegins(Channel.ALL);
		h.tick += 500;
		h.reflexEnds();

		assertEquals(2, t.ticksSinceProgress());
	}

	@Test
	void timesOutOnlyAfterTheLimitHasPassed() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h).timeout(10);
		h.start(t);

		h.ticks(10);
		assertTrue(t.running(), "剛好滿期限的那個 tick 還照常推進");
		assertEquals(10, t.stepTicks);

		h.tick();
		assertEquals(ErrorCode.TIMEOUT, t.failCode());
		assertEquals(10, t.stepTicks, "逾時的那個 tick 不再推進步驟");
		assertTrue(conclusions(h).get(0).text().contains("code=TIMEOUT"));
	}

	@Test
	void taskMayExtendItsOwnTimeoutToWrapUp() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h).timeout(10);
		t.extendBy = 5;
		h.start(t);

		h.ticks(11);
		assertTrue(t.running(), "任務自己延長了期限");
		assertEquals(11, t.stepTicks, "延長之後同一個 tick 照常推進");

		t.extendBy = 0;
		h.ticks(4);
		assertTrue(t.running());
		h.tick();
		assertEquals(ErrorCode.TIMEOUT, t.failCode());
	}

	@Test
	void cancelConcludesOnceAndReleasesTheTask() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		h.start(t);
		h.ticks(2);
		h.calls.clear();

		h.runner.cancel("stopped by the user");

		assertEquals(Task.Status.CANCELLED, t.status());
		assertEquals(List.of("dropUnstuck task_cancelled", "probe.release", "probe.tidy", "handOver " + Channel.ALL), h.calls);
		List<Event> ended = conclusions(h);
		assertEquals(1, ended.size());
		assertEquals("task_cancelled", ended.get(0).type());
		assertEquals("task=probe ticks=2 task_id=1 | stopped by the user", ended.get(0).text());

		h.runner.cancel("again");
		h.ticks(3);
		assertTrue(conclusions(h).isEmpty());
	}

	@Test
	void cancelWhileSuspendedLeavesTheBodyToTheReflex() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		h.start(t);
		h.tick();
		h.reflexBegins(Channel.ALL);
		h.calls.clear();

		h.runner.cancel("stopped by the user");

		assertEquals(List.of("dropUnstuck task_cancelled", "probe.release", "probe.tidy"), h.calls, "反射正拿著身體，不替它收");
		assertEquals("task_cancelled", conclusions(h).get(0).type());

		h.reflexEnds();
		h.ticks(2);
		assertTrue(conclusions(h).isEmpty());
	}

	@Test
	void taskThatEndsWhenInterruptedReportsWhenTheReflexIsOver() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		t.declare = b -> b.endsWhenInterrupted(() -> Outcome.lost(ErrorCode.INTERRUPTED, "the fish got away"));
		h.start(t);
		h.tick();

		h.reflexBegins(Channel.ALL);
		assertFalse(t.running());
		h.ticks(3);
		assertTrue(conclusions(h).isEmpty(), "反射還沒結束前不回報");

		h.reflexEnds();
		List<Event> failed = conclusions(h);
		assertEquals(1, failed.size());
		assertTrue(failed.get(0).text().contains("| the fish got away"), failed.get(0).text());
	}

	@Test
	void reflexInterruptEndsTheTaskWithTheGivenReason() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		h.start(t);
		h.tick();

		h.runner.interrupt(ErrorCode.PATH_BLOCKED, "stuck three times", "try another route");

		assertNull(h.runner.current());
		assertEquals("task=probe code=PATH_BLOCKED ticks=1 task_id=1 | stuck three times | hint=try another route", conclusions(h).get(0).text());
	}

	@Test
	void taskUsingAChannelTheReflexHoldsIsPausedUntilTheReflexEnds() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		boolean[] needsHands = {false};
		t.step = _ -> {
			if (needsHands[0]) h.claims.need(Channel.HANDS);
			return Outcome.PENDING;
		};
		h.start(t);
		h.tick();
		// 任務這一步只宣告用腳，反射拿手時兩邊並行
		h.reflexBegins(Channel.NONE);
		h.claims.take(EnumSet.of(Channel.HANDS));
		assertTrue(h.runner.hasRunningTask());
		h.calls.clear();

		needsHands[0] = true;
		h.tick();

		assertFalse(h.runner.hasRunningTask(), "出口丟出 Preempted，排程器要求暫停");
		assertEquals(List.of("probe.tick", "probe.release", "probe.tidy", "handOver " + EnumSet.of(Channel.MOVE, Channel.LOOK)), h.calls);
		assertTrue(t.running());

		h.reflexEnds();
		h.tick();
		assertTrue(h.runner.hasRunningTask());
		assertEquals(3, t.stepTicks);
	}

	@Test
	void startingWhileBusyIsRefusedUnlessItReplaces() {
		TaskHarness h = new TaskHarness();
		ProbeTask first = new ProbeTask(h, "first");
		h.start(first);
		h.tick();

		ToolResult busy = h.runner.start(new ProbeTask(h, "second"), false, "");
		assertFalse(busy.isOk());
		assertTrue(busy.text().startsWith("ERR BUSY"), busy.text());
		assertSame(first, h.runner.current());

		ProbeTask third = new ProbeTask(h, "third");
		assertTrue(h.runner.start(third, true, "").isOk());
		assertSame(third, h.runner.current());
		assertEquals(Task.Status.CANCELLED, first.status());
		List<Event> ended = conclusions(h);
		assertEquals(1, ended.size());
		assertEquals("task=first ticks=1 task_id=1 | replaced by third", ended.get(0).text());

		h.tick();
		assertEquals(1, third.stepTicks);
		assertEquals(1, first.stepTicks, "被換掉的任務不再推進");
	}

	@Test
	void reflexHoldingTheBodyRefusesNewTasks() {
		TaskHarness h = new TaskHarness();
		h.holdingReflex = "defend";

		ToolResult busy = h.start(new ProbeTask(h));

		assertFalse(busy.isOk());
		assertTrue(busy.text().contains("reflex=defend"), busy.text());
		assertNull(h.runner.current());
	}

	@Test
	void walkingTaskIsRefusedWhileRidingWithoutCancellingTheCurrentOne() {
		TaskHarness h = new TaskHarness();
		ProbeTask first = new ProbeTask(h, "first");
		h.start(first);
		h.riding = "boat#7";
		ProbeTask walker = new ProbeTask(h, "walker");
		walker.declare = b -> b.onFoot();

		ToolResult refused = h.runner.start(walker, true, "");

		assertFalse(refused.isOk());
		assertTrue(refused.text().contains("riding=boat#7"), refused.text());
		assertSame(first, h.runner.current());
		assertTrue(first.running());
	}

	@Test
	void changingDimensionEndsTasksThatDoNotCrossDimensions() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		h.start(t);
		h.tick();

		h.dimension = Level.NETHER;
		h.tick();

		assertEquals(ErrorCode.INTERRUPTED, t.failCode());
		assertTrue(t.failReason().contains("minecraft:the_nether"), t.failReason());
		assertEquals(1, t.stepTicks);
	}

	@Test
	void taskDeclaredToCrossDimensionsKeepsRunning() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		t.declare = b -> b.crossesDimensions(true);
		h.start(t);

		h.dimension = Level.NETHER;
		h.ticks(2);

		assertTrue(t.running());
		assertEquals(2, t.stepTicks);
	}

	@Test
	void taskFinishedDuringStartAnswersDirectlyWithoutAnEvent() {
		TaskHarness h = new TaskHarness();
		Task instant = new Task(h.kit, "instant") {
			@Override
			protected void start(net.minecraft.client.Minecraft mc) {
				done("already=true");
			}

			@Override
			public String describe() {
				return "instant";
			}

			@Override
			public String progress() {
				return "";
			}

			@Override
			protected blockagent.game.step.Step flow(net.minecraft.client.Minecraft mc) {
				throw new AssertionError("開始時就結束的任務不該建立流程");
			}
		};

		ToolResult r = h.start(instant);

		assertTrue(r.isOk());
		assertEquals("OK done task_id=1 task=instant already=true", r.text());
		assertNull(h.runner.current());
		assertTrue(conclusions(h).isEmpty(), "結果已經直接回給呼叫端，不再另外送事件");
		assertNotNull(h.runner.result(1));
	}

	@Test
	void sendsAProgressEventEveryFifteenSecondsAndDropsItOnConclusion() {
		TaskHarness h = new TaskHarness();
		ProbeTask t = new ProbeTask(h);
		h.start(t);

		h.ticks(299);
		assertTrue(h.drain().isEmpty());
		h.tick();
		List<Event> progress = h.drain();
		assertEquals(1, progress.size());
		assertEquals(EventQueue.TASK_PROGRESS, progress.get(0).type());
		assertEquals(Event.Level.BATCH, progress.get(0).level());

		h.ticks(300);
		h.runner.cancel("stopped by the user");
		assertEquals(List.of("task_cancelled"), h.drain().stream().map(Event::type).toList(), "結案時還沒送出的進度事件已經過時");
	}
}
