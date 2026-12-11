package blockagent.game;

import blockagent.Config;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 規劃結果送回遊戲、plan 工具和事件上的步驟提醒(docs/SPEC.md S5.6、S11.7)。 */
class PlanFlowTest {
	private static final Planning.Location HERE = new Planning.Location(1, "minecraft:overworld");
	@TempDir
	Path tmp;

	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	private static JsonObject result(String goal, String... steps) {
		JsonObject o = new JsonObject();
		o.addProperty("goal", goal);
		o.addProperty("recommendation", "先求安全");
		o.add("basis", HERE.basis(0));
		JsonArray arr = new JsonArray();
		for (String s : steps) arr.add(s);
		o.add("steps", arr);
		return o;
	}

	private static JsonObject args(String action) {
		JsonObject o = new JsonObject();
		o.addProperty("action", action);
		return o;
	}

	@Test
	void plannerResultBecomesThePlanAndToolAdvancesIt() throws Exception {
		Agent a = new Agent(new Config(), tmp);
		assertEquals("not in a world", a.planning.accept(result("過夜", "砍樹"), HERE), "不在世界裡不接受");
		a.memory.load(tmp.resolve("memory.json"));

		JsonObject noSteps = new JsonObject();
		noSteps.addProperty("goal", "x");
		assertEquals("steps must be an array", a.planning.accept(noSteps, HERE));
		JsonObject badGoal = result("x", "砍樹");
		badGoal.addProperty("goal", 123);
		assertEquals("goal is required", a.planning.accept(badGoal, HERE), "非字串 goal 不可轉成字串");
		JsonObject badRec = result("x", "砍樹");
		badRec.addProperty("recommendation", true);
		assertEquals("recommendation must be a string", a.planning.accept(badRec, HERE));
		assertNull(a.planning.accept(result("過第一晚", "砍 16 塊原木", "蓋 5x5 的房子"), HERE));
		String events = a.unreadSummary("get_self");
		assertTrue(events.contains("plan_ready:") && events.contains("1. 砍 16 塊原木 2. 蓋 5x5 的房子")
			&& events.contains("plan(action=done)"), events);
		assertEquals(" | plan_step=1/2 \"砍 16 塊原木\"", a.planning.suffix());

		String done = a.tools.call("plan", args("done")).text();
		assertTrue(done.startsWith("OK step_done step=1") && done.contains("plan_step=2/2"), done);
		assertTrue(a.tools.call("plan", args("done")).text().startsWith("OK plan_finished"));
		assertFalse(a.tools.call("plan", args("done")).isOk(), "做完之後不能再往下");

		JsonObject set = args("set");
		set.addProperty("goal", "蓋農田");
		set.addProperty("steps", "找水源\n\n犁 9x9 的田\n種小麥");
		String r = a.tools.call("plan", set).text();
		assertTrue(r.contains("plan_step=1/3 \"找水源\""), r);
		assertTrue(a.tools.call("plan", args("show")).text().contains("source=ai"));
		assertEquals("OK plan_cleared", a.tools.call("plan", args("clear")).text());
		assertEquals("", a.planning.suffix());
	}

	@Test
	void plannerFailureOnlyNotifies() throws Exception {
		Agent a = new Agent(new Config(), tmp);
		a.memory.load(tmp.resolve("memory.json"));
		assertNull(a.planning.accept(result("過夜", "砍樹"), HERE));
		a.unreadSummary("get_self");
		JsonObject fail = new JsonObject();
		fail.addProperty("goal", "找村莊");
		JsonObject err = new JsonObject();
		err.addProperty("code", "TIMEOUT");
		err.addProperty("message", "規劃超過 120 秒");
		fail.add("error", err);
		assertNull(a.planning.accept(fail, HERE));
		String events = a.unreadSummary("get_self");
		assertTrue(events.contains("plan_failed:") && events.contains("code=TIMEOUT"), events);
		assertEquals("過夜", a.plan.goal(), "失敗時目前計畫不變");

		JsonObject failNoMsg = new JsonObject();
		failNoMsg.addProperty("goal", "找村莊");
		JsonObject errNoMsg = new JsonObject();
		errNoMsg.addProperty("code", "CLI_FAILED");
		failNoMsg.add("error", errNoMsg);
		assertNull(a.planning.accept(failNoMsg, HERE));
		String noMsgEvents = a.unreadSummary("get_self");
		assertTrue(noMsgEvents.contains("code=CLI_FAILED | hint="), "空白訊息不應出現空區段：" + noMsgEvents);
	}

	@Test
	void stalePlanIsAnAdvisoryAndRetainsProgress() throws Exception {
		Agent a = new Agent(new Config(), tmp);
		a.memory.load(tmp.resolve("memory.json"));
		assertNull(a.planning.accept(result("過夜", "砍樹", "蓋屋"), HERE));
		a.unreadSummary("get_self");
		JsonObject incoming = result("去找煤", "挖煤");
		incoming.add("basis", HERE.basis(1));
		assertTrue(a.tools.call("plan", args("done")).isOk());

		assertNull(a.planning.accept(incoming, HERE));
		String advice = a.unreadSummary("get_self");
		assertTrue(advice.contains("plan_stale: reason=plan_advanced") && advice.contains("1. 挖煤"), advice);
		assertEquals("過夜", a.plan.goal());
		assertEquals("蓋屋", a.plan.current());

		incoming.add("basis", HERE.basis(2));
		assertNull(a.planning.accept(incoming, new Planning.Location(1, "minecraft:the_nether")));
		assertTrue(a.unreadSummary("get_self").contains("reason=dimension_changed"));
		assertEquals("snapshot belongs to another world", a.planning.accept(incoming, new Planning.Location(2, HERE.dimension())));
		assertEquals("蓋屋", a.plan.current());

		incoming.remove("basis");
		assertNull(a.planning.accept(incoming, HERE));
		assertTrue(a.unreadSummary("get_self").contains("reason=snapshot_unavailable"));
		assertEquals("蓋屋", a.plan.current());

		// 同世界、同維度且計畫版本未變時直接套用為新計畫(不因玩家移動而作廢)
		incoming.add("basis", HERE.basis(2));
		assertNull(a.planning.accept(incoming, HERE));
		assertTrue(a.unreadSummary("get_self").contains("plan_ready:"));
		assertEquals("去找煤", a.plan.goal());
	}

	@Test
	void snapshotHasEverySection() {
		String s = Planning.context("hp=20 food=18", "under=grass_block light=15\nbiome=plains", "RUNNING", "plan=none",
			Map.of("home", "1,64,2"), List.of("task_done mine mined=12"),
			List.of("10:00:00 task_failed mine NOT_FOUND"), List.of("10:01:00 Alex=\"一起去地獄\""),
			List.of("goto", "mine"), "- story done=1/3 open=story/mine_stone");
		for (String part : List.of("[self]\nhp=20 food=18", "session=RUNNING",
			"[surroundings]\nunder=grass_block light=15\nbiome=plains", "[current_plan]\nplan=none",
			"[advancements]\n- story done=1/3 open=story/mine_stone",
			"- home=\"1,64,2\"", "[recent_tasks]\n- task_done mine mined=12",
			"[recent_problems]\n- 10:00:00 task_failed mine NOT_FOUND",
			"[recent_chat]\n- 10:01:00 Alex=\"一起去地獄\"", "[player_tools]\ngoto, mine")) {
			assertTrue(s.contains(part), part + "\n" + s);
		}
		String longSurroundings = ("line_of_surroundings_data_1234567890\n").repeat(80);
		String big = Planning.context("", longSurroundings, "READY", "", Map.of("a", "x".repeat(450), "b", "y".repeat(450),
			"c", "z".repeat(450), "d", "w".repeat(450), "e", "v".repeat(450), "f", "u".repeat(450), "g", "t".repeat(450),
			"h", "s".repeat(450), "i", "r".repeat(450)), List.of(), List.of(), List.of(), List.of(), "none");
		assertTrue(big.contains("(more entries omitted)") && big.contains("[recent_problems]\nnone")
			&& big.contains("[recent_tasks]\nnone") && big.contains("[recent_chat]\nnone")
			&& big.contains("\n(truncated)"), "記憶與周圍摘要太多時截斷：" + big);
	}

	/** R9：快照欄位由靜態到動態排列，讓規劃模型的 prompt 前綴盡量不變。 */
	@Test
	void snapshotOrdersStaticBeforeDynamic() {
		String s = Planning.context("hp=20", "under=stone", "RUNNING", "plan=none", Map.of("home", "1,64,2"),
			List.of("task_done goto"), List.of("10:00:00 fail"), List.of("10:01:00 Alex=\"hi\""),
			List.of("goto", "mine"), "none");
		int iTools = s.indexOf("[player_tools]");
		int iMemory = s.indexOf("[memory]");
		int iAdvancements = s.indexOf("[advancements]");
		int iPlan = s.indexOf("[current_plan]");
		int iTasks = s.indexOf("[recent_tasks]");
		int iProblems = s.indexOf("[recent_problems]");
		int iChat = s.indexOf("[recent_chat]");
		int iSelf = s.indexOf("[self]");
		int iSurroundings = s.indexOf("[surroundings]");
		assertTrue(iTools >= 0 && iTools < iMemory && iMemory < iAdvancements && iAdvancements < iPlan
			&& iPlan < iTasks && iTasks < iProblems && iProblems < iChat && iChat < iSelf && iSelf < iSurroundings, s);
	}

	@Test
	void recentTaskResultsKeepOrderAndCap() {
		var results = new blockagent.core.TaskResults();
		assertEquals(List.of(), results.recent(3));
		for (int i = 1; i <= 5; i++) results.remember(i, "task_done", "step=" + i);
		var latest = results.recent(3);
		assertEquals(3, latest.size());
		assertEquals(List.of(3L, 4L, 5L), latest.stream().map(blockagent.core.TaskResults.Result::id).toList());
	}

	@Test
	void problemsKeepOnlyTheLatest() throws Exception {
		Agent a = new Agent(new Config(), tmp);
		for (int i = 0; i < Planning.RECENT_PROBLEMS + 3; i++) a.planning.noteProblem("p" + i);
		var list = a.planning.recentProblems();
		assertEquals(Planning.RECENT_PROBLEMS, list.size());
		assertTrue(list.getLast().endsWith("p" + (Planning.RECENT_PROBLEMS + 2)));
	}
}
