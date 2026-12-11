package blockagent.game.nav.baritone;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.pathing.movement.IMovement;
import baritone.api.utils.input.Input;
import baritone.pathing.movement.Movement;
import baritone.utils.BlockStateInterface;
import blockagent.core.nav.Goal;
import blockagent.core.nav.PathRules;
import blockagent.game.nav.Nav;
import blockagent.game.nav.PathPolicy;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** 用 Baritone 實作的 {@link Nav}：Baritone 的存取與固定設定(docs/SPEC.md S1.4)。 */
public final class BaritoneNav implements Nav {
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
	 * <p>
	 * 這個成本下每墊一格約 74 tick，Baritone 的啟發值每往上一格只估約 2.5 tick
	 * (javap baritone {@code GoalYLevel.calculate}：{@code JUMP_ONE_BLOCK_COST})，差額要靠展開周圍的平地補足。
	 * 4 格(翻牆)以內多展開的範圍 2 秒內算得完；再高就得把方圓上百格都展開，搜尋必定逾時而回報無路，
	 * 所以 {@link Nav#TALL_CLIMB_BLOCKS} 定在 5，{@link PathRules#cheapScaffold} 把成本改回 Baritone 的預設值。
	 */
	public static final double BLOCK_PLACEMENT_PENALTY = 68.0d;
	/**
	 * Baritone 判斷腳在哪一格時把玩家高度加這麼多(javap baritone IPlayerContext.playerFeet：y + 0.1251，
	 * 腳那格是半磚時再往上一格)。地板頂面低於 1 − 0.1251 的薄地板(地毯、床、樓梯低的那半)，Baritone 認定腳就在地板那格。
	 */
	static final double FEET_OFFSET = 0.1251;
	private static final Logger LOG = LoggerFactory.getLogger("blockagent");

	private final Supplier<PathPolicy> source;
	private volatile PathPolicy policy;
	private final BooleanSupplier userLooking;
	private final Predicate<BlockPos> plannedCell;
	private final Consumer<Minecraft> beforePath;

	/**
	 * 參數都只在 client thread 呼叫。
	 *
	 * @param source      合成最新的一份 {@link PathPolicy}；AI 沒在執行時回 null
	 * @param userLooking 使用者是不是正在用滑鼠看別的地方
	 * @param plannedCell 這一格是不是任務自己預計要蓋的(不算尋路墊腳)
	 * @param beforePath  開始尋路前的準備(把墊腳方塊換上快捷列，讓 Baritone 第一次算路就讀得到)
	 */
	public BaritoneNav(Supplier<PathPolicy> source, BooleanSupplier userLooking, Predicate<BlockPos> plannedCell,
					   Consumer<Minecraft> beforePath) {
		this.source = source;
		this.userLooking = userLooking;
		this.plannedCell = plannedCell;
		this.beforePath = beforePath;
	}

	/** Baritone 本體；只給這個套件、Baritone Mixin 與遊戲測試用。 */
	public static IBaritone baritone() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}

	@Override
	public void go(Goal goal) {
		sync();
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null) {
			BlockPos feet = feet();
			if (!goal.reached(feet.getX(), feet.getY(), feet.getZ())) beforePath.accept(mc);
		}
		baritone().getCustomGoalProcess().setGoalAndPath(BaritoneGoals.of(goal));
	}

	/** 取消所有 Baritone 尋路行為並清空輸入覆蓋(S8.2 第 2 步)。 */
	@Override
	public void stop() {
		IBaritone b = baritone();
		b.getPathingBehavior().cancelEverything();
		// setGoal(null) 不會把流程狀態清掉(isActive 仍是 true)，要用 onLostControl
		b.getCustomGoalProcess().onLostControl();
		b.getInputOverrideHandler().clearAllKeys();
	}

	/** 走路尋路(CustomGoalProcess 或 PathingBehavior)是否正在進行中(不含挖掘/建造高階流程)。 */
	@Override
	public boolean busy() {
		IBaritone b = baritone();
		return b.getCustomGoalProcess().isActive() || b.getPathingBehavior().isPathing();
	}

	@Override
	public boolean hasGoal() {
		return baritone().getCustomGoalProcess().isActive();
	}

	@Override
	public boolean planning() {
		IBaritone b = baritone();
		var pathing = b.getPathingBehavior();
		return b.getCustomGoalProcess().isActive() || pathing.hasPath() || pathing.getInProgress().isPresent();
	}

	@Override
	public boolean hasRoute() {
		return baritone().getPathingBehavior().getCurrent() != null;
	}

	@Override
	public BlockPos routeEnd() {
		var current = baritone().getPathingBehavior().getCurrent();
		return current == null ? null : current.getPath().getDest();
	}

	/** 回傳標準的 {@link BlockPos}(去除 {@code BetterBlockPos} 的自訂 hashCode 差異)。 */
	@Override
	public List<BlockPos> routeAhead(int steps) {
		var executor = baritone().getPathingBehavior().getCurrent();
		if (executor == null || steps <= 0) return List.of();
		var positions = executor.getPath().positions();
		int first = executor.getPosition() + 1;
		int limit = Math.min(first + steps, positions.size());
		if (first >= limit) return List.of();
		List<BlockPos> out = new ArrayList<>(limit - first);
		for (int i = first; i < limit; i++) {
			BlockPos node = positions.get(i);
			out.add(new BlockPos(node.getX(), node.getY(), node.getZ()));
		}
		return out;
	}

	@Override
	public boolean canReroute() {
		var executor = baritone().getPathingBehavior().getCurrent();
		if (executor == null) return false;
		var movements = executor.getPath().movements();
		return executor.getPosition() < movements.size() && movements.get(executor.getPosition()).safeToCancel();
	}

	/** 這一段路走完還不到 {@code steps} 步時接著看下一段；下一段還沒算好而這一段的終點不是目標，就當成要用手。 */
	@Override
	public boolean handsFree(int steps) {
		IBaritone b = baritone();
		var keys = b.getInputOverrideHandler();
		if (keys.isInputForcedDown(Input.CLICK_LEFT) || keys.isInputForcedDown(Input.CLICK_RIGHT)) return false;
		var current = b.getPathingBehavior().getCurrent();
		if (current == null) return false;
		BlockStateInterface world = new BlockStateInterface(b.getPlayerContext());
		var path = current.getPath();
		int seen = stepsWithoutHands(path.movements(), current.getPosition(), steps, world);
		if (seen < 0) return false;
		if (seen >= steps || path.getGoal().isInGoal(path.getDest())) return true;
		var next = b.getPathingBehavior().getNext();
		return next != null && stepsWithoutHands(next.getPath().movements(), 0, steps - seen, world) >= 0;
	}

	/** 從第 {@code from} 步起最多看 {@code limit} 步，回傳看了幾步；其中有一步要挖或要放方塊回 -1。 */
	private static int stepsWithoutHands(List<IMovement> movements, int from, int limit, BlockStateInterface world) {
		int seen = 0;
		for (int i = from; i < movements.size() && seen < limit; i++) {
			Movement step = (Movement) movements.get(i);
			if (!step.toBreak(world).isEmpty() || !step.toPlace(world).isEmpty()) return -1;
			seen++;
		}
		return seen;
	}

	@Override
	public boolean cancel() {
		return baritone().getPathingBehavior().cancelEverything();
	}

	@Override
	public BlockPos feet() {
		return baritone().getPlayerContext().playerFeet();
	}

	@Override
	public boolean feetInFloor(Level level, BlockPos floor) {
		var state = level.getBlockState(floor);
		if (state.getBlock() instanceof SlabBlock) return false;
		var shape = state.getCollisionShape(level, floor);
		return !shape.isEmpty() && shape.max(Direction.Axis.Y) + FEET_OFFSET < 1;
	}

	/** 供所有權帳本區分「可被尋路清掉的墊腳」與「禁拆的正式建築」。 */
	@Override
	public boolean placing(BlockPos pos) {
		IBaritone b = baritone();
		return b.getInputOverrideHandler().isInputForcedDown(Input.CLICK_RIGHT) && b.getPathingBehavior().isPathing()
			&& (pos == null || !plannedCell.test(pos));
	}

	@Override
	public List<Item> scaffoldItems() {
		return BaritoneAPI.getSettings().acceptableThrowawayItems.value;
	}

	@Override
	public PathPolicy policy() {
		return policy;
	}

	@Override
	public void sync() {
		PathPolicy latest = source.get();
		policy = latest;
		apply(latest == null ? PathRules.FREE : latest.rules());
	}

	private void apply(PathRules want) {
		Settings s = BaritoneAPI.getSettings();
		s.chatControl.value = false;
		s.chatControlAnyway.value = false;
		s.prefixControl.value = false;
		s.allowInventory.value = false;
		s.allowParkour.value = false;
		s.allowParkourPlace.value = false;
		s.allowWaterBucketFall.value = false;
		s.freeLook.value = userLooking.getAsBoolean();
		s.chatDebug.value = false;
		s.desktopNotifications.value = false;
		// 走路的一方(任務；自衛、撤退期間只用走的)的要求由這裡統一套用(docs/ARCHITECTURE.md §5)
		s.allowBreak.value = want.breaks();
		s.allowPlace.value = want.places();
		// 每個 tick 都會套用一次，各設定只指定一次(不先還原再改)：尋路執行緒不會讀到中間值
		s.allowSprint.value = want.sprints() && s.allowSprint.defaultValue;
		s.maxFallHeightNoWater.value = Math.max(s.maxFallHeightNoWater.defaultValue, want.maxFall());
		s.blockBreakAdditionalPenalty.value = BLOCK_BREAK_ADDITIONAL_PENALTY;
		s.blockPlacementPenalty.value = want.cheapScaffold() ? s.blockPlacementPenalty.defaultValue : BLOCK_PLACEMENT_PENALTY;
		// 不拿劍挖方塊，避免拿劍砍樹、挖石頭耗損耐久
		s.useSwordToMine.value = false;
		// 尋路避開敵對生物(S9.1b)：8 格內有怪的路線成本較高。Baritone 已排除沒生氣的終界使者、殭屍化豬布林和亮處的蜘蛛
		s.avoidance.value = true;
		// 傳送門方塊 Baritone 當成空氣，一般走路不准穿過，只有進門任務可以(S4.2k)
		s.blocksToAvoid.value = want.portals() ? List.of() : List.of(Blocks.NETHER_PORTAL);
	}

	/** Baritone 的 {@code freeLook}：true 時只改移動方向、不動鏡頭(S1.4、S8.2a)。 */
	@Override
	public void freeLook(boolean looking) {
		Settings s = BaritoneAPI.getSettings();
		if (s.freeLook.value != looking) s.freeLook.value = looking;
	}

	/**
	 * 裝的是不是 unoptimized 版的 Baritone(H10)。混淆版(baritone-standalone-fabric)的類別名稱被改掉了，
	 * 模組的 Baritone Mixin 會靜默略過，守門員在尋路時就不會生效，所以啟動時要明講。
	 */
	public static boolean mixinTargetsPresent() {
		ClassLoader cl = BaritoneNav.class.getClassLoader();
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

	/**
	 * 遊戲關閉時關掉 Baritone 的執行緒池。它的執行緒不是 daemon，不關的話 JVM 不會結束，
	 * 26.3 的 ClientShutdownWatchdog 會因此產生一份 crash report。
	 */
	public static void shutdownExecutor() {
		try {
			Object ex = Class.forName("baritone.Baritone").getMethod("getExecutor").invoke(null);
			if (ex instanceof java.util.concurrent.ExecutorService es) es.shutdownNow();
		} catch (ReflectiveOperationException | RuntimeException e) {
			LOG.warn("關閉 Baritone 執行緒池失敗：{}", e.toString());
		}
	}
}
