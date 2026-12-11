package blockagent.game;


import blockagent.game.tools.ToolHost;
import blockagent.game.world.Carryover;
import blockagent.game.step.Kit;
import blockagent.game.world.WorldEvents;
import blockagent.core.result.Kv;
import blockagent.game.act.AttackConfirm;
import blockagent.game.act.Attack;
import blockagent.game.act.Occupancy;
import blockagent.core.body.Channel;
import blockagent.core.body.Claims;
import blockagent.core.reflex.DrowningPolicy;
import blockagent.game.world.TaskPolicy;
import blockagent.game.world.WorkSite;
import blockagent.game.scan.DangerZones;
import java.util.List;
import net.minecraft.world.item.ItemStack;
import java.util.function.Predicate;
import blockagent.game.act.Hands;
import blockagent.game.act.Body;
import blockagent.game.act.FillCommands;
import blockagent.game.scan.BurnEdges;
import blockagent.game.scan.Observation;
import blockagent.game.tools.Tools;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.world.RuleGuard;
import blockagent.game.world.WaterFloat;
import blockagent.BlockAgentMod;
import blockagent.Config;
import blockagent.core.ActionLogSummary;
import blockagent.core.world.BlockClassifier;
import blockagent.core.ChatPolicy;
import blockagent.core.Clock;
import blockagent.core.Event;
import blockagent.core.EventQueue;
import blockagent.core.IdleTracker;
import blockagent.core.OwnershipLedger;
import blockagent.core.Plan;
import blockagent.core.nav.PathRules;
import blockagent.game.nav.PathPolicy;
import blockagent.game.act.Moves;
import blockagent.game.nav.Nav;
import blockagent.game.nav.Walks;
import blockagent.game.nav.baritone.BaritoneNav;
import blockagent.core.PrivateMessageFilter;
import blockagent.core.items.Recipes;
import blockagent.core.VanillaData;
import blockagent.core.Session;
import blockagent.game.reflex.Reflexes;
import blockagent.game.tasks.TaskRunner;
import blockagent.mcp.AiPresence;
import blockagent.mcp.McpServer;
import blockagent.mcp.RuntimeFile;
import blockagent.mcp.ToolRegistry;
import blockagent.game.scan.Sense;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * 模組的中樞：持有所有元件，處理進入/離開世界與每個 tick 的順序。
 */
public final class Agent {
	private static Agent instance;

	/** MCP prompt 名稱，內容是打包在 jar 裡的 prompts/how-to-play.md(build.gradle 的 processResources)。 */
	public static final String HOW_TO_PLAY = "how_to_play";
	static final String HOW_TO_PLAY_RESOURCE = "/blockagent/prompts/how-to-play.md";

	static String howToPlay() {
		try (var in = Agent.class.getResourceAsStream(HOW_TO_PLAY_RESOURCE)) {
			return in == null ? null : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
		} catch (java.io.IOException e) {
			return null;
		}
	}

	public final Config config;
	public final Path gameDir;
	public final Path dataDir;
	public final Session session;
	public final EventQueue events;
	public final IdleTracker idle;
	public final ChatPolicy chatPolicy;
	public final PrivateMessageFilter privateFilter;
	public final BlockClassifier classifier;
	public final OwnershipLedger ledger = new OwnershipLedger();
	public final Memory memory = new Memory();
	public final Plan plan = new Plan();
	/** 這個世界裡任務之間留下來的東西(熔爐裡的批次、終界之眼的上一擲、沒拆完的鷹架)。 */
	public final Carryover carry = new Carryover();
	public final ActionLog log = new ActionLog();
	public final blockagent.game.act.ArcheryLog archery = new blockagent.game.act.ArcheryLog(log);
	public final RuleGuard guard;
	public final OwnershipTracker tracker;
	public final FillCommands fills = new FillCommands(this::tick);
	public final ChatGateway chat;
	public final Control control;
	/** 身體的通道(移動、視角、手)現在讓給誰：反射拿走的通道，任務不能用。 */
	public final Claims claims = new Claims();
	/** 移動鍵的唯一出口：這一 tick 誰要按什麼，tick 結尾一次按下。 */
	public final Body body = new Body(claims);

	public final Nav nav = new BaritoneNav(this::pathPolicy, this::userLooking, this::taskPlans, this::beforePath);
	public final Walks walks = new Walks(nav, this::tick, claims);
	/** 不可打斷的動作宣告的佔用；反射仲裁時看。 */
	public final Occupancy busy = new Occupancy();
	public final Hands hands = new Hands(this::taskHotbarKeep, nav::scaffoldItems, () -> pathRules().places(), busy, this::tick, claims);
	public final Observation observation;
	/** 交給任務、戰鬥與反射的那一組底座。 */
	public final Kit kit;
	public final TaskRunner tasks;
	public final Reflexes reflexes;
	/** 送視角給伺服器前避開終界使者的眼睛(§8)。 */
	public final blockagent.game.reflex.GazeGuard gaze;
	/** 尋路要繞開的怪物範圍，包含脫身時記下的位置。 */
	public final blockagent.game.scan.DangerZones danger = new blockagent.game.scan.DangerZones();
	public final BurnEdges burnEdges = new BurnEdges();
	public final blockagent.game.scan.BlazeWatch blazeWatch = new blockagent.game.scan.BlazeWatch();
	public final blockagent.game.scan.SwingWatch swingWatch = new blockagent.game.scan.SwingWatch();
	public final AttackConfirm attackConfirm = new AttackConfirm();
	public final Attack attack;
	public final Respawn respawn;
	public final Hud hud;
	public final Recipes recipes;
	public final ToolRegistry tools = new ToolRegistry();
	private McpServer mcp;
	private Path runtimeHome;
	private String runtimeToken;
	/** 最近的任務失敗和被規則擋下的動作(給規劃快照)。MCP、client、Baritone 執行緒都會寫，用 synchronized。 */
	private final java.util.ArrayDeque<String> recentProblems = new java.util.ArrayDeque<>();
	static final int RECENT_PROBLEMS = 6;
	private volatile Path planFile;
	private long planRevision; // guarded by plan
	private long worldEpoch;   // client thread only

	private volatile String worldKey;
	/** AI 用 set_status 寫在 HUD 第二行的一句話。 */
	private volatile String statusText = "";
	private volatile long tick;
	/** 斷線原因(由 Mixin 在伺服器斷線時設定)；null 表示使用者自己離開。 */
	private volatile String disconnectReason;
	/** 停下所有動作。 */
	private void stopEverything(String reason) {
		Minecraft mc = Minecraft.getInstance();
		walks.release();
		body.surrender();
		if (mc.gameMode != null) {
			mc.gameMode.stopDestroyBlock();
			if (mc.player != null && mc.player.isUsingItem()) hands.surrender(mc);
		}
		// 取消任務之後就問不到它開過容器了，要先記下來
		boolean opened = tasks.openedContainer();
		// 先停下所有反射再取消任務：反過來的話，取消任務會去放掉脫困反射，斷線時那段收尾沒有保護
		reflexes.stopAll();
		tasks.cancel(reason);
		if (opened && mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu) {
			mc.player.closeContainer();
		}
	}

	/** 剛死掉：取消任務，反射也停下，不然按著的跳鍵、使用鍵和盾牌會留到重生後。 */
	private void died() {
		tasks.cancel("died");
		reflexes.stopAll();
		walks.release();
	}

	private TaskPolicy taskPolicy() {
		return tasks.policy();
	}

	private WorldEvents taskEvents() {
		return tasks.events();
	}

	private void otherPlaced(BlockPos pos) {
		observation.onOtherPlaced(pos);
	}

	/** 目前任務的編號；沒有任務是 0。 */
	private long taskId() {
		var cur = tasks == null ? null : tasks.current();
		return cur == null ? 0 : cur.id();
	}

	/** get_self 裡「正在做什麼」那幾行：任務、工作階段、反射。 */
	private String activity() {
		var task = tasks.current();
		return (task == null ? "task=none" : Kv.of().put("task", task.name()).raw(task.progress()).toString())
			+ "\n" + Kv.of().put("session", session.state()) + "\nreflexes=" + reflexes.summary();
	}

	public static Agent get() {
		return instance;
	}

	/** AI 正在控制角色(工作階段進行中)；給 Mixin 用，還沒建立時是 false。 */
	public static boolean aiInControl() {
		Agent a = instance;
		return a != null && a.session.isRunning();
	}

	public Agent(Config config, Path gameDir) throws IOException {
		instance = this;
		this.config = config;
		this.gameDir = gameDir;
		this.dataDir = gameDir.resolve("blockagent");
		Clock clock = Clock.SYSTEM;
		this.session = new Session();
		this.events = new EventQueue(clock);
		this.idle = new IdleTracker(clock, config.idleReminderSeconds * 1000L);
		this.chatPolicy = new ChatPolicy(clock, config.chatEnabled, config.chatIntervalSeconds * 1000L);
		this.privateFilter = new PrivateMessageFilter(config.privateMessagePatterns);
		if (!privateFilter.invalidPatterns().isEmpty()) {
			blockagent.BlockAgentMod.LOG.warn("config 的 privateMessagePatterns 有格式錯誤的 regex，已略過：{}", privateFilter.invalidPatterns());
		}
		this.classifier = BlockClassifier.fromJson(Agent.class.getResourceAsStream("/blockagent/natural_blocks.json"));
		this.guard = new RuleGuard(session, classifier, ledger, this::tick, this::taskPolicy, this::taskId, log, events, this::noteProblem);
		this.attack = new Attack(attackConfirm, log, this::tick);
		this.tracker = new OwnershipTracker(ledger, guard, this::tick, events, this::taskEvents, this::otherPlaced);
		this.chat = new ChatGateway(session, events, fills::consumeFeedback, this::taskEvents, privateFilter, chatPolicy);
		this.control = new Control(session, config, chatPolicy, events, log, nav::freeLook, this::stopEverything);
		this.observation = new Observation(this::tick, guard, events, log, this::activity, memory::size);
		Sense.attackerSource(observation::attacker);
		this.kit = new Kit(this::tick, config, claims, body, hands, busy, attack, archery, fills, nav, walks, guard, tracker, log, events, observation,
			danger, burnEdges, blazeWatch, swingWatch, carry, control::userLooking);
		this.tasks = new TaskRunner(kit, session, idle, this::noteProblem, this::planSuffix);
		this.reflexes = new Reflexes(kit, tasks, session, control::userLooking, config.lockedReflexes);
		tasks.attach(reflexes);
		tracker.standing().whenItemSpawned(reflexes::onItemSpawn);
		tracker.standing().whenItemPickedUp(reflexes::onItemPickedUp);
		Moves.beforeAim(this::beforeAim);
		this.gaze = new blockagent.game.reflex.GazeGuard(session, log);
		this.respawn = new Respawn(this::tick, events, log, this::died);
		this.hud = new Hud(this);
		this.recipes = VanillaData.fromClasspath(Agent.class.getClassLoader()).recipes();
		Tools.registerAll(tools, new ToolHost(kit, tasks, reflexes, session, idle, chat, recipes, memory, plan, this::planChanged, this::planSuffix,
			dataDir.resolve("worlds"), this::worldKey, this::setStatusText, this::recordEventDelivery));
		events.setOnDrop(ev -> log.log(ActionLog.Source.system, "event_dropped", ActionLog.Ids.event(ev.id()),
			"type=" + ev.type() + " level=" + ev.level().name()));
		tools.setCallObserver(this::logToolCall);
		tools.setResponseSuffix(this::unreadSummary);
		session.addListener(this::onSessionChange);
	}

	public void startMcp() throws IOException {
		String token = McpServer.newToken();
		mcp = new McpServer(tools, token, BlockAgentMod.version(), Instructions.TEXT);
		// 一般 MCP client 沒有專用 CLI 注入提示詞，用 prompts/get 也拿得到玩法說明(打包在 jar 裡)
		mcp.addPrompt(HOW_TO_PLAY, "How to play Minecraft with these tools (guide in Traditional Chinese; reply to people in Traditional Chinese)",
			Agent::howToPlay);
		mcp.setOnInitialize(ci -> {
			log.log(ActionLog.Source.system, "mcp_initialize", ci.clientName() + " " + ci.clientVersion() + " protocol=" + ci.protocolVersion());
			BlockAgentMod.LOG.info("AI 端已連線：{} {}(MCP {})", ci.clientName(), ci.clientVersion(), ci.protocolVersion());
		});
		mcp.setOnClose(() -> {
			log.log(ActionLog.Source.system, "mcp_close", "AI 端結束連線");
			BlockAgentMod.LOG.info("AI 端結束連線");
		});
		String planToken = McpServer.newToken();
		mcp.setPlanBridge(planToken, new McpServer.PlanBridge() {
			@Override
			public JsonObject context() {
				return planSnapshot();
			}

			@Override
			public String accept(JsonObject result) {
				try {
					return ClientThread.call(() -> acceptPlan(result, planLocation()));
				} catch (Exception e) {
					return "game did not respond";
				}
			}
		});
		mcp.setStatusSupplier(() -> {
			JsonObject o = new JsonObject();
			o.addProperty("state", session.state().name());
			return o;
		});
		int port = mcp.start(config.mcpPort);
		Path home = RuntimeFile.defaultHome();
		RuntimeFile.write(home, port, token, planToken);
		runtimeHome = home;
		runtimeToken = token;
		BlockAgentMod.LOG.info("MCP 伺服器：http://127.0.0.1:{}/mcp", port);
	}

	public void shutdown() {
		if (mcp != null) mcp.close();
		if (runtimeHome != null) RuntimeFile.delete(runtimeHome, runtimeToken);
		saveLedger();
		log.close();
		BaritoneNav.shutdownExecutor();
	}

	/** AI 端在不在，給 HUD 用。 */
	public AiPresence aiPresence() {
		return mcp == null ? AiPresence.NONE : mcp.presence();
	}

	public int mcpPort() {
		return mcp == null ? -1 : mcp.port();
	}

	public long tick() {
		return tick;
	}

	public String worldKey() {
		return worldKey;
	}

	String statusText() {
		return statusText;
	}

	/** AI 寫的那句話；空字串表示不顯示。 */
	public void setStatusText(String text) {
		statusText = text == null ? "" : text;
	}

	public void setDisconnectReason(String r) {
		disconnectReason = r;
	}

	// ---- 世界 ----

	public void onJoin(Minecraft mc) {
		if (pendingDisconnect) finishDisconnect();
		worldEpoch++;
		worldKey = WorldKey.current(mc, dataDir.resolve("worlds"));
		disconnectReason = null;
		// 上個世界沒送出去的事件(例如 session_ended、died)不帶到新世界
		events.drainAll();
		events.takeDroppedCount();
		tasks.clearResults();
		tracker.reset();
		carry.clear();
		respawn.reset();
		guard.clearCache();
		Path dir = dataDir.resolve("worlds").resolve(worldKey);
		memory.load(dir.resolve("memory.json"));
		loadLedger(dir.resolve("ownership.json"));
		loadPlan(dir.resolve("plan.json"));
		synchronized (recentProblems) {
			recentProblems.clear();
		}
		log.open(dataDir.resolve("logs").resolve(worldKey));
		log.log(ActionLog.Source.system, "join", worldKey);
		reflexes.resetEnabled();
		observation.resetWorld();
		danger.clear();
		burnEdges.clear();
		blazeWatch.clear();
		swingWatch.clear();
		attackConfirm.clear();
		chat.clear();
		setStatusText("");
		session.enterWorld();
		nav.sync();
		if (!BaritoneNav.mixinTargetsPresent() && mc.player != null) {
			// 混淆版 Baritone 會讓模組的 Baritone Mixin 靜默失效：在聊天欄提醒使用者(只顯示在自己的畫面)
			mc.player.sendSystemMessage(net.minecraft.network.chat.Component.literal(
				"[BlockAgent] 裝的 Baritone 可能是混淆版，尋路時不會避開別人的方塊。請改裝 baritone-unoptimized-fabric。")
				.withStyle(net.minecraft.ChatFormatting.RED));
		}
		events.add("world_joined", Event.Level.PROMPT, blockagent.core.result.Kv.of().put("world", worldKey).put("memory", memory.size())
			+ " | AI not started yet | hint=wait_events until session_started" + (memory.size() > 0 ? ", then memory_read" : ""));
	}

	/**
	 * 在同一個世界內重置代理的所有工作階段與暫態紀錄，回到剛進世界的 {@code READY} 狀態(供共享測試世界池在場地切換時使用)。
	 */
	public void resetInWorld() {
		stopEverything("world reset");
		worldEpoch++;
		events.drainAll();
		events.takeDroppedCount();
		tasks.clearResults();
		tracker.reset();
		carry.clear();
		respawn.reset();
		guard.clearCache();
		ledger.clearAll();
		memory.clear();
		synchronized (plan) {
			plan.clear();
			planRevision++;
		}
		synchronized (recentProblems) {
			recentProblems.clear();
		}
		reflexes.resetEnabled();
		observation.resetWorld();
		danger.clear();
		burnEdges.clear();
		blazeWatch.clear();
		swingWatch.clear();
		attackConfirm.clear();
		chat.clear();
		archery.disconnect();
		setStatusText("");
		session.enterWorld();
		nav.sync();
		events.add("world_joined", Event.Level.PROMPT, blockagent.core.result.Kv.of().put("world", worldKey).put("memory", memory.size())
			+ " | AI not started yet | hint=wait_events until session_started");
	}

	public void onDisconnect(Minecraft mc) {
		// 先停下所有動作；斷線原因由 Mixin 在 onDisconnect 記下，但它和 Fabric 斷線事件的先後不一定，
		// 所以等下一個 tick 再判斷是「斷線」還是「自己離開」
		stopEverything("session ended");
		log.log(ActionLog.Source.system, "disconnect_event", disconnectReason);
		pendingDisconnect = true;
		if (disconnectReason != null) finishDisconnect();
	}

	private volatile boolean pendingDisconnect;

	private void finishDisconnect() {
		if (!pendingDisconnect) return;
		pendingDisconnect = false;
		Session.EndReason reason = disconnectReason != null ? Session.EndReason.DISCONNECTED : Session.EndReason.LEFT_WORLD;
		session.end(reason);
		saveLedger();
		ledgerFile = null;
		ledger.clearTransient();
		tracker.reset();
		carry.smelting.clear();
		memory.unload();
		synchronized (plan) {
			planFile = null;
			plan.clear();
		}
		archery.disconnect();
		log.log(ActionLog.Source.system, "disconnect", reason.name() + (disconnectReason != null ? " " + disconnectReason : ""));
		log.close();
		worldKey = null;
	}

	private Path ledgerFile;

	private void loadLedger(Path file) {
		ledgerFile = file;
		try {
			if (Files.exists(file)) {
				ledger.loadJson(JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject());
			} else {
				ledger.loadJson(null);
			}
		} catch (IOException | RuntimeException e) {
			BlockAgentMod.LOG.warn("讀取所有權帳本失敗：{}", e.toString());
			ledger.loadJson(null);
		}
	}

	void saveLedger() {
		if (ledgerFile == null) return;
		try {
			blockagent.core.AtomicFiles.writeString(ledgerFile, new GsonBuilder().create().toJson(ledger.toJson()));
		} catch (IOException e) {
			BlockAgentMod.LOG.warn("寫入所有權帳本失敗：{}", e.toString());
		}
	}

	// ---- 計畫與規劃服務 ----

	void loadPlan(Path file) {
		synchronized (plan) {
			planFile = file;
			try {
				plan.loadJson(Files.exists(file) ? JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject() : null);
			} catch (IOException | RuntimeException e) {
				BlockAgentMod.LOG.warn("讀取計畫失敗：{}", e.toString());
				plan.clear();
			}
		}
	}

	/** 計畫改了：存檔。呼叫端應持有 {@code synchronized (plan)} 或透過這裡序列化。 */
	public void planChanged() {
		synchronized (plan) {
			planRevision++;
			Path file = planFile;
			if (file != null) {
				try {
					blockagent.core.AtomicFiles.writeString(file, new GsonBuilder().setPrettyPrinting().create().toJson(plan.toJson()));
				} catch (IOException e) {
					BlockAgentMod.LOG.warn("寫入計畫失敗：{}", e.toString());
				}
			}
		}
	}

	private static String clip(String s, int max) {
		String t = ChatPolicy.sanitize(s);
		return t.codePointCount(0, t.length()) <= max ? t : t.substring(0, t.offsetByCodePoints(0, max));
	}

	/** 附在事件後面的計畫提醒：{@code " | plan_step=2/5 \"…\""}；沒有計畫時是空字串。 */
	public String planSuffix() {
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

	record PlanLocation(long world, String dimension) {
		JsonObject basis(long revision) {
			JsonObject out = new JsonObject();
			out.addProperty("world", world);
			out.addProperty("revision", revision);
			out.addProperty("dimension", dimension);
			return out;
		}
	}

	private PlanLocation planLocation() {
		Minecraft mc = Minecraft.getInstance();
		return mc.player == null || mc.level == null || worldKey == null || pendingDisconnect ? null
			: new PlanLocation(worldEpoch, mc.level.dimension().identifier().toString());
	}

	/** 規劃文字及其依據在同一個 client tick 取樣，避免把已變動的計畫版本附到舊快照。 */
	private JsonObject planSnapshot() {
		try {
			return ClientThread.call(() -> {
				PlanLocation here = planLocation();
				JsonObject out = new JsonObject();
				synchronized (plan) {
					Minecraft mc = Minecraft.getInstance();
					out.addProperty("snapshot", planContext(
						here == null ? "not in a world" : observation.self(mc),
						here == null ? "none" : observation.surroundings(mc, PLANNER_SURROUNDINGS_RADIUS, false),
						session.state().name(), plan.render(), memory.all(),
						recentTaskSummaries(), recentProblems(), recentChatSummaries(),
						tools.list().stream().map(ToolRegistry.Tool::name).toList(),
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
		var list = tasks.recentResults(RECENT_TASKS);
		if (list.isEmpty()) return java.util.List.of();
		var out = new java.util.ArrayList<String>(list.size());
		for (var r : list) {
			String text = r.text();
			int planTag = text.indexOf(" | plan_step=");
			if (planTag >= 0) text = text.substring(0, planTag);
			out.add(clip(r.type() + " " + text, SNAPSHOT_LINE_CHARS));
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

	static String planContext(String self, String surroundings, String state, String planText, java.util.Map<String, String> mem,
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
	String acceptPlan(JsonObject r, PlanLocation here) {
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
			planChanged();
			events.add("plan_ready", Event.Level.PROMPT, planEventText(plan));
			log.log(ActionLog.Source.system, "plan_ready", plan.render());
		}
		return null;
	}

	private static String stalePlanReason(JsonObject basis, PlanLocation here, long revision) {
		if (basis == null) return "snapshot_unavailable";
		if (!here.dimension().equals(basis.get("dimension").getAsString())) return "dimension_changed";
		return basis.get("revision").getAsLong() != revision ? "plan_advanced" : null;
	}

	/** plan_ready 事件的一行：目標、建議和所有步驟。 */
	static String planEventText(Plan p) {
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

	// ---- 工作階段 ----

	private void onSessionChange(Session.State from, Session.State to, String cause) {
		log.log(ActionLog.Source.system, "session", from + " -> " + to + " (" + cause + ")");
		switch (to) {
			case RUNNING -> {
				control.releaseMouse();
				body.takeOver(Minecraft.getInstance());
				nav.sync();
				if (from == Session.State.READY) {
					events.add("session_started", Event.Level.URGENT, "AI started | hint=get_self, get_surroundings, memory_read" + planSuffix());
				} else {
					events.add("user_resumed", Event.Level.URGENT, "AI resumed | hint=get_self and get_surroundings again" + planSuffix());
				}
				idle.touch();
			}
			case PAUSED -> {
				control.restoreMouse();
				nav.sync();
			}
			case ENDED -> {
				stopEverything("session ended");
				nav.sync();
				String why = switch (session.endReason()) {
					case LEFT_WORLD -> "reason=left_world";
					case DISCONNECTED -> "reason=disconnected" + (disconnectReason != null ? " detail=" + blockagent.core.result.Kv.quote(disconnectReason) : "");
					case null -> "reason=ended";
				};
				events.add("session_ended", Event.Level.URGENT, why + " | no further actions will run | hint=summarize in 2-3 sentences and end your turn");
			}
			default -> {
			}
		}
	}

	// ---- tick(順序：Control → Reflex → TaskRunner → 事件) ----

	public void onEndTick(Minecraft mc) {
		tick++;
		if (pendingDisconnect) finishDisconnect();
		control.tick(mc);
		if (mc.player == null || mc.level == null) return;
		// 這個 tick 的反射、任務、觀察共用同一份世界快照
		Sense.beginTick();
		try {
			tickInWorld(mc);
		} finally {
			Sense.endTick();
		}
	}

	/**
	 * 感知：決策之前先更新跨 tick 的觀測(揮手、烈焰使者蓄力、龍息)，並每 10 tick 發布一次給尋路執行緒的避怪範圍與燒傷邊緣
	 * (Baritone 在背景執行緒算路線，只讀這裡發布的不可變清單)。
	 */
	private void observeWorld(Minecraft mc) {
		blazeWatch.tick(mc, tick);
		swingWatch.tick(mc, tick);
		burnEdges.refreshBreath(mc);
		if (tick % 10 == 0) {
			danger.refresh(mc, tick);
			burnEdges.refresh(mc);
		}
	}

	private void tickInWorld(Minecraft mc) {
		tracker.tick(mc);
		archery.tick(mc.level, tick);
		// 暫停、待命時使用者自己放的方塊也要定期存檔
		if (tick % 200 == 0 && ledger.takeDirty()) saveLedger();
		// ENDED 時的停止只在狀態改變那一刻做一次(onSessionChange)。之後角色交還給使用者，
		// 不能每個 tick 都 stopEverything：裡面會放開所有按鍵，使用者按住的移動鍵也會一直被放開。
		// 死掉時只負責重生，反射和任務都不跑。這兩種情況只放開自己按著的鍵。
		if (!session.isRunning() || respawn.tick(mc)) {
			body.letGo(mc);
			hands.handOver(mc);
			return;
		}
		observeWorld(mc);
		try {
			reflexes.tick(mc);
			tasks.tick(mc);
			blockagent.game.tasks.station.WriteSignTask.closeStrayEditor(mc, tasks.current());
			landIfFlying(mc);
			keepAfloat(mc);
		} finally {
			body.commit(mc);
			hands.commit(mc);
			// 這個 tick 裡任務與反射改變的要求、剛更新的避讓範圍，在導航下一次算路前換上去
			nav.sync();
		}
		observation.tick(mc);
		if (idle.poll(tasks.hasActiveTask())) {
			String hint;
			synchronized (plan) {
				hint = plan.current() != null ? "continue the plan" + planSuffix()
					: plan.finished() ? "the plan is finished; set a local follow-up with plan(action=set) or pick the next milestone (request_plan without goal if available)"
					: "set a local goal with plan(action=set) or pick a long-term goal (request_plan without goal if available)";
			}
			events.add("idle_reminder", Event.Level.PROMPT, "no task and no recent actions | hint=" + hint);
		}
	}

	/** 目前任務(被反射暫停時也算)宣告要留在快捷列的物品。 */
	private Predicate<ItemStack> taskHotbarKeep() {
		return tasks.policy().hotbarKeep().get();
	}

	/**
	 * 導航現在要照的規矩與要避開的地方；AI 沒在執行時回 null(導航與它的 Mixin 不介入)。
	 * 正在保命、撤退或戰鬥時不帶避怪圈：重疊的避怪圈會讓搜尋展開上百萬個節點、卡住 1 秒以上，這時要立刻算出短路線。
	 */
	private PathPolicy pathPolicy() {
		if (!session.isRunning()) return null;
		Reflexes.Kind reflex = reflexes.active();
		List<DangerZones.Zone> threats = List.of();
		if (reflex == null || reflex == Reflexes.Kind.EAT || reflex == Reflexes.Kind.UNSTUCK) {
			// 主動交戰的目標本身不避開
			int engaged = danger.ignoredEntityId();
			threats = engaged < 0 ? danger.snapshot() : danger.snapshot().stream().filter(z -> z.entityId() != engaged).toList();
		}
		WorkSite site = tasks.policy().site().get();
		return new PathPolicy(pathRules(), site::noScaffoldAt, (x, y, z, state) -> guard.canPathBreak(site, x, y, z, state), threats,
			burnEdges.costs(), burnEdges.clouds(), reflex == Reflexes.Kind.BREATH_AVOID);
	}

	/** 現在走路的一方對導航的要求：執行中的任務宣告的，加上自衛、撤退期間只用走的(docs/ARCHITECTURE.md §5)。 */
	private PathRules pathRules() {
		TaskPolicy policy = tasks.runningPolicy();
		PathRules rules = policy.path().get().portals(policy.crossesDimensions());
		Reflexes.Kind reflex = reflexes.active();
		return reflex != null && reflex.walksOnly() ? rules.walkOnly() : rules;
	}

	/** 轉頭對準之前：視角被反射拿著時任務不能轉；可以轉就先停下導航。 */
	private void beforeAim() {
		claims.need(Channel.LOOK);
		if (walks.any()) walks.release();
	}

	/** 換人接手：收掉這些通道上還按著的東西(腳含導航的目標與移動鍵，手是使用鍵)。 */
	public void handOver(Minecraft mc, Set<Channel> channels) {
		kit.handOver(mc, channels);
	}

	private boolean userLooking() {
		return control.userLooking();
	}

	/** 開始尋路前把墊腳方塊換上快捷列，讓導航第一次算路就讀得到。 */
	private void beforePath(Minecraft mc) {
		hands.stageScaffold(mc, _ -> false);
	}

	/** 這一格是目前任務(被反射暫停時也算)自己預計要蓋的。 */
	private boolean taskPlans(BlockPos pos) {
		return tasks.policy().planned().test(pos);
	}

	/**
	 * 創造模式飛行中要移動時先落地：Baritone 只會走路，飛行時照走路的方式按鍵會快得不正常。
	 * 跟玩家連按兩下空白鍵關掉飛行一樣(LocalPlayer.aiStep 的做法)。
	 */
	private void landIfFlying(Minecraft mc) {
		var abilities = mc.player.getAbilities();
		if (!abilities.flying) return;
		var t = tasks.current();
		if (!walks.any() && (t == null || !t.moves())) return;
		abilities.flying = false;
		mc.player.onUpdateAbilities();
		log.log(ActionLog.Source.system, "stop_flying", "要移動了，先關掉飛行");
	}

	/** 待機或在水中做非移動任務時，主動按住空白鍵保持浮在水面，避免思考空檔沉底溺水。 */
	private void keepAfloat(Minecraft mc) {
		var p = mc.player;
		if (p == null || mc.level == null || mc.options == null) return;
		boolean movementOwned = claims.taken().contains(Channel.MOVE) || walks.any() || tasks.hasRunningMovingTask();
		boolean openSurface = p.isInWater() && WaterFloat.hasOpenSurfaceAbove(mc.level, p.blockPosition());
		if (DrowningPolicy.shouldKeepAfloat(p.isInWater(), p.onGround(),
			p.isEyeInFluid(net.minecraft.tags.FluidTags.WATER), p.isPassenger(), p.getAbilities().flying,
			openSurface, movementOwned)) {
			body.press(Body.Key.JUMP);
		}
	}

	private void logToolCall(ToolRegistry.CallOutcome outcome) {
		String summary = ActionLogSummary.formatToolCall(outcome.toolName(), outcome.result().isOk(),
			outcome.baseText(), outcome.waitNote(), outcome.eventDelivery(), outcome.note());
		log.log(ActionLog.Source.ai, outcome.toolName(),
			ActionLog.Ids.of(outcome.callId(), outcome.taskId(), 0, outcome.eventIds()),
			ActionLogSummary.redactWrittenText(outcome.toolName(), outcome.args()), summary);
	}

	/** 記錄本次送交給 AI 的事件摘要與事件 ID，並附掛到目前呼叫上下文。 */
	public String recordEventDelivery(String via, String toolName, EventQueue.Delivery delivery) {
		if (delivery.isEmpty()) return "";
		java.util.List<Long> ids = delivery.events().stream().map(Event::id).filter(id -> id > 0).toList();
		String summary = ActionLogSummary.formatEventDelivery(via, toolName, delivery);
		ToolRegistry.CallContext ctx = ToolRegistry.currentCall();
		long callId = ctx == null ? 0 : ctx.callId();
		long taskId = ctx == null ? 0 : ctx.taskId();
		if (ctx != null) {
			ctx.addEventIds(ids);
			ctx.setEventDelivery(summary);
		}
		log.log(ActionLog.Source.system, "events_delivered", ActionLog.Ids.of(callId, taskId, 0, ids), summary);
		return EventQueue.render(delivery);
	}

	/** 每個工具回應最後附上的未讀事件摘要。 */
	public String unreadSummary(String toolName) {
		// HUD 更新的回應可能被呼叫端略過，保留事件給後續的 wait_events。
		// wait_events 自己決定要送哪些事件：task_only=true 時刻意留下的 task_progress 不能在這裡倒出去。
		if ("set_status".equals(toolName) || "wait_events".equals(toolName)) return "";
		return recordEventDelivery("response_suffix", toolName, events.drain());
	}
}
