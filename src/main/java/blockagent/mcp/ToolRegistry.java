package blockagent.mcp;

import blockagent.core.result.ErrorCode;
import blockagent.core.result.ToolResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 所有工具的名稱、說明、參數 schema、MCP annotations 與處理函式。和 Minecraft 無關(docs/SPEC.md S2.1、S11.2)。
 * Claude Code 和 Codex 看到的工具清單都由這裡產生(S2.3)。
 */
public final class ToolRegistry {
	@FunctionalInterface
	public interface Handler {
		ToolResult call(JsonObject args) throws Exception;
	}

	/**
	 * MCP Tool Annotations(protocol 2025-03-26 起)：讓一般 MCP client 分得出唯讀觀察和會改變世界的動作。
	 * openWorld 只有發言(對真人說話)是 true；遊戲世界本身由這個模組完整掌握。
	 */
	public record Hints(boolean readOnly, boolean destructive, boolean idempotent, boolean openWorld) {
		/** 只讀取狀態。 */
		public static final Hints READ = new Hints(true, false, true, false);
		/** 改變狀態，但不會毀掉東西(走路、合成、放東西…)。 */
		public static final Hints ACTION = new Hints(false, false, false, false);
		/** 改變狀態，重複呼叫結果一樣(換裝備、設定 HUD、開關反射…)。 */
		public static final Hints IDEMPOTENT = new Hints(false, false, true, false);
		/** 可能挖掉、拆掉、打死或丟掉東西。 */
		public static final Hints DESTRUCTIVE = new Hints(false, true, false, false);
		/** 對其他真人玩家說話。 */
		public static final Hints CHAT = new Hints(false, false, false, true);

		JsonObject json() {
			JsonObject o = new JsonObject();
			o.addProperty("readOnlyHint", readOnly);
			if (!readOnly) {
				o.addProperty("destructiveHint", destructive);
				o.addProperty("idempotentHint", idempotent);
			}
			o.addProperty("openWorldHint", openWorld);
			return o;
		}
	}

	public record Tool(String name, String description, Hints hints, JsonObject inputSchema, Handler handler) {
	}

	/** 單次工具呼叫的跨執行緒上下文(MCP 執行緒建立，經 {@code ClientThread.call} 傳遞至 client thread)。 */
	public static final class CallContext {
		private final long callId;
		private final String toolName;
		private volatile long taskId;
		private final List<Long> eventIds = new ArrayList<>();
		private final List<String> notes = new ArrayList<>();
		private volatile String eventDelivery;

		CallContext(long callId, String toolName) {
			this.callId = callId;
			this.toolName = toolName;
		}

		public long callId() {
			return callId;
		}

		public String toolName() {
			return toolName;
		}

		public long taskId() {
			return taskId;
		}

		public void setTaskId(long taskId) {
			if (taskId > 0) this.taskId = taskId;
		}

		public synchronized void addEventIds(List<Long> ids) {
			for (Long id : ids) {
				if (id != null && id > 0) eventIds.add(id);
			}
		}

		public synchronized List<Long> eventIds() {
			return eventIds.isEmpty() ? List.of() : List.copyOf(eventIds);
		}

		public void setEventDelivery(String summary) {
			if (summary != null && !summary.isBlank()) this.eventDelivery = summary;
		}

		public String eventDelivery() {
			return eventDelivery;
		}

		public synchronized void addNote(String note) {
			if (note != null && !note.isBlank()) notes.add(note);
		}

		public synchronized String note() {
			return notes.isEmpty() ? null : String.join(" | ", notes);
		}
	}

	/** 單次工具呼叫完成後提供給紀錄觀察器的完整結果。 */
	public record CallOutcome(long callId, String toolName, JsonObject args, ToolResult result,
							  String baseText, String waitNote, long taskId, List<Long> eventIds,
							  String eventDelivery, String note) {
	}

	private static final ThreadLocal<CallContext> CURRENT_CALL = new ThreadLocal<>();

	public static CallContext currentCall() {
		return CURRENT_CALL.get();
	}

	public static long currentCallId() {
		CallContext ctx = CURRENT_CALL.get();
		return ctx == null ? 0 : ctx.callId();
	}

	public static long currentTaskId() {
		CallContext ctx = CURRENT_CALL.get();
		return ctx == null ? 0 : ctx.taskId();
	}

	public static void setCurrentTaskId(long taskId) {
		CallContext ctx = CURRENT_CALL.get();
		if (ctx != null) ctx.setTaskId(taskId);
	}

	public static void addCurrentNote(String note) {
		CallContext ctx = CURRENT_CALL.get();
		if (ctx != null) ctx.addNote(note);
	}

	/** 在指定呼叫上下文中執行函式，結束後還原執行緒原本的上下文。 */
	public static <T> T withCallContext(CallContext ctx, Supplier<T> fn) {
		CallContext prev = CURRENT_CALL.get();
		if (ctx == null) CURRENT_CALL.remove();
		else CURRENT_CALL.set(ctx);
		try {
			return fn.get();
		} finally {
			if (prev == null) CURRENT_CALL.remove();
			else CURRENT_CALL.set(prev);
		}
	}

	private final Map<String, Tool> tools = new LinkedHashMap<>();
	private final AtomicLong nextCallId = new AtomicLong();
	private volatile Function<String, String> responseSuffix = _ -> "";
	private volatile java.util.function.BiConsumer<String, String> onError = (_, _) -> {
	};
	private volatile Consumer<CallOutcome> callObserver = _ -> {
	};

	/** 工具呼叫因參數錯誤或內部例外失敗時通知。 */
	public void setOnError(java.util.function.BiConsumer<String, String> onError) {
		this.onError = onError == null ? (_, _) -> {
		} : onError;
	}

	/** 每次工具呼叫(含未知工具、參數錯誤與唯讀工具)結束時通知，供遊戲端寫入 ActionLog。 */
	public void setCallObserver(Consumer<CallOutcome> observer) {
		this.callObserver = observer == null ? _ -> {
		} : observer;
	}

	public synchronized ToolRegistry register(String name, String description, Hints hints, JsonObject schema, Handler handler) {
		if (!name.matches("[a-z][a-z0-9_]{0,47}")) throw new IllegalArgumentException("工具名稱格式錯誤：" + name);
		if (tools.containsKey(name)) throw new IllegalArgumentException("工具重複註冊：" + name);
		tools.put(name, new Tool(name, description, hints, schema, handler));
		return this;
	}

	/** 沒有指定 annotations 的工具(測試、CLI 權限測試用的替身)。 */
	public ToolRegistry register(String name, String description, JsonObject schema, Handler handler) {
		return register(name, description, null, schema, handler);
	}

	/** 依工具名稱決定在回應附加的文字，例如未讀事件摘要(S5.4)。 */
	public void setResponseSuffix(Function<String, String> suffix) {
		this.responseSuffix = suffix;
	}

	public synchronized List<Tool> list() {
		return Collections.unmodifiableList(new ArrayList<>(tools.values()));
	}

	public synchronized boolean has(String name) {
		return tools.containsKey(name);
	}

	public JsonArray listJson() {
		JsonArray arr = new JsonArray();
		for (Tool t : list()) {
			JsonObject o = new JsonObject();
			o.addProperty("name", t.name());
			o.addProperty("description", t.description());
			o.add("inputSchema", t.inputSchema().deepCopy());
			if (t.hints() != null) o.add("annotations", t.hints().json());
			arr.add(o);
		}
		return arr;
	}

	private void notifyError(String name, String message) {
		try {
			onError.accept(name, message);
		} catch (RuntimeException ignored) {
			// 記日誌失敗不能影響工具回應
		}
	}

	private void notifyCall(CallOutcome outcome) {
		try {
			callObserver.accept(outcome);
		} catch (RuntimeException ignored) {
			// 記日誌失敗不能影響工具回應
		}
	}

	/** MCP 伺服器在直接回報未知工具(-32602)前補記一筆呼叫紀錄。 */
	public void recordUnknownTool(String name, JsonObject args) {
		JsonObject safeArgs = args == null ? new JsonObject() : args;
		long callId = nextCallId.incrementAndGet();
		ToolResult missing = ToolResult.error(ErrorCode.INVALID_ARGUMENT, "unknown tool: " + name);
		notifyCall(new CallOutcome(callId, name, safeArgs, missing, missing.baseText(), null, 0, List.of(), null, null));
	}

	public ToolResult call(String name, JsonObject args) {
		JsonObject safeArgs = args == null ? new JsonObject() : args;
		long callId = nextCallId.incrementAndGet();
		Tool t;
		synchronized (this) {
			t = tools.get(name);
		}
		if (t == null) {
			ToolResult missing = ToolResult.error(ErrorCode.INVALID_ARGUMENT, "unknown tool: " + name);
			notifyCall(new CallOutcome(callId, name, safeArgs, missing, missing.baseText(), null, 0, List.of(), null, null));
			return missing;
		}
		CallContext ctx = new CallContext(callId, name);
		return withCallContext(ctx, () -> {
			ToolResult r;
			try {
				r = t.handler().call(safeArgs);
			} catch (Args.BadArgument e) {
				notifyError(name, ErrorCode.INVALID_ARGUMENT + " " + e.getMessage());
				r = ToolResult.error(ErrorCode.INVALID_ARGUMENT, e.getMessage());
			} catch (Exception e) {
				notifyError(name, ErrorCode.INTERNAL + " " + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : " (" + e.getMessage() + ")"));
				r = ToolResult.error(ErrorCode.INTERNAL, "internal error: " + e.getClass().getSimpleName()
					+ (e.getMessage() == null ? "" : " (" + e.getMessage() + ")"));
			}
			String baseText = r.baseText();
			String waitNote = r.suffixText();
			if (!r.skipUnreadSuffix()) {
				String suffix;
				try {
					suffix = responseSuffix.apply(name);
				} catch (RuntimeException e) {
					suffix = "";
				}
				r = r.withSuffix(suffix);
			}
			notifyCall(new CallOutcome(callId, name, safeArgs, r, baseText, waitNote,
				ctx.taskId(), ctx.eventIds(), ctx.eventDelivery(), ctx.note()));
			return r;
		});
	}
}
