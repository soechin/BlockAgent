package blockagent.game.step;

import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.world.Hazards;
import blockagent.game.scan.AreaInspection;
import blockagent.game.act.Body;
import blockagent.game.nav.Goals;
import blockagent.game.nav.NavWindow;
import blockagent.game.nav.Walk;
import blockagent.game.act.Moves;
import blockagent.game.scan.HazardScan;
import blockagent.game.world.WaterFloat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.function.Predicate;

/**
 * 從水裡回到站得住的地方(goto 的補救與脫困反射共用，兩者都只透過這裡上岸)：
 * <ul>
 * <li>踩在淺水裡：BFS 找最多 {@link #MAX_STEPS} 步可走到乾地的路線，以方向鍵沿水面走回岸上。</li>
 * <li>在深水裡({@link Hazards#deepWater}，踩不到底或頭在水裡)：交給導航游到範圍內最近的站位({@link Hazards#foothold}，
 *     乾地或淺水)，游法、換氣與溺水照導航與溺水反射既有的規則。這一段不另設時限，由導航自己結案(每一步的逾時、找不到路)。</li>
 * </ul>
 * 上不了岸的原因由 {@link #failure} 交代。僅在 client thread 使用。
 */
public final class ShoreExit {
	public static final int MAX_STEPS = 8;
	/**
	 * 深水裡找站位的範圍：水平半徑與上下各幾格。設計取捨：直線游到範圍邊上最多約 17.3(水平走斜線的估法)+ 8 ≈ 25 格，
	 * 照 {@code NavCosts.SWIM_ONE_BLOCK_TICKS}(9.1)約 230 tick，比一口氣(javap 26.3 {@code Entity.getMaxAirSupply} 300 tick)短；
	 * 更遠的岸不找，代價是範圍外才有岸時照實回報上不了岸，換來一次掃描最多 33×33×17 格。
	 */
	public static final int FOOTHOLD_RADIUS = 16;
	public static final int FOOTHOLD_RISE = 8;
	public static final String NO_ROUTE_REASON = "stuck in water (no walkable route to shore found)";
	/** 深水裡範圍內沒有站位。 */
	public static final String NO_FOOTHOLD_REASON = "stuck in water (no route to shore: nothing to stand on within "
		+ FOOTHOLD_RADIUS + " blocks)";
	/** 深水裡導航游不到站位，後面接導航交代的原因。 */
	public static final String SWIM_FAILED_REASON = "stuck in water (no route to shore: could not swim to a spot to stand on: ";
	public static final String NO_ROUTE_HINT = "from solid footing use make_path to dry land at least as far away horizontally as it is higher, "
		+ "or use place_block to make a foothold if you have blocks and a reachable support face";

	public enum Result {WALKING, ARRIVED, FAILED}

	/** 離站位又近了這麼多格才算游出一步(通知呼叫端有進展)；設計取捨：一格，浮在水面上下晃動不算。 */
	private static final double SWIM_PROGRESS_BLOCKS = 1.0;

	/** 正在怎麼上岸：沒有、淺水裡沿水面走、深水裡交給導航游。 */
	private enum Mode {NONE, WADE, SWIM}

	private record Node(BlockPos pos, Node previous, int steps) {
	}

	private final ArrayDeque<BlockPos> steps = new ArrayDeque<>();
	private final Body body;
	private final Walk walk;
	private ClientLevel level;
	private BlockPos from;
	private long deadline;
	private Comparator<Direction> dirOrder;
	private Mode mode = Mode.NONE;
	/** 深水裡交給導航的目標(範圍內的站位)。 */
	private Goal swimGoal;
	/** 游的時候離站位最近到過多近(有進展才通知呼叫端)。 */
	private double swimBest;
	private String failure = NO_ROUTE_REASON;

	public ShoreExit(Body body, Walk walk) {
		this.walk = walk;
		this.body = body;
	}

	public boolean active() {
		return mode != Mode.NONE;
	}

	/** 最近一次上不了岸的原因({@link #start} 回 false 或 {@link #tick} 回 FAILED 之後)。 */
	public String failure() {
		return failure;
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
		return player.onGround() && !inWater(mc) && dryGround(mc.level, player.blockPosition());
	}

	/**
	 * 人已經站得住：踩在地上而且不在水裡，或在水裡踩得到底(頭不在水裡)。
	 * 在淺水裡跳起時腳位可能暫時算到水面上方的空氣格，這時看下面那格水。
	 */
	public static boolean standing(Minecraft mc) {
		var player = mc.player;
		if (player.isEyeInFluid(FluidTags.WATER)) return false;
		if (player.onGround() && !inWater(mc)) return true;
		BlockPos feet = player.blockPosition();
		Hazards.Terrain t = HazardScan.terrain(mc.level);
		int x = feet.getX(), y = feet.getY(), z = feet.getZ();
		if (!t.solid(x, y, z) && !t.fluid(x, y, z) && t.water(x, y - 1, z)) feet = feet.below();
		return inWater(mc) && WaterFloat.hasShallowFooting(mc.level, feet);
	}

	/**
	 * 開始上岸：踩在淺水裡就規劃沿水面走的路線(停下導航)；在深水裡就叫導航游到最近的站位。
	 * 開始不了回 false，原因看 {@link #failure}(深水範圍內沒有站位，或淺水找不到走得上去的岸)。
	 * {@code deadlineTick} 只管淺水那一段；深水那一段由導航自己結案。
	 */
	public boolean start(Minecraft mc, long deadlineTick, Comparator<Direction> directionOrder) {
		failure = NO_ROUTE_REASON;
		var player = mc.player;
		if (player == null || mc.level == null) return false;
		if (startWading(mc, deadlineTick, directionOrder)) return true;
		if (!inWater(mc) || standing(mc)) return false;
		return startSwimming(mc);
	}

	private boolean startWading(Minecraft mc, long deadlineTick, Comparator<Direction> directionOrder) {
		var player = mc.player;
		BlockPos start = player.blockPosition();
		if (player.isEyeInFluid(FluidTags.WATER)) return false;
		// 浮在 1 格淺水表面時 blockPosition 可能暫時落在水面上方的空氣格
		if (!shallowWater(mc.level, start)) {
			if (mc.level.getBlockState(start).isAir() && shallowWater(mc.level, start.below())) {
				start = start.below();
			} else {
				return false;
			}
		}
		this.dirOrder = directionOrder;
		if (!planRoute(mc.level, start)) return false;
		walk.halt();
		level = mc.level;
		deadline = deadlineTick;
		mode = Mode.WADE;
		return true;
	}

	private boolean startSwimming(Minecraft mc) {
		BlockPos here = mc.player.blockPosition();
		List<BlockPos> spots = footholds(HazardScan.terrain(mc.level), floor -> NavWindow.isLowFloor(mc.level, floor), here);
		if (spots.isEmpty()) {
			failure = NO_FOOTHOLD_REASON;
			return false;
		}
		swimGoal = Goals.atAnyOf(spots);
		swimBest = Goals.distance(swimGoal, here);
		walk.to(swimGoal);
		level = mc.level;
		mode = Mode.SWIM;
		return true;
	}

	/**
	 * 深水第一步就到得了的站位：範圍內的淺水，前後左右同一層有深水(游過去)；站得住的乾地，前後左右同一層或低一層有深水(上岸)。
	 * 導航在水裡只會游與上岸({@code ActionRules})，從深水出發的路線碰到的第一個站位一定是這兩種之一，所以最近的站位一定在裡面，
	 * 而離水較遠的陸地(數量多、每個搜尋節點都要比)不用收進目標。腳下是低地板(土徑、耕地)的乾地，導航把站位算在地板那格，也一起收進來。
	 */
	static List<BlockPos> footholds(Hazards.Terrain t, Predicate<BlockPos> lowFloor, BlockPos center) {
		List<BlockPos> out = new ArrayList<>();
		int r = FOOTHOLD_RADIUS;
		for (int dx = -r; dx <= r; dx++) {
			for (int dz = -r; dz <= r; dz++) {
				if (dx * dx + dz * dz > r * r) continue;
				int x = center.getX() + dx, z = center.getZ() + dz;
				for (int y = center.getY() - FOOTHOLD_RISE; y <= center.getY() + FOOTHOLD_RISE; y++) {
					if (Hazards.shallowWater(t, x, y, z)) {
						if (besideDeepWater(t, x, y, z)) out.add(new BlockPos(x, y, z));
					} else if (Hazards.standable(t, x, y, z) && (besideDeepWater(t, x, y, z) || besideDeepWater(t, x, y - 1, z))) {
						BlockPos feet = new BlockPos(x, y, z);
						out.add(feet);
						if (lowFloor.test(feet.below())) out.add(feet.below());
					}
				}
			}
		}
		return out;
	}

	private static boolean besideDeepWater(Hazards.Terrain t, int x, int y, int z) {
		return Hazards.deepWater(t, x + 1, y, z) || Hazards.deepWater(t, x - 1, y, z)
			|| Hazards.deepWater(t, x, y, z + 1) || Hazards.deepWater(t, x, y, z - 1);
	}

	/**
	 * 推進一步上岸：站得住(淺水那一段是踩上乾地)回 ARRIVED，逾時或無路回 FAILED(原因看 {@link #failure})。
	 * {@code onStepProgress} 在離岸又近了一步時呼叫。
	 */
	public Result tick(Minecraft mc, long nowTick, boolean userLooking, Runnable onStepProgress) {
		if (mode == Mode.SWIM) return swim(mc, onStepProgress);
		var player = mc.player;
		if (player == null || mc.level != level || player.isEyeInFluid(FluidTags.WATER) || nowTick >= deadline) {
			stop();
			return Result.FAILED;
		}
		BlockPos here = player.blockPosition();
		if (onDryGround(mc)) {
			stop();
			return Result.ARRIVED;
		}
		BlockPos next = steps.getFirst();
		boolean last = steps.size() == 1;
		boolean rising = next.getY() > from.getY();
		boolean onRoute = here.atY(from.getY()).equals(from) || here.atY(next.getY()).equals(next);
		if (!onRoute || !shallowWater(mc.level, from)
			|| !(last ? dryGround(mc.level, next) : shallowWater(mc.level, next))
			|| (rising && !mc.level.getBlockState(from.above(2)).isAir())) {
			// 水流可能把玩家推進相鄰格。只從仍可安全踩地的淺水重找路，沿用原本時限。
			if (!shallowWater(mc.level, here) || !planRoute(mc.level, here)) {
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

	/** 深水那一段：導航在游；人站得住了就算到，導航停下而人還站不住就照導航交代的原因失敗。 */
	private Result swim(Minecraft mc, Runnable onStepProgress) {
		var player = mc.player;
		if (player == null || mc.level != level) {
			failure = SWIM_FAILED_REASON + "left the world)";
			stop();
			return Result.FAILED;
		}
		if (standing(mc)) {
			stop();
			return Result.ARRIVED;
		}
		if (!walk.active()) {
			NavOutcome outcome = walk.outcome();
			stop();
			if (outcome != null && !outcome.isFailure()) return Result.ARRIVED;
			failure = SWIM_FAILED_REASON + (outcome == null ? "navigation stopped" : outcome.detail()) + ")";
			return Result.FAILED;
		}
		double left = Goals.distance(swimGoal, player.blockPosition());
		if (left + SWIM_PROGRESS_BLOCKS <= swimBest) {
			swimBest = left;
			if (onStepProgress != null) onStepProgress.run();
		}
		return Result.WALKING;
	}

	public void stop() {
		if (mode == Mode.SWIM) walk.halt();
		mode = Mode.NONE;
		swimGoal = null;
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
				if (dryGround(world, next)) {
					setRoute(start, next, here);
					return true;
				}
				if (dryGround(world, next.above()) && world.getBlockState(here.pos().above(2)).isAir()) {
					setRoute(start, next.above(), here);
					return true;
				}
				if (here.steps() + 1 < MAX_STEPS && visited.add(next) && shallowWater(world, next)) {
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

	private static boolean openWithFooting(ClientLevel world, BlockPos feet) {
		if (!AreaInspection.validTarget(world, feet) || !world.getBlockState(feet.above()).isAir()) return false;
		BlockPos below = feet.below();
		var floor = world.getBlockState(below);
		return floor.getFluidState().isEmpty() && !HazardScan.hurtsToStandOn(floor)
			&& floor.isFaceSturdy(world, below, Direction.UP);
	}

	private static boolean shallowWater(ClientLevel world, BlockPos feet) {
		return openWithFooting(world, feet) && world.getBlockState(feet).is(Blocks.WATER);
	}

	private static boolean dryGround(ClientLevel world, BlockPos feet) {
		return openWithFooting(world, feet) && world.getBlockState(feet).isAir();
	}

}
