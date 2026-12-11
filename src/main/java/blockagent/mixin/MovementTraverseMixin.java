package blockagent.mixin;

import baritone.api.IBaritone;
import baritone.api.pathing.movement.MovementStatus;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.api.utils.VecUtils;
import baritone.api.utils.input.Input;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.movement.MovementState;
import baritone.pathing.movement.movements.MovementTraverse;
import baritone.utils.BlockStateInterface;
import blockagent.core.world.DoorwayPolicy;
import blockagent.core.world.DoorwayPolicy.Action;
import blockagent.core.world.DoorwayPolicy.Dir;
import blockagent.game.Agent;
import blockagent.game.nav.baritone.IronDoorSupport;
import blockagent.game.nav.baritone.IronDoorSupport.ManualSwitch;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

/**
 * 修正 Baritone 穿越門、鐵門與柵欄門時的開關與競態問題：
 * 1) 門口有壓力板且門尚未供電打開時，不搶先右鍵，改站上壓力板等伺服器更新；
 * 2) 站在門格內遇到門在出口側關上時，主動觸發開關或開門，不卡死在門板前；
 * 3) 附紅石開關(壓力板、按鈕、拉桿)的鐵門在尋路成本與執行移動階段都能安全通過，無開關鐵門維持不可穿過。
 */
@Mixin(value = MovementTraverse.class, remap = false)
public abstract class MovementTraverseMixin extends Movement {
	/**
	 * 紀錄當前執行緒呼叫 {@code MovementTraverse.cost} 的起點座標 {[srcX, srcY, srcZ, active]}。
	 * ThreadLocal 避免每次 A* 節點展開配置陣列，也保證與 client render thread 完全隔離(docs/DEV_RULES.md §3)。
	 */
	@Unique
	private static final ThreadLocal<int[]> blockagent$costSrc = ThreadLocal.withInitial(() -> new int[4]);
	@Unique
	private int blockagent$plateWaitTicks;
	@Unique
	private int blockagent$switchWaitTicks;

	protected MovementTraverseMixin(IBaritone baritone, BetterBlockPos src, BetterBlockPos dest, BetterBlockPos[] toBreak, BetterBlockPos toPlace) {
		super(baritone, src, dest, toBreak, toPlace);
	}

	@Inject(method = "cost", at = @At("HEAD"), remap = false)
	private static void blockagent$captureCostSrc(CalculationContext ctx, int x, int y, int z, int destX, int destZ,
												  CallbackInfoReturnable<Double> cir) {
		int[] s = blockagent$costSrc.get();
		s[0] = x;
		s[1] = y;
		s[2] = z;
		s[3] = 1;
	}

	@Redirect(
		method = "cost",
		at = @At(
			value = "INVOKE",
			target = "Lbaritone/pathing/movement/MovementHelper;getMiningDurationTicks(Lbaritone/pathing/movement/CalculationContext;IIILnet/minecraft/world/level/block/state/BlockState;Z)D"
		),
		remap = false
	)
	private static double blockagent$ironDoorTraverseCost(CalculationContext ctx, int x, int y, int z,
														  BlockState state, boolean includeFalling) {
		int[] s = blockagent$costSrc.get();
		if (s[3] != 0) {
			double doorCost = IronDoorSupport.traverseDoorMiningCost(Agent.aiInControl(), ctx.bsi, s[0], s[1], s[2], x, y, z, state);
			if (doorCost >= 0.0d) return doorCost;
		}
		return MovementHelper.getMiningDurationTicks(ctx, x, y, z, state, includeFalling);
	}

	@Inject(method = "cost", at = @At("RETURN"), remap = false)
	private static void blockagent$clearCostSrc(CalculationContext ctx, int x, int y, int z, int destX, int destZ,
												CallbackInfoReturnable<Double> cir) {
		blockagent$costSrc.get()[3] = 0;
	}

	@Inject(method = "reset", at = @At("TAIL"), remap = false)
	private void blockagent$resetPlateWait(CallbackInfo ci) {
		blockagent$plateWaitTicks = 0;
		blockagent$switchWaitTicks = 0;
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
			blockagent$switchWaitTicks = 0;
			return;
		}
		if (blockagent$switchWaitTicks > 0) blockagent$switchWaitTicks--;
		Dir moveDir = Dir.fromStep(dest.getX() - src.getX(), dest.getZ() - src.getZ());
		if (moveDir == null) return;

		// 1. 玩家在門格裡且門板卡在出口交界：先處理離開這扇門
		if (blockagent$handleDoorAt(state, src, moveDir, true)) {
			cir.setReturnValue(state);
			return;
		}
		// 2. 前方目標格是門：處理壓力板等待、手動按鈕/拉桿或手開木門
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
		blockagent$switchWaitTicks = 0;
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
		boolean canOpenByHand = door.type().canOpenByHand();
		Dir facing = IronDoorSupport.toDir(doorState.getValue(DoorBlock.FACING));
		if (facing == null) return false;
		boolean rightHinge = doorState.getValue(DoorBlock.HINGE) == DoorHingeSide.RIGHT;
		boolean open = doorState.getValue(DoorBlock.OPEN);
		boolean powered = doorState.getValue(DoorBlock.POWERED);
		boolean blocked = exiting
			? DoorwayPolicy.doorBlocksExit(facing, rightHinge, open, moveDir)
			: DoorwayPolicy.doorBlocksEntry(facing, rightHinge, open, moveDir);

		BlockPos doorLower = lower.getBlock() instanceof DoorBlock ? doorPos : upperPos.below();
		BlockPos platePos = blockagent$findPoweringPlate(doorLower, moveDir, exiting, canOpenByHand);
		ManualSwitch manualSwitch = !blocked || canOpenByHand ? null
			: IronDoorSupport.findReachableManualSwitch(ctx.world(), ctx.player(), doorLower, moveDir, exiting);
		boolean lookingAtDoor = blockagent$isLookingAt(ctx, doorPos, upperPos);
		boolean lookingAtSwitch = manualSwitch != null && blockagent$isLookingAt(ctx, manualSwitch.pos(), null);
		Action action = DoorwayPolicy.decide(blocked, canOpenByHand, open, powered, platePos != null,
			manualSwitch != null, manualSwitch != null && manualSwitch.powered(),
			lookingAtDoor, lookingAtSwitch, blockagent$plateWaitTicks, blockagent$switchWaitTicks);
		if (action == Action.PASS) return false;

		BlockPos aimPrimary = manualSwitch != null ? manualSwitch.pos() : (upper.getBlock() instanceof DoorBlock ? upperPos : doorPos);
		BlockPos aimSecondary = manualSwitch != null ? null : (aimPrimary.equals(upperPos) && lower.getBlock() instanceof DoorBlock ? doorPos : null);
		Vec3 exactAim = manualSwitch != null ? manualSwitch.hitVec() : null;
		blockagent$applyAction(state, action, moveDir, platePos, aimPrimary, aimSecondary, exactAim);
		if (action == Action.CLICK && manualSwitch != null) {
			blockagent$switchWaitTicks = DoorwayPolicy.SWITCH_CLICK_COOLDOWN_TICKS;
		}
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

		BlockPos platePos = platePowersGate ? blockagent$findPoweringPlate(gatePos, moveDir, false, true) : null;
		boolean lookingAt = blockagent$isLookingAt(ctx, gatePos, null);
		Action action = DoorwayPolicy.decide(true, true, false, gateState.getValue(FenceGateBlock.POWERED),
			platePos != null, lookingAt, blockagent$plateWaitTicks);
		if (action == Action.PASS) return false;

		blockagent$applyAction(state, action, moveDir, platePos, gatePos, null, null);
		return true;
	}

	@Unique
	private void blockagent$applyAction(MovementState state, Action action, Dir moveDir, BlockPos platePos,
										BlockPos primaryAim, BlockPos secondaryAim, Vec3 exactAim) {
		if (action == Action.WAIT_FOR_PLATE && platePos != null) {
			blockagent$plateWaitTicks++;
			boolean touching = blockagent$playerTouchesPlate(platePos);
			var pos = ctx.player().position();
			if (DoorwayPolicy.shouldStepOntoPlate(touching, pos.x, pos.z, platePos.getX(), platePos.getZ(), moveDir)) {
				MovementHelper.moveTowards(ctx, state, platePos);
			} else {
				state.setTarget(new MovementState.MovementTarget(blockagent$aimRotation(primaryAim, secondaryAim, exactAim), true));
			}
			return;
		}
		state.setTarget(new MovementState.MovementTarget(blockagent$aimRotation(primaryAim, secondaryAim, exactAim), true));
		if (action == Action.CLICK) {
			state.setInput(Input.CLICK_RIGHT, true);
		}
	}

	@Unique
	private Rotation blockagent$aimRotation(BlockPos primary, BlockPos secondary, Vec3 exactAim) {
		if (exactAim != null) {
			return RotationUtils.calcRotationFromVec3d(ctx.playerHead(), exactAim, ctx.playerRotations());
		}
		Optional<Rotation> reach = RotationUtils.reachable(ctx, primary);
		if (reach.isPresent()) return reach.get();
		if (secondary != null) {
			reach = RotationUtils.reachable(ctx, secondary);
			if (reach.isPresent()) return reach.get();
		}
		return RotationUtils.calcRotationFromVec3d(ctx.playerHead(),
			VecUtils.calculateBlockCenter(ctx.world(), primary), ctx.playerRotations());
	}

	/** 找與這扇門水平相鄰、且會由玩家觸發供電的壓力板。 */
	@Unique
	private BlockPos blockagent$findPoweringPlate(BlockPos doorPos, Dir moveDir, boolean exiting, boolean canOpenByHand) {
		Level world = ctx.world();
		if (!exiting && IronDoorSupport.platePowersDoor(world, src, doorPos)) {
			return src;
		}
		for (Direction d : Direction.Plane.HORIZONTAL) {
			BlockPos adj = doorPos.relative(d);
			if (IronDoorSupport.platePowersDoor(world, adj, doorPos) && blockagent$playerTouchesPlate(adj)) {
				return adj;
			}
		}
		// 站在鐵門內要離開時若板子在身後剛好沒踩著，退回門後那格壓力板重踩就能重新開門
		if (exiting && !canOpenByHand) {
			BlockPos backPlate = doorPos.relative(IronDoorSupport.toDirection(moveDir.opposite()));
			if (IronDoorSupport.platePowersDoor(world, backPlate, doorPos)) {
				return backPlate;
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
}
