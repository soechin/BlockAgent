package blockagent.game;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.pathing.goals.Goal;
import baritone.api.utils.input.Input;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import blockagent.core.nav.PathRules;
import net.minecraft.world.level.block.Blocks;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Baritone 的存取與固定設定(docs/SPEC.md S1.4)。 */
public final class Bari {
	private static Consumer<Minecraft> beforePath = _ -> {};
	private static Supplier<PathRules> rules = () -> PathRules.FREE;
	private static BooleanSupplier userLooking = () -> false;
	private static Predicate<BlockPos> plannedCell = _ -> false;
	/**
	 * 破塊尋路額外懲罰(Baritone 預設 2.0 tick，穿 1×2 石牆只比走路貴 ~5 格)；
	 * 設 65.0 tick 讓有礦道或城門可走時優先走既有通道，並維持只略低於放方塊代價(3 tick 差)，
	 * 避免玩家拿鎬面面對 2 格石階卻去挖地板而非墊腳上坎。
	 */
	public static final double BLOCK_BREAK_ADDITIONAL_PENALTY = 65.0d;
	/**
	 * 尋路放置方塊代價(Baritone 預設 20.0 tick，低於長距離繞路成本)。
	 * 依 Baritone {@code ActionCosts}(走路約 4.63 tick/格、疾走約 3.56 tick/格)推算，設 68.0 tick
	 * 約相當於平地走 15–19 格，使疊 3–4 格翻越城牆(約 220–290 tick)高於繞行 20+ 格走城門，
	 * 且保持高於 {@link #BLOCK_BREAK_ADDITIONAL_PENALTY}、遠低於 {@code COST_INF}，無路可走時仍可墊腳脫困。
	 */
	public static final double BLOCK_PLACEMENT_PENALTY = 68.0d;

	/**
	 * 往上墊這麼多格以上才算高處：{@link #BLOCK_PLACEMENT_PENALTY} 下每墊一格約 74 tick，
	 * Baritone 的啟發值每往上一格只估約 2.5 tick(javap baritone {@code GoalYLevel.calculate}：{@code JUMP_ONE_BLOCK_COST})，
	 * 差額要靠展開周圍的平地補足。4 格(翻牆)以內多展開的範圍 2 秒內算得完；
	 * 再高就得把方圓上百格都展開，搜尋必定逾時而回報無路。確定要墊這麼高的任務用 {@code Task.cheapScaffold} 改回預設成本。
	 */
	public static final int TALL_CLIMB_BLOCKS = 5;

	private Bari() {
	}

	public static IBaritone b() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}

	public static void applySettings() {
		Settings s = BaritoneAPI.getSettings();
		s.chatControl.value = false;
		s.chatControlAnyway.value = false;
		s.prefixControl.value = false;
		s.allowInventory.value = false;
		s.allowParkour.value = false;
		s.allowParkourPlace.value = false;
		s.allowWaterBucketFall.value = false;
		PathRules want = rules.get();
		s.freeLook.value = userLooking.getAsBoolean();
		s.chatDebug.value = false;
		s.desktopNotifications.value = false;
		// 走路的一方(任務；自衛、撤退期間只用走的)的要求由這裡統一套用(docs/ARCHITECTURE.md §5)
		s.allowBreak.value = want.breaks();
		s.allowPlace.value = want.places();
		s.allowSprint.reset();
		if (!want.sprints()) s.allowSprint.value = false;
		s.maxFallHeightNoWater.reset();
		s.maxFallHeightNoWater.value = Math.max(s.maxFallHeightNoWater.value, want.maxFall());
		s.blockBreakAdditionalPenalty.value = BLOCK_BREAK_ADDITIONAL_PENALTY;
		s.blockPlacementPenalty.value = placementPenalty(s, want);
		// 不拿劍挖方塊，避免拿劍砍樹、挖石頭耗損耐久
		s.useSwordToMine.value = false;
		// 尋路避開敵對生物(S9.1b)：8 格內有怪的路線成本較高。Baritone 已排除沒生氣的終界使者、殭屍化豬布林和亮處的蜘蛛
		s.avoidance.value = true;
		// 傳送門方塊 Baritone 當成空氣，一般走路不准穿過，只有進門任務可以(S4.2k)
		s.blocksToAvoid.value = want.portals() ? List.of() : List.of(Blocks.NETHER_PORTAL);
	}

	/** Baritone 尋路時自己按右鍵墊腳：放置紀錄用來分辨這種放置。 */
	public static boolean placingForPath() {
		return placingForPath(null);
	}

	/**
	 * 判斷目前 {@code pos} 的放置是否屬於 Baritone 尋路墊腳(不含建造目標本身)，
	 * 供所有權帳本區分「可被尋路清掉的墊腳」與「禁拆的正式建築」；僅於 client thread 呼叫。
	 */
	public static boolean placingForPath(BlockPos pos) {
		IBaritone baritone = b();
		if (!baritone.getInputOverrideHandler().isInputForcedDown(Input.CLICK_RIGHT)
			|| !baritone.getPathingBehavior().isPathing()) {
			return false;
		}
		return pos == null || !plannedCell.test(pos);
	}

	/** Baritone 可以拿來墊腳的物品清單(唯讀)。 */
	public static List<net.minecraft.world.item.Item> throwawayItems() {
		return BaritoneAPI.getSettings().acceptableThrowawayItems.value;
	}

	/** 現在的設定准不准尋路放方塊墊腳。 */
	public static boolean mayPlace() {
		return BaritoneAPI.getSettings().allowPlace.value;
	}

	/** 開始尋路前在 client thread 做的準備(把墊腳方塊換上快捷列，讓 Baritone 第一次算路就讀得到)；由 {@code Agent} 接上。 */
	public static void beforePath(Consumer<Minecraft> prepare) {
		beforePath = prepare;
	}

	/**
	 * 由 {@code Agent} 接上，都只在 client thread 呼叫。
	 *
	 * @param want        走路的一方現在的要求
	 * @param looking     使用者是不是正在用滑鼠看別的地方
	 * @param taskPlanned 這一格是不是任務自己預計要蓋的(不算尋路墊腳)
	 */
	public static void host(Supplier<PathRules> want, BooleanSupplier looking, Predicate<BlockPos> taskPlanned) {
		rules = want;
		userLooking = looking;
		plannedCell = taskPlanned;
	}

	public static void path(Goal goal) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null && !goal.isInGoal(playerFeet())) beforePath.accept(mc);
		b().getCustomGoalProcess().setGoalAndPath(goal);
	}

	private static double placementPenalty(Settings s, PathRules want) {
		return want.cheapScaffold() ? s.blockPlacementPenalty.defaultValue : BLOCK_PLACEMENT_PENALTY;
	}

	/** 每 20 tick 檢查一次，被改動就改回去。 */
	public static void enforceSettings(long tick) {
		if (tick % 20 != 0) return;
		Settings s = BaritoneAPI.getSettings();
		PathRules want = rules.get();
		if (s.chatControl.value || s.chatControlAnyway.value || s.prefixControl.value || s.allowInventory.value
			|| s.allowParkour.value || s.allowParkourPlace.value || s.allowWaterBucketFall.value
			|| s.blockBreakAdditionalPenalty.value != BLOCK_BREAK_ADDITIONAL_PENALTY
			|| s.blockPlacementPenalty.value != placementPenalty(s, want)
			|| !s.avoidance.value || s.blocksToAvoid.value.contains(Blocks.NETHER_PORTAL) == want.portals()
			|| s.chatDebug.value || s.desktopNotifications.value || s.useSwordToMine.value) {
			applySettings();
		}
	}

	/**
	 * 走路時鏡頭跟著前進方向(freeLook=false)；使用者用滑鼠看別的地方時改成 true，
	 * Baritone 只改移動方向、不動鏡頭(S1.4、S8.2a)。
	 */
	public static void syncFreeLook(boolean userLooking) {
		Settings s = BaritoneAPI.getSettings();
		if (s.freeLook.value != userLooking) s.freeLook.value = userLooking;
	}

	/** 取消所有 Baritone 尋路行為並清空輸入覆蓋(S8.2 第 2 步)。 */
	public static void stopAll() {
		IBaritone b = b();
		b.getPathingBehavior().cancelEverything();
		// setGoal(null) 不會把流程狀態清掉(isActive 仍是 true)，要用 onLostControl
		b.getCustomGoalProcess().onLostControl();
		b.getInputOverrideHandler().clearAllKeys();
	}

	/**
	 * 裝的是不是 unoptimized 版的 Baritone(H10)。混淆版(baritone-standalone-fabric)的類別名稱被改掉了，
	 * 模組的 Baritone Mixin 會靜默略過，守門員在尋路時就不會生效，所以啟動時要明講。
	 */
	public static boolean mixinTargetsPresent() {
		ClassLoader cl = Bari.class.getClassLoader();
		for (String c : new String[]{"baritone.pathing.movement.CalculationContext", "baritone.pathing.movement.Movement",
			"baritone.utils.ToolSet", "baritone.utils.pathing.Avoidance",
			"baritone.pathing.calc.AStarPathFinder", "baritone.pathing.path.PathExecutor",
			"baritone.pathing.movement.movements.MovementTraverse"}) {
			try {
				Class.forName(c, false, cl);
			} catch (ClassNotFoundException | LinkageError e) {
				return false;
			}
		}
		return true;
	}

	public static boolean busy() {
		return isWalking();
	}

	/** 走路尋路(CustomGoalProcess 或 PathingBehavior)是否正在進行中(不含挖掘/建造高階流程)。 */
	public static boolean isWalking() {
		IBaritone b = b();
		return b.getCustomGoalProcess().isActive() || b.getPathingBehavior().isPathing();
	}

	/** CustomGoalProcess 是否正在執行目標。 */
	public static boolean hasWalkGoal() {
		return b().getCustomGoalProcess().isActive();
	}

	/** 走路尋路是否正在執行或背景規劃中(含已有路徑或進行中的尋路任務)。 */
	public static boolean isWalkingOrPlanning() {
		IBaritone b = b();
		var pathing = b.getPathingBehavior();
		return b.getCustomGoalProcess().isActive() || pathing.hasPath() || pathing.getInProgress().isPresent();
	}

	/** Baritone 認定的玩家腳部方塊座標(薄地板、半磚上與 {@code player.blockPosition()} 可能差一格)。 */
	public static BlockPos playerFeet() {
		return b().getPlayerContext().playerFeet();
	}

	/** 目前是否有正在執行的路徑。 */
	public static boolean hasCurrentPath() {
		return b().getPathingBehavior().getCurrent() != null;
	}

	/** 目前正在執行的路徑終點，無進行中路徑時回傳 {@code null}。 */
	public static BlockPos currentDestination() {
		var current = b().getPathingBehavior().getCurrent();
		return current == null ? null : current.getPath().getDest();
	}

	/**
	 * 讀取目前路徑從下一步起最多 {@code maxSteps} 步的標準 {@link BlockPos}(去除 {@code BetterBlockPos} 的自訂 hashCode 差異)。
	 * 無進行中路徑時回傳空清單。
	 */
	public static List<BlockPos> upcomingPath(int maxSteps) {
		var executor = b().getPathingBehavior().getCurrent();
		if (executor == null || maxSteps <= 0) return List.of();
		var positions = executor.getPath().positions();
		int first = executor.getPosition() + 1;
		int limit = Math.min(first + maxSteps, positions.size());
		if (first >= limit) return List.of();
		List<BlockPos> out = new java.util.ArrayList<>(limit - first);
		for (int i = first; i < limit; i++) {
			BlockPos node = positions.get(i);
			out.add(new BlockPos(node.getX(), node.getY(), node.getZ()));
		}
		return out;
	}

	/** 目前正在執行的一步是否可安全取消並重算路徑。 */
	public static boolean safeToReplan() {
		var executor = b().getPathingBehavior().getCurrent();
		if (executor == null) return false;
		var movements = executor.getPath().movements();
		return executor.getPosition() < movements.size() && movements.get(executor.getPosition()).safeToCancel();
	}

	/** 嘗試取消尋路行為並回報是否立即取消成功(部分步驟會等當前移動結束)。 */
	public static boolean cancelPathing() {
		return b().getPathingBehavior().cancelEverything();
	}

	/**
	 * 遊戲關閉時關掉 Baritone 的執行緒池。它的執行緒不是 daemon，不關的話 JVM 不會結束，
	 * 26.3 的 ClientShutdownWatchdog 會因此產生一份 crash report。
	 */
	public static void shutdownExecutor() {
		try {
			Object ex = Class.forName("baritone.Baritone").getMethod("getExecutor").invoke(null);
			if (ex instanceof java.util.concurrent.ExecutorService es) es.shutdownNow();
		} catch (ReflectiveOperationException | RuntimeException e) {
			blockagent.BlockAgentMod.LOG.warn("關閉 Baritone 執行緒池失敗：{}", e.toString());
		}
	}
}
