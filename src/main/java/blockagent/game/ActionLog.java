package blockagent.game;

import blockagent.BlockAgentMod;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 每個工作階段一個 JSONL 紀錄檔(docs/SPEC.md §8)。source 分成 ai/reflex/guard/user/system。
 */
public final class ActionLog {
	public enum Source {ai, reflex, guard, user, system}

	/** 串接同一次呼叫、背景任務與事件的識別碼(0 或空清單表示未關聯，寫入時省略)。 */
	public record Ids(long callId, long taskId, long eventId, List<Long> eventIds) {
		public static final Ids NONE = new Ids(0, 0, 0, List.of());

		public Ids {
			eventIds = eventIds == null || eventIds.isEmpty() ? List.of() : List.copyOf(eventIds);
		}

		public static Ids task(long taskId) {
			return taskId <= 0 ? NONE : new Ids(0, taskId, 0, List.of());
		}

		public static Ids event(long eventId) {
			return eventId <= 0 ? NONE : new Ids(0, 0, eventId, List.of());
		}

		public static Ids callTask(long callId, long taskId) {
			return callId <= 0 && taskId <= 0 ? NONE : new Ids(Math.max(0, callId), Math.max(0, taskId), 0, List.of());
		}

		public static Ids taskEvent(long taskId, long eventId) {
			return taskId <= 0 && eventId <= 0 ? NONE : new Ids(0, Math.max(0, taskId), Math.max(0, eventId), List.of());
		}

		public static Ids of(long callId, long taskId, long eventId, List<Long> eventIds) {
			return new Ids(Math.max(0, callId), Math.max(0, taskId), Math.max(0, eventId), eventIds);
		}
	}

	private static final Gson GSON = new Gson();
	private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

	private final AtomicLong nextTaskId = new AtomicLong();
	private BufferedWriter out;
	private Path file;

	public long nextTaskId() {
		return nextTaskId.incrementAndGet();
	}

	public synchronized void open(Path dir) {
		close();
		try {
			Files.createDirectories(dir);
			file = dir.resolve(FILE_TIME.format(Instant.now()) + ".jsonl");
			out = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException e) {
			BlockAgentMod.LOG.warn("無法建立紀錄檔：{}", e.toString());
			out = null;
		}
	}

	public synchronized Path file() {
		return file;
	}

	public void log(Source source, String action, Ids ids, JsonElement args, String result) {
		JsonObject o = new JsonObject();
		o.addProperty("t", Instant.now().toString());
		o.addProperty("source", source.name());
		o.addProperty("action", action);
		if (ids != null) {
			if (ids.callId() > 0) o.addProperty("call_id", ids.callId());
			if (ids.taskId() > 0) o.addProperty("task_id", ids.taskId());
			if (ids.eventId() > 0) o.addProperty("event_id", ids.eventId());
			if (!ids.eventIds().isEmpty()) {
				JsonArray arr = new JsonArray();
				for (long id : ids.eventIds()) arr.add(id);
				o.add("event_ids", arr);
			}
		}
		if (args != null) o.add("args", args);
		if (result != null) o.addProperty("result", result);
		String line = GSON.toJson(o);
		synchronized (this) {
			if (out == null) return;
			try {
				out.write(line);
				out.newLine();
				out.flush();
			} catch (IOException e) {
				BlockAgentMod.LOG.warn("寫入紀錄失敗：{}", e.toString());
			}
		}
	}

	public void log(Source source, String action, Ids ids, String result) {
		log(source, action, ids, null, result);
	}

	public void log(Source source, String action, JsonElement args, String result) {
		log(source, action, Ids.NONE, args, result);
	}

	public void log(Source source, String action, String result) {
		log(source, action, Ids.NONE, null, result);
	}

	public synchronized void close() {
		if (out != null) {
			try {
				out.close();
			} catch (IOException ignored) {
				// 關閉失敗不影響遊戲
			}
			out = null;
		}
	}
}
