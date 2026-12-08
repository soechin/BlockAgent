package blockagent.game.reflex;

import blockagent.core.combat.CombatPolicy;
import blockagent.core.Event;
import blockagent.core.StuckPolicy;
import blockagent.core.combat.TotemWatch;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Inv;
import blockagent.game.scan.SurvivalScan;
import blockagent.game.UseKey;
import blockagent.game.combat.Threats;
import blockagent.game.tasks.combat.DragonTask;
import blockagent.game.tasks.move.GotoTask;
import blockagent.game.tasks.combat.HuntTask;
import blockagent.game.tasks.Moves;
import blockagent.game.tasks.ShoreExit;
import blockagent.game.tasks.Task;
import blockagent.mcp.ErrorCode;
import blockagent.mcp.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 反射優先序仲裁器(docs/SPEC.md S9)：只看自己的狀態和環境，不看其他玩家(玩家只出現在「不要攻擊」的判斷)。
 * 所有動作都經過守門員(MultiPlayerGameMode 的 Mixin)；暫停時完全不執行(S9.3a)。
 * 各類反射細節分交 {@link HazardEscape}、{@link RetreatHandler}、{@link DefenseHandler} 與 {@link UnstuckHandler} 各自管理。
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
		 * 自衛與撤退的移動只用走的：Baritone 不准放或挖方塊({@code Bari.applySettings} 套用)。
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

	private final Agent agent;
	private final HazardEscape hazards;
	private final RetreatHandler retreat;
	private final DefenseHandler defense;
	private final UnstuckHandler unstuck;

	private final Map<Kind, Boolean> enabled = new EnumMap<>(Kind.class);
	private volatile Kind active;
	private String activeReason;
	private int activeTicks;
	private boolean suspendedTask;
	private String interruptedTask;
	private long affectedTaskId;

	/** fall：放水前身上的水桶數；落地的 tick(還沒落地是 -1)。 */
	private boolean bucketPlaced;
	private int bucketsBefore;
	private int landedAt;
	/** eat：實際在吃的食物和開始時的數量(C5)。 */
	private Item eatingFood;
	private int eatStartCount;
	/** 已經為哪些怪物自動備戰過(穿甲、換盾)，同一隻只做一次。 */
	private final Set<Integer> preparedFor = new HashSet<>();
	private final TotemWatch totemWatch = new TotemWatch();

	public Reflexes(Agent agent) {
		this.agent = agent;
		this.hazards = new HazardEscape(agent);
		this.retreat = new RetreatHandler(agent);
		this.defense = new DefenseHandler(agent);
		this.unstuck = new UnstuckHandler(agent);
		resetEnabled();
	}

	public synchronized void resetEnabled() {
		for (Kind k : Kind.values()) enabled.put(k, true);
		hazards.resetEnabled();
		retreat.resetEnabled();
		defense.resetEnabled();
		unstuck.resetEnabled();
		preparedFor.clear();
		totemWatch.reset();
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
		Task cur = agent.tasks.current();
		unstuck.syncHistory(p, cur, active == Kind.UNSTUCK);
		agent.blazeWatch.tick(mc, agent.tick());
		agent.meleeWatch.tick(mc, agent.tick());
		agent.burnEdges.refreshBreath(mc);
		refillTotem(mc);
		if (agent.tick() % 20 == 0 && !invulnerable(p)) prepareForThreats(mc);
		// 尋路繞怪的範圍：在主執行緒更新快照，Baritone 背景執行緒只讀快照(S9.1b)
		if (agent.tick() % 10 == 0) {
			agent.danger.refresh(mc, agent.observation.attacker(mc), agent.tick());
			agent.burnEdges.refresh(mc);
		}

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
			} else if ((how = finished(mc)) != null) {
				end(mc, how);
			} else if (activeTicks > 20 * active.limitSecs) {
				end(mc, "gave_up_after_" + active.limitSecs + "s");
			} else {
				act(mc);
			}
			return;
		}
		if (trig != null) begin(mc, trig, why);
	}

	/** Client thread：僅由本地玩家的原版圖騰發動封包呼叫。 */
	public synchronized void onTotemActivation(LocalPlayer player) {
		if (!agent.session.isRunning() || player.getMainHandItem().is(Items.TOTEM_OF_UNDYING)) return;
		totemWatch.activated(agent.tick());
	}

	/**
	 * 副手的不死圖騰用掉了：背包還有就馬上換一顆到副手(不管有沒有任務或反射在跑，下一次致命傷隨時會來)，
	 * 並立刻通知 AI 剛剛差點死掉、還剩幾顆。
	 */
	private void refillTotem(Minecraft mc) {
		LocalPlayer p = mc.player;
		ItemStack off = p.getOffhandItem();
		var step = totemWatch.tick(agent.tick(), off.is(Items.TOTEM_OF_UNDYING), off.isEmpty(),
			Inv.find(p, s -> s.is(Items.TOTEM_OF_UNDYING)) >= 0);
		boolean refilled = step.refill() && Inv.swapIntoOffhand(mc, s -> s.is(Items.TOTEM_OF_UNDYING));
		if (refilled) agent.log.log(ActionLog.Source.reflex, "totem_refill", "offhand");
		if (!step.justUsed()) return;
		int left = Inv.countWithOffhand(p, Items.TOTEM_OF_UNDYING);
		String offhand = refilled ? "refilled" : step.refill() ? "refilling" : "empty";
		agent.events.add("totem_used", Event.Level.URGENT, "a totem of undying saved you from death | totems_left=" + left
			+ " offhand=" + offhand + " hp=" + Math.round(p.getHealth()) + " | hint=get away from the danger and heal before going on");
	}

	/**
	 * 怪物來了自動備戰(S9.1b)：16 格內出現新的威脅時，穿上背包裡的護甲、把盾牌換到副手。同一隻只做一次。
	 */
	private void prepareForThreats(Minecraft mc) {
		List<Entity> near = hostiles(mc, agent, 16);
		preparedFor.retainAll(near.stream().map(Entity::getId).toList());
		boolean fresh = false;
		for (Entity e : near) fresh |= preparedFor.add(e.getId());
		if (!fresh) return;
		String done = Inv.prepareForCombat(mc);
		if (!done.isEmpty()) agent.log.log(ActionLog.Source.reflex, "combat_prep", done);
	}

	/** 威脅：敵對生物，加上生氣了或剛打過自己的中立生物(S9.1b)。 */
	static List<Entity> hostiles(Minecraft mc, Agent agent, double r) {
		LocalPlayer p = mc.player;
		Entity attacker = agent.observation.attacker(mc);
		return mc.level.getEntities(p, p.getBoundingBox().inflate(r), e -> Threats.isThreat(e, p, attacker));
	}

	/** 創造(或旁觀)模式不會受傷也不會餓：只留脫困，其他反射都不觸發(S9.1a)。 */
	static boolean invulnerable(LocalPlayer p) {
		return p.getAbilities().invulnerable;
	}

	static boolean waterWorks(Minecraft mc) {
		return !mc.level.environmentAttributes().getValue(EnvironmentAttributes.WATER_EVAPORATES, mc.player.blockPosition());
	}

	/** 觸發條件；回傳 null 表示沒有觸發，否則是原因。 */
	private String trigger(Minecraft mc, Kind k) {
		LocalPlayer p = mc.player;
		if (k != Kind.UNSTUCK && invulnerable(p)) return null;
		return switch (k) {
			case DROWNING -> p.isEyeInFluid(FluidTags.WATER) && p.getAirSupply() < p.getMaxAirSupply() * 0.4
				? "air=" + (100 * p.getAirSupply() / p.getMaxAirSupply()) + "%" : null;
			case ON_FIRE -> hazards.fireReason(mc);
			case LAVA_AVOID -> hazards.triggerLavaAvoid(mc);
			case BLAST_AVOID -> hazards.triggerBlastAvoid(mc);
			case BREATH_AVOID -> hazards.triggerBreathAvoid(mc);
			case FALL -> waterWorks(mc) && !p.onGround() && p.fallDistance > 4 && p.getDeltaMovement().y < -0.5
				&& Inv.count(p, Items.WATER_BUCKET) > 0 ? "falling=" + Math.round(p.fallDistance) : null;
			case RETREAT -> retreat.trigger(mc, active);
			case SELF_DEFENSE -> defense.trigger(mc);
			case EAT -> triggerEat(mc);
			case UNSTUCK -> unstuck.trigger(mc);
		};
	}

	private String triggerEat(Minecraft mc) {
		LocalPlayer p = mc.player;
		// 餓了(≤ 14)、血到停手線、或中毒(蜂蜜瓶)時吃；吃什麼照 Survival.pickFood(ARCHITECTURE §5.3)
		int food = p.getFoodData().getFoodLevel();
		if (p.isUsingItem() || !hostiles(mc, agent, 8).isEmpty()) return null;
		double stop = SurvivalScan.stopHp(mc, agent);
		// hunt(打怪、打龍)自己會停手吃(Combat、DragonFight 用同一條停手線)，血少時不插進來搶著吃
		boolean low = SurvivalScan.hp(p) <= stop && !(agent.tasks.current() instanceof HuntTask
			|| agent.tasks.current() instanceof DragonTask);
		if (food > 14 && !low && !p.hasEffect(MobEffects.POISON)) return null;
		if (SurvivalScan.pickFood(p, stop) != null) return (low ? "hp=" + Math.round(SurvivalScan.hp(p)) + " " : "") + "food=" + food;
		return null;
	}

	private void begin(Minecraft mc, Kind k, String why) {
		active = k;
		// 自衛、撤退只用走的(Kind#walksOnly)：沒有任務可暫停時也要在開始移動前套用
		Bari.applySettings();
		activeReason = why;
		activeTicks = 0;
		defense.resetForBegin();
		bucketPlaced = false;
		landedAt = -1;
		unstuck.resetForBegin(mc, k == Kind.UNSTUCK);
		bucketsBefore = Inv.count(mc.player, Items.WATER_BUCKET);
		hazards.resetForBegin(mc);
		retreat.resetForBegin();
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
		switch (k) {
			case DROWNING -> hazards.beginDrowning(mc);
			case ON_FIRE -> hazards.beginOnFire(mc);
			case LAVA_AVOID -> hazards.planLavaAvoid(mc);
			case BLAST_AVOID -> hazards.fleeBlast(mc);
			case BREATH_AVOID -> hazards.leaveBreath(mc);
			case RETREAT -> retreat.onBegin(mc, t);
			case EAT -> {
				eatingFood = SurvivalScan.pickFood(mc, agent);
				eatStartCount = eatingFood == null ? 0 : Inv.count(mc.player, eatingFood);
				if (eatingFood != null && Inv.selectInHand(mc, s -> s.getItem() == eatingFood)) {
					UseKey.startEating(mc);
				}
			}
			case SELF_DEFENSE -> defense.onBegin();
			case UNSTUCK -> unstuck.onBegin(t);
			case FALL -> {
			}
		}
	}

	/** 結束了沒；結束時回傳原因(一般是 done，撤退是 recovered 或 cannot_heal)，還沒結束回傳 null。 */
	private String finished(Minecraft mc) {
		if (active == Kind.RETREAT) return retreat.finished(mc, activeTicks);
		return done(mc) ? "done" : null;
	}

	private boolean done(Minecraft mc) {
		LocalPlayer p = mc.player;
		return switch (active) {
			// 頭一露出水面就結束的話，浮浮沉沉會一直重新觸發：等氧氣回滿(M14)
			case DROWNING -> p.getAirSupply() >= p.getMaxAirSupply();
			case ON_FIRE -> hazards.fireReason(mc) == null;
			case LAVA_AVOID -> !p.isInLava() && HazardEscape.burnClear(mc);
			case BLAST_AVOID -> hazards.doneBlastAvoid(mc);
			case BREATH_AVOID -> hazards.doneBreathAvoid(mc);
			// 放了水就要舀回來(身上本來有幾桶水就回到幾桶)；落地 2 秒還舀不回來就算了(M14)
			case FALL -> p.onGround() && (!bucketPlaced || Inv.count(p, Items.WATER_BUCKET) >= bucketsBefore
				|| (landedAt >= 0 && activeTicks - landedAt > 40));
			case RETREAT -> false;
			case SELF_DEFENSE -> defense.done(mc);
			case EAT -> {
				// 只看實際在吃的那種食物(C5：看「最好的食物」會換成別種，數量一比就誤判吃完了)
				boolean ate = eatingFood == null || Inv.count(p, eatingFood) < eatStartCount;
				yield ate || (!p.isUsingItem() && activeTicks > 5) || activeTicks > 60;
			}
			case UNSTUCK -> unstuck.done(mc, activeTicks);
		};
	}

	private void act(Minecraft mc) {
		switch (active) {
			case DROWNING -> hazards.actDrowning(mc, activeTicks);
			case LAVA_AVOID -> {
				String ended = hazards.actLavaAvoid(mc);
				if (ended != null) end(mc, ended);
			}
			case BLAST_AVOID -> hazards.actBlastAvoid(mc, activeTicks);
			case BREATH_AVOID -> hazards.actBreathAvoid(mc, activeTicks);
			case RETREAT -> {
				String ended = retreat.act(mc, activeTicks);
				if (ended != null) end(mc, ended);
			}
			case EAT -> UseKey.holdOff(mc);
			case FALL -> actFall(mc);
			case SELF_DEFENSE -> defense.act(mc, activeTicks);
			case UNSTUCK -> {
				String ended = unstuck.act(mc, activeTicks);
				if (ended != null) end(mc, ended);
			}
			case ON_FIRE -> {
			}
		}
	}

	private void actFall(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.onGround() && landedAt < 0) landedAt = activeTicks;
		if (!bucketPlaced) {
			if (p.onGround() || !waterWorks(mc)) return;
			BlockPos ground = null;
			for (int i = 1; i <= 4; i++) {
				BlockPos b = p.blockPosition().below(i);
				if (!mc.level.getBlockState(b).isAir()) {
					ground = b;
					break;
				}
			}
			if (ground != null && Inv.selectInHand(mc, s -> s.is(Items.WATER_BUCKET))) {
				Moves.lookAtWithPitch(p, Vec3.atCenterOf(ground).add(0, 0.5, 0), 90f);
				if (p.blockPosition().getY() - ground.getY() <= 3) {
					bucketPlaced = mc.gameMode.useItem(p, InteractionHand.MAIN_HAND).consumesAction();
				}
			}
		} else if (p.onGround() && Inv.selectInHand(mc, s -> s.is(Items.BUCKET))) {
			Moves.lookAngles(p, p.getYRot(), 90f);
			mc.gameMode.useItem(p, InteractionHand.MAIN_HAND); // 把水舀回來
		}
	}

	private void end(Minecraft mc, String how) {
		Kind k = active;
		if (k == null) return;
		active = null;
		Bari.applySettings();
		if (k == Kind.EAT) UseKey.release(mc);
		if (k == Kind.RETREAT) retreat.releaseControls(mc);
		if (k == Kind.UNSTUCK && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
		unstuck.releaseControls(mc);
		// 脫身或撤退後記住剛才那群怪的位置：之後回家的路線看不到牠們也會繞開(S9.1b)
		boolean fled = (k == Kind.SELF_DEFENSE && defense.isOutmatched()) || k == Kind.RETREAT;
		if (fled && mc.player != null && mc.level != null) {
			Entity attacker = agent.observation.attacker(mc);
			agent.danger.remember(mc, attacker, 32, agent.tick());
			// 任務恢復時立刻起算第一段路，先發布剛記下的避怪範圍。
			agent.danger.refresh(mc, attacker, agent.tick());
		}
		eatingFood = null;
		String action = describeAction(k);
		if (k == Kind.SELF_DEFENSE) {
			action = defense.finishAndReset(mc, how, action);
		} else {
			defense.clearPending();
		}
		if (k != Kind.SELF_DEFENSE && k != Kind.EAT) {
			try {
				Bari.stopAll();
			} catch (RuntimeException ignored) {
				// 斷線或離開世界時 Baritone 可能不可用
			}
		}
		Moves.releaseMovement(mc);
		String text = "reflex=" + k.id() + " kind=" + k.type + " trigger=" + Kv.quote(String.valueOf(activeReason))
			+ " action=" + action + " result=" + how;
		boolean cancelTask = k.cancelsTask;
		if (k == Kind.LAVA_AVOID && (how.equals("no_path") || how.startsWith("gave_up"))) {
			hazards.recordLavaQuiet();
			text += " | hint=no path far from lava; move away with goto/dig_tunnel or place a block over the lava";
		}
		if (k == Kind.FALL && how.startsWith("gave_up") && suspendedTask) {
			agent.tasks.interrupt("fall (could not confirm a safe landing)");
			suspendedTask = false;
			cancelTask = true;
		}
		if (k == Kind.RETREAT) {
			var res = retreat.finishAndReset(how);
			text += res.suffix();
			if (res.outcome() != CombatPolicy.RetreatOutcome.RESUME) {
				suspendedTask = false;
				String why = res.outcome() == CombatPolicy.RetreatOutcome.CANCEL_REPEAT
					? "retreated twice during this task; the area is too dangerous"
					: "could not heal (no food and hunger too low to regenerate)";
				if (interruptedTask != null) agent.tasks.interrupt("retreat (" + why + ")");
				cancelTask = true;
			}
		}
		if (interruptedTask != null) {
			text += (cancelTask ? " task_cancelled=" : " task_resumed=") + Kv.quote(interruptedTask);
		}
		if (k == Kind.UNSTUCK) {
			if (UnstuckHandler.NO_SHORE_ROUTE.equals(how)) {
				unstuck.resetAttempts();
				suspendedTask = false;
				agent.tasks.interrupt(ErrorCode.PATH_BLOCKED, ShoreExit.NO_ROUTE_REASON, ShoreExit.NO_ROUTE_HINT);
				text += " task_failed=true | hint=" + ShoreExit.NO_ROUTE_HINT;
			} else if (StuckPolicy.shouldCancelAfterUnstuck(how, unstuck.attempts())) {
				unstuck.resetAttempts();
				if (suspendedTask) {
					agent.tasks.resume();
					suspendedTask = false;
				}
				agent.tasks.interrupt(ErrorCode.PATH_BLOCKED, "unstuck (failed " + StuckPolicy.MAX_ATTEMPTS + " times)");
				text += " unstuck_failed=" + StuckPolicy.MAX_ATTEMPTS + " task_failed=true";
			}
			unstuck.clearHistory();
		}
		if (suspendedTask) {
			if (fled && (how.equals("done") || how.equals("recovered")) && agent.tasks.current() instanceof GotoTask go) {
				go.watchThreatsAfterEscape();
			}
			agent.tasks.resume();
		}
		suspendedTask = false;
		long taskId = affectedTaskId;
		affectedTaskId = 0;
		long eventId = agent.events.add("reflex", CombatPolicy.reflexEndLevel(k.urgent(), agent.tasks.hasRunningTask()), text, "reflex");
		agent.log.log(ActionLog.Source.reflex, k.id() + "_end", ActionLog.Ids.taskEvent(taskId, eventId), how);
	}

	private static String describeAction(Kind k) {
		return switch (k) {
			case DROWNING -> "swim_to_air";
			case ON_FIRE -> "seek_water_or_leave_fire";
			case BLAST_AVOID -> "run_from_lit_tnt";
			case BREATH_AVOID -> "evade_dragon_hazard";
			case LAVA_AVOID -> "move_away_from_lava";
			case FALL -> "water_bucket_landing";
			case RETREAT -> "retreat_from_hostiles";
			case SELF_DEFENSE -> "fight_by_mob_type";
			case EAT -> "eat";
			case UNSTUCK -> "jump_dig_or_back_off";
		};
	}

	/** 暫停時：反射全部停止，完全交給使用者(S9.3a)。 */
	public synchronized void stopAll() {
		Minecraft mc = Minecraft.getInstance();
		if (active != null) {
			if (active == Kind.UNSTUCK && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
			agent.log.log(ActionLog.Source.reflex, active.id() + "_stopped", ActionLog.Ids.task(affectedTaskId), "暫停");
			active = null;
			Bari.applySettings();
			affectedTaskId = 0;
		}
		unstuck.stopAll(mc);
		suspendedTask = false;
		defense.stopAll(mc);
		eatingFood = null;
		retreat.stopAll();
		hazards.stopAll();
		preparedFor.clear();
		if (mc.options != null) {
			mc.options.keyJump.setDown(false);
			mc.options.keyUse.setDown(false);
		}
	}
}
