package blockagent.game.step;

import blockagent.game.scan.AreaInspection;
import blockagent.game.act.Body;
import blockagent.game.nav.Walk;
import blockagent.game.act.Moves;
import blockagent.game.scan.HazardScan;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;

/**
 * 淺水上岸輔助(脫困反射共用)：從腳底有支撐的一格深淺水，BFS 找最多 8 步可走到乾地的路線並以方向鍵走回岸上。
 * 僅在 client thread 使用。
 */
public final class ShoreExit {
	public static final int MAX_STEPS = 8;
	public static final String NO_ROUTE_REASON = "stuck in water (no walkable route to shore found)";
	public static final String NO_ROUTE_HINT = "from solid footing use make_path to dry land at least as far away horizontally as it is higher, "
		+ "or use place_block to make a foothold if you have blocks and a reachable support face";

	public enum Result {WALKING, ARRIVED, FAILED}

	private record Node(BlockPos pos, Node previous, int steps) {
	}

	private final ArrayDeque<BlockPos> steps = new ArrayDeque<>();
	private final Body body;
	private final Walk walk;
	private ClientLevel level;
	private BlockPos from;
	private long deadline;
	private boolean requireSky;
	private Comparator<Direction> dirOrder;

	public ShoreExit(Body body, Walk walk) {
		this.walk = walk;
		this.body = body;
	}

	public boolean active() {
		return !steps.isEmpty();
	}

	/** 也算仍浮在水面正上方的玩家，避免水中跳起的瞬間被判成已上岸。 */
	public static boolean inWater(Minecraft mc) {
		var player = mc.player;
		if (player.isInWater() || player.isEyeInFluid(FluidTags.WATER)) return true;
		if (player.onGround()) return false;
		BlockPos below = player.blockPosition().below();
		var state = mc.level.getBlockState(below);
		return state.getFluidState().is(FluidTags.WATER) && state.getCollisionShape(mc.level, below).isEmpty();
	}

	/** 已離開水面，雙腳踩在可站穩的乾地。 */
	public static boolean onDryGround(Minecraft mc) {
		var player = mc.player;
		return player.onGround() && !inWater(mc) && dryGround(mc.level, player.blockPosition(), false);
	}

	/** 嘗試從目前位置規劃淺水上岸路線；成功時停下導航並回傳 true。 */
	public boolean start(Minecraft mc, long deadlineTick, Comparator<Direction> directionOrder, boolean requireSky) {
		var player = mc.player;
		if (player == null || mc.level == null) return false;
		BlockPos start = player.blockPosition();
		if (player.isEyeInFluid(FluidTags.WATER)) return false;
		// 浮在 1 格淺水表面時 blockPosition 可能暫時落在水面上方的空氣格
		if (!shallowWater(mc.level, start, requireSky)) {
			if (mc.level.getBlockState(start).isAir() && shallowWater(mc.level, start.below(), requireSky)) {
				start = start.below();
			} else {
				return false;
			}
		}
		this.requireSky = requireSky;
		this.dirOrder = directionOrder;
		if (!planRoute(mc.level, start)) return false;
		walk.halt();
		level = mc.level;
		deadline = deadlineTick;
		return true;
	}

	/** 推進一步淺水上岸；抵達乾地回 ARRIVED，逾時或無路回 FAILED。 */
	public Result tick(Minecraft mc, long nowTick, boolean userLooking, Runnable onStepProgress) {
		var player = mc.player;
		if (player == null || mc.level != level || player.isEyeInFluid(FluidTags.WATER) || nowTick >= deadline) {
			stop();
			return Result.FAILED;
		}
		BlockPos here = player.blockPosition();
		if (onDryGround(mc) && (!requireSky || mc.level.canSeeSky(here.above()))) {
			stop();
			return Result.ARRIVED;
		}
		BlockPos next = steps.getFirst();
		boolean last = steps.size() == 1;
		boolean rising = next.getY() > from.getY();
		boolean onRoute = here.atY(from.getY()).equals(from) || here.atY(next.getY()).equals(next);
		if (!onRoute || !shallowWater(mc.level, from, requireSky)
			|| !(last ? dryGround(mc.level, next, requireSky) : shallowWater(mc.level, next, requireSky))
			|| (rising && !mc.level.getBlockState(from.above(2)).isAir())) {
			// 水流可能把玩家推進相鄰格。只從仍可安全踩地的淺水重找路，沿用原本時限。
			if (!shallowWater(mc.level, here, requireSky) || !planRoute(mc.level, here)) {
				stop();
				return Result.FAILED;
			}
			return Result.WALKING;
		}
		var center = Vec3.atBottomCenterOf(next);
		if (here.equals(next) && player.position().subtract(center).horizontalDistanceSqr() < 0.09) {
			if (!last) {
				steps.removeFirst();
				from = next;
				if (onStepProgress != null) onStepProgress.run();
			}
			return Result.WALKING;
		}
		if (userLooking) return Result.WALKING;
		Moves.lookAt(player, new Vec3(center.x, player.getEyeY(), center.z));
		body.press(Body.Key.FORWARD);
		body.press(Body.Key.JUMP, rising);
		return Result.WALKING;
	}

	public void shiftDeadline(long pausedTicks) {
		if (deadline > 0) deadline += pausedTicks;
	}

	public void stop() {
		steps.clear();
		level = null;
		from = null;
	}

	private boolean planRoute(ClientLevel world, BlockPos start) {
		Direction[] directions = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};
		if (dirOrder != null) Arrays.sort(directions, dirOrder);
		var pending = new ArrayDeque<Node>();
		var visited = new HashSet<BlockPos>();
		pending.add(new Node(start, null, 0));
		visited.add(start);
		while (!pending.isEmpty()) {
			Node here = pending.removeFirst();
			for (Direction direction : directions) {
				BlockPos next = here.pos().relative(direction);
				if (dryGround(world, next, requireSky)) {
					setRoute(start, next, here);
					return true;
				}
				if (dryGround(world, next.above(), requireSky) && world.getBlockState(here.pos().above(2)).isAir()) {
					setRoute(start, next.above(), here);
					return true;
				}
				if (here.steps() + 1 < MAX_STEPS && visited.add(next) && shallowWater(world, next, requireSky)) {
					pending.addLast(new Node(next, here, here.steps() + 1));
				}
			}
		}
		return false;
	}

	private void setRoute(BlockPos start, BlockPos shore, Node lastWater) {
		from = start;
		steps.clear();
		steps.add(shore);
		for (Node at = lastWater; at.previous() != null; at = at.previous()) {
			steps.addFirst(at.pos());
		}
	}

	private static boolean openWithFooting(ClientLevel world, BlockPos feet, boolean requireSky) {
		if (!AreaInspection.validTarget(world, feet) || (requireSky && !world.canSeeSky(feet.above()))
			|| !world.getBlockState(feet.above()).isAir()) return false;
		BlockPos below = feet.below();
		var floor = world.getBlockState(below);
		return floor.getFluidState().isEmpty() && !HazardScan.hurtsToStandOn(floor)
			&& floor.isFaceSturdy(world, below, Direction.UP);
	}

	private static boolean shallowWater(ClientLevel world, BlockPos feet, boolean requireSky) {
		return openWithFooting(world, feet, requireSky) && world.getBlockState(feet).is(Blocks.WATER);
	}

	private static boolean dryGround(ClientLevel world, BlockPos feet, boolean requireSky) {
		return openWithFooting(world, feet, requireSky) && world.getBlockState(feet).isAir();
	}

}
