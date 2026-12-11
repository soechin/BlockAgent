package blockagent.game.nav.baritone;


import blockagent.game.scan.Reach;
import blockagent.game.Agent;
import baritone.utils.BlockStateInterface;
import blockagent.core.world.DoorwayPolicy;
import blockagent.core.world.DoorwayPolicy.Dir;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 判斷鐵門(IRON_DOOR)是否附帶可從玩家這側觸發的紅石開關(壓力板、按鈕、拉桿，docs/REVIEW.md R90)。
 * <p>
 * 執行緒安全契約：尋路階段({@link #traverseDoorMiningCost}、{@link #canWalkThroughIronDoor})會在 Baritone
 * 背景尋路執行緒被呼叫，因此只能透過 {@link BlockStateInterface#access} 或方法傳入的 {@link BlockGetter} 讀快照方塊，
 * 絕不碰 {@code Minecraft.level} 或玩家實體。
 */
public final class IronDoorSupport {
	/** 單半格鐵門等待開關觸發的估算成本(兩半格合計 +6.0 tick，低於破牆與繞遠路，又低於 Baritone maxCostIncrease=10)。 */
	public static final double SWITCH_APPROACH_PENALTY_HALF = 3.0d;
	/** 站上 {@code src} 時按按鈕/拉桿的最大互動半徑平方(原版生存模式觸及距離約 4.5 格)。 */
	private static final double SWITCH_REACH_SQ = 4.5d * 4.5d;
	/** 成人玩家站立眼高(原版 EntityDimensions eyeHeight = 1.62)。 */
	private static final double PLAYER_EYE_HEIGHT = 1.62d;

	public enum SwitchKind {
		BUTTON,
		LEVER
	}

	public record ManualSwitch(BlockPos pos, SwitchKind kind, boolean powered, Vec3 hitVec) {
	}

	private IronDoorSupport() {
	}

	/**
	 * Baritone {@code MovementTraverse.cost} 查詢目標格挖除成本時呼叫(背景尋路執行緒安全)。
	 * 回傳 {@code >= 0} 代表這半格鐵門可開門通過而不必破壞；回傳 {@code < 0} 代表交回 Baritone 預設邏輯(無開關維持 COST_INF)。
	 */
	public static double traverseDoorMiningCost(BlockStateInterface bsi, int srcX, int srcY, int srcZ,
												int blockX, int blockY, int blockZ, BlockState state) {
		Agent agent = Agent.get();
		if (agent == null || !agent.session.isRunning() || !state.is(Blocks.IRON_DOOR)) return -1.0d;
		Dir moveDir = Dir.fromStep(blockX - srcX, blockZ - srcZ);
		if (moveDir == null) return -1.0d;
		if (state.getValue(DoorBlock.OPEN)) {
			Dir facing = toDir(state.getValue(DoorBlock.FACING));
			boolean rightHinge = state.getValue(DoorBlock.HINGE) == DoorHingeSide.RIGHT;
			return facing != null && !DoorwayPolicy.doorBlocksEntry(facing, rightHinge, true, moveDir) ? 0.0d : -1.0d;
		}
		BlockPos lower = lowerHalfPos(blockX, blockY, blockZ, state);
		return hasAccessibleSwitchFrom(bsi.access, srcX, srcY, srcZ, lower, moveDir) ? SWITCH_APPROACH_PENALTY_HALF : -1.0d;
	}

	/**
	 * Baritone 執行移動前的 {@code prepared} 與 {@code toBreak} 檢查(client thread 或快照 {@link BlockGetter})。
	 * 只有已開啟或進門方向有可用開關的鐵門才視為可通過而不嘗試左鍵破壞。
	 */
	public static boolean canWalkThroughIronDoor(BlockGetter access, BlockPos src, BlockPos dest, BlockPos checkPos) {
		Agent agent = Agent.get();
		if (agent == null || !agent.session.isRunning()) return false;
		BlockState state = access.getBlockState(checkPos);
		if (!state.is(Blocks.IRON_DOOR)) return false;
		Dir moveDir = Dir.fromStep(dest.getX() - src.getX(), dest.getZ() - src.getZ());
		if (moveDir == null) return false;
		if (state.getValue(DoorBlock.OPEN)) {
			Dir facing = toDir(state.getValue(DoorBlock.FACING));
			boolean rightHinge = state.getValue(DoorBlock.HINGE) == DoorHingeSide.RIGHT;
			if (facing != null && !DoorwayPolicy.doorBlocksEntry(facing, rightHinge, true, moveDir)) return true;
		}
		BlockPos lower = lowerHalfPos(checkPos.getX(), checkPos.getY(), checkPos.getZ(), state);
		return hasAccessibleSwitchFrom(access, src.getX(), src.getY(), src.getZ(), lower, moveDir);
	}

	/** 壓力板在 {@code platePos} 是否直接或透過腳下紅石導體供電給這扇門(背景尋路執行緒安全)。 */
	public static boolean platePowersDoor(BlockGetter access, BlockPos platePos, BlockPos doorLower) {
		BlockState plate = access.getBlockState(platePos);
		if (!(plate.getBlock() instanceof BasePressurePlateBlock)) return false;
		BlockPos doorUpper = doorLower.above();
		if (isSixNeighbor(platePos, doorLower) || isSixNeighbor(platePos, doorUpper)) return true;
		BlockPos support = platePos.below();
		BlockState supportState = access.getBlockState(support);
		return supportState.isRedstoneConductor(access, support)
			&& (isSixNeighbor(support, doorLower) || isSixNeighbor(support, doorUpper));
	}

	/** 玩家端 execution 時尋找視線可及且會供電給這扇鐵門的手動開關(按鈕優先，其次拉桿)。 */
	public static ManualSwitch findReachableManualSwitch(Level level, LocalPlayer player, BlockPos doorPos,
														 Dir moveDir, boolean exiting) {
		if (level == null || player == null || moveDir == null) return null;
		BlockState doorState = level.getBlockState(doorPos);
		BlockPos doorLower = doorState.is(Blocks.IRON_DOOR)
			? lowerHalfPos(doorPos.getX(), doorPos.getY(), doorPos.getZ(), doorState)
			: doorPos;
		BlockPos doorUpper = doorLower.above();
		Vec3 eye = player.getEyePosition();

		ManualSwitch best = null;
		double bestScore = Double.MAX_VALUE;
		for (BlockPos sw : BlockPos.betweenClosed(doorLower.offset(-2, -1, -2), doorUpper.offset(2, 2, 2))) {
			if (sw.equals(doorLower) || sw.equals(doorUpper)) continue;
			BlockState swState = level.getBlockState(sw);
			SwitchKind kind = switchKind(swState);
			if (kind == null) continue;
			boolean swPowered = isSwitchPowered(swState, kind);
			// 拉桿已開著卻仍沒開門多半接錯或反向，不應在門口亂扳開著的拉桿；按鈕已按下時可回傳等待伺服器同步
			if (kind == SwitchKind.LEVER && swPowered) continue;
			if (!exiting && !matchesApproachSide(doorLower, sw, swState, moveDir)) continue;
			if (!manualSwitchPowersDoor(level, sw, swState, doorLower, doorUpper)) continue;
			if (!player.isWithinBlockInteractionRange(sw, 0.0)) continue;
			BlockHitResult hit = Reach.sightLine(level, player, eye, sw);
			if (hit == null) continue;
			double score = eye.distanceToSqr(hit.getLocation()) + (kind == SwitchKind.BUTTON ? 0.0d : 1.0d);
			if (score < bestScore) {
				bestScore = score;
				best = new ManualSwitch(sw.immutable(), kind, swPowered, hit.getLocation());
			}
		}
		return best;
	}

	public static BlockPos lowerHalfPos(int x, int y, int z, BlockState state) {
		if (state.hasProperty(DoorBlock.HALF) && state.getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER) {
			return new BlockPos(x, y - 1, z);
		}
		return new BlockPos(x, y, z);
	}

	public static Dir toDir(Direction d) {
		return switch (d) {
			case NORTH -> Dir.NORTH;
			case EAST -> Dir.EAST;
			case SOUTH -> Dir.SOUTH;
			case WEST -> Dir.WEST;
			default -> null;
		};
	}

	public static Direction toDirection(Dir d) {
		return switch (d) {
			case NORTH -> Direction.NORTH;
			case EAST -> Direction.EAST;
			case SOUTH -> Direction.SOUTH;
			case WEST -> Direction.WEST;
		};
	}

	private static boolean hasAccessibleSwitchFrom(BlockGetter access, int srcX, int srcY, int srcZ,
												   BlockPos doorLower, Dir moveDir) {
		BlockPos srcPos = new BlockPos(srcX, srcY, srcZ);
		if (platePowersDoor(access, srcPos, doorLower)) return true;

		BlockPos doorUpper = doorLower.above();
		double eyeX = srcX + 0.5d;
		double eyeY = srcY + PLAYER_EYE_HEIGHT;
		double eyeZ = srcZ + 0.5d;
		BlockPos.MutableBlockPos sw = new BlockPos.MutableBlockPos();
		for (int dx = -2; dx <= 2; dx++) {
			for (int dy = -1; dy <= 3; dy++) {
				for (int dz = -2; dz <= 2; dz++) {
					int sx = doorLower.getX() + dx;
					int sy = doorLower.getY() + dy;
					int sz = doorLower.getZ() + dz;
					if (sx == doorLower.getX() && sz == doorLower.getZ()
						&& (sy == doorLower.getY() || sy == doorUpper.getY())) {
						continue;
					}
					sw.set(sx, sy, sz);
					BlockState swState = access.getBlockState(sw);
					SwitchKind kind = switchKind(swState);
					if (kind == null) continue;
					if (kind == SwitchKind.LEVER && swState.getValue(LeverBlock.POWERED)) continue;
					if (!matchesApproachSide(doorLower, sw, swState, moveDir)) continue;
					double ddx = eyeX - (sx + 0.5d);
					double ddy = eyeY - (sy + 0.5d);
					double ddz = eyeZ - (sz + 0.5d);
					if (ddx * ddx + ddy * ddy + ddz * ddz > SWITCH_REACH_SQ) continue;
					if (manualSwitchPowersDoor(access, sw, swState, doorLower, doorUpper)) return true;
				}
			}
		}
		return false;
	}

	private static SwitchKind switchKind(BlockState state) {
		Block b = state.getBlock();
		if (b instanceof ButtonBlock) return SwitchKind.BUTTON;
		if (b instanceof LeverBlock) return SwitchKind.LEVER;
		return null;
	}

	private static boolean isSwitchPowered(BlockState state, SwitchKind kind) {
		return kind == SwitchKind.BUTTON ? state.getValue(ButtonBlock.POWERED) : state.getValue(LeverBlock.POWERED);
	}

	private static boolean matchesApproachSide(BlockPos doorLower, BlockPos sw, BlockState swState, Dir moveDir) {
		AttachFace face = swState.getValue(FaceAttachedHorizontalDirectionalBlock.FACE);
		Dir wallFacing = toDir(swState.getValue(HorizontalDirectionalBlock.FACING));
		return DoorwayPolicy.isSwitchReachableSide(doorLower.getX(), doorLower.getZ(), sw.getX(), sw.getZ(),
			moveDir, face == AttachFace.WALL, wallFacing);
	}

	/** 26.3 {@code SignalGetter.hasNeighborSignal}：直鄰門的強弱皆可，或透過紅石導體間接鄰門。 */
	private static boolean manualSwitchPowersDoor(BlockGetter access, BlockPos sw, BlockState swState,
												  BlockPos doorLower, BlockPos doorUpper) {
		if (isSixNeighbor(sw, doorLower) || isSixNeighbor(sw, doorUpper)) return true;
		Direction outward = connectedOutward(swState);
		BlockPos support = sw.relative(outward.getOpposite());
		if (!isSixNeighbor(support, doorLower) && !isSixNeighbor(support, doorUpper)) return false;
		return access.getBlockState(support).isRedstoneConductor(access, support);
	}

	private static Direction connectedOutward(BlockState state) {
		return switch (state.getValue(FaceAttachedHorizontalDirectionalBlock.FACE)) {
			case CEILING -> Direction.DOWN;
			case FLOOR -> Direction.UP;
			case WALL -> state.getValue(HorizontalDirectionalBlock.FACING);
		};
	}

	private static boolean isSixNeighbor(BlockPos a, BlockPos b) {
		return Math.abs(a.getX() - b.getX()) + Math.abs(a.getY() - b.getY()) + Math.abs(a.getZ() - b.getZ()) == 1;
	}
}
