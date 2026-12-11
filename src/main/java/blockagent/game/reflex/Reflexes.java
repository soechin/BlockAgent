package blockagent.game.reflex;

import net.minecraft.world.effect.MobEffects;
import blockagent.game.scan.SurvivalScan;
import blockagent.core.combat.Posture;
import blockagent.game.act.Occupancy;
import blockagent.core.reflex.ReflexPolicy;
import net.minecraft.core.BlockPos;
import java.util.function.Predicate;
import java.util.function.LongSupplier;
import blockagent.game.scan.Sighting;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.tasks.Task;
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

/**
 * 反射的仲裁：依優先序挑一種接手、管時限、暫停與恢復任務、送事件與寫行動記錄。
 * 每種反射是一個 {@link Reflex}(觸發、動作、結束條件)；不搶佔任務的例行檢查是 {@link Watch}。
 * 只看自己的狀態和環境，不看其他玩家；所有動作都經過守門員，暫停時完全不執行。
 */
public final class Reflexes {
	/**
	 * 依優先順序排列(S9.2)：保命 > 撤退 > 自衛 > 進食 > 脫困。岩漿排在著火前面：碰到岩漿一定也著火，
	 * 著火反射只會原地找水，留在岩漿裡會燒死(docs/REVIEW.md C4)。
	 */
	public enum Kind {
		DROWNING("survival", true), LAVA_AVOID("survival", true), ON_FIRE("survival", true), FALL("survival", false),
		// 爆炸(ARCHITECTURE §4.2)：點燃的 TNT 範圍內(威力 × 2 = 8 格)才觸發，跑到範圍外 2 格才結束，接著做任務
		BLAST_AVOID("survival", false),
		// 終界龍危險的觸發、選位與退出距離見 SPEC §7.1。
		BREATH_AVOID("survival", false),
		// 撤退：血到停手線、跑得掉才撤(ARCHITECTURE §5)；暫停任務，回到回來線後接著做；同一個任務撤退第二次或回不了血才取消(R3、CombatPolicy.retreatOutcome)
		RETREAT("retreat", false, 60), SELF_DEFENSE("defense", false), EAT("eat", false), UNSTUCK("unstuck", false);

		final String type;
		/** true：取消目前任務；false：暫停任務，結束後接著做。 */
		final boolean cancelsTask;
		/** 最多執行幾秒就放棄。 */
		final int limitSecs;

		Kind(String type, boolean cancelsTask) {
			this(type, cancelsTask, 30);
		}

		Kind(String type, boolean cancelsTask, int limitSecs) {
			this.type = type;
			this.cancelsTask = cancelsTask;
			this.limitSecs = limitSecs;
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

		/** 有不可打斷的動作做到一半時先等它做完；保命類不等。目前只有撤退會等(進食、舉盾擋爆)。 */
		boolean waitsForOccupancy() {
			return this == RETREAT;
		}
	}

	private final Agent agent;
	private final Map<Kind, Reflex> reflexes = new EnumMap<>(Kind.class);
	/** 進食距離：這麼近有怪就不吃(SPEC §8 反射表)。 */
	private static final double EAT_CLEAR_RANGE = 8;
	private final RetreatReflex retreat;
	private final DefenseReflex defense;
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

	public Reflexes(Agent agent) {
		this.agent = agent;
		LongSupplier clock = agent::tick;
		Predicate<BlockPos> canSnuff = agent.guard::canSnuff;
		this.defense = new DefenseReflex(agent);
		this.unstuck = new UnstuckReflex(agent.nav, agent.body, agent.hands, agent.guard, agent.tasks::pulse, agent.control::userLooking, clock);
		this.totems = new TotemRefill(agent.hands, agent.log, agent.events, agent.session::isRunning, clock);
		this.watches = List.of(totems, new CombatPrep(agent.hands, agent.log, clock), new FireSnuffer(agent.nav, agent.log, canSnuff));
		reflexes.put(Kind.DROWNING, new DrowningReflex(agent.nav, agent.body));
		reflexes.put(Kind.LAVA_AVOID, new LavaAvoidReflex(agent.nav, agent.body, canSnuff, agent.tasks::hasRunningTask, clock));
		reflexes.put(Kind.ON_FIRE, new OnFireReflex(agent.nav, canSnuff));
		reflexes.put(Kind.FALL, new FallReflex(agent.hands, agent.guard, agent.tracker));
		reflexes.put(Kind.BLAST_AVOID, new BlastAvoidReflex(agent.nav));
		reflexes.put(Kind.BREATH_AVOID, new BreathAvoidReflex(agent.nav, agent.burnEdges,
			() -> agent.tasks.runningPolicy().dodgesDragon().getAsBoolean(), clock));
		this.retreat = new RetreatReflex(agent);
		reflexes.put(Kind.RETREAT, retreat);
		reflexes.put(Kind.SELF_DEFENSE, defense);
		reflexes.put(Kind.EAT, new EatReflex(agent.hands, this::stance, () -> agent.tasks.policy().eatsByItself()));
		reflexes.put(Kind.UNSTUCK, unstuck);
		resetEnabled();
	}

	public synchronized void resetEnabled() {
		for (Kind k : Kind.values()) enabled.put(k, true);
		for (Reflex r : reflexes.values()) r.reset();
	}

	public boolean isLocked(Kind k) {
		return agent.config.lockedReflexes.contains(k.id());
	}

	/** 回傳 null 表示成功，否則是錯誤原因(S9.4)。要在 client thread 呼叫(會停下正在執行的反射，C3)。 */
	public synchronized String set(Kind k, boolean on) {
		if (!on && isLocked(k)) return "locked on by the user; cannot be turned off";
		enabled.put(k, on);
		if (!on && active == k) end(Minecraft.getInstance(), "turned_off");
		return null;
	}

	/** 任務被換掉或取消時，舊任務的脫困反射也結束(不再恢復任何任務)。 */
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

	/** 追蹤自衛交戰期間於目標或擊殺點附近新生成的戰利品(R40)。 */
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
		if (k.waitsForOccupancy() && occupied(mc)) return null;
		return reflexes.get(k).trigger(mc, active);
	}

	/** 受威脅時的態勢(打、退、恢復)：撤退與進食的觸發都問這裡。 */
	Posture.Stance stance(Minecraft mc) {
		LocalPlayer p = mc.player;
		double stop = SurvivalScan.stopHp(mc);
		return Posture.of(new Posture.Facts() {
			@Override
			public double hp() {
				return SurvivalScan.hp(p);
			}

			@Override
			public double stopHp() {
				return stop;
			}

			@Override
			public boolean threatened() {
				return retreat.threatened(mc);
			}

			@Override
			public boolean cannotOutrun() {
				return SurvivalScan.cannotOutrun(mc);
			}

			@Override
			public boolean retreatUnavailable() {
				return !enabled.get(Kind.RETREAT) || retreat.gaveUp();
			}

			@Override
			public boolean hostileClose() {
				return !hostiles(mc, EAT_CLEAR_RANGE).isEmpty();
			}

			@Override
			public int food() {
				return p.getFoodData().getFoodLevel();
			}

			@Override
			public boolean poisoned() {
				return p.hasEffect(MobEffects.POISON);
			}

			@Override
			public boolean hasFood() {
				return SurvivalScan.pickFood(p, stop) != null;
			}

			@Override
			public boolean taskEatsByItself() {
				return agent.tasks.policy().eatsByItself();
			}

			@Override
			public boolean usingItem() {
				return p.isUsingItem();
			}
		});
	}

	/** 有做到一半不可打斷的動作(一口食物、舉盾擋爆)：一口食物在 3 格內有怪時讓出。 */
	private boolean occupied(Minecraft mc) {
		Occupancy.Grip grip = agent.busy.held(agent.tick());
		if (grip == null) return false;
		return grip == Occupancy.Grip.FIRM || hostiles(mc, 3).isEmpty();
	}

	private void begin(Minecraft mc, Kind k, String why) {
		active = k;
		activeReason = why;
		activeTicks = 0;
		interruptedTask = null;
		suspendedTask = false;
		Task t = agent.tasks.current();
		affectedTaskId = t == null ? 0 : t.id();
		if (t != null && k != Kind.UNSTUCK) {
			interruptedTask = t.name() + " " + t.progress();
			if (k.cancelsTask) agent.tasks.interrupt(k.id());
			else suspendedTask = agent.tasks.suspend();
		} else if (k == Kind.UNSTUCK && t != null) {
			suspendedTask = agent.tasks.suspend();
		}
		agent.log.log(ActionLog.Source.reflex, k.id() + "_start", ActionLog.Ids.task(affectedTaskId), why);
		reflexes.get(k).begin(mc, affectedTaskId);
	}

	private void end(Minecraft mc, String how) {
		Kind k = active;
		if (k == null) return;
		active = null;
		Ending ending = reflexes.get(k).end(mc, how);
		// 脫身或撤退後記住剛才那群怪的位置：之後回家的路線看不到牠們也會繞開
		if (ending.fled() && mc.player != null && mc.level != null) {
			agent.danger.remember(mc, 32, agent.tick());
			// 任務恢復時立刻起算第一段路，先發布剛記下的避怪範圍。
			agent.danger.refresh(mc, agent.tick());
		}
		if (ending.stopNav()) {
			try {
				agent.nav.stop();
			} catch (RuntimeException ignored) {
				// 斷線或離開世界時 Baritone 可能不可用
			}
		}
		agent.body.handOver(mc);
		agent.hands.handOver(mc);
		String text = "reflex=" + k.id() + " kind=" + k.type + " trigger=" + Kv.quote(String.valueOf(activeReason))
			+ " action=" + ending.action() + " result=" + how + ending.note();
		boolean cancelTask = k.cancelsTask;
		switch (ending.fate()) {
			case RESUME -> {
			}
			case CANCEL -> {
				if (interruptedTask != null) agent.tasks.interrupt(ending.reason());
				suspendedTask = false;
				cancelTask = true;
			}
			case FAIL -> {
				suspendedTask = false;
				agent.tasks.interrupt(ending.code(), ending.reason(), ending.hint());
			}
			case FAIL_RESUMED -> {
				if (suspendedTask) agent.tasks.resume();
				suspendedTask = false;
				agent.tasks.interrupt(ending.code(), ending.reason(), null);
			}
		}
		if (interruptedTask != null) {
			text += (cancelTask ? " task_cancelled=" : " task_resumed=") + Kv.quote(interruptedTask);
		}
		if (suspendedTask) {
			if (ending.fled() && (how.equals("done") || how.equals("recovered"))) {
				agent.tasks.events().escapeEnded();
			}
			agent.tasks.resume();
		}
		suspendedTask = false;
		long taskId = affectedTaskId;
		affectedTaskId = 0;
		long eventId = agent.events.add("reflex", ReflexPolicy.reflexEndLevel(k.urgent(), agent.tasks.hasRunningTask()), text, "reflex");
		agent.log.log(ActionLog.Source.reflex, k.id() + "_end", ActionLog.Ids.taskEvent(taskId, eventId), how);
	}

	/** 暫停時：反射全部停止，完全交給使用者。 */
	public synchronized void stopAll() {
		Minecraft mc = Minecraft.getInstance();
		if (active != null) {
			agent.log.log(ActionLog.Source.reflex, active.id() + "_stopped", ActionLog.Ids.task(affectedTaskId), "暫停");
			active = null;
			affectedTaskId = 0;
		}
		suspendedTask = false;
		for (Reflex r : reflexes.values()) r.stop(mc);
		for (Watch w : watches) w.stop();
		agent.body.letGo(mc);
		agent.hands.letGo(mc);
	}
}
