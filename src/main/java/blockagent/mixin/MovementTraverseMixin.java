package blockagent.mixin;

import baritone.api.IBaritone;
import baritone.api.pathing.movement.MovementStatus;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.api.utils.VecUtils;
import baritone.api.utils.input.Input;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.movement.MovementState;
import baritone.pathing.movement.movements.MovementTraverse;
import baritone.utils.BlockStateInterface;
import blockagent.core.DoorwayPolicy;
import blockagent.core.DoorwayPolicy.Action;
import blockagent.core.DoorwayPolicy.Dir;
import blockagent.game.Agent;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

/**
 * 修正 Baritone 穿越木門與柵欄門時的壓力板競態與卡門問題：
 * 1) 門口有壓力板且門尚未供電打開時，不搶先右鍵(否則和伺服器壓力板開門疊加會反而關上)，改站上壓力板等伺服器更新；
 * 2) 站在門格內遇到門在出口側關上時，主動對準並開門，不卡死在門板前；
 * 3) 需要手動右鍵開門時先確認準星已對準門體，避免轉彎過程誤點牆面或壓力板。
 */
@Mixin(value = MovementTraverse.class, remap = false)
public abstract class MovementTraverseMixin extends Movement {
	@Unique
	private int blockagent$plateWaitTicks;

	protected MovementTraverseMixin(IBaritone baritone, BetterBlockPos src, BetterBlockPos dest, BetterBlockPos[] toBreak, BetterBlockPos toPlace) {
		super(baritone, src, dest, toBreak, toPlace);
	}

	@Inject(method = "reset", at = @At("TAIL"), remap = false)
	private void blockagent$resetPlateWait(CallbackInfo ci) {
		blockagent$plateWaitTicks = 0;
	}

	@Inject(
		method = "updateState",
		at = @At(
			value = "INVOKE",
			target = "Lbaritone/pathing/movement/Movement;updateState(Lbaritone/pathing/movement/MovementState;)Lbaritone/pathing/movement/MovementState;",
			shift = At.Shift.AFTER
		),
		cancellable = true,
		remap = false
	)
	private void blockagent$handleDoorway(MovementState state, CallbackInfoReturnable<MovementState> cir) {
		Agent agent = Agent.get();
		if (agent == null || !agent.session.isRunning() || state.getStatus() != MovementStatus.RUNNING) return;
		if (ctx.playerFeet().equals(dest)) {
			blockagent$plateWaitTicks = 0;
			return;
		}
		Dir moveDir = Dir.fromStep(dest.getX() - src.getX(), dest.getZ() - src.getZ());
		if (moveDir == null) return;

		// 1. 玩家在門格裡且門板卡在出口交界：先處理離開這扇門
		if (blockagent$handleDoorAt(state, src, moveDir, true)) {
			cir.setReturnValue(state);
			return;
		}
		// 2. 前方目標格是門：處理壓力板等待或手動對準開門
		if (blockagent$handleDoorAt(state, dest, moveDir, false)) {
			cir.setReturnValue(state);
			return;
		}
		// 3. 前方目標格是柵欄門：同樣避免和門口壓力板搶右鍵
		if (blockagent$handleGateAtDest(state, moveDir)) {
			cir.setReturnValue(state);
			return;
		}
		blockagent$plateWaitTicks = 0;
	}

	@Unique
	private boolean blockagent$handleDoorAt(MovementState state, BetterBlockPos doorPos, Dir moveDir, boolean exiting) {
		BlockPos upperPos = doorPos.above();
		BlockState lower = BlockStateInterface.get(ctx, doorPos);
		BlockState upper = BlockStateInterface.get(ctx, upperPos);
		BlockState doorState = lower.getBlock() instanceof DoorBlock ? lower
			: upper.getBlock() instanceof DoorBlock ? upper : null;
		if (doorState == null) return false;

		DoorBlock door = (DoorBlock) doorState.getBlock();
		Dir facing = blockagent$toDir(doorState.getValue(DoorBlock.FACING));
		if (facing == null) return false;
		boolean rightHinge = doorState.getValue(DoorBlock.HINGE) == DoorHingeSide.RIGHT;
		boolean open = doorState.getValue(DoorBlock.OPEN);
		boolean powered = doorState.getValue(DoorBlock.POWERED);
		boolean blocked = exiting
			? DoorwayPolicy.doorBlocksExit(facing, rightHinge, open, moveDir)
			: DoorwayPolicy.doorBlocksEntry(facing, rightHinge, open, moveDir);

		BlockPos platePos = blockagent$findPoweringPlate(doorPos, exiting);
		boolean lookingAt = blockagent$isLookingAt(ctx, doorPos, upperPos);
		Action action = DoorwayPolicy.decide(blocked, door.type().canOpenByHand(), open, powered,
			platePos != null, lookingAt, blockagent$plateWaitTicks);
		if (action == Action.PASS) return false;

		BlockPos aimPos = upper.getBlock() instanceof DoorBlock ? upperPos : doorPos;
		BlockPos fallbackPos = aimPos.equals(upperPos) && lower.getBlock() instanceof DoorBlock ? doorPos : null;
		blockagent$applyAction(state, action, moveDir, platePos, aimPos, fallbackPos);
		return true;
	}

	@Unique
	private boolean blockagent$handleGateAtDest(MovementState state, Dir moveDir) {
		BlockPos upperPos = positionsToBreak[0];
		BlockPos lowerPos = positionsToBreak[1];
		BlockState upper = BlockStateInterface.get(ctx, upperPos);
		BlockState lower = BlockStateInterface.get(ctx, lowerPos);
		BlockPos gatePos;
		BlockState gateState;
		boolean platePowersGate;
		if (upper.getBlock() instanceof FenceGateBlock && !upper.getValue(FenceGateBlock.OPEN)) {
			gatePos = upperPos;
			gateState = upper;
			platePowersGate = false;
		} else if (lower.getBlock() instanceof FenceGateBlock && !lower.getValue(FenceGateBlock.OPEN)) {
			gatePos = lowerPos;
			gateState = lower;
			platePowersGate = true;
		} else {
			return false;
		}

		BlockPos platePos = platePowersGate ? blockagent$findPoweringPlate(gatePos, false) : null;
		boolean lookingAt = blockagent$isLookingAt(ctx, gatePos, null);
		Action action = DoorwayPolicy.decide(true, true, false, gateState.getValue(FenceGateBlock.POWERED),
			platePos != null, lookingAt, blockagent$plateWaitTicks);
		if (action == Action.PASS) return false;

		blockagent$applyAction(state, action, moveDir, platePos, gatePos, null);
		return true;
	}

	@Unique
	private void blockagent$applyAction(MovementState state, Action action, Dir moveDir,
										BlockPos platePos, BlockPos primaryAim, BlockPos secondaryAim) {
		if (action == Action.WAIT_FOR_PLATE && platePos != null) {
			blockagent$plateWaitTicks++;
			boolean touching = blockagent$playerTouchesPlate(platePos);
			var pos = ctx.player().position();
			if (DoorwayPolicy.shouldStepOntoPlate(touching, pos.x, pos.z, platePos.getX(), platePos.getZ(), moveDir)) {
				MovementHelper.moveTowards(ctx, state, platePos);
			} else {
				state.setTarget(new MovementState.MovementTarget(blockagent$aimRotation(primaryAim, secondaryAim), true));
			}
			return;
		}
		state.setTarget(new MovementState.MovementTarget(blockagent$aimRotation(primaryAim, secondaryAim), true));
		if (action == Action.CLICK) {
			state.setInput(Input.CLICK_RIGHT, true);
		}
	}

	@Unique
	private Rotation blockagent$aimRotation(BlockPos primary, BlockPos secondary) {
		Optional<Rotation> reach = RotationUtils.reachable(ctx, primary);
		if (reach.isPresent()) return reach.get();
		if (secondary != null) {
			reach = RotationUtils.reachable(ctx, secondary);
			if (reach.isPresent()) return reach.get();
		}
		return RotationUtils.calcRotationFromVec3d(ctx.playerHead(),
			VecUtils.calculateBlockCenter(ctx.world(), primary), ctx.playerRotations());
	}

	/** 找與這扇門水平相鄰、且會由玩家觸發供電的壓力板。進門時 src 本身的壓力板必會踩到；出門時只算玩家當下仍踩著的壓力板。 */
	@Unique
	private BlockPos blockagent$findPoweringPlate(BlockPos doorPos, boolean exiting) {
		if (!exiting && BlockStateInterface.get(ctx, src).getBlock() instanceof BasePressurePlateBlock) {
			return src;
		}
		Level world = ctx.world();
		for (Direction d : Direction.Plane.HORIZONTAL) {
			BlockPos adj = doorPos.relative(d);
			if (world.getBlockState(adj).getBlock() instanceof BasePressurePlateBlock && blockagent$playerTouchesPlate(adj)) {
				return adj;
			}
		}
		return null;
	}

	@Unique
	private boolean blockagent$playerTouchesPlate(BlockPos platePos) {
		double inset = DoorwayPolicy.PLATE_INSET;
		AABB touch = new AABB(
			platePos.getX() + inset, platePos.getY(), platePos.getZ() + inset,
			platePos.getX() + 1.0 - inset, platePos.getY() + DoorwayPolicy.PLATE_HEIGHT, platePos.getZ() + 1.0 - inset
		);
		return ctx.player().getBoundingBox().intersects(touch);
	}

	@Unique
	private static boolean blockagent$isLookingAt(IPlayerContext ctx, BlockPos a, BlockPos b) {
		HitResult hit = ctx.objectMouseOver();
		if (!(hit instanceof BlockHitResult bhr) || bhr.getType() != HitResult.Type.BLOCK) return false;
		BlockPos pos = bhr.getBlockPos();
		return pos.equals(a) || (b != null && pos.equals(b));
	}

	@Unique
	private static Dir blockagent$toDir(Direction d) {
		return switch (d) {
			case NORTH -> Dir.NORTH;
			case EAST -> Dir.EAST;
			case SOUTH -> Dir.SOUTH;
			case WEST -> Dir.WEST;
			default -> null;
		};
	}
}
