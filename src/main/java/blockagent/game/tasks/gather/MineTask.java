package blockagent.game.tasks.gather;

import blockagent.game.step.Kit;
import blockagent.game.world.TaskPolicy;
import blockagent.game.world.WorkSite;
import blockagent.core.OwnershipLedger;
import blockagent.core.StuckPolicy;
import blockagent.core.items.ItemMatcher;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.Outcome;
import blockagent.core.world.BlueprintPlanner;
import blockagent.core.world.BlueprintPlanner.Coord;
import blockagent.core.world.BlueprintPlanner.PillarWorld;
import blockagent.core.world.BlueprintPlanner.ScaffoldGoal;
import blockagent.core.world.MinePlanner;
import blockagent.game.ActionLog;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.act.BreakBlock;
import blockagent.game.nav.Goals;
import blockagent.game.nav.Nav;
import blockagent.game.nav.NavWindow;
import blockagent.game.scan.BlockDrops;
import blockagent.game.scan.BlockScan;
import blockagent.game.scan.HazardScan;
import blockagent.game.scan.Reach;
import blockagent.game.scan.TaggedBlocks;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.tasks.Task;
import blockagent.game.world.Creative;
import blockagent.game.world.RuleGuard;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 找到指定方塊，走過去、挖、撿起來，直到數量達到(mine)。
 * <p>
 * 全面由本任務自行掃描目標、規劃站位與挖掘，導航僅負責點對點移動：
 * 整棵樹(26 鄰接原木群集)由下往上砍完再換下一棵、高處殘幹自動搭單格鷹架並於收尾時由上往下拆除，
 * 掉落物卡在天然樹葉上時先打掉支撐樹葉再撿起；{@code search=true} 且周圍找不到目標時改沿外擴航點尋路探索新區塊。
 * <p>
 * 流程是一輪一輪的({@link #nextRound})：挑一個目標 → 現在動得了手就挖(目標本身，或擋住視線的天然方塊)，
 * 否則往搆得到的地方走一段({@link #approach}) → 數量夠了交給 {@link MineFinish} 收尾。
 */
public final class MineTask extends Task {
	private static final int SEARCH_SCAN_RADIUS = 48;
	private static final int TREE_SCAN_CAP = 512;
	private static final int LOCAL_SCAN_CAP = 64;
	static final int MAX_STAND_GOALS = 16;
	/**
	 * 一格最多挖 15 秒(站穩時的 tick)：空手挖石頭(硬度 1.5、工具不對)要 1.5×100 = 150 tick = 7.5 秒
	 * (javap 26.3 {@code BlockBehaviour.getDestroyProgress}：工具不對時除以 100)，取兩倍。
	 * 設計取捨：超過多半是挖不動的。離地或頭在水裡時原版挖得慢({@code Player.getDestroySpeed})，期限照 {@link BreakBlock#stancePace} 換算，
	 * 例如水底挖黑曜石(鑽石鎬 188 tick，頭在水裡 938 tick)照樣挖完；{@code BreakBlock} 自己的確認期限也一樣換算。
	 */
	private static final int MAX_DIG_TICKS = 15 * 20;
	/** 導航單次搭鷹架柱上限高度：BLOCK_PLACEMENT_PENALTY=68 下一次疊 4 格穿透樹葉易超過 2 秒 A* 逾時，每次最多墊 2 格。 */
	private static final int MAX_SCAFFOLD_STEP_HEIGHT = 2;
	/** 單一目標分段趨近/搭柱次數上限(8 次可往上攀升 16 格，同時防止原地來回震盪)。 */
	static final int MAX_APPROACH_STEPS = 8;
	/** 外圍探索環半徑(格)：搭配 48 格掃描半徑可覆蓋起點周圍約 168 格。 */
	private static final int[] EXPLORE_RINGS = {40, 80, 120};
	/** 單一探索航點水平距離小於此值即視為已抵達，切換下一點。 */
	private static final int EXPLORE_ARRIVE_DIST_SQ = 8 * 8;
	/** 單一探索航點最長步行時間(25 秒)，逾時改探下一方向避免卡在地形死角。 */
	private static final int EXPLORE_WAYPOINT_TICKS = 25 * 20;
	/** 邊探索邊找目標：每 10 tick 掃一次(掃 48 格半徑不便宜，半秒一次夠即時)。 */
	private static final int EXPLORE_SCAN_INTERVAL = 10;
	/**
	 * 連續這麼多個目標(或探索航點)導航都走不到、人沒離開原地、也沒挖到東西，就當作受困
	 * (設計取捨：一兩個走不到可能只是那幾個目標的位置不好，連 5 個都走不到才認定。
	 * 未驗證：沒有量過這個值；放大會在真的困住時多試幾個目標才結束)。
	 */
	public static final int STRANDED_TARGETS = 5;
	/** 腳下支撐檢查的垂直偏移(格；玩家站在方塊頂面時 {@code getY() - 0.05} 落在所踩方塊格內)。 */
	private static final double SUPPORT_Y_EPS = 0.05;
	/** 腳下支撐投影水平邊界縮減(格；避免僅擦到相鄰方塊邊線的浮點誤差誤判為正在踩著)。 */
	private static final double SUPPORT_BOX_EPS = 1e-4;
	/** 地下採集空間判定：檢查頭頂幾格內是否有實心天花板(設計取捨：區分地下洞穴與露天平台/地表單礦)。 */
	private static final int CAVITY_CEILING_CHECK = 4;
	/**
	 * 連續這麼多個目標挖掉後都沒有實收目標物品(掉落物掉下虛空、被水流沖走或卡死)，就停下回報 {@code PATH_BLOCKED}
	 * (設計取捨：避免在懸空平台或岩漿邊把整片礦都挖掉卻顆粒無收)。
	 */
	static final int DRY_BREAK_LIMIT = 6;
	/** 沒有站位可走，也搭不了鷹架上去。 */
	static final Outcome NO_STAND = Outcome.changed(ErrorCode.PATH_BLOCKED, "no place to stand");
	/** 導航試過了走不到。 */
	static final Outcome NO_PATH = Outcome.changed(ErrorCode.PATH_BLOCKED, "no path");
	/**
	 * 導航算到搜尋預算用完還沒有結論(要挖太多或太遠)：沒有證明無路，人也不一定被困住，
	 * 所以不算進 {@link #STRANDED_TARGETS}，結案時分開回報。
	 */
	static final Outcome SEARCH_GAVE_UP = Outcome.changed(ErrorCode.PATH_BLOCKED, "path search ran out of budget");
	/** 這一格挖到期限還沒掉。 */
	static final Outcome DIG_TOO_SLOW = Outcome.changed(ErrorCode.TIMEOUT, "took too long to break");
	/** 這一格被規矩擋下。 */
	static final Outcome DIG_REFUSED = Outcome.changed(ErrorCode.RULE_PROTECTED_BLOCK, "may not break");
	/** 這一格挖下去不安全(腳下支撐、貼著岩漿或撐著受保護方塊)。 */
	static final Outcome DIG_UNSAFE = Outcome.changed(ErrorCode.PATH_BLOCKED, "unsafe to break");

	private static BlockState blockAt(Level level, BlockPos pos) {
		return level.getBlockState(pos);
	}

	/** 走去搆某一格(目標，或卡住掉落物的樹葉)走到哪了：走了幾段、站位走不到是不是該改搭鷹架。 */
	static final class Approach {
		private int segments;
		private boolean pillar;

		void reset() {
			segments = 0;
			pillar = false;
		}
	}

	private final List<Block> blocks;
	private final Set<Block> blockSet;
	private final Set<Item> targetYieldItems;
	private final Set<Item> protectedTargetItems;
	private final String label;
	private final int count;
	private final int radius;
	private final boolean search;
	private final boolean treeTarget;
	/** 尋路執行緒會讀：指定附魔或耐久篩選工具(不可變物件，執行緒安全)。 */
	private final ItemMatcher toolMatcher;
	private final MineFinish finish;

	private volatile BlockPos origin;
	private Map<String, Integer> invBefore = Map.of();
	private boolean creativeMode;
	private int targetCountBefore;
	private int collected;
	private int batchStartMined;
	private int batchStartCollected;
	private int dryBreaks;
	private int mined;
	private String failSummary = "";
	/**
	 * 客戶端預測挖掉、伺服器還沒回送的目標。伺服器不接受時會把那一格放回來
	 * (javap 26.3 {@code ServerGamePacketListenerImpl.handlePlayerAction} 回送那一格)，所以預測的那一刻先算進 {@link #mined}，回送是原來的方塊再退掉；
	 * 期限內沒有收到回送則退掉並記進 {@link #unconfirmed}(R153)。
	 */
	private final Map<BlockPos, Long> unsettled = new HashMap<>();
	/** 被伺服器放回來的目標：這次任務不再挑。 */
	private final Set<BlockPos> putBack = new HashSet<>();
	/** 超過確認期限仍沒收到伺服器回送的目標：不照預測計入 {@link #mined}，這次任務不再挑(R153)。 */
	private final Set<BlockPos> unconfirmed = new LinkedHashSet<>();

	// 局部挖掘、礦脈群集擴孔與整棵樹砍伐狀態
	private final Set<BlockPos> activeCluster = new LinkedHashSet<>();
	private final List<BlockPos> noPathTargets = new ArrayList<>();
	private final List<BlockPos> noStandTargets = new ArrayList<>();
	/** 導航搜尋預算用完、沒有結論的目標({@link #SEARCH_GAVE_UP})。 */
	private final List<BlockPos> tooFarTargets = new ArrayList<>();
	private final Set<BlockPos> unreachableSet = new HashSet<>();
	private final Map<BlockPos, String> unsafeTargets = new LinkedHashMap<>();
	/** 挖不掉的格子(目標或擋在前面的)與原因({@link #DIG_TOO_SLOW}、{@link #DIG_REFUSED})：結案時照原因回報，不說成走不到。 */
	private final Map<BlockPos, Outcome> digFailures = new LinkedHashMap<>();
	private final Set<BlockPos> minedPositions = new LinkedHashSet<>();
	private final Set<BlockPos> extraDugPositions = new LinkedHashSet<>();
	private final Set<BlockPos> scaffold = new LinkedHashSet<>();
	private int widenedCount;

	/** 現在要挖的目標；挖掉、失效或被反射接手後清掉，下一輪重新挑。 */
	private BlockPos target;
	private final Approach toTarget = new Approach();
	private boolean usingScaffold;
	/** 這一輪是在哪個 tick 起的：一個 tick 只起一輪(每輪開頭要掃一次附近的目標)。 */
	private long roundAt = -1;
	private int stranded;
	private BlockPos strandedAt;
	private int strandedMined;

	// 外圍探索航點狀態(僅 search=true 且 48 格內無目標時使用)
	private final Deque<BlockPos> exploreQueue = new ArrayDeque<>();
	private boolean exploreInitialized;
	/** 正要走去的航點；到了、走不到或走太久才換下一個，被反射接手後回來接著走。 */
	private BlockPos exploreGoal;
	private boolean exploring;

	/** 純邏輯：又一個目標走不到時的連續次數；離開原地或挖到新方塊就從這一次重新算。 */
	public static int nextStranded(int current, boolean movedAway, boolean minedChanged) {
		return movedAway || minedChanged ? 1 : current + 1;
	}

	/** 目標座標是否在起點半徑內(純邏輯，供單元測試直接驗證)。 */
	public static boolean withinRadius(int ox, int oy, int oz, int x, int y, int z, int radius) {
		return MinePlanner.withinRadius(ox, oy, oz, x, y, z, radius);
	}

	public MineTask(Kit kit, List<Block> blocks, String label, int count, int radius, boolean search) {
		this(kit, blocks, label, count, radius, search, ItemMatcher.ANY);
	}

	public MineTask(Kit kit, List<Block> blocks, String label, int count, int radius, boolean search,
					ItemMatcher toolMatcher) {
		super(kit, "mine");
		events.whenSelfBroke(this::onSelfBroke);
		events.whenSelfPlaced(this::onSelfPlaced);
		events.whenServerBlock((_, pos, state) -> onServerBlock(pos, state));
		this.blocks = blocks;
		this.blockSet = Set.copyOf(blocks);
		this.targetYieldItems = targetYieldItems(blocks);
		this.protectedTargetItems = this.targetYieldItems;
		this.label = label;
		this.count = count;
		this.radius = radius;
		this.search = search;
		this.treeTarget = blocks.stream().anyMatch(b -> b.defaultBlockState().is(BlockTags.LOGS));
		this.toolMatcher = toolMatcher == null ? ItemMatcher.ANY : toolMatcher;
		this.finish = new MineFinish(kit, this);
		if (search) this.timeoutTicks = Math.min(timeoutTicks, 5 * 60 * 20L + count * 60 * 20L);
	}

	/** 本次採礦指定的工具留在快捷列。 */
	private Predicate<ItemStack> hotbarKeep() {
		return toolMatcher.isAny() ? null : s -> toolMatcher.matches(Inv.infoOf(s));
	}

	/** 尋路執行緒會讀：這格是不是本次 mine 明確要求的目標方塊(執行緒安全)。 */
	boolean isMineTarget(BlockState state) {
		return blockSet.contains(state.getBlock());
	}

	/** 依是否使用絲綢之觸回傳目標方塊可能掉的物品集合(照原版方塊掉落表，見 {@link BlockDrops#possible})。 */
	public static Set<Item> expectedDropItems(List<Block> targets, boolean silkTouch) {
		Set<Item> out = new LinkedHashSet<>();
		for (Block b : targets) out.addAll(BlockDrops.possible(b, silkTouch));
		return Set.copyOf(out);
	}

	/** 收集目標方塊的預期物品聯集(絲綢之觸與非絲綢之觸)，作為實收計數與尋路墊腳保護集合(R168)。 */
	public static Set<Item> targetYieldItems(List<Block> targets) {
		Set<Item> out = new LinkedHashSet<>(expectedDropItems(targets, false));
		out.addAll(expectedDropItems(targets, true));
		return Set.copyOf(out);
	}

	/** 依目前背包與 {@code toolMatcher} 判斷採掘 {@code sampleState} 時實際會不會使用絲綢之觸工具。 */
	static boolean willUseSilkTouch(LocalPlayer player, BlockState sampleState, ItemMatcher toolMatcher) {
		int slot = toolMatcher != null && !toolMatcher.isAny()
			? Inv.findBestMiningTool(player, sampleState, toolMatcher, true)
			: Inv.findDefaultMiningTool(player, sampleState, Inv.MAIN_SIZE);
		if (slot < 0) return false;
		return Inv.infoOf(Inv.stackAt(player, slot)).enchants().getOrDefault("silk_touch", 0) > 0;
	}

	/** 背包是否還有空格，或能將目前工具實際會產出的目標掉落物疊進既有未滿堆疊。 */
	public static boolean canReceiveAnyTarget(LocalPlayer player, List<Block> targets, ItemMatcher toolMatcher) {
		boolean silk = !targets.isEmpty() && willUseSilkTouch(player, targets.getFirst().defaultBlockState(), toolMatcher);
		return canReceiveAny(player, expectedDropItems(targets, silk));
	}

	private static boolean canReceiveAny(LocalPlayer player, Set<Item> yieldItems) {
		if (Inv.freeSlots(player) > 0) return true;
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (!stack.isEmpty() && yieldItems.contains(stack.getItem()) && stack.getCount() < stack.getMaxStackSize()) {
				return true;
			}
		}
		return false;
	}

	boolean canReceiveTarget(LocalPlayer player) {
		return canReceiveAnyTarget(player, blocks, toolMatcher);
	}

	boolean isTargetYieldItem(Item item) {
		return targetYieldItems.contains(item);
	}

	boolean canPickUpDrop(LocalPlayer player, ItemStack drop) {
		if (Inv.freeSlots(player) > 0) return true;
		return isTargetYieldItem(drop.getItem()) && Inv.canFit(player, drop);
	}

	private int countTargetItems(LocalPlayer player) {
		return Inv.count(player, stack -> targetYieldItems.contains(stack.getItem()));
	}

	private void refreshCollected(Minecraft mc) {
		if (mc != null && mc.player != null) {
			collected = Math.max(0, countTargetItems(mc.player) - targetCountBefore);
		}
	}

	/** 這次要挖的方塊尋路可以順手開採；目標物排除在尋路墊腳外；指定的工具留在快捷列。 */
	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().stuck(StuckPolicy.Category.WORK).onFoot().path(this::pathRules)
			.site(WorkSite.breakingOnPath(blockSet, protectedTargetItems))
			.breaks(this::isMineTarget).hotbarKeep(this::hotbarKeep);
	}

	@Override
	public String describe() {
		if (blocks.isEmpty()) return "挖 " + label;
		String id = label.trim().toLowerCase(java.util.Locale.ROOT).replace("minecraft:", "");
		for (Block b : blocks) {
			if (net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(b).getPath().equals(id)) return "挖 " + name(b);
		}
		return "挖 " + name(blocks.getFirst()) + (blocks.size() > 1 ? "等" : "");
	}

	@Override
	public Progress hudProgress() {
		return creativeMode ? new Progress(mined, count) : new Progress(collected, count);
	}

	@Override
	public String progress() {
		String base = creativeMode
			? "block=" + label + " mined=" + mined + "/" + count + " extra_dug=" + extraDugPositions.size()
			: "block=" + label + " collected=" + collected + "/" + count + " mined=" + mined + " extra_dug=" + extraDugPositions.size();
		return status == Status.FAILED && !failSummary.isEmpty() ? base + " " + failSummary : base;
	}

	private PathRules pathRules() {
		PathRules finishing = finish.pathRules();
		if (finishing != null) return finishing;
		return PathRules.FREE.places(exploring || usingScaffold || !treeTarget);
	}

	@Override
	protected void start(Minecraft mc) {
		origin = mc.player.blockPosition().immutable();
		invBefore = Inv.summary(mc.player);
		creativeMode = Creative.isCreative(mc);
		targetCountBefore = countTargetItems(mc.player);
		collected = 0;
		batchStartMined = 0;
		batchStartCollected = 0;
		dryBreaks = 0;
	}

	private void onSelfBroke(BlockPos pos, BlockState before) {
		BlockPos imm = pos.immutable();
		if (!blockSet.contains(before.getBlock())) {
			extraDugPositions.add(imm);
			return;
		}
		if (unsettled.remove(imm) != null) {
			// 上一次挖它還沒結算又挖到同一格：上一次是被伺服器放回來的，退掉，這一次也不算
			mined--;
			minedPositions.remove(imm);
			finish.noDrops(imm);
			giveUpOn(imm);
			return;
		}
		if (putBack.contains(imm) || unconfirmed.contains(imm)) return;
		mined++;
		minedPositions.add(imm);
		unsettled.put(imm, kit.tick());
		finish.expectDrops(imm);
		activeCluster.remove(imm);
		// 每挖掉一格目標可能打開新視線或站上新高度，清空先前暫時走不到的清單以重新評估
		unreachableSet.clear();
		noPathTargets.clear();
		noStandTargets.clear();
		toTarget.reset();
		if (imm.equals(target)) target = null;
		markProgress();
	}

	private void onSelfPlaced(BlockPos pos, BlockState state) {
		if (!finish.cleaning() && !blockSet.contains(state.getBlock())) {
			scaffold.add(pos.immutable());
		}
	}

	@Override
	protected Step flow(Minecraft mc) {
		Outcome[] workOutcome = {Outcome.OK};
		// 被反射接手時人可能被帶到別處：放掉手上的目標，回來重新挑最近的
		Step work = Steps.onRelease(Steps.loop(this::nextRound), _ -> {
			target = null;
			stranded = 0;
		});
		// 無論挖滿或因資源不足/走不到/缺工具提早結束，只要挖過方塊或搭過鷹架都先完成收尾(拆鷹架與撿掉落物)再回報原結果
		Step recorded = Steps.mapFailure(work, o -> {
			workOutcome[0] = o;
			return Outcome.OK;
		});
		Step cleanup = Steps.defer(() -> (!minedPositions.isEmpty() || !scaffold.isEmpty() || !extraDugPositions.isEmpty())
			? finish.steps() : null);
		Step tail = Steps.defer(() -> workOutcome[0].failed() ? Steps.result(workOutcome[0]) : null);
		return Steps.seq(recorded, cleanup, tail);
	}

	@Override
	protected String result(Minecraft mc) {
		refreshCollected(mc);
		String change = Inv.diff(invBefore, Inv.summary(mc.player));
		int dropsLeft = finish.dropsLeftCount(mc);
		return Kv.of()
			.putIf(!change.isEmpty(), "inv_change", change)
			.putIf(dropsLeft > 0, "drops_left", dropsLeft)
			.raw(finish.missedNote(mc))
			.putIf(!unconfirmed.isEmpty(), "unconfirmed", unconfirmed.size())
			.raw(finish.scaffoldNote())
			.raw(Creative.noDropsNote(mc))
			.toString();
	}

	/** 任務結束時還沒拆完的鷹架記給下一個建造任務一併拆掉，並記下最近採集目標物供後續離開尋路避開消耗(R168)；只是被反射暫停時不記。 */
	@Override
	protected void tidy(Minecraft mc) {
		super.tidy(mc);
		if (!running()) {
			if (status == Status.FAILED && mc != null && mc.player != null) {
				failSummary = result(mc);
			}
			if (!minedPositions.isEmpty() && !protectedTargetItems.isEmpty()) {
				kit.carry.rememberHarvest(protectedTargetItems);
			}
			if (!scaffold.isEmpty() && mc.level != null) {
				kit.carry.rememberScaffolds(mc.level.dimension().identifier().toString(), scaffold);
			}
		}
	}

	// ---- 一輪：挑目標、挖或走近 ----

	private Step nextRound() {
		Minecraft mc = Minecraft.getInstance();
		settleBreaks(mc);
		refreshCollected(mc);
		// 數量夠了還要等最後幾格的回送：被放回來的不算
		if (creativeMode) {
			if (mined >= count) return unsettled.isEmpty() ? null : nextTick();
		} else {
			if (collected >= count) return unsettled.isEmpty() ? null : nextTick();
			if (!canReceiveTarget(mc.player)) return Steps.result(inventoryFullOutcome());
			if (pickupFirst(mc)) {
				if (!unsettled.isEmpty()) return nextTick();
				Step collect = treeTarget ? finish.steps() : finish.pickupAvailable();
				return Steps.seq(collect, Steps.defer(this::afterBatchPickup));
			}
		}
		if (roundAt == kit.tick()) return nextTick();
		roundAt = kit.tick();
		exploring = false;
		Outcome tool = ensureTool(mc);
		if (tool.failed()) return Steps.result(tool);
		if (target != null && (!isStillValidTarget(mc, target) || !isLavaSafeToBreak(mc.level, target))) {
			activeCluster.remove(target);
			target = null;
		}
		if (target == null) {
			target = pickNextLocalTarget(mc);
			toTarget.reset();
			if (target != null && !creativeMode) logTarget(mc, target);
		}
		if (target == null) {
			if (search && (exploreGoal != null || !exploreInitialized || !exploreQueue.isEmpty())) return explore();
			// 剛挖掉的還沒結算就先等：被伺服器放回來的要退掉，才知道到底挖了幾個、為什麼沒得挖
			if (!unsettled.isEmpty()) return nextTick();
			if (!creativeMode && mined > batchStartMined) {
				Step collect = treeTarget ? finish.steps() : finish.pickupAvailable();
				return Steps.seq(collect, Steps.defer(() -> afterExhaustedPickup(mc)));
			}
			Outcome end = exhausted(mc);
			return end.ok() ? null : Steps.result(end);
		}
		BlockPos t = target;
		// 地下多礦群腔體中，若前沿有夾牆或 1 格寬通道側壁且未超過擴孔配額，先安全清開再繼續採掘
		if (!treeTarget) {
			BlockPos widen = pickWidenBlock(mc, t);
			if (widen != null) {
				return Steps.mapFailure(dig(widen, false), o -> {
					if (o.equals(DIG_UNSAFE) || o.equals(DIG_TOO_SLOW) || o.equals(DIG_REFUSED)) return Outcome.OK;
					return o;
				});
			}
		}
		BlockPos now = diggable(mc, t);
		Step act = now != null ? dig(now, now.equals(t)) : approach(mc, t, toTarget, () -> standGoal(mc, t), m -> diggable(m, t) != null);
		Step handled = Steps.mapFailure(act, o -> {
			if (o.equals(DIG_TOO_SLOW) || o.equals(DIG_REFUSED)) {
				digFailures.put(now.immutable(), o);
				markUnreachable(t, false);
				return Outcome.OK;
			}
			if (o.equals(DIG_UNSAFE)) {
				unsafeTargets.put(t.immutable(), unsafeReason(mc, now));
				markUnreachable(t, false);
				return Outcome.OK;
			}
			if (o.equals(NO_STAND)) {
				markNoStand(t);
				return Outcome.OK;
			}
			if (o.equals(NO_PATH)) {
				markUnreachable(t, true);
				return noPath(Minecraft.getInstance());
			}
			if (o.equals(SEARCH_GAVE_UP)) {
				markTooFar(t);
				return Outcome.OK;
			}
			return o;
		});
		// 走到一半目標沒了(別人挖走、導航順手挖掉)、背包滿了或數量夠了，這一輪就到這裡
		return Steps.until(m -> {
			settleBreaks(m);
			refreshCollected(m);
			boolean goalReached = creativeMode ? mined >= count : (collected >= count || !canReceiveTarget(m.player));
			return goalReached || !isStillValidTarget(m, t);
		}, handled);
	}

	/**
	 * 挑下一個目標之前要不要先撿(生存模式)。砍樹照這一批砍了幾根。其他的照地上的夠不夠(R188)：
	 * 實收加上附近撿得起來的掉落物、加上剛挖掉還在等掉落物出現的格子(每格至少一個)已經夠了；
	 * 或是加上試過沒撿到的才夠，而上一次撿取之後又挖過(撿取時會再試它們)；或是這一批挖滿了。
	 * 只有這些都不成立，也就是確定撿不回來的不算、還是不夠時，才挖新的補數量。
	 */
	private boolean pickupFirst(Minecraft mc) {
		int batchMined = mined - batchStartMined;
		if (treeTarget) return batchMined > 0 && batchMined >= Math.max(1, count - collected);
		int expected = collected + finish.nearbyTargetDropsCount(mc) + finish.awaitedDrops(mc);
		if (expected >= count) return true;
		if (finish.minedSincePickup() && expected + finish.leftTargetDropsCount(mc) >= count) return true;
		int batchCap = Inv.freeSlots(mc.player) == 0 ? 1 : Math.min(Math.max(1, count - collected), DRY_BREAK_LIMIT);
		return batchMined > 0 && batchMined >= batchCap;
	}

	/** 挑了新目標：寫進動作紀錄({@code mine_target})，連同當下實收、挖了幾格與地上的掉落物，查多挖用。 */
	private void logTarget(Minecraft mc, BlockPos t) {
		kit.log.log(ActionLog.Source.ai, "mine_target", "pos=" + Fmt.pos(t) + " collected=" + collected + " mined=" + mined
			+ " drops_nearby=" + finish.nearbyTargetDropsCount(mc) + " drops_awaited=" + finish.awaitedDrops(mc)
			+ " drops_left=" + finish.leftTargetDropsCount(mc));
	}

	private Step afterBatchPickup() {
		Minecraft mc = Minecraft.getInstance();
		refreshCollected(mc);
		if (collected >= count) return null;
		if (!canReceiveTarget(mc.player)) return Steps.result(inventoryFullOutcome());
		int batchMined = mined - batchStartMined;
		int gained = collected - batchStartCollected;
		batchStartMined = mined;
		batchStartCollected = collected;
		if (gained > 0) {
			dryBreaks = 0;
			return null;
		}
		dryBreaks += batchMined;
		if (dryBreaks >= DRY_BREAK_LIMIT || (treeTarget && finish.targetDropsLeftCount(mc) > 0)) {
			return Steps.result(unreachableDropsOutcome(mc));
		}
		return null;
	}

	private Step afterExhaustedPickup(Minecraft mc) {
		refreshCollected(mc);
		batchStartMined = mined;
		batchStartCollected = collected;
		if (collected >= count) return null;
		Outcome end = exhausted(mc);
		return end.ok() ? null : Steps.result(end);
	}

	private Outcome inventoryFullOutcome() {
		return Outcome.unmet(ErrorCode.INVENTORY_FULL, "inventory is full (no space for " + label + " drops)")
			.hint(ErrorCode.INVENTORY_FULL.hint());
	}

	private Outcome unreachableDropsOutcome(Minecraft mc) {
		int left = finish.targetDropsLeftCount(mc);
		return Outcome.unmet(ErrorCode.PATH_BLOCKED, "mined " + mined + " " + label + " but collected " + collected + "/" + count
			+ " (" + left + " target drops unreachable)")
			.hint("check the terrain below or clear obstacles before retrying");
	}

	private void onServerBlock(BlockPos pos, BlockState state) {
		BlockPos imm = pos.immutable();
		if (unsettled.remove(imm) == null) return;
		if (isMineTarget(state)) {
			mined--;
			minedPositions.remove(imm);
			finish.noDrops(imm);
			giveUpOn(imm);
		} else {
			finish.breakConfirmed(imm, kit.tick());
		}
	}

	/**
	 * 還沒結算的那幾格：那一格又是目標方塊就是被伺服器放回來了，退掉並且不再挑它；
	 * 超過期限沒有伺服器回送的退掉並記進 {@link #unconfirmed}，絕不照預測算成功(R153)。
	 * 伺服器回了原本的方塊、所有權追蹤還在等它延後挖掉的格子先不結算(客戶端這時看得到礦，結果由之後的回送決定)。
	 */
	private void settleBreaks(Minecraft mc) {
		var it = unsettled.entrySet().iterator();
		while (it.hasNext()) {
			var entry = it.next();
			BlockPos pos = entry.getKey();
			if (kit.tracker.breakDelayed(pos)) continue;
			if (targetAt(mc, pos)) {
				it.remove();
				mined--;
				minedPositions.remove(pos);
				finish.noDrops(pos);
				giveUpOn(pos);
				continue;
			}
			if (!OwnershipLedger.withinConfirmationWindow(entry.getValue(), kit.tick())) {
				it.remove();
				mined--;
				minedPositions.remove(pos);
				finish.noDrops(pos);
				unconfirmed.add(pos);
				activeCluster.remove(pos);
				if (pos.equals(target)) target = null;
			}
		}
	}

	/** 這一格伺服器不讓挖：這次任務不再挑它。 */
	private void giveUpOn(BlockPos pos) {
		putBack.add(pos);
		activeCluster.remove(pos);
		if (pos.equals(target)) target = null;
	}

	private static Step nextTick() {
		return Wait.until(_ -> true).atLeast(1);
	}

	/**
	 * 這一格是不是玩家碰撞箱此刻正在踩著的腳下支撐格(R166)。
	 * 供 {@code config/break-checks.json} 直接改壞驗證。
	 */
	boolean isUnderfootSupport(Minecraft mc, BlockPos pos) {
		LocalPlayer p = mc.player;
		if (pos.equals(p.blockPosition().below())) return true;
		int supportY = (int) Math.floor(p.getY() - SUPPORT_Y_EPS);
		if (pos.getY() != supportY) return false;
		var bb = p.getBoundingBox();
		int x0 = (int) Math.floor(bb.minX + SUPPORT_BOX_EPS);
		int x1 = (int) Math.floor(bb.maxX - SUPPORT_BOX_EPS);
		int z0 = (int) Math.floor(bb.minZ + SUPPORT_BOX_EPS);
		int z1 = (int) Math.floor(bb.maxZ - SUPPORT_BOX_EPS);
		return pos.getX() >= x0 && pos.getX() <= x1 && pos.getZ() >= z0 && pos.getZ() <= z1;
	}

	/**
	 * 挖掉 {@code pos} 是否安全不碰岩漿：六個共面鄰格(四水平、正上方、正下方)皆不得為岩漿。
	 * 供 {@code config/break-checks.json} 直接改壞驗證。
	 */
	boolean isLavaSafeToBreak(Level level, BlockPos pos) {
		for (Direction d : Direction.values()) {
			if (HazardScan.isLava(blockAt(level, pos.relative(d)))) return false;
		}
		return true;
	}

	/** 統一的採礦挖掘安全判斷：不挖腳下支撐格、不挖穿緊貼岩漿的格子、不抽掉受保護方塊的支撐。 */
	boolean isSafeToDig(Minecraft mc, BlockPos pos) {
		if (isUnderfootSupport(mc, pos)) return false;
		if (!isLavaSafeToBreak(mc.level, pos)) return false;
		return !NavWindow.holdsUpProtected(mc.level, (x, y, z, st) -> kit.guard.canPathBreak(x, y, z, st), pos);
	}

	private String unsafeReason(Minecraft mc, BlockPos pos) {
		if (isUnderfootSupport(mc, pos)) return "underfoot";
		if (!isLavaSafeToBreak(mc.level, pos)) return "lava";
		return "support";
	}

	/** 供 {@link MineFinish} 確認高處掉落物下方的天然支撐方塊是否安全可清。 */
	boolean canClearDropSupport(Minecraft mc, BlockPos pos) {
		BlockState st = blockAt(mc.level, pos);
		if (st.isAir() || st.getCollisionShape(mc.level, pos).isEmpty()) return false;
		if (!kit.guard.isNatural(st) || !kit.guard.canPathBreak(pos.getX(), pos.getY(), pos.getZ(), st)) return false;
		if (!kit.guard.canBreak(mc.level, pos).allowed()) return false;
		return isSafeToDig(mc, pos);
	}

	/**
	 * 現在動得了手且安全的那一格：看得到 {@code pos} 且安全就是它自己，被可清的安全天然方塊擋住視線就是擋住的那一格；
	 * 搆不到、不安全或兩者都看不到回 null。
	 */
	BlockPos diggable(Minecraft mc, BlockPos pos) {
		LocalPlayer p = mc.player;
		if (!Reach.canReach(p, pos)) return null;
		if (Reach.sightLine(mc.level, p, p.getEyePosition(), pos) != null) {
			return isSafeToDig(mc, pos) ? pos : null;
		}
		BlockPos obstructor = findObstructor(mc, pos);
		return obstructor != null && Reach.sightLine(mc.level, p, p.getEyePosition(), obstructor) != null
			&& isSafeToDig(mc, obstructor) ? obstructor : null;
	}

	/**
	 * 挖掉現在看得到且安全的一格。目標用指定的工具，其餘(擋視線的、擴孔的、卡住掉落物的)用最順手的。
	 * 挖掘途中每個 tick 都重查 {@link #isSafeToDig}，一旦腳下或岩漿風險出現立刻放手。
	 */
	Step dig(BlockPos pos, boolean isTarget) {
		BreakBlock swing = new BreakBlock(kit.hands, pos).inSight();
		if (isTarget) swing.tool(toolMatcher);
		Step guarded = Steps.guard(m -> isSafeToDig(m, pos) ? Outcome.OK : DIG_UNSAFE, Steps.perform(swing));
		Step timed = Steps.within(MAX_DIG_TICKS, BreakBlock::stancePace, guarded, _ -> Outcome.timeout(ErrorCode.TIMEOUT, "took too long to break"));
		Step broken = Steps.mapFailure(timed, o -> {
			if (o.code() == ErrorCode.MISSING_TOOL) return noMatchingTool();
			if (o.equals(DIG_UNSAFE)) return DIG_UNSAFE;
			if (o.kind() == Outcome.Kind.TIMEOUT) return DIG_TOO_SLOW;
			return o.kind() == Outcome.Kind.REFUSED ? DIG_REFUSED : Outcome.OK;
		});
		return Steps.seq(broken, Steps.run(_ -> {
			stranded = 0;
			// 目標挖掉時 onSelfBroke 已經記過進展
			if (!isTarget) markProgress();
		}));
	}

	/**
	 * 往搆得到 {@code pos} 的地方走一段：先走 {@code stand} 給的站位；沒有站位或走不到時，砍樹改成搭鷹架上去
	 * (先打掉柱子頭頂的樹葉，一次最多墊 {@link #MAX_SCAFFOLD_STEP_HEIGHT} 格，墊完重算)。
	 * 這一段走完還動不了手：人有移動就算有進展、下一輪再走一段(最多 {@link #MAX_APPROACH_STEPS} 段)，
	 * 否則以 {@link #NO_PATH} 失敗，導航是搜尋預算用完才停的以 {@link #SEARCH_GAVE_UP} 失敗；一開始就沒地方可走以 {@link #NO_STAND} 失敗。
	 */
	Step approach(Minecraft mc, BlockPos pos, Approach state, Supplier<Goal> stand, Predicate<Minecraft> ready) {
		Goal planned = state.pillar ? null : stand.get();
		boolean pillar = planned == null && treeTarget;
		if (planned != null) usingScaffold = false;
		if (pillar) {
			BlockPos leaf = overheadLeaf(mc, pos);
			if (leaf != null) return Steps.mapFailure(dig(leaf, false), _ -> NO_STAND);
			planned = buildTreeScaffoldGoal(mc, pos);
		}
		if (planned == null) return Steps.result(NO_STAND);
		Goal goal = planned;
		BlockPos from = mc.player.blockPosition().immutable();
		// 腳踏實地了才看到了沒：導航跳起來墊鷹架的半空中也會剛好搆得到、剛好在站位那一格，那時叫停柱子就疊不上去
		WalkTo walk = WalkTo.toward(this, goal, pos,
			m -> settled(m.player) && (ready.test(m) || Goals.reached(goal, m.player.blockPosition())), _ -> Outcome.OK);
		return Steps.seq(walk, Steps.defer(() -> {
			Minecraft m = Minecraft.getInstance();
			if (ready.test(m)) return null;
			// 分段趨近/搭柱已移動到新位置(例如墊高 +2 格)，下一輪重算伸手距離或下一段高度，不誤判為不可達
			if (!m.player.blockPosition().equals(from) && ++state.segments <= MAX_APPROACH_STEPS) {
				state.pillar = false;
				return null;
			}
			// 若原本僅靠地面站點走不到高處原木，改試搭單格鷹架柱上去；已試過仍到不了才放棄該格
			if (treeTarget && !pillar) {
				state.pillar = true;
				return null;
			}
			NavOutcome why = walk.failure();
			return Steps.result(why != null && why.reason() == NavOutcome.Reason.BUDGET_EXHAUSTED ? SEARCH_GAVE_UP : NO_PATH);
		}));
	}

	private static boolean settled(LocalPlayer p) {
		return p.onGround() || p.isInWater() || p.onClimbable() || p.getAbilities().flying;
	}

	/** 目標的站位：找得到站位就走站位；不是砍樹時找不到也走到它旁邊試試(砍樹改搭鷹架，見 {@link #approach})。 */
	private Goal standGoal(Minecraft mc, BlockPos pos) {
		Goal stand = buildStandGoal(mc, pos);
		return stand != null || treeTarget ? stand : Goals.beside(pos);
	}

	/** 這個目標(或探索航點)導航試過了走不到；連續 {@link #STRANDED_TARGETS} 次就是被困住了。 */
	private Outcome noPath(Minecraft mc) {
		BlockPos here = mc.player.blockPosition();
		boolean movedAway = strandedAt == null || here.distSqr(strandedAt) > 4;
		stranded = nextStranded(stranded, movedAway, mined != strandedMined);
		if (stranded == 1) {
			strandedAt = here.immutable();
			strandedMined = mined;
		}
		if (stranded < STRANDED_TARGETS) return Outcome.OK;
		return Outcome.unmet(ErrorCode.PATH_BLOCKED, "trapped with no path to " + label + "; " + miningPosition(mc))
			.hint("inspect_area around you, or goto an open exit first");
	}

	// ---- 外圍點對點探索(僅 search=true 且周圍 48 格無目標時) ----

	/** 往下一個航點走：邊走邊找，看到目標、到了、走不到或走太久，這一輪就結束，下一輪照當下的狀況決定。 */
	private Step explore() {
		if (!exploreInitialized) {
			exploreInitialized = true;
			buildExploreWaypoints(origin);
		}
		if (exploreGoal == null) exploreGoal = exploreQueue.pollFirst();
		BlockPos to = exploreGoal;
		exploring = true;
		usingScaffold = false;
		Step walk = WalkTo.toward(this, new Goal.Column(to.getX(), to.getZ()), to, m -> nearWaypoint(m, to), this::noPath);
		Step leg = Steps.until(m -> kit.tick() % EXPLORE_SCAN_INTERVAL == 0 && !findLocalAllowed(m, SEARCH_SCAN_RADIUS, 1).isEmpty(),
			Steps.within(EXPLORE_WAYPOINT_TICKS, walk, _ -> Outcome.OK));
		return Steps.seq(leg, Steps.run(m -> {
			if (nearWaypoint(m, to)) markProgress();
			exploreGoal = null;
		}));
	}

	private static boolean nearWaypoint(Minecraft mc, BlockPos to) {
		int dx = mc.player.getBlockX() - to.getX();
		int dz = mc.player.getBlockZ() - to.getZ();
		return dx * dx + dz * dz <= EXPLORE_ARRIVE_DIST_SQ;
	}

	private void buildExploreWaypoints(BlockPos center) {
		exploreQueue.clear();
		int[][] dirs = {{1, 0}, {1, 1}, {0, 1}, {-1, 1}, {-1, 0}, {-1, -1}, {0, -1}, {1, -1}};
		for (int ring : EXPLORE_RINGS) {
			for (int[] d : dirs) {
				double scale = d[0] != 0 && d[1] != 0 ? 0.707d : 1.0d;
				int wx = center.getX() + (int) Math.round(d[0] * ring * scale);
				int wz = center.getZ() + (int) Math.round(d[1] * ring * scale);
				exploreQueue.add(new BlockPos(wx, center.getY(), wz));
			}
		}
	}

	// ---- 砍樹與局部挖掘 ----

	private BlockPos pickNextLocalTarget(Minecraft mc) {
		if (treeTarget) return pickNextTreeTarget(mc);
		int scanR = search ? SEARCH_SCAN_RADIUS : radius;
		List<BlockPos> candidates = findLocalAllowed(mc, scanR, LOCAL_SCAN_CAP);
		// 先篩掉貼著岩漿的目標(記為 unsafeTargets 以便結案如實說明，不再走過去白試)
		List<BlockPos> safe = new ArrayList<>(candidates.size());
		for (BlockPos c : candidates) {
			if (!isLavaSafeToBreak(mc.level, c)) {
				unsafeTargets.putIfAbsent(c.immutable(), "lava");
				continue;
			}
			safe.add(c);
		}
		if (safe.isEmpty()) return null;
		// 優先從非腳下支撐格裡挑；若僅剩腳下最後一格，記為 underfoot 並略過(不挖掉自己站著的地板)
		List<BlockPos> nonUnderfoot = new ArrayList<>(safe.size());
		for (BlockPos c : safe) {
			if (!isUnderfootSupport(mc, c)) nonUnderfoot.add(c);
		}
		if (nonUnderfoot.isEmpty()) {
			unsafeTargets.putIfAbsent(safe.getFirst().immutable(), "underfoot");
			return null;
		}
		pruneActiveCluster(mc);
		activeCluster.removeIf(p -> !isLavaSafeToBreak(mc.level, p));
		if (activeCluster.isEmpty()) {
			Set<Coord> coords = new LinkedHashSet<>(nonUnderfoot.size());
			for (BlockPos p : nonUnderfoot) coords.add(coord(p));
			Coord feet = coord(mc.player.blockPosition());
			Set<Coord> vein = MinePlanner.selectVeinCluster(coords, feet, c -> isExposedToOpen(mc.level, new BlockPos(c.x(), c.y(), c.z())));
			for (Coord c : vein) activeCluster.add(new BlockPos(c.x(), c.y(), c.z()));
		}
		List<Coord> pool = new ArrayList<>(activeCluster.size());
		for (BlockPos p : activeCluster) {
			if (!isUnderfootSupport(mc, p)) pool.add(coord(p));
		}
		if (pool.isEmpty()) {
			for (BlockPos p : nonUnderfoot) pool.add(coord(p));
		}
		LocalPlayer p = mc.player;
		Vec3 eye = p.getEyePosition();
		Coord next = MinePlanner.pickNextVeinTarget(pool, coord(p.blockPosition()),
			c -> {
				BlockPos bp = new BlockPos(c.x(), c.y(), c.z());
				return Reach.canReach(p, bp) && isSafeToDig(mc, bp)
					&& (Reach.sightLine(mc.level, p, eye, bp) != null || findObstructor(mc, bp) != null);
			},
			c -> isExposedToOpen(mc.level, new BlockPos(c.x(), c.y(), c.z())));
		return next == null ? nonUnderfoot.getFirst() : new BlockPos(next.x(), next.y(), next.z());
	}

	/** 此方塊六個共面鄰格是否有至少一格為空氣(貼著既有開放空間)。 */
	private static boolean isExposedToOpen(Level level, BlockPos pos) {
		for (Direction d : Direction.values()) {
			if (blockAt(level, pos.relative(d)).isAir()) return true;
		}
		return false;
	}

	/** 玩家或起點上方 {@link #CAVITY_CEILING_CHECK} 格內是否有實心方塊(判斷是否在地下洞穴而非露天平地/懸空平台)。 */
	private boolean isUndergroundCavity(Minecraft mc) {
		BlockPos p = mc.player.blockPosition();
		for (int dy = 2; dy <= CAVITY_CEILING_CHECK + 1; dy++) {
			if (!blockAt(mc.level, p.above(dy)).getCollisionShape(mc.level, p.above(dy)).isEmpty()) return true;
		}
		return false;
	}

	/**
	 * 在地下多礦群腔體中挑選下一格要順手擴孔的普通方塊：
	 * 限定在起點、已挖格與目前已知目標的水平包圍盒內，且不超過每格目標 {@link MinePlanner#MAX_WIDEN_PER_TARGET} 的擴孔配額。
	 */
	private BlockPos pickWidenBlock(Minecraft mc, BlockPos currentTarget) {
		if (!isUndergroundCavity(mc)) return null;
		int scanR = search ? SEARCH_SCAN_RADIUS : radius;
		List<BlockPos> remaining = findLocalAllowed(mc, scanR, LOCAL_SCAN_CAP);
		int totalTargets = minedPositions.size() + remaining.size();
		if (totalTargets < 2) return null;
		int budget = (minedPositions.size() + Math.max(1, remaining.size())) * MinePlanner.MAX_WIDEN_PER_TARGET;
		if (widenedCount >= budget) return null;

		BlockPos o = origin != null ? origin : mc.player.blockPosition();
		int minX = o.getX(), maxX = o.getX(), minZ = o.getZ(), maxZ = o.getZ();
		for (BlockPos p : minedPositions) {
			minX = Math.min(minX, p.getX());
			maxX = Math.max(maxX, p.getX());
			minZ = Math.min(minZ, p.getZ());
			maxZ = Math.max(maxZ, p.getZ());
		}
		for (BlockPos p : remaining) {
			minX = Math.min(minX, p.getX());
			maxX = Math.max(maxX, p.getX());
			minZ = Math.min(minZ, p.getZ());
			maxZ = Math.max(maxZ, p.getZ());
		}
		LocalPlayer player = mc.player;
		Vec3 eye = player.getEyePosition();
		int py = player.blockPosition().getY();
		Coord chosen = MinePlanner.pickCavityWidenCell(
			coord(player.blockPosition()),
			coord(currentTarget),
			coord(o),
			c -> blockAt(mc.level, new BlockPos(c.x(), c.y(), c.z())).isAir(),
			c -> {
				BlockPos bp = new BlockPos(c.x(), c.y(), c.z());
				BlockPos floorBelow = new BlockPos(c.x(), py - 1, c.z());
				if (blockAt(mc.level, floorBelow).getCollisionShape(mc.level, floorBelow).isEmpty()) return false;
				BlockState st = blockAt(mc.level, bp);
				if (st.isAir() || isMineTarget(st)) return false;
				if (!kit.guard.isNatural(st) || !kit.guard.canPathBreak(bp.getX(), bp.getY(), bp.getZ(), st)) return false;
				if (!kit.guard.canBreak(mc.level, bp).allowed()) return false;
				if (!Reach.canReach(player, bp) || Reach.sightLine(mc.level, player, eye, bp) == null) return false;
				return isSafeToDig(mc, bp);
			},
			minX, maxX, minZ, maxZ);
		if (chosen == null) return null;
		widenedCount++;
		return new BlockPos(chosen.x(), chosen.y(), chosen.z());
	}

	private BlockPos pickNextTreeTarget(Minecraft mc) {
		pruneActiveCluster(mc);
		if (activeCluster.isEmpty()) {
			int scanR = search ? SEARCH_SCAN_RADIUS : radius;
			List<BlockPos> found = findLocalAllowed(mc, scanR, TREE_SCAN_CAP);
			if (found.isEmpty()) return null;
			Set<Coord> coords = new LinkedHashSet<>(found.size());
			for (BlockPos p : found) coords.add(coord(p));
			Coord feet = coord(mc.player.blockPosition());
			Set<Coord> clusterCoords = MinePlanner.selectTreeCluster(coords, feet);
			if (clusterCoords.isEmpty()) return null;
			// 從選中的那棵樹起點做實地 26 鄰接擴展，避免 TREE_SCAN_CAP 截斷超大棵樹的樹頂
			Coord seed = clusterCoords.iterator().next();
			expandClusterInLevel(mc, new BlockPos(seed.x(), seed.y(), seed.z()));
			pruneActiveCluster(mc);
			if (activeCluster.isEmpty()) return null;
		}
		List<Coord> clusterCoords = new ArrayList<>(activeCluster.size());
		for (BlockPos p : activeCluster) clusterCoords.add(coord(p));
		LocalPlayer player = mc.player;
		Vec3 eye = player.getEyePosition();
		Coord next = MinePlanner.pickNextTreeLog(clusterCoords, coord(player.blockPosition()), c -> {
			BlockPos bp = new BlockPos(c.x(), c.y(), c.z());
			return Reach.canReach(player, bp)
				&& (Reach.sightLine(mc.level, player, eye, bp) != null || findObstructor(mc, bp) != null);
		});
		return next == null ? null : new BlockPos(next.x(), next.y(), next.z());
	}

	private void pruneActiveCluster(Minecraft mc) {
		activeCluster.removeIf(p -> !isStillValidTarget(mc, p) || unreachableSet.contains(p));
	}

	private void expandClusterInLevel(Minecraft mc, BlockPos seed) {
		activeCluster.clear();
		if (!isStillValidTarget(mc, seed)) return;
		Deque<BlockPos> queue = new ArrayDeque<>();
		activeCluster.add(seed.immutable());
		queue.add(seed.immutable());
		while (!queue.isEmpty() && activeCluster.size() < MinePlanner.MAX_TREE_CLUSTER_SIZE) {
			BlockPos cur = queue.poll();
			for (int dy = -1; dy <= 1; dy++) {
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						if (dx == 0 && dy == 0 && dz == 0) continue;
						BlockPos next = cur.offset(dx, dy, dz);
						if (!activeCluster.contains(next) && inTargetRange(next) && isStillValidTarget(mc, next)
							&& !unreachableSet.contains(next)) {
							activeCluster.add(next);
							queue.add(next);
							if (activeCluster.size() >= MinePlanner.MAX_TREE_CLUSTER_SIZE) return;
						}
					}
				}
			}
		}
	}

	private Goal buildStandGoal(Minecraft mc, BlockPos targetPos) {
		Level level = mc.level;
		LocalPlayer p = mc.player;
		double reach = Math.max(1.0d, p.blockInteractionRange() - BlueprintPlanner.REACH_MARGIN);
		int r = BlueprintPlanner.MAX_STAND_SEARCH_RADIUS;
		List<StandCandidate> spots = new ArrayList<>();
		List<StandCandidate> veiledSpots = new ArrayList<>();
		for (BlockPos q : BlockPos.betweenClosed(targetPos.offset(-r, -5, -r), targetPos.offset(r, 2, r))) {
			if (q.equals(p.blockPosition()) || q.equals(targetPos) || q.above().equals(targetPos) || q.below().equals(targetPos)) continue;
			if (activeCluster.contains(q) || activeCluster.contains(q.above())) continue;
			if (!isApproachStandable(level, q)) continue;
			if (!BlueprintPlanner.withinReach(q.getX(), q.getY(), q.getZ(),
				targetPos.getX(), targetPos.getY(), targetPos.getZ(), BlueprintPlanner.EYE_HEIGHT_STANDING, reach)) {
				continue;
			}
			Vec3 eye = Vec3.atBottomCenterOf(q).add(0.0d, p.getEyeHeight(), 0.0d);
			boolean clear = canReachFromEyeWithOptionalLeaves(mc, eye, targetPos);
			if (!clear && (treeTarget || !canReachThroughBreakableCover(mc, eye, q, targetPos))) continue;
			boolean softTop = blockAt(level, q).is(BlockTags.LEAVES) || blockAt(level, q.above()).is(BlockTags.LEAVES);
			double score = q.distToCenterSqr(p.position()) + (softTop ? 4.0d : 0.0d)
				+ Math.abs(q.getY() - origin.getY()) * 0.5d;
			(clear ? spots : veiledSpots).add(new StandCandidate(q.immutable(), score));
		}
		List<StandCandidate> chosen = !spots.isEmpty() ? spots : veiledSpots;
		if (chosen.isEmpty()) return null;
		chosen.sort(Comparator.comparingDouble(StandCandidate::score));
		Goal[] goals = chosen.stream().limit(MAX_STAND_GOALS).map(c -> (Goal) Goals.at(c.pos())).toArray(Goal[]::new);
		return goals.length == 1 ? goals[0] : Goals.anyOf(goals);
	}

	/**
	 * 非樹類目標被牆面遮住時，允許走到「只需先安全挖掉一層可破天然方塊」的已開放站位，
	 * 避免開放場地裡把 {@code Goals.beside(targetPos)} 交給 {@code OwnNav} 後因破塊懲罰過高耗盡搜尋預算。
	 */
	private boolean canReachThroughBreakableCover(Minecraft mc, Vec3 eye, BlockPos standPos, BlockPos targetPos) {
		BlockPos obs = clipToPos(mc.level, mc.player, eye, Vec3.atCenterOf(targetPos), targetPos);
		if (obs == null || obs.equals(standPos.below())) return false;
		BlockState obsSt = blockAt(mc.level, obs);
		return canBreakObstructor(mc, obs, obsSt)
			&& isLavaSafeToBreak(mc.level, obs)
			&& !NavWindow.holdsUpProtected(mc.level, (x, y, z, st) -> kit.guard.canPathBreak(x, y, z, st), obs);
	}

	/** 即將墊柱的那一行頭頂上、現在打得到的天然樹葉；沒有回 null。先打掉它，導航搭柱時就不必扛挖方塊的額外代價。 */
	private BlockPos overheadLeaf(Minecraft mc, BlockPos targetPos) {
		List<ScaffoldGoal> cols = rankTreeScaffoldColumns(mc, targetPos);
		if (cols.isEmpty()) return null;
		ScaffoldGoal best = cols.getFirst();
		int sx = best.topFoot().x();
		int sz = best.topFoot().z();
		int baseFootY = best.topFoot().y() - best.pillarHeight();
		int stepTopY = Math.min(best.topFoot().y(), baseFootY + MAX_SCAFFOLD_STEP_HEIGHT);
		LocalPlayer p = mc.player;
		Vec3 eye = p.getEyePosition();
		for (int y = baseFootY; y <= stepTopY + 1; y++) {
			BlockPos leafPos = new BlockPos(sx, y, sz);
			BlockState st = blockAt(mc.level, leafPos);
			if (!st.is(BlockTags.LEAVES) || !canBreakObstructor(mc, leafPos, st) || !Reach.canReach(p, leafPos)) continue;
			if (Reach.sightLine(mc.level, p, eye, leafPos) != null) return leafPos;
		}
		return null;
	}

	private Goal buildTreeScaffoldGoal(Minecraft mc, BlockPos targetPos) {
		if (!ensureScaffoldReady(mc)) return null;
		List<ScaffoldGoal> cols = rankTreeScaffoldColumns(mc, targetPos);
		if (cols.isEmpty()) return null;
		Goal[] goals = cols.stream().limit(MAX_STAND_GOALS)
			.map(g -> {
				int baseFootY = g.topFoot().y() - g.pillarHeight();
				int stepTopY = Math.min(g.topFoot().y(), baseFootY + MAX_SCAFFOLD_STEP_HEIGHT);
				return (Goal) Goals.at(new BlockPos(g.topFoot().x(), stepTopY, g.topFoot().z()));
			})
			.toArray(Goal[]::new);
		return goals.length == 1 ? goals[0] : Goals.anyOf(goals);
	}

	private List<ScaffoldGoal> rankTreeScaffoldColumns(Minecraft mc, BlockPos targetPos) {
		Level level = mc.level;
		LocalPlayer p = mc.player;
		double reach = p.blockInteractionRange();
		Coord targetCoord = coord(targetPos);
		PillarWorld world = new PillarWorld() {
			@Override
			public boolean isForbiddenOrTarget(int x, int y, int z) {
				BlockPos bp = new BlockPos(x, y, z);
				return activeCluster.contains(bp) || isMineTarget(blockAt(level, bp));
			}

			@Override
			public boolean canPlaceScaffoldInto(int x, int y, int z) {
				BlockPos bp = new BlockPos(x, y, z);
				if (!level.isInWorldBounds(bp)) return false;
				BlockState st = blockAt(level, bp);
				return st.isAir() || st.canBeReplaced()
					|| (st.is(BlockTags.LEAVES) && canBreakObstructor(mc, bp, st));
			}

			@Override
			public boolean isHeadroomClear(int x, int y, int z) {
				BlockPos bp = new BlockPos(x, y, z);
				if (!level.isInWorldBounds(bp)) return false;
				BlockState st = blockAt(level, bp);
				if (st.getCollisionShape(level, bp).isEmpty() && st.getFluidState().isEmpty()) return true;
				return st.is(BlockTags.LEAVES) && canBreakObstructor(mc, bp, st);
			}

			@Override
			public boolean isSturdyBase(int x, int y, int z) {
				BlockPos bp = new BlockPos(x, y, z);
				if (!level.isInWorldBounds(bp)) return false;
				BlockState st = blockAt(level, bp);
				return !st.isAir() && !st.canBeReplaced() && st.getFluidState().isEmpty()
					&& !st.is(BlockTags.LEAVES) && !isMineTarget(st)
					&& st.isFaceSturdy(level, bp, Direction.UP);
			}
		};
		List<ScaffoldGoal> cols = BlueprintPlanner.rankScaffoldColumns(targetCoord, targetCoord,
			coord(p.blockPosition()), world, BlueprintPlanner.EYE_HEIGHT_STANDING, reach);
		if (cols.isEmpty()) return cols;
		// 優先貼近目標正下方或重複利用既有鷹架柱，避免在樹冠外緣白搭遠距高柱又隔著多層樹葉
		cols.sort(Comparator
			.<ScaffoldGoal>comparingInt(g -> {
				int dx = g.topFoot().x() - targetPos.getX();
				int dz = g.topFoot().z() - targetPos.getZ();
				return dx * dx + dz * dz <= 2 ? 0 : 1;
			})
			.thenComparingInt(ScaffoldGoal::pillarHeight)
			.thenComparingInt(g -> {
				int dx = g.topFoot().x() - targetPos.getX();
				int dz = g.topFoot().z() - targetPos.getZ();
				return dx * dx + dz * dz;
			})
			.thenComparingDouble(g -> g.topFoot().distSq(coord(p.blockPosition()))));
		return cols;
	}

	private boolean ensureScaffoldReady(Minecraft mc) {
		usingScaffold = true;
		if (Creative.isCreative(mc)) return Creative.stageScaffold(mc, Nav.SCAFFOLD_ITEMS);
		List<Item> allowed = Nav.SCAFFOLD_ITEMS.stream().filter(i -> !protectedTargetItems.contains(i)).toList();
		if (allowed.isEmpty()) {
			usingScaffold = false;
			return false;
		}
		if (Inv.hotbarOrOffhand(mc.player, allowed) != null) return true;
		boolean staged = kit.hands.stageScaffold(mc, _ -> false);
		if (!staged) {
			usingScaffold = false;
		}
		return staged;
	}

	private boolean isApproachStandable(Level level, BlockPos feet) {
		BlockPos below = feet.below();
		BlockState belowSt = blockAt(level, below);
		if (treeTarget && (belowSt.is(BlockTags.LEAVES) || isMineTarget(belowSt))) return false;
		if (HazardScan.standable(level, feet)) return true;
		if (!treeTarget) return false;
		if (belowSt.getCollisionShape(level, below).isEmpty()
			|| HazardScan.burnTouches(level, feet) || HazardScan.contactTouches(level, feet)) {
			return false;
		}
		return isTreePassableCell(level, feet) && isTreePassableCell(level, feet.above());
	}

	private boolean isTreePassableCell(Level level, BlockPos pos) {
		BlockState st = blockAt(level, pos);
		if (st.getCollisionShape(level, pos).isEmpty() && st.getFluidState().isEmpty()) return true;
		return st.is(BlockTags.LEAVES) && kit.guard.isNatural(st) && kit.guard.canBreak(level, pos).allowed();
	}

	private boolean canReachFromEyeWithOptionalLeaves(Minecraft mc, Vec3 eye, BlockPos targetPos) {
		if (Reach.sightLine(mc.level, mc.player, eye, targetPos) != null) return true;
		if (!treeTarget) return false;
		// 若視線只是被可破壞的天然樹葉擋住，走到該處後能立刻打破樹葉再砍原木
		BlockPos obs = clipToPos(mc.level, mc.player, eye, Vec3.atCenterOf(targetPos), targetPos);
		if (obs == null) return false;
		BlockState st = blockAt(mc.level, obs);
		return st.is(BlockTags.LEAVES) && canBreakObstructor(mc, obs, st);
	}

	BlockPos findObstructor(Minecraft mc, BlockPos targetPos) {
		LocalPlayer p = mc.player;
		Vec3 eye = p.getEyePosition();
		BlockState st = blockAt(mc.level, targetPos);
		var shape = st.getShape(mc.level, targetPos);
		double minX = targetPos.getX(), minY = targetPos.getY(), minZ = targetPos.getZ();
		double maxX = minX + 1.0, maxY = minY + 1.0, maxZ = minZ + 1.0;
		if (!shape.isEmpty()) {
			var box = shape.bounds().move(targetPos);
			minX = box.minX;
			minY = box.minY;
			minZ = box.minZ;
			maxX = box.maxX;
			maxY = box.maxY;
			maxZ = box.maxZ;
		}
		for (double[] pt : Reach.samplePoints(minX, minY, minZ, maxX, maxY, maxZ)) {
			BlockPos hitPos = clipToPos(mc.level, p, eye, new Vec3(pt[0], pt[1], pt[2]), targetPos);
			if (hitPos == null || !Reach.canReach(p, hitPos)) continue;
			BlockState obsSt = blockAt(mc.level, hitPos);
			if (canBreakObstructor(mc, hitPos, obsSt) && isSafeToDig(mc, hitPos)) return hitPos;
		}
		return null;
	}

	private BlockPos clipToPos(Level level, LocalPlayer player, Vec3 eye, Vec3 targetVec, BlockPos targetPos) {
		HitResult hit = level.clip(new ClipContext(eye, targetVec, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		if (hit instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK && !bhr.getBlockPos().equals(targetPos)) {
			return bhr.getBlockPos().immutable();
		}
		return null;
	}

	private boolean canBreakObstructor(Minecraft mc, BlockPos pos, BlockState state) {
		if (state.isAir() || isMineTarget(state)) return false;
		if (!kit.guard.canPathBreak(pos.getX(), pos.getY(), pos.getZ(), state)) return false;
		if (!kit.guard.isNatural(state) || !kit.guard.canBreak(mc.level, pos).allowed()) return false;
		if (treeTarget) {
			return state.is(BlockTags.LEAVES) || state.is(Blocks.VINE) || state.canBeReplaced();
		}
		// 非樹類局部採礦(例如被一格天然石頭蓋住的礦脈)：站在目標旁才協助清開擋在視線上的天然方塊
		return target != null && pos.distSqr(target) <= 4;
	}

	// ---- 供 MineFinish 協作存取 ----

	Set<BlockPos> scaffolds() {
		return scaffold;
	}

	Set<BlockPos> minedPositions() {
		return minedPositions;
	}

	Set<BlockPos> extraDugPositions() {
		return extraDugPositions;
	}

	BlockPos origin() {
		return origin;
	}

	int minedCount() {
		return mined;
	}

	boolean isTreeTarget() {
		return treeTarget;
	}

	boolean isGoalMet() {
		return creativeMode ? mined >= count : collected >= count;
	}

	void clearUsingScaffold() {
		usingScaffold = false;
	}

	// ---- 共用輔助 ----

	private List<BlockPos> findLocalAllowed(Minecraft mc, int scanRadius, int cap) {
		BlockPos center = search || origin == null ? mc.player.blockPosition() : origin;
		return BlockScan.scan(mc, center, blocks, scanRadius, cap,
			p -> inTargetRange(p) && !unreachableSet.contains(p) && kit.guard.canBreak(mc.level, p).allowed());
	}

	/** 挖過、還沒結算(含伺服器回了原本的方塊、還在等它延後挖掉)、被放回或沒確認的格子不再挑。 */
	private boolean inTargetRange(BlockPos p) {
		BlockPos o = origin;
		if (putBack.contains(p) || unconfirmed.contains(p) || unsettled.containsKey(p)) return false;
		return search || o == null || withinRadius(o.getX(), o.getY(), o.getZ(), p.getX(), p.getY(), p.getZ(), radius);
	}

	private boolean isStillValidTarget(Minecraft mc, BlockPos pos) {
		return targetAt(mc, pos) && !putBack.contains(pos) && !unconfirmed.contains(pos) && !unsettled.containsKey(pos)
			&& kit.guard.canBreak(mc.level, pos).allowed();
	}

	/** 那一格現在是不是要挖的方塊。 */
	private boolean targetAt(Minecraft mc, BlockPos pos) {
		return isMineTarget(blockAt(mc.level, pos));
	}

	private void markUnreachable(BlockPos pos, boolean trackNoPath) {
		BlockPos imm = pos.immutable();
		if (unreachableSet.add(imm) && trackNoPath) noPathTargets.add(imm);
		activeCluster.remove(imm);
		if (imm.equals(target)) target = null;
	}

	private void markTooFar(BlockPos pos) {
		BlockPos imm = pos.immutable();
		if (unreachableSet.add(imm)) tooFarTargets.add(imm);
		activeCluster.remove(imm);
		if (imm.equals(target)) target = null;
	}

	private void markNoStand(BlockPos pos) {
		BlockPos imm = pos.immutable();
		if (unreachableSet.add(imm)) noStandTargets.add(imm);
		activeCluster.remove(imm);
		if (imm.equals(target)) target = null;
	}

	/**
	 * 附近再也挑不出目標時的結果：分開回報伺服器退回、未確認(R153)、挖不掉、走不到、要挖太多或太遠、無站位、
	 * 安全風險(岩漿/腳下/支撐)、找不到與規矩擋下(R103)。
	 */
	private Outcome exhausted(Minecraft mc) {
		if (!putBack.isEmpty()) {
			return Outcome.rejected(ErrorCode.PATH_BLOCKED, "the server put " + putBack.size() + " broken " + label + " back; it does not allow breaking here")
				.hint("mine somewhere else (this area may be protected)");
		}
		if (!unconfirmed.isEmpty()) {
			return Outcome.timeout(ErrorCode.TIMEOUT, "the server did not confirm " + unconfirmed.size() + " broken " + label + " within "
				+ blockagent.core.OwnershipLedger.CONFIRM_TICKS / 20 + " s")
				.hint("check the blocks before retrying");
		}
		Outcome digFailed = digFailed(mc);
		if (digFailed != null) return digFailed;
		if (!noPathTargets.isEmpty()) return unreachable(mc, noPathTargets.getFirst(), "unreachable");
		if (!tooFarTargets.isEmpty()) {
			return Outcome.unmet(ErrorCode.PATH_BLOCKED, label + " needs too much digging or is too far for the path search; nearest="
				+ Fmt.pos(tooFarTargets.getFirst()) + " tried=" + tooFarTargets.size() + "; " + miningPosition(mc))
				.hint("goto closer to it first (or dig toward it with make_path), then mine again");
		}
		if (!noStandTargets.isEmpty()) return unreachable(mc, noStandTargets.getFirst(), "no place to stand near");
		if (!unsafeTargets.isEmpty()) {
			var first = unsafeTargets.entrySet().iterator().next();
			return Outcome.unmet(ErrorCode.PATH_BLOCKED, "remaining " + label + " (" + unsafeTargets.size()
				+ ") skipped for safety (" + first.getValue() + " near " + Fmt.pos(first.getKey()) + ")")
				.hint("secure the lava or footing first, or mine elsewhere");
		}
		int scanR = search ? SEARCH_SCAN_RADIUS : radius;
		BlockPos center = search || origin == null ? mc.player.blockPosition() : origin;
		var nearby = BlockScan.scan(mc, center, blocks, scanR, 1, this::inTargetRange);
		if (nearby.isEmpty()) {
			if (!creativeMode && mined > 0 && finish.targetDropsLeftCount(mc) > 0) {
				return unreachableDropsOutcome(mc);
			}
			boolean ore = TaggedBlocks.hasOre(blocks);
			String reason = ore
				? "no more " + label + (search ? " found" : " within radius " + radius)
				: "no more " + label + (search ? " found" : " within radius " + radius + " (pass search=true to explore)");
			String hint = ore
				? "dig a mining tunnel with make_path to a point at the ore's depth (downward: a point underground at least as far away horizontally as it is deep; level: a far point at the same height), then mine again there"
				: (search ? "explore another area" : "explore elsewhere, or mine with search=true");
			return Outcome.unmet(ErrorCode.NOT_FOUND, reason).hint(hint);
		}
		var blocked = kit.guard.canBreak(mc.level, nearby.getFirst());
		return blocked.allowed() ? Outcome.OK : Outcome.refused(blocked.code(), blocked.reason()).hint(blocked.hint());
	}

	/** 目標方塊的工具還在不在，順便把它換上快捷列；創造模式不需要工具。 */
	private Outcome ensureTool(Minecraft mc) {
		if (Creative.isCreative(mc)) return Outcome.OK;
		BlockState st = blocks.getFirst().defaultBlockState();
		if (!toolMatcher.isAny()) {
			if (Inv.findBestMiningTool(mc.player, st, toolMatcher, false) < 0
				&& Inv.canMineWithTool(mc.player.getOffhandItem(), st, toolMatcher)) {
				if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
				kit.hands.emptyOffhand(mc, s -> Inv.canMineWithTool(s, st, toolMatcher));
			}
			return kit.hands.stageTool(mc, st, toolMatcher) < 0 ? noMatchingTool() : Outcome.OK;
		}
		int slot = kit.hands.stageTool(mc, st);
		if (st.requiresCorrectToolForDrops() && slot < 0
			&& Inv.find(mc.player, s -> s.isCorrectToolForDrops(st)) < 0) {
			return Outcome.unmet(ErrorCode.MISSING_TOOL, "no suitable tool left for " + label + " (tool broke or missing)")
				.hint("craft a suitable tool first");
		}
		return Outcome.OK;
	}

	private Outcome noMatchingTool() {
		return Outcome.unmet(ErrorCode.MISSING_TOOL, "no suitable tool matching " + toolMatcher.raw() + " left for " + label
			+ " (" + ItemMatcher.TOOL_MATCH_SCOPE + ")")
			.hint("craft or equip a matching tool first");
	}

	/** 挖不掉、到現在還在那裡的格子：挖太久的先報(換工具就挖得掉)，再報被規矩擋下的；都沒有回 null。 */
	private Outcome digFailed(Minecraft mc) {
		String slow = null;
		String refused = null;
		for (var e : digFailures.entrySet()) {
			BlockState st = blockAt(mc.level, e.getKey());
			if (st.isAir()) continue;
			String at = RuleGuard.shortId(st) + " at " + Fmt.pos(e.getKey());
			if (slow == null && e.getValue().equals(DIG_TOO_SLOW)) slow = at;
			if (refused == null && e.getValue().equals(DIG_REFUSED)) refused = at;
		}
		if (slow != null) {
			return Outcome.unmet(ErrorCode.TIMEOUT, slow + " did not break within the dig deadline (" + MAX_DIG_TICKS / 20 + " s at full digging speed)")
				.hint("use a faster tool for this block, then retry");
		}
		if (refused != null) {
			return Outcome.refused(ErrorCode.RULE_PROTECTED_BLOCK, refused + " may not be broken (see the rule_blocked event)");
		}
		return null;
	}

	private Outcome unreachable(Minecraft mc, BlockPos nearest, String labelReason) {
		boolean exposed = false;
		int protectedSides = 0;
		for (Direction d : Direction.values()) {
			BlockPos side = nearest.relative(d);
			BlockState state = blockAt(mc.level, side);
			if (state.getCollisionShape(mc.level, side).isEmpty()) exposed = true;
			else if (!kit.guard.canPathBreak(side.getX(), side.getY(), side.getZ(), state)) protectedSides++;
		}
		String hint = exposed ? "inspect the route, or goto a clearer approach and retry"
			: protectedSides == 0 ? "use inspect_area and break_block to expose the vein through nearby natural blocks"
			: protectedSides == Direction.values().length ? "the vein is surrounded by protected blocks; choose another deposit"
			: "use inspect_area and approach the vein from a side without protected blocks";
		return Outcome.unmet(ErrorCode.PATH_BLOCKED, label + " is " + labelReason + "; nearest=" + Fmt.pos(nearest)
			+ " exposed=" + exposed + " protected_sides=" + protectedSides + "; " + miningPosition(mc)).hint(hint);
	}

	private String miningPosition(Minecraft mc) {
		BlockPos here = mc.player.blockPosition();
		String blockers = blockersAround(mc, here);
		return "pos=" + Fmt.pos(here) + (blockers.isEmpty() ? "" : " nearby_protected=" + blockers);
	}

	private String blockersAround(Minecraft mc, BlockPos here) {
		Set<String> out = new LinkedHashSet<>();
		for (BlockPos p : BlockPos.betweenClosed(here.offset(-1, 0, -1), here.offset(1, 2, 1))) {
			BlockState st = blockAt(mc.level, p);
			if (st.isAir() || kit.guard.canPathBreak(p.getX(), p.getY(), p.getZ(), st)) continue;
			out.add(RuleGuard.shortId(st) + "(" + kit.observation.ownerLabel(p, st) + ")");
			if (out.size() >= 4) break;
		}
		return String.join(",", out);
	}

	private static Coord coord(BlockPos p) {
		return new Coord(p.getX(), p.getY(), p.getZ());
	}

	private record StandCandidate(BlockPos pos, double score) {
	}
}
