package blockagent.game.tasks.gather;

import blockagent.core.items.PickupReach;
import blockagent.core.nav.Goal;
import blockagent.core.nav.PathRules;
import blockagent.core.result.Outcome;
import blockagent.core.world.BlueprintPlanner;
import blockagent.core.world.BlueprintPlanner.Coord;
import blockagent.core.world.MinePlanner;
import blockagent.game.Agent;
import blockagent.game.Inv;
import blockagent.game.act.BreakBlock;
import blockagent.game.nav.Goals;
import blockagent.game.scan.HazardScan;
import blockagent.game.scan.Reach;
import blockagent.game.scan.Sense;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.world.Creative;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/**
 * {@link MineTask} 數量挖夠之後的三段收尾：
 * 1) 高處先敲破卡住掉落物的天然樹葉；
 * 2) 由上往下拆除本次搭出的自家鷹架；
 * 3) 在地面集中撿起目標掉落物。
 * 每一段都有自己的時限，做不完就往下一段走，不算失敗。
 */
final class MineFinish {
	/** 在地面撿掉落物最多 15 秒(經驗值)。 */
	private static final int PICKUP_TICKS = 15 * 20;
	/** 高處樹葉卡掉落物時可能需分段搭柱並逐層打破樹葉，收尾上限放寬至 30 秒。 */
	private static final int PICKUP_HIGH_TICKS = 30 * 20;
	/** 最後一格挖掉後，掉落物實體要幾個 tick 才會出現在客戶端(經驗值)。 */
	private static final int PICKUP_SPAWN_WAIT_TICKS = 6;
	/** 拆掉腳下的鷹架後等落地再拆下一格，最多 1 秒。 */
	private static final int CLEAN_FALL_SETTLE_TICKS = 20;
	/** 打掉樹葉後等掉落物落下，一次最多 2 秒。 */
	private static final int HIGH_FALL_WAIT_TICKS = 40;
	private static final int MAX_DROP_AGE_TICKS = 20 * 120;

	private final Agent agent;
	private final MineTask owner;

	/** 正在拆鷹架：走路時不挖不放，這時自己放的方塊也不算鷹架。 */
	private boolean cleaning;
	/** 正在地面撿東西：走路時不放方塊。 */
	private boolean collecting;
	private BlockPos trappedLeaf;
	private final MineTask.Approach toLeaf = new MineTask.Approach();
	/** 掉落物還在半空時已經等過一次了；等完還沒有可做的事就往下一段走。 */
	private boolean waitedForFall;
	/** 打不到也走不到的樹葉，不再試。 */
	private final Set<BlockPos> stuckLeaves = new HashSet<>();
	/** 走過去了還是撿不到的掉落物(用實體 id 記)，留著不撿。 */
	private final Set<Integer> leftDrops = new HashSet<>();
	/** 剩下的鷹架都還在等伺服器確認時已經等過一次了。 */
	private boolean waitedForPending;

	MineFinish(Agent agent, MineTask owner) {
		this.agent = agent;
		this.owner = owner;
	}

	boolean cleaning() {
		return cleaning;
	}

	/** 收尾中走路的限制；不在拆鷹架也不在地面撿東西時回 null，由 {@link MineTask} 決定。 */
	PathRules pathRules() {
		if (cleaning) {
			PathRules rules = PathRules.FREE.walkOnly();
			return Creative.isCreative(Minecraft.getInstance()) ? rules.fallUpTo(Creative.SAFE_FALL) : rules;
		}
		return collecting ? PathRules.FREE.places(false) : null;
	}

	/** 整段收尾。創造模式挖了不掉東西，也不拆鷹架。 */
	Step steps() {
		cleaning = false;
		collecting = false;
		if (Creative.isCreative(Minecraft.getInstance())) return null;
		return Steps.seq(Steps.defer(this::freeHighDrops), Steps.defer(this::cleanup), Steps.defer(this::pickupGround));
	}

	private static boolean full(Minecraft mc) {
		return Inv.freeSlots(mc.player) == 0;
	}

	/** 最後一格剛挖掉，掉落物可能還沒出現：等一下。 */
	private Step dropsAppear() {
		return Wait.until(m -> !findMinedDrops(m).isEmpty()).atMost(PICKUP_SPAWN_WAIT_TICKS);
	}

	// ---- 1) 高處：打掉撐著掉落物的樹葉 ----

	/** 趁還沒拆鷹架(必要時再搭)把撐著高處掉落物的天然樹葉打掉，讓東西掉回地面。沒搭鷹架也不是砍樹就沒有這一段。 */
	private Step freeHighDrops() {
		if (owner.scaffolds().isEmpty() && !owner.isTreeTarget()) return null;
		trappedLeaf = null;
		waitedForFall = false;
		stuckLeaves.clear();
		Step free = Steps.seq(dropsAppear(), Steps.loop(this::nextTrappedDrop));
		return Steps.within(PICKUP_HIGH_TICKS, Steps.until(MineFinish::full, free), _ -> Outcome.OK);
	}

	private Step nextTrappedDrop() {
		Minecraft mc = Minecraft.getInstance();
		boolean falling = false;
		BlockPos nearest = null;
		double bestDist = Double.MAX_VALUE;
		for (ItemEntity drop : findMinedDrops(mc)) {
			if (isDropMidAir(mc.level, drop)) {
				falling = true;
				continue;
			}
			BlockPos leaf = findSupportingLeaf(mc, drop);
			if (!MinePlanner.shouldBreakLeafForDrop(leaf != null, hasNonLeafPickupSpot(mc.level, drop)) || stuckLeaves.contains(leaf)) continue;
			BlockPos now = owner.diggable(mc, leaf);
			if (now != null) {
				waitedForFall = false;
				toLeaf.reset();
				return Steps.mapFailure(owner.dig(now, false), _ -> giveUpLeaf(leaf));
			}
			double d = leaf.distToCenterSqr(mc.player.position());
			if (d < bestDist) {
				bestDist = d;
				nearest = leaf;
			}
		}
		if (nearest != null) {
			BlockPos leaf = nearest;
			if (!leaf.equals(trappedLeaf)) {
				trappedLeaf = leaf;
				toLeaf.reset();
			}
			Step walk = owner.approach(mc, leaf, toLeaf, () -> buildLeafBreakGoal(mc, leaf), m -> owner.diggable(m, leaf) != null);
			return Steps.mapFailure(walk, _ -> giveUpLeaf(leaf));
		}
		if (!falling || waitedForFall) return null;
		waitedForFall = true;
		return Wait.until(m -> findMinedDrops(m).stream().noneMatch(e -> isDropMidAir(m.level, e))).atMost(HIGH_FALL_WAIT_TICKS);
	}

	private Outcome giveUpLeaf(BlockPos leaf) {
		stuckLeaves.add(leaf);
		return Outcome.OK;
	}

	// ---- 2) 拆鷹架 ----

	/** 由上往下拆掉這次搭的鷹架；拆不到的留著，全部最多花 {@link BlueprintPlanner#CLEAN_MAX_TICKS}。 */
	private Step cleanup() {
		owner.clearUsingScaffold();
		if (owner.scaffolds().isEmpty()) return null;
		waitedForPending = false;
		Step all = Steps.within(BlueprintPlanner.CLEAN_MAX_TICKS, Steps.loop(this::nextScaffold), _ -> Outcome.OK);
		return Steps.seq(Steps.run(_ -> cleaning = true), all, Steps.run(_ -> {
			owner.scaffolds().clear();
			cleaning = false;
		}));
	}

	private Step nextScaffold() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		Set<BlockPos> scaffold = owner.scaffolds();
		scaffold.removeIf(b -> !retainScaffold(mc, b));
		if (scaffold.isEmpty()) return null;
		List<Coord> standing = new ArrayList<>();
		for (BlockPos b : scaffold) {
			if (isStanding(mc, b)) standing.add(coord(b));
		}
		if (standing.isEmpty()) {
			// 剩下的都還在等伺服器確認放置：等一下，還是沒有確認就不拆了
			if (waitedForPending) return null;
			waitedForPending = true;
			return Wait.until(m -> scaffold.stream().anyMatch(b -> isStanding(m, b))).atMost(BlueprintPlanner.CLEAN_STALL_TICKS);
		}
		Coord next = BlueprintPlanner.pickNextCleanupTarget(standing, coord(p.blockPosition()),
			c -> Reach.canReach(p, new BlockPos(c.x(), c.y(), c.z())), Set.of());
		BlockPos top = new BlockPos(next.x(), next.y(), next.z());
		if (!Reach.canReach(p, top)) {
			// 走不到就不拆這一格
			return WalkTo.toward(owner, reachScaffoldGoal(mc.level, top, p), top, m -> Reach.canReach(m.player, top), _ -> forget(top));
		}
		return Steps.seq(
			Steps.mapFailure(Steps.perform(new BreakBlock(agent.hands, top)), _ -> forget(top)),
			Steps.run(_ -> owner.markProgress()),
			// 腳下那格拆掉後人會往下掉：落地了再拆下一格
			Wait.until(m -> m.player.onGround() || m.player.isInWater() || m.player.getAbilities().flying).atMost(CLEAN_FALL_SETTLE_TICKS));
	}

	/** 這一格鷹架還立在那裡、是自己的、可以拆。 */
	private boolean isStanding(Minecraft mc, BlockPos b) {
		BlockState st = mc.level.getBlockState(b);
		return !st.isAir() && agent.guard.isOwned(mc.level, b, st) && agent.guard.canBreak(mc.level, b).allowed();
	}

	private Outcome forget(BlockPos scaffoldCell) {
		owner.scaffolds().remove(scaffoldCell);
		return Outcome.OK;
	}

	// ---- 3) 地面：撿掉落物 ----

	/** 一個一個走去撿，最多 {@link #PICKUP_TICKS}；背包滿了就不撿。 */
	private Step pickupGround() {
		leftDrops.clear();
		Step collect = Steps.seq(dropsAppear(), Steps.loop(this::nextGroundDrop));
		return Steps.seq(Steps.run(_ -> collecting = true),
			Steps.within(PICKUP_TICKS, Steps.until(MineFinish::full, collect), _ -> Outcome.OK),
			Steps.run(_ -> collecting = false));
	}

	private Step nextGroundDrop() {
		Minecraft mc = Minecraft.getInstance();
		ItemEntity closest = findMinedDrops(mc).stream().filter(e -> !leftDrops.contains(e.getId()))
			.min(Comparator.comparingDouble(e -> e.distanceToSqr(mc.player))).orElse(null);
		if (closest == null) return null;
		ItemEntity drop = closest;
		if (isDropMidAir(mc.level, drop)) {
			return Wait.until(m -> !drop.isAlive() || !isDropMidAir(m.level, drop)).atMost(HIGH_FALL_WAIT_TICKS);
		}
		BlockPos leaf = findSupportingLeaf(mc, drop);
		if (MinePlanner.shouldBreakLeafForDrop(leaf != null, hasNonLeafPickupSpot(mc.level, drop))) {
			BlockPos now = owner.diggable(mc, leaf);
			if (now != null) return Steps.mapFailure(owner.dig(now, false), _ -> leave(drop));
			// 樹葉支撐點超出距離或被遮住：走近樹葉再打破它
			Goal near = buildLeafBreakGoal(mc, leaf);
			return WalkTo.toward(owner, near != null ? near : Goals.beside(leaf), leaf, m -> owner.diggable(m, leaf) != null, _ -> leave(drop));
		}
		BlockPos at = drop.blockPosition();
		// 掉落物滾到別格就重新算要站哪裡
		Step walk = WalkTo.toward(owner, Goals.pickup(mc.level, drop), at, _ -> !drop.isAlive() || !drop.blockPosition().equals(at), _ -> leave(drop));
		return Steps.seq(walk, Steps.run(_ -> {
			if (!drop.isAlive()) owner.markProgress();
		}));
	}

	private Outcome leave(ItemEntity drop) {
		leftDrops.add(drop.getId());
		return Outcome.OK;
	}

	private static boolean isDropMidAir(Level level, ItemEntity drop) {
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
			if (level.getBlockState(below).is(BlockTags.LEAVES) || owner.scaffolds().contains(below)) continue;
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
			if (belowSt.is(BlockTags.LEAVES) || owner.isMineTarget(belowSt)) continue;
			if (HazardScan.standable(mc.level, q) && BlueprintPlanner.withinReach(q.getX(), q.getY(), q.getZ(),
				leaf.getX(), leaf.getY(), leaf.getZ(), BlueprintPlanner.EYE_HEIGHT_STANDING, reach)) {
				goals.add(Goals.at(q.immutable()));
			}
		}
		if (goals.isEmpty()) return null;
		return goals.size() == 1 ? goals.getFirst() : Goals.anyOf(goals.toArray(Goal[]::new));
	}

	private List<ItemEntity> findMinedDrops(Minecraft mc) {
		Set<BlockPos> minedPositions = owner.minedPositions();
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
		BlockPos origin = owner.origin();
		int floorY = origin != null ? Math.min(origin.getY() - 8, minY - 6) : minY - 6;
		AABB box = new AABB(minX - 4, floorY, minZ - 4, maxX + 5, maxY + 4, maxZ + 5);
		return Sense.now(mc).in(ItemEntity.class, box, e -> {
			if (!e.isAlive() || e.tickCount >= MAX_DROP_AGE_TICKS) return false;
			if (owner.isTreeTarget()) {
				// 砍樹只撿目標原木本身的掉落物，避免被周邊樹葉自然凋落的小樹苗/蘋果/木棒拉走
				return e.getItem().getItem() instanceof BlockItem bi && owner.isMineTarget(bi.getBlock().defaultBlockState());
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
		if (spots.isEmpty()) return Goals.beside(target);
		spots.sort(Comparator.comparingDouble(q -> q.distToCenterSqr(p.position())));
		Goal[] goals = spots.stream().limit(MineTask.MAX_STAND_GOALS).map(Goals::at).toArray(Goal[]::new);
		return goals.length == 1 ? goals[0] : Goals.anyOf(goals);
	}

	private static Coord coord(BlockPos p) {
		return new Coord(p.getX(), p.getY(), p.getZ());
	}
}
