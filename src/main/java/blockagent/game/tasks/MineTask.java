package blockagent.game.tasks;

import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalGetToBlock;
import blockagent.core.BlueprintPlanner;
import blockagent.core.BlueprintPlanner.Coord;
import blockagent.core.BlueprintPlanner.PillarWorld;
import blockagent.core.BlueprintPlanner.ScaffoldGoal;
import blockagent.core.ItemMatcher;
import blockagent.core.MinePlanner;
import blockagent.core.PickupReach;
import blockagent.core.StuckPolicy;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Creative;
import blockagent.game.Fmt;
import blockagent.game.HazardScan;
import blockagent.game.Inv;
import blockagent.game.RuleGuard;
import blockagent.mcp.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 找到指定方塊，走過去、挖、撿起來，直到數量達到(M2.8 的 mine)。
 * <p>
 * 砍樹與 {@code search=false} 局部挖掘由本任務自行規劃與執行(docs/REVIEW.md R91、R93)：
 * 整棵樹(26 鄰接原木群集)由下往上砍完再換下一棵、高處殘幹自動搭單格鷹架並於收尾時由上往下拆除，
 * 掉落物卡在天然樹葉上時會先打掉支撐樹葉再撿起。{@code search=true} 的非樹類遠距搜尋暫留 Baritone {@code MineProcess}。
 */
public final class MineTask extends Task {
	private enum Phase {
		BARITONE_SEARCH,
		LOCAL_MINE,
		PICKUP_HIGH,
		CLEANUP,
		PICKUP_GROUND
	}

	private static final int PICKUP_TICKS = 15 * 20;
	/** 高處樹葉卡掉落物時可能需分段搭柱並逐層打破樹葉，收尾上限放寬至 30 秒。 */
	private static final int PICKUP_HIGH_TICKS = 30 * 20;
	private static final int PICKUP_IDLE_TICKS = 60;
	private static final int PICKUP_SPAWN_WAIT_TICKS = 6;
	private static final int SEARCH_SCAN_RADIUS = 48;
	private static final int TREE_SCAN_CAP = 512;
	private static final int LOCAL_SCAN_CAP = 64;
	private static final int MAX_STAND_GOALS = 16;
	private static final int MAX_DIG_TICKS = 15 * 20;
	private static final int WALK_END_IDLE_TICKS = 12;
	private static final int CLEAN_FALL_SETTLE_TICKS = 20;
	/** Baritone 單次搭鷹架柱上限高度：BLOCK_PLACEMENT_PENALTY=68 下一次疊 4 格穿透樹葉易超過 2 秒 A* 逾時，每次最多墊 2 格。 */
	private static final int MAX_SCAFFOLD_STEP_HEIGHT = 2;
	/** 單一目標分段趨近/搭柱次數上限(8 次可往上攀升 16 格，同時防止原地來回震盪)。 */
	private static final int MAX_APPROACH_STEPS = 8;
	/** 挖草/採礦啟動著卻一直沒有可走的路、原地沒挖到東西，超過走路門檻(10 秒)就當作受困。 */
	static final int TRAPPED_TICKS = StuckPolicy.Category.WALK.ticks();

	private final List<Block> blocks;
	private final Set<Block> blockSet;
	private final String label;
	private final int count;
	private final int radius;
	private final boolean search;
	private final boolean treeTarget;
	/** Baritone 尋路執行緒會讀：指定附魔或耐久篩選工具(不可變物件，執行緒安全，S4.2i)。 */
	private final ItemMatcher toolMatcher;

	private volatile BlockPos origin;
	private Phase phase;
	private boolean baritoneSearch;
	private int mined;
	private int idleTicks;

	// 局部挖掘與整棵樹砍伐狀態
	private final Set<BlockPos> activeCluster = new LinkedHashSet<>();
	private final List<BlockPos> unreachableTargets = new ArrayList<>();
	private final Set<BlockPos> unreachableSet = new HashSet<>();
	private final Set<BlockPos> minedPositions = new LinkedHashSet<>();
	private final Set<BlockPos> scaffold = new LinkedHashSet<>();

	private BlockPos currentTarget;
	private BlockPos activeDig;
	private boolean activeDigIsTarget;
	private int digTicks;
	private boolean walking;
	private boolean usingScaffold;
	private boolean pillarAttempted;
	private BlockPos walkTarget;
	private BlockPos walkStartPos;
	private int approachSteps;
	private int walkIdleTicks;
	private int trappedTicks;
	private BlockPos trappedAnchor;
	private int trappedMined;

	// 收尾撿掉落物與拆鷹架狀態
	private long finishing = -1;
	private boolean sawDrop;
	private BlockPos pickupKey;
	private BlockPos pickupBreakLeaf;
	private BlockPos pickupStepStart;
	private int pickupSteps;
	private boolean pickupPillarAttempted;
	private long pickupLastProgress;
	private int highFallWaitTicks;
	private int lastNearbyDrops = -1;

	private long cleanStart;
	private long cleanLastProgress;
	private int cleanWait;
	private BlockPos diggingScaffold;
	private BlockPos cleanTarget;
	private int cleanIdle;
	private final Set<BlockPos> cleanSkipped = new HashSet<>();
	private boolean timeoutCleanStarted;

	private ErrorCode pendingFailCode;
	private String pendingFailReason;
	private String pendingFailHint;

	/** 純邏輯：採礦啟動中卻沒有路徑、沒離開原地、沒挖到新方塊時累計，否則歸零(R8)。 */
	static int nextTrappedTicks(int currentTicks, boolean mineActive, boolean hasPath, boolean movedAway, boolean minedChanged) {
		if (!mineActive || hasPath || movedAway || minedChanged) return 0;
		return currentTicks + 1;
	}

	/** 目標座標是否在起點半徑內(純邏輯，供單元測試直接驗證)。 */
	static boolean withinRadius(int ox, int oy, int oz, int x, int y, int z, int radius) {
		return MinePlanner.withinRadius(ox, oy, oz, x, y, z, radius);
	}

	public MineTask(Agent agent, List<Block> blocks, String label, int count, int radius, boolean search) {
		this(agent, blocks, label, count, radius, search, ItemMatcher.ANY);
	}

	public MineTask(Agent agent, List<Block> blocks, String label, int count, int radius, boolean search,
					ItemMatcher toolMatcher) {
		super(agent, "mine");
		this.blocks = blocks;
		this.blockSet = Set.copyOf(blocks);
		this.label = label;
		this.count = count;
		this.radius = radius;
		this.search = search;
		this.treeTarget = blocks.stream().anyMatch(b -> b.defaultBlockState().is(BlockTags.LOGS));
		this.toolMatcher = toolMatcher == null ? ItemMatcher.ANY : toolMatcher;
		if (search) this.timeoutTicks = Math.min(timeoutTicks, 5 * 60 * 20L + count * 60 * 20L);
	}

	/** Baritone 尋路執行緒會讀：本次採礦指定的工具條件(S4.2i)。 */
	public ItemMatcher toolMatcher() {
		return toolMatcher;
	}

	/** Baritone 尋路執行緒會讀：這格是不是本次 mine 明確要求的目標方塊(執行緒安全)。 */
	public boolean isMineTarget(BlockState state) {
		return blockSet.contains(state.getBlock());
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

	@Override
	public boolean moves() {
		return walking || baritoneSearch || phase == Phase.CLEANUP || phase == Phase.PICKUP_HIGH || phase == Phase.PICKUP_GROUND;
	}

	@Override
	public boolean requiresFoot() {
		return true;
	}

	@Override
	public StuckPolicy.Category stuckCategory() {
		return StuckPolicy.Category.WORK;
	}

	@Override
	public void adjustBaritone(baritone.api.Settings s) {
		if (phase == Phase.CLEANUP || phase == Phase.PICKUP_GROUND) {
			s.allowPlace.value = false;
			if (phase == Phase.CLEANUP) {
				s.allowBreak.value = false;
				if (Creative.isCreative(Minecraft.getInstance())) {
					s.maxFallHeightNoWater.value = Math.max(s.maxFallHeightNoWater.value, 64);
				}
			}
			return;
		}
		s.exploreForBlocks.value = search && baritoneSearch;
		if (!baritoneSearch) {
			s.allowPlace.value = usingScaffold || !treeTarget;
		}
	}

	@Override
	protected void start(Minecraft mc) {
		origin = mc.player.blockPosition().immutable();
		resetTrappedState();
		if (!ensureTool(mc)) return;
		if (search && !treeTarget) {
			enterBaritoneSearch();
		} else if (search && findLocalAllowed(mc, SEARCH_SCAN_RADIUS, 1).isEmpty()) {
			enterBaritoneSearch();
		} else {
			enterLocalMine(mc);
		}
	}

	private void enterBaritoneSearch() {
		phase = Phase.BARITONE_SEARCH;
		baritoneSearch = true;
		usingScaffold = false;
		walking = false;
		Bari.applySettings();
		Bari.mine(blocks.toArray(new Block[0]));
	}

	private void enterLocalMine(Minecraft mc) {
		phase = Phase.LOCAL_MINE;
		baritoneSearch = false;
		usingScaffold = false;
		Bari.applySettings();
		if (mc.level != null && mc.player != null) tickLocalMine(mc);
	}

	@Override
	public void onSelfBroke(BlockPos pos, BlockState before) {
		BlockPos imm = pos.immutable();
		if (blockSet.contains(before.getBlock())) {
			mined++;
			minedPositions.add(imm);
			activeCluster.remove(imm);
			// 每挖掉一格目標可能打開新視線或站上新高度，清空先前暫時走不到的高處清單以重新評估
			unreachableSet.clear();
			unreachableTargets.clear();
			approachSteps = 0;
			if (imm.equals(currentTarget)) currentTarget = null;
			if (imm.equals(activeDig)) {
				activeDig = null;
				activeDigIsTarget = false;
				digTicks = 0;
			}
			markProgress();
		} else if (imm.equals(activeDig)) {
			activeDig = null;
			activeDigIsTarget = false;
			digTicks = 0;
			markProgress();
		}
	}

	@Override
	public void onSelfPlaced(BlockPos pos, BlockState state) {
		if (phase != Phase.CLEANUP && !blockSet.contains(state.getBlock())) {
			scaffold.add(pos.immutable());
		}
	}

	@Override
	protected void tick(Minecraft mc) {
		if (phase == Phase.PICKUP_HIGH) {
			tickPickupHigh(mc);
			return;
		}
		if (phase == Phase.CLEANUP) {
			tickCleanup(mc);
			return;
		}
		if (phase == Phase.PICKUP_GROUND) {
			tickPickupGround(mc);
			return;
		}

		if (mined >= count) {
			beginFinish(mc, null, null, null);
			return;
		}
		if (agent.tick() % 10 == 0 && !ensureTool(mc)) return;

		if (phase == Phase.BARITONE_SEARCH) {
			tickBaritoneSearch(mc);
		} else {
			tickLocalMine(mc);
		}
	}

	// ---- Baritone search=true(僅非樹或尚未載入任何樹時) ----

	private void tickBaritoneSearch(Minecraft mc) {
		// 若是砍樹且 search=true，一旦外圍探索載入到真實樹木立刻切回整棵樹邏輯，避免 Baritone 留浮空樹幹(R91/R93)
		if (treeTarget && agent.tick() % 10 == 0 && !findLocalAllowed(mc, SEARCH_SCAN_RADIUS, 1).isEmpty()) {
			Bari.b().getMineProcess().cancel();
			Bari.b().getMineProcess().onLostControl();
			enterLocalMine(mc);
			return;
		}
		if (!Bari.b().getMineProcess().isActive()) {
			if (++idleTicks > StuckPolicy.IDLE_CONFIRM_TICKS) {
				List<BlockPos> allowedTargets = findLocalAllowed(mc, SEARCH_SCAN_RADIUS, 1);
				if (!allowedTargets.isEmpty()) {
					reportUnreachable(mc, allowedTargets.getFirst());
					return;
				}
				var nearby = Moves.scan(mc, blocks, SEARCH_SCAN_RADIUS, 1, null);
				if (nearby.isEmpty()) {
					beginFinish(mc, ErrorCode.NOT_FOUND, "no more " + label + " found", null);
				} else {
					var blocked = agent.guard.canBreak(mc.level, nearby.getFirst());
					beginFinish(mc, blocked.code(), blocked.reason(), blocked.hint());
				}
			}
		} else {
			idleTicks = 0;
			updateTrappedCheck(mc, true, Bari.b().getPathingBehavior().isPathing() || mc.gameMode.isDestroying());
		}
	}

	// ---- 砍樹與局部挖掘(R91、R93 第 2 項) ----

	private void tickLocalMine(Minecraft mc) {
		if (mined >= count) {
			beginFinish(mc, null, null, null);
			return;
		}
		if (activeDig != null) {
			if (continueActiveDig(mc)) return;
		}
		if (currentTarget != null && !isStillValidTarget(mc, currentTarget)) {
			activeCluster.remove(currentTarget);
			currentTarget = null;
			stopWalk();
		}
		if (currentTarget == null) {
			currentTarget = pickNextLocalTarget(mc);
			if (currentTarget == null) {
				if (search && treeTarget) {
					enterBaritoneSearch();
					return;
				}
				finishExhausted(mc);
				return;
			}
			walking = false;
			pillarAttempted = false;
			walkTarget = null;
			walkStartPos = null;
			approachSteps = 0;
			walkIdleTicks = 0;
		}
		approachOrBreakTarget(mc);
	}

	private boolean continueActiveDig(Minecraft mc) {
		BlockPos pos = activeDig;
		BlockState st = mc.level.getBlockState(pos);
		if (activeDigIsTarget ? !isMineTarget(st) : !canBreakObstructor(mc, pos, st)) {
			stopBreaking(mc);
			if (pos.equals(currentTarget)) {
				activeCluster.remove(pos);
				currentTarget = null;
			}
			return false;
		}
		BlockHitResult hit = Moves.canReach(mc.player, pos)
			? Moves.sightLine(mc.level, mc.player, mc.player.getEyePosition(), pos)
			: null;
		if (hit == null) {
			stopBreaking(mc);
			return false;
		}
		if (!selectBreakToolFor(mc, st, activeDigIsTarget)) {
			stopBreaking(mc);
			return true;
		}
		Direction face = hit.getDirection();
		Moves.lookAt(mc.player, hit.getLocation());
		if (!mc.gameMode.continueDestroyBlock(pos, face) || ++digTicks > MAX_DIG_TICKS) {
			stopBreaking(mc);
			if (activeDigIsTarget && currentTarget != null) {
				markUnreachable(currentTarget);
			}
			return true;
		}
		mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		resetTrappedState();
		return true;
	}

	private void approachOrBreakTarget(Minecraft mc) {
		BlockPos pos = currentTarget;
		LocalPlayer p = mc.player;
		if (Moves.canReach(p, pos)) {
			BlockHitResult hit = Moves.sightLine(mc.level, p, p.getEyePosition(), pos);
			if (hit != null) {
				startDiggingBlock(mc, pos, hit, true);
				return;
			}
			BlockPos obstructor = findObstructor(mc, pos);
			if (obstructor != null) {
				BlockHitResult obsHit = Moves.sightLine(mc.level, p, p.getEyePosition(), obstructor);
				if (obsHit != null) {
					startDiggingBlock(mc, obstructor, obsHit, false);
					return;
				}
			}
		}

		boolean goalActive = Bari.b().getCustomGoalProcess().isActive();
		if (!walking || !pos.equals(walkTarget)) {
			Goal stand = buildStandGoal(mc, pos);
			Goal goal;
			if (stand != null) {
				if (usingScaffold) {
					usingScaffold = false;
					Bari.applySettings();
				}
				goal = stand;
			} else if (treeTarget) {
				pillarAttempted = true;
				if (tryBreakScaffoldOverheadLeaf(mc, pos)) return;
				goal = buildTreeScaffoldGoal(mc, pos);
			} else {
				goal = new GoalGetToBlock(pos);
			}
			if (goal == null) {
				markUnreachable(pos);
				return;
			}
			walking = true;
			walkTarget = pos;
			walkStartPos = p.blockPosition().immutable();
			walkIdleTicks = 0;
			resetApproach();
			path(goal);
			return;
		}
		trackApproach(mc, pos);
		if (goalActive || Bari.b().getPathingBehavior().isPathing()) {
			walkIdleTicks = 0;
			updateTrappedCheck(mc, true, true);
			return;
		}
		// 分段趨近/搭柱已移動到新位置(例如墊高 +2 格)，立刻重算伸手距離或下一段高度，不誤判為不可達
		if (walkStartPos != null && !p.blockPosition().equals(walkStartPos) && ++approachSteps <= MAX_APPROACH_STEPS) {
			walking = false;
			walkTarget = null;
			walkStartPos = null;
			pillarAttempted = false;
			walkIdleTicks = 0;
			return;
		}
		if (++walkIdleTicks >= WALK_END_IDLE_TICKS) {
			// 若原本僅靠地面站點走不到高處原木，改試搭單格鷹架柱上去；已試過仍到不了才放棄該格
			if (treeTarget && !pillarAttempted) {
				pillarAttempted = true;
				if (tryBreakScaffoldOverheadLeaf(mc, pos)) return;
				Goal pillar = buildTreeScaffoldGoal(mc, pos);
				if (pillar != null) {
					walkStartPos = p.blockPosition().immutable();
					walkIdleTicks = 0;
					path(pillar);
					return;
				}
			}
			markUnreachable(pos);
		}
	}

	private void startDiggingBlock(Minecraft mc, BlockPos pos, BlockHitResult hit, boolean isTarget) {
		stopWalk();
		BlockState st = mc.level.getBlockState(pos);
		if (!selectBreakToolFor(mc, st, isTarget)) return;
		Direction face = hit.getDirection();
		Moves.lookAt(mc.player, hit.getLocation());
		if (!mc.gameMode.startDestroyBlock(pos, face)) {
			if (isTarget) markUnreachable(pos);
			return;
		}
		mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		activeDig = pos.immutable();
		activeDigIsTarget = isTarget;
		digTicks = 0;
		resetTrappedState();
		BlockState after = mc.level.getBlockState(pos);
		if (isTarget ? !isMineTarget(after) : after.isAir()) {
			activeDig = null;
			activeDigIsTarget = false;
			if (isTarget && pos.equals(currentTarget)) {
				activeCluster.remove(pos);
				currentTarget = null;
			}
		}
	}

	private BlockPos pickNextLocalTarget(Minecraft mc) {
		if (treeTarget) return pickNextTreeTarget(mc);
		int scanR = search ? SEARCH_SCAN_RADIUS : radius;
		List<BlockPos> candidates = findLocalAllowed(mc, scanR, LOCAL_SCAN_CAP);
		if (candidates.isEmpty()) return null;
		LocalPlayer p = mc.player;
		Vec3 eye = p.getEyePosition();
		// 先挑現在伸手就挖得到(含隔著可清天然掩體)的最近目標
		for (BlockPos c : candidates) {
			if (Moves.canReach(p, c) && (Moves.sightLine(mc.level, p, eye, c) != null || findObstructor(mc, c) != null)) {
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
			return Moves.canReach(player, bp)
				&& (Moves.sightLine(mc.level, player, eye, bp) != null || findObstructor(mc, bp) != null);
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
		Goal[] goals = spots.stream().limit(MAX_STAND_GOALS).map(c -> (Goal) new GoalBlock(c.pos())).toArray(Goal[]::new);
		return goals.length == 1 ? goals[0] : new GoalComposite(goals);
	}

	private boolean tryBreakScaffoldOverheadLeaf(Minecraft mc, BlockPos targetPos) {
		List<ScaffoldGoal> cols = rankTreeScaffoldColumns(mc, targetPos);
		if (cols.isEmpty()) return false;
		ScaffoldGoal best = cols.getFirst();
		int sx = best.topFoot().x();
		int sz = best.topFoot().z();
		int baseFootY = best.topFoot().y() - best.pillarHeight();
		int stepTopY = Math.min(best.topFoot().y(), baseFootY + MAX_SCAFFOLD_STEP_HEIGHT);
		LocalPlayer p = mc.player;
		Vec3 eye = p.getEyePosition();
		// 先徒手或斧頭打掉即將墊柱頭頂的天然樹葉，讓 Baritone MovementPillar 不必扛 BLOCK_BREAK_ADDITIONAL_PENALTY
		for (int y = baseFootY; y <= stepTopY + 1; y++) {
			BlockPos leafPos = new BlockPos(sx, y, sz);
			BlockState st = mc.level.getBlockState(leafPos);
			if (!st.is(BlockTags.LEAVES) || !canBreakObstructor(mc, leafPos, st) || !Moves.canReach(p, leafPos)) continue;
			BlockHitResult hit = Moves.sightLine(mc.level, p, eye, leafPos);
			if (hit != null) {
				startDiggingBlock(mc, leafPos, hit, false);
				return true;
			}
		}
		return false;
	}

	private Goal buildTreeScaffoldGoal(Minecraft mc, BlockPos targetPos) {
		if (!ensureScaffoldReady(mc)) return null;
		List<ScaffoldGoal> cols = rankTreeScaffoldColumns(mc, targetPos);
		if (cols.isEmpty()) return null;
		Goal[] goals = cols.stream().limit(MAX_STAND_GOALS)
			.map(g -> {
				int baseFootY = g.topFoot().y() - g.pillarHeight();
				int stepTopY = Math.min(g.topFoot().y(), baseFootY + MAX_SCAFFOLD_STEP_HEIGHT);
				return (Goal) new GoalBlock(new BlockPos(g.topFoot().x(), stepTopY, g.topFoot().z()));
			})
			.toArray(Goal[]::new);
		return goals.length == 1 ? goals[0] : new GoalComposite(goals);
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
		if (!usingScaffold) {
			usingScaffold = true;
			Bari.applySettings();
		}
		if (Creative.isCreative(mc)) {
			if (BuildTask.throwawayInHotbar(mc.player) == null) {
				Creative.takeIntoHotbar(mc, BuildTask.scaffoldItem(), BuildTask.SCAFFOLD_COUNT);
			}
			return BuildTask.throwawayInHotbar(mc.player) != null;
		}
		if (BuildTask.throwawayInHotbar(mc.player) != null) return true;
		// 保護本次工具條件指定的工具，不拿來換位或丟掉
		boolean staged = Bari.preparePathing(stack -> !toolMatcher.isAny() && Inv.canMineWithTool(stack, blocks.getFirst().defaultBlockState(), toolMatcher));
		if (!staged) {
			usingScaffold = false;
			Bari.applySettings();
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
		return st.is(BlockTags.LEAVES) && agent.guard.isNatural(st) && agent.guard.canBreak(level, pos).allowed();
	}

	private boolean canReachFromEyeWithOptionalLeaves(Minecraft mc, Vec3 eye, BlockPos targetPos) {
		if (Moves.sightLine(mc.level, mc.player, eye, targetPos) != null) return true;
		if (!treeTarget) return false;
		// 若視線只是被可破壞的天然樹葉擋住，走到該處後能立刻打破樹葉再砍原木
		BlockPos obs = clipToPos(mc.level, mc.player, eye, Vec3.atCenterOf(targetPos), targetPos);
		return obs != null && mc.level.getBlockState(obs).is(BlockTags.LEAVES) && canBreakObstructor(mc, obs, mc.level.getBlockState(obs));
	}

	private BlockPos findObstructor(Minecraft mc, BlockPos targetPos) {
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
		for (double[] pt : Moves.samplePoints(minX, minY, minZ, maxX, maxY, maxZ)) {
			BlockPos hitPos = clipToPos(mc.level, p, eye, new Vec3(pt[0], pt[1], pt[2]), targetPos);
			if (hitPos == null || !Moves.canReach(p, hitPos)) continue;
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
		if (!agent.guard.canPathBreak(pos.getX(), pos.getY(), pos.getZ(), state)) return false;
		if (!agent.guard.isNatural(state) || !agent.guard.canBreak(mc.level, pos).allowed()) return false;
		if (treeTarget) {
			return state.is(BlockTags.LEAVES) || state.is(Blocks.VINE) || state.canBeReplaced();
		}
		// 非樹類局部採礦(例如被一格天然石頭蓋住的礦脈)：站在目標旁才協助清開擋在視線上的天然方塊
		return currentTarget != null && pos.distSqr(currentTarget) <= 4;
	}

	// ---- 收尾階段：1) 站高處順手打掉卡掉落物的樹葉 → 2) 拆鷹架 → 3) 地面撿物 ----

	private void beginFinish(Minecraft mc, ErrorCode code, String reason, String hint) {
		stopMining(mc);
		if (code != null) {
			pendingFailCode = code;
			pendingFailReason = reason;
			pendingFailHint = hint;
		}
		finishing = agent.tick();
		sawDrop = false;
		pickupKey = null;
		pickupBreakLeaf = null;
		pickupStepStart = null;
		pickupSteps = 0;
		pickupPillarAttempted = false;
		pickupLastProgress = agent.tick();
		highFallWaitTicks = 0;
		lastNearbyDrops = -1;
		usingScaffold = false;
		if ((!scaffold.isEmpty() || treeTarget) && !Creative.isCreative(mc) && pendingFailCode == null) {
			phase = Phase.PICKUP_HIGH;
		} else {
			phase = Phase.PICKUP_GROUND;
		}
		Bari.applySettings();
	}

	private void tickPickupHigh(Minecraft mc) {
		if (Creative.isCreative(mc) || Inv.freeSlots(mc.player) == 0 || pendingFailCode != null
			|| agent.tick() - finishing > PICKUP_HIGH_TICKS) {
			enterCleanup();
			return;
		}
		List<ItemEntity> drops = findMinedDrops(mc);
		if (drops.isEmpty()) {
			if (!sawDrop && agent.tick() - finishing < PICKUP_SPAWN_WAIT_TICKS) return;
			enterCleanup();
			return;
		}
		sawDrop = true;
		if (activeDig != null) {
			BlockState digSt = mc.level.getBlockState(activeDig);
			if (digSt.is(BlockTags.LEAVES) && breakLeafForDrop(mc, activeDig)) {
				pickupLastProgress = agent.tick();
				highFallWaitTicks = 0;
				return;
			}
			stopBreaking(mc);
		}
		// 趁尚未拆鷹架(或必要時順勢搭柱)把撐著高處掉落物的天然樹葉全打掉，讓物品掉回地面後再拆鷹架並集中撿起
		boolean waitingFall = false;
		BlockPos nearestTrappedLeaf = null;
		double bestDist = Double.MAX_VALUE;
		for (ItemEntity drop : drops) {
			if (isDropMidAir(mc.level, drop)) {
				waitingFall = true;
				continue;
			}
			BlockPos leaf = findSupportingLeaf(mc, drop);
			if (!MinePlanner.shouldBreakLeafForDrop(leaf != null, hasNonLeafPickupSpot(mc.level, drop))) continue;
			if (Moves.canReach(mc.player, leaf) && breakLeafForDrop(mc, leaf)) {
				pickupBreakLeaf = null;
				pickupStepStart = null;
				pickupSteps = 0;
				pickupPillarAttempted = false;
				pickupLastProgress = agent.tick();
				highFallWaitTicks = 0;
				return;
			}
			double d = leaf.distToCenterSqr(mc.player.position());
			if (d < bestDist) {
				bestDist = d;
				nearestTrappedLeaf = leaf;
			}
		}
		if (nearestTrappedLeaf != null) {
			highFallWaitTicks = 0;
			if (agent.tick() - pickupLastProgress > PICKUP_IDLE_TICKS && !Bari.busy()) {
				enterCleanup();
				return;
			}
			if (Bari.busy()) return;
			if (pickupStepStart != null && !mc.player.blockPosition().equals(pickupStepStart)
				&& ++pickupSteps <= MAX_APPROACH_STEPS) {
				pickupBreakLeaf = null;
				pickupStepStart = null;
				pickupPillarAttempted = false;
				pickupLastProgress = agent.tick();
			}
			if (!nearestTrappedLeaf.equals(pickupBreakLeaf)) {
				pickupBreakLeaf = nearestTrappedLeaf;
				pickupPillarAttempted = false;
				Goal reachGoal = buildLeafBreakGoal(mc, nearestTrappedLeaf);
				if (reachGoal == null && treeTarget) {
					pickupPillarAttempted = true;
					if (tryBreakScaffoldOverheadLeaf(mc, nearestTrappedLeaf)) {
						pickupBreakLeaf = null;
						pickupLastProgress = agent.tick();
						return;
					}
					reachGoal = buildTreeScaffoldGoal(mc, nearestTrappedLeaf);
				}
				if (reachGoal != null) {
					pickupStepStart = mc.player.blockPosition().immutable();
					pickupLastProgress = agent.tick();
					path(reachGoal);
					return;
				}
			} else if (treeTarget && !pickupPillarAttempted) {
				pickupPillarAttempted = true;
				if (tryBreakScaffoldOverheadLeaf(mc, nearestTrappedLeaf)) {
					pickupBreakLeaf = null;
					pickupLastProgress = agent.tick();
					return;
				}
				Goal pillar = buildTreeScaffoldGoal(mc, nearestTrappedLeaf);
				if (pillar != null) {
					pickupStepStart = mc.player.blockPosition().immutable();
					pickupLastProgress = agent.tick();
					path(pillar);
					return;
				}
			}
			enterCleanup();
			return;
		}
		if (waitingFall && ++highFallWaitTicks < 40) return;
		enterCleanup();
	}

	private void enterCleanup() {
		stopBreaking(mcOrNull());
		Bari.stopAll();
		usingScaffold = false;
		if (scaffold.isEmpty()) {
			phase = Phase.PICKUP_GROUND;
			finishing = agent.tick();
			pickupLastProgress = agent.tick();
			Bari.applySettings();
			return;
		}
		phase = Phase.CLEANUP;
		cleanStart = agent.tick();
		cleanLastProgress = agent.tick();
		cleanWait = 0;
		cleanTarget = null;
		cleanIdle = 0;
		cleanSkipped.clear();
		diggingScaffold = null;
		Bari.applySettings();
	}

	private void tickCleanup(Minecraft mc) {
		LocalPlayer p = mc.player;
		int before = scaffold.size();
		scaffold.removeIf(b -> !retainScaffold(mc, b));
		int removed = before - scaffold.size();
		if (removed > 0) {
			cleanLastProgress = agent.tick();
			markProgress();
			cleanWait = CLEAN_FALL_SETTLE_TICKS;
		}
		if (scaffold.isEmpty()
			|| agent.tick() - cleanStart > BlueprintPlanner.CLEAN_MAX_TICKS
			|| agent.tick() - cleanLastProgress > BlueprintPlanner.CLEAN_IDLE_TIMEOUT_TICKS) {
			stopScaffoldDig(mc);
			scaffold.clear();
			Bari.stopAll();
			phase = Phase.PICKUP_GROUND;
			finishing = agent.tick();
			pickupKey = null;
			pickupBreakLeaf = null;
			pickupLastProgress = agent.tick();
			lastNearbyDrops = -1;
			Bari.applySettings();
			return;
		}
		if (cleanWait > 0) {
			if (p.onGround() || p.isInWater() || p.getAbilities().flying) cleanWait = 0;
			else {
				cleanWait--;
				return;
			}
		}
		List<Coord> activeCoords = new ArrayList<>();
		for (BlockPos b : scaffold) {
			BlockState st = mc.level.getBlockState(b);
			if (!st.isAir() && agent.guard.isOwned(mc.level, b, st) && agent.guard.canBreak(mc.level, b).allowed()) {
				activeCoords.add(coord(b));
			}
		}
		if (activeCoords.isEmpty()) return;

		Set<Coord> skippedCoords = new HashSet<>();
		for (BlockPos b : cleanSkipped) skippedCoords.add(coord(b));
		Coord nextCoord = BlueprintPlanner.pickNextCleanupTarget(
			activeCoords, coord(p.blockPosition()),
			c -> Moves.canReach(p, new BlockPos(c.x(), c.y(), c.z())), skippedCoords);
		if (nextCoord == null) return;
		BlockPos top = new BlockPos(nextCoord.x(), nextCoord.y(), nextCoord.z());
		if (Moves.canReach(p, top)) {
			cleanSkipped.remove(top);
			if (Bari.busy()) Bari.stopAll();
			Direction face = Moves.faceToward(p, top);
			Moves.lookAt(p, Moves.hit(top, face).getLocation());
			if (top.equals(diggingScaffold)) {
				mc.gameMode.continueDestroyBlock(top, face);
			} else {
				stopScaffoldDig(mc);
				BreakTask.equipBestTool(mc, mc.level.getBlockState(top));
				if (mc.gameMode.startDestroyBlock(top, face)) diggingScaffold = top;
			}
			cleanTarget = null;
			cleanIdle = 0;
			return;
		}
		stopScaffoldDig(mc);
		if (!top.equals(cleanTarget)) {
			cleanTarget = top;
			cleanWait = 0;
			path(reachScaffoldGoal(mc.level, top, p));
			cleanIdle = 0;
			return;
		}
		if (!Bari.busy() && ++cleanIdle > BlueprintPlanner.CLEAN_STALL_TICKS) {
			cleanSkipped.add(top);
			cleanTarget = null;
			cleanIdle = 0;
			if (cleanSkipped.size() >= activeCoords.size()) scaffold.clear();
		}
	}

	private void tickPickupGround(Minecraft mc) {
		if (Creative.isCreative(mc) || Inv.freeSlots(mc.player) == 0 || pendingFailCode != null
			|| agent.tick() - finishing > PICKUP_TICKS) {
			completeTask(mc);
			return;
		}
		List<ItemEntity> drops = findMinedDrops(mc);
		if (drops.isEmpty()) {
			if (!sawDrop && agent.tick() - finishing < PICKUP_SPAWN_WAIT_TICKS) return;
			completeTask(mc);
			return;
		}
		sawDrop = true;
		if (lastNearbyDrops >= 0 && drops.size() < lastNearbyDrops) {
			pickupLastProgress = agent.tick();
			markProgress();
		}
		lastNearbyDrops = drops.size();
		if (agent.tick() - pickupLastProgress > PICKUP_IDLE_TICKS && !Bari.busy() && pickupBreakLeaf == null) {
			completeTask(mc);
			return;
		}

		ItemEntity closest = drops.stream().min(Comparator.comparingDouble(e -> e.distanceToSqr(mc.player))).orElseThrow();
		if (isDropMidAir(mc.level, closest)) {
			pickupLastProgress = agent.tick();
			return;
		}
		BlockPos leafSupport = findSupportingLeaf(mc, closest);
		boolean hasGroundSpot = hasNonLeafPickupSpot(mc.level, closest);
		if (MinePlanner.shouldBreakLeafForDrop(leafSupport != null, hasGroundSpot)) {
			pickupKey = null;
			if (Moves.canReach(mc.player, leafSupport) && breakLeafForDrop(mc, leafSupport)) {
				pickupLastProgress = agent.tick();
				return;
			}
			// 樹葉支撐點超出距離或被遮住：走近樹葉再打破它
			if (!leafSupport.equals(pickupBreakLeaf)) {
				pickupBreakLeaf = leafSupport;
				Goal reachGoal = buildLeafBreakGoal(mc, leafSupport);
				path(reachGoal != null ? reachGoal : new GoalGetToBlock(leafSupport));
			}
			return;
		}
		pickupBreakLeaf = null;
		BlockPos at = closest.blockPosition();
		if (!at.equals(pickupKey) || !Bari.busy()) {
			pickupKey = at;
			path(Moves.pickupGoal(mc.level, closest));
		}
	}

	private void completeTask(Minecraft mc) {
		Bari.stopAll();
		stopBreaking(mc);
		stopScaffoldDig(mc);
		if (pendingFailCode != null) {
			if (pendingFailHint != null) fail(pendingFailCode, pendingFailReason, pendingFailHint);
			else fail(pendingFailCode, pendingFailReason);
			return;
		}
		done(Creative.noDropsNote(mc));
	}

	private boolean breakLeafForDrop(Minecraft mc, BlockPos leaf) {
		BlockHitResult hit = Moves.sightLine(mc.level, mc.player, mc.player.getEyePosition(), leaf);
		if (hit == null) {
			BlockPos lowerObs = findObstructor(mc, leaf);
			if (lowerObs == null) return false;
			leaf = lowerObs;
			hit = Moves.sightLine(mc.level, mc.player, mc.player.getEyePosition(), leaf);
			if (hit == null) return false;
		}
		if (Bari.busy()) Bari.stopAll();
		BlockState st = mc.level.getBlockState(leaf);
		BreakTask.equipBestTool(mc, st);
		Direction face = hit.getDirection();
		Moves.lookAt(mc.player, hit.getLocation());
		boolean acted = leaf.equals(activeDig)
			? mc.gameMode.continueDestroyBlock(leaf, face)
			: mc.gameMode.startDestroyBlock(leaf, face);
		if (acted) {
			activeDig = leaf.immutable();
			activeDigIsTarget = false;
			mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		}
		return acted;
	}

	private boolean isDropMidAir(Level level, ItemEntity drop) {
		if (!drop.onGround()) return true;
		// 剛敲破支撐樹葉的頭幾 tick，client 端 ItemEntity.onGround() 還沒同步成 false；若腳下已無碰撞箱就當作正在下墜
		Coord supCoord = MinePlanner.dropSupportPos(drop.getX(), drop.getY(), drop.getZ());
		BlockPos support = new BlockPos(supCoord.x(), supCoord.y(), supCoord.z());
		return level.getBlockState(support).getCollisionShape(level, support).isEmpty();
	}

	private BlockPos findSupportingLeaf(Minecraft mc, ItemEntity drop) {
		Coord supCoord = MinePlanner.dropSupportPos(drop.getX(), drop.getY(), drop.getZ());
		BlockPos support = new BlockPos(supCoord.x(), supCoord.y(), supCoord.z());
		BlockState st = mc.level.getBlockState(support);
		if (st.is(BlockTags.LEAVES) && agent.guard.isNatural(st) && agent.guard.canBreak(mc.level, support).allowed()) {
			return support;
		}
		BlockPos inCell = drop.blockPosition();
		BlockState cellSt = mc.level.getBlockState(inCell);
		if (cellSt.is(BlockTags.LEAVES) && agent.guard.isNatural(cellSt) && agent.guard.canBreak(mc.level, inCell).allowed()) {
			return inCell;
		}
		return null;
	}

	private boolean hasNonLeafPickupSpot(Level level, ItemEntity drop) {
		BlockPos at = drop.blockPosition();
		for (BlockPos q : BlockPos.betweenClosed(at.offset(-1, -2, -1), at.offset(1, 1, 1))) {
			BlockPos below = q.below();
			// 臨時鷹架稍後會被拆掉，不可當作永久可站撿物點，否則收尾提早拆柱會把掉落物重新困在高處樹葉上
			if (level.getBlockState(below).is(BlockTags.LEAVES) || scaffold.contains(below)) continue;
			var cell = new PickupReach.Cell(q.getX(), q.getY(), q.getZ());
			if (PickupReach.reaches(cell, drop.getX(), drop.getY(), drop.getZ()) && HazardScan.standable(level, q)) {
				return true;
			}
		}
		return false;
	}

	private Goal buildLeafBreakGoal(Minecraft mc, BlockPos leaf) {
		double reach = Math.max(1.0d, mc.player.blockInteractionRange() - BlueprintPlanner.REACH_MARGIN);
		List<Goal> goals = new ArrayList<>();
		int r = BlueprintPlanner.MAX_STAND_SEARCH_RADIUS;
		for (BlockPos q : BlockPos.betweenClosed(leaf.offset(-r, -5, -r), leaf.offset(r, 1, r))) {
			if (q.equals(mc.player.blockPosition())) continue;
			BlockState belowSt = mc.level.getBlockState(q.below());
			if (belowSt.is(BlockTags.LEAVES) || isMineTarget(belowSt)) continue;
			if (HazardScan.standable(mc.level, q) && BlueprintPlanner.withinReach(q.getX(), q.getY(), q.getZ(),
				leaf.getX(), leaf.getY(), leaf.getZ(), BlueprintPlanner.EYE_HEIGHT_STANDING, reach)) {
				goals.add(new GoalBlock(q.immutable()));
			}
		}
		if (goals.isEmpty()) return null;
		return goals.size() == 1 ? goals.getFirst() : new GoalComposite(goals.toArray(Goal[]::new));
	}

	private List<ItemEntity> findMinedDrops(Minecraft mc) {
		if (minedPositions.isEmpty()) return List.of();
		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		for (BlockPos p : minedPositions) {
			if (p.getX() < minX) minX = p.getX();
			if (p.getY() < minY) minY = p.getY();
			if (p.getZ() < minZ) minZ = p.getZ();
			if (p.getX() > maxX) maxX = p.getX();
			if (p.getY() > maxY) maxY = p.getY();
			if (p.getZ() > maxZ) maxZ = p.getZ();
		}
		int floorY = origin != null ? Math.min(origin.getY() - 8, minY - 6) : minY - 6;
		AABB box = new AABB(minX - 4, floorY, minZ - 4, maxX + 5, maxY + 4, maxZ + 5);
		return mc.level.getEntitiesOfClass(ItemEntity.class, box, e -> {
			if (!e.isAlive() || e.tickCount >= 20 * 120) return false;
			if (treeTarget) {
				// 砍樹只撿目標原木本身的掉落物，避免被周邊樹葉自然凋落的小樹苗/蘋果/木棒拉走
				return e.getItem().getItem() instanceof BlockItem bi && blockSet.contains(bi.getBlock());
			}
			for (BlockPos mp : minedPositions) {
				if (Math.abs(e.getX() - (mp.getX() + 0.5d)) <= 4.0d
					&& Math.abs(e.getZ() - (mp.getZ() + 0.5d)) <= 4.0d
					&& e.getY() <= mp.getY() + 1.5d) {
					return true;
				}
			}
			return false;
		});
	}

	// ---- 共用輔助 ----

	private List<BlockPos> findLocalAllowed(Minecraft mc, int scanRadius, int cap) {
		return Moves.scan(mc, blocks, scanRadius, cap,
			p -> inTargetRange(p) && !unreachableSet.contains(p) && agent.guard.canBreak(mc.level, p).allowed());
	}

	private boolean inTargetRange(BlockPos p) {
		BlockPos o = origin;
		return search || o == null || withinRadius(o.getX(), o.getY(), o.getZ(), p.getX(), p.getY(), p.getZ(), radius);
	}

	private boolean isStillValidTarget(Minecraft mc, BlockPos pos) {
		BlockState st = mc.level.getBlockState(pos);
		return isMineTarget(st) && agent.guard.canBreak(mc.level, pos).allowed();
	}

	private void markUnreachable(BlockPos pos) {
		stopWalk();
		BlockPos imm = pos.immutable();
		if (unreachableSet.add(imm)) unreachableTargets.add(imm);
		activeCluster.remove(imm);
		if (imm.equals(currentTarget)) currentTarget = null;
	}

	private void finishExhausted(Minecraft mc) {
		if (!unreachableTargets.isEmpty()) {
			reportUnreachable(mc, unreachableTargets.getFirst());
			return;
		}
		int scanR = search ? SEARCH_SCAN_RADIUS : radius;
		var nearby = Moves.scan(mc, blocks, scanR, 1, this::inTargetRange);
		if (nearby.isEmpty()) {
			beginFinish(mc, ErrorCode.NOT_FOUND,
				"no more " + label + (search ? " found" : " within radius " + radius + " (pass search=true to explore)"), null);
		} else {
			var blocked = agent.guard.canBreak(mc.level, nearby.getFirst());
			beginFinish(mc, blocked.code(), blocked.reason(), blocked.hint());
		}
	}

	private boolean ensureTool(Minecraft mc) {
		if (Creative.isCreative(mc)) return true;
		BlockState st = blocks.getFirst().defaultBlockState();
		if (!toolMatcher.isAny()) {
			if (Inv.findBestMiningTool(mc.player, st, toolMatcher, false) < 0
				&& Inv.canMineWithTool(mc.player.getOffhandItem(), st, toolMatcher)) {
				if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
				Inv.pullOffhandToMain(mc, s -> Inv.canMineWithTool(s, st, toolMatcher));
			}
			int slot = Inv.ensureHotbarTool(mc, st, toolMatcher);
			if (slot < 0) {
				beginFinish(mc, ErrorCode.MISSING_TOOL,
					"no suitable tool matching " + toolMatcher.raw() + " left for " + label,
					"craft or equip a matching tool first");
				return false;
			}
			return true;
		}
		int slot = Inv.ensureHotbarTool(mc, st);
		if (st.requiresCorrectToolForDrops() && slot < 0
			&& Inv.find(mc.player, s -> s.isCorrectToolForDrops(st)) < 0) {
			beginFinish(mc, ErrorCode.MISSING_TOOL,
				"no suitable tool left for " + label + " (tool broke or missing)", "craft a suitable tool first");
			return false;
		}
		return true;
	}

	private boolean selectBreakToolFor(Minecraft mc, BlockState st, boolean isTarget) {
		if (Creative.isCreative(mc)) return true;
		if (!isTarget || toolMatcher.isAny()) {
			BreakTask.equipBestTool(mc, st);
			return true;
		}
		int idx = Inv.findBestMiningTool(mc.player, st, toolMatcher, true);
		if (idx < 0) {
			beginFinish(mc, ErrorCode.MISSING_TOOL,
				"no suitable tool matching " + toolMatcher.raw() + " left for " + label,
				"craft or equip a matching tool first");
			return false;
		}
		if (idx == Inv.OFFHAND_SLOT) {
			if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
			Inv.swapToOffhand(mc, mc.player.getInventory().getSelectedSlot());
			return true;
		}
		return Inv.selectSlotInHand(mc, idx);
	}

	private void reportUnreachable(Minecraft mc, BlockPos target) {
		boolean exposed = false;
		int protectedSides = 0;
		for (Direction d : Direction.values()) {
			BlockPos side = target.relative(d);
			BlockState state = mc.level.getBlockState(side);
			if (state.getCollisionShape(mc.level, side).isEmpty()) exposed = true;
			else if (!agent.guard.canPathBreak(side.getX(), side.getY(), side.getZ(), state)) protectedSides++;
		}
		String hint = exposed ? "inspect the route, or goto a clearer approach and retry"
			: protectedSides == 0 ? "use inspect_area and break_block to expose the vein through nearby natural blocks"
			: protectedSides == Direction.values().length ? "the vein is surrounded by protected blocks; choose another deposit"
			: "use inspect_area and approach the vein from a side without protected blocks";
		beginFinish(mc, ErrorCode.PATH_BLOCKED, label + " is unreachable for Baritone; nearest=" + Fmt.pos(target)
			+ " exposed=" + exposed + " protected_sides=" + protectedSides + "; " + miningPosition(mc), hint);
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
			if (st.isAir() || agent.guard.canPathBreak(p.getX(), p.getY(), p.getZ(), st)) continue;
			out.add(RuleGuard.shortId(st) + "(" + agent.observation.ownerLabel(p, st) + ")");
			if (out.size() >= 4) break;
		}
		return String.join(",", out);
	}

	private void updateTrappedCheck(Minecraft mc, boolean mineActive, boolean pathOrDigActive) {
		BlockPos here = mc.player.blockPosition();
		boolean movedAway = trappedAnchor == null || here.distSqr(trappedAnchor) > 4;
		trappedTicks = nextTrappedTicks(trappedTicks, mineActive, pathOrDigActive, movedAway, mined != trappedMined);
		if (trappedTicks == 0) {
			trappedAnchor = here.immutable();
			trappedMined = mined;
		} else if (trappedTicks >= TRAPPED_TICKS) {
			beginFinish(mc, ErrorCode.PATH_BLOCKED, "trapped with no path to " + label + "; " + miningPosition(mc),
				"inspect_area around you, or goto an open exit first");
		}
	}

	private void resetTrappedState() {
		trappedTicks = 0;
		trappedAnchor = null;
		trappedMined = mined;
	}

	private boolean retainScaffold(Minecraft mc, BlockPos p) {
		BlockState st = mc.level.getBlockState(p);
		return BlueprintPlanner.shouldRetainScaffold(
			st.isAir() || st.canBeReplaced(),
			agent.guard.isOwned(mc.level, p, st),
			agent.guard.canBreak(mc.level, p).allowed(),
			agent.guard.isPendingPlacement(mc.level, p));
	}

	private static Goal reachScaffoldGoal(Level level, BlockPos target, LocalPlayer p) {
		double safeReach = Math.max(1.0d, p.blockInteractionRange() - BlueprintPlanner.REACH_MARGIN);
		List<BlockPos> spots = new ArrayList<>();
		int r = BlueprintPlanner.MAX_STAND_SEARCH_RADIUS;
		for (BlockPos q : BlockPos.betweenClosed(target.offset(-r, -5, -r), target.offset(r, 2, r))) {
			if (!level.getBlockState(q.below()).is(BlockTags.LEAVES) && HazardScan.standable(level, q)
				&& BlueprintPlanner.withinReach(q.getX(), q.getY(), q.getZ(), target.getX(), target.getY(), target.getZ(),
				BlueprintPlanner.EYE_HEIGHT_STANDING, safeReach)) {
				spots.add(q.immutable());
			}
		}
		if (spots.isEmpty()) return new GoalGetToBlock(target);
		spots.sort(Comparator.comparingDouble(q -> q.distToCenterSqr(p.position())));
		Goal[] goals = spots.stream().limit(MAX_STAND_GOALS).map(GoalBlock::new).toArray(Goal[]::new);
		return goals.length == 1 ? goals[0] : new GoalComposite(goals);
	}

	private void stopWalk() {
		if (walking) Bari.stopAll();
		walking = false;
		walkTarget = null;
		walkStartPos = null;
	}

	private void stopBreaking(Minecraft mc) {
		if (mc != null && activeDig != null && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
		activeDig = null;
		activeDigIsTarget = false;
		digTicks = 0;
	}

	private void stopScaffoldDig(Minecraft mc) {
		if (diggingScaffold != null && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
		diggingScaffold = null;
	}

	private void stopMining(Minecraft mc) {
		stopWalk();
		stopBreaking(mc);
		stopScaffoldDig(mc);
		Bari.stopAll();
		if (baritoneSearch) {
			Bari.b().getMineProcess().cancel();
			Bari.b().getMineProcess().onLostControl();
			baritoneSearch = false;
		}
	}

	private static Minecraft mcOrNull() {
		return Minecraft.getInstance();
	}

	private static Coord coord(BlockPos p) {
		return new Coord(p.getX(), p.getY(), p.getZ());
	}

	@Override
	protected boolean beforeTimeout(Minecraft mc) {
		if (phase != Phase.CLEANUP && !scaffold.isEmpty() && !timeoutCleanStarted) {
			timeoutCleanStarted = true;
			long origSeconds = timeoutTicks / 20;
			timeoutTicks += BlueprintPlanner.CLEAN_MAX_TICKS;
			beginFinish(mc, ErrorCode.TIMEOUT, "task exceeded " + origSeconds + " s", null);
			return true;
		}
		return false;
	}

	@Override
	protected void onStop(Minecraft mc) {
		stopMining(mc);
		if (!scaffold.isEmpty() && mc.level != null) {
			agent.rememberBuildScaffolds(mc.level.dimension().identifier().toString(), scaffold);
		}
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		if (finishing >= 0) finishing += pausedTicks;
		if (pickupLastProgress > 0) pickupLastProgress += pausedTicks;
		if (phase == Phase.CLEANUP) {
			cleanStart += pausedTicks;
			cleanLastProgress += pausedTicks;
		}
	}

	@Override
	protected void onResume(Minecraft mc) {
		resetTrappedState();
		activeDig = null;
		diggingScaffold = null;
		if (phase == Phase.CLEANUP) {
			cleanTarget = null;
			return;
		}
		if (phase == Phase.PICKUP_HIGH || phase == Phase.PICKUP_GROUND) {
			pickupKey = null;
			pickupBreakLeaf = null;
			return;
		}
		if (!ensureTool(mc)) return;
		if (phase == Phase.BARITONE_SEARCH) {
			Bari.mine(blocks.toArray(new Block[0]));
		} else {
			walking = false;
			currentTarget = null;
			Bari.applySettings();
		}
	}

	private record StandCandidate(BlockPos pos, double score) {
	}
}
