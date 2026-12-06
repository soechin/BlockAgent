package blockagent.game.reflex;

import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import blockagent.core.CombatPolicy;
import blockagent.core.CombatPolicy.ThreatKind;
import blockagent.core.DragonPolicy;
import blockagent.core.Event;
import blockagent.core.Hazards;
import blockagent.core.StuckPolicy;
import blockagent.core.Survival;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.HazardScan;
import blockagent.game.SurvivalScan;
import blockagent.game.Inv;
import blockagent.game.UseKey;
import blockagent.game.WaterFloat;
import blockagent.game.combat.Combat;
import blockagent.game.combat.CoverRoute;
import blockagent.game.combat.DragonFight;
import blockagent.game.combat.Dodge;
import blockagent.game.combat.ShieldGuard;
import blockagent.game.combat.Threats;
import blockagent.game.tasks.BreakTask;
import blockagent.game.tasks.GotoTask;
import blockagent.game.tasks.DragonTask;
import blockagent.game.tasks.Moves;
import blockagent.game.tasks.ShoreExit;
import blockagent.game.tasks.Task;
import blockagent.mcp.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 反射(docs/SPEC.md S9)：只看自己的狀態和環境，不看其他玩家(玩家只出現在「不要攻擊」的判斷)。
 * 所有動作都經過守門員(MultiPlayerGameMode 的 Mixin)；暫停時完全不執行(S9.3a)。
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
	private final Map<Kind, Boolean> enabled = new EnumMap<>(Kind.class);
	private volatile Kind active;
	private String activeReason;
	private int activeTicks;
	private boolean suspendedTask;
	private String interruptedTask;
	private long affectedTaskId;
	/** 自衛反射正在處理的怪物和戰術(S9.1b)。 */
	private Combat combat;
	private Combat.Threat pendingThreat;
	/** 目前目標被挑中時的優先度(越小越危險)，換目標時比較用。 */
	private int engagedPriority;
	/** 自衛擊殺後短時間順手撿取戰利品的狀態(R40)。 */
	private record DefenseKill(Vec3 pos, long tick) {
	}

	private static final double DEFENSE_DROP_RADIUS_SQ = 3.0 * 3.0;
	private static final int DEFENSE_LOOT_REPATH_TICKS = 5;
	private final List<DefenseKill> defenseKills = new ArrayList<>();
	private final Map<Integer, Vec3> defenseDrops = new HashMap<>();
	private final LinkedHashMap<String, Integer> defensePicked = new LinkedHashMap<>();
	private boolean defenseDropsSeen;
	private boolean collectingLoot;
	private long lootStartTick;
	private long lootLastPathTick;
	private BlockPos lootDest;
	private String defenseTactics;
	private boolean bucketPlaced;
	/** fall：放水前身上的水桶數；落地的 tick(還沒落地是 -1)。 */
	private int bucketsBefore;
	private int landedAt;
	/** MCP 執行緒會在 WAIT task_running 讀取目前任務累計的脫困次數(volatile)。 */
	private volatile int unstuckAttempts;
	private int unstuckProgressCount;
	/** unstuck：開始挖時鎖定的起點與目標格，避免中途被擠偏方向，且挖通後遠離起點 >= 3 格(大於 movedSinceUnstuck 的 2 格門檻)。 */
	private BlockPos unstuckStart;
	private BlockPos unstuckFront;
	private int unstuckRunAwayAt = -1;
	private Vec3 unstuckOriginPos;
	private boolean unstuckFromWater;
	/** 短程淺水上岸最多 8 步，給水流中的走位與跳上岸 5 秒。 */
	private static final int UNSTUCK_SHORE_TIMEOUT_TICKS = 100;
	private static final String UNSTUCK_NO_SHORE_ROUTE = "no_shore_route";
	private final ShoreExit unstuckShore = new ShoreExit();
	/** eat：實際在吃的食物和開始時的數量(C5)。 */
	private net.minecraft.world.item.Item eatingFood;
	private int eatStartCount;
	/** retreat：上次重新規劃逃跑路線的 tick。 */
	private int retreatPlannedAt;
	/** retreat 分兩段：RUN 跑開；RECOVER 沒有怪看得到自己時停下吃東西回血(R3)。 */
	private enum RetreatPhase {RUN, RECOVER}

	private RetreatPhase retreatPhase;
	private int retreatClearTicks;
	private final CoverRoute retreatCover = new CoverRoute();
	private int recoverSince;
	/** 這個任務撤退了幾次(第二次回血後就取消任務)。 */
	private Task retreatTask;
	private int retreatCount;
	/** 回不了血之後，這段時間內不再觸發撤退，除非期間又被打。 */
	private long retreatQuietFrom = Long.MIN_VALUE;
	private long retreatQuietUntil = Long.MIN_VALUE;
	private static final int RETREAT_QUIET_TICKS = 20 * 20;
	/** lava_avoid：尋路狀態、停滯偵測與無路放棄後的短暫靜默(真的掉進岩漿不靜默)。 */
	private static final int LAVA_SCAN_RADIUS = 4;
	private static final int LAVA_MAX_COLUMNS = 24;
	/** 找岩漿落腳點的範圍(水平)。 */
	private static final int LAVA_FOOTHOLD_SCAN = 8;
	/** breath_avoid：正在走去的落腳點(雲變大時重挑)。 */
	private BlockPos breathTarget;
	private DragonZones dragonZones;
	private long dragonZonesTick = Long.MIN_VALUE;
	private boolean dragonZonesHunting;
	private int lavaIdleTicks;
	private int lavaStallTicks;
	private int lavaReplans;
	private Vec3 lavaProgressPos;
	private long lavaQuietUntil = Long.MIN_VALUE;
	/** RECOVER 這麼久還回不了血(飢餓度不夠自然回血又沒東西吃)就放棄。 */
	private static final int CANNOT_HEAL_TICKS = 10 * 20;
	/** 撤退 RUN 階段 Baritone 閒置這麼久(0.3 秒，同 LAVA_IDLE_TICKS)即立即重規劃，避免停在短程掩體後發呆。 */
	private static final int RETREAT_IDLE_REPLAN_TICKS = CombatPolicy.LAVA_IDLE_TICKS;
	/** 普通難度撤退進出 RECOVER 的遠程可見距離遲滯：15 格為原版骷髏射程，18 格落在 GoalRunAway(20) 內並留 3 格緩衝。 */
	private static final double RECOVER_ENTER_RANGED_RANGE = 18;
	private static final double RECOVER_LEAVE_RANGED_RANGE = 15;
	private static final double HARD_RECOVER_START_RANGE = 20;
	private static final double HARD_RECOVER_VISIBLE_RANGE = 18;
	private static final double HARD_RECOVER_CLOSE_RANGE = 10;
	private final ShieldGuard retreatGuard = new ShieldGuard();
	private final Dodge retreatDodge = new Dodge();
	private long lastRetreatDodgeLog = Long.MIN_VALUE;
	/** 已經為哪些怪物自動備戰過(穿甲、換盾)，同一隻只做一次。 */
	private final java.util.Set<Integer> preparedFor = new HashSet<>();
	private final blockagent.core.TotemWatch totemWatch = new blockagent.core.TotemWatch();
	/** 自衛反射收手後，同一隻怪物這段時間內不再觸發(除非冷卻開始後牠又打了自己)，免得隔牆反覆打斷任務(H8、P3-M2)。 */
	private static final int DEFENSE_COOLDOWN_TICKS = 200;
	private final CombatPolicy.DefenseCooldown defenseCooldown = new CombatPolicy.DefenseCooldown();
	private final StuckPolicy.PositionHistory history = new StuckPolicy.PositionHistory();
	/** 位置軌跡只算目前這個任務開始之後的(脫困判斷用)。 */
	private Task historyTask;

	public Reflexes(Agent agent) {
		this.agent = agent;
		resetEnabled();
	}

	public synchronized void resetEnabled() {
		for (Kind k : Kind.values()) enabled.put(k, true);
		defenseCooldown.clear();
		resetDefenseLoot();
		history.clear();
		historyTask = null;
		unstuckAttempts = 0;
		unstuckProgressCount = 0;
		preparedFor.clear();
		totemWatch.reset();
		retreatQuietUntil = 0;
		retreatQuietFrom = 0;
		lavaQuietUntil = 0;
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
		long now = agent.tick();
		boolean nearTarget = combat != null && combat.engaged() && combat.target() != null
			&& item.distanceToSqr(combat.target()) <= DEFENSE_DROP_RADIUS_SQ;
		boolean nearKill = false;
		if (!nearTarget) {
			for (DefenseKill kill : defenseKills) {
				if (now - kill.tick() <= CombatPolicy.DEFENSE_LOOT_SPAWN_TICKS + 10
					&& item.position().distanceToSqr(kill.pos()) <= DEFENSE_DROP_RADIUS_SQ) {
					nearKill = true;
					break;
				}
			}
		}
		if (!nearTarget && !nearKill) return;
		defenseDrops.put(item.getId(), item.position());
		if (collectingLoot) defenseDropsSeen = true;
	}

	public synchronized void onItemPickedUp(ItemEntity item, int amount) {
		if (active != Kind.SELF_DEFENSE) return;
		if (defenseDrops.remove(item.getId()) != null) {
			defensePicked.merge(Inv.id(item.getItem()), amount, Integer::sum);
		}
	}

	/** 目前任務無進展期間已觸發的脫困次數(MCP 執行緒可讀)。 */
	public int unstuckAttempts() {
		return unstuckAttempts;
	}

	// ---- tick ----

	public synchronized void tick(Minecraft mc) {
		LocalPlayer p = mc.player;
		Task cur = agent.tasks.current();
		if (cur != historyTask) {
			history.clear();
			historyTask = cur;
			// 脫困累計次數只算同一個任務，且在任務實際推進後歸零(H12)
			if (active != Kind.UNSTUCK) {
				unstuckAttempts = 0;
				unstuckProgressCount = cur == null ? 0 : cur.progressCount();
			}
		} else if (cur != null && active != Kind.UNSTUCK && cur.progressCount() != unstuckProgressCount) {
			unstuckAttempts = 0;
			unstuckProgressCount = cur.progressCount();
		}
		agent.blazeWatch.tick(mc, agent.tick());
		agent.meleeWatch.tick(mc, agent.tick());
		agent.burnEdges.refreshBreath(mc);
		history.add(p.getX(), p.getY(), p.getZ());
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
		List<Entity> near = hostiles(mc, 16);
		preparedFor.retainAll(near.stream().map(Entity::getId).toList());
		boolean fresh = false;
		for (Entity e : near) fresh |= preparedFor.add(e.getId());
		if (!fresh) return;
		String done = Inv.prepareForCombat(mc);
		if (!done.isEmpty()) agent.log.log(ActionLog.Source.reflex, "combat_prep", done);
	}

	/** 威脅：敵對生物，加上生氣了或剛打過自己的中立生物(S9.1b)。 */
	private List<Entity> hostiles(Minecraft mc, double r) {
		LocalPlayer p = mc.player;
		Entity attacker = agent.observation.attacker(mc);
		return mc.level.getEntities(p, p.getBoundingBox().inflate(r), e -> Threats.isThreat(e, p, attacker));
	}

	/** 腳那格碰到岩漿或火(ARCHITECTURE §4.2：在裡面或相鄰 1 格，含斜角)。 */
	private static boolean burnTouches(Minecraft mc) {
		return HazardScan.burnTouches(mc.level, mc.player.blockPosition());
	}

	/** 腳那格離岩漿或火夠遠，算離開(3 格內都沒有)。 */
	private static boolean burnClear(Minecraft mc) {
		BlockPos f = mc.player.blockPosition();
		return Hazards.burnClear(HazardScan.burning(mc.level), f.getX(), f.getY(), f.getZ());
	}

	/** 創造(或旁觀)模式不會受傷也不會餓：只留脫困，其他反射都不觸發(S9.1a)。 */
	static boolean invulnerable(LocalPlayer p) {
		return p.getAbilities().invulnerable;
	}

	private static boolean waterWorks(Minecraft mc) {
		return !mc.level.environmentAttributes().getValue(EnvironmentAttributes.WATER_EVAPORATES, mc.player.blockPosition());
	}

	/** 觸發條件；回傳 null 表示沒有觸發，否則是原因。 */
	private String trigger(Minecraft mc, Kind k) {
		LocalPlayer p = mc.player;
		if (k != Kind.UNSTUCK && invulnerable(p)) return null;
		switch (k) {
			case DROWNING -> {
				if (p.isEyeInFluid(FluidTags.WATER) && p.getAirSupply() < p.getMaxAirSupply() * 0.4) {
					return "air=" + (100 * p.getAirSupply() / p.getMaxAirSupply()) + "%";
				}
			}
			case ON_FIRE -> {
				String why = fireReason(mc);
				if (why != null) return why;
			}
			case LAVA_AVOID -> {
				if (p.isInLava()) return "in_lava";
				if (agent.tick() < lavaQuietUntil) return null;
				// 任務在跑時由 Baritone 尋路避開岩漿和火，只有真的掉進去才觸發；沒任務、或任務被反射(例如自衛)暫停時才看碰不碰到
				if (!agent.tasks.hasRunningTask() && burnTouches(mc)) return "burn_adjacent";
			}
			case BLAST_AVOID -> {
				double d = nearestLitTnt(mc);
				if (Hazards.explosionTouches(Hazards.TNT_POWER, d)) return "lit_tnt dist=" + Combat.fmt(d);
			}
			case BREATH_AVOID -> {
				var zones = dragonZones(mc);
				if (zones.edge(HazardScan.standingPos(p)) < 0) return "in_dragon_breath";
				if (zones.touches(p.position())) return "near_dragon_parts";
			}
			case FALL -> {
				if (waterWorks(mc) && !p.onGround() && p.fallDistance > 4 && p.getDeltaMovement().y < -0.5 && Inv.count(p, Items.WATER_BUCKET) > 0) {
					return "falling=" + Math.round(p.fallDistance);
				}
			}
			case RETREAT -> {
				if (active == Kind.RETREAT) return null;
				// 停手線(ARCHITECTURE §5.1)：6 + 接下來會挨的幾下，上限 14，不分難度
				double stop = SurvivalScan.stopHp(mc, agent);
				if (SurvivalScan.hp(p) > stop) return null;
				if (hostiles(mc, 12).isEmpty() && visibleRangedThreats(mc, Combat.TRIGGER_RANGE) == 0 && longRangeShooters(mc).isEmpty()) {
					return null;
				}
				// 跑不掉(§5.2：8 格內有跟自己差不多快的近戰怪，或終界使者)：不逃，交給自衛原地打、邊打邊吃(R45)
				if (SurvivalScan.cannotOutrun(mc, agent)) return null;
				// 正在舉盾擋即將引爆的苦力怕：不可搶佔放下盾牌重置 5 tick 預熱，等擋完爆再撤退
				if (active == Kind.SELF_DEFENSE && Combat.nearestSwellingCreeper(mc) != null
					&& p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND) return null;
				// 正在吃東西、3 格內又沒有怪：讓這一口吃完(R3：吃西瓜吃到一半被撤退打斷)
				if (p.isUsingItem() && p.getUseItem().has(DataComponents.FOOD) && hostiles(mc, 3).isEmpty()) return null;
				// 剛因為回不了血放棄撤退：這段時間內不再觸發，除非之後又被打
				long now = agent.tick();
				if (now < retreatQuietUntil && agent.observation.lastAttackedTick() <= retreatQuietFrom) return null;
				return "hp=" + Math.round(SurvivalScan.hp(p)) + " stop=" + Combat.fmt(stop);
			}
			case SELF_DEFENSE -> {
				Combat.Threat t = nextThreat(mc);
				if (t != null) {
					pendingThreat = t;
					return t.why();
				}
			}
			case EAT -> {
				// 餓了(≤ 14)、血到停手線、或中毒(蜂蜜瓶)時吃；吃什麼照 Survival.pickFood(ARCHITECTURE §5.3)
				int food = p.getFoodData().getFoodLevel();
				if (p.isUsingItem() || !hostiles(mc, 8).isEmpty()) return null;
				double stop = SurvivalScan.stopHp(mc, agent);
				// hunt(打怪、打龍)自己會停手吃(Combat、DragonFight 用同一條停手線)，血少時不插進來搶著吃
				boolean low = SurvivalScan.hp(p) <= stop && !(agent.tasks.current() instanceof blockagent.game.tasks.HuntTask
					|| agent.tasks.current() instanceof blockagent.game.tasks.DragonTask);
				if (food > 14 && !low && !p.hasEffect(MobEffects.POISON)) return null;
				if (SurvivalScan.pickFood(p, stop) != null) return (low ? "hp=" + Math.round(SurvivalScan.hp(p)) + " " : "") + "food=" + food;
			}
			case UNSTUCK -> {
				Task t = agent.tasks.current();
				// 站著不動但任務有進展不算卡住；無進展且困在小範圍或原地繞圈/折返時觸發(走路 10 秒、破塊或施工挖掘 20 秒，StuckPolicy)
				if (t != null && t.moves() && !p.isPassenger() && !history.isEmpty()) {
					boolean destroying = mc.gameMode != null && mc.gameMode.isDestroying();
					return StuckPolicy.unstuckTriggerReason(t.ticksSinceProgress(), history, t.stuckCategory(), destroying);
				}
			}
		}
		return null;
	}

	/** 剛收手、還在冷卻的怪物；只有在冷卻開始之後又打了自己的才提早解除(H8、P3-M2)。 */
	private java.util.function.Predicate<Entity> coolingDown() {
		long now = agent.tick();
		defenseCooldown.prune(now);
		if (defenseCooldown.isEmpty()) return e -> false;
		int attackerId = agent.observation.lastAttackerId();
		long attackedAt = agent.observation.lastAttackedTick();
		return e -> defenseCooldown.isCoolingDown(e.getId(), now, attackerId, attackedAt);
	}

	private Combat.Threat nextThreat(Minecraft mc) {
		var ignore = coolingDown();
		if (agent.tasks.current() instanceof blockagent.game.tasks.HuntTask hunt) {
			ignore = ignore.or(e -> e == hunt.target());
		}
		// 以物易物剛穿上金甲：豬布林還沒看到前的敵意是因為沒穿金甲，不出手，免得惹毛整群
		if (agent.tasks.current() instanceof blockagent.game.tasks.BarterTask barter) {
			Entity attacker = agent.observation.attacker(mc);
			ignore = ignore.or(e -> barter.calming(e, attacker));
		}
		return Combat.pickThreat(mc, agent, ignore);
	}

	private void retarget(Combat.Threat threat) {
		combat.engage(threat.entity());
		engagedPriority = threat.priority();
		agent.log.log(ActionLog.Source.reflex, "self_defense_retarget", threat.why());
	}

	private void startDefenseCombat(Combat.Threat threat) {
		combat = new Combat(agent, ActionLog.Source.reflex, "self_defense", new Combat.Mover() {
			@Override
			public void path(Goal goal) {
				Reflexes.this.path(goal);
			}

			@Override
			public void stop() {
				Bari.stopAll();
			}
		}, false);
		if (threat != null) {
			combat.engage(threat.entity());
			engagedPriority = threat.priority();
		}
	}

	private void recordDefenseKill(Vec3 pos, long tick) {
		defenseKills.add(new DefenseKill(pos, tick));
		defenseDropsSeen = false;
	}

	private long latestNearbyKillTick(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p == null) return -1;
		double maxSq = (CombatPolicy.DEFENSE_LOOT_MAX_RANGE + 2.0) * (CombatPolicy.DEFENSE_LOOT_MAX_RANGE + 2.0);
		long latest = -1;
		for (DefenseKill kill : defenseKills) {
			if (Math.abs(kill.pos().y - p.getY()) <= CombatPolicy.DEFENSE_LOOT_MAX_DY + 1.0
				&& kill.pos().distanceToSqr(p.position()) <= maxSq && kill.tick() > latest) {
				latest = kill.tick();
			}
		}
		return latest;
	}

	private void startDefenseLoot(Minecraft mc) {
		if (combat != null) {
			defenseTactics = combat.summary();
			combat.release(mc, "done");
			combat = null;
		}
		collectingLoot = true;
		lootStartTick = agent.tick();
		lootLastPathTick = 0;
		lootDest = null;
	}

	private ItemEntity eligibleDefenseDrop(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null) return null;
		ItemEntity closest = null;
		double bestSq = CombatPolicy.DEFENSE_LOOT_MAX_RANGE * CombatPolicy.DEFENSE_LOOT_MAX_RANGE;
		var it = defenseDrops.keySet().iterator();
		while (it.hasNext()) {
			int id = it.next();
			if (!(mc.level.getEntity(id) instanceof ItemEntity item) || !item.isAlive()) {
				it.remove();
				continue;
			}
			if (item.isInLava() || mc.level.getFluidState(item.blockPosition()).is(FluidTags.LAVA)
				|| isFire(mc.level.getBlockState(item.blockPosition()))) continue;
			if (Math.abs(item.getY() - p.getY()) > CombatPolicy.DEFENSE_LOOT_MAX_DY) continue;
			if (!Inv.canFit(p, item.getItem())) continue;
			double sq = item.distanceToSqr(p);
			if (sq <= bestSq) {
				bestSq = sq;
				closest = item;
			}
		}
		return closest;
	}

	private void actDefenseLoot(Minecraft mc) {
		ItemEntity closest = eligibleDefenseDrop(mc);
		if (closest == null) {
			if (lootDest != null) {
				Bari.stopAll();
				lootDest = null;
			}
			return;
		}
		long now = agent.tick();
		BlockPos targetPos = closest.blockPosition();
		if (now - lootLastPathTick < DEFENSE_LOOT_REPATH_TICKS) return;
		if (targetPos.equals(lootDest) && Bari.busy()) return;
		lootDest = targetPos;
		lootLastPathTick = now;
		path(new GoalNear(targetPos, 0));
	}

	private void stopDefenseLootMoving() {
		if (lootDest != null || collectingLoot) {
			try {
				Bari.stopAll();
			} catch (RuntimeException ignored) {
				// 斷線或離開世界時 Baritone 可能不可用
			}
		}
		lootDest = null;
		collectingLoot = false;
	}

	private void resetDefenseLoot() {
		defenseKills.clear();
		defenseDrops.clear();
		defensePicked.clear();
		defenseDropsSeen = false;
		collectingLoot = false;
		lootStartTick = 0;
		lootLastPathTick = 0;
		lootDest = null;
		defenseTactics = null;
	}

	private void begin(Minecraft mc, Kind k, String why) {
		active = k;
		// 自衛、撤退只用走的(Kind#walksOnly)：沒有任務可暫停時也要在開始移動前套用
		Bari.applySettings();
		activeReason = why;
		activeTicks = 0;
		resetDefenseLoot();
		bucketPlaced = false;
		landedAt = -1;
		unstuckShore.stop(mc);
		unstuckStart = null;
		unstuckFront = null;
		unstuckRunAwayAt = -1;
		unstuckOriginPos = mc.player == null ? null : mc.player.position();
		unstuckFromWater = k == Kind.UNSTUCK && ShoreExit.inWater(mc);
		bucketsBefore = Inv.count(mc.player, Items.WATER_BUCKET);
		lavaIdleTicks = 0;
		lavaStallTicks = 0;
		lavaReplans = 0;
		lavaProgressPos = mc.player == null ? null : mc.player.position();
		retreatPlannedAt = 0;
		retreatPhase = RetreatPhase.RUN;
		retreatClearTicks = 0;
		retreatGuard.reset();
		interruptedTask = null;
		suspendedTask = false;
		Task t = agent.tasks.current();
		if (k == Kind.RETREAT) {
			if (t != null && t == retreatTask) {
				retreatCount++;
			} else {
				retreatTask = t;
				retreatCount = t == null ? 0 : 1;
			}
		}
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
			case DROWNING -> {
				// 上方直通開放水面就直接按住空白鍵上浮；被冰面或方塊封住才找最近可達的岸邊/破口(SPEC S9.1)
				if (CombatPolicy.drowningAction(WaterFloat.hasOpenSurfaceAbove(mc.level, mc.player.blockPosition()))
					== CombatPolicy.DrowningAction.PATH_TO_AIR) {
					BlockPos air = findAirSpot(mc);
					if (air != null) path(new GoalBlock(air));
				}
			}
			case ON_FIRE -> {
				List<BlockPos> water = Moves.scan(mc, List.of(Blocks.WATER), 8, 1, null);
				if (!water.isEmpty()) path(new GoalBlock(water.getFirst()));
				else path(new GoalRunAway(5, mc.player.blockPosition()));
			}
			case LAVA_AVOID -> planLavaAvoid(mc);
			case BLAST_AVOID -> fleeBlast(mc);
			case BREATH_AVOID -> leaveBreath(mc);
			case RETREAT -> {
				eatingFood = null;
				retreatCover.clear();
				planRetreat(mc);
			}
			case EAT -> {
				eatingFood = SurvivalScan.pickFood(mc, agent);
				eatStartCount = eatingFood == null ? 0 : Inv.count(mc.player, eatingFood);
				if (eatingFood != null && Inv.selectInHand(mc, s -> s.getItem() == eatingFood)) {
					UseKey.startEating(mc);
				}
			}
			case SELF_DEFENSE -> startDefenseCombat(pendingThreat);
			case UNSTUCK -> {
				if (t != null) unstuckProgressCount = t.progressCount();
				unstuckAttempts++;
			}
			default -> {
			}
		}
	}

	private void planRetreat(Minecraft mc) {
		LocalPlayer player = mc.player;
		boolean hard = Combat.hardDifficulty(player);
		List<Entity> shooters = longRangeShooters(mc);
		List<Entity> threats = new ArrayList<>(hostiles(mc, hard ? 24 : 16));
		for (Entity shooter : shooters) {
			if (!threats.contains(shooter)) threats.add(shooter);
		}
		if (threats.isEmpty()) return;
		List<BlockPos> from = new ArrayList<>();
		List<Entity> groundPursuers = new ArrayList<>();
		Entity attacker = agent.observation.attacker(mc);
		boolean tooCloseForCover = false;
		for (Entity threat : threats) {
			from.add(threat.blockPosition());
			double distance = player.distanceTo(threat);
			if (Threats.kind(threat, true, player, attacker) == ThreatKind.RANGED) {
				if (distance <= 16 && player.hasLineOfSight(threat)) shooters.add(threat);
			} else if (distance <= (hard ? 6 : 4)) {
				if (distance <= 2 || Threats.flying(threat) || !player.hasLineOfSight(threat)) tooCloseForCover = true;
				else groundPursuers.add(threat);
			}
		}
		retreatPlannedAt = activeTicks;
		BlockPos here = player.blockPosition();
		List<Entity> coverThreats = new ArrayList<>(shooters);
		coverThreats.addAll(groundPursuers);
		BlockPos cover = tooCloseForCover ? null : retreatCover.choose(mc, coverThreats, agent.tick());
		if (cover != null && !here.equals(cover) && coverGainsDistance(player, cover, groundPursuers)) {
			path(new GoalBlock(cover));
			return;
		}
		double nearest = from.stream().mapToDouble(pos -> Math.hypot(here.getX() - pos.getX(), here.getZ() - pos.getZ())).min().orElseThrow();
		// 射手可能早已在基本逃跑半徑外，每次重算仍要能繼續拉開距離。
		double distance = hard ? 24 : 20;
		if (nearest >= distance) distance = nearest + 4;
		path(new GoalRunAway(distance, from.toArray(new BlockPos[0])));
	}

	/** 有近戰追兵時只採用短程且能和每隻追兵拉遠的掩體。 */
	private static boolean coverGainsDistance(LocalPlayer player, BlockPos cover, List<Entity> pursuers) {
		if (pursuers.isEmpty()) return true;
		Vec3 spot = Vec3.atBottomCenterOf(cover);
		if (player.position().distanceToSqr(spot) > 36) return false;
		for (Entity pursuer : pursuers) {
			if (spot.distanceTo(pursuer.position()) < player.distanceTo(pursuer) + 1) return false;
		}
		return true;
	}

	private void path(Goal g) {
		Bari.path(g);
	}

	/**
	 * 頭頂被冰面或洞頂封住時找可換氣處：只挑腳下有實心方塊的乾地氣穴，或冰面破口正下方的水格，
	 * 絕不把浮在水面上方的懸空空氣格交給 Baritone(否則 Baritone 會試圖搭橋卡死 30 秒)。
	 */
	private BlockPos findAirSpot(Minecraft mc) {
		BlockPos f = mc.player.blockPosition();
		BlockPos bestDry = null;
		double bestDryDist = Double.MAX_VALUE;
		BlockPos bestHole = null;
		double bestHoleDist = Double.MAX_VALUE;
		for (BlockPos b : BlockPos.betweenClosed(f.offset(-8, -2, -8), f.offset(8, 8, 8))) {
			BlockState s = mc.level.getBlockState(b), head = mc.level.getBlockState(b.above());
			if (!s.getCollisionShape(mc.level, b).isEmpty() || !mc.level.getFluidState(b).isEmpty()) continue;
			if (!head.getCollisionShape(mc.level, b.above()).isEmpty() || !mc.level.getFluidState(b.above()).isEmpty()) continue;
			BlockPos below = b.below();
			BlockState belowState = mc.level.getBlockState(below);
			double d = b.distSqr(f);
			if (mc.level.getFluidState(below).isEmpty() && belowState.isFaceSturdy(mc.level, below, Direction.UP)) {
				if (d < bestDryDist) {
					bestDryDist = d;
					bestDry = b.immutable();
				}
			} else if (mc.level.getFluidState(below).is(FluidTags.WATER)
				&& belowState.getCollisionShape(mc.level, below).isEmpty()) {
				if (d < bestHoleDist) {
					bestHoleDist = d;
					bestHole = below.immutable();
				}
			}
		}
		if (bestHole != null && bestHoleDist <= bestDryDist) return bestHole;
		return bestDry != null ? bestDry : bestHole;
	}

	/** 結束了沒；結束時回傳原因(一般是 done，撤退是 recovered 或 cannot_heal)，還沒結束回傳 null。 */
	private String finished(Minecraft mc) {
		if (active == Kind.RETREAT) return retreatFinished(mc);
		return done(mc) ? "done" : null;
	}

	private String retreatFinished(Minecraft mc) {
		LocalPlayer p = mc.player;
		boolean hard = Combat.hardDifficulty(p);
		if (hard && retreatPhase != RetreatPhase.RECOVER) return null;
		// 回到回來線(停手線 + 6，ARCHITECTURE §5.1)才交回任務
		if (SurvivalScan.hp(p) >= SurvivalScan.recoverHp(mc, agent)) return hard && hardRecoveryUnsafe(mc, false) ? null : "recovered";
		// RECOVER 10 秒還回不了血：飢餓度不夠自然回血(< 18)，又沒東西吃
		if (retreatPhase == RetreatPhase.RECOVER && activeTicks - recoverSince > CANNOT_HEAL_TICKS && !p.isUsingItem()
			&& p.getFoodData().getFoodLevel() < 18 && SurvivalScan.pickFood(mc, agent) == null
			&& (!hard || !hardRecoveryUnsafe(mc, false))) {
			return "cannot_heal";
		}
		return null;
	}

	/**
	 * 著火時有沒有事可做(S9.1)：站在火裡就走開，附近 8 格有水就去泡水；都沒有的話跑也沒用
	 * (例如地獄被烈焰使者的火球打中)，讓任務和自衛照常進行，等火自己熄。
	 */
	private String fireReason(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (!p.isOnFire() || p.isInWater() || p.isInLava() || p.hasEffect(MobEffects.FIRE_RESISTANCE)) return null;
		BlockPos feet = p.blockPosition();
		if (isFire(mc.level.getBlockState(feet)) || isFire(mc.level.getBlockState(feet.below()))) return "on_fire in_fire";
		if (waterWorks(mc) && !Moves.scan(mc, List.of(Blocks.WATER), 8, 1, null).isEmpty()) return "on_fire water_near";
		return null;
	}

	/** 看龍息雲的範圍：雲最大半徑 7，預測的噴火離龍頭 2.5 格、半徑 5。 */

	/** 腳離最近的龍息雲邊多遠(包含預測的噴火；負的是在雲裡)。雲會變大，每次都用當下的半徑。 */
	/** 跑開的距離：爆炸範圍(威力 × 2，TNT 8 格)外再多 2 格，同躲膨脹的苦力怕(Combat.avoidExplosion)。 */
	private static double blastFlee() {
		return Math.ceil(2 * Hazards.TNT_POWER) + 2;
	}

	/** 點燃的 TNT(PrimedTnt；威力照原版預設 4)離腳最近多遠，跑開距離內沒有回傳正無限大。 */
	private static double nearestLitTnt(Minecraft mc) {
		LocalPlayer p = mc.player;
		double best = Double.POSITIVE_INFINITY, range = blastFlee();
		for (PrimedTnt t : mc.level.getEntitiesOfClass(PrimedTnt.class, p.getBoundingBox().inflate(range), Entity::isAlive)) {
			double d = t.position().distanceTo(p.position());
			if (d <= range) best = Math.min(best, d);
		}
		return best;
	}

	/**
	 * 往遠離所有點燃的 TNT 的方向跑到範圍外 2 格；若最短引信已來不及跑出 8 格爆炸半徑(例如連鎖點燃的短引信 TNT)，
	 * 以 {@link HazardScan#explosionDamageAt}(內含 {@code getSeenPercent})在可達距離內優先挑能靠方塊遮擋降傷的掩體格。
	 */
	private void fleeBlast(Minecraft mc) {
		LocalPlayer p = mc.player;
		double range = blastFlee();
		List<PrimedTnt> tnts = new ArrayList<>();
		List<BlockPos> from = new ArrayList<>();
		double minDist = Double.POSITIVE_INFINITY;
		int minFuse = Integer.MAX_VALUE;
		for (PrimedTnt t : mc.level.getEntitiesOfClass(PrimedTnt.class, p.getBoundingBox().inflate(range), Entity::isAlive)) {
			double d = t.position().distanceTo(p.position());
			if (d > range) continue;
			tnts.add(t);
			from.add(t.blockPosition());
			minDist = Math.min(minDist, d);
			minFuse = Math.min(minFuse, t.getFuse());
		}
		if (tnts.isEmpty()) return;
		double needed = Math.max(0, 2 * Hazards.TNT_POWER - minDist);
		double canRun = Survival.SPRINT_SPEED * Math.max(0, minFuse - 4);
		if (needed > canRun) {
			BlockPos cover = bestBlastCover(mc, tnts, Math.max(2, (int) Math.ceil(canRun) + 2));
			if (cover != null && !cover.equals(p.blockPosition())) {
				path(new GoalBlock(cover));
				return;
			}
		}
		path(new GoalRunAway(range, from.toArray(new BlockPos[0])));
	}

	private BlockPos bestBlastCover(Minecraft mc, List<PrimedTnt> tnts, int radius) {
		LocalPlayer p = mc.player;
		BlockPos feet = p.blockPosition();
		int blastEpf = Inv.wornProtection(p).epf(Survival.DamageKind.EXPLOSION);
		double hereDmg = totalBlastDamage(mc, tnts, p.getBoundingBox(), p, blastEpf);
		if (hereDmg <= 0) return null;
		double bestDmg = hereDmg - 1.0;
		double bestDistSq = Double.MAX_VALUE;
		BlockPos best = null;
		double halfW = p.getBbWidth() / 2.0, height = p.getBbHeight();
		for (BlockPos b : BlockPos.betweenClosed(feet.offset(-radius, -1, -radius), feet.offset(radius, 1, radius))) {
			double dSq = b.distSqr(feet);
			if (dSq > (double) radius * radius || !HazardScan.standable(mc.level, b) || HazardScan.burnTouches(mc.level, b)) continue;
			AABB box = new AABB(b.getX() + 0.5 - halfW, b.getY(), b.getZ() + 0.5 - halfW,
				b.getX() + 0.5 + halfW, b.getY() + height, b.getZ() + 0.5 + halfW);
			double dmg = totalBlastDamage(mc, tnts, box, p, blastEpf);
			if (dmg < bestDmg - 0.1 || (Math.abs(dmg - bestDmg) <= 0.1 && dSq < bestDistSq)) {
				bestDmg = dmg;
				bestDistSq = dSq;
				best = b.immutable();
			}
		}
		return best;
	}

	private static double totalBlastDamage(Minecraft mc, List<PrimedTnt> tnts, AABB box, LocalPlayer p, int blastEpf) {
		double sum = 0;
		for (PrimedTnt t : tnts) {
			sum += HazardScan.explosionDamageAt(mc.level, t.position(), Hazards.TNT_POWER, box, p, blastEpf);
		}
		return sum;
	}

	private record DragonZones(List<DragonPolicy.Cloud> clouds, DragonPolicy.Parts parts, boolean flying, Vec3 lead) {
		double edge(Vec3 feet) {
			return HazardScan.breathEdge(feet, clouds);
		}

		boolean touches(Vec3 feet) {
			return parts != null && (Hazards.dragonTouches(feet.x, feet.y, feet.z, parts, flying)
				|| Hazards.dragonTouches(feet.x - lead.x, feet.y - lead.y, feet.z - lead.z, parts, flying));
		}

		boolean safeFoothold(Vec3 feet) {
			return !touches(feet) && edge(feet) >= Hazards.BREATH_FOOTHOLD;
		}
	}

	private DragonZones dragonZones(Minecraft mc) {
		// 打龍交戰期間由 DragonFight 自行處理龍身走位(打倒後等出口門期間交回反射)；龍息撤離可搶佔任何任務。
		boolean hunting = agent.tasks.runningTask() instanceof DragonTask d && d.fighting();
		long now = agent.tick();
		if (dragonZonesTick == now && dragonZonesHunting == hunting) return dragonZones;
		dragonZonesTick = now;
		dragonZonesHunting = hunting;
		var clouds = agent.burnEdges.clouds();
		EnderDragon dragon = hunting || mc.level.dimension() != net.minecraft.world.level.Level.END ? null : DragonFight.findDragon(mc.level);
		if (dragon == null) return dragonZones = new DragonZones(clouds, null, false, Vec3.ZERO);
		boolean flying = HazardScan.dragonFlying(dragon);
		Vec3 lead = flying ? dragon.position().subtract(dragon.xo, dragon.yo, dragon.zo).scale(DRAGON_LEAD_TICKS) : Vec3.ZERO;
		// 原版停棲時翅膀仍有擊退，靠近虛空也要避開。
		boolean wings = flying || HazardScan.voidDistance(mc.player, mc.player.getX(), mc.player.getZ()) < Hazards.VOID_MARGIN;
		return dragonZones = new DragonZones(clouds, HazardScan.dragonParts(dragon), wings, lead);
	}

	private static final int DRAGON_LEAD_TICKS = 4;
	private static final int DRAGON_ESCAPE_STEPS = 12;

	private record EscapeStep(BlockPos feet, int steps) {
	}

	private void leaveBreath(Minecraft mc) {
		LocalPlayer p = mc.player;
		var zones = dragonZones(mc);
		BlockPos start = BlockPos.containing(HazardScan.standingPos(p)), best = null;
		double bestScore = Double.POSITIVE_INFINITY;
		var terrain = HazardScan.terrain(mc.level);
		var seen = new HashSet<BlockPos>();
		var queue = new ArrayDeque<EscapeStep>();
		seen.add(start);
		queue.add(new EscapeStep(start, 0));
		while (!queue.isEmpty()) {
			EscapeStep current = queue.removeFirst();
			int steps = current.steps();
			double travel = (double) steps * steps;
			if (travel >= bestScore) break;
			BlockPos from = current.feet();
			Vec3 here = Vec3.atBottomCenterOf(from);
			if (steps > 0 && zones.safeFoothold(here)) {
				double score = travel + Hazards.voidCost(HazardScan.voidDistance(p, here.x, here.z));
				if (score < bestScore) {
					best = from;
					bestScore = score;
				}
			}
			if (steps >= DRAGON_ESCAPE_STEPS) continue;
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos across = from.relative(side);
				for (int dy = -1; dy <= 1; dy++) {
					BlockPos dest = across.offset(0, dy, 0);
					if (seen.contains(dest) || Math.abs(dest.getY() - start.getY()) > 2) continue;
					if (!Hazards.standable(terrain, dest.getX(), dest.getY(), dest.getZ())
						|| HazardScan.burnTouches(mc.level, dest) || HazardScan.contactTouches(mc.level, dest)) continue;
					if (dy != 0) {
						BlockPos headroom = (dy > 0 ? from : dest).above(2);
						if (terrain.solid(headroom.getX(), headroom.getY(), headroom.getZ())) continue;
					}
					Vec3 there = Vec3.atBottomCenterOf(dest);
					if (Hazards.breathPathBlocked(here.x, here.y, here.z, there.x, there.y, there.z, zones.clouds(), true)) continue;
					seen.add(dest);
					queue.addLast(new EscapeStep(dest, steps + 1));
				}
			}
		}
		breathTarget = best;
		if (best != null) path(new GoalBlock(best));
	}

	private static boolean isFire(BlockState st) {
		return st.is(Blocks.FIRE) || st.is(Blocks.SOUL_FIRE);
	}

	private boolean done(Minecraft mc) {
		LocalPlayer p = mc.player;
		return switch (active) {
			// 頭一露出水面就結束的話，浮浮沉沉會一直重新觸發：等氧氣回滿(M14)
			case DROWNING -> p.getAirSupply() >= p.getMaxAirSupply();
			case ON_FIRE -> fireReason(mc) == null;
			case LAVA_AVOID -> !p.isInLava() && burnClear(mc);
			// 離雲邊 ≥ 1 才算離開；還在走向落腳點(離邊 1.5)時走到再結束，免得停在雲邊又被變大的雲罩住(R44)
			// 範圍外才算離開；還在跑時跑到範圍外 2 格(同躲膨脹的苦力怕)再結束
			case BLAST_AVOID -> {
				double d = nearestLitTnt(mc);
				yield !Hazards.explosionTouches(Hazards.TNT_POWER, d) && (d >= blastFlee() || !Bari.busy());
			}
			case BREATH_AVOID -> {
				var zones = dragonZones(mc);
				double edge = zones.edge(HazardScan.standingPos(p));
				yield !zones.touches(p.position()) && edge >= Hazards.BREATH_CLEAR && (edge >= Hazards.BREATH_FOOTHOLD || !Bari.busy());
			}
			// 放了水就要舀回來(身上本來有幾桶水就回到幾桶)；落地 2 秒還舀不回來就算了(M14)
			case FALL -> p.onGround() && (!bucketPlaced || Inv.count(p, Items.WATER_BUCKET) >= bucketsBefore
				|| (landedAt >= 0 && activeTicks - landedAt > 40));
			case RETREAT -> false;
			case SELF_DEFENSE -> {
				if (collectingLoot) {
					Combat.Threat next = nextThreat(mc);
					if (next != null) {
						stopDefenseLootMoving();
						startDefenseCombat(next);
						agent.log.log(ActionLog.Source.reflex, "self_defense_retarget", next.why());
						yield false;
					}
					long now = agent.tick();
					long lastKill = latestNearbyKillTick(mc);
					boolean hasNearbyKill = lastKill >= 0;
					long ticksSinceKill = hasNearbyKill ? now - lastKill : Long.MAX_VALUE;
					boolean hasEligibleDrop = eligibleDefenseDrop(mc) != null;
					yield CombatPolicy.defenseLootAction(now - lootStartTick, ticksSinceKill, hasEligibleDrop,
						hasNearbyKill, defenseDropsSeen) == CombatPolicy.DefenseLootAction.DONE;
				}
				if (combat == null) yield true;
				if (!combat.finished(mc)) yield false;
				if (combat.targetDied()) {
					if (combat.engaged() && combat.target() != null) {
						recordDefenseKill(combat.target().position(), agent.tick());
					}
					if (combat.resumeRangedPursuit(mc)) yield false;
					Combat.Threat next = nextThreat(mc);
					if (next != null) {
						retarget(next);
						yield false;
					}
					long lastKill = latestNearbyKillTick(mc);
					boolean hasNearbyRecentKill = lastKill >= 0 && agent.tick() - lastKill < CombatPolicy.DEFENSE_LOOT_SPAWN_TICKS;
					boolean hasEligibleDrop = eligibleDefenseDrop(mc) != null;
					if (CombatPolicy.shouldStartDefenseLoot(hasEligibleDrop, hasNearbyRecentKill, Inv.freeSlots(p))) {
						startDefenseLoot(mc);
						yield false;
					}
				} else if (combat.resumeRangedPursuit(mc)) yield false;
				yield true;
			}
			case EAT -> {
				// 只看實際在吃的那種食物(C5：看「最好的食物」會換成別種，數量一比就誤判吃完了)
				boolean ate = eatingFood == null || Inv.count(p, eatingFood) < eatStartCount;
				yield ate || (!p.isUsingItem() && activeTicks > 5) || activeTicks > 60;
			}
			case UNSTUCK -> !unstuckShore.active() && activeTicks > 20 && movedSinceUnstuck(mc);
		};
	}

	private boolean movedSinceUnstuck(Minecraft mc) {
		if (unstuckFromWater) return ShoreExit.onDryGround(mc);
		if (unstuckOriginPos == null || history.isEmpty() || ShoreExit.inWater(mc)) return false;
		return history.lastDistanceTo(unstuckOriginPos.x, unstuckOriginPos.y, unstuckOriginPos.z) > 2;
	}

	private void act(Minecraft mc) {
		LocalPlayer p = mc.player;
		switch (active) {
			case DROWNING -> {
				if (CombatPolicy.drowningAction(WaterFloat.hasOpenSurfaceAbove(mc.level, p.blockPosition()))
					== CombatPolicy.DrowningAction.SWIM_UP) {
					if (Bari.busy()) Bari.stopAll();
					mc.options.keyJump.setDown(true);
				} else if (!Bari.busy()) {
					if (activeTicks % 20 == 0) {
						BlockPos air = findAirSpot(mc);
						if (air != null) {
							mc.options.keyJump.setDown(false);
							path(new GoalBlock(air));
							return;
						}
					}
					mc.options.keyJump.setDown(true);
				}
			}
			case LAVA_AVOID -> actLavaAvoid(mc);
			case BLAST_AVOID -> {
				if (activeTicks % 10 == 0 || (!Bari.busy() && activeTicks % 4 == 0)) fleeBlast(mc);
			}
			case BREATH_AVOID -> {
				// 雲在變大：走向的落腳點離雲邊不到 1.5 了，或沒在走，就用當下的半徑重挑
				boolean stale = breathTarget != null && !dragonZones(mc).safeFoothold(Vec3.atBottomCenterOf(breathTarget));
				if (stale) Bari.stopAll();
				if (stale || (!Bari.busy() && activeTicks % 5 == 0)) leaveBreath(mc);
			}
			case RETREAT -> retreat(mc);
			case EAT -> UseKey.holdOff(mc);
			case FALL -> {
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
			case SELF_DEFENSE -> {
				if (collectingLoot) {
					actDefenseLoot(mc);
					return;
				}
				if (combat == null) return;
				// 每半秒重新看一次：更危險的(例如苦力怕摸過來)就先處理
				if (activeTicks % 10 == 0) {
					Combat.Threat t = nextThreat(mc);
					// 目標是快打到自己的近戰怪時，只有膨脹的苦力怕、要避開的才換(S9.1b 站位)
					boolean hold = combat.holdingFront() && t != null && t.priority() > 1;
					if (t != null && !hold && t.entity() != combat.target() && !combat.handlesPursuer(mc, t.entity())
						&& (combat.target() == null || !combat.target().isAlive() || t.priority() < engagedPriority)) {
						retarget(t);
					}
				}
				combat.tick(mc);
			}
			case UNSTUCK -> actUnstuck(mc);
			default -> {
			}
		}
	}

	/**
	 * 脫困步驟：
	 * - 水中先走淺水上岸(不受樹冠遮蔽限制)，仍在水裡且無可走路線時結束原任務。
	 * - 陸地 0–9 tick 跳；第 10 tick 起挖頭前可破壞天然方塊(最多 UNSTUCK_DIG_LIMIT_TICKS)，
	 *   挖通或超時後再給足 UNSTUCK_ESCAPE_TICKS(3 秒)走離起點(H12、P3-M1)。
	 */
	private void actUnstuck(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (unstuckShore.active()) {
			switch (unstuckShore.tick(mc, agent.tick(), agent.control.userLooking(), null)) {
				case ARRIVED -> end(mc, "done");
				case FAILED -> {
					if (ShoreExit.inWater(mc)) end(mc, UNSTUCK_NO_SHORE_ROUTE);
					else startUnstuckRunAway(p);
				}
				case WALKING -> {
				}
			}
			return;
		}
		if (ShoreExit.inWater(mc)) {
			unstuckFromWater = true;
			mc.gameMode.stopDestroyBlock();
			Moves.releaseMovement(mc);
			unstuckStart = p.blockPosition().immutable();
			if (!unstuckShore.start(mc, agent.tick() + UNSTUCK_SHORE_TIMEOUT_TICKS, null, false)) {
				end(mc, UNSTUCK_NO_SHORE_ROUTE);
			}
			return;
		}
		if (unstuckRunAwayAt >= 0) {
			if (StuckPolicy.unstuckEscapeTimedOut(activeTicks, unstuckRunAwayAt)) end(mc, "still_stuck");
			return;
		}
		int digDeadline = 10 + StuckPolicy.UNSTUCK_DIG_LIMIT_TICKS;
		if (activeTicks < 10) {
			mc.options.keyJump.setDown(true);
		} else if (activeTicks == 10) {
			mc.options.keyJump.setDown(false);
			unstuckStart = p.blockPosition().immutable();
			BlockPos front = unstuckStart.relative(p.getDirection()).above();
			BlockState st = mc.level.getBlockState(front);
			boolean diggable = !st.isAir() && st.getFluidState().isEmpty() && st.getDestroySpeed(mc.level, front) >= 0
				&& agent.guard.isNatural(st) && agent.guard.canBreak(mc.level, front).allowed();
			// 只挖天然方塊：自己放的方塊(例如剛蓋的牆)也可以挖，但脫困時不該拆掉
			if (diggable) {
				BreakTask.equipBestTool(mc, st);
				mc.gameMode.startDestroyBlock(front, Moves.faceToward(p, front));
				unstuckFront = front;
			} else {
				startUnstuckRunAway(p);
			}
		} else if (activeTicks < digDeadline) {
			if (unstuckFront != null) {
				BlockState st = mc.level.getBlockState(unstuckFront);
				boolean diggable = !st.isAir() && st.getFluidState().isEmpty() && st.getDestroySpeed(mc.level, unstuckFront) >= 0
					&& agent.guard.isNatural(st) && agent.guard.canBreak(mc.level, unstuckFront).allowed();
				if (diggable) {
					mc.gameMode.continueDestroyBlock(unstuckFront, Moves.faceToward(p, unstuckFront));
				} else {
					mc.gameMode.stopDestroyBlock();
					unstuckFront = null;
					startUnstuckRunAway(p);
				}
			}
		} else {
			if (unstuckFront != null) {
				mc.gameMode.stopDestroyBlock();
				unstuckFront = null;
			}
			startUnstuckRunAway(p);
		}
	}

	/**
	 * 離開岩漿或火(ARCHITECTURE §4.2 會燒的方塊：碰到 1、算離開 3、挑落腳點 5)：走去周圍 8 格內站得住、5 格外(4 格內都沒有)的最近一格；
	 * 找不到(例如岩漿海旁)就往遠離周圍岩漿柱的方向跑 5 格。
	 */
	private void planLavaAvoid(Minecraft mc) {
		BlockPos feet = mc.player.blockPosition(), best = null;
		double bestD = Double.MAX_VALUE;
		Hazards.Burning burning = HazardScan.burning(mc.level);
		for (BlockPos b : BlockPos.betweenClosed(feet.offset(-LAVA_FOOTHOLD_SCAN, -2, -LAVA_FOOTHOLD_SCAN), feet.offset(LAVA_FOOTHOLD_SCAN, 2, LAVA_FOOTHOLD_SCAN))) {
			double d = b.distSqr(feet);
			if (d >= bestD || !HazardScan.standable(mc.level, b) || !Hazards.burnFoothold(burning, b.getX(), b.getY(), b.getZ())) continue;
			best = b.immutable();
			bestD = d;
		}
		if (best != null) path(new GoalBlock(best));
		else path(new GoalRunAway(Hazards.BURN_FOOTHOLD, lavaEscapeTargets(mc, LAVA_SCAN_RADIUS, LAVA_MAX_COLUMNS)));
	}

	/** 收集周圍岩漿的水平座標(依 (x,z) 去重並取最近的 maxColumns 柱)，避免 GoalRunAway 在大岩漿海重複掃描同柱或過多格。 */
	private BlockPos[] lavaEscapeTargets(Minecraft mc, int radius, int maxColumns) {
		BlockPos f = mc.player.blockPosition();
		Map<Long, BlockPos> byColumn = new HashMap<>();
		for (BlockPos b : BlockPos.betweenClosed(f.offset(-radius, -1, -radius), f.offset(radius, 1, radius))) {
			if (!HazardScan.burns(mc.level.getBlockState(b))) continue;
			long key = (((long) b.getX()) << 32) ^ (b.getZ() & 0xffffffffL);
			byColumn.putIfAbsent(key, new BlockPos(b.getX(), f.getY(), b.getZ()));
		}
		if (byColumn.isEmpty()) return new BlockPos[]{f};
		List<BlockPos> cols = new ArrayList<>(byColumn.values());
		cols.sort(java.util.Comparator.comparingDouble(pos -> pos.distSqr(f)));
		if (cols.size() > maxColumns) cols = cols.subList(0, maxColumns);
		return cols.toArray(new BlockPos[0]);
	}

	private void actLavaAvoid(Minecraft mc) {
		LocalPlayer p = mc.player;
		boolean inLava = p.isInLava();
		mc.options.keyJump.setDown(inLava);
		boolean busy = Bari.busy();
		if (busy) {
			lavaIdleTicks = 0;
			if (lavaProgressPos == null || p.position().distanceToSqr(lavaProgressPos) > 0.25) {
				lavaProgressPos = p.position();
				lavaStallTicks = 0;
			} else {
				lavaStallTicks++;
			}
		} else {
			lavaIdleTicks++;
		}
		boolean lavaAdjacent = burnTouches(mc);
		switch (CombatPolicy.lavaAvoidAction(inLava, lavaAdjacent, busy, lavaIdleTicks, lavaStallTicks, lavaReplans)) {
			case WAIT -> {
			}
			case REPLAN -> {
				if (busy) Bari.stopAll();
				lavaIdleTicks = 0;
				lavaStallTicks = 0;
				lavaProgressPos = p.position();
				lavaReplans++;
				planLavaAvoid(mc);
			}
			case MOVED_CLEAR -> end(mc, "moved_clear");
			case NO_PATH -> end(mc, "no_path");
		}
	}

	private void startUnstuckRunAway(LocalPlayer p) {
		unstuckRunAwayAt = activeTicks;
		path(new GoalRunAway(3, unstuckStart != null ? unstuckStart : p.blockPosition()));
	}

	/**
	 * 撤退(R3)：RUN 跑開，怪物追上來就重新規劃(M14：每 2 秒一次，有怪物貼到 4 格內時半秒一次)；
	 * 4 格內沒有近戰怪而且有箭要擋時，停下舉盾擋完再跑。16 格內沒有看得到自己的威脅就進 RECOVER：
	 * 停下吃東西回血；有威脅走進 12 格就回到 RUN。
	 */
	private void retreat(Minecraft mc) {
		LocalPlayer p = mc.player;
		// 跑到一半才發現跑不掉(終界使者盯上、快的近戰怪追到 8 格內)：不再背對牠跑，交給自衛原地打、邊打邊吃(ARCHITECTURE §5.2、R45)
		if (SurvivalScan.cannotOutrun(mc, agent)) {
			end(mc, "cannot_outrun");
			return;
		}
		// 撤退時飛進攻擊距離的火球、風彈、子彈也先打掉(S9.1b)
		String deflected = blockagent.game.combat.Deflect.tryHit(mc);
		if (deflected != null) {
			Bari.stopAll();
			agent.log.log(ActionLog.Source.reflex, "retreat_deflect", deflected);
			return;
		}
		// 撤退途中遇到正在膨脹的苦力怕：比擋箭與一般逃跑更急迫，來得及就遠離牠、來不及就面向牠舉盾擋爆。
		Creeper swelling = Combat.nearestSwellingCreeper(mc);
		if (swelling != null) {
			stopEating(mc);
			retreatDodge.release(mc);
			retreatPhase = RetreatPhase.RUN;
			retreatPlannedAt = -1000;
			if (ShieldGuard.hasShield(p) && swelling.distanceTo(p) < Combat.CREEPER_SHIELD_DIST
				&& swelling.getSwelling(1f) > Combat.CREEPER_SHIELD_SWELL) {
				Bari.stopAll();
				Moves.lookAt(p, swelling.getBoundingBox().getCenter());
				ShieldGuard.raise(mc);
			} else {
				ShieldGuard.lower(mc);
				if (!Bari.busy() || activeTicks % 5 == 0) {
					path(new GoalRunAway(Math.ceil(Combat.explosionRange(swelling)) + 2, swelling.blockPosition()));
				}
			}
			return;
		}
		boolean hard = Combat.hardDifficulty(p);
		boolean unsafe = hard && hardRecoveryUnsafe(mc, retreatPhase == RetreatPhase.RUN);
		if (hard) retreatClearTicks = CombatPolicy.hardRecoveryClearTicks(retreatClearTicks, unsafe);
		boolean meleeClose = false;
		for (Entity e : hostiles(mc, hard ? 6 : 4)) meleeClose |= Threats.kind(e, false, p, agent.observation.attacker(mc)) != ThreatKind.RANGED;
		retreatDodge.release(mc);
		boolean guarding = retreatGuard.update(mc, agent.tick());
		// 箭閃得開就邊跑邊側移閃開，不停下來舉盾(停下來近戰怪會追上、其他射手接著射；S9.1b)
		if (guarding && retreatGuard.dodgeable() && retreatDodge.tryDodge(mc, agent)) {
			stopEating(mc);
			retreatPhase = RetreatPhase.RUN;
			Bari.stopAll();
			retreatPlannedAt = -1000;
			if (agent.tick() - lastRetreatDodgeLog >= 20) {
				lastRetreatDodgeLog = agent.tick();
				agent.log.log(ActionLog.Source.reflex, "retreat_dodge", retreatGuard.source());
			}
			return;
		}
		if (!meleeClose && guarding
			&& ShieldGuard.canSafelyStop(mc, agent.observation.attacker(mc), retreatGuard.faceAt())) {
			stopEating(mc);
			retreatPhase = RetreatPhase.RUN;
			Bari.stopAll();
			if (retreatGuard.faceAt() != null) Moves.lookAt(p, retreatGuard.faceAt());
			ShieldGuard.raise(mc);
			retreatPlannedAt = -1000;
			return;
		}
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND) ShieldGuard.lower(mc);
		if (retreatPhase == RetreatPhase.RUN) {
			if (hard ? CombatPolicy.canRecoverOnHard(retreatClearTicks)
				: CombatPolicy.shouldEnterRetreatRecover(visibleThreats(mc, 16) + longRangeShooters(mc).size(),
					visibleRangedThreats(mc, RECOVER_ENTER_RANGED_RANGE), hostiles(mc, 6).size())) {
				retreatPhase = RetreatPhase.RECOVER;
				recoverSince = activeTicks;
				Bari.stopAll();
				agent.log.log(ActionLog.Source.reflex, "retreat_recover", "hp=" + Math.round(p.getHealth()) + " food=" + p.getFoodData().getFoodLevel());
				return;
			}
			boolean close = !hostiles(mc, hard ? 6 : 4).isEmpty();
			boolean idle = !Bari.busy() && activeTicks - retreatPlannedAt >= RETREAT_IDLE_REPLAN_TICKS;
			if (idle || activeTicks - retreatPlannedAt >= (close ? 10 : 40)) planRetreat(mc);
			return;
		}
		// RECOVER
		if (hard ? unsafe : CombatPolicy.shouldLeaveRetreatRecover(visibleThreats(mc, 12) + longRangeShooters(mc).size(),
			visibleRangedThreats(mc, RECOVER_LEAVE_RANGED_RANGE), hostiles(mc, 4).size())) {
			stopEating(mc);
			retreatPhase = RetreatPhase.RUN;
			planRetreat(mc);
			return;
		}
		if (eatingFood != null) {
			if (p.isUsingItem() && p.getUseItem().is(eatingFood)) {
				UseKey.holdOff(mc);
				return;
			}
			stopEating(mc);
		}
		eatingFood = SurvivalScan.pickFood(mc, agent);
		if (eatingFood == null) return;
		eatStartCount = Inv.count(p, eatingFood);
		if (Inv.selectInHand(mc, s -> s.getItem() == eatingFood)) UseKey.startEating(mc);
		else eatingFood = null;
	}

	private void stopEating(Minecraft mc) {
		if (eatingFood == null) return;
		UseKey.release(mc);
		eatingFood = null;
	}

	private boolean hardRecoveryUnsafe(Minecraft mc, boolean entering) {
		LocalPlayer player = mc.player;
		if (player.hurtTime > 0 || ShieldGuard.incomingProjectile(mc) || !longRangeShooters(mc).isEmpty()) return true;
		// 先跑出追兵射程才停下，避免追兵剛跨出去就馬上跟進、一直打斷進食。
		double scan = entering ? HARD_RECOVER_START_RANGE : HARD_RECOVER_VISIBLE_RANGE;
		double close = entering ? HARD_RECOVER_START_RANGE : HARD_RECOVER_CLOSE_RANGE;
		for (Entity threat : hostiles(mc, scan)) {
			double distance = player.distanceTo(threat);
			if (distance <= close || (distance <= scan && player.hasLineOfSight(threat))) return true;
		}
		return false;
	}

	/** 這麼多格內看得到自己的威脅數量。 */
	private int visibleThreats(Minecraft mc, double r) {
		int n = 0;
		for (Entity e : hostiles(mc, r)) if (e.distanceTo(mc.player) <= r && mc.player.hasLineOfSight(e)) n++;
		return n;
	}

	/**
	 * 16 格外、但還在牠射程內看得到自己而且正在攻擊(或打過自己)的怪：地獄幽靈、烈焰使者、旋風人、界伏蚌。
	 * 撤退要躲牠們，回血也要等牠們看不到自己。
	 */
	private List<Entity> longRangeShooters(Minecraft mc) {
		LocalPlayer p = mc.player;
		Entity attacker = agent.observation.attacker(mc);
		List<Entity> out = new ArrayList<>();
		for (Entity e : mc.level.getEntities(p, p.getBoundingBox().inflate(Threats.MAX_RANGE),
			e -> e instanceof net.minecraft.world.entity.monster.Enemy && e.isAlive() && Threats.attackRange(e) > Combat.TRIGGER_RANGE)) {
			double d = e.distanceTo(p);
			if (d > Combat.TRIGGER_RANGE && d <= Threats.attackRange(e) && (e == attacker || Threats.angry(e)) && p.hasLineOfSight(e)) out.add(e);
		}
		return out;
	}

	/** 這麼多格內看得到自己的遠程威脅數量(骷髏在 13–16 格就能射，撤退觸發不能漏掉)。 */
	private int visibleRangedThreats(Minecraft mc, double r) {
		int n = 0;
		for (Entity e : hostiles(mc, r)) {
			if (e.distanceTo(mc.player) <= r && Threats.kind(e, false, mc.player, agent.observation.attacker(mc)) == ThreatKind.RANGED && mc.player.hasLineOfSight(e)) n++;
		}
		return n;
	}

	private void end(Minecraft mc, String how) {
		Kind k = active;
		if (k == null) return;
		active = null;
		Bari.applySettings();
		if (k == Kind.EAT || (k == Kind.RETREAT && eatingFood != null)) {
			UseKey.release(mc);
		}
		if (k == Kind.RETREAT && mc.player != null && mc.gameMode != null) ShieldGuard.lower(mc);
		if (k == Kind.RETREAT) retreatDodge.release(mc);
		if (k == Kind.UNSTUCK && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
		unstuckShore.stop(mc);
		unstuckStart = null;
		unstuckFront = null;
		unstuckRunAwayAt = -1;
		unstuckOriginPos = null;
		unstuckFromWater = false;
		if (k == Kind.SELF_DEFENSE && combat != null && combat.target() != null && combat.target().isAlive()) {
			defenseCooldown.put(combat.target().getId(), agent.tick(), DEFENSE_COOLDOWN_TICKS, how.startsWith("preempted_by_"));
			// 打不贏而拉開距離：一起追來的也冷卻，不然換另一隻馬上又觸發(遊戲測試：2 隻殭屍輪流觸發)。
			// 脫身要甩到 18 格外才收手，所以範圍要比 16 格大
			if (combat.outmatched() && mc.player != null) {
				for (Entity e : hostiles(mc, 32)) {
					defenseCooldown.put(e.getId(), agent.tick(), DEFENSE_COOLDOWN_TICKS, how.startsWith("preempted_by_"));
				}
			}
		}
		// 脫身或撤退後記住剛才那群怪的位置：之後回家的路線看不到牠們也會繞開(S9.1b)
		boolean fled = (k == Kind.SELF_DEFENSE && combat != null && combat.outmatched()) || k == Kind.RETREAT;
		if (fled && mc.player != null && mc.level != null) {
			Entity attacker = agent.observation.attacker(mc);
			agent.danger.remember(mc, attacker, 32, agent.tick());
			// 任務恢復時立刻起算第一段路，先發布剛記下的避怪範圍。
			agent.danger.refresh(mc, attacker, agent.tick());
		}
		eatingFood = null;
		String action = describeAction(k);
		if (k == Kind.SELF_DEFENSE) {
			if (combat != null) {
				defenseTactics = combat.summary();
				combat.release(mc, how);
			}
			stopDefenseLootMoving();
			if (defenseTactics != null) action += " tactics=" + defenseTactics;
			if (!defensePicked.isEmpty()) action += " picked=" + blockagent.mcp.Kv.counts(defensePicked);
			resetDefenseLoot();
		}
		combat = null;
		pendingThreat = null;
		if (k != Kind.SELF_DEFENSE && k != Kind.EAT) {
			try {
				Bari.stopAll();
			} catch (RuntimeException ignored) {
				// 斷線或離開世界時 Baritone 可能不可用
			}
		}
		Moves.releaseMovement(mc);
		String text = "reflex=" + k.id() + " kind=" + k.type + " trigger=" + blockagent.mcp.Kv.quote(String.valueOf(activeReason))
			+ " action=" + action + " result=" + how;
		boolean cancelTask = k.cancelsTask;
		if (k == Kind.LAVA_AVOID && (how.equals("no_path") || how.startsWith("gave_up"))) {
			lavaQuietUntil = agent.tick() + CombatPolicy.LAVA_QUIET_TICKS;
			text += " | hint=no path far from lava; move away with goto/dig_tunnel or place a block over the lava";
		}
		if (k == Kind.FALL && how.startsWith("gave_up") && suspendedTask) {
			agent.tasks.interrupt("fall (could not confirm a safe landing)");
			suspendedTask = false;
			cancelTask = true;
		}
		if (k == Kind.RETREAT) {
			CombatPolicy.RetreatOutcome outcome = CombatPolicy.retreatOutcome(how, retreatCount);
			text += " phase=" + (retreatPhase == null ? "run" : retreatPhase.name().toLowerCase(Locale.ROOT)) + " retreats=" + retreatCount;
			if (outcome != CombatPolicy.RetreatOutcome.RESUME) {
				suspendedTask = false;
				String why = outcome == CombatPolicy.RetreatOutcome.CANCEL_REPEAT ? "retreated twice during this task; the area is too dangerous"
					: "could not heal (no food and hunger too low to regenerate)";
				if (interruptedTask != null) agent.tasks.interrupt("retreat (" + why + ")");
				cancelTask = true;
				text += " outcome=" + (outcome == CombatPolicy.RetreatOutcome.CANCEL_REPEAT ? "retreated_twice" : "cannot_heal")
					+ " | hint=" + (outcome == CombatPolicy.RetreatOutcome.CANCEL_REPEAT ? "go home, sleep, or wall yourself in before going on"
					: "find food or shelter; hp will not come back on its own");
			}
			if (how.equals("cannot_heal") || how.startsWith("gave_up")) {
				retreatQuietFrom = agent.tick();
				retreatQuietUntil = agent.tick() + RETREAT_QUIET_TICKS;
			}
			retreatPhase = null;
		}
		if (interruptedTask != null) {
			text += (cancelTask ? " task_cancelled=" : " task_resumed=") + blockagent.mcp.Kv.quote(interruptedTask);
		}
		if (k == Kind.UNSTUCK) {
			if (UNSTUCK_NO_SHORE_ROUTE.equals(how)) {
				unstuckAttempts = 0;
				unstuckProgressCount = 0;
				suspendedTask = false;
				agent.tasks.interrupt(ErrorCode.PATH_BLOCKED, ShoreExit.NO_ROUTE_REASON, ShoreExit.NO_ROUTE_HINT);
				text += " task_failed=true | hint=" + ShoreExit.NO_ROUTE_HINT;
			} else if (StuckPolicy.shouldCancelAfterUnstuck(how, unstuckAttempts)) {
				unstuckAttempts = 0;
				unstuckProgressCount = 0;
				if (suspendedTask) {
					agent.tasks.resume();
					suspendedTask = false;
				}
				agent.tasks.interrupt(ErrorCode.PATH_BLOCKED, "unstuck (failed " + StuckPolicy.MAX_ATTEMPTS + " times)");
				text += " unstuck_failed=" + StuckPolicy.MAX_ATTEMPTS + " task_failed=true";
			}
			history.clear();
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
		unstuckShore.stop(mc);
		unstuckStart = null;
		unstuckFront = null;
		unstuckRunAwayAt = -1;
		unstuckOriginPos = null;
		unstuckFromWater = false;
		suspendedTask = false;
		if (combat != null) combat.release(mc, "paused");
		stopDefenseLootMoving();
		resetDefenseLoot();
		combat = null;
		pendingThreat = null;
		eatingFood = null;
		retreatPhase = null;
		retreatTask = null;
		retreatCount = 0;
		retreatQuietUntil = Long.MIN_VALUE;
		lavaIdleTicks = 0;
		lavaStallTicks = 0;
		lavaReplans = 0;
		lavaProgressPos = null;
		lavaQuietUntil = Long.MIN_VALUE;
		preparedFor.clear();
		history.clear();
		defenseCooldown.clear();
		unstuckAttempts = 0;
		unstuckProgressCount = 0;
		if (mc.options != null) {
			mc.options.keyJump.setDown(false);
			mc.options.keyUse.setDown(false);
		}
	}
}
