package blockagent.game.tasks.gather;

import blockagent.game.step.Kit;
import blockagent.game.world.TaskPolicy;
import blockagent.game.world.WorkSite;
import blockagent.core.StuckPolicy;
import blockagent.core.items.ItemMatcher;
import blockagent.core.nav.Goal;
import blockagent.core.nav.PathRules;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.Outcome;
import blockagent.core.world.BlueprintPlanner;
import blockagent.core.world.BlueprintPlanner.Coord;
import blockagent.core.world.BlueprintPlanner.PillarWorld;
import blockagent.core.world.BlueprintPlanner.ScaffoldGoal;
import blockagent.core.world.MinePlanner;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.act.BreakBlock;
import blockagent.game.nav.Goals;
import blockagent.game.nav.Nav;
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
import blockagent.game.world.OwnershipTracker;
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
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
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
	/** 沒有站位可走，也搭不了鷹架上去。 */
	static final Outcome NO_STAND = Outcome.changed(ErrorCode.PATH_BLOCKED, "no place to stand");
	/** 導航試過了走不到。 */
	static final Outcome NO_PATH = Outcome.changed(ErrorCode.PATH_BLOCKED, "no path");
	/** 這一格挖到期限還沒掉。 */
	static final Outcome DIG_TOO_SLOW = Outcome.changed(ErrorCode.TIMEOUT, "took too long to break");
	/** 這一格被規矩擋下。 */
	static final Outcome DIG_REFUSED = Outcome.changed(ErrorCode.RULE_PROTECTED_BLOCK, "may not break");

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
	private final String label;
	private final int count;
	private final int radius;
	private final boolean search;
	private final boolean treeTarget;
	/** 尋路執行緒會讀：指定附魔或耐久篩選工具(不可變物件，執行緒安全)。 */
	private final ItemMatcher toolMatcher;
	private final MineFinish finish;

	private volatile BlockPos origin;
	private int mined;
	/**
	 * 客戶端預測挖掉、伺服器還沒回送的目標。伺服器不接受時會把那一格放回來
	 * (javap 26.3 {@code ServerGamePacketListenerImpl.handlePlayerAction} 回送那一格)，所以預測的那一刻先算進 {@link #mined}，回送是原來的方塊再退掉。
	 */
	private final Map<BlockPos, CompletableFuture<OwnershipTracker.Confirmation>> unsettled = new HashMap<>();
	/** 被伺服器放回來的目標：這次任務不再挑。 */
	private final Set<BlockPos> putBack = new HashSet<>();

	// 局部挖掘與整棵樹砍伐狀態
	private final Set<BlockPos> activeCluster = new LinkedHashSet<>();
	private final List<BlockPos> unreachableTargets = new ArrayList<>();
	private final Set<BlockPos> unreachableSet = new HashSet<>();
	/** 挖不掉的格子(目標或擋在前面的)與原因({@link #DIG_TOO_SLOW}、{@link #DIG_REFUSED})：結案時照原因回報，不說成走不到。 */
	private final Map<BlockPos, Outcome> digFailures = new LinkedHashMap<>();
	private final Set<BlockPos> minedPositions = new LinkedHashSet<>();
	private final Set<BlockPos> scaffold = new LinkedHashSet<>();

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
		this.blocks = blocks;
		this.blockSet = Set.copyOf(blocks);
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

	/** 這次要挖的方塊尋路可以順手開採；指定的工具留在快捷列。 */
	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().stuck(StuckPolicy.Category.WORK).onFoot().path(this::pathRules).site(WorkSite.breakingOnPath(blockSet)).breaks(this::isMineTarget).hotbarKeep(this::hotbarKeep);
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
		return new Progress(mined, count);
	}

	@Override
	public String progress() {
		return "block=" + label + " mined=" + mined + "/" + count;
	}

	private PathRules pathRules() {
		PathRules finishing = finish.pathRules();
		if (finishing != null) return finishing;
		return PathRules.FREE.places(exploring || usingScaffold || !treeTarget);
	}

	@Override
	protected void start(Minecraft mc) {
		origin = mc.player.blockPosition().immutable();
	}

	private void onSelfBroke(BlockPos pos, BlockState before) {
		if (!blockSet.contains(before.getBlock())) return;
		BlockPos imm = pos.immutable();
		if (unsettled.remove(imm) != null) {
			// 上一次挖它還沒結算又挖到同一格：上一次是被伺服器放回來的，退掉，這一次也不算
			mined--;
			minedPositions.remove(imm);
			giveUpOn(imm);
			return;
		}
		if (putBack.contains(imm)) return;
		mined++;
		minedPositions.add(imm);
		Minecraft mc = Minecraft.getInstance();
		if (mc.level != null) unsettled.put(imm, kit.tracker.confirmBlockUpdate(mc.level, imm));
		activeCluster.remove(imm);
		// 每挖掉一格目標可能打開新視線或站上新高度，清空先前暫時走不到的高處清單以重新評估
		unreachableSet.clear();
		unreachableTargets.clear();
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
		// 被反射接手時人可能被帶到別處：放掉手上的目標，回來重新挑最近的
		Step work = Steps.onRelease(Steps.loop(this::nextRound), _ -> {
			target = null;
			stranded = 0;
		});
		return Steps.seq(work, Steps.defer(finish::steps));
	}

	@Override
	protected String result(Minecraft mc) {
		return Kv.of().raw(finish.scaffoldNote()).raw(Creative.noDropsNote(mc)).toString();
	}

	/** 任務結束時還沒拆完的鷹架記給下一個建造任務一併拆掉；只是被反射暫停時不記，回來自己接著拆。 */
	@Override
	protected void tidy(Minecraft mc) {
		super.tidy(mc);
		if (!running() && !scaffold.isEmpty() && mc.level != null) {
			kit.carry.rememberScaffolds(mc.level.dimension().identifier().toString(), scaffold);
		}
	}

	// ---- 一輪：挑目標、挖或走近 ----

	private Step nextRound() {
		Minecraft mc = Minecraft.getInstance();
		settleBreaks(mc);
		// 數量夠了還要等最後幾格的回送：被放回來的不算
		if (mined >= count) return unsettled.isEmpty() ? null : nextTick();
		if (roundAt == kit.tick()) return nextTick();
		roundAt = kit.tick();
		exploring = false;
		Outcome tool = ensureTool(mc);
		if (tool.failed()) return Steps.result(tool);
		if (target != null && !isStillValidTarget(mc, target)) {
			activeCluster.remove(target);
			target = null;
		}
		if (target == null) {
			target = pickNextLocalTarget(mc);
			toTarget.reset();
		}
		if (target == null) {
			if (search && (exploreGoal != null || !exploreInitialized || !exploreQueue.isEmpty())) return explore();
			// 剛挖掉的還沒結算就先等：被伺服器放回來的要退掉，才知道到底挖了幾個、為什麼沒得挖
			if (!unsettled.isEmpty()) return nextTick();
			Outcome end = exhausted(mc);
			return end.ok() ? null : Steps.result(end);
		}
		BlockPos t = target;
		BlockPos now = diggable(mc, t);
		Step act = now != null ? dig(now, now.equals(t)) : approach(mc, t, toTarget, () -> standGoal(mc, t), m -> diggable(m, t) != null);
		Step handled = Steps.mapFailure(act, o -> {
			if (o.equals(DIG_TOO_SLOW) || o.equals(DIG_REFUSED)) {
				digFailures.put(now.immutable(), o);
				markUnreachable(t);
				return Outcome.OK;
			}
			if (o.equals(NO_STAND)) {
				markUnreachable(t);
				return Outcome.OK;
			}
			if (o.equals(NO_PATH)) {
				markUnreachable(t);
				return noPath(Minecraft.getInstance());
			}
			return o;
		});
		// 走到一半目標沒了(別人挖走、導航順手挖掉)或數量夠了，這一輪就到這裡
		return Steps.until(m -> {
			settleBreaks(m);
			return mined >= count || !isStillValidTarget(m, t);
		}, handled);
	}

	/**
	 * 還沒結算的那幾格：那一格又是目標方塊就是被伺服器放回來了，退掉並且不再挑它；收到別的回送或等不到回送就照預測算。
	 * 看那一格現在的樣子而不只看回送的內容：伺服器回得快時，回送可能比登記等待還早到。
	 */
	private void settleBreaks(Minecraft mc) {
		var it = unsettled.entrySet().iterator();
		while (it.hasNext()) {
			var entry = it.next();
			BlockPos pos = entry.getKey();
			boolean back = targetAt(mc, pos);
			if (!back && !entry.getValue().isDone()) continue;
			it.remove();
			if (!back) continue;
			mined--;
			minedPositions.remove(pos);
			giveUpOn(pos);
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
	 * 現在動得了手的那一格：看得到 {@code pos} 就是它自己，被可清的天然方塊擋住視線就是擋住的那一格；
	 * 搆不到或兩者都看不到回 null。
	 */
	BlockPos diggable(Minecraft mc, BlockPos pos) {
		LocalPlayer p = mc.player;
		if (!Reach.canReach(p, pos)) return null;
		if (Reach.sightLine(mc.level, p, p.getEyePosition(), pos) != null) return pos;
		BlockPos obstructor = findObstructor(mc, pos);
		return obstructor != null && Reach.sightLine(mc.level, p, p.getEyePosition(), obstructor) != null ? obstructor : null;
	}

	/**
	 * 挖掉現在看得到的一格。目標用指定的工具，其餘(擋視線的、卡住掉落物的)用最順手的。
	 * 視線被擋住或被推開搆不到不算失敗，下一輪照當下的狀況重來；會失敗的只有指定的工具沒了、
	 * 挖到期限還沒掉({@link #DIG_TOO_SLOW})與被規矩擋下({@link #DIG_REFUSED})。
	 */
	Step dig(BlockPos pos, boolean isTarget) {
		BreakBlock swing = new BreakBlock(kit.hands, pos).inSight();
		if (isTarget) swing.tool(toolMatcher);
		Step timed = Steps.within(MAX_DIG_TICKS, BreakBlock::stancePace, Steps.perform(swing), _ -> Outcome.timeout(ErrorCode.TIMEOUT, "took too long to break"));
		Step broken = Steps.mapFailure(timed, o -> {
			if (o.code() == ErrorCode.MISSING_TOOL) return noMatchingTool();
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
	 * 否則以 {@link #NO_PATH} 失敗；一開始就沒地方可走以 {@link #NO_STAND} 失敗。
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
		Step walk = WalkTo.toward(this, goal, pos,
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
			return Steps.result(NO_PATH);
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
		if (candidates.isEmpty()) return null;
		LocalPlayer p = mc.player;
		Vec3 eye = p.getEyePosition();
		// 先挑現在伸手就挖得到(含隔著可清天然掩體)的最近目標
		for (BlockPos c : candidates) {
			if (Reach.canReach(p, c) && (Reach.sightLine(mc.level, p, eye, c) != null || findObstructor(mc, c) != null)) {
				return c;
			}
		}
		return candidates.getFirst();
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
		for (BlockPos q : BlockPos.betweenClosed(targetPos.offset(-r, -5, -r), targetPos.offset(r, 2, r))) {
			if (q.equals(p.blockPosition()) || q.equals(targetPos) || q.above().equals(targetPos)) continue;
			if (activeCluster.contains(q) || activeCluster.contains(q.above())) continue;
			if (!isApproachStandable(level, q)) continue;
			if (!BlueprintPlanner.withinReach(q.getX(), q.getY(), q.getZ(),
				targetPos.getX(), targetPos.getY(), targetPos.getZ(), BlueprintPlanner.EYE_HEIGHT_STANDING, reach)) {
				continue;
			}
			Vec3 eye = Vec3.atBottomCenterOf(q).add(0.0d, p.getEyeHeight(), 0.0d);
			if (!canReachFromEyeWithOptionalLeaves(mc, eye, targetPos)) continue;
			boolean softTop = level.getBlockState(q).is(BlockTags.LEAVES) || level.getBlockState(q.above()).is(BlockTags.LEAVES);
			double score = q.distToCenterSqr(p.position()) + (softTop ? 4.0d : 0.0d)
				+ Math.abs(q.getY() - origin.getY()) * 0.5d;
			spots.add(new StandCandidate(q.immutable(), score));
		}
		if (spots.isEmpty()) return null;
		spots.sort(Comparator.comparingDouble(StandCandidate::score));
		Goal[] goals = spots.stream().limit(MAX_STAND_GOALS).map(c -> (Goal) Goals.at(c.pos())).toArray(Goal[]::new);
		return goals.length == 1 ? goals[0] : Goals.anyOf(goals);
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
			BlockState st = mc.level.getBlockState(leafPos);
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
				return activeCluster.contains(bp) || isMineTarget(level.getBlockState(bp));
			}

			@Override
			public boolean canPlaceScaffoldInto(int x, int y, int z) {
				BlockPos bp = new BlockPos(x, y, z);
				if (!level.isInWorldBounds(bp)) return false;
				BlockState st = level.getBlockState(bp);
				return st.isAir() || st.canBeReplaced()
					|| (st.is(BlockTags.LEAVES) && canBreakObstructor(mc, bp, st));
			}

			@Override
			public boolean isHeadroomClear(int x, int y, int z) {
				BlockPos bp = new BlockPos(x, y, z);
				if (!level.isInWorldBounds(bp)) return false;
				BlockState st = level.getBlockState(bp);
				if (st.getCollisionShape(level, bp).isEmpty() && st.getFluidState().isEmpty()) return true;
				return st.is(BlockTags.LEAVES) && canBreakObstructor(mc, bp, st);
			}

			@Override
			public boolean isSturdyBase(int x, int y, int z) {
				BlockPos bp = new BlockPos(x, y, z);
				if (!level.isInWorldBounds(bp)) return false;
				BlockState st = level.getBlockState(bp);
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
		if (Inv.hotbarOrOffhand(mc.player, Nav.SCAFFOLD_ITEMS) != null) return true;
		boolean staged = kit.hands.stageScaffold(mc, _ -> false);
		if (!staged) {
			usingScaffold = false;
		}
		return staged;
	}

	private boolean isApproachStandable(Level level, BlockPos feet) {
		BlockPos below = feet.below();
		BlockState belowSt = level.getBlockState(below);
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
		BlockState st = level.getBlockState(pos);
		if (st.getCollisionShape(level, pos).isEmpty() && st.getFluidState().isEmpty()) return true;
		return st.is(BlockTags.LEAVES) && kit.guard.isNatural(st) && kit.guard.canBreak(level, pos).allowed();
	}

	private boolean canReachFromEyeWithOptionalLeaves(Minecraft mc, Vec3 eye, BlockPos targetPos) {
		if (Reach.sightLine(mc.level, mc.player, eye, targetPos) != null) return true;
		if (!treeTarget) return false;
		// 若視線只是被可破壞的天然樹葉擋住，走到該處後能立刻打破樹葉再砍原木
		BlockPos obs = clipToPos(mc.level, mc.player, eye, Vec3.atCenterOf(targetPos), targetPos);
		if (obs == null) return false;
		BlockState st = mc.level.getBlockState(obs);
		return st.is(BlockTags.LEAVES) && canBreakObstructor(mc, obs, st);
	}

	BlockPos findObstructor(Minecraft mc, BlockPos targetPos) {
		LocalPlayer p = mc.player;
		Vec3 eye = p.getEyePosition();
		BlockState st = mc.level.getBlockState(targetPos);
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
			BlockState obsSt = mc.level.getBlockState(hitPos);
			if (canBreakObstructor(mc, hitPos, obsSt)) return hitPos;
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

	BlockPos origin() {
		return origin;
	}

	boolean isTreeTarget() {
		return treeTarget;
	}

	void clearUsingScaffold() {
		usingScaffold = false;
	}

	// ---- 共用輔助 ----

	private List<BlockPos> findLocalAllowed(Minecraft mc, int scanRadius, int cap) {
		return BlockScan.scan(mc, blocks, scanRadius, cap,
			p -> inTargetRange(p) && !unreachableSet.contains(p) && kit.guard.canBreak(mc.level, p).allowed());
	}

	private boolean inTargetRange(BlockPos p) {
		BlockPos o = origin;
		if (putBack.contains(p)) return false;
		return search || o == null || withinRadius(o.getX(), o.getY(), o.getZ(), p.getX(), p.getY(), p.getZ(), radius);
	}

	private boolean isStillValidTarget(Minecraft mc, BlockPos pos) {
		return targetAt(mc, pos) && !putBack.contains(pos) && kit.guard.canBreak(mc.level, pos).allowed();
	}

	/** 那一格現在是不是要挖的方塊。 */
	private boolean targetAt(Minecraft mc, BlockPos pos) {
		return isMineTarget(mc.level.getBlockState(pos));
	}

	private void markUnreachable(BlockPos pos) {
		BlockPos imm = pos.immutable();
		if (unreachableSet.add(imm)) unreachableTargets.add(imm);
		activeCluster.remove(imm);
		if (imm.equals(target)) target = null;
	}

	/** 附近再也挑不出目標時的結果：有走不到的回報走不到，一個都沒有回報找不到，被規矩擋下照規矩的原因；都不是就以目前的數量收工。 */
	private Outcome exhausted(Minecraft mc) {
		if (!putBack.isEmpty()) {
			return Outcome.rejected(ErrorCode.PATH_BLOCKED, "the server put " + putBack.size() + " broken " + label + " back; it does not allow breaking here")
				.hint("mine somewhere else (this area may be protected)");
		}
		Outcome digFailed = digFailed(mc);
		if (digFailed != null) return digFailed;
		if (!unreachableTargets.isEmpty()) return unreachable(mc, unreachableTargets.getFirst());
		int scanR = search ? SEARCH_SCAN_RADIUS : radius;
		var nearby = BlockScan.scan(mc, blocks, scanR, 1, this::inTargetRange);
		if (nearby.isEmpty()) {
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
		return Outcome.unmet(ErrorCode.MISSING_TOOL, "no suitable tool matching " + toolMatcher.raw() + " left for " + label)
			.hint("craft or equip a matching tool first");
	}

	/** 挖不掉、到現在還在那裡的格子：挖太久的先報(換工具就挖得掉)，再報被規矩擋下的；都沒有回 null。 */
	private Outcome digFailed(Minecraft mc) {
		String slow = null;
		String refused = null;
		for (var e : digFailures.entrySet()) {
			BlockState st = mc.level.getBlockState(e.getKey());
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

	private Outcome unreachable(Minecraft mc, BlockPos nearest) {
		boolean exposed = false;
		int protectedSides = 0;
		for (Direction d : Direction.values()) {
			BlockPos side = nearest.relative(d);
			BlockState state = mc.level.getBlockState(side);
			if (state.getCollisionShape(mc.level, side).isEmpty()) exposed = true;
			else if (!kit.guard.canPathBreak(side.getX(), side.getY(), side.getZ(), state)) protectedSides++;
		}
		String hint = exposed ? "inspect the route, or goto a clearer approach and retry"
			: protectedSides == 0 ? "use inspect_area and break_block to expose the vein through nearby natural blocks"
			: protectedSides == Direction.values().length ? "the vein is surrounded by protected blocks; choose another deposit"
			: "use inspect_area and approach the vein from a side without protected blocks";
		return Outcome.unmet(ErrorCode.PATH_BLOCKED, label + " is unreachable; nearest=" + Fmt.pos(nearest)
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
			BlockState st = mc.level.getBlockState(p);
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
