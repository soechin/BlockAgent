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
import blockagent.game.world.LedgerFile;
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
import blockagent.game.nav.NavTrace;
import blockagent.game.nav.OwnNav;
import blockagent.game.nav.Walks;
import blockagent.game.nav.baritone.BaritoneNav;
import blockagent.core.PrivateMessageFilter;
import blockagent.core.items.Recipes;
import blockagent.core.VanillaData;
import blockagent.core.Session;
import blockagent.game.reflex.Reflexes;
import blockagent.game.tasks.TaskRunner;
import blockagent.game.tasks.TaskWorld;
import blockagent.mcp.AiPresence;
import blockagent.mcp.McpServer;
import blockagent.mcp.RuntimeFile;
import blockagent.mcp.ToolRegistry;
import blockagent.game.scan.Sense;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.io.IOException;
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
	private final LedgerFile ledgerFile = new LedgerFile(ledger);
	public final Memory memory = new Memory();
	public final Plan plan = new Plan();
	final Planning planning;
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

	public final Nav nav;
	public final Walks walks;
	/** 不可打斷的動作宣告的佔用；反射仲裁時看。 */
	public final Occupancy busy = new Occupancy();
	public final Hands hands;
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
		this.tracker = new OwnershipTracker(ledger, guard, this::tick, events, this::taskEvents, this::otherPlaced,
			note -> log.log(ActionLog.Source.ai, "block_action_failed", ActionLog.Ids.task(taskId()), note));
		this.hands = new Hands(this::taskHotbarKeep, this::navScaffoldItems, () -> pathRules().places(), busy, this::tick, claims);
		this.nav = createNav();
		this.walks = new Walks(nav, this::tick, claims);
		this.chat = new ChatGateway(session, events, fills::consumeFeedback, this::taskEvents, privateFilter, chatPolicy);
		this.control = new Control(session, config, chatPolicy, events, log, nav::freeLook, this::stopEverything);
		this.observation = new Observation(this::tick, guard, events, log, this::activity, memory::size);
		Sense.attackerSource(observation::attacker);
		this.planning = new Planning(plan, memory, session, observation, chat, events, log, this::planLocation, this::recentTaskLines, this::toolNames);
		this.kit = new Kit(this::tick, config, claims, body, hands, busy, attack, archery, fills, nav, walks, guard, tracker, log, events, observation,
			danger, burnEdges, blazeWatch, swingWatch, carry, control::userLooking);
		this.tasks = new TaskRunner(kit, TaskWorld.game(kit), session, idle, this::noteProblem, planning::suffix);
		this.reflexes = new Reflexes(kit, tasks, session, control::userLooking, config.lockedReflexes);
		tasks.attach(reflexes);
		tracker.standing().whenItemSpawned(reflexes::onItemSpawn);
		tracker.standing().whenItemPickedUp(reflexes::onItemPickedUp);
		Moves.beforeAim(this::beforeAim);
		Moves.navAimValidator(this::allowNavAim);
		this.gaze = new blockagent.game.reflex.GazeGuard(session, log);
		this.respawn = new Respawn(this::tick, events, log, this::died);
		this.hud = new Hud(this);
		this.recipes = VanillaData.fromClasspath(Agent.class.getClassLoader()).recipes();
		Tools.registerAll(tools, new ToolHost(kit, tasks, reflexes, session, idle, chat, recipes, memory, plan, planning::changed, planning::suffix,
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
				return planning.snapshot();
			}

			@Override
			public String accept(JsonObject result) {
				try {
					return ClientThread.call(() -> planning.accept(result));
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
		ledgerFile.save();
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
		ledgerFile.open(dir.resolve("ownership.json"));
		planning.load(dir.resolve("plan.json"));
		planning.clearProblems();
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
		if (nav instanceof BaritoneNav && !BaritoneNav.mixinTargetsPresent() && mc.player != null) {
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
		planning.reset();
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
		ledgerFile.close();
		ledger.clearTransient();
		tracker.reset();
		carry.smelting.clear();
		memory.unload();
		planning.unload();
		archery.disconnect();
		log.log(ActionLog.Source.system, "disconnect", reason.name() + (disconnectReason != null ? " " + disconnectReason : ""));
		log.close();
		worldKey = null;
	}

	// ---- 規劃 ----

	private void noteProblem(String line) {
		planning.noteProblem(line);
	}

	private Planning.Location planLocation() {
		Minecraft mc = Minecraft.getInstance();
		return mc.player == null || mc.level == null || worldKey == null || pendingDisconnect ? null
			: new Planning.Location(worldEpoch, mc.level.dimension().identifier().toString());
	}

	private java.util.List<String> recentTaskLines() {
		return tasks.recentResults(Planning.RECENT_TASKS).stream().map(r -> r.type() + " " + r.text()).toList();
	}

	private java.util.List<String> toolNames() {
		return tools.list().stream().map(ToolRegistry.Tool::name).toList();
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
					events.add("session_started", Event.Level.URGENT, "AI started | hint=get_self, get_surroundings, memory_read" + planning.suffix());
				} else {
					events.add("user_resumed", Event.Level.URGENT, "AI resumed | hint=get_self and get_surroundings again" + planning.suffix());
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
		if (tick % 200 == 0) ledgerFile.saveIfDirty();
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
			nav.sync();
			if (nav.tick(mc)) reflexes.pauseTask();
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
				hint = plan.current() != null ? "continue the plan" + planning.suffix()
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

	/** 現在走路的一方對導航的要求：執行中的任務宣告的，加上自衛、撤退期間只用走的(docs/ARCHITECTURE.md §4.7)。 */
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

	/** 導航自己瞄準時驗證通道與持有者版本，仍有效才保留路徑。 */
	private boolean allowNavAim(Object holder, long version) {
		claims.need(Channel.LOOK);
		return walks.isCurrent(holder, version);
	}

	private List<net.minecraft.world.item.Item> navScaffoldItems() {
		return nav.scaffoldItems();
	}

	/** 依開發設定 {@code -Dblockagent.nav=baritone|own} 建立尋路器(預設 baritone，不做自動退回)。 */
	private Nav createNav() {
		String engine = System.getProperty("blockagent.nav", "baritone").strip().toLowerCase(java.util.Locale.ROOT);
		return switch (engine) {
			case "baritone" -> new BaritoneNav(this::pathPolicy, this::userLooking, this::taskPlans, this::beforePath);
			case "own" -> new OwnNav(this::pathPolicy, this::userLooking, this::tick, claims, body, hands, guard, tracker,
				log, this::taskPlans, this::beforePath, new NavTrace(dataDir.resolve("nav-dumps")));
			default -> throw new IllegalArgumentException("不支援的 blockagent.nav 引擎設定：" + engine + "(僅接受 baritone 或 own)");
		};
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
		boolean groundedOrShallow = p.onGround()
			|| (p.isInWater() && WaterFloat.hasShallowFooting(mc.level, p.blockPosition()));
		if (DrowningPolicy.shouldKeepAfloat(p.isInWater(), groundedOrShallow,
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
