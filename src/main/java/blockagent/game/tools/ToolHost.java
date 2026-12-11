package blockagent.game.tools;

import blockagent.core.EventQueue;
import blockagent.core.IdleTracker;
import blockagent.game.Memory;
import blockagent.core.Plan;
import blockagent.core.Session;
import blockagent.core.items.Recipes;
import blockagent.game.ChatGateway;
import blockagent.game.reflex.Reflexes;
import blockagent.game.step.Kit;
import blockagent.game.tasks.TaskRunner;

import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 工具做事要用的那一組：底座、任務排程、反射、配方、記憶與計畫。拿不到 MCP 伺服器、畫面與生命週期。 */
public final class ToolHost {
	/** 把這次交給 AI 的事件記進紀錄並掛到目前的呼叫上，回傳要附在回應裡的文字。 */
	@FunctionalInterface
	public interface Deliveries {
		String record(String via, String toolName, EventQueue.Delivery delivery);
	}

	public final Kit kit;
	public final TaskRunner tasks;
	public final Reflexes reflexes;
	public final Session session;
	public final IdleTracker idle;
	public final ChatGateway chat;
	public final Recipes recipes;
	public final Memory memory;
	/** 計畫；讀寫時對它加鎖，改完呼叫 {@link #planChanged}。 */
	public final Plan plan;
	public final Runnable planChanged;
	/** 附在回應後面的目前計畫摘要。 */
	public final Supplier<String> planSuffix;
	/** 各個世界的資料放在這個資料夾底下。 */
	public final Path worldsDir;
	/** 現在這個世界的鍵；不在世界裡是 null。 */
	public final Supplier<String> worldKey;
	/** 寫在 HUD 第二行的一句話。 */
	public final Consumer<String> statusText;
	public final Deliveries deliveries;

	public ToolHost(Kit kit, TaskRunner tasks, Reflexes reflexes, Session session, IdleTracker idle, ChatGateway chat, Recipes recipes, Memory memory,
			Plan plan, Runnable planChanged, Supplier<String> planSuffix, Path worldsDir, Supplier<String> worldKey, Consumer<String> statusText, Deliveries deliveries) {
		this.kit = kit;
		this.tasks = tasks;
		this.reflexes = reflexes;
		this.session = session;
		this.idle = idle;
		this.chat = chat;
		this.recipes = recipes;
		this.memory = memory;
		this.plan = plan;
		this.planChanged = planChanged;
		this.planSuffix = planSuffix;
		this.worldsDir = worldsDir;
		this.worldKey = worldKey;
		this.statusText = statusText;
		this.deliveries = deliveries;
	}
}
