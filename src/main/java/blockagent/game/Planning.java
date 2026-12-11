package blockagent.game;

import blockagent.core.ChatPolicy;
import blockagent.core.Event;
import blockagent.core.EventQueue;
import blockagent.core.Plan;
import blockagent.core.Session;
import blockagent.game.scan.Observation;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;

/**
 * 計畫與規劃服務：存讀計畫、整理給規劃模型的快照、收它送回的結果，並記住最近出的問題。
 * 計畫本身({@link Plan})由 AI 的工具與這裡共用，讀寫時對它加鎖。
 */
public final class Planning {
	private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("blockagent");
	/** 最近的任務失敗和被規則擋下的動作留幾筆(給規劃快照)。 */
	static final int RECENT_PROBLEMS = 6;

	private final Plan plan;
	private final Memory memory;
	private final Session session;
	private final Observation observation;
	private final ChatGateway chat;
	private final EventQueue events;
	private final ActionLog log;
	private final Supplier<Location> here;
	private final Supplier<List<String>> recentTasks;
	private final Supplier<List<String>> toolNames;
	/** MCP、client、Baritone 執行緒都會寫，用 synchronized。 */
	private final java.util.ArrayDeque<String> recentProblems = new java.util.ArrayDeque<>();
	private volatile Path planFile;
	private long planRevision; // guarded by plan

	/**
	 * @param here        現在在哪裡；不在世界裡是 null
	 * @param recentTasks 最近 {@link #RECENT_TASKS} 個任務結果，一個一行
	 * @param toolNames   給 AI 的工具名稱
	 */
	Planning(Plan plan, Memory memory, Session session, Observation observation, ChatGateway chat, EventQueue events, ActionLog log,
			Supplier<Location> here, Supplier<List<String>> recentTasks, Supplier<List<String>> toolNames) {
		this.plan = plan;
		this.memory = memory;
		this.session = session;
		this.observation = observation;
		this.chat = chat;
		this.events = events;
		this.log = log;
		this.here = here;
		this.recentTasks = recentTasks;
		this.toolNames = toolNames;
	}

	/** 離開世界：計畫清空，不再存檔。 */
	void unload() {
		synchronized (plan) {
			planFile = null;
			plan.clear();
		}
	}

	/** 世界重置：計畫清空(舊快照算出來的結果不再採用)，最近的問題也清掉。 */
	void reset() {
		synchronized (plan) {
			plan.clear();
			planRevision++;
		}
		clearProblems();
	}

	void clearProblems() {
		synchronized (recentProblems) {
			recentProblems.clear();
		}
	}

	/** 進世界：讀這個世界存下來的計畫。 */
	void load(Path file) {
		synchronized (plan) {
			planFile = file;
			try {
				plan.loadJson(Files.exists(file) ? JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject() : null);
			} catch (IOException | RuntimeException e) {
				LOG.warn("讀取計畫失敗：{}", e.toString());
				plan.clear();
			}
		}
	}

	/** 計畫改了：存檔。呼叫端應持有 {@code synchronized (plan)} 或透過這裡序列化。 */
	public void changed() {
		synchronized (plan) {
			planRevision++;
			Path file = planFile;
			if (file != null) {
				try {
					blockagent.core.AtomicFiles.writeString(file, new GsonBuilder().setPrettyPrinting().create().toJson(plan.toJson()));
				} catch (IOException e) {
					LOG.warn("寫入計畫失敗：{}", e.toString());
				}
			}
		}
	}

	private static String clip(String s, int max) {
		String t = ChatPolicy.sanitize(s);
		return t.codePointCount(0, t.length()) <= max ? t : t.substring(0, t.offsetByCodePoints(0, max));
	}

	/** 附在事件後面的計畫提醒：{@code " | plan_step=2/5 \"…\""}；沒有計畫時是空字串。 */
	public String suffix() {
		String r = plan.reminder();
		return r.isEmpty() ? "" : " | " + r;
	}

	/** 記下一筆問題(任務失敗、被規則擋下)，只留最近幾筆。 */
	public void noteProblem(String line) {
		if (line == null || line.isBlank()) return;
		String l = line.strip().replace('\n', ' ');
		if (l.length() > 240) l = l.substring(0, 240);
		synchronized (recentProblems) {
			recentProblems.addLast(java.time.LocalTime.now().withNano(0) + " " + l);
			while (recentProblems.size() > RECENT_PROBLEMS) recentProblems.removeFirst();
		}
	}

	java.util.List<String> recentProblems() {
		synchronized (recentProblems) {
			return java.util.List.copyOf(recentProblems);
		}
	}

	/**
	 * 規劃快照是在哪裡取的。
	 *
	 * @param world 第幾次進世界(換世界或重置後的舊快照不採用)
	 */
	record Location(long world, String dimension) {
		JsonObject basis(long revision) {
			JsonObject out = new JsonObject();
			out.addProperty("world", world);
			out.addProperty("revision", revision);
			out.addProperty("dimension", dimension);
			return out;
		}
	}

	/** 規劃文字及其依據在同一個 client tick 取樣，避免把已變動的計畫版本附到舊快照。 */
	JsonObject snapshot() {
		try {
			return ClientThread.call(() -> {
				Location here = this.here.get();
				JsonObject out = new JsonObject();
				synchronized (plan) {
					Minecraft mc = Minecraft.getInstance();
					out.addProperty("snapshot", context(
						here == null ? "not in a world" : observation.self(mc),
						here == null ? "none" : observation.surroundings(mc, PLANNER_SURROUNDINGS_RADIUS, false),
						session.state().name(), plan.render(), memory.all(),
						recentTaskSummaries(), recentProblems(), recentChatSummaries(),
						toolNames.get(),
						here == null ? "none" : blockagent.core.AdvancementBook.plannerSummary(Advancements.read(mc))));
					if (here != null) out.add("basis", here.basis(planRevision));
				}
				return out;
			});
		} catch (Exception e) {
			throw new IllegalStateException("could not read planner snapshot", e);
		}
	}

	/** 記憶在規劃快照中的字元上限(在 blockagent-planner 12,000 字元總配額內保留給長期記憶)。 */
	static final int SNAPSHOT_MEMORY_CHARS = 4000;
	/** 規劃快照附帶的現場掃描半徑(沿用 get_surroundings 預設值，平衡資訊量與 client tick 耗時)。 */
	static final int PLANNER_SURROUNDINGS_RADIUS = 16;
	/** 規劃快照附帶的現場環境字元上限(總配額 12,000 字元內，避免單區吃光其餘欄位)。 */
	static final int SNAPSHOT_SURROUNDINGS_CHARS = 1800;
	/** 規劃快照附帶的近期任務與公開聊天筆數上限(實測調校：足以看出剛做完的事與對話脈絡，不拉長前綴)。 */
	static final int RECENT_TASKS = 5;
	static final int RECENT_CHAT = 6;
	/** 規劃快照中近期任務與公開聊天各自的字元上限。 */
	static final int SNAPSHOT_TASKS_CHARS = 800;
	static final int SNAPSHOT_CHAT_CHARS = 800;
	/** 單筆任務或聊天摘要的字元上限。 */
	static final int SNAPSHOT_LINE_CHARS = 160;

	private java.util.List<String> recentTaskSummaries() {
		var out = new java.util.ArrayList<String>();
		for (String line : recentTasks.get()) {
			int planTag = line.indexOf(" | plan_step=");
			out.add(clip(planTag >= 0 ? line.substring(0, planTag) : line, SNAPSHOT_LINE_CHARS));
		}
		return out;
	}

	private java.util.List<String> recentChatSummaries() {
		var lines = chat.recent(RECENT_CHAT);
		if (lines.isEmpty()) return java.util.List.of();
		var out = new java.util.ArrayList<String>(lines.size());
		for (var l : lines) {
			out.add(l.time() + " " + l.sender() + "=" + blockagent.core.result.Kv.quote(clip(l.text(), SNAPSHOT_LINE_CHARS)));
		}
		return out;
	}

	private static void appendBoundedLines(StringBuilder sb, java.util.List<String> items, int maxChars) {
		if (items.isEmpty()) {
			sb.append("\nnone");
			return;
		}
		int used = 0;
		for (String item : items) {
			String line = "\n- " + item;
			if (used + line.length() > maxChars) {
				sb.append("\n- (more entries omitted)");
				break;
			}
			sb.append(line);
			used += line.length();
		}
	}

	private static String clipBlock(String text, int maxChars) {
		if (text == null || text.isBlank()) return "none";
		if (text.length() <= maxChars) return text;
		String suffix = "\n(truncated)";
		int usable = Math.max(0, maxChars - suffix.length());
		int lineEnd = text.lastIndexOf('\n', usable);
		int end = lineEnd > 0 ? lineEnd : usable;
		if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
		return text.substring(0, end) + suffix;
	}

	static String context(String self, String surroundings, String state, String planText, java.util.Map<String, String> mem,
							  java.util.List<String> recentTasks, java.util.List<String> problems, java.util.List<String> recentChat,
							  java.util.Collection<String> toolNames, String advancements) {
		StringBuilder sb = new StringBuilder();
		// 由靜態到動態排列，讓規劃模型的 prompt 前綴盡量不變、提高快取命中
		sb.append("[player_tools]\n").append(String.join(", ", toolNames));
		sb.append("\n[memory]");
		if (mem.isEmpty()) sb.append("\nmemory=none");
		int used = 0;
		for (var e : mem.entrySet()) {
			String line = "\n- " + e.getKey() + "=" + blockagent.core.result.Kv.quote(e.getValue());
			if (used + line.length() > SNAPSHOT_MEMORY_CHARS) {
				sb.append("\n- (more entries omitted)");
				break;
			}
			sb.append(line);
			used += line.length();
		}
		// 進度很少變動，放在每次都會變的目前計畫之前
		sb.append("\n[advancements]\n").append(advancements);
		sb.append("\n[current_plan]\n").append(planText);
		sb.append("\n[recent_tasks]");
		appendBoundedLines(sb, recentTasks, SNAPSHOT_TASKS_CHARS);
		sb.append("\n[recent_problems]");
		if (problems.isEmpty()) sb.append("\nnone");
		for (String p : problems) sb.append("\n- ").append(p);
		sb.append("\n[recent_chat]");
		appendBoundedLines(sb, recentChat, SNAPSHOT_CHAT_CHARS);
		sb.append("\n[self]\n").append(self).append("\nsession=").append(state);
		sb.append("\n[surroundings]\n").append(clipBlock(surroundings, SNAPSHOT_SURROUNDINGS_CHARS));
		return sb.toString();
	}

	/** 規劃服務送回結果(POST /plan/result)：成功時換成新計畫，失敗時只通知 AI。回傳 null 表示接受。 */
	String accept(JsonObject r) {
		return accept(r, here.get());
	}

	/** @param here 現在在哪裡；不在世界裡是 null */
	String accept(JsonObject r, Location here) {
		if (here == null || !memory.loaded()) return "not in a world";
		String goal = str(r, "goal");
		if (goal == null || goal.isBlank()) return "goal is required";
		JsonObject basis = r.has("basis") && r.get("basis").isJsonObject() ? r.getAsJsonObject("basis") : null;
		try {
			if (basis != null && basis.get("world").getAsLong() != here.world()) return "snapshot belongs to another world";
		} catch (RuntimeException e) {
			return "invalid snapshot basis";
		}
		if (r.has("error") && r.get("error").isJsonObject()) {
			JsonObject e = r.getAsJsonObject("error");
			String code = str(e, "code"), message = str(e, "message");
			String c = code == null || !code.matches("[A-Z_]{1,32}") ? "FAILED" : code;
			String m = message == null ? "" : clip(message, 200);
			events.add("plan_failed", Event.Level.PROMPT, blockagent.core.result.Kv.of().put("goal", clip(goal, 80)).put("code", c)
				+ (m.isEmpty() ? "" : " | " + m) + " | hint=go on with what you know; plan(action=set) to write your own plan");
			log.log(ActionLog.Source.system, "plan_failed", m.isEmpty() ? c : c + " " + m);
			return null;
		}
		if (r.has("recommendation") && !r.get("recommendation").isJsonNull() && str(r, "recommendation") == null) {
			return "recommendation must be a string";
		}
		java.util.List<String> steps = new java.util.ArrayList<>();
		if (!r.has("steps") || !r.get("steps").isJsonArray()) return "steps must be an array";
		for (var e : r.getAsJsonArray("steps")) {
			if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) return "steps must contain only strings";
			steps.add(e.getAsString());
		}
		synchronized (plan) {
			String stale;
			try {
				stale = stalePlanReason(basis, here, planRevision);
			} catch (RuntimeException e) {
				return "invalid snapshot basis";
			}
			Plan proposed = stale == null ? plan : new Plan();
			String err = proposed.set(goal, str(r, "recommendation"), steps, "planner");
			if (err != null) return err;
			if (stale != null) {
				events.add("plan_stale", Event.Level.PROMPT, "reason=" + stale + " " + planDetails(proposed)
					+ " | hint=review these suggestions against the current state; use plan(action=set) to adopt updated steps");
				log.log(ActionLog.Source.system, "plan_stale", stale + " " + clip(goal, 80));
				return null;
			}
			changed();
			events.add("plan_ready", Event.Level.PROMPT, eventText(plan));
			log.log(ActionLog.Source.system, "plan_ready", plan.render());
		}
		return null;
	}

	private static String stalePlanReason(JsonObject basis, Location here, long revision) {
		if (basis == null) return "snapshot_unavailable";
		if (!here.dimension().equals(basis.get("dimension").getAsString())) return "dimension_changed";
		return basis.get("revision").getAsLong() != revision ? "plan_advanced" : null;
	}

	/** plan_ready 事件的一行：目標、建議和所有步驟。 */
	static String eventText(Plan p) {
		return planDetails(p) + " | hint=say what you will do, start step 1, and call plan(action=done) each time a step is complete";
	}

	private static String planDetails(Plan p) {
		String goal, rendered;
		synchronized (p) {
			goal = p.goal();
			rendered = p.render();
		}
		String[] lines = rendered.split("\n");
		StringBuilder steps = new StringBuilder();
		String rec = "";
		for (String l : lines) {
			if (l.startsWith("recommendation=")) rec = " " + l;
			else if (!l.startsWith("goal=")) steps.append(steps.isEmpty() ? "" : " ").append(l.replace(" [now] ", " ").replace(" [todo] ", " "));
		}
		return blockagent.core.result.Kv.of().put("goal", goal) + rec + " | " + steps;
	}

	private static String str(JsonObject o, String k) {
		return o.has(k) && o.get(k).isJsonPrimitive() && o.get(k).getAsJsonPrimitive().isString()
			? o.get(k).getAsString() : null;
	}
}
