package blockagent.game.combat;

import blockagent.core.StuckPolicy;
import blockagent.game.nav.Walk;
import blockagent.game.scan.HazardScan;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import java.util.function.ToIntFunction;

/** 估計鄰近掩體的步行成本與沿路曝露，實際移動交由導航。 */
public final class CoverRoute {
	/** 只找水平 8 格、上下 2 格內的掩體：衝刺 0.28 格/tick 約 1.5 秒走得到，再遠就不值得跑。 */
	private static final int SEARCH_RADIUS = 8;
	private static final int SEARCH_HEIGHT = 2;
	/** 最多展開這麼多格就停(要在一個 tick 內算完)。 */
	private static final int SEARCH_LIMIT = 256;
	/** 沿路被射手看到的一格多算 2 步：寧可多繞兩格也不走在視線裡。 */
	private static final int EXPOSURE_COST = 2;
	/** 找不到掩體之後這麼久(半秒)內不重找，免得每 tick 重算。 */
	private static final int RETRY_TICKS = 10;

	private final Walk walk;
	private final Set<BlockPos> rejected = new HashSet<>();
	private BlockPos goal;
	private BlockPos lastPosition;
	private long movedAt;
	private long failedAt = Long.MIN_VALUE / 2;

	private record Step(BlockPos pos, int cost, int exposed) {
	}

	public CoverRoute(Walk walk) {
		this.walk = walk;
	}

	public void clear() {
		rejected.clear();
		goal = null;
		lastPosition = null;
		failedAt = Long.MIN_VALUE / 2;
	}

	/** 射手或玩家移動時驗證掩體；無路可走時節流重試。 */
	public BlockPos choose(Minecraft mc, List<? extends Entity> shooters, long now) {
		if (shooters.isEmpty()) return null;
		BlockPos position = mc.player.blockPosition();
		boolean hadGoal = goal != null;
		if (hadGoal) {
			if (!position.equals(lastPosition)) movedAt = now;
			lastPosition = position;
			long still = now - movedAt;
			boolean stalled = StuckPolicy.isStalled(StuckPolicy.Category.COMBAT, still)
				|| (!walk.active() && still >= StuckPolicy.IDLE_CONFIRM_TICKS);
			if (!position.equals(goal) && stalled) {
				rejected.add(goal);
				goal = null;
			} else if (exposure(mc, goal, shooters) == 0 && canStand(mc.level, goal)) {
				return goal;
			} else {
				goal = null;
			}
		}
		if (shouldThrottleRetry(hadGoal, now, failedAt)) return null;
		goal = find(mc, position, shooters);
		failedAt = goal == null ? now : Long.MIN_VALUE / 2;
		lastPosition = position;
		movedAt = now;
		return goal;
	}

	static boolean shouldThrottleRetry(boolean hadGoal, long now, long failedAt) {
		return !hadGoal && now - failedAt < RETRY_TICKS;
	}

	static BlockPos resolveOrigin(BlockPos start, boolean standStart, boolean onGround, boolean inWater, boolean standBelow) {
		if (standStart) return start;
		if (!onGround && standBelow) return start.below();
		return (onGround || inWater) ? start : null;
	}

	private BlockPos find(Minecraft mc, BlockPos start, List<? extends Entity> shooters) {
		Level level = mc.level;
		if (!level.isLoaded(start)) return null;
		BlockPos origin = resolveOrigin(start, canStand(level, start), mc.player.onGround(),
			mc.player.isInWater(), canStand(level, start.below()));
		if (origin == null) return null;
		return search(origin, rejected, nearestShooter(origin, shooters) + 1,
			(pos, dir) -> adjacentStep(level, pos, dir),
			pos -> exposure(mc, pos, shooters),
			pos -> nearestShooter(pos, shooters),
			pos -> lavaNearby(level, pos));
	}

	/** 依步行步數、高低差與沿路曝露成本搜尋最近的安全掩體(純邏輯，供單元測試直接驗證)。 */
	static BlockPos search(BlockPos origin, Set<BlockPos> rejected, double minGap,
		BiFunction<BlockPos, Direction, BlockPos> step, ToIntFunction<BlockPos> exposure,
		ToDoubleFunction<BlockPos> nearestShooter, Predicate<BlockPos> hazard) {
		PriorityQueue<Step> open = new PriorityQueue<>(Comparator.comparingInt(Step::cost));
		Map<BlockPos, Integer> costs = new HashMap<>();
		Map<BlockPos, Integer> visibility = new HashMap<>();
		open.add(new Step(origin, 0, exposure.applyAsInt(origin)));
		costs.put(origin, 0);
		int expanded = 0;
		while (!open.isEmpty() && expanded < SEARCH_LIMIT) {
			Step current = open.remove();
			if (current.cost() != costs.get(current.pos())) continue;
			expanded++;
			if (current.exposed() == 0 && !current.pos().equals(origin) && !rejected.contains(current.pos())
				&& nearestShooter.applyAsDouble(current.pos()) >= minGap && !hazard.test(current.pos())) {
				return current.pos();
			}
			for (Direction direction : Direction.Plane.HORIZONTAL) {
				BlockPos next = step.apply(current.pos(), direction);
				if (next == null || Math.abs(next.getX() - origin.getX()) > SEARCH_RADIUS
					|| Math.abs(next.getY() - origin.getY()) > SEARCH_HEIGHT
					|| Math.abs(next.getZ() - origin.getZ()) > SEARCH_RADIUS) continue;
				int exposed = visibility.computeIfAbsent(next, exposure::applyAsInt);
				int cost = current.cost() + 1 + Math.abs(next.getY() - current.pos().getY())
					+ EXPOSURE_COST * exposed;
				if (cost >= costs.getOrDefault(next, Integer.MAX_VALUE)) continue;
				costs.put(next, cost);
				open.add(new Step(next, cost, exposed));
			}
		}
		return null;
	}

	/** 只考慮平移、一步跳上或往下走一格。 */
	private static BlockPos adjacentStep(Level level, BlockPos from, Direction direction) {
		BlockPos side = from.relative(direction);
		if (canStand(level, side)) return side;
		if (passable(level, side) && passable(level, side.above()) && canStand(level, side.below())) return side.below();
		if (passable(level, from.above(2)) && canStand(level, side.above())) return side.above();
		return null;
	}

	/**
	 * 站得住(ARCHITECTURE §4.1，{@link HazardScan#standable})、腳和頭那格走得過去、地板是完整的面而且不是液體，
	 * 也不碰到碰到才傷人的方塊(§4.2：甜莓叢、細雪、岩漿塊、仙人掌旁…)。
	 */
	private static boolean canStand(Level level, BlockPos pos) {
		if (!HazardScan.standable(level, pos) || !passable(level, pos) || !passable(level, pos.above())) return false;
		BlockPos below = pos.below();
		var floor = level.getBlockState(below);
		return floor.getFluidState().isEmpty() && floor.isFaceSturdy(level, below, Direction.UP) && !HazardScan.contactTouches(level, pos);
	}

	/** 走得過去：沒有液體、沒有碰撞、不是蜘蛛網(會卡住)、不是火。 */
	private static boolean passable(Level level, BlockPos pos) {
		var state = level.getBlockState(pos);
		return state.getFluidState().isEmpty() && state.getCollisionShape(level, pos).isEmpty()
			&& !HazardScan.snares(state) && !HazardScan.burns(state);
	}

	/** 掩體不選碰到岩漿或火的格子(§4.2：在裡面或相鄰 1 格)。 */
	private static boolean lavaNearby(Level level, BlockPos pos) {
		return HazardScan.burnTouches(level, pos);
	}

	private static double nearestShooter(BlockPos pos, List<? extends Entity> shooters) {
		Vec3 center = Vec3.atBottomCenterOf(pos);
		double best = Double.MAX_VALUE;
		for (Entity shooter : shooters) best = Math.min(best, center.distanceTo(shooter.position()));
		return best;
	}

	private static int exposure(Minecraft mc, BlockPos pos, List<? extends Entity> shooters) {
		Vec3 eyes = Vec3.atBottomCenterOf(pos).add(0, mc.player.getEyeHeight(), 0);
		int visible = 0;
		for (Entity shooter : shooters) {
			if (mc.level.clip(new ClipContext(shooter.getEyePosition(), eyes, ClipContext.Block.COLLIDER,
				ClipContext.Fluid.NONE, shooter)).getType() == HitResult.Type.MISS) {
				visible++;
			}
		}
		return visible;
	}
}
