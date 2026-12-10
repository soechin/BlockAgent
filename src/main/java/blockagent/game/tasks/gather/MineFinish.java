package blockagent.game.tasks.gather;


import blockagent.game.scan.Reach;
import blockagent.game.act.Moves;
import blockagent.game.tasks.build.BreakTask;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalGetToBlock;
import blockagent.core.world.BlueprintPlanner;
import blockagent.core.world.BlueprintPlanner.Coord;
import blockagent.core.world.MinePlanner;
import blockagent.core.items.PickupReach;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.world.Creative;
import blockagent.game.scan.HazardScan;
import blockagent.game.Inv;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * {@link MineTask} 的三段收尾協作者：
 * 1) 高處先敲破卡住掉落物的天然樹葉；
 * 2) 由上往下拆除本次搭出的自家鷹架；
 * 3) 在地面集中撿起目標掉落物。
 */
final class MineFinish {
	enum Stage {
		INACTIVE,
		PICKUP_HIGH,
		CLEANUP,
		PICKUP_GROUND
	}

	private static final int PICKUP_TICKS = 15 * 20;
	/** 高處樹葉卡掉落物時可能需分段搭柱並逐層打破樹葉，收尾上限放寬至 30 秒。 */
	private static final int PICKUP_HIGH_TICKS = 30 * 20;
	private static final int PICKUP_IDLE_TICKS = 60;
	private static final int PICKUP_SPAWN_WAIT_TICKS = 6;
	private static final int CLEAN_FALL_SETTLE_TICKS = 20;
	private static final int HIGH_FALL_WAIT_TICKS = 40;
	private static final int MAX_DROP_AGE_TICKS = 20 * 120;

	private final Agent agent;
	private final MineTask owner;

	private Stage stage = Stage.INACTIVE;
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

	MineFinish(Agent agent, MineTask owner) {
		this.agent = agent;
		this.owner = owner;
	}

	Stage stage() {
		return stage;
	}

	boolean isActive() {
		return stage != Stage.INACTIVE;
	}

	void begin(Minecraft mc, boolean hasFailure) {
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
		if ((!owner.scaffolds().isEmpty() || owner.isTreeTarget()) && !Creative.isCreative(mc) && !hasFailure) {
			stage = Stage.PICKUP_HIGH;
		} else {
			stage = Stage.PICKUP_GROUND;
		}
		Bari.applySettings();
	}

	/** 執行一 tick 收尾流程；回傳 {@code true} 表示全部收尾完畢，應由 {@link MineTask} 結案。 */
	boolean tick(Minecraft mc, boolean hasFailure) {
		return switch (stage) {
			case PICKUP_HIGH -> {
				tickPickupHigh(mc, hasFailure);
				yield false;
			}
			case CLEANUP -> {
				tickCleanup(mc);
				yield false;
			}
			case PICKUP_GROUND -> tickPickupGround(mc, hasFailure);
			case INACTIVE -> true;
		};
	}

	void shiftTimers(long pausedTicks) {
		if (finishing >= 0) finishing += pausedTicks;
		if (pickupLastProgress > 0) pickupLastProgress += pausedTicks;
		if (stage == Stage.CLEANUP) {
			cleanStart += pausedTicks;
			cleanLastProgress += pausedTicks;
		}
	}

	void onResume() {
		diggingScaffold = null;
		if (stage == Stage.CLEANUP) {
			cleanTarget = null;
		} else if (stage == Stage.PICKUP_HIGH || stage == Stage.PICKUP_GROUND) {
			pickupKey = null;
			pickupBreakLeaf = null;
		}
	}

	void stopScaffoldDig(Minecraft mc) {
		if (mc != null && diggingScaffold != null && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
		diggingScaffold = null;
	}

	private void tickPickupHigh(Minecraft mc, boolean hasFailure) {
		if (Creative.isCreative(mc) || Inv.freeSlots(mc.player) == 0 || hasFailure
			|| agent.tick() - finishing > PICKUP_HIGH_TICKS) {
			enterCleanup(mc);
			return;
		}
		List<ItemEntity> drops = findMinedDrops(mc);
		if (drops.isEmpty()) {
			if (!sawDrop && agent.tick() - finishing < PICKUP_SPAWN_WAIT_TICKS) return;
			enterCleanup(mc);
			return;
		}
		sawDrop = true;
		BlockPos activeDig = owner.activeDig();
		if (activeDig != null) {
			BlockState digSt = mc.level.getBlockState(activeDig);
			if (digSt.is(BlockTags.LEAVES) && breakLeafForDrop(mc, activeDig)) {
				pickupLastProgress = agent.tick();
				highFallWaitTicks = 0;
				return;
			}
			owner.stopBreaking(mc);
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
			if (Reach.canReach(mc.player, leaf) && breakLeafForDrop(mc, leaf)) {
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
				enterCleanup(mc);
				return;
			}
			if (Bari.busy()) return;
			if (pickupStepStart != null && !mc.player.blockPosition().equals(pickupStepStart)
				&& ++pickupSteps <= MineTask.MAX_APPROACH_STEPS) {
				pickupBreakLeaf = null;
				pickupStepStart = null;
				pickupPillarAttempted = false;
				pickupLastProgress = agent.tick();
			}
			if (!nearestTrappedLeaf.equals(pickupBreakLeaf)) {
				pickupBreakLeaf = nearestTrappedLeaf;
				pickupPillarAttempted = false;
				Goal reachGoal = buildLeafBreakGoal(mc, nearestTrappedLeaf);
				if (reachGoal == null && owner.isTreeTarget()) {
					pickupPillarAttempted = true;
					if (owner.tryBreakScaffoldOverheadLeaf(mc, nearestTrappedLeaf)) {
						pickupBreakLeaf = null;
						pickupLastProgress = agent.tick();
						return;
					}
					reachGoal = owner.buildTreeScaffoldGoal(mc, nearestTrappedLeaf);
				}
				if (reachGoal != null) {
					pickupStepStart = mc.player.blockPosition().immutable();
					pickupLastProgress = agent.tick();
					owner.navigate(reachGoal);
					return;
				}
			} else if (owner.isTreeTarget() && !pickupPillarAttempted) {
				pickupPillarAttempted = true;
				if (owner.tryBreakScaffoldOverheadLeaf(mc, nearestTrappedLeaf)) {
					pickupBreakLeaf = null;
					pickupLastProgress = agent.tick();
					return;
				}
				Goal pillar = owner.buildTreeScaffoldGoal(mc, nearestTrappedLeaf);
				if (pillar != null) {
					pickupStepStart = mc.player.blockPosition().immutable();
					pickupLastProgress = agent.tick();
					owner.navigate(pillar);
					return;
				}
			}
			enterCleanup(mc);
			return;
		}
		if (waitingFall && ++highFallWaitTicks < HIGH_FALL_WAIT_TICKS) return;
		enterCleanup(mc);
	}

	private void enterCleanup(Minecraft mc) {
		owner.stopBreaking(mc);
		Bari.stopAll();
		owner.clearUsingScaffold();
		if (owner.scaffolds().isEmpty()) {
			stage = Stage.PICKUP_GROUND;
			finishing = agent.tick();
			pickupLastProgress = agent.tick();
			Bari.applySettings();
			return;
		}
		stage = Stage.CLEANUP;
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
		Set<BlockPos> scaffold = owner.scaffolds();
		int before = scaffold.size();
		scaffold.removeIf(b -> !retainScaffold(mc, b));
		int removed = before - scaffold.size();
		if (removed > 0) {
			cleanLastProgress = agent.tick();
			owner.markProgress();
			cleanWait = CLEAN_FALL_SETTLE_TICKS;
		}
		if (scaffold.isEmpty()
			|| agent.tick() - cleanStart > BlueprintPlanner.CLEAN_MAX_TICKS
			|| agent.tick() - cleanLastProgress > BlueprintPlanner.CLEAN_IDLE_TIMEOUT_TICKS) {
			stopScaffoldDig(mc);
			scaffold.clear();
			Bari.stopAll();
			stage = Stage.PICKUP_GROUND;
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
			c -> Reach.canReach(p, new BlockPos(c.x(), c.y(), c.z())), skippedCoords);
		if (nextCoord == null) return;
		BlockPos top = new BlockPos(nextCoord.x(), nextCoord.y(), nextCoord.z());
		if (Reach.canReach(p, top)) {
			cleanSkipped.remove(top);
			if (Bari.busy()) Bari.stopAll();
			Direction face = Reach.faceToward(p, top);
			Moves.lookAt(p, Reach.hit(top, face).getLocation());
			if (top.equals(diggingScaffold)) {
				mc.gameMode.continueDestroyBlock(top, face);
			} else {
				stopScaffoldDig(mc);
				BreakTask.equipBestTool(agent.hands, mc, mc.level.getBlockState(top));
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
			owner.navigate(reachScaffoldGoal(mc.level, top, p));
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

	private boolean tickPickupGround(Minecraft mc, boolean hasFailure) {
		if (Creative.isCreative(mc) || Inv.freeSlots(mc.player) == 0 || hasFailure
			|| agent.tick() - finishing > PICKUP_TICKS) {
			return true;
		}
		List<ItemEntity> drops = findMinedDrops(mc);
		if (drops.isEmpty()) {
			return sawDrop || agent.tick() - finishing >= PICKUP_SPAWN_WAIT_TICKS;
		}
		sawDrop = true;
		if (lastNearbyDrops >= 0 && drops.size() < lastNearbyDrops) {
			pickupLastProgress = agent.tick();
			owner.markProgress();
		}
		lastNearbyDrops = drops.size();
		if (agent.tick() - pickupLastProgress > PICKUP_IDLE_TICKS && !Bari.busy() && pickupBreakLeaf == null) {
			return true;
		}

		ItemEntity closest = drops.stream().min(Comparator.comparingDouble(e -> e.distanceToSqr(mc.player))).orElseThrow();
		if (isDropMidAir(mc.level, closest)) {
			pickupLastProgress = agent.tick();
			return false;
		}
		BlockPos leafSupport = findSupportingLeaf(mc, closest);
		boolean hasGroundSpot = hasNonLeafPickupSpot(mc.level, closest);
		if (MinePlanner.shouldBreakLeafForDrop(leafSupport != null, hasGroundSpot)) {
			pickupKey = null;
			if (Reach.canReach(mc.player, leafSupport) && breakLeafForDrop(mc, leafSupport)) {
				pickupLastProgress = agent.tick();
				return false;
			}
			// 樹葉支撐點超出距離或被遮住：走近樹葉再打破它
			if (!leafSupport.equals(pickupBreakLeaf)) {
				pickupBreakLeaf = leafSupport;
				Goal reachGoal = buildLeafBreakGoal(mc, leafSupport);
				owner.navigate(reachGoal != null ? reachGoal : new GoalGetToBlock(leafSupport));
			}
			return false;
		}
		pickupBreakLeaf = null;
		BlockPos at = closest.blockPosition();
		if (!at.equals(pickupKey) || !Bari.busy()) {
			pickupKey = at;
			owner.navigate(Moves.pickupGoal(mc.level, closest));
		}
		return false;
	}

	private boolean breakLeafForDrop(Minecraft mc, BlockPos leaf) {
		BlockHitResult hit = Reach.sightLine(mc.level, mc.player, mc.player.getEyePosition(), leaf);
		if (hit == null) {
			BlockPos lowerObs = owner.findObstructor(mc, leaf);
			if (lowerObs == null) return false;
			leaf = lowerObs;
			hit = Reach.sightLine(mc.level, mc.player, mc.player.getEyePosition(), leaf);
			if (hit == null) return false;
		}
		if (Bari.busy()) Bari.stopAll();
		BlockState st = mc.level.getBlockState(leaf);
		BreakTask.equipBestTool(agent.hands, mc, st);
		Direction face = hit.getDirection();
		Moves.lookAt(mc.player, hit.getLocation());
		boolean acted = leaf.equals(owner.activeDig())
			? mc.gameMode.continueDestroyBlock(leaf, face)
			: mc.gameMode.startDestroyBlock(leaf, face);
		if (acted) {
			owner.setActiveObstructorDig(leaf.immutable());
			mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		}
		return acted;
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
				goals.add(new GoalBlock(q.immutable()));
			}
		}
		if (goals.isEmpty()) return null;
		return goals.size() == 1 ? goals.getFirst() : new GoalComposite(goals.toArray(Goal[]::new));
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
		if (spots.isEmpty()) return new GoalGetToBlock(target);
		spots.sort(Comparator.comparingDouble(q -> q.distToCenterSqr(p.position())));
		Goal[] goals = spots.stream().limit(MineTask.MAX_STAND_GOALS).map(GoalBlock::new).toArray(Goal[]::new);
		return goals.length == 1 ? goals[0] : new GoalComposite(goals);
	}

	private static Coord coord(BlockPos p) {
		return new Coord(p.getX(), p.getY(), p.getZ());
	}
}
