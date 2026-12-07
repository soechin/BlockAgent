package blockagent.game.tasks;

import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalNear;
import blockagent.core.BlueprintPlanner;
import blockagent.core.BlueprintPlanner.Coord;
import blockagent.core.BlueprintPlanner.PillarWorld;
import blockagent.core.BlueprintPlanner.ScaffoldGoal;
import blockagent.core.BlueprintPlanner.TargetCandidate;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.BuildTarget;
import blockagent.game.Creative;
import blockagent.game.Facing;
import blockagent.game.Fmt;
import blockagent.game.HazardScan;
import blockagent.game.Inv;
import blockagent.game.OwnershipTracker;
import blockagent.game.RuleGuard;
import blockagent.game.Tools;
import blockagent.mcp.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 精準藍圖施工器(R87、R88)：處理帶有方向/半磚/軸向等精準屬性的方塊，以及 Baritone 卡住的高處屋簷與邊角。
 * <p>
 * 透過 {@link Facing#solveCandidates} 與站位鎖定視角/潛行 3 tick 後右鍵放置並等伺服器確認；
 * 若地面與屋頂都搆不到，尋找合法不擋設計的鷹架柱搭上再放；全部剩餘格子都受阻時立即彙整原因收尾。
 */
final class BlueprintPlacer {
	private enum Phase {
		IDLE,
		BREAK_MISPLACED,
		PATH_STAND,
		PATH_PILLAR,
		TURN,
		CONFIRM
	}

	private record PlanChoice(Facing.Plan plan, boolean sneak) {
	}

	private static final int MAX_GOAL_CANDIDATES = 16;

	private final Agent agent;
	private final Map<BlockPos, BuildTarget> targets;
	private final Set<BlockPos> forbiddenScaffolds;
	private final Set<BlockPos> reserved;
	private final DoorPlacer doors;

	private final Set<BlockPos> selfPlacedTargets = new HashSet<>();
	private final Map<BlockPos, Integer> misplaceRetries = new HashMap<>();
	private final Map<BlockPos, Integer> attempts = new HashMap<>();
	private final Map<BlockPos, String> permanentFailures = new LinkedHashMap<>();
	private final Map<BlockPos, String> blockedUntilProgress = new LinkedHashMap<>();
	private final Map<BlockPos, String> temporaryBlocked = new LinkedHashMap<>();

	private Phase phase = Phase.IDLE;
	private BlockPos activePos;
	private BuildTarget activeTarget;
	private List<PlanChoice> activePlans = List.of();
	private PlanChoice chosenPlan;
	private boolean usingScaffoldPath;
	private boolean holdingSneak;
	private int waitTicks;
	private int turnTicks;
	private double bestDistSq = Double.POSITIVE_INFINITY;
	private BlockPos diggingWrong;
	private AbstractContainerMenu menuBefore;
	private java.util.concurrent.CompletableFuture<OwnershipTracker.Confirmation> confirm;

	BlueprintPlacer(Agent agent, Map<BlockPos, BuildTarget> targets, Set<BlockPos> forbiddenScaffolds,
					Set<BlockPos> reserved, DoorPlacer doors) {
		this.agent = agent;
		this.targets = targets;
		this.forbiddenScaffolds = forbiddenScaffolds;
		this.reserved = reserved;
		this.doors = doors;
	}

	boolean isBusy() {
		return phase != Phase.IDLE;
	}

	boolean usesScaffoldPath() {
		return usingScaffoldPath;
	}

	int lowestExactY(Level level) {
		int min = Integer.MAX_VALUE;
		for (var entry : targets.entrySet()) {
			BuildTarget t = entry.getValue();
			if (t.state().isAir() || t.properties().isEmpty()) continue;
			if (!t.matches(level.getBlockState(entry.getKey())) && entry.getKey().getY() < min) {
				min = entry.getKey().getY();
			}
		}
		return min;
	}

	int lowestPlainY(Level level) {
		int min = Integer.MAX_VALUE;
		for (var entry : targets.entrySet()) {
			BuildTarget t = entry.getValue();
			if (t.state().isAir() || !t.properties().isEmpty()) continue;
			if (!t.matches(level.getBlockState(entry.getKey())) && entry.getKey().getY() < min) {
				min = entry.getKey().getY();
			}
		}
		return min;
	}

	void releaseControls(Minecraft mc) {
		if (holdingSneak && mc.options != null) {
			mc.options.keyShift.setDown(false);
		}
		holdingSneak = false;
		if (diggingWrong != null && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
		diggingWrong = null;
	}

	void onResume(Minecraft mc) {
		releaseControls(mc);
		confirm = null;
		usingScaffoldPath = false;
		phase = Phase.IDLE;
		activePos = null;
		activeTarget = null;
		activePlans = List.of();
		chosenPlan = null;
		waitTicks = 0;
		turnTicks = 0;
	}

	/** 若某格被佔用或阻塞，回傳給 BuildTask 顯示在 remaining() 的簡短註記。 */
	String failureNote(BlockPos pos) {
		String s = permanentFailures.get(pos);
		if (s != null) return s;
		s = blockedUntilProgress.get(pos);
		return s != null ? s : temporaryBlocked.get(pos);
	}

	/** 若所有剩餘未蓋格子皆無法推進，回傳失敗碼與原因；否則回傳 null。 */
	record StopReason(ErrorCode code, String message, String hint) {
	}

	StopReason checkStalled(Minecraft mc) {
		if (phase != Phase.IDLE) return null;
		ClientLevel level = mc.level;
		LocalPlayer p = mc.player;
		if (level == null || p == null) return null;
		List<BlockPos> remaining = new ArrayList<>();
		boolean anyWithMaterial = false;
		boolean anyScaffoldMissing = false;
		for (var entry : targets.entrySet()) {
			BlockPos pos = entry.getKey();
			BuildTarget t = entry.getValue();
			if (t.matches(level.getBlockState(pos))) continue;
			remaining.add(pos);
			Item item = t.state().getBlock().asItem();
			if (hasItemAvailable(p, item)) anyWithMaterial = true;
			String reason = failureNote(pos);
			if ("no_scaffold".equals(reason)) anyScaffoldMissing = true;
		}
		if (remaining.isEmpty()) return null;
		// 先前在 tick 中已判定沒有可選格子時才由 tick 觸發檢查
		if (!anyWithMaterial) {
			return new StopReason(ErrorCode.MISSING_MATERIALS,
				"missing materials for remaining cells; " + blockedSummary(remaining),
				"gather missing blocks, then resume the blueprint");
		}
		if (anyScaffoldMissing) {
			return new StopReason(ErrorCode.PATH_BLOCKED,
				"no scaffold blocks in inventory for high cells; " + blockedSummary(remaining),
				"carry dirt, cobblestone, or another throwaway block to reach high cells");
		}
		return new StopReason(ErrorCode.PATH_BLOCKED,
			"remaining cells are blocked or unreachable; " + blockedSummary(remaining),
			"clear obstructions, check support blocks, or move closer and retry");
	}

	private String blockedSummary(List<BlockPos> remaining) {
		List<String> parts = new ArrayList<>();
		for (BlockPos pos : remaining) {
			String why = failureNote(pos);
			parts.add(Fmt.pos(pos) + (why == null ? "" : ":" + why));
			if (parts.size() >= 6) break;
		}
		return "blocked=" + String.join(";", parts) + (remaining.size() > 6 ? ";..." : "");
	}

	/** 執行一 tick；若仍有工作回傳 true，若確定無法再推進(需由上層收尾失敗)回傳 false。 */
	boolean tick(Minecraft mc, BuildTask task) {
		ClientLevel level = mc.level;
		LocalPlayer p = mc.player;
		if (level == null || p == null) return false;
		if (phase != Phase.IDLE && activePos != null && activeTarget != null
			&& activeTarget.matches(level.getBlockState(activePos)) && phase != Phase.CONFIRM) {
			onCellPlaced(task);
			return true;
		}
		return switch (phase) {
			case IDLE -> tickIdle(mc);
			case BREAK_MISPLACED -> tickBreakMisplaced(mc, task);
			case PATH_STAND -> tickPathStand(mc, false);
			case PATH_PILLAR -> tickPathStand(mc, true);
			case TURN -> tickTurn(mc);
			case CONFIRM -> tickConfirm(mc, task);
		};
	}

	private boolean tickIdle(Minecraft mc) {
		ClientLevel level = mc.level;
		LocalPlayer p = mc.player;
		releaseControls(mc);
		usingScaffoldPath = false;

		// 1. 先修復剛被誤放(自家方塊且屬性不符)的目標格
		BlockPos wrong = findOwnMisplacedCell(level, p);
		if (wrong != null) {
			startBreakMisplaced(wrong, targets.get(wrong));
			return true;
		}

		// 2. 建立剩餘目標候選名單並選下一格
		Coord playerFeet = coord(p.blockPosition());
		List<TargetCandidate> candidates = new ArrayList<>();
		Set<Coord> blockedCoords = new HashSet<>();
		for (var entry : targets.entrySet()) {
			BlockPos pos = entry.getKey();
			BuildTarget t = entry.getValue();
			BlockState cur = level.getBlockState(pos);
			if (t.matches(cur)) continue;
			Coord c = coord(pos);
			if (permanentFailures.containsKey(pos) || blockedUntilProgress.containsKey(pos) || temporaryBlocked.containsKey(pos)) {
				blockedCoords.add(c);
				continue;
			}
			boolean open = cur.isAir() || cur.canBeReplaced() || cur.is(t.state().getBlock());
			if (!open) {
				// 若不是我們自己的誤放，就是別人或無法清的方塊佔住了
				permanentFailures.put(pos, "has_" + RuleGuard.shortId(cur));
				blockedCoords.add(c);
				continue;
			}
			boolean hasMat = hasItemAvailable(p, t.state().getBlock().asItem());
			boolean hasSupport = hasAnyPlaceableNeighbor(level, pos, t);
			boolean reachableNow = hasSupport && canReachWithAnyNeighbor(level, p, pos, t);
			candidates.add(new TargetCandidate(c, !t.properties().isEmpty(), hasSupport, hasMat, reachableNow));
		}

		TargetCandidate picked = BlueprintPlanner.pickNextCell(candidates, playerFeet, blockedCoords);
		if (picked == null && !temporaryBlocked.isEmpty()) {
			temporaryBlocked.clear();
			blockedCoords.clear();
			for (BlockPos bp : permanentFailures.keySet()) blockedCoords.add(coord(bp));
			for (BlockPos bp : blockedUntilProgress.keySet()) blockedCoords.add(coord(bp));
			picked = BlueprintPlanner.pickNextCell(candidates, playerFeet, blockedCoords);
		}
		if (picked == null) {
			// 把尚未成功且無永久錯誤、僅因缺支撐或缺材料的格子標記理由
			for (var entry : targets.entrySet()) {
				BlockPos pos = entry.getKey();
				BuildTarget t = entry.getValue();
				if (t.matches(level.getBlockState(pos))) continue;
				if (permanentFailures.containsKey(pos) || blockedUntilProgress.containsKey(pos) || temporaryBlocked.containsKey(pos)) continue;
				if (!hasItemAvailable(p, t.state().getBlock().asItem())) {
					temporaryBlocked.put(pos, "missing_" + Inv.id(t.state().getBlock().asItem()));
				} else if (!hasAnyPlaceableNeighbor(level, pos, t)) {
					temporaryBlocked.put(pos, "no_support");
				} else {
					temporaryBlocked.put(pos, "unreachable");
				}
			}
			return false;
		}

		BlockPos pos = new BlockPos(picked.pos().x(), picked.pos().y(), picked.pos().z());
		BuildTarget target = targets.get(pos);
		List<PlanChoice> plans = solveAllPlans(level, p, pos, target);
		if (plans.isEmpty()) {
			deferOrFail(pos, "no_way");
			return true;
		}
		activePos = pos;
		activeTarget = target;
		activePlans = plans;
		waitTicks = 0;

		// 3. 若現在站的地方已經能放其中任一方案(且不重疊身體)，立刻對準放下去
		PlanChoice immediate = findReachablePlanNow(p, pos, plans);
		if (immediate != null) {
			beginTurn(mc, immediate);
			return true;
		}

		// 4. 否則先找現成站位(不搭鷹架)走過去
		Goal standGoal = buildStandGoal(mc, pos, plans);
		if (standGoal != null) {
			beginPath(standGoal, false);
			return true;
		}

		// 5. 現成站位都沒有，改規劃乾淨的鷹架柱
		return startScaffoldApproach(mc, pos, plans);
	}

	private BlockPos findOwnMisplacedCell(ClientLevel level, LocalPlayer p) {
		BlockPos best = null;
		double bestDist = Double.POSITIVE_INFINITY;
		for (var entry : targets.entrySet()) {
			BlockPos pos = entry.getKey();
			BuildTarget t = entry.getValue();
			if (permanentFailures.containsKey(pos)) continue;
			BlockState cur = level.getBlockState(pos);
			if (t.matches(cur) || cur.isAir() || cur.canBeReplaced()) continue;
			boolean ownWrong = (cur.is(t.state().getBlock()) || selfPlacedTargets.contains(pos))
				&& agent.guard.isOwned(level, pos, cur)
				&& agent.guard.canBreak(level, pos).allowed();
			if (!ownWrong) continue;
			double d = pos.distToCenterSqr(p.position());
			if (d < bestDist) {
				bestDist = d;
				best = pos;
			}
		}
		return best;
	}

	private void startBreakMisplaced(BlockPos pos, BuildTarget target) {
		activePos = pos;
		activeTarget = target;
		waitTicks = 0;
		diggingWrong = null;
		usingScaffoldPath = false;
		phase = Phase.BREAK_MISPLACED;
	}

	private boolean tickBreakMisplaced(Minecraft mc, BuildTask task) {
		ClientLevel level = mc.level;
		LocalPlayer p = mc.player;
		BlockState cur = level.getBlockState(activePos);
		if (cur.isAir() || cur.canBeReplaced() || activeTarget.matches(cur)) {
			stopWrongDig(mc);
			task.markProgress();
			phase = Phase.IDLE;
			activePos = null;
			activeTarget = null;
			return true;
		}
		if (!agent.guard.isOwned(level, activePos, cur) || !agent.guard.canBreak(level, activePos).allowed()) {
			stopWrongDig(mc);
			permanentFailures.put(activePos, "cannot_break_wrong");
			phase = Phase.IDLE;
			return true;
		}
		if (Moves.canReach(p, activePos)) {
			if (Bari.busy()) Bari.stopAll();
			Direction face = Moves.faceToward(p, activePos);
			Moves.lookAt(p, Moves.hit(activePos, face).getLocation());
			boolean acted;
			if (activePos.equals(diggingWrong)) {
				acted = mc.gameMode.continueDestroyBlock(activePos, face);
			} else {
				BreakTask.equipBestTool(mc, cur);
				acted = mc.gameMode.startDestroyBlock(activePos, face);
				if (acted) diggingWrong = activePos;
			}
			if (!acted) {
				stopWrongDig(mc);
				permanentFailures.put(activePos, "rule_break");
				phase = Phase.IDLE;
				return true;
			}
			mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
			if (++waitTicks > BuildTask.DIG_TICKS) {
				stopWrongDig(mc);
				permanentFailures.put(activePos, "too_hard");
				phase = Phase.IDLE;
			}
			return true;
		}
		stopWrongDig(mc);
		if (waitTicks++ == 0) task.path(new GoalNear(activePos, 3));
		else if (!Bari.busy() && waitTicks > BlueprintPlanner.STAND_PATH_STALL_TICKS) {
			permanentFailures.put(activePos, "unreachable");
			phase = Phase.IDLE;
		}
		return true;
	}

	private void stopWrongDig(Minecraft mc) {
		if (diggingWrong != null && mc.gameMode != null) mc.gameMode.stopDestroyBlock();
		diggingWrong = null;
	}

	private boolean tickPathStand(Minecraft mc, boolean scaffoldMode) {
		LocalPlayer p = mc.player;
		PlanChoice now = findReachablePlanNow(p, activePos, activePlans);
		if (now != null) {
			Bari.stopAll();
			Moves.releaseMovement(mc);
			beginTurn(mc, now);
			return true;
		}
		double dSq = activePos.distToCenterSqr(p.position());
		if (dSq < bestDistSq - 0.1) {
			bestDistSq = dSq;
			waitTicks = 0;
		} else {
			waitTicks++;
		}
		int maxWait = scaffoldMode ? BlueprintPlanner.STAND_PATH_STALL_TICKS * 2 : BlueprintPlanner.STAND_PATH_STALL_TICKS;
		boolean stopped = !Bari.busy() && waitTicks > 15;
		if (stopped || waitTicks > maxWait) {
			Bari.stopAll();
			if (!scaffoldMode) {
				// 單靠現成地面走不到：轉成合法鷹架柱接近
				startScaffoldApproach(mc, activePos, activePlans);
			} else {
				usingScaffoldPath = false;
				Bari.applySettings();
				deferOrFail(activePos, "unreachable");
				phase = Phase.IDLE;
			}
		}
		return true;
	}

	private boolean startScaffoldApproach(Minecraft mc, BlockPos pos, List<PlanChoice> plans) {
		if (!ensureScaffoldReady(mc)) {
			permanentFailures.put(pos, "no_scaffold");
			phase = Phase.IDLE;
			activePos = null;
			return true;
		}
		Goal pillarGoal = buildPillarGoal(mc, pos, plans);
		if (pillarGoal == null) {
			usingScaffoldPath = false;
			Bari.applySettings();
			deferOrFail(pos, "unreachable");
			phase = Phase.IDLE;
			activePos = null;
			return true;
		}
		beginPath(pillarGoal, true);
		return true;
	}

	private void beginPath(Goal goal, boolean scaffoldMode) {
		usingScaffoldPath = scaffoldMode;
		Bari.applySettings();
		bestDistSq = Double.POSITIVE_INFINITY;
		waitTicks = 0;
		phase = scaffoldMode ? Phase.PATH_PILLAR : Phase.PATH_STAND;
		Bari.path(goal);
	}

	private void beginTurn(Minecraft mc, PlanChoice choice) {
		usingScaffoldPath = false;
		Bari.applySettings();
		if (Bari.busy()) Bari.stopAll();
		Moves.releaseMovement(mc);
		chosenPlan = choice;
		turnTicks = 0;
		phase = Phase.TURN;
		Moves.lookAngles(mc.player, choice.plan().yaw(), choice.plan().pitch());
		if (choice.sneak() && mc.options != null) {
			mc.options.keyShift.setDown(true);
			holdingSneak = true;
		}
	}

	private boolean tickTurn(Minecraft mc) {
		LocalPlayer p = mc.player;
		ClientLevel level = mc.level;
		turnTicks++;
		Moves.lookAngles(p, chosenPlan.plan().yaw(), chosenPlan.plan().pitch());
		if (chosenPlan.sneak() && mc.options != null) {
			mc.options.keyShift.setDown(true);
			holdingSneak = true;
		}
		if (turnTicks == 1) {
			if (p.containerMenu != p.inventoryMenu) p.closeContainer();
			Item wantItem = activeTarget.state().getBlock().asItem();
			if (!bringItemToHand(mc, wantItem)) {
				deferOrFail(activePos, "missing_" + Inv.id(wantItem));
				releaseControls(mc);
				phase = Phase.IDLE;
				return true;
			}
			return true;
		}
		if (turnTicks <= BlueprintPlanner.TURN_WAIT_TICKS) return true;

		// 到第 4 tick 再確認一次範圍、格子狀態與實體擋住
		BlockState cur = level.getBlockState(activePos);
		if (!cur.isAir() && !cur.canBeReplaced() && !cur.is(activeTarget.state().getBlock())) {
			releaseControls(mc);
			phase = Phase.IDLE;
			return true;
		}
		if (!Moves.canReach(p, activePos) || !Moves.canReach(p, chosenPlan.plan().hit().getBlockPos())) {
			releaseControls(mc);
			phase = Phase.IDLE;
			return true;
		}
		if (Tools.entityBlocksPlacement(mc, activePos, chosenPlan.plan().predicted())) {
			releaseControls(mc);
			deferOrFail(activePos, "entity_blocked");
			phase = Phase.IDLE;
			return true;
		}
		Item wantItem = activeTarget.state().getBlock().asItem();
		if (!p.getMainHandItem().is(wantItem) && !bringItemToHand(mc, wantItem)) {
			releaseControls(mc);
			deferOrFail(activePos, "missing_" + Inv.id(wantItem));
			phase = Phase.IDLE;
			return true;
		}
		menuBefore = p.containerMenu;
		long mark = agent.guard.blockMark();
		var r = mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, chosenPlan.plan().hit());
		releaseControls(mc);
		if (!r.consumesAction()) {
			var blocked = agent.guard.blockedAfter(mark);
			if (blocked != null) {
				permanentFailures.put(activePos, "rule_" + blocked.code().name().toLowerCase(java.util.Locale.ROOT));
			} else {
				deferOrFail(activePos, "place_rejected");
			}
			phase = Phase.IDLE;
			return true;
		}
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		selfPlacedTargets.add(activePos);
		confirm = agent.tracker.confirmPlacement(level, activePos, chosenPlan.plan().predicted().getBlock());
		waitTicks = 0;
		phase = Phase.CONFIRM;
		return true;
	}

	private boolean tickConfirm(Minecraft mc, BuildTask task) {
		ClientLevel level = mc.level;
		if (mc.player.containerMenu != menuBefore) {
			mc.player.closeContainer();
			deferOrFail(activePos, "opened_container");
			phase = Phase.IDLE;
			return true;
		}
		if (confirm != null && !confirm.isDone()) {
			if (++waitTicks <= BlueprintPlanner.CONFIRM_WAIT_TICKS) return true;
		}
		BlockState st = confirm != null && confirm.isDone() ? confirm.join().state() : level.getBlockState(activePos);
		if (st != null && activeTarget.matches(st)) {
			onCellPlaced(task);
			return true;
		}
		if (st != null && st.is(activeTarget.state().getBlock())
			&& agent.guard.isOwned(level, activePos, st) && agent.guard.canBreak(level, activePos).allowed()) {
			int tries = misplaceRetries.merge(activePos, 1, Integer::sum);
			if (tries <= BlueprintPlanner.MAX_MISPLACE_RETRIES) {
				startBreakMisplaced(activePos, activeTarget);
				return true;
			}
			permanentFailures.put(activePos, "wrong_state");
		} else {
			deferOrFail(activePos, "not_placed");
		}
		phase = Phase.IDLE;
		return true;
	}

	private void onCellPlaced(BuildTask task) {
		temporaryBlocked.clear();
		blockedUntilProgress.clear();
		attempts.clear();
		misplaceRetries.remove(activePos);
		phase = Phase.IDLE;
		activePos = null;
		activeTarget = null;
		chosenPlan = null;
		confirm = null;
		task.markProgress();
	}

	private void deferOrFail(BlockPos pos, String reason) {
		int n = attempts.merge(pos, 1, Integer::sum);
		if (n >= BlueprintPlanner.MAX_CELL_ATTEMPTS) {
			blockedUntilProgress.put(pos, reason);
			temporaryBlocked.remove(pos);
		} else {
			temporaryBlocked.put(pos, reason);
		}
		activePos = null;
		activeTarget = null;
		chosenPlan = null;
	}

	private List<PlanChoice> solveAllPlans(ClientLevel level, LocalPlayer p, BlockPos pos, BuildTarget target) {
		if (!(target.state().getBlock().asItem() instanceof BlockItem item)) return List.of();
		Predicate<BlockState> matcher = target::matches;
		List<PlanChoice> out = new ArrayList<>();
		for (Facing.Plan plan : Facing.solveCandidates(level, p, pos, item, matcher, false)) {
			out.add(new PlanChoice(plan, false));
		}
		if (out.isEmpty()) {
			for (Facing.Plan plan : Facing.solveCandidates(level, p, pos, item, matcher, true)) {
				out.add(new PlanChoice(plan, true));
			}
		}
		return out;
	}

	private static PlanChoice findReachablePlanNow(LocalPlayer p, BlockPos pos, List<PlanChoice> plans) {
		if (!p.onGround() && !p.isInWater() && !p.getAbilities().flying) return null;
		BlockPos feet = p.blockPosition();
		if (BlueprintPlanner.overlapsStandingBody(feet.getX(), feet.getY(), feet.getZ(), pos.getX(), pos.getY(), pos.getZ())) {
			return null;
		}
		for (PlanChoice c : plans) {
			BlockPos against = c.plan().hit().getBlockPos();
			if (Moves.canReach(p, pos) && Moves.canReach(p, against)) return c;
		}
		return null;
	}

	private Goal buildStandGoal(Minecraft mc, BlockPos targetPos, List<PlanChoice> plans) {
		ClientLevel level = mc.level;
		LocalPlayer p = mc.player;
		double reach = p.blockInteractionRange();
		Coord targetCoord = coord(targetPos);
		Coord playerFeet = coord(p.blockPosition());
		List<Coord> raw = new ArrayList<>();
		int r = BlueprintPlanner.MAX_STAND_SEARCH_RADIUS;
		for (BlockPos q : BlockPos.betweenClosed(targetPos.offset(-r, -5, -r), targetPos.offset(r, 2, r))) {
			if (!doors.covers(q) && HazardScan.standable(level, q)) raw.add(coord(q));
		}
		Map<Coord, Integer> bestRank = new LinkedHashMap<>();
		for (PlanChoice choice : plans) {
			double eye = choice.sneak() ? BlueprintPlanner.EYE_HEIGHT_SNEAKING : BlueprintPlanner.EYE_HEIGHT_STANDING;
			Coord against = coord(choice.plan().hit().getBlockPos());
			List<Coord> ranked = BlueprintPlanner.rankStandSpots(raw, targetCoord, against, playerFeet, eye, reach);
			for (int i = 0; i < ranked.size(); i++) {
				bestRank.merge(ranked.get(i), i, Math::min);
			}
		}
		if (bestRank.isEmpty()) return null;
		List<Goal> goals = bestRank.entrySet().stream()
			.sorted(Map.Entry.<Coord, Integer>comparingByValue()
				.thenComparingDouble(e -> e.getKey().distSq(playerFeet)))
			.limit(MAX_GOAL_CANDIDATES)
			.map(e -> (Goal) new GoalBlock(new BlockPos(e.getKey().x(), e.getKey().y(), e.getKey().z())))
			.toList();
		return goals.size() == 1 ? goals.getFirst() : new GoalComposite(goals.toArray(Goal[]::new));
	}

	private Goal buildPillarGoal(Minecraft mc, BlockPos targetPos, List<PlanChoice> plans) {
		ClientLevel level = mc.level;
		LocalPlayer p = mc.player;
		double reach = p.blockInteractionRange();
		Coord targetCoord = coord(targetPos);
		Coord playerFeet = coord(p.blockPosition());
		PillarWorld world = new PillarWorld() {
			@Override
			public boolean isForbiddenOrTarget(int x, int y, int z) {
				BlockPos q = new BlockPos(x, y, z);
				return forbiddenScaffolds.contains(q) || targets.containsKey(q) || doors.covers(q) || reserved.contains(q);
			}

			@Override
			public boolean canPlaceScaffoldInto(int x, int y, int z) {
				BlockPos q = new BlockPos(x, y, z);
				if (!level.isInWorldBounds(q)) return false;
				BlockState st = level.getBlockState(q);
				return (st.isAir() || st.canBeReplaced()) && agent.guard.canPlaceInto(level, q).allowed();
			}

			@Override
			public boolean isHeadroomClear(int x, int y, int z) {
				BlockPos q = new BlockPos(x, y, z);
				if (!level.isInWorldBounds(q)) return false;
				BlockState st = level.getBlockState(q);
				return st.getCollisionShape(level, q).isEmpty() && st.getFluidState().isEmpty();
			}

			@Override
			public boolean isSturdyBase(int x, int y, int z) {
				BlockPos q = new BlockPos(x, y, z);
				if (!level.isInWorldBounds(q)) return false;
				BlockState st = level.getBlockState(q);
				return !st.isAir() && !st.canBeReplaced() && st.getFluidState().isEmpty()
					&& st.isFaceSturdy(level, q, Direction.UP);
			}
		};
		Map<Coord, Integer> bestHeights = new LinkedHashMap<>();
		for (PlanChoice choice : plans) {
			double eye = choice.sneak() ? BlueprintPlanner.EYE_HEIGHT_SNEAKING : BlueprintPlanner.EYE_HEIGHT_STANDING;
			Coord against = coord(choice.plan().hit().getBlockPos());
			for (ScaffoldGoal g : BlueprintPlanner.rankScaffoldColumns(targetCoord, against, playerFeet, world, eye, reach)) {
				bestHeights.merge(g.topFoot(), g.pillarHeight(), Math::min);
			}
		}
		if (bestHeights.isEmpty()) return null;
		List<Goal> goals = bestHeights.entrySet().stream()
			.sorted(Map.Entry.<Coord, Integer>comparingByValue()
				.thenComparingDouble(e -> e.getKey().distSq(playerFeet)))
			.limit(MAX_GOAL_CANDIDATES)
			.map(e -> (Goal) new GoalBlock(new BlockPos(e.getKey().x(), e.getKey().y(), e.getKey().z())))
			.toList();
		return goals.size() == 1 ? goals.getFirst() : new GoalComposite(goals.toArray(Goal[]::new));
	}

	private boolean ensureScaffoldReady(Minecraft mc) {
		if (Creative.isCreative(mc)) {
			if (BuildTask.throwawayInHotbar(mc.player) == null) {
				Creative.takeIntoHotbar(mc, BuildTask.scaffoldItem(), BuildTask.SCAFFOLD_COUNT);
			}
			return BuildTask.throwawayInHotbar(mc.player) != null;
		}
		if (BuildTask.throwawayInHotbar(mc.player) != null) return true;
		// 先開啟 allowPlace 再透過 Bari.preparePathing 補墊腳方塊，同時保護藍圖還需要的建材
		usingScaffoldPath = true;
		Bari.applySettings();
		Map<Item, Integer> needed = remainingItemNeeds(mc.level);
		boolean staged = Bari.preparePathing(stack -> {
			Item item = stack.getItem();
			int need = needed.getOrDefault(item, 0);
			return need > 0 && Inv.count(mc.player, item) <= need;
		});
		if (!staged) {
			usingScaffoldPath = false;
			Bari.applySettings();
		}
		return staged;
	}

	private Map<Item, Integer> remainingItemNeeds(Level level) {
		Map<Item, Integer> out = new HashMap<>();
		for (var entry : targets.entrySet()) {
			BuildTarget t = entry.getValue();
			if (t.state().isAir() || t.matches(level.getBlockState(entry.getKey()))) continue;
			out.merge(t.state().getBlock().asItem(), 1, Integer::sum);
		}
		return out;
	}

	private boolean hasItemAvailable(LocalPlayer p, Item item) {
		return Inv.find(p, s -> s.is(item)) >= 0 || !p.getOffhandItem().isEmpty() && p.getOffhandItem().is(item);
	}

	private boolean bringItemToHand(Minecraft mc, Item item) {
		if (Inv.selectInHandWithOffhand(mc, s -> s.is(item))) return true;
		int source = Inv.find(mc.player, s -> s.is(item));
		if (source < 9 || mc.player.containerMenu != mc.player.inventoryMenu
			|| !mc.player.inventoryMenu.getCarried().isEmpty()) return false;
		var inv = mc.player.getInventory();
		Item scaffoldItem = BuildTask.scaffoldItem();
		boolean[] occupied = new boolean[9];
		boolean[] damageable = new boolean[9];
		boolean[] protectedSlot = new boolean[9];
		for (int slot = 0; slot < 9; slot++) {
			ItemStack cur = inv.getItem(slot);
			occupied[slot] = !cur.isEmpty();
			damageable[slot] = occupied[slot] && cur.isDamageableItem();
			protectedSlot[slot] = cur.is(scaffoldItem) || Bari.throwawayItems().contains(cur.getItem());
		}
		int dst = Inv.chooseHotbarSwapSlot(occupied, damageable, protectedSlot, -1);
		if (dst < 0) dst = Inv.chooseHotbarSwapSlot(occupied, damageable, null, inv.getSelectedSlot());
		if (dst < 0) return false;
		Inv.click(mc, mc.player.inventoryMenu, Inv.menuSlot(source), dst, ContainerInput.SWAP);
		return Inv.selectInHandWithOffhand(mc, s -> s.is(item));
	}

	private boolean hasAnyPlaceableNeighbor(Level level, BlockPos pos, BuildTarget target) {
		BlockState self = level.getBlockState(pos);
		if (self.is(target.state().getBlock()) && !target.matches(self)) return true;
		for (Direction d : Direction.values()) {
			BlockPos n = pos.relative(d);
			BlockState st = level.getBlockState(n);
			if (Facing.canPlaceAgainst(level, st, n, true)) return true;
		}
		return false;
	}

	private boolean canReachWithAnyNeighbor(ClientLevel level, LocalPlayer p, BlockPos pos, BuildTarget target) {
		if (!Moves.canReach(p, pos)) return false;
		BlockPos feet = p.blockPosition();
		if (BlueprintPlanner.overlapsStandingBody(feet.getX(), feet.getY(), feet.getZ(), pos.getX(), pos.getY(), pos.getZ())) {
			return false;
		}
		if (level.getBlockState(pos).is(target.state().getBlock())) return true;
		for (Direction d : Direction.values()) {
			BlockPos n = pos.relative(d);
			if (Facing.canPlaceAgainst(level, level.getBlockState(n), n, true) && Moves.canReach(p, n)) return true;
		}
		return false;
	}

	private static Coord coord(BlockPos pos) {
		return new Coord(pos.getX(), pos.getY(), pos.getZ());
	}
}
