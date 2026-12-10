package blockagent.game.tasks.gather;


import blockagent.game.tasks.Moves;
import blockagent.game.tasks.Task;
import blockagent.game.tasks.build.BreakTask;
import baritone.api.pathing.goals.GoalBlock;
import blockagent.core.items.ItemMatcher;
import blockagent.core.world.TunnelPlanner;
import blockagent.core.world.TunnelPlanner.Dir;
import blockagent.core.world.TunnelPlanner.Mode;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.world.Creative;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.world.RuleGuard;
import blockagent.game.scan.TaggedBlocks;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * 系統性地下挖礦任務(docs/SPEC.md S4.2j)：
 * 以逐格步進方式開 {@code stairs_down}(1×3 階梯下挖)、{@code stairs_up}(1×3 階梯上挖)或 {@code flat}(1×2 水平礦道)，
 * 每步動鎬前檢查岩漿、水流、深坑、受保護方塊與 {@code stop_on} 礦脈，依 {@code torch_every} 自動插火把，
 * 並一律記錄沿途露出的礦脈清單。
 */
public final class DigTunnelTask extends Task {
	private enum Phase {RETURN_ANCHOR, PLAN_STEP, DIG_CELL, MOVE_NEXT, PLACE_TORCH}

	private final Mode mode;
	private final Dir dir;
	private final int targetSteps;
	private final int torchEvery;
	private final Set<Block> stopOnBlocks;
	private final ItemMatcher toolMatcher;

	private Phase phase = Phase.PLAN_STEP;
	private Phase afterReturn = Phase.PLAN_STEP;
	private BlockPos startPos;
	private BlockPos anchor;
	private BlockPos nextStand;
	private List<BlockPos> sliceCells = List.of();
	private int sliceIndex;
	private Block breakingOriginal;
	private Direction breakingFace;
	private boolean breakingStarted;
	private int breakTicks;
	private int moveTicks;
	private int bariTicks;
	private int bariPostTicks;
	private int fallWaitTicks;
	private int sliceRefills;
	private boolean moveFallbackBari;
	private int dugSteps;
	private int stepsSinceTorch;
	private int torchesPlaced;
	private CompletableFuture<OwnershipTracker.Confirmation> torchConfirmation;
	private final Set<BlockPos> missedTorches = new LinkedHashSet<>();

	/** 沿途露出礦脈紀錄：key=礦種短名，value=已記錄的礦脈座標集合(去重並保留順序)。 */
	private final Map<String, Set<BlockPos>> seenOres = new LinkedHashMap<>();

	public DigTunnelTask(Agent agent, Mode mode, Dir dir, int targetSteps, int torchEvery,
						 Set<Block> stopOnBlocks, ItemMatcher toolMatcher) {
		super(agent, "dig_tunnel");
		this.mode = mode;
		this.dir = dir;
		this.targetSteps = targetSteps;
		this.torchEvery = torchEvery;
		this.stopOnBlocks = stopOnBlocks == null ? Set.of() : Set.copyOf(stopOnBlocks);
		this.toolMatcher = toolMatcher == null ? ItemMatcher.ANY : toolMatcher;
		this.timeoutTicks = Math.max(20 * 120L, targetSteps * 20L * 15L);
	}

	@Override
	public boolean expectsBlockBreak(BlockState before) {
		return true;
	}

	@Override
	public String describe() {
		return switch (mode) {
			case STAIRS_DOWN -> "階梯下挖";
			case STAIRS_UP -> "階梯上挖";
			case FLAT -> "水平挖礦道";
		};
	}

	@Override
	public Progress hudProgress() {
		return new Progress(dugSteps, targetSteps);
	}

	@Override
	public String progress() {
		Kv kv = Kv.of()
			.put("mode", mode.wireName())
			.put("dug", dugSteps + "/" + targetSteps)
			.put("torches_placed", torchesPlaced);
		if (anchor != null) kv.put("pos", Fmt.pos(anchor));
		if (!missedTorches.isEmpty()) kv.put("torch_missing", missedTorches.stream().map(Fmt::pos).collect(Collectors.joining(";")));
		if (torchConfirmation != null) kv.put("torch_unconfirmed", Fmt.pos(anchor));
		String ores = formatSeenOres();
		if (!ores.isEmpty()) kv.put("ores", ores);
		return kv.toString();
	}

	@Override
	public boolean moves() {
		return phase == Phase.MOVE_NEXT || phase == Phase.RETURN_ANCHOR;
	}

	@Override
	public blockagent.core.StuckPolicy.Category stuckCategory() {
		return blockagent.core.StuckPolicy.Category.WORK;
	}

	private static BlockPos standPos(net.minecraft.world.entity.player.Player p) {
		return new BlockPos(p.getBlockX(), TunnelPlanner.standY(p.getY()), p.getBlockZ());
	}

	@Override
	protected void start(Minecraft mc) {
		startPos = standPos(mc.player);
		anchor = startPos;
		stepsSinceTorch = 0;
		phase = Phase.PLAN_STEP;
	}

	@Override
	protected void tick(Minecraft mc) {
		switch (phase) {
			case RETURN_ANCHOR -> tickReturnAnchor(mc);
			case PLAN_STEP -> tickPlanStep(mc);
			case DIG_CELL -> tickDigCell(mc);
			case MOVE_NEXT -> tickMoveNext(mc);
			case PLACE_TORCH -> tickPlaceTorch(mc);
		}
	}

	private void tickReturnAnchor(Minecraft mc) {
		BlockPos cur = standPos(mc.player);
		if (cur.distManhattan(anchor) <= 1 && !Bari.busy()) {
			anchor = cur;
			phase = afterReturn;
			afterReturn = Phase.PLAN_STEP;
			return;
		}
		if (cur.equals(anchor)) {
			Bari.stopAll();
			phase = afterReturn;
			afterReturn = Phase.PLAN_STEP;
			return;
		}
		if (!Bari.busy() && ++moveTicks > 40) {
			fail(ErrorCode.PATH_BLOCKED, "could not return to tunnel position " + Fmt.pos(anchor) + "; " + progress());
		}
	}

	private void tickPlanStep(Minecraft mc) {
		if (dugSteps >= targetSteps) {
			done(finishNote("completed", null));
			return;
		}
		if (!Creative.isCreative(mc) && Inv.freeSlots(mc.player) == 0) {
			fail(ErrorCode.MISSING_MATERIALS, "inventory is full at " + Fmt.pos(anchor),
				"store items with deposit (sorts them into your chests), or drop junk");
			return;
		}
		TunnelPlanner.Pos curP = new TunnelPlanner.Pos(anchor.getX(), anchor.getY(), anchor.getZ());
		TunnelPlanner.Pos nextP = TunnelPlanner.nextStand(curP, mode, dir);
		nextStand = toBlockPos(nextP);
		List<TunnelPlanner.Pos> slice = TunnelPlanner.mineSlice(curP, nextP, mode);
		List<TunnelPlanner.Pos> adj = TunnelPlanner.adjacentCells(slice, curP);
		List<TunnelPlanner.Pos> waterCells = TunnelPlanner.waterWatchCells(slice, curP);

		// 1. 檢查待挖格本身：世界邊界、基岩/不可破壞、守門員保護、岩漿/水、stop_on 礦、工具
		List<BlockPos> toDig = new ArrayList<>(slice.size());
		for (TunnelPlanner.Pos p : slice) {
			BlockPos bp = toBlockPos(p);
			if (!mc.level.isLoaded(bp) || bp.getY() < mc.level.getMinY() || bp.getY() >= mc.level.getMaxY()) {
				fail(ErrorCode.PATH_BLOCKED, "reached world limit or unloaded chunk at " + Fmt.pos(bp));
				return;
			}
			BlockState st = mc.level.getBlockState(bp);
			if (isLava(st)) {
				done(finishNote("hazard", "hazard=lava at=" + Fmt.pos(bp)));
				return;
			}
			if (isWater(st)) {
				done(finishNote("hazard", "hazard=water at=" + Fmt.pos(bp)));
				return;
			}
			recordIfOre(bp, st);
			if (!stopOnBlocks.isEmpty() && stopOnBlocks.contains(st.getBlock())) {
				done(finishNote("ore", "ore=" + RuleGuard.shortId(st) + " at=" + Fmt.pos(bp)));
				return;
			}
			if (st.isAir() || st.canBeReplaced()) continue;
			if (st.getDestroySpeed(mc.level, bp) < 0) {
				fail(ErrorCode.PATH_BLOCKED, "hit unbreakable block " + RuleGuard.shortId(st) + " at " + Fmt.pos(bp));
				return;
			}
			RuleGuard.Verdict v = agent.guard.canBreak(mc.level, bp);
			if (!v.allowed()) {
				fail(v.code(), v.reason(), v.hint());
				return;
			}
			if (!Creative.isCreative(mc) && !hasMiningTool(mc, st)) {
				String matchMsg = toolMatcher.isAny() ? "" : " matching " + toolMatcher.raw();
				fail(ErrorCode.MISSING_TOOL, "no suitable tool" + matchMsg + " for " + RuleGuard.shortId(st) + " at " + Fmt.pos(bp),
					"craft or equip a suitable pickaxe");
				return;
			}
			toDig.add(bp);
		}

		// 2. 掃描相鄰格：岩漿、水流、沿途礦脈、stop_on 礦
		for (TunnelPlanner.Pos p : adj) {
			BlockPos bp = toBlockPos(p);
			if (!mc.level.isLoaded(bp)) continue;
			BlockState st = mc.level.getBlockState(bp);
			if (isLava(st)) {
				done(finishNote("hazard", "hazard=lava at=" + Fmt.pos(bp)));
				return;
			}
			recordIfOre(bp, st);
			if (!stopOnBlocks.isEmpty() && stopOnBlocks.contains(st.getBlock())) {
				done(finishNote("ore", "ore=" + RuleGuard.shortId(st) + " at=" + Fmt.pos(bp)));
				return;
			}
		}
		for (TunnelPlanner.Pos p : waterCells) {
			BlockPos bp = toBlockPos(p);
			if (!mc.level.isLoaded(bp)) continue;
			if (isWater(mc.level.getBlockState(bp))) {
				done(finishNote("hazard", "hazard=water at=" + Fmt.pos(bp)));
				return;
			}
		}

		// 3. 檢查目標落腳處下方是否為空洞/深坑(落差 > 2 格或正下方為岩漿)
		boolean[] solidBelow = new boolean[TunnelPlanner.MAX_SAFE_DROP + 1];
		for (int d = 0; d < solidBelow.length; d++) {
			BlockPos under = nextStand.below(d + 1);
			BlockState ust = mc.level.getBlockState(under);
			if (isLava(ust)) {
				done(finishNote("hazard", "hazard=lava at=" + Fmt.pos(under)));
				return;
			}
			solidBelow[d] = !ust.getCollisionShape(mc.level, under).isEmpty();
		}
		if (TunnelPlanner.isUnsafeDrop(TunnelPlanner.dropDepth(solidBelow))) {
			done(finishNote("drop", "drop_at=" + Fmt.pos(nextStand.below())));
			return;
		}
		// 若落腳處正下方 1 格為空(落差 1–2 格)，先不盲目踩空導致偏離隧道高度，停下交由 AI 補地或改向
		if (!solidBelow[0]) {
			done(finishNote("drop", "gap_at=" + Fmt.pos(nextStand.below())));
			return;
		}

		sliceCells = toDig;
		sliceIndex = 0;
		sliceRefills = 0;
		fallWaitTicks = 0;
		breakingStarted = false;
		if (sliceCells.isEmpty()) {
			beginMoveNext();
		} else {
			phase = Phase.DIG_CELL;
		}
	}

	/** 檢查本步切片是否被落沙/礫石回填或湧入流體：回傳回填索引，-1 表示暢通，-2 表示已觸發停下或失敗。 */
	private int checkSliceRefill(Minecraft mc) {
		for (int i = 0; i < sliceCells.size(); i++) {
			BlockPos bp = sliceCells.get(i);
			BlockState st = mc.level.getBlockState(bp);
			if (isLava(st)) {
				done(finishNote("hazard", "hazard=lava at=" + Fmt.pos(bp)));
				return -2;
			}
			if (isWater(st)) {
				done(finishNote("hazard", "hazard=water at=" + Fmt.pos(bp)));
				return -2;
			}
			if (st.isAir() || st.canBeReplaced()) continue;
			if (st.getDestroySpeed(mc.level, bp) < 0) {
				fail(ErrorCode.PATH_BLOCKED, "hit unbreakable block " + RuleGuard.shortId(st) + " at " + Fmt.pos(bp));
				return -2;
			}
			RuleGuard.Verdict v = agent.guard.canBreak(mc.level, bp);
			if (!v.allowed()) {
				fail(v.code(), v.reason(), v.hint());
				return -2;
			}
			return i;
		}
		return -1;
	}

	private boolean hasFallingInSlice(Minecraft mc) {
		if (nextStand == null) return false;
		AABB box = new AABB(nextStand.getX(), nextStand.getY(), nextStand.getZ(),
			nextStand.getX() + 1.0, nextStand.getY() + 4.0, nextStand.getZ() + 1.0);
		return !Sense.now(mc).in(FallingBlockEntity.class, box, _ -> true).isEmpty();
	}

	private void tickDigCell(Minecraft mc) {
		if (sliceIndex >= sliceCells.size()) {
			int refilled = checkSliceRefill(mc);
			if (refilled == -2) return;
			if (refilled >= 0) {
				if (++sliceRefills > 32) {
					fail(ErrorCode.PATH_BLOCKED, "falling blocks keep refilling " + Fmt.pos(sliceCells.get(refilled)));
					return;
				}
				sliceIndex = refilled;
				breakingStarted = false;
				return;
			}
			if (hasFallingInSlice(mc) && ++fallWaitTicks <= 20) return;
			beginMoveNext();
			return;
		}
		BlockPos bp = sliceCells.get(sliceIndex);
		BlockState st = mc.level.getBlockState(bp);
		if (st.isAir() || st.canBeReplaced()) {
			mc.gameMode.stopDestroyBlock();
			breakingStarted = false;
			sliceIndex++;
			markProgress();
			return;
		}
		if (!Moves.canReach(mc.player, bp)) {
			fail(ErrorCode.PATH_BLOCKED, "block " + Fmt.pos(bp) + " out of reach from " + Fmt.pos(mc.player.blockPosition()));
			return;
		}
		if (!breakingStarted || st.getBlock() != breakingOriginal) {
			if (!Creative.isCreative(mc) && !equipToolFor(mc, st)) {
				fail(ErrorCode.MISSING_TOOL, "no suitable tool left for " + RuleGuard.shortId(st), "craft or equip a pickaxe");
				return;
			}
			breakingOriginal = st.getBlock();
			breakingFace = Moves.faceToward(mc.player, bp);
			Moves.lookAt(mc.player, Moves.hit(bp, breakingFace).getLocation());
			if (!mc.gameMode.startDestroyBlock(bp, breakingFace)) {
				fail(ErrorCode.RULE_PROTECTED_BLOCK, "could not break " + Fmt.pos(bp) + " (protected or blocked)");
				return;
			}
			breakingStarted = true;
			breakTicks = 0;
			BlockState after = mc.level.getBlockState(bp);
			if (after.isAir() || after.canBeReplaced()) {
				breakingStarted = false;
				sliceIndex++;
				markProgress();
			}
			return;
		}
		if (++breakTicks > 20 * 25) {
			fail(ErrorCode.TIMEOUT, "timed out breaking " + RuleGuard.shortId(st) + " at " + Fmt.pos(bp));
			return;
		}
		Moves.lookAt(mc.player, Moves.hit(bp, breakingFace).getLocation());
		if (!mc.gameMode.continueDestroyBlock(bp, breakingFace)) {
			fail(ErrorCode.RULE_PROTECTED_BLOCK, "breaking aborted at " + Fmt.pos(bp));
			return;
		}
		mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
	}

	private void beginMoveNext() {
		moveTicks = 0;
		bariTicks = 0;
		bariPostTicks = 0;
		moveFallbackBari = false;
		phase = Phase.MOVE_NEXT;
	}

	private void tickMoveNext(Minecraft mc) {
		Vec3 center = Vec3.atBottomCenterOf(nextStand);
		if (TunnelPlanner.arrivedAtStep(mc.player.getX(), mc.player.getY(), mc.player.getZ(),
			nextStand.getX(), nextStand.getY(), nextStand.getZ())) {
			mc.options.keyUp.setDown(false);
			mc.options.keyJump.setDown(false);
			if (moveFallbackBari) Bari.stopAll();
			anchor = nextStand;
			dugSteps++;
			stepsSinceTorch++;
			markProgress();
			int light = mc.level.getBrightness(LightLayer.BLOCK, anchor);
			if (TunnelPlanner.shouldPlaceTorch(torchEvery, stepsSinceTorch, light)) {
				phase = Phase.PLACE_TORCH;
			} else {
				phase = Phase.PLAN_STEP;
			}
			return;
		}
		if (!moveFallbackBari) {
			int refilled = checkSliceRefill(mc);
			if (refilled == -2) {
				mc.options.keyUp.setDown(false);
				mc.options.keyJump.setDown(false);
				return;
			}
			if (refilled >= 0 && ++sliceRefills <= 32) {
				mc.options.keyUp.setDown(false);
				mc.options.keyJump.setDown(false);
				sliceIndex = refilled;
				breakingStarted = false;
				phase = Phase.DIG_CELL;
				return;
			}
			moveTicks++;
			Moves.lookAt(mc.player, new Vec3(center.x, mc.player.getEyeY(), center.z));
			mc.options.keySprint.setDown(false);
			mc.options.keyUp.setDown(true);
			boolean needJump = mode == Mode.STAIRS_UP && nextStand.getY() > TunnelPlanner.standY(mc.player.getY());
			mc.options.keyJump.setDown(needJump && mc.player.onGround());
			if (moveTicks > 40) {
				mc.options.keyUp.setDown(false);
				mc.options.keyJump.setDown(false);
				moveFallbackBari = true;
				bariTicks = 0;
				bariPostTicks = 0;
				path(new GoalBlock(nextStand));
			}
		} else if (Bari.busy()) {
			if (++bariTicks > 120) Bari.stopAll();
		} else {
			bariPostTicks++;
			if (bariPostTicks <= 40 || (!mc.player.onGround() && bariPostTicks <= 60)) {
				Moves.lookAt(mc.player, new Vec3(center.x, mc.player.getEyeY(), center.z));
				mc.options.keySprint.setDown(false);
				mc.options.keyUp.setDown(true);
			} else {
				mc.options.keyUp.setDown(false);
				mc.options.keyJump.setDown(false);
				fail(ErrorCode.PATH_BLOCKED, "could not step into " + Fmt.pos(nextStand));
			}
		}
	}

	private void tickPlaceTorch(Minecraft mc) {
		if (torchConfirmation != null) {
			if (!torchConfirmation.isDone()) return;
			BlockState state = torchConfirmation.join().state();
			torchConfirmation = null;
			if (state != null && state.is(Blocks.TORCH)) {
				torchesPlaced++;
				stepsSinceTorch = 0;
				phase = Phase.PLAN_STEP;
			} else {
				missTorch();
			}
			if (anchor != null && standPos(mc.player).distManhattan(anchor) > 1) {
				afterReturn = Phase.PLAN_STEP;
				moveTicks = 0;
				phase = Phase.RETURN_ANCHOR;
				path(new GoalBlock(anchor));
			}
			return;
		}

		BlockState cur = mc.level.getBlockState(anchor);
		if (cur.is(Blocks.TORCH) || cur.is(Blocks.WALL_TORCH)) {
			stepsSinceTorch = 0;
			phase = Phase.PLAN_STEP;
			return;
		}
		BlockPos floor = anchor.below();
		if ((!cur.isAir() && !cur.canBeReplaced()) || !mc.level.getBlockState(floor).isFaceSturdy(mc.level, floor, Direction.UP)
			|| !agent.guard.canPlaceInto(mc.level, anchor).allowed()) {
			missTorch();
			return;
		}
		if (!Inv.selectInHandWithOffhand(mc, s -> s.is(Items.TORCH))) {
			missTorch();
			fail(ErrorCode.MISSING_MATERIALS,
				"out of torches after " + dugSteps + "/" + targetSteps + " steps at " + Fmt.pos(anchor),
				"craft torches (coal or charcoal from smelting logs), or pass torch_every=0 for a short tunnel (max 12)");
			return;
		}
		if (Moves.useOn(mc, floor, Direction.UP).consumesAction()) {
			torchConfirmation = agent.tracker.confirmPlacement(mc.level, anchor, Blocks.TORCH);
		} else {
			missTorch();
		}
	}

	private void missTorch() {
		missedTorches.add(anchor);
		phase = Phase.PLAN_STEP;
	}

	private boolean hasMiningTool(Minecraft mc, BlockState st) {
		if (!toolMatcher.isAny()) return Inv.findBestMiningTool(mc.player, st, toolMatcher, true) >= 0;
		if (!st.requiresCorrectToolForDrops()) return true;
		return Inv.findBestMiningTool(mc.player, st, ItemMatcher.ANY, true) >= 0;
	}

	private boolean equipToolFor(Minecraft mc, BlockState st) {
		if (!toolMatcher.isAny()) {
			int idx = Inv.findBestMiningTool(mc.player, st, toolMatcher, true);
			if (idx < 0) return false;
			if (idx == Inv.OFFHAND_SLOT) {
				if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
				Inv.swapToOffhand(mc, mc.player.getInventory().getSelectedSlot());
				return Inv.canMineWithTool(mc.player.getMainHandItem(), st, toolMatcher);
			}
			return Inv.selectSlotInHand(mc, idx);
		}
		BreakTask.equipBestTool(mc, st);
		return !st.requiresCorrectToolForDrops() || mc.player.getMainHandItem().isCorrectToolForDrops(st);
	}

	private void recordIfOre(BlockPos pos, BlockState st) {
		if (!TaggedBlocks.isOre(st)) return;
		seenOres.computeIfAbsent(RuleGuard.shortId(st), _ -> new LinkedHashSet<>()).add(pos.immutable());
	}

	private String formatSeenOres() {
		if (seenOres.isEmpty()) return "";
		List<String> parts = new ArrayList<>();
		for (var e : seenOres.entrySet()) {
			BlockPos nearest = null;
			double best = Double.MAX_VALUE;
			for (BlockPos p : e.getValue()) {
				double d = anchor == null ? 0 : p.distSqr(anchor);
				if (d < best) {
					best = d;
					nearest = p;
				}
			}
			parts.add(e.getKey() + ":" + e.getValue().size() + (nearest == null ? "" : "@" + Fmt.pos(nearest)));
		}
		return String.join(";", parts);
	}

	private String finishNote(String stopped, String extraRaw) {
		Kv kv = Kv.of().put("stopped", stopped);
		if (extraRaw != null && !extraRaw.isEmpty()) kv.raw(extraRaw);
		if (torchEvery == 0 && dugSteps > 0 && startPos != null && anchor != null) {
			kv.put("unlit", Fmt.pos(startPos) + ".." + Fmt.pos(anchor));
		}
		return kv.toString();
	}

	private static BlockPos toBlockPos(TunnelPlanner.Pos p) {
		return new BlockPos(p.x(), p.y(), p.z());
	}

	private static boolean isLava(BlockState st) {
		return st.getFluidState().is(Fluids.LAVA) || st.getFluidState().is(Fluids.FLOWING_LAVA);
	}

	private static boolean isWater(BlockState st) {
		return st.getFluidState().is(Fluids.WATER) || st.getFluidState().is(Fluids.FLOWING_WATER);
	}

	@Override
	protected void onStop(Minecraft mc) {
		if (mc.options != null) {
			mc.options.keyUp.setDown(false);
			mc.options.keyJump.setDown(false);
		}
		if (mc.gameMode != null) mc.gameMode.stopDestroyBlock();
		Bari.stopAll();
	}

	@Override
	protected void onResume(Minecraft mc) {
		breakingStarted = false;
		if (phase == Phase.PLACE_TORCH && torchConfirmation != null) return;
		Phase next = phase == Phase.PLACE_TORCH ? Phase.PLACE_TORCH : Phase.PLAN_STEP;
		if (anchor != null && standPos(mc.player).distManhattan(anchor) > 1) {
			afterReturn = next;
			moveTicks = 0;
			phase = Phase.RETURN_ANCHOR;
			path(new GoalBlock(anchor));
		} else {
			phase = next;
		}
	}
}
