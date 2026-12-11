package blockagent.game.tasks;


import blockagent.game.step.TaskLink;
import blockagent.game.step.ReflexLink;
import blockagent.game.step.Kit;
import blockagent.core.Session;
import blockagent.core.IdleTracker;
import java.util.function.Consumer;
import java.util.function.Supplier;
import blockagent.game.world.TaskPulse;
import blockagent.game.world.WorldEvents;
import blockagent.game.world.TaskPolicy;
import blockagent.core.Event;
import blockagent.core.body.Channel;
import blockagent.core.body.Preempted;
import blockagent.core.EventQueue;
import blockagent.core.TaskResults;
import blockagent.game.ActionLog;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.mcp.ToolRegistry;
import blockagent.core.result.ToolResult;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;

import java.util.List;
import java.util.Set;

/**
 * 同一時間只有一個背景任務。
 */
public final class TaskRunner implements TaskLink {
	private static final WorldEvents NO_LISTENERS = new WorldEvents();
	private static final int PROGRESS_INTERVAL_TICKS = 15 * 20;

	private final Kit kit;
	private final Session session;
	private final IdleTracker idle;
	private final Consumer<String> problems;
	private final Supplier<String> planSuffix;
	private ReflexLink reflexes;
	private final TaskResults results = new TaskResults();
	private volatile Task current;
	// Give waiters a stable identity until the completion event has been queued.
	private volatile Task pendingResult;
	/** client thread 更新的進度快照，供 MCP 執行緒在 WAIT task_running 讀取。 */
	private volatile String progressSnapshot = "";
	private int snapshotProgressCount = -1;

	/**
	 * @param problems   任務失敗時記一行給規劃看
	 * @param planSuffix 任務結果後面附的目前計畫摘要
	 */
	public TaskRunner(Kit kit, Session session, IdleTracker idle, Consumer<String> problems, Supplier<String> planSuffix) {
		this.kit = kit;
		this.session = session;
		this.idle = idle;
		this.problems = problems;
		this.planSuffix = planSuffix;
	}

	/** 接上反射仲裁(兩邊互相需要，反射建立之後再接)。 */
	public void attach(ReflexLink reflexes) {
		this.reflexes = reflexes;
	}

	public boolean hasActiveTask() {
		return current != null;
	}

	/** 是否有正在執行(未被反射暫停)的任務。 */
	@Override
	public boolean hasRunningTask() {
		Task t = current;
		return t != null && !t.suspended;
	}

	/** 是否有正在執行(未被反射暫停)且會控制移動的任務。 */
	public boolean hasRunningMovingTask() {
		Task t = current;
		return t != null && !t.suspended && t.moves();
	}

	public Task current() {
		return current;
	}

	@Override
	public Brief brief() {
		Task t = current;
		return t == null ? null : new Brief(t.id(), t.name() + " " + t.progress(), t.uses());
	}

	/** 目前正在執行(未被反射暫停)的任務；無任務或已暫停時為 null。 */
	public Task runningTask() {
		Task t = current;
		return t != null && !t.suspended ? t : null;
	}

	/** 正在執行的任務這一 tick 用到身體的哪些通道；沒有任務或已暫停就是都沒用。 */
	@Override
	public Set<Channel> uses() {
		Task t = runningTask();
		return t == null ? Channel.NONE : t.uses();
	}

	public Task pendingResult() {
		return pendingResult;
	}

	public TaskResults.Result result(long id) {
		return results.get(id);
	}

	public List<TaskResults.Result> recentResults(int max) {
		return results.recent(max);
	}

	public void clearResults() {
		results.clear();
	}

	public String progressSnapshot() {
		return progressSnapshot;
	}

	public String describeCurrent() {
		Task t = current;
		return t == null ? null : t.describe();
	}

	public boolean openedContainer() {
		Task t = current;
		return t != null && t.openedContainer;
	}

	/**
	 * 要做事前先讓出位置(client thread)：沒有任務時回 null；有任務時 replace=false 回 BUSY，
	 * replace=true 取消舊任務再回 null。不是背景任務、但會搶快捷列和視角的動作也要先呼叫。
	 */
	public ToolResult claim(String name, boolean replace) {
		ToolResult busy = reflexBusy();
		if (busy != null) return busy;
		if (current == null) return null;
		if (!replace) {
			return ToolResult.error(ErrorCode.BUSY, Kv.of().put("task", current.name()).raw(current.progress()),
				"another task is running");
		}
		stop(Minecraft.getInstance(), Task.Status.CANCELLED, "replaced by " + name);
		reflexes.dropUnstuck(Minecraft.getInstance(), "task_replaced");
		return null;
	}

	/** 非脫困反射接手時，不讓工具搶走按鍵、視角或 Baritone。 */
	public ToolResult reflexBusy() {
		String reflex = reflexes.holdingReflex();
		if (reflex == null) return null;
		return ToolResult.error(ErrorCode.BUSY, Kv.of().put("reflex", reflex), "the " + reflex + " reflex is running",
			"wait_events a few seconds until the reflex event, then try again");
	}

	/** 開始一個任務(client thread)。preflight 已經在呼叫前做完。 */
	public ToolResult start(Task t, boolean replace, String preflightText) {
		Minecraft mc = Minecraft.getInstance();
		// 先檢查會不會被拒絕，再取消舊任務(坐在載具上時 replace=true 不該白白取消舊任務)
		if (t.policy().onFoot() && mc.player != null && mc.player.getVehicle() != null) {
			return ToolResult.error(ErrorCode.INVALID_ARGUMENT, Kv.of().put("riding", blockagent.game.Fmt.entityId(mc.player.getVehicle())),
				"cannot start a walking task while riding", "dismount first");
		}
		ToolResult busy = claim(t.name(), replace);
		if (busy != null) return busy;
		// 舊任務的脫困反射跟著結束，不要繼續跳、挖
		reflexes.dropUnstuck(mc, "task_replaced");
		t.id = kit.log.nextTaskId();
		t.callId = ToolRegistry.currentCallId();
		ToolRegistry.setCurrentTaskId(t.id);
		t.startTick = kit.tick();
		t.lastProgressTick = t.startTick;
		t.startDim = mc.level == null ? null : mc.level.dimension();
		current = t;
		pendingResult = t;
		try {
			t.start(mc);
		} catch (RuntimeException e) {
			t.fail(ErrorCode.INTERNAL, "error while starting: " + e);
		}
		progressSnapshot = t.progress();
		snapshotProgressCount = t.progressCount();
		kit.log.log(ActionLog.Source.ai, "task_start", ActionLog.Ids.callTask(t.callId, t.id),
			t.name() + " " + progressSnapshot);
		idle.touch();
		JsonObject data = new JsonObject();
		data.addProperty("task", t.name());
		data.addProperty("task_id", t.id);
		if (!t.running()) {
			// 一開始就結束了(例如創造模式一碰就碎、那格本來就是空的)：直接回報結果，不再另外送事件
			finish(mc, false);
			if (t.status == Task.Status.DONE) {
				data.addProperty("status", "done");
				return ToolResult.ok(Kv.of("OK done").put("task_id", t.id).add(doneKv(mc, t)).toString(), data);
			}
			return ToolResult.error(t.failCode == null ? ErrorCode.INTERRUPTED : t.failCode,
				Kv.of().put("task", t.name()).put("task_id", t.id).raw(t.progress()), t.failReason, t.failHint);
		}
		data.addProperty("status", "running");
		return ToolResult.ok(Kv.of("OK started").put("task", t.name()).put("task_id", t.id).raw(preflightText).toString(), data);
	}

	public void tick(Minecraft mc) {
		Task t = current;
		if (t == null || t.suspended) return;
		if (!t.policy().crossesDimensions() && t.startDim != null && mc.level != null && !mc.level.dimension().equals(t.startDim)) {
			// 誤穿傳送門或被傳送：原本的座標和目標在新維度都不適用了
			t.fail(ErrorCode.INTERRUPTED, "moved to another dimension (" + mc.level.dimension().identifier() + ")",
				"targets from the previous dimension no longer apply; check get_surroundings before the next step");
		} else if (t.elapsed() > t.timeoutTicks && !t.beforeTimeout(mc)) {
			t.fail(ErrorCode.TIMEOUT, "task exceeded " + t.timeoutTicks / 20 + " s");
		} else {
			boolean preempted = false;
			kit.claims.taskTurn(true);
			try {
				t.tick(mc);
			} catch (Preempted taken) {
				preempted = true;
			} catch (RuntimeException e) {
				t.fail(ErrorCode.INTERNAL, "error while running: " + e);
			} finally {
				kit.claims.taskTurn(false);
			}
			// 這一步要用反射拿著的通道：這一 tick 不算，暫停到反射結束再從第一步接著做(放掉步驟時已經不在任務那一輪)
			if (preempted) reflexes.pauseTask();
		}
		if (!t.running()) {
			finish(mc, true);
		} else {
			if (t.progressCount() != snapshotProgressCount || t.elapsed() % 20 == 0) {
				progressSnapshot = t.progress();
				snapshotProgressCount = t.progressCount();
			}
			if (t.elapsed() > 0 && t.elapsed() % PROGRESS_INTERVAL_TICKS == 0) {
				kit.events.add(EventQueue.TASK_PROGRESS, Event.Level.BATCH, Kv.of().put("task", t.name()).raw(progressSnapshot).toString());
			}
		}
	}

	private void finish(Minecraft mc, boolean notify) {
		try {
			finishCurrent(mc, notify);
		} finally {
			pendingResult = null;
		}
	}

	private void finishCurrent(Minecraft mc, boolean notify) {
		Task t = current;
		current = null;
		progressSnapshot = "";
		snapshotProgressCount = -1;
		try {
			t.release(mc);
		} catch (RuntimeException ignored) {
			// 收尾失敗不影響結果回報
		} finally {
			// 反射拿著的通道是它在用，不替它收
			if (session.isRunning() && !t.suspended) kit.handOver(mc, kit.claims.free());
		}
		idle.touch();
		// 結果事件已附上最後的進度，還沒送出的進度事件都過時了
		kit.events.removeType(EventQueue.TASK_PROGRESS);
		// 紀錄寫的就是給 AI 的結果(不含計畫附註，讀書任務排除全文)，並串接 call_id/task_id/event_id
		switch (t.status) {
			case DONE -> {
				String line = doneKv(mc, t).toString();
				long eventId = recordResult(t, "task_done", line, notify);
				String logLine = doneLogKv(mc, t).toString();
				kit.log.log(ActionLog.Source.ai, "task_done", ActionLog.Ids.of(t.callId, t.id, eventId, List.of()), logLine);
			}
			case FAILED -> {
				String line = endLine(mc, t, t.failCode);
				long eventId = recordResult(t, "task_failed", line, notify);
				problems.accept("task_failed " + t.name() + " " + t.failCode + " " + t.failReason);
				String logLine = t.logDetail == null || t.logDetail.isBlank() ? line : line + " | " + t.logDetail;
				kit.log.log(ActionLog.Source.ai, "task_failed", ActionLog.Ids.of(t.callId, t.id, eventId, List.of()), logLine);
			}
			case CANCELLED -> {
				String line = endLine(mc, t, null);
				long eventId = recordResult(t, "task_cancelled", line, notify);
				long caller = ToolRegistry.currentCallId();
				String logLine = caller > 0 && caller != t.callId ? line + " | by_call=" + caller : line;
				kit.log.log(ActionLog.Source.ai, "task_cancelled", ActionLog.Ids.of(t.callId, t.id, eventId, List.of()), logLine);
			}
			default -> {
			}
		}
	}

	private long recordResult(Task task, String type, String detail, boolean notify) {
		int reason = detail.indexOf(" | ");
		if (reason < 0) reason = detail.length();
		String text = detail.substring(0, reason) + " task_id=" + task.id + detail.substring(reason) + planSuffix.get();
		results.remember(task.id, type, text);
		return notify ? kit.events.add(type, Event.Level.PROMPT, text, Long.toString(task.id)) : 0;
	}

	/**
	 * 完成的結果：{@code task=<name> <進度> <結果> hp=.. food=.. pos=..}。
	 * 附上自己的狀況，AI 不必為了看血量、位置再呼叫 get_self。
	 */
	static Kv doneKv(Minecraft mc, Task t) {
		return Kv.of().put("task", t.name()).raw(t.progress()).raw(t.resultText)
			.add(blockagent.game.Fmt.status(mc == null ? null : mc.player));
	}

	private static Kv doneLogKv(Minecraft mc, Task t) {
		return Kv.of().put("task", t.name()).raw(t.progress()).raw(t.logResultText())
			.add(blockagent.game.Fmt.status(mc == null ? null : mc.player));
	}

	/** 失敗或停止的事件：{@code task=<name> code=<CODE> <進度> hp=.. food=.. pos=.. | <原因> | hint=..}。 */
	static String endLine(Minecraft mc, Task t, ErrorCode code) {
		Kv kv = Kv.of().put("task", t.name()).put("code", code).raw(t.progress())
			.add(blockagent.game.Fmt.status(mc == null ? null : mc.player));
		String reason = t.failReason == null || t.failReason.isBlank() ? "stopped" : t.failReason.strip().replace('\n', ' ');
		// 跟 ToolResult.error 一樣：null 用錯誤碼的預設，空字串表示不給
		String hint = t.failHint != null ? t.failHint : code == null ? null : code.hint();
		return kv + " | " + reason + (hint == null || hint.isBlank() ? "" : " | hint=" + hint);
	}

	private void stop(Minecraft mc, Task.Status status, String reason) {
		Task t = current;
		if (t == null) return;
		t.status = status;
		t.failReason = reason;
		if (status == Task.Status.FAILED) t.failCode = ErrorCode.INTERRUPTED;
		finish(mc, true);
	}

	/** 取消目前任務(暫停、接手、stop 工具、結束工作階段)。 */
	public void cancel(String reason) {
		Minecraft mc = Minecraft.getInstance();
		reflexes.dropUnstuck(mc, "task_cancelled");
		if (current == null) return;
		stop(mc, Task.Status.CANCELLED, reason);
	}

	/** 被反射打斷而結束(保命、撤退類)。 */
	@Override
	public void interrupt(String reflex) {
		interrupt(ErrorCode.INTERRUPTED, reflex);
	}

	/** 被反射打斷而結束，並指定錯誤碼(例如脫困累計 3 次失敗回報 {@link ErrorCode#PATH_BLOCKED})。 */
	public void interrupt(ErrorCode code, String reflex) {
		interrupt(code, "interrupted by the " + reflex + " reflex", null);
	}

	/** 反射已確定無法繼續時，回報具體原因及下一步。 */
	@Override
	public void interrupt(ErrorCode code, String reason, String hint) {
		Task t = current;
		if (t == null) return;
		t.status = Task.Status.FAILED;
		t.failCode = code;
		t.failReason = reason;
		t.failHint = hint;
		finish(Minecraft.getInstance(), true);
	}

	/** 反射暫時接手(自衛、進食)，結束後 resume。 */
	@Override
	public boolean suspend() {
		Task t = current;
		if (t == null || t.suspended) return false;
		t.suspended = true;
		t.suspendedAt = kit.tick();
		Minecraft mc = Minecraft.getInstance();
		try {
			t.suspendForReflex(mc);
		} catch (RuntimeException e) {
			t.fail(ErrorCode.INTERNAL, "error while pausing for a reflex: " + e);
		} finally {
			// 反射已經拿著的通道(任務先前與它並行)是它在用，不替它收
			kit.handOver(mc, kit.claims.free());
		}
		return true;
	}

	/** 反射結束：暫停的時間不算進逾時和「多久沒進展」；任務下一個 tick 從第一步照當下狀態接著做。 */
	@Override
	public void resume() {
		Task t = current;
		if (t == null || !t.suspended) return;
		t.suspended = false;
		long paused = Math.max(0, kit.tick() - t.suspendedAt);
		t.startTick += paused;
		t.lastProgressTick += paused;
		if (!t.running()) finish(Minecraft.getInstance(), true);
	}

	/** 目前任務(被反射暫停時也算)的政策宣告；沒有任務時什麼都不限制。 */
	@Override
	public TaskPolicy policy() {
		Task t = current;
		return t == null ? TaskPolicy.NONE : t.policy();
	}

	/** 正在執行(沒被反射暫停)的任務的政策宣告。 */
	@Override
	public TaskPolicy runningPolicy() {
		Task t = runningTask();
		return t == null ? TaskPolicy.NONE : t.policy();
	}

	/** 目前任務這一刻的脈搏；沒有任務回傳 null。 */
	@Override
	public TaskPulse pulse() {
		Task t = current;
		return t == null ? null : new TaskPulse(t.id(), t.progressCount(), t.ticksSinceProgress(), t.moves(), t.policy().stuck());
	}

	/** 目前任務訂閱的世界事件；沒有任務時通知了也沒人聽。 */
	@Override
	public WorldEvents events() {
		Task t = current;
		return t == null ? NO_LISTENERS : t.events();
	}
}
