package blockagent.game.reflex;

import blockagent.game.step.ReflexLink;
import blockagent.game.step.TaskLink;
import blockagent.core.Session;
import java.util.Collection;
import blockagent.game.step.Kit;
import java.util.function.BooleanSupplier;
import blockagent.core.body.Channel;
import blockagent.core.reflex.ReflexPolicy;
import net.minecraft.core.BlockPos;
import java.util.function.Predicate;
import java.util.function.LongSupplier;
import blockagent.game.scan.Sighting;
import blockagent.game.ActionLog;
import blockagent.core.result.Kv;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 反射的仲裁：依優先序挑一種接手、管時限、暫停與恢復任務、送事件與寫行動記錄。
 * 每種反射是一個 {@link Reflex}(觸發、動作、結束條件)；不搶佔任務的例行檢查是 {@link Watch}。
 * 只看自己的狀態和環境，不看其他玩家；所有動作都經過守門員，暫停時完全不執行。
 */
public final class Reflexes implements ReflexLink {
	/**
	 * 依優先順序排列：保命 > 撤退 > 自衛 > 進食 > 脫困。岩漿排在著火前面：碰到岩漿一定也著火，
	 * 著火反射只會原地找水，留在岩漿裡會燒死(docs/REVIEW.md C4)。
	 */
	public enum Kind {
		DROWNING("survival", true), LAVA_AVOID("survival", true), ON_FIRE("survival", true), FALL("survival", false),
		// 爆炸(SPEC §7.1)：點燃的 TNT 範圍內(威力 × 2 = 8 格)才觸發，跑到範圍外 2 格才結束，接著做任務
		BLAST_AVOID("survival", false),
		// 終界龍危險的觸發、選位與退出距離見 SPEC §7.1。
		BREATH_AVOID("survival", false),
		// 撤退：血到停手線、跑得掉才撤(SPEC §7.2)；暫停任務，回到回來線後接著做；同一個任務撤退第二次或回不了血才取消
		RETREAT("retreat", false, 60), SELF_DEFENSE("defense", false),
		// 進食只用手：任務當下那一步用不到手(空著手走路)就照常進行
		EAT("eat", false, 30, Set.of(Channel.HANDS)), UNSTUCK("unstuck", false);

		final String type;
		/** true：取消目前任務；false：任務當下那一步與 {@link #channels} 有重疊才暫停，結束後接著做。 */
		final boolean cancelsTask;
		/** 最多執行幾秒就放棄。 */
		final int limitSecs;
		/** 這種反射要用身體的哪些通道。 */
		final Set<Channel> channels;

		Kind(String type, boolean cancelsTask) {
			this(type, cancelsTask, 30);
		}

		Kind(String type, boolean cancelsTask, int limitSecs) {
			this(type, cancelsTask, limitSecs, Channel.ALL);
		}

		Kind(String type, boolean cancelsTask, int limitSecs, Set<Channel> channels) {
			this.type = type;
			this.cancelsTask = cancelsTask;
			this.limitSecs = limitSecs;
			this.channels = channels;
		}

		/**
		 * 自衛與撤退的移動只用走的：導航不准放或挖方塊({@code Agent} 合成導航的要求時套用)。
		 * 邊躲邊墊方塊會翻出圍欄、留下亂放的方塊，停下來放方塊也更容易挨打；保命與脫困反射照常可放可挖。
		 */
		public boolean walksOnly() {
			return this == RETREAT || this == SELF_DEFENSE;
		}

		public String id() {
			return name().toLowerCase(Locale.ROOT);
		}

		public static Kind byId(String id) {
			for (Kind k : values()) if (k.id().equals(id)) return k;
			return null;
		}

		boolean urgent() {
			return type.equals("survival") || type.equals("retreat");
		}
	}

	private final Kit kit;
	private final TaskLink tasks;
	private final Collection<String> locked;
	private final Map<Kind, Reflex> reflexes = new EnumMap<>(Kind.class);
	private final DefenseReflex defense;
	/** 撤退、自衛、進食何時接手由它依態勢決定。 */
	private final ThreatResponse threat;
	private final UnstuckReflex unstuck;
	private final TotemRefill totems;
	private final List<Watch> watches;

	private final Map<Kind, Boolean> enabled = new EnumMap<>(Kind.class);
	private volatile Kind active;
	private String activeReason;
	private int activeTicks;
	private boolean suspendedTask;
	private String interruptedTask;
	private long affectedTaskId;

	/**
	 * @param userLooking 使用者正在動視角(接手的徵兆)
	 * @param locked      設定檔鎖住、AI 不能關的反射
	 */
	public Reflexes(Kit kit, TaskLink tasks, Session session, BooleanSupplier userLooking, Collection<String> locked) {
		this.kit = kit;
		this.tasks = tasks;
		this.locked = locked;
		LongSupplier clock = kit::tick;
		Predicate<BlockPos> canSnuff = kit.guard::canSnuff;
		this.defense = new DefenseReflex(kit, () -> tasks.policy());
		this.unstuck = new UnstuckReflex(kit.walks.open(), kit.body, kit.hands, kit.guard, tasks::pulse, userLooking, () -> kit.nav.state().searching(), clock);
		this.totems = new TotemRefill(kit.hands, kit.log, kit.events, session::isRunning, clock);
		this.watches = List.of(totems, new CombatPrep(kit.hands, kit.log, clock), new FireSnuffer(kit.nav, kit.walks::any, kit.log, canSnuff));
		reflexes.put(Kind.DROWNING, new DrowningReflex(kit.walks.open(), kit.body));
		reflexes.put(Kind.LAVA_AVOID, new LavaAvoidReflex(kit.walks.open(), kit.body, canSnuff, tasks::hasRunningTask, clock));
		reflexes.put(Kind.ON_FIRE, new OnFireReflex(kit.walks.open(), canSnuff));
		reflexes.put(Kind.FALL, new FallReflex(kit.hands, kit.guard, kit.tracker));
		reflexes.put(Kind.BLAST_AVOID, new BlastAvoidReflex(kit.walks.open()));
		reflexes.put(Kind.BREATH_AVOID, new BreathAvoidReflex(kit.walks.open(), kit.burnEdges,
			() -> tasks.runningPolicy().dodgesDragon().getAsBoolean(), clock,
			note -> kit.log.log(ActionLog.Source.reflex, "breath_avoid_target", note)));
		RetreatReflex retreat = new RetreatReflex(kit);
		BooleanSupplier taskEatsByItself = () -> tasks.policy().eatsByItself();
		EatReflex eat = new EatReflex(kit.hands, taskEatsByItself);
		this.threat = new ThreatResponse(retreat, defense, eat, k -> enabled.get(k), kit.busy, taskEatsByItself, clock);
		reflexes.put(Kind.RETREAT, retreat);
		reflexes.put(Kind.SELF_DEFENSE, defense);
		reflexes.put(Kind.EAT, eat);
		reflexes.put(Kind.UNSTUCK, unstuck);
		resetEnabled();
	}

	public synchronized void resetEnabled() {
		for (Kind k : Kind.values()) enabled.put(k, true);
		for (Reflex r : reflexes.values()) r.reset();
	}

	public boolean isLocked(Kind k) {
		return locked.contains(k.id());
	}

	/** 回傳 null 表示成功，否則是錯誤原因。要在 client thread 呼叫(會停下正在執行的反射，C3)。 */
	public synchronized String set(Kind k, boolean on) {
		if (!on && isLocked(k)) return "locked on by the user; cannot be turned off";
		enabled.put(k, on);
		if (!on && active == k) end(Minecraft.getInstance(), "turned_off");
		return null;
	}

	/** 任務被換掉或取消時，舊任務的脫困反射也結束(不再恢復任何任務)。 */
	@Override
	public synchronized void dropUnstuck(Minecraft mc, String how) {
		if (active != Kind.UNSTUCK) return;
		suspendedTask = false;
		interruptedTask = null;
		end(mc, how);
	}

	public synchronized Map<Kind, Boolean> states() {
		return new EnumMap<>(enabled);
	}

	public synchronized String summary() {
		List<String> off = new ArrayList<>();
		for (var e : enabled.entrySet()) if (!e.getValue()) off.add(e.getKey().id());
		String s = off.isEmpty() ? "all_on" : "off=" + String.join(",", off);
		LocalPlayer p = Minecraft.getInstance().player;
		if (p != null && invulnerable(p)) s += " note=creative_only_unstuck_triggers";
		return active == null ? s : s + " active=" + active.id();
	}

	public Kind active() {
		return active;
	}

	@Override
	public String holdingReflex() {
		Kind k = active;
		return k == null || k == Kind.UNSTUCK ? null : k.id();
	}

	/** 追蹤自衛交戰期間於目標或擊殺點附近新生成的戰利品。 */
	public synchronized void onItemSpawn(ItemEntity item) {
		if (active != Kind.SELF_DEFENSE) return;
		defense.onItemSpawn(item);
	}

	public synchronized void onItemPickedUp(ItemEntity item, int amount) {
		if (active != Kind.SELF_DEFENSE) return;
		defense.onItemPickedUp(item, amount);
	}

	/** 目前任務無進展期間已觸發的脫困次數(MCP 執行緒可讀)。 */
	public int unstuckAttempts() {
		return unstuck.attempts();
	}

	// ---- tick ----

	public synchronized void tick(Minecraft mc) {
		LocalPlayer p = mc.player;
		unstuck.track(p, active == Kind.UNSTUCK);
		for (Watch w : watches) w.tick(mc, active);
		threat.newTick();

		Kind trig = null;
		String why = null;
		for (Kind k : Kind.values()) {
			if (!enabled.get(k)) continue;
			why = trigger(mc, k);
			if (why != null) {
				trig = k;
				break;
			}
		}
		if (active != null) {
			activeTicks++;
			// 與反射並行的任務走到要用同一個通道的那一步(導航接下來要挖方塊)：這時才暫停
			if (!suspendedTask && Channel.overlap(active.channels, tasks.uses())) pauseTask();
			String how;
			if (active != Kind.UNSTUCK && invulnerable(p)) {
				end(mc, "not_needed_in_creative");
			} else if (trig != null && trig.ordinal() < active.ordinal()) {
				end(mc, "preempted_by_" + trig.id());
				begin(mc, trig, why);
			} else if ((how = reflexes.get(active).finished(mc, activeTicks)) != null) {
				end(mc, how);
			} else if (activeTicks > 20 * active.limitSecs) {
				end(mc, "gave_up_after_" + active.limitSecs + "s");
			} else if ((how = reflexes.get(active).act(mc, activeTicks)) != null) {
				end(mc, how);
			}
			return;
		}
		if (trig != null) begin(mc, trig, why);
	}

	/** Client thread：僅由本地玩家的原版圖騰發動封包呼叫。 */
	public synchronized void onTotemActivation(LocalPlayer player) {
		totems.activated(player);
	}

	/** 威脅：敵對生物，加上生氣了或剛打過自己的中立生物。 */
	static List<Entity> hostiles(Minecraft mc, double r) {
		List<Entity> out = new ArrayList<>();
		for (Sighting sighting : Sense.now(mc).threats(r)) out.add(sighting.entity());
		return out;
	}

	/** 創造(或旁觀)模式不會受傷也不會餓：只留脫困，其他反射都不觸發。 */
	static boolean invulnerable(LocalPlayer p) {
		return p.getAbilities().invulnerable;
	}

	static boolean waterWorks(Minecraft mc) {
		return !mc.level.environmentAttributes().getValue(EnvironmentAttributes.WATER_EVAPORATES, mc.player.blockPosition());
	}

	/** 觸發條件；回傳 null 表示沒有觸發，否則是原因。創造(或旁觀)模式只評估脫困。 */
	private String trigger(Minecraft mc, Kind k) {
		if (k != Kind.UNSTUCK && invulnerable(mc.player)) return null;
		if (ThreatResponse.decides(k)) return threat.trigger(mc, k);
		// 脫困不是保命：手上的動作做到一半(一口食物、舉盾、容器點擊)就等它做完
		if (k == Kind.UNSTUCK && kit.busy.held(kit.tick()) != null) return null;
		return reflexes.get(k).trigger(mc, active);
	}

	private void begin(Minecraft mc, Kind k, String why) {
		active = k;
		activeReason = why;
		activeTicks = 0;
		interruptedTask = null;
		suspendedTask = false;
		TaskLink.Brief t = tasks.brief();
		affectedTaskId = t == null ? 0 : t.id();
		if (t != null && k != Kind.UNSTUCK) {
			interruptedTask = t.summary();
			if (k.cancelsTask) tasks.interrupt(k.id());
			else if (Channel.overlap(k.channels, t.uses())) suspendedTask = tasks.suspend();
		} else if (k == Kind.UNSTUCK && t != null) {
			suspendedTask = tasks.suspend();
		}
		kit.claims.take(k.channels);
		kit.log.log(ActionLog.Source.reflex, k.id() + "_start", ActionLog.Ids.task(affectedTaskId), why);
		reflexes.get(k).begin(mc, affectedTaskId);
	}

	/**
	 * 與反射並行的任務要用反射拿著的通道：暫停它，反射結束後接著做。
	 * 反射每 tick 先看任務當下那一步的宣告；沒宣告到而在出口被擋下的({@code Preempted})由 {@code TaskRunner} 呼叫。
	 */
	@Override
	public synchronized void pauseTask() {
		if (active == null || suspendedTask) return;
		suspendedTask = tasks.suspend();
	}

	private void end(Minecraft mc, String how) {
		Kind k = active;
		if (k == null) return;
		active = null;
		Ending ending = reflexes.get(k).end(mc, how);
		kit.claims.giveBack();
		// 脫身或撤退後記住剛才那群怪的位置：之後回家的路線看不到牠們也會繞開
		if (ending.fled() && mc.player != null && mc.level != null) {
			kit.danger.remember(mc, 32, kit.tick());
			// 任務恢復時立刻起算第一段路，先發布剛記下的避怪範圍。
			kit.danger.refresh(mc, kit.tick());
		}
		// 任務與它並行、還在跑：只收這個反射用的通道；否則全部收掉(任務暫停時沒能中斷的那一段路也在這裡停)
		kit.handOver(mc, tasks.hasRunningTask() ? k.channels : Channel.ALL);
		boolean paused = suspendedTask;
		String text = "reflex=" + k.id() + " kind=" + k.type + " trigger=" + Kv.quote(String.valueOf(activeReason))
			+ " action=" + ending.action() + " result=" + how + ending.note();
		boolean cancelTask = k.cancelsTask;
		switch (ending.fate()) {
			case RESUME -> {
			}
			case CANCEL -> {
				if (interruptedTask != null) tasks.interrupt(ending.reason());
				suspendedTask = false;
				cancelTask = true;
			}
			case FAIL -> {
				suspendedTask = false;
				tasks.interrupt(ending.code(), ending.reason(), ending.hint());
			}
			case FAIL_RESUMED -> {
				if (suspendedTask) tasks.resume();
				suspendedTask = false;
				tasks.interrupt(ending.code(), ending.reason(), null);
			}
		}
		// 與反射並行、沒被暫停的任務不受影響，不提
		if (interruptedTask != null && (cancelTask || paused)) {
			text += (cancelTask ? " task_cancelled=" : " task_resumed=") + Kv.quote(interruptedTask);
		}
		if (suspendedTask) {
			if (ending.fled() && (how.equals("done") || how.equals("recovered"))) {
				tasks.events().escapeEnded();
			}
			tasks.resume();
		}
		suspendedTask = false;
		long taskId = affectedTaskId;
		affectedTaskId = 0;
		long eventId = kit.events.add("reflex", ReflexPolicy.reflexEndLevel(k.urgent(), tasks.hasRunningTask()), text, "reflex");
		kit.log.log(ActionLog.Source.reflex, k.id() + "_end", ActionLog.Ids.taskEvent(taskId, eventId), how);
	}

	/** 暫停時：反射全部停止，完全交給使用者。 */
	public synchronized void stopAll() {
		Minecraft mc = Minecraft.getInstance();
		if (active != null) {
			kit.log.log(ActionLog.Source.reflex, active.id() + "_stopped", ActionLog.Ids.task(affectedTaskId), "暫停");
			active = null;
			affectedTaskId = 0;
		}
		kit.claims.giveBack();
		suspendedTask = false;
		for (Reflex r : reflexes.values()) r.stop(mc);
		for (Watch w : watches) w.stop();
		kit.body.letGo(mc);
		kit.hands.letGo(mc);
	}
}
