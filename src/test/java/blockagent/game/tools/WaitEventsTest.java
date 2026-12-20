package blockagent.game.tools;


import blockagent.game.Agent;
import blockagent.game.scan.TaggedBlocks;
import blockagent.Config;
import blockagent.core.Event;
import blockagent.core.EventQueue;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** wait_events 的回應不附「未讀事件摘要」：task_only=true 留下的 task_progress 要留到下次。 */
class WaitEventsTest {
	@TempDir
	Path tmp;

	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	@Test
	void conclusionWinsWhileFinishIsStillLogging() {
		var queue = new EventQueue(blockagent.core.Clock.SYSTEM);
		queue.add("task_done", Event.Level.PROMPT, "task=mine", "7");
		queue.add("user_paused", Event.Level.URGENT, "paused");
		var delivery = queue.drain();
		assertEquals(Tools.WaitState.DELIVERED, Tools.waitState(7, delivery, true));
		assertEquals(Tools.WaitState.RUNNING, Tools.waitState(8, delivery, true));
		assertEquals(Tools.WaitState.LOOK_UP, Tools.waitState(8, delivery, false));
	}

	@Test
	void waitEventsResponseLeavesQueuedEventsAlone() throws Exception {
		Agent a = new Agent(new Config(), tmp);
		a.events.add(EventQueue.TASK_PROGRESS, Event.Level.BATCH, "task=mine mined=2/8");
		// wait_events 自己決定送哪些事件；task_only=true 逾時時留下的 task_progress 不能被回應尾巴倒出去
		assertEquals("", a.unreadSummary("wait_events"));
		assertEquals(1, a.events.size(), "task_progress 要留在佇列裡");
		// 其他工具的回應照樣附上未讀事件
		assertTrue(a.unreadSummary("get_self").contains("task_progress: task=mine mined=2/8"));
		assertEquals(0, a.events.size());
	}

	@Test
	void taskOnlyWithoutTaskReturnsPendingOnce() throws Exception {
		Agent a = new Agent(new Config(), tmp);
		a.events.add(EventQueue.TASK_PROGRESS, Event.Level.BATCH, "task=mine mined=2/8");
		JsonObject args = new JsonObject();
		args.addProperty("task_only", true);
		args.addProperty("max_wait_sec", 1);
		// 沒有任務時立即回傳待送事件(S5.1)，而且只出現一次
		String text = a.tools.call("wait_events", args).text();
		assertEquals(1, text.split("task_progress:", -1).length - 1, text);
		assertEquals(0, a.events.size());
	}

	@Test
	void handledTaskWaitDoesNotDrainQueuedProgress() {
		var reg = new blockagent.mcp.ToolRegistry();
		var events = new EventQueue(blockagent.core.Clock.SYSTEM);
		events.add(EventQueue.TASK_PROGRESS, Event.Level.BATCH, "task=mine mined=3/8");
		reg.setResponseSuffix(name -> EventQueue.render(events.drainAll(), events.takeDroppedCount()));

		// 模擬 taskTool 帶 wait_sec > 0 逾時：透過 withSuffixHandled 回傳，不應把佇列裡的 task_progress 倒出來(P3-M11)
		reg.register("mine_wait", "test", new JsonObject(),
			args -> blockagent.core.result.ToolResult.ok("OK started").withSuffixHandled("WAIT task_running task=mine task_id=1 waited=30s"));
		// 模擬 wait_sec == 0(一般回傳)：照常附上未讀事件
		reg.register("mine_nowait", "test", new JsonObject(),
			args -> blockagent.core.result.ToolResult.ok("OK started"));

		String waited = reg.call("mine_wait", new JsonObject()).text();
		assertFalse(waited.contains("task_progress:"), "withSuffixHandled 不可倒出 task_progress：" + waited);
		assertEquals(1, events.size(), "task_progress 仍應留在佇列裡");

		String immediate = reg.call("mine_nowait", new JsonObject()).text();
		assertTrue(immediate.contains("task_progress: task=mine mined=3/8"), "一般工具仍應附未讀事件：" + immediate);
		assertEquals(0, events.size());
	}

	@Test
	void naturalLogPathExcludesStrippedAndWoodBlocks() {
		assertTrue(TaggedBlocks.isNaturalLogPath("oak_log"));
		assertTrue(TaggedBlocks.isNaturalLogPath("spruce_log"));
		assertTrue(TaggedBlocks.isNaturalLogPath("crimson_stem"));
		assertFalse(TaggedBlocks.isNaturalLogPath("stripped_spruce_log"));
		assertFalse(TaggedBlocks.isNaturalLogPath("stripped_spruce_wood"));
		assertFalse(TaggedBlocks.isNaturalLogPath("spruce_wood"));
		assertFalse(TaggedBlocks.isNaturalLogPath("warped_hyphae"));
		assertFalse(TaggedBlocks.isNaturalLogPath("stripped_crimson_hyphae"));
	}

	@Test
	void splitSpecsKeepsCommasInsideFilters() {
		assertEquals(java.util.List.of("stone_pickaxe", "potion[name=a,b]", "golden_sword"),
			Tools.splitSpecs(" stone_pickaxe, potion[name=a,b] ,golden_sword,"));
		assertThrows(blockagent.mcp.Args.BadArgument.class, () -> Tools.splitSpecs(" , "));
	}

	@Test
	void parseBlockGroupSupportsCommonGroups() {
		assertTrue(Tools.parseBlockGroup("chests").contains(net.minecraft.world.level.block.Blocks.BARREL));
		assertTrue(Tools.parseBlockGroup("furnaces").contains(net.minecraft.world.level.block.Blocks.SMOKER));
		assertEquals(net.minecraft.tags.BlockTags.BEDS, Tools.blockGroupTag("bed"));
		assertEquals(net.minecraft.tags.BlockTags.BEDS, Tools.blockGroupTag("beds"));
		assertEquals(net.minecraft.tags.BlockTags.DOORS, Tools.blockGroupTag("door"));
		assertEquals(net.minecraft.tags.BlockTags.DOORS, Tools.blockGroupTag("doors"));
		assertEquals(net.minecraft.tags.BlockTags.WOOL, Tools.blockGroupTag("wool"));
		assertEquals(net.minecraft.tags.BlockTags.PLANKS, Tools.blockGroupTag("planks"));
		assertEquals(net.minecraft.tags.BlockTags.LEAVES, Tools.blockGroupTag("leaves"));
		assertNull(Tools.blockGroupTag("stone"));
	}

	@Test
	void waitRunningLineIncludesProgressAndUnstuckCount() {
		assertEquals("WAIT task_running task=mine task_id=1 block=log mined=11/12 waited=30s",
			Tools.waitRunningLine("mine", 1, "block=log mined=11/12", 30, 0));
		assertEquals("WAIT task_running task=mine task_id=1 block=log mined=11/12 waited=30s unstuck=2",
			Tools.waitRunningLine("mine", 1, "block=log mined=11/12", 30, 2));
		assertEquals("WAIT task_running task=goto task_id=2",
			Tools.waitRunningLine("goto", 2, "-", -1, 0));
	}

	@Test
	void effectiveWaitSecCapsOnlyWhenIdleAndRunning() {
		// 執行中且無背景任務、無反射：上限縮至 IDLE_MAX_WAIT_SEC(10s)
		assertEquals(Tools.IDLE_MAX_WAIT_SEC, Tools.effectiveWaitSec(60, true, false, false));
		assertEquals(5, Tools.effectiveWaitSec(5, true, false, false));
		// 有任務、有反射、或暫停/待命時：保留原本秒數
		assertEquals(60, Tools.effectiveWaitSec(60, true, true, false));
		assertEquals(60, Tools.effectiveWaitSec(60, true, false, true));
		assertEquals(60, Tools.effectiveWaitSec(60, false, false, false));
	}

	@Test
	void idleCapIsShownWhenTheWaitWasShortened() {
		int cap = Tools.IDLE_MAX_WAIT_SEC;
		// 要 30 秒、閒置只等了 10 秒就沒事件回來：標出實際上限，AI 才分得出不是等滿 30 秒
		String capped = Tools.idleCapped("OK no_events waited=" + cap + "s", cap, 30);
		assertTrue(capped.startsWith("OK no_events waited=" + cap + "s max_wait_sec=" + cap + " "), capped);
		assertTrue(capped.contains("hint=idle (no task running)"), capped);
		// 沒被截短、或等到了事件：原樣回傳
		assertEquals("OK no_events waited=5s", Tools.idleCapped("OK no_events waited=5s", 5, 5));
		assertEquals("[EVENTS]\n[PROMPT] chat: hi", Tools.idleCapped("[EVENTS]\n[PROMPT] chat: hi", cap, 30));
	}
}
