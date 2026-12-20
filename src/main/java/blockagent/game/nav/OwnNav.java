package blockagent.game.nav;

import blockagent.core.body.Channel;
import blockagent.core.body.Claims;
import blockagent.core.body.Preempted;
import blockagent.core.nav.ActionRules;
import blockagent.core.nav.Cell;
import blockagent.core.nav.DoorClosing;
import blockagent.core.nav.Goal;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.NavGrid;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.core.nav.PathStep;
import blockagent.core.nav.PathValidator;
import blockagent.core.nav.RoadFill;
import blockagent.core.nav.RouteSearch;
import blockagent.core.nav.SearchConfig;
import blockagent.core.nav.SearchResult;
import blockagent.core.nav.SegmentTracker;
import blockagent.core.nav.WalkReach;
import blockagent.core.result.Kv;
import blockagent.core.result.Outcome;
import blockagent.core.world.Hazards;
import blockagent.game.ActionLog;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.act.Body;
import blockagent.game.act.Confirm;
import blockagent.game.act.Hands;
import blockagent.game.act.Moves;
import blockagent.game.act.UseBlock;
import blockagent.game.scan.Reach;
import blockagent.game.scan.Sense;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * BlockAgent 自寫尋路器({@link Nav} 實作)：
 * 單執行緒 client-tick 分次推進正向 A*({@link RouteSearch}、{@link Pathfinder})，經 {@link NavWindow} 讀取凍結世界快照，
 * 採用前以 {@link PathValidator} 依序重查每一步，並由 {@link StepDriver} 透過 {@link Body}、{@link Hands}
 * 與 {@code game/act} 執行。
 */
public final class OwnNav implements Nav {
	/** 反射與戰鬥使用的較小搜尋總預算(節點數；每 tick 500 節點，最多 3 tick 即出結果)。 */
	static final int REFLEX_TOTAL_BUDGET = 1_500;
	/** 反射與戰鬥每 tick 節點配額。 */
	static final int REFLEX_PER_TICK_QUOTA = SearchConfig.DEFAULT_PER_TICK_QUOTA;
	/** 路徑前方即時方塊變更與成本重查的前瞻步數。 */
	private static final int LOOKAHEAD_STEPS = 12;
	/** 比較危險倍數時的浮點誤差容許值。 */
	private static final double DANGER_EPS = 1e-6;
	/** 偏離路徑重算的水平距離門檻(格)。 */
	private static final double OFF_PATH_HORIZONTAL = 2.6;
	/** 實體阻擋重試次數上限(超過即回報執行受阻)。 */
	private static final int MAX_ENTITY_RETRIES = 2;
	/** 實體阻擋時對該格施加的當趟短暫懲罰(tick；相當於多走約 9 格，足以引導繞開擋路實體)。 */
	private static final double ENTITY_TRANSIENT_PENALTY = 40.0;
	/**
	 * 連續重算而中間沒有走完任何一步的次數上限，超過就以路徑失效結案
	 * (設計取捨：方塊反覆變化、一直被推離路線或規劃與執行對同一步看法不一致時，不能無止盡重算；
	 * 8 次重算以每次搜尋幾個 tick 計約 1–2 秒)。
	 */
	private static final int MAX_CONSECUTIVE_REPLANS = 8;
	/** 移動目標快速重算時合併搜尋紀錄的間隔(tick)。 */
	private static final int LOG_COALESCE_INTERVAL = 20;
	/** 判定站立格的高度偏移(耕地/土徑頂高 0.9375，加 0.1251 落進上方空氣格；半磚/地毯 &lt;= 0.5 留在原格)。 */
	private static final double FEET_OFFSET = 0.1251;
	/**
	 * 因為怪物的威脅圈(低於灼傷倍數)移到路上而重算之後，至少再走完這麼多步才為同一類原因重算
	 * (設計取捨：追兵一直在動，每次都重算會每秒打斷衝刺；衝刺每步約 3.6 tick，8 步約 1.5 秒。
	 * 未驗證：沒有留下量測紀錄，放大會更晚避開新靠近的怪，縮小會更常停下來重算)。
	 */
	private static final int THREAT_REPLAN_MIN_STEPS = 8;
	/**
	 * 目標在搜尋途中或走路途中換過時，舊的路線還值不值得走：走完它之後離新目標的距離，至多是現在的一半
	 * (設計取捨：追會動的對象時對象只挪了幾格，舊路線照走；對象換了方向或換了一個，就丟掉重算)。
	 */
	private static final int STALE_ROUTE_GAIN = 2;
	/**
	 * 算出來的結果對換過的目標沒有用時，最多替現在的目標重搜幾次
	 * (設計取捨：第一次重搜給換過的目標一個機會；重搜途中目標又換、結果又沒有用時，再替最新的目標搜最後一次，
	 * 免得最新的目標一次都沒搜過就放棄。最後這一次途中目標再換、結果仍然沒有用才結案：沒有路線照搜尋結果，
	 * 有路線以 {@code PATH_INVALIDATED} 拒絕。既不往錯方向走，也不會因為目標一直在動而無止盡重搜)。
	 */
	private static final int MAX_STALE_RESTARTS = 2;
	/**
	 * 人被關住的判定：不挖不放走得到的落腳格不到這麼多格就走完了
	 * (設計取捨：取搜尋一個 tick 的節點配額，判定本身不會比平常一個 tick 的搜尋慢；
	 * 比這大的地方算是還有地方可走，不放行徒手慢挖)。
	 */
	private static final int WALLED_IN_CELLS = SearchConfig.DEFAULT_PER_TICK_QUOTA;

	private final Supplier<PathPolicy> policySource;
	private final BooleanSupplier userLookingSource;
	private final LongSupplier clock;
	private final Claims claims;
	private final Body body;
	private final Hands hands;
	private final RuleGuard guard;
	private final OwnershipTracker tracker;
	private final ActionLog log;
	private final Predicate<BlockPos> plannedCell;
	private final Consumer<Minecraft> beforePath;
	private final NavTrace trace;
	private final Map<MoveKind, StepDriver> drivers;

	private volatile PathPolicy activePolicy;
	private boolean freeLookFlag;
	private Goal activeGoal;
	private Object activeHolder;
	private long activeVersion;
	private boolean taskOwned;
	/** 這次下達的目標是不是同一個任務接著上一個還沒結案的目標下的({@link #prepareGoal} 記下，{@link #go} 讀一次)。 */
	private boolean followUp;
	private long tripSeq;
	private long currentTripId;
	private long tripStartClock;
	private int tripReplanTotal;
	private int routesAdopted;
	private NavOutcome terminalOutcome;

	// 搜尋工作階段
	private RouteSearch searchSession;
	/** 進行中(或剛算完)的搜尋是替哪個目標算的；目標在搜尋途中換過時跟 {@link #activeGoal} 不同。 */
	private Goal searchGoal;
	/** 這一趟替換過的目標重搜了幾次。 */
	private int staleRestarts;
	/** 這一趟已經確認人被關住，沒有對的工具也照挖(見 {@link CellClassifier#snapshotTools})。 */
	private boolean slowDigAllowed;
	/** 這一趟驗證回程還能用幾個節點(先安全靠近時用，整趟共用)。 */
	private int returnBudgetLeft = SearchConfig.DEFAULT_RETURN_BUDGET;
	/** 最近一次搜尋裡各種搜尋各做了多少。 */
	private RouteSearch.Tally lastTally;
	/** 這次搜尋從哪個 tick 開始算；最近一次搜尋算了幾個 tick 才有結果。 */
	private long searchBeganClock;
	private long lastSearchTook;
	/**
	 * 量開路排路花多久的時鐘(奈秒，牆上時間)：開路({@link Goal.Road})在 {@link RouteSearch#start} 裡就在遊戲主執行緒上同步排完，
	 * tick 數量不出它卡住遊戲多久。
	 */
	private LongSupplier wallNanos = System::nanoTime;
	/** 最近一次開路排路花的毫秒數(記在 {@code nav_search} 的 {@code plan_ms})；不是開路是 -1。 */
	private long lastRoadPlanMillis = -1;
	/** 併在一起沒有單獨記錄的搜尋裡，等最久的那一次等了幾個 tick。 */
	private long coalescedSlowest;
	private NavWindow searchWindow;
	private int searchStartX, searchStartY, searchStartZ;
	private PathRules searchRules;
	private int searchScaffold;
	private SearchConfig searchConfig;
	private int lastExpandedNodes;
	private int lastSearchPhase;
	private long lastSearchLogClock = Long.MIN_VALUE / 2;
	private int coalescedSearchCount;

	// 執行中的路徑
	private List<PathStep> route = List.of();
	private NavWindow routeWindow;
	private int stepIndex;
	private int stepAge;
	private boolean pendingCancel;
	private boolean pendingReplan;
	private int entityBlockCount;
	private int consecutiveReplans;
	/** 上次因為危險成本上升而重算之後走完了幾步。 */
	private int stepsAfterThreatReplan = THREAT_REPLAN_MIN_STEPS;
	/** 上一次採用前重查沒過的那一步；重搜之後還是卡在同一步就不再重搜。 */
	private PathStep lastRejectedStep;
	private final SegmentTracker segments = new SegmentTracker();
	private final Map<Long, Double> transientPenalties = new HashMap<>();
	private StepDriver activeDriver;
	/**
	 * 這一趟自己從關著點開、還沒關回去的門(門的下半格或柵欄門)，穿過後照 {@link DoorClosing} 回頭關上。
	 * 同一趟重算路線、換目標都留著；換一趟、停下或結案時清掉。
	 */
	private final List<OpenedDoor> openedDoors = new ArrayList<>();
	/** 正在關的門與關門動作；不是 null 表示已經停下來點門，在等伺服器回報。 */
	private UseBlock closing;
	private OpenedDoor closingAt;
	/** 持有者已經判定到了({@link #arrive})：不再往目標走，關完剛穿過的門就結案。 */
	private boolean holderArrived;

	/** 記下的門：位置與點開時的方塊(換成別的方塊就不是同一扇)。 */
	private record OpenedDoor(BlockPos pos, Block block) {
	}

	public OwnNav(Supplier<PathPolicy> policySource, BooleanSupplier userLookingSource, LongSupplier clock,
				  Claims claims, Body body, Hands hands, RuleGuard guard, OwnershipTracker tracker,
				  ActionLog log, Predicate<BlockPos> plannedCell, Consumer<Minecraft> beforePath, NavTrace trace) {
		this(policySource, userLookingSource, clock, claims, body, hands, guard, tracker,
			log, plannedCell, beforePath, trace, defaultDrivers());
	}

	/**
	 * 每種動作的正式驅動。開路時不放方塊的動作也可能帶著路面兩側要放的格子，都包上 {@link RoadDriver#around}；
	 * 自己就要放方塊的動作(墊高、搭橋、補缺口)不會帶兩側(搜尋不排)。
	 */
	static Map<MoveKind, StepDriver> defaultDrivers() {
		Map<MoveKind, StepDriver> map = new EnumMap<>(WalkDrivers.drivers());
		map.putAll(WaterClimbDrivers.drivers());
		map.putAll(DigDrivers.drivers());
		map.putAll(IronDoorDriver.drivers());
		map.replaceAll((kind, driver) -> RoadDriver.around(driver));
		map.putAll(PlaceDrivers.drivers());
		map.put(MoveKind.PAVE, RoadDriver.pave());
		return map;
	}

	public OwnNav(Supplier<PathPolicy> policySource, BooleanSupplier userLookingSource, LongSupplier clock,
				  Claims claims, Body body, Hands hands, RuleGuard guard, OwnershipTracker tracker,
				  ActionLog log, Predicate<BlockPos> plannedCell, Consumer<Minecraft> beforePath,
				  NavTrace trace, Map<MoveKind, StepDriver> drivers) {
		this.policySource = policySource;
		this.userLookingSource = userLookingSource;
		this.clock = clock;
		this.claims = claims;
		this.body = body;
		this.hands = hands;
		this.guard = guard;
		this.tracker = tracker;
		this.log = log;
		this.plannedCell = plannedCell == null ? _ -> false : plannedCell;
		this.beforePath = beforePath == null ? _ -> {} : beforePath;
		this.trace = trace == null ? new NavTrace(null) : trace;
		this.drivers = new EnumMap<>(drivers);
	}

	@Override
	public void prepareGoal(Object holder, long goalVersion, boolean taskOwned) {
		boolean sameHolder = holder != null && holder == activeHolder && activeGoal != null;
		this.followUp = sameHolder && this.taskOwned && taskOwned;
		this.activeHolder = holder;
		this.activeVersion = goalVersion;
		this.taskOwned = taskOwned;
		if (!sameHolder) {
			forgetDoors();
			this.currentTripId = ++tripSeq;
			this.tripStartClock = clock.getAsLong();
			this.tripReplanTotal = 0;
			this.coalescedSearchCount = 0;
		}
	}

	@Override
	public void go(Goal goal) {
		if (goal == null) {
			stop();
			return;
		}
		sync();
		holderArrived = false;
		Minecraft mc = Minecraft.getInstance();
		boolean follows = followUp;
		followUp = false;
		if (follows && keepsCurrentPlan(mc, goal)) {
			activeGoal = goal;
			return;
		}
		resetDriver(mc);
		terminalOutcome = null;
		pendingCancel = false;
		pendingReplan = false;
		entityBlockCount = 0;
		consecutiveReplans = 0;
		lastRejectedStep = null;
		staleRestarts = 0;
		slowDigAllowed = false;
		stepsAfterThreatReplan = THREAT_REPLAN_MIN_STEPS;
		transientPenalties.clear();
		segments.reset();
		returnBudgetLeft = SearchConfig.DEFAULT_RETURN_BUDGET;
		route = List.of();
		routeWindow = null;
		stepIndex = 0;
		stepAge = 0;
		searchSession = null;
		searchWindow = null;
		activeGoal = goal;
		if (currentTripId == 0) {
			currentTripId = ++tripSeq;
			tripStartClock = clock.getAsLong();
		}

		if (mc != null && mc.player != null && mc.level != null) {
			if (atGoal(mc, goal)) {
				conclude(mc, NavOutcome.arrived(activeVersion, 0, 1), false);
				return;
			}
			beforePath.accept(mc);
			beginSearch(mc);
		}
	}

	/**
	 * 同一個任務接著下達的目標(追會動的對象)要不要沿用手上的搜尋或路線，而不是從頭算。
	 * 搜尋還沒算完且原搜尋目標仍朝著新目標時才沿用：避免目標只移動一兩格時搜得慢永遠算不完，
	 * 同時在目標大幅換方向時立刻捨棄無關的舊搜尋；算完仍會以 {@link #staleAndUseless} 複查結果對新目標有沒有用。
	 * 正在走的路線，算它花的時間不比重設目標的最短間隔({@link Walk#REPATH_TICKS})短、
	 * 終點又還朝著新目標時沿用，走完再從那裡接著算；算得快的照舊每次重算。
	 * 反射與戰鬥不沿用：它們同一個持有者會從靠近改成逃開，要立刻照新目標算。
	 */
	private boolean keepsCurrentPlan(Minecraft mc, Goal goal) {
		if (activeGoal == null || pendingCancel || mc == null || mc.player == null || mc.level == null) return false;
		if (searchSession != null) return stillRelevant(mc, searchGoal, goal);
		if (!hasRoute() || lastSearchTook < Walk.REPATH_TICKS) return false;
		PathStep last = route.get(route.size() - 1);
		return leadsToward(mc, goal, last.toX(), last.toY(), last.toZ());
	}

	/** 進行中搜尋的原本目標 {@code oldGoal} 對新目標 {@code newGoal} 還有沒有方向相關性。 */
	private static boolean stillRelevant(Minecraft mc, Goal oldGoal, Goal newGoal) {
		if (oldGoal == null || oldGoal.equals(newGoal)) return true;
		return switch (oldGoal) {
			case Goal.Block b -> leadsToward(mc, newGoal, b.x(), b.y(), b.z());
			case Goal.Near n -> leadsToward(mc, newGoal, n.x(), n.y(), n.z());
			case Goal.Beside b -> leadsToward(mc, newGoal, b.x(), b.y(), b.z());
			case Goal.Column c -> leadsToward(mc, newGoal, c.x(), feet(mc).getY(), c.z());
			case Goal.NearColumn c -> leadsToward(mc, newGoal, c.x(), feet(mc).getY(), c.z());
			case Goal.Landing l -> leadsToward(mc, newGoal, l.x(), l.layerY(), l.z());
			case Goal.Within w -> stillRelevant(mc, w.goal(), newGoal);
			case Goal.Road r -> leadsToward(mc, newGoal, r.toX(), r.toY() == null ? feet(mc).getY() : r.toY(), r.toZ());
			case Goal.AnyOf _, Goal.Away _ -> true;
		};
	}

	/** 走到 (x, y, z) 對 {@code goal} 還有沒有用：到得了，或把現在離它的距離至少砍到 1/{@link #STALE_ROUTE_GAIN}。 */
	private static boolean leadsToward(Minecraft mc, Goal goal, int x, int y, int z) {
		if (goal.reached(x, y, z)) return true;
		BlockPos f = feet(mc);
		return goal.distance(x, y, z) * STALE_ROUTE_GAIN <= goal.distance(f.getX(), f.getY(), f.getZ());
	}

	/** 搜尋途中目標換過，而且算出來的結果對現在的目標沒有用：沒有路線，或路線的終點不朝著現在的目標。 */
	private boolean staleAndUseless(Minecraft mc, SearchResult res) {
		if (searchGoal == null || searchGoal.equals(activeGoal)) return false;
		if (res.steps().isEmpty()) return true;
		PathStep last = res.steps().get(res.steps().size() - 1);
		return !leadsToward(mc, activeGoal, last.toX(), last.toY(), last.toZ());
	}

	@Override
	public void stop() {
		Minecraft mc = Minecraft.getInstance();
		searchSession = null;
		searchWindow = null;
		activeGoal = null;
		pendingReplan = false;
		forgetDoors();
		if (hasRoute() && !canReroute()) {
			// 半空中或墜落途中不能立刻中斷：保留當前一步直到落地才完全停下
			pendingCancel = true;
			return;
		}
		clearRouteState(mc);
		pendingCancel = false;
	}

	@Override
	public State state() {
		Activity act = hasRoute() ? Activity.WALKING
			: (activeGoal != null || searchSession != null ? Activity.SEARCHING : Activity.IDLE);
		return new State(act, terminalOutcome);
	}

	private boolean busy() {
		return activeGoal != null || hasRoute() || searchSession != null;
	}

	private boolean hasRoute() {
		return !route.isEmpty() && stepIndex < route.size();
	}

	@Override
	public BlockPos routeEnd() {
		if (!hasRoute()) return null;
		PathStep last = route.get(route.size() - 1);
		return new BlockPos(last.toX(), last.toY(), last.toZ());
	}

	@Override
	public List<BlockPos> routeAhead(int steps) {
		if (!hasRoute() || steps <= 0) return List.of();
		int limit = Math.min(route.size(), stepIndex + steps);
		List<BlockPos> out = new ArrayList<>(limit - stepIndex);
		for (int i = stepIndex; i < limit; i++) {
			PathStep s = route.get(i);
			out.add(new BlockPos(s.toX(), s.toY(), s.toZ()));
		}
		return out;
	}

	@Override
	public boolean canReroute() {
		if (!hasRoute()) return false;
		PathStep step = route.get(stepIndex);
		StepDriver drv = drivers.get(step.kind());
		if (drv == null) return step.safeToCancel();
		return drv.canReroute(driverContext(Minecraft.getInstance()), step);
	}

	@Override
	public boolean handsFree(int steps) {
		if (!hasRoute()) return false;
		int limit = Math.min(route.size(), stepIndex + Math.max(1, steps));
		for (int i = stepIndex; i < limit; i++) {
			PathStep s = route.get(i);
			if (s.handsNeeded() || s.kind().requiresBreak() || s.kind().requiresPlace()) return false;
		}
		return true;
	}

	@Override
	public boolean cancel() {
		if (!hasRoute()) {
			searchSession = null;
			searchWindow = null;
			return true;
		}
		if (!canReroute()) {
			pendingReplan = true;
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		clearRouteState(mc);
		if (activeGoal != null && mc != null && mc.player != null && mc.level != null) {
			beginSearch(mc);
		}
		return true;
	}

	@Override
	public BlockPos feet() {
		return feet(Minecraft.getInstance());
	}

	@Override
	public boolean reached(Goal goal) {
		Minecraft mc = Minecraft.getInstance();
		return mc.player != null && mc.level != null && atGoal(mc, goal) && !hasUnconfirmedStepChange() && !hasStepPlacementLeft(mc);
	}

	/**
	 * 站位所在的格子，與尋路節點的定義({@link ActionRules#standSurfaceY})一致：
	 * 踩在低地板上算在低地板那一格；踩在頂面高於半格的方塊上(床、附魔台、樓梯的下半階)算在它上面那一格。
	 */
	private static BlockPos feet(Minecraft mc) {
		if (mc == null || mc.player == null) return BlockPos.ZERO;
		LocalPlayer p = mc.player;
		BlockPos base = BlockPos.containing(p.getX(), p.getY() + FEET_OFFSET, p.getZ());
		if (mc.level == null) return base;
		return NavWindow.liveCell(mc.level, base).floorBelowFeet() ? base.above() : base;
	}

	/**
	 * 現在的站位算不算到了 {@code goal}(低地板站位的認定見 {@link ActionRules#reaches})。
	 * 腳位那格不能直接當站位時({@link #standsOnFeet}：中心探出方塊邊緣、落在柵欄格或關著的柵欄門格)，
	 * 和算路的起點一樣改用碰撞箱踩著的格子：不然目標就是那一格時，搜尋說已經在目標上，這裡卻說還沒到，這一趟以失敗結案
	 * (遊戲測試：宰殺撿掉落物時人貼著柵欄，中心落在柵欄格，撿東西的那一趟每次都失敗)。
	 */
	private static boolean atGoal(Minecraft mc, Goal goal) {
		BlockPos f = feet(mc);
		NavGrid live = NavWindow.liveGrid(mc.level);
		if (!standsOnFeet(live, f)) {
			BlockPos under = underBox(mc.player, f, live);
			if (under != null) f = under;
		}
		return ActionRules.reaches(goal, live.cell(f.getX(), f.getY(), f.getZ()), f.getX(), f.getY(), f.getZ());
	}

	/** 現在套用的尋路政策(供基準擷取檢視；AI 沒在執行時為 null)。 */
	public PathPolicy policy() {
		return activePolicy;
	}

	@Override
	public void freeLook(boolean userLooking) {
		this.freeLookFlag = userLooking;
	}

	@Override
	public void sync() {
		PathPolicy prev = activePolicy;
		PathPolicy next = policySource == null ? null : policySource.get();
		activePolicy = next;
		if (next == null) {
			forgetDoors();
			if (busy()) {
				Minecraft mc = Minecraft.getInstance();
				clearRouteState(mc);
				searchSession = null;
				searchWindow = null;
				activeGoal = null;
				pendingCancel = false;
				pendingReplan = false;
			}
			return;
		}
		if (prev == null || !busy()) return;

		// 依規則內容比對(Agent.pathPolicy 每次建新物件，不可只比參考相等)
		boolean rulesChanged = !next.rules().equals(prev.rules());
		boolean escapingChanged = next.escapingBreath() != prev.escapingBreath();

		if (!rulesChanged && !escapingChanged) {
			return;
		}

		// 搜尋還在進行：規則或「正在逃出龍息」變了才重開。龍息雲的範圍每個 tick 都在變，為它重開的話，
		// 超過一個 tick 配額的搜尋永遠算不完；算路途中雲的變化由採用前的重查(adoptSearchResult)接住
		if (searchSession != null) {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.player != null && mc.level != null && activeGoal != null) {
				beginSearch(mc);
			}
		}

		if (!hasRoute() || !rulesChanged) return;

		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null || mc.player == null) return;

		// 禁挖、禁放、摔落上限或傳送門規則變嚴：以新視窗驗證剩餘路徑。
		// 龍息雲與危險成本(燒傷邊緣、威脅圈)不在這裡查：tick() 每個 tick 照現在的政策查前方路段(upcomingHazard)
		NavWindow fresh = createWindow(mc, next);
		List<PathStep> remaining = route.subList(stepIndex, route.size());
		int badIdx = PathValidator.firstInvalidStep(fresh, remaining, next.rules(),
			searchConfig != null ? searchConfig : buildConfig(), availableScaffold(mc, next.excludedScaffolds()));
		if (badIdx >= 0) {
			requestReplan(mc, "rules_invalidated_at_" + badIdx);
		}
	}

	@Override
	public boolean tick(Minecraft mc) {
		if (mc == null || mc.player == null || mc.level == null) return false;
		if (activeGoal == null && !pendingCancel) return false;
		if (activePolicy == null) {
			sync();
			if (activePolicy == null) return false;
		}

		// 延後取消(落地後立刻收尾)
		if (pendingCancel) {
			if (!hasRoute() || canReroute()) {
				clearRouteState(mc);
				pendingCancel = false;
				return false;
			}
			return executeCurrentStep(mc);
		}

		// 停下來關門，等伺服器回報(有期限)；這段不推進搜尋與路線
		if (closing != null) {
			tickClosing(mc);
			return false;
		}

		// 檢查是否已經到達目標(若最後一步正往目標格心收斂或尚有未確認方塊改動，須等該步驅動收尾才結案)。
		// 剛穿過的門關得成就先關再結案，關不成就不關
		if ((holderArrived || atGoal(mc, activeGoal))
			&& !hasUnconfirmedStepChange()
			&& !hasStepPlacementLeft(mc)
			&& !isCenteringFinalGoal(mc)
			&& (!hasRoute() || canReroute() || mc.player.onGround() || mc.player.isInWater() || mc.player.isInLava())) {
			if (closeDueDoor(mc, true)) return false;
			recordFinalStep(mc);
			conclude(mc, NavOutcome.arrived(activeVersion, lastExpandedNodes, lastSearchPhase), false);
			return false;
		}

		// 延後重算(等到可安全中斷的那一 tick 才重算)
		if (pendingReplan && (!hasRoute() || canReroute())) {
			pendingReplan = false;
			triggerReplan(mc, "deferred_replan");
		}

		// 剛穿過自己點開的門：停一下回頭關上
		if (closeDueDoor(mc, false)) return false;

		// 若尚無路線且未在搜尋，啟動新一輪搜尋
		if (!hasRoute() && searchSession == null && activeGoal != null) {
			beginSearch(mc);
		}

		// 分次推進搜尋(單執行緒固定節點配額)
		if (searchSession != null) {
			searchSession.step(searchConfig.perTickNodeQuota());
			if (!searchSession.isDone()) {
				recordTick(mc, null, "searching", "in_progress");
				return false;
			}
			SearchResult result = searchSession.result();
			lastTally = searchSession.tally();
			lastSearchTook = Math.max(0, clock.getAsLong() - searchBeganClock);
			returnBudgetLeft = Math.max(0, returnBudgetLeft - lastTally.returnTrip());
			searchSession = null;
			if (staleAndUseless(mc, result)) {
				if (staleRestarts < MAX_STALE_RESTARTS) {
					staleRestarts++;
					beginSearch(mc);
					return false;
				}
				// 替最新目標搜的最後一次，途中目標又換、結果仍然沒有用：不採用往錯方向走的路線，交還呼叫端處理
				logSearchResult(result);
				BlockPos f = feet(mc);
				NavOutcome out = result.steps().isEmpty()
					? NavOutcome.fromSearch(activeVersion, result)
					: NavOutcome.pathInvalidated(activeVersion, f.getX(), f.getY(), f.getZ(), "stale_route_rejected");
				conclude(mc, out, true);
				return false;
			}
			if (!adoptSearchResult(mc, result)) {
				return false;
			}
		}

		if (!hasRoute()) return false;

		// 檢查偏離路徑與前方方塊變更
		PathStep current = route.get(stepIndex);
		if (isOffPath(mc, current)) {
			if (canReroute()) {
				replanCounted(mc, current, "off_path");
				return false;
			}
		} else if (hasUpcomingBlockChange(mc)) {
			if (canReroute()) {
				replanCounted(mc, current, "block_changed_ahead");
				return false;
			}
		} else {
			// 危險是外界在變(龍息雲每個 tick 變大、怪在移動)，連續重算不代表卡住，不計入重算上限
			String hazard = upcomingHazard();
			if (hazard != null) {
				stepsAfterThreatReplan = 0;
				boolean replanNow = canReroute();
				requestReplan(mc, hazard);
				if (replanNow) return false;
			}
		}

		return executeCurrentStep(mc);
	}

	// ---- 搜尋與結果採用 ----

	private void beginSearch(Minecraft mc) {
		PathPolicy pol = activePolicy;
		if (pol == null || activeGoal == null || mc.player == null || mc.level == null) return;
		NavWindow window = createWindow(mc, pol);
		BlockPos start = searchStart(mc, window);
		if (start == null) {
			// 人在半空：這一 tick 不算，tick() 每個 tick 會再來問一次
			searchSession = null;
			searchWindow = null;
			return;
		}
		searchStartX = start.getX();
		searchStartY = start.getY();
		searchStartZ = start.getZ();
		// 從關著的柵欄門格出發，往外第一步要穿過門板，會把門打開；searchStart 已盡量避開，還是發生時記下人在哪，查漏了哪種站法
		Cell startCell = NavWindow.liveCell(mc.level, start);
		if (startCell.closedGate()) {
			LocalPlayer p = mc.player;
			BlockPos f = feet(mc);
			log.log(ActionLog.Source.system, "nav_start_closed_gate", String.format(java.util.Locale.ROOT,
				"start=%s player=%.3f,%.3f,%.3f feet=%s on_ground=%b boxes=%s", start.toShortString(), p.getX(), p.getY(), p.getZ(),
				f.toShortString(), p.onGround(), startCell.boxes()));
		}
		searchRules = pol.rules();
		searchScaffold = availableScaffold(mc, pol.excludedScaffolds());
		searchConfig = buildConfig();
		searchWindow = window;
		searchBeganClock = clock.getAsLong();
		searchGoal = activeGoal;
		long planBegan = wallNanos.getAsLong();
		searchSession = RouteSearch.start(searchWindow, searchStartX, searchStartY, searchStartZ,
			activeGoal, searchRules, searchScaffold, searchConfig);
		lastRoadPlanMillis = activeGoal instanceof Goal.Road ? (wallNanos.getAsLong() - planBegan) / 1_000_000 : -1;
	}

	/** 測試用：換掉量開路排路時間的時鐘(奈秒)。 */
	void setWallClock(LongSupplier nanos) {
		this.wallNanos = nanos;
	}

	/**
	 * 算路的起點：尋路節點要是站得住的格子(或水、梯子)，玩家中心所在的那一格不一定是。
	 * 人在半空往下落時回 null(等落地)；站在方塊邊緣、中心已經探出去時，取碰撞箱實際踩著的那一格；記著站在地上、
	 * 腳下卻沒有站得住的格子而正下方那格站得住時，取正下方那格(正在走下台階)；
	 * 浮在水面上下浮動、腳位算到水面上方那格空氣時，取正下方的水格。
	 * 中心落在關著的柵欄門格時也取碰撞箱踩著的鄰格({@link ActionRules#standUnderBox})。
	 */
	private BlockPos searchStart(Minecraft mc, NavWindow window) {
		BlockPos f = feet(mc);
		if (standsOnFeet(window, f)) return f;
		boolean inClosedGate = window.cell(f.getX(), f.getY(), f.getZ()).closedGate();
		LocalPlayer p = mc.player;
		if (!p.onGround() && !p.isInWater() && !p.isInLava() && !p.onClimbable()) {
			// 受重力往下落(含創造飛行剛要關閉落地)的人會落地；滑翔、漂浮、騎乘時不會，照現在的位置算
			boolean willLand = !p.isFallFlying() && !p.isPassenger() && !p.hasEffect(MobEffects.LEVITATION);
			return willLand ? null : f;
		}
		BlockPos best = underBox(p, f, window);
		if (best != null) return best;
		if (inClosedGate) return f;
		if (p.isInLava()) return window.cell(f.getX(), f.getY() - 1, f.getZ()).isLava() ? f.below() : f;
		if (p.isInWater()) return window.cell(f.getX(), f.getY() - 1, f.getZ()).isWater() ? f.below() : f;
		if (p.onClimbable()) return f;
		// 記著站在地上，腳下與碰撞箱底下卻都沒有站得住的格子(堡壘驗收第 2 條走下台階時)：從這格算，起點底下沒有落腳面，
		// 一步都展不出來，只展開起點就說無路。正下方那格站得住就是正要落進去，從那格算；記下當時的位置，查是哪一種站法
		boolean landing = !Double.isNaN(ActionRules.standSurfaceY(window, f.getX(), f.getY() - 1, f.getZ()));
		if (log != null) {
			log.log(ActionLog.Source.system, "nav_start_unsupported", String.format(java.util.Locale.ROOT,
				"feet=%s player=%.3f,%.3f,%.3f on_ground=%b fall=%.2f vy=%.3f landing=%b", f.toShortString(), p.getX(), p.getY(), p.getZ(),
				p.onGround(), p.fallDistance, p.getDeltaMovement().y, landing));
		}
		return landing ? f.below() : f;
	}

	/** 碰撞箱踩著的站位格({@link ActionRules#standUnderBox})；都沒有回 null。 */
	private static BlockPos underBox(LocalPlayer p, BlockPos f, NavGrid grid) {
		ActionRules.Stand s = ActionRules.standUnderBox(grid, p.getX(), p.getY(), p.getZ(), f.getY());
		return s == null ? null : new BlockPos(s.x(), s.y(), s.z());
	}

	/**
	 * 腳位那格能不能直接當站位：是尋路會展開的節點(站得住，或在水裡、梯子或藤蔓上)，而且不是關著的柵欄門格
	 * (理由見 {@link ActionRules#standUnderBox})。不能時改用碰撞箱踩著的格子；算路的起點與到了沒都照這一份。
	 */
	private static boolean standsOnFeet(NavGrid grid, BlockPos f) {
		int x = f.getX(), y = f.getY(), z = f.getZ();
		Cell c = grid.cell(x, y, z);
		if (c.closedGate()) return false;
		return c.isWater() || c.isLava() || c.isClimbable() || !Double.isNaN(ActionRules.standSurfaceY(grid, x, y, z));
	}

	private SearchConfig buildConfig() {
		if (!taskOwned) {
			// 反射與戰鬥用較小預算，用完先走一段安全部分路徑
			return SearchConfig.forReflex(activeVersion)
				.withBudget(REFLEX_TOTAL_BUDGET, REFLEX_PER_TICK_QUOTA)
				.withDrivers(drivers.keySet());
		}
		return SearchConfig.defaults()
			.withDrivers(drivers.keySet())
			.withGoalVersion(activeVersion)
			.withReturnBudget(returnBudgetLeft);
	}

	private NavWindow createWindow(Minecraft mc, PathPolicy pol) {
		CellClassifier.BreakEstimator estimator = CellClassifier.snapshotTools(mc.player, slowDigAllowed);
		return new NavWindow(mc.level, pol, tracker, estimator, transientPenalties);
	}

	private int availableScaffold(Minecraft mc, java.util.Set<net.minecraft.world.item.Item> excluded) {
		if (mc == null || mc.player == null) return 0;
		var inv = mc.player.getInventory();
		int total = 0;
		int limit = Math.min(Inv.MAIN_SIZE, inv.getContainerSize());
		for (int i = 0; i < limit; i++) {
			ItemStack stack = inv.getItem(i);
			if (!stack.isEmpty() && Nav.SCAFFOLD_ITEMS.contains(stack.getItem())
				&& !excluded.contains(stack.getItem())) {
				total += stack.getCount();
			}
		}
		return total;
	}

	private boolean adoptSearchResult(Minecraft mc, SearchResult res) {
		lastExpandedNodes = res.stats().expandedNodes();
		lastSearchPhase = res.phase();
		logSearchResult(res);

		if (res.status() != SearchResult.Status.REACHED && res.status() != SearchResult.Status.PARTIAL) {
			if (walledIn(res)) {
				// 人被關住又沒有對的工具：放行徒手慢挖再搜一次，這一趟之後的重算也照挖
				slowDigAllowed = true;
				tripReplanTotal++;
				beginSearch(mc);
				return false;
			}
			NavOutcome out = NavOutcome.fromSearch(activeVersion, res);
			captureSearchFailure(out.reason().name().toLowerCase(Locale.ROOT), res);
			conclude(mc, out, true);
			return false;
		}

		if (res.steps().isEmpty()) {
			if (atGoal(mc, activeGoal)) {
				conclude(mc, NavOutcome.arrived(activeVersion, lastExpandedNodes, lastSearchPhase), false);
			} else {
				NavOutcome out = NavOutcome.fromSearch(activeVersion, res);
				conclude(mc, out, true);
			}
			return false;
		}

		List<PathStep> steps = res.steps();
		boolean partial = res.status() == SearchResult.Status.PARTIAL;
		if (searchRules.builds()) {
			// 開路照有料選的路：身上的填料不夠時停在要放方塊的那一串動作之前，回報這一段還缺多少
			RoadFill fill = RoadFill.check(steps, availableScaffold(mc, activePolicy.excludedScaffolds()));
			if (!fill.enough()) {
				if (fill.cut() == 0) {
					PathStep first = steps.get(0);
					NavOutcome out = new NavOutcome(activeVersion, NavOutcome.Reason.MISSING_MATERIALS, "pathfinder",
						res.stats().expandedNodes(), res.phase(), null, null, first.toX(), first.toY(), first.toZ(),
						Kv.of().put("missing", "fill_blocks:" + (fill.need() - fill.haveLeft())).put("have", fill.haveLeft())
							.put("need", fill.need()).toString());
					conclude(mc, out, true);
					return false;
				}
				steps = steps.subList(0, fill.cut());
				partial = true;
			}
		}

		// 採用前沿選定路徑依序重查每一步的前提、規則與材料(以即時視窗驗證)
		NavWindow verifyWin = createWindow(mc, activePolicy);
		int badIdx = PathValidator.firstInvalidStep(verifyWin, steps,
			activePolicy.rules(), searchConfig, availableScaffold(mc, activePolicy.excludedScaffolds()));
		if (badIdx >= 0) {
			PathStep bad = steps.get(Math.min(badIdx, steps.size() - 1));
			// 算路途中世界變了就重搜一次；重搜出來還是卡在同一步，表示不是世界變了，再搜也一樣
			boolean sameStepAgain = bad.equals(lastRejectedStep);
			lastRejectedStep = bad;
			if (!sameStepAgain && ++consecutiveReplans <= MAX_CONSECUTIVE_REPLANS) {
				tripReplanTotal++;
				beginSearch(mc);
				return false;
			}
			NavOutcome out = NavOutcome.pathInvalidated(activeVersion, bad.toX(), bad.toY(), bad.toZ(),
				(sameStepAgain ? "adoption_recheck_repeated_at_" : "adoption_recheck_failed_at_") + badIdx);
			captureSearchFailure("path_invalidated", res);
			conclude(mc, out, true);
			return false;
		}
		lastRejectedStep = null;

		// 分段路徑循環偵測
		if (partial) {
			PathStep last = steps.get(steps.size() - 1);
			// 開路沿直線前進，轉角也會縮短水平曼哈頓距離。以人這次出發的位置量進度，
			// 才能區分走到一半重排到同一堵牆、與原地反覆重排。上坡或下坡不影響判斷。
			double dist = activeGoal instanceof Goal.Road road
				? Math.abs(road.toX() - searchStartX) + Math.abs(road.toZ() - searchStartZ)
				: activeGoal.distance(last.toX(), last.toY(), last.toZ());
			boolean newChunk = segments.recordChunk(last.toX() >> 4, last.toZ() >> 4);
			// 走到一半重算(前方出現危險、一步逾時)又選回還沒走到的同一個停點：接著走，不算繞圈
			boolean accepted = segments.stillHeadingTo(last.toX(), last.toY(), last.toZ())
				|| segments.acceptSegment(last.toX(), last.toY(), last.toZ(), dist, newChunk);
			if (!accepted) {
				NavOutcome.Reason reason = res.stats().rejectedUnloaded() > 0
					? NavOutcome.Reason.UNLOADED_CHUNK : NavOutcome.Reason.PARTIAL_LOOP;
				NavOutcome out = new NavOutcome(activeVersion, reason, "pathfinder",
					res.stats().expandedNodes(), res.phase(), null, null,
					last.toX(), last.toY(), last.toZ(), NavOutcome.partialLoopDetail(res.stats()));
				captureSearchFailure("partial_loop", res);
				conclude(mc, out, true);
				return false;
			}
		} else {
			segments.leaveSegment();
		}

		route = steps;
		routeWindow = searchWindow;
		stepIndex = 0;
		stepAge = 0;
		staleRestarts = 0;
		routesAdopted++;
		beginStepDriver(mc);
		return true;
	}

	/**
	 * 搜尋沒找到路，而且人被關在一小塊地方裡(不挖不放哪裡都去不了)：這時才放行沒有對的工具的慢挖。
	 * 平常不放行，免得有路可繞時徒手去鑿石頭牆。
	 */
	private boolean walledIn(SearchResult res) {
		if (slowDigAllowed || searchWindow == null || !searchRules.breaks()) return false;
		if (res.status() != SearchResult.Status.NO_PATH && res.status() != SearchResult.Status.MISSING_MATERIALS) return false;
		return WalkReach.enclosed(searchWindow, searchRules, searchConfig, searchStartX, searchStartY, searchStartZ, WALLED_IN_CELLS);
	}

	/** 啟動以來採用過幾條路線；同一個終點重算出來的也各算一條(基準量測用來數重算次數)。 */
	public int routesAdopted() {
		return routesAdopted;
	}

	// ---- 執行單步 ----

	private boolean executeCurrentStep(Minecraft mc) {
		// 單步完成時在同一 tick 立刻推進下一步，避免每格交界空出一 tick 放開 W/SPRINT 造成每格煞車
		for (int transitions = 0; transitions < 3 && hasRoute(); transitions++) {
			PathStep step = route.get(stepIndex);
			StepDriver drv = drivers.get(step.kind());
			if (drv == null) {
				NavOutcome out = new NavOutcome(activeVersion, NavOutcome.Reason.MISSING_DRIVER, "executor",
					lastExpandedNodes, lastSearchPhase, step.kind(), step.kind(),
					step.toX(), step.toY(), step.toZ(), "no driver for " + step.kind());
				conclude(mc, out, true);
				return false;
			}

			StepDriver.Context ctx = driverContext(mc);
			// 出手前一次檢查這一步全部需要的通道；任務身分若遭反射搶佔則不出手、不結案，回傳 true 請 Agent 暫停任務
			Set<Channel> needed = drv.requiredChannels(ctx, step);
			if (taskOwned && Channel.overlap(needed, claims.taken())) {
				recordTick(mc, step.kind(), "preempted", "needed=" + needed + " taken=" + claims.taken());
				return true;
			}

			// 檢查單步 tick 期限
			if (stepAge >= step.timeoutTicks()) {
				return handleStepTimeout(mc, step);
			}

			StepDriver.StepOutcome result;
			boolean prevTurn = claims.isTaskTurn();
			claims.taskTurn(taskOwned);
			try {
				result = drv.tick(ctx, step);
			} catch (Preempted p) {
				recordTick(mc, step.kind(), "preempted_exit", p.getMessage());
				return true;
			} finally {
				claims.taskTurn(prevTurn);
			}

			recordTick(mc, step.kind(), result.kind().name().toLowerCase(Locale.ROOT), result.note());
			lastDriverNote = result.note();

			switch (result.kind()) {
				case RUNNING -> {
					stepAge++;
					return false;
				}
				case DONE -> {
					advanceStep(mc);
					// 若剛走完最後一步已結案或重算中，跳出迴圈
					if (!hasRoute()) return false;
				}
				case ENTITY_BLOCKED -> {
					handleEntityBlocked(mc, step, result.note());
					return false;
				}
				case REPLAN -> {
					replanCounted(mc, step, result.note());
					return false;
				}
				case FAILED -> {
					NavOutcome out = NavOutcome.executionBlocked(activeVersion, step.kind(),
						step.toX(), step.toY(), step.toZ(), result.note());
					captureExecFailure("execution_blocked");
					conclude(mc, out, true);
					return false;
				}
			}
		}
		return false;
	}

	/** 這一步的驅動上一個 tick 回報的狀態(逾時時寫進重算原因)。 */
	private String lastDriverNote;

	private boolean handleStepTimeout(Minecraft mc, PathStep step) {
		logStepTimeout(mc, step);
		if (entityBlockCount < MAX_ENTITY_RETRIES) {
			entityBlockCount++;
			// 重算之後走得下去也要查得到這一步為什麼走不完：先傾印這一趟的逐 tick 軌跡(位置、速度、碰撞、按著的鍵)
			captureExecFailure("step_timeout_retry");
			addTransientPenalty(step.toX(), step.toY(), step.toZ());
			// 逾時的是哪一步、驅動最後停在什麼狀態(重算紀錄裡看得到)
			triggerReplan(mc, "step_timeout_retry_" + entityBlockCount + " step=" + step.kind() + "@" + step.toX() + "," + step.toY() + "," + step.toZ()
				+ " last=" + lastDriverNote);
			return false;
		}
		NavOutcome out = NavOutcome.executionBlocked(activeVersion, step.kind(),
			step.toX(), step.toY(), step.toZ(), "step_timeout:" + step.kind() + " ticks=" + stepAge);
		captureExecFailure("step_timeout");
		conclude(mc, out, true);
		return false;
	}

	/**
	 * 一步逾時的現場({@code nav_step_timeout})：那一步從哪到哪、走了幾 tick、人的精確位置與速度、碰撞、在不在水裡與剩多少氣、
	 * 這一 tick 的移動照哪些鍵算、腳下與終點附近的方塊狀態、驅動最後的說明。逐 tick 的經過看同一趟的傾印。
	 */
	private void logStepTimeout(Minecraft mc, PathStep step) {
		if (log == null || mc.player == null || mc.level == null) return;
		LocalPlayer p = mc.player;
		var v = p.getDeltaMovement();
		BlockPos to = new BlockPos(step.toX(), step.toY(), step.toZ());
		Kv kv = Kv.of().put("trip", currentTripId)
			.put("step", step.kind() + "@" + step.fromX() + "," + step.fromY() + "," + step.fromZ() + ">" + Fmt.pos(to))
			.put("ticks", stepAge).put("timeout", step.timeoutTicks()).put("retries", entityBlockCount)
			.put("pos", String.format(Locale.ROOT, "%.3f,%.3f,%.3f", p.getX(), p.getY(), p.getZ()))
			.put("vel", String.format(Locale.ROOT, "%.3f,%.3f,%.3f", v.x, v.y, v.z))
			.put("on_ground", p.onGround()).put("h_collision", p.horizontalCollision).put("v_collision", p.verticalCollision)
			.put("in_water", p.isInWater()).put("eye_in_water", p.isEyeInFluid(FluidTags.WATER)).put("air", p.getAirSupply())
			.put("keys", heldKeys(mc))
			.quoted("feet", NavWindow.stateText(mc.level, p.blockPosition()))
			.quoted("to", NavWindow.stateText(mc.level, to))
			.quoted("below_to", NavWindow.stateText(mc.level, to.below()))
			.quoted("above_to", NavWindow.stateText(mc.level, to.above()))
			.quoted("last", lastDriverNote == null ? "" : lastDriverNote);
		log.log(ActionLog.Source.system, "nav_step_timeout", kv.toString());
	}

	/** 這一刻按著的移動鍵：上一個 tick 結尾送出的，這一 tick 的移動照它算。 */
	private static String heldKeys(Minecraft mc) {
		var o = mc.options;
		if (o == null) return "-";
		StringJoiner keys = new StringJoiner("+");
		if (o.keyUp.isDown()) keys.add("forward");
		if (o.keyDown.isDown()) keys.add("back");
		if (o.keyLeft.isDown()) keys.add("left");
		if (o.keyRight.isDown()) keys.add("right");
		if (o.keyJump.isDown()) keys.add("jump");
		if (o.keyShift.isDown()) keys.add("sneak");
		if (o.keySprint.isDown()) keys.add("sprint");
		return keys.length() == 0 ? "-" : keys.toString();
	}

	private void handleEntityBlocked(Minecraft mc, PathStep step, String note) {
		if (entityBlockCount < MAX_ENTITY_RETRIES) {
			entityBlockCount++;
			addTransientPenalty(step.toX(), step.toY(), step.toZ());
			triggerReplan(mc, "entity_blocked_retry_" + entityBlockCount);
			return;
		}
		NavOutcome out = NavOutcome.executionBlocked(activeVersion, step.kind(),
			step.toX(), step.toY(), step.toZ(), note);
		captureExecFailure("entity_blocked");
		conclude(mc, out, true);
	}

	private void addTransientPenalty(int x, int y, int z) {
		long key = Goal.key(x, y, z);
		transientPenalties.merge(key, ENTITY_TRANSIENT_PENALTY, Double::sum);
	}

	private void advanceStep(Minecraft mc) {
		resetDriver(mc);
		logStepChanges(route.get(stepIndex));
		stepIndex++;
		stepAge = 0;
		stepsAfterThreatReplan++;
		consecutiveReplans = 0;
		entityBlockCount = 0;
		// 走不完的那一步收尾了：先前延後的停下或重算在這裡兌現，不開始下一步(下一步可能是挖或放)
		if (pendingCancel) {
			clearRouteState(mc);
			pendingCancel = false;
			return;
		}
		if (pendingReplan && stepIndex < route.size()) {
			pendingReplan = false;
			triggerReplan(mc, "deferred_replan");
			return;
		}
		if (stepIndex < route.size()) {
			beginStepDriver(mc);
			return;
		}
		// 走完整條(或整段)路徑
		route = List.of();
		routeWindow = null;
		stepIndex = 0;
		segments.leaveSegment();
		if (activeGoal != null && atGoal(mc, activeGoal)) {
			// 還記著剛點開的門：下一 tick 由 tick() 的到達判斷先看要不要關再結案
			if (!openedDoors.isEmpty()) return;
			conclude(mc, NavOutcome.arrived(activeVersion, lastExpandedNodes, lastSearchPhase), false);
			return;
		}
		if (activeGoal != null) {
			// 分段路徑走完或落地偏差未完全達標，從現況重算下一段
			beginSearch(mc);
		}
	}

	private void beginStepDriver(Minecraft mc) {
		if (!hasRoute()) return;
		PathStep step = route.get(stepIndex);
		activeDriver = drivers.get(step.kind());
		if (activeDriver != null) {
			activeDriver.begin(driverContext(mc), step);
		}
	}

	private void resetDriver(Minecraft mc) {
		if (activeDriver != null) {
			activeDriver.reset(mc);
			activeDriver = null;
		}
	}

	private void clearRouteState(Minecraft mc) {
		resetDriver(mc);
		route = List.of();
		routeWindow = null;
		stepIndex = 0;
		stepAge = 0;
	}

	private void requestReplan(Minecraft mc, String reason) {
		if (!canReroute()) {
			pendingReplan = true;
			return;
		}
		triggerReplan(mc, reason);
	}

	/** 重算；連續重算超過 {@link #MAX_CONSECUTIVE_REPLANS} 次而沒有走完任何一步時，以路徑失效結案。 */
	private void replanCounted(Minecraft mc, PathStep step, String reason) {
		if (++consecutiveReplans <= MAX_CONSECUTIVE_REPLANS) {
			triggerReplan(mc, reason);
			return;
		}
		NavOutcome out = NavOutcome.pathInvalidated(activeVersion, step.toX(), step.toY(), step.toZ(),
			"replan_limit:" + reason);
		captureExecFailure("path_invalidated");
		conclude(mc, out, true);
	}

	private void triggerReplan(Minecraft mc, String reason) {
		tripReplanTotal++;
		clearRouteState(mc);
		recordTick(mc, null, "replan", reason);
		// 導航紀錄只在失敗時存檔；成功的那一趟中途為什麼重算也要查得到
		if (log != null) log.log(ActionLog.Source.system, "nav_replan", Kv.of().put("trip", currentTripId).put("reason", reason)
			.put("pos", Fmt.pos(mc.player == null ? BlockPos.ZERO : mc.player.blockPosition())).toString());
		if (activeGoal != null) {
			beginSearch(mc);
		}
	}

	private void conclude(Minecraft mc, NavOutcome out, boolean failure) {
		forgetDoors();
		terminalOutcome = out;
		clearRouteState(mc);
		searchSession = null;
		searchWindow = null;
		activeGoal = null;
		pendingCancel = false;
		pendingReplan = false;
		logTripEnd(mc, out, failure);
	}

	// ---- 偏離與重算判斷 ----

	/** 人已經踩進最後一步的終點格，那一步的驅動還在往格心收斂。 */
	private boolean isCenteringFinalGoal(Minecraft mc) {
		if (!hasRoute() || stepIndex != route.size() - 1) return false;
		PathStep last = route.get(stepIndex);
		BlockPos feet = feet(mc);
		return last.toX() == feet.getX() && last.toY() == feet.getY() && last.toZ() == feet.getZ();
	}

	/**
	 * 當前步驟要放的格子還有不是實心方塊的(空氣或液體)：這一步還沒做完，人站上目的地也不算到(鋪岩漿的步驟先放落腳面、
	 * 人踩上去之後才放兩側，目的地在岩漿上時，一踏上去就結案會丟掉兩側)。
	 */
	private boolean hasStepPlacementLeft(Minecraft mc) {
		if (!hasRoute() || stepIndex >= route.size()) return false;
		for (PathStep.BlockChange ch : route.get(stepIndex).changes()) {
			if (ch.kind() == PathStep.BlockChange.ChangeKind.PLACE && !NavWindow.liveCell(mc.level, new BlockPos(ch.x(), ch.y(), ch.z())).solidSupport()) {
				return true;
			}
		}
		return false;
	}

	/** 當前步驟預計改動的格子裡，是否有剛預測挖掉或放上卻尚未收到伺服器確認的。 */
	private boolean hasUnconfirmedStepChange() {
		if (!hasRoute() || tracker == null) return false;
		PathStep step = route.get(stepIndex);
		for (PathStep.BlockChange ch : step.changes()) {
			BlockPos pos = new BlockPos(ch.x(), ch.y(), ch.z());
			if (tracker.breakUnanswered(pos) || tracker.pendingPlacement(pos) != null || tracker.placementUnanswered(pos)) {
				return true;
			}
		}
		return false;
	}

	private boolean isOffPath(Minecraft mc, PathStep step) {
		LocalPlayer p = mc.player;
		double dFrom = Math.hypot(p.getX() - (step.fromX() + 0.5), p.getZ() - (step.fromZ() + 0.5));
		double dTo = Math.hypot(p.getX() - (step.toX() + 0.5), p.getZ() - (step.toZ() + 0.5));
		if (Math.min(dFrom, dTo) > OFF_PATH_HORIZONTAL) return true;
		int minY = Math.min(step.fromY(), step.toY());
		return p.onGround() && !p.isInWater() && !p.onClimbable() && p.getY() < minY - 1.5;
	}

	private boolean hasUpcomingBlockChange(Minecraft mc) {
		int limit = Math.min(route.size(), stepIndex + LOOKAHEAD_STEPS);
		Set<Long> planned = null;
		for (int i = stepIndex; i < limit; i++) {
			PathStep step = route.get(i);
			if (!step.changes().isEmpty()) {
				if (planned == null) planned = new HashSet<>();
				for (PathStep.BlockChange ch : step.changes()) {
					planned.add(Goal.key(ch.x(), ch.y(), ch.z()));
				}
				continue;
			}
			if (planned != null && (planned.contains(Goal.key(step.toX(), step.toY(), step.toZ()))
				|| planned.contains(Goal.key(step.toX(), step.toY() + 1, step.toZ()))
				|| planned.contains(Goal.key(step.toX(), step.toY() - 1, step.toZ())))) {
				continue;
			}
			if (!NavWindow.isUpcomingStepValid(mc.level, step, routeWindow)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 前方 {@link #LOOKAHEAD_STEPS} 步照現在的政策還走不走得：穿過龍息雲，或落腳格的危險倍數比算這條路時高，回傳重算的原因；沒事回 null。
	 * 每個 tick 都查而不是只在政策變動時查：變動當下還在前瞻範圍外的危險，人走近時政策不一定會再變。
	 * 危險倍數只是成本、不是禁行，重算卻要停下來：剛採用的路線走完第一步之後才比，威脅一直在動時也是每重算一次至少前進一步；
	 * 低於灼傷倍數的上升(怪物的威脅圈)另外隔 {@link #THREAT_REPLAN_MIN_STEPS} 步才再重算一次，跨路線計。
	 */
	private String upcomingHazard() {
		PathPolicy now = activePolicy;
		if (now == null || routeWindow == null) return null;
		boolean compareCost = stepIndex > 0;
		int limit = Math.min(route.size(), stepIndex + LOOKAHEAD_STEPS);
		for (int i = stepIndex; i < limit; i++) {
			PathStep s = route.get(i);
			if (!now.clouds().isEmpty() && Hazards.breathPathBlocked(s.fromX() + 0.5, s.fromY(), s.fromZ() + 0.5,
				s.toX() + 0.5, s.toY(), s.toZ() + 0.5, now.clouds(), now.escapingBreath())) {
				return "breath_cloud_ahead";
			}
			if (compareCost) {
				double nowDanger = NavWindow.dangerOf(now, s.toX(), s.toY(), s.toZ());
				double oldDanger = routeWindow.dangerMultiplier(s.toX(), s.toY(), s.toZ());
				if (nowDanger > oldDanger + DANGER_EPS
					&& (nowDanger >= Hazards.BURN_COST || stepsAfterThreatReplan >= THREAT_REPLAN_MIN_STEPS)) {
					return "hazard_cost_increased";
				}
			}
		}
		return null;
	}

	// ---- 驅動上下文、紀錄與傾印 ----

	private StepDriver.Context driverContext(Minecraft mc) {
		boolean uLook = freeLookFlag || (userLookingSource != null && userLookingSource.getAsBoolean());
		return new StepDriver.Context() {
			@Override
			public Minecraft mc() {
				return mc;
			}

			@Override
			public Body body() {
				return body;
			}

			@Override
			public Hands hands() {
				return hands;
			}

			@Override
			public RuleGuard guard() {
				return guard;
			}

			@Override
			public OwnershipTracker tracker() {
				return tracker;
			}

			@Override
			public PathPolicy policy() {
				return activePolicy;
			}

			@Override
			public Object goalHolder() {
				return activeHolder;
			}

			@Override
			public long goalVersion() {
				return activeVersion;
			}

			@Override
			public boolean userLooking() {
				return uLook;
			}

			@Override
			public List<PathStep> route() {
				return route;
			}

			@Override
			public int stepIndex() {
				return stepIndex;
			}

			@Override
			public int stepElapsed() {
				return stepAge;
			}

			@Override
			public boolean navLookYaw(float yaw, float pitch) {
				if (uLook || mc == null || mc.player == null) return false;
				return Moves.navLookAngles(mc.player, yaw, pitch, activeHolder, activeVersion);
			}

			@Override
			public boolean isPlannedCell(BlockPos pos) {
				return pos != null && plannedCell.test(pos);
			}

			@Override
			public void openedDoor(BlockPos pos) {
				rememberDoor(mc, pos);
			}
		};
	}

	// ---- 穿過自己點開的門後關上 ----

	private void rememberDoor(Minecraft mc, BlockPos pos) {
		if (mc == null || mc.level == null || pos == null) return;
		for (OpenedDoor d : openedDoors) {
			if (d.pos().equals(pos)) return;
		}
		openedDoors.add(new OpenedDoor(pos.immutable(), NavWindow.blockAt(mc.level, pos)));
	}

	private void forgetDoors() {
		openedDoors.clear();
		closing = null;
		closingAt = null;
		holderArrived = false;
	}

	/**
	 * 持有者判定到了，但還記著剛點開的門：不馬上停，照導航自己到達時的做法收尾(最後一步收斂到格心、關得成的門關上)再結案。
	 * 任務比導航先 tick、又用同一份到達判斷({@link #reached})，直接停下的話導航永遠輪不到到達時關門
	 * (遊戲測試：目的地在柵欄門後第一格，門一直開著)。
	 */
	@Override
	public boolean arrive() {
		if (activeGoal == null || openedDoors.isEmpty() && closing == null) return false;
		holderArrived = true;
		return true;
	}

	/**
	 * 看記下的門有沒有該關的(判斷在 {@link DoorClosing})：該關就停下來回頭點門，這一 tick 就送出，回傳 true。
	 * 還不能關的留著下一 tick 再看；{@code arriving} 時等不了，現在關不成就忘掉。
	 */
	private boolean closeDueDoor(Minecraft mc, boolean arriving) {
		if (openedDoors.isEmpty()) return false;
		PathPolicy pol = activePolicy;
		boolean rulesClose = pol != null && pol.rules().closesDoors();
		boolean leading = rulesClose && taskOwned && leadingAnimal(mc);
		boolean steady = steadyForDoor(mc, arriving);
		Iterator<OpenedDoor> it = openedDoors.iterator();
		while (it.hasNext()) {
			OpenedDoor d = it.next();
			boolean open = NavWindow.doorOpen(mc.level, d.pos(), d.block());
			boolean reach = Reach.canReach(mc.player, d.pos());
			boolean self = NavWindow.shutDoorHits(mc.level, d.pos(), mc.player.getBoundingBox());
			boolean reenters = !arriving && routeReenters(d);
			DoorClosing.Decision decision = DoorClosing.decide(new DoorClosing.Facts(rulesClose, taskOwned, leading, open, reach,
				self, othersInDoorway(mc, d), reenters, steady, arriving));
			if (decision.verdict() == DoorClosing.Verdict.WAIT) continue;
			it.remove();
			if (decision.verdict() == DoorClosing.Verdict.DROP) {
				logDoor(d, "kept_open", decision.why());
				continue;
			}
			Block block = d.block();
			closing = new UseBlock(guard, tracker, hands, d.pos(), st -> !NavWindow.doorOpen(st, block))
				.serverConfirmed().confirmedWithin(Confirm.DOOR_CLOSED);
			closingAt = d;
			tickClosing(mc);
			return true;
		}
		return false;
	}

	/** 停在原地(原版物理會煞住)，帶導航瞄準範圍回頭點門、等伺服器回報；有了結果(關上、被拒、逾時)就放掉，不重試。 */
	private void tickClosing(Minecraft mc) {
		body.standStill();
		Outcome out;
		boolean prevTurn = claims.isTaskTurn();
		claims.taskTurn(taskOwned);
		try {
			out = Moves.asNavAim(activeHolder, activeVersion, () -> closing.tick(mc), null);
		} catch (Preempted p) {
			out = null;
		} finally {
			claims.taskTurn(prevTurn);
		}
		if (out != null && out.pending()) {
			recordTick(mc, null, "door_close", "pending");
			return;
		}
		String result = out == null ? "aborted" : out.ok() ? "closed" : out.kind().name().toLowerCase(Locale.ROOT);
		logDoor(closingAt, result, out == null || out.ok() ? "" : out.reason());
		closing = null;
		closingAt = null;
	}

	/** 站在地上、手腳沒被反射拿著；還在走的路線要停在可以中斷、不用手的一步上(到了目的地就不看路線)。 */
	private boolean steadyForDoor(Minecraft mc, boolean arriving) {
		LocalPlayer p = mc.player;
		if (!p.onGround()) return false;
		if (!arriving && hasRoute() && (!canReroute() || !handsFree(1))) return false;
		return !taskOwned || !Channel.overlap(Channel.ALL, claims.taken());
	}

	/** 牽著拴繩動物(原版拉超過 {@link Leashable#LEASH_TOO_FAR_DIST} 格繩子就斷，牽著的都在這個範圍內)。 */
	private static boolean leadingAnimal(Minecraft mc) {
		LocalPlayer p = mc.player;
		AABB around = p.getBoundingBox().inflate(Leashable.LEASH_TOO_FAR_DIST);
		return !Sense.now(mc).in(Entity.class, around,
			e -> e instanceof Leashable l && l.isLeashed() && l.getLeashHolder() == p).isEmpty();
	}

	/** 門格(柵欄門高 {@link DoorClosing#GATE_HEIGHT}、門高 {@link DoorClosing#DOOR_HEIGHT})裡有別的玩家或生物。 */
	private static boolean othersInDoorway(Minecraft mc, OpenedDoor d) {
		double height = d.block() instanceof FenceGateBlock ? DoorClosing.GATE_HEIGHT : DoorClosing.DOOR_HEIGHT;
		BlockPos at = d.pos();
		AABB cell = new AABB(at.getX(), at.getY(), at.getZ(), at.getX() + 1, at.getY() + height, at.getZ() + 1);
		LocalPlayer p = mc.player;
		return !Sense.now(mc).in(LivingEntity.class, cell, e -> e != p && e.isAlive() && !e.isSpectator()).isEmpty();
	}

	/** 還沒走完的路線(含正在走的這一步)會進出這一格。 */
	private boolean routeReenters(OpenedDoor d) {
		BlockPos at = d.pos();
		for (int i = stepIndex; i < route.size(); i++) {
			PathStep s = route.get(i);
			if (s.fromX() == at.getX() && s.fromY() == at.getY() && s.fromZ() == at.getZ()) return true;
			if (s.toX() == at.getX() && s.toY() == at.getY() && s.toZ() == at.getZ()) return true;
		}
		return false;
	}

	private void logDoor(OpenedDoor d, String result, String why) {
		if (log == null || d == null) return;
		BlockPos at = d.pos();
		Kv kv = Kv.of().put("trip", currentTripId).put("pos", at.getX() + "," + at.getY() + "," + at.getZ()).put("result", result);
		if (!why.isEmpty()) kv.quoted("why", why);
		log.log(ActionLog.Source.system, "nav_door", kv.toString());
	}

	private void recordTick(Minecraft mc, MoveKind kind, String action, String note) {
		if (mc == null || mc.player == null) return;
		LocalPlayer p = mc.player;
		var v = p.getDeltaMovement();
		trace.recordTick(clock.getAsLong(), currentTripId, stepIndex, kind,
			p.getX(), p.getY(), p.getZ(), v.x, v.y, v.z, p.onGround(), p.horizontalCollision, heldKeys(mc), action, note);
	}

	/** 搜尋沒有給出能走的路：連同這次搜尋讀過的格子一起傾印，離線可以重跑同一次搜尋。 */
	private void captureSearchFailure(String reason, SearchResult res) {
		NavTrace.SearchInput input = searchWindow == null || searchConfig == null ? null
			: new NavTrace.SearchInput(searchWindow.snapshotReadCells(), searchStartX, searchStartY, searchStartZ,
				activeGoal, searchRules, searchScaffold, searchConfig.withGoalVersion(activeVersion), res);
		// 起點與展開數都相同，表示讀到的地形和上一次一樣(例如被圍住時威脅每動一格就換一個逃跑目標)，不重複寫
		trace.captureFailure(currentTripId, reason,
			reason + "|" + searchStartX + "," + searchStartY + "," + searchStartZ + "|" + res.stats().expandedNodes(), input);
	}

	/** 路算出來了但走不下去：搜尋本身沒有問題，只傾印這一趟的逐 tick 紀錄。 */
	private void captureExecFailure(String reason) {
		trace.captureFailure(currentTripId, reason, reason + "|" + feet().toShortString(), null);
	}

	private void logSearchResult(SearchResult res) {
		if (log == null) return;
		boolean changesTerrain = res.breakCount() + res.placeCount() > 0;
		boolean important = (res.status() != SearchResult.Status.REACHED && res.status() != SearchResult.Status.PARTIAL)
			|| res.phase() == 2 || changesTerrain;
		long now = clock.getAsLong();
		if (!important && now - lastSearchLogClock < LOG_COALESCE_INTERVAL) {
			coalescedSearchCount++;
			coalescedSlowest = Math.max(coalescedSlowest, lastSearchTook);
			return;
		}
		lastSearchLogClock = now;
		SearchResult.SearchStats st = res.stats();
		Kv kv = Kv.of()
			.put("trip", currentTripId)
			.put("start", searchStartX + "," + searchStartY + "," + searchStartZ);
		if (searchGoal != null) kv.quoted("goal", Goal.describe(searchGoal));
		kv.put("status", res.status().name().toLowerCase(Locale.ROOT))
			.put("phase", res.phase());
		if (res.phase1StopReason() != null) kv.put("p1_stop", res.phase1StopReason());
		if (res.undiagnosed()) kv.put("undiagnosed", true);
		kv.put("source", lastTally.source().name().toLowerCase(Locale.ROOT))
			.put("wait", lastSearchTook);
		if (lastRoadPlanMillis >= 0) kv.put("plan_ms", lastRoadPlanMillis);
		kv
			.put("expanded", st.expandedNodes())
			.put("budget", st.budget())
			.put("len", res.steps().size())
			.put("breaks", res.breakCount())
			.put("places", res.placeCount());
		if (changesTerrain) kv.quoted("plan", plannedChanges(res.steps()));
		if (lastTally.gentlerRoute() > 0) kv.put("gentler_nodes", lastTally.gentlerRoute());
		if (lastTally.returnTrip() > 0) kv.put("return_nodes", lastTally.returnTrip());
		if (st.rejectedProtected() > 0) kv.put("rej_protected", st.rejectedProtected());
		if (st.rejectedMissingTool() > 0) kv.put("rej_missing_tool", st.rejectedMissingTool());
		if (st.rejectedNoScaffold() > 0) kv.put("rej_no_scaffold", st.rejectedNoScaffold());
		if (st.rejectedDanger() > 0) kv.put("rej_danger", st.rejectedDanger());
		if (st.rejectedBreath() > 0) kv.put("rej_breath", st.rejectedBreath());
		if (st.rejectedUnloaded() > 0) kv.put("rej_unloaded", st.rejectedUnloaded());
		if (st.rejectedFallLimit() > 0) kv.put("rej_fall", st.rejectedFallLimit());
		if (!res.missingDrivers().isEmpty()) kv.put("missing_driver", res.missingDrivers().toString());
		if (coalescedSearchCount > 0) {
			kv.put("coalesced", coalescedSearchCount).put("coalesced_wait", coalescedSlowest);
			coalescedSearchCount = 0;
			coalescedSlowest = 0;
		}
		log.log(ActionLog.Source.system, "nav_search", kv.toString());
	}

	/** 路線打算動哪些格子：每個要挖放的步驟一段，寫動作與各格({@code place@} 放、{@code break@} 挖)。 */
	private static String plannedChanges(List<PathStep> steps) {
		StringBuilder sb = new StringBuilder();
		for (PathStep step : steps) {
			if (step.changes().isEmpty()) continue;
			if (!sb.isEmpty()) sb.append(" | ");
			sb.append(step.kind()).append(changedCells(step));
		}
		return sb.toString();
	}

	private static String changedCells(PathStep step) {
		StringBuilder sb = new StringBuilder();
		for (PathStep.BlockChange c : step.changes()) {
			sb.append(c.kind() == PathStep.BlockChange.ChangeKind.PLACE ? " place@" : " break@")
				.append(c.x()).append(',').append(c.y()).append(',').append(c.z());
		}
		return sb.toString();
	}

	/**
	 * 到了就結案，不等最後一步的驅動回報做完：人站在這一步的終點時把它當成走完、記下挖放，事後對照世界不缺這一步。
	 */
	private void recordFinalStep(Minecraft mc) {
		if (!hasRoute() || stepIndex >= route.size()) return;
		PathStep step = route.get(stepIndex);
		BlockPos f = feet(mc);
		if (step.toX() != f.getX() || step.toY() != f.getY() || step.toZ() != f.getZ()) return;
		logStepChanges(step);
	}

	/** 有挖放的一步做完了：記下動作、花了幾個 tick 與動到的格子(天然方塊也記)，事後能對照世界實際少了、多了什麼。 */
	private void logStepChanges(PathStep done) {
		if (log == null || done.changes().isEmpty()) return;
		log.log(ActionLog.Source.system, "nav_step", Kv.of().put("trip", currentTripId).put("kind", done.kind())
			.quoted("cells", changedCells(done).trim()).put("ticks", stepAge).toString());
	}

	private void logTripEnd(Minecraft mc, NavOutcome out, boolean failure) {
		if (log == null) return;
		long elapsed = Math.max(0, clock.getAsLong() - tripStartClock);
		BlockPos pos = feet(mc);
		Kv kv = Kv.of()
			.put("trip", currentTripId)
			.put("ticks", elapsed)
			.put("replans", tripReplanTotal)
			.put("pos", pos.getX() + "," + pos.getY() + "," + pos.getZ())
			.raw(out.summary());
		if (coalescedSearchCount > 0) {
			kv.put("coalesced", coalescedSearchCount).put("coalesced_wait", coalescedSlowest);
			coalescedSearchCount = 0;
			coalescedSlowest = 0;
		}
		log.log(ActionLog.Source.system, failure ? "nav_trip_failed" : "nav_trip", kv.toString());
	}
}
