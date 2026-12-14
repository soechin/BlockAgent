package blockagent.game.tasks.build;

import blockagent.game.step.Kit;
import blockagent.core.nav.Goal;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.core.world.BlueprintPlanner;
import blockagent.core.world.BlueprintPlanner.Coord;
import blockagent.core.world.BlueprintPlanner.PillarWorld;
import blockagent.core.world.BlueprintPlanner.ScaffoldGoal;
import blockagent.core.world.BlueprintPlanner.TargetCandidate;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.act.Body;
import blockagent.game.act.BreakBlock;
import blockagent.game.act.Moves;
import blockagent.game.act.PlaceBlock;
import blockagent.game.scan.BuildTarget;
import blockagent.game.act.Facing;
import blockagent.game.nav.Goals;
import blockagent.game.nav.Nav;
import blockagent.game.scan.HazardScan;
import blockagent.game.scan.Reach;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.world.Creative;
import blockagent.game.world.RuleGuard;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 藍圖與圍牆逐格施工：統一處理純方塊、帶有方向/半磚/軸向等精準屬性的方塊，以及高處屋簷與邊角。
 * <p>
 * 一格一輪：先拆掉自己放錯的 → 挑下一格、用 {@link Facing#solveCandidates} 算貼靠面與視角 → 現在搆得到就直接放，
 * 否則走到現成站位，再不行就搭一根不擋設計的鷹架柱上去 → 有精準屬性或要潛行的先對準視角等伺服器同步再點 →
 * 伺服器確認後核對狀態，放歪了拆掉重放。這一格做不成就記下原因換別格；剩下的格子都動不了時彙整原因收尾。
 */
final class BlueprintPlacer {
	private record PlanChoice(Facing.Plan plan, boolean sneak) {
	}

	/** 每輪交給導航比對的候選站位上限。設計取捨：限制尋路每個節點要比對的目標數；代價是只有排名後段的站位走得到時這次找不到路。 */
	private static final int MAX_GOAL_CANDIDATES = 16;
	/** 身體壓在要放的格子上時往外讓開的距離：離開那一格又仍在觸及範圍內(幾何推導，同 light_area、plant)。 */
	private static final double STEP_ASIDE_DISTANCE = 2;
	/** 讓開最多等這麼久(同 light_area)。 */
	private static final int STEP_ASIDE_MAX_TICKS = 40;
	/** 這一格這次不做了、也不記原因(點下去之前世界剛好變了)，下一輪重新挑。 */
	private static final Outcome RETRY = Outcome.changed(ErrorCode.INTERRUPTED, "retry");

	private final Kit kit;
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
	/** 正在處理某一格。 */
	private boolean busy;
	/** 正在搭鷹架柱上去(這時才准導航放方塊)。 */
	private boolean usingScaffoldPath;
	/** 這個 tick 已經挑過一輪了：一個 tick 只挑一次，免得每輪都瞬間結束時在同一 tick 連掃好幾次。 */
	private long roundAt = -1;

	BlueprintPlacer(Kit kit, Map<BlockPos, BuildTarget> targets, Set<BlockPos> forbiddenScaffolds,
					Set<BlockPos> reserved, DoorPlacer doors) {
		this.kit = kit;
		this.targets = targets;
		this.forbiddenScaffolds = forbiddenScaffolds;
		this.reserved = reserved;
		this.doors = doors;
	}

	/** 導航現在可不可以自己放方塊：處理某一格時先走現成站位、不准亂放，確定要搭鷹架柱才開。 */
	boolean pathMayPlace() {
		return !busy || usingScaffoldPath;
	}

	/** 若某格被佔用或阻塞，回傳給 BuildTask 顯示在 remaining() 的簡短註記。 */
	String failureNote(BlockPos pos) {
		String s = permanentFailures.get(pos);
		if (s != null) return s;
		s = blockedUntilProgress.get(pos);
		return s != null ? s : temporaryBlocked.get(pos);
	}

	/** 一格一輪，直到全部蓋好；剩下的格子都動不了時失敗並說明原因。被打斷後回來重新挑格子。 */
	Step steps(BuildTask task) {
		return Steps.onRelease(Steps.loop(() -> nextCell(task)), _ -> idle());
	}

	private void idle() {
		busy = false;
		usingScaffoldPath = false;
	}

	/** 這一格這一輪做不成，之後再試；試了 {@link BlueprintPlanner#MAX_CELL_ATTEMPTS} 輪就等別格有進展再說。 */
	private static Outcome later(String reason) {
		return Outcome.changed(ErrorCode.PATH_BLOCKED, reason);
	}

	/** 這一格不可能做成，不再試。 */
	private static Outcome never(String reason) {
		return Outcome.refused(ErrorCode.PATH_BLOCKED, reason);
	}

	/** 把 {@link #later}、{@link #never} 記到那一格上，這一輪照樣算結束。 */
	private Step noted(BlockPos pos, Step body) {
		return Steps.mapFailure(body, o -> {
			if (o.kind() == Outcome.Kind.REFUSED) permanentFailures.put(pos, o.reason());
			else if (o.kind() != Outcome.Kind.CHANGED) return o;
			else if (!o.equals(RETRY)) deferOrFail(pos, o.reason());
			return Outcome.OK;
		});
	}

	private Step nextCell(BuildTask task) {
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc.level;
		LocalPlayer p = mc.player;
		idle();
		if (roundAt == kit.tick()) return Wait.until(_ -> true).atLeast(1);
		roundAt = kit.tick();
		if (targets.entrySet().stream().allMatch(e -> done(e.getKey(), e.getValue()))) return null;
		// 1. 先修復剛被誤放(自家方塊且屬性不符)的目標格
		BlockPos wrong = findOwnMisplacedCell(level, p);
		if (wrong != null) return Steps.seq(Steps.run(_ -> busy = true), noted(wrong, breakWrong(task, wrong, targets.get(wrong))));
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
				if (done(pos, t)) continue;
				if (permanentFailures.containsKey(pos) || blockedUntilProgress.containsKey(pos) || temporaryBlocked.containsKey(pos)) continue;
				if (!hasItemAvailable(p, t.state().getBlock().asItem())) {
					temporaryBlocked.put(pos, "missing_" + Inv.id(t.state().getBlock().asItem()));
				} else if (!hasAnyPlaceableNeighbor(level, pos, t)) {
					temporaryBlocked.put(pos, "no_support");
				} else {
					temporaryBlocked.put(pos, "unreachable");
				}
			}
			return Steps.result(stalled(p));
		}
		BlockPos pos = new BlockPos(picked.pos().x(), picked.pos().y(), picked.pos().z());
		BuildTarget target = targets.get(pos);
		// 身體還壓在這一格上時算不出放法(放下去會卡到自己)：先讓開，下一輪再算
		if (bodyIn(p, pos)) return Steps.seq(Steps.run(_ -> busy = true), stepAside(task, pos));
		List<PlanChoice> plans = solveAllPlans(level, p, pos, target);
		if (plans.isEmpty()) {
			deferOrFail(pos, "no_way");
			return Steps.result(Outcome.OK);
		}
		Step work = Steps.seq(
			// 走過去的途中這一格已經對了(別人放的、先前那一下晚到的確認)就不必再做
			Steps.until(_ -> done(pos, target), Steps.defer(() -> approach(task, pos, plans))),
			Steps.defer(() -> done(pos, target) ? null : click(task, pos, target, plans)));
		return Steps.seq(Steps.run(_ -> busy = true), noted(pos, work), Steps.run(_ -> {
			if (done(pos, target)) placed(task, pos);
		}));
	}

	/** 這一格現在是不是已經照設計放好了。 */
	private static boolean done(BlockPos pos, BuildTarget target) {
		return target.matches(Minecraft.getInstance().level.getBlockState(pos));
	}

	/** 剩下的格子都動不了：缺建材、缺墊腳方塊，還是被擋住。 */
	private Outcome stalled(LocalPlayer p) {
		List<BlockPos> remaining = new ArrayList<>();
		boolean anyWithMaterial = false;
		boolean anyScaffoldMissing = false;
		for (var entry : targets.entrySet()) {
			BlockPos pos = entry.getKey();
			BuildTarget t = entry.getValue();
			if (done(pos, t)) continue;
			remaining.add(pos);
			if (hasItemAvailable(p, t.state().getBlock().asItem())) anyWithMaterial = true;
			if ("no_scaffold".equals(failureNote(pos))) anyScaffoldMissing = true;
		}
		if (!anyWithMaterial) {
			return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "missing materials for remaining cells; " + blockedSummary(remaining))
				.hint("gather missing blocks, then resume the blueprint");
		}
		if (anyScaffoldMissing) {
			return Outcome.unmet(ErrorCode.PATH_BLOCKED, "no scaffold blocks in inventory for high cells; " + blockedSummary(remaining))
				.hint("carry dirt, cobblestone, or another throwaway block to reach high cells");
		}
		return Outcome.unmet(ErrorCode.PATH_BLOCKED, "remaining cells are blocked or unreachable; " + blockedSummary(remaining))
			.hint("clear obstructions, check support blocks, or move closer and retry");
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

	private BlockPos findOwnMisplacedCell(ClientLevel level, LocalPlayer p) {
		BlockPos best = null;
		double bestDist = Double.POSITIVE_INFINITY;
		for (var entry : targets.entrySet()) {
			BlockPos pos = entry.getKey();
			BuildTarget t = entry.getValue();
			if (permanentFailures.containsKey(pos)) continue;
			BlockState cur = level.getBlockState(pos);
			if (t.matches(cur) || cur.isAir() || cur.canBeReplaced()) continue;
			if (!(cur.is(t.state().getBlock()) || selfPlacedTargets.contains(pos)) || !ownBreakable(level, pos, cur)) continue;
			double d = pos.distToCenterSqr(p.position());
			if (d < bestDist) {
				bestDist = d;
				best = pos;
			}
		}
		return best;
	}

	private boolean ownBreakable(ClientLevel level, BlockPos pos, BlockState state) {
		return kit.guard.isOwned(level, pos, state) && kit.guard.canBreak(level, pos).allowed();
	}

	/** 拆掉自己放錯的那一格(朝向、上下半不對)，之後的輪次會重放。 */
	private Step breakWrong(BuildTask task, BlockPos pos, BuildTarget target) {
		Predicate<Minecraft> gone = m -> {
			BlockState cur = m.level.getBlockState(pos);
			return cur.isAir() || cur.canBeReplaced() || target.matches(cur);
		};
		Step walk = WalkTo.toward(task, Goals.near(pos, 3), pos, m -> Reach.canReach(m.player, pos), _ -> never("unreachable"));
		Step dig = Steps.mapFailure(Steps.perform(new BreakBlock(kit.hands, pos)), o -> never(switch (o.kind()) {
			case TIMEOUT -> "too_hard";
			case REFUSED -> "rule_break";
			default -> "cannot_break_wrong";
		}));
		return Steps.seq(
			m -> gone.test(m) || ownBreakable(m.level, pos, m.level.getBlockState(pos)) ? Outcome.OK : never("cannot_break_wrong"),
			Steps.until(gone, walk),
			Steps.defer(() -> gone.test(Minecraft.getInstance()) ? null : dig),
			Steps.run(_ -> task.markProgress()));
	}

	private static boolean reachable(BlockPos pos, List<PlanChoice> plans) {
		return findReachablePlanNow(Minecraft.getInstance().player, pos, plans) != null;
	}

	/** 走到能放這一格的地方：先找現成站位，走不到再搭鷹架柱。 */
	private Step approach(BuildTask task, BlockPos pos, List<PlanChoice> plans) {
		Minecraft mc = Minecraft.getInstance();
		if (reachable(pos, plans)) return null;
		Step pillar = Steps.defer(() -> reachable(pos, plans) ? null : pillar(task, pos, plans));
		Goal stand = buildStandGoal(mc, pos, plans);
		if (stand == null) return pillar;
		return Steps.seq(walk(task, stand, pos, plans, BlueprintPlanner.STAND_PATH_STALL_TICKS), pillar);
	}

	/** 往站位走，走到任一方案搆得到為止；一直沒有更靠近({@code stallTicks})或導航停下就不走了，由下一步決定怎麼辦。 */
	private Step walk(BuildTask task, Goal goal, BlockPos pos, List<PlanChoice> plans, int stallTicks) {
		Step go = WalkTo.toward(task, goal, pos, m -> findReachablePlanNow(m.player, pos, plans) != null, _ -> Outcome.OK);
		// 離目標格的距離平方少了 0.1 以上才算更靠近，原地抖動不算
		return Steps.progressing(stallTicks, m -> -pos.distToCenterSqr(m.player.position()), 0.1, go, _ -> Outcome.OK);
	}

	private Step pillar(BuildTask task, BlockPos pos, List<PlanChoice> plans) {
		Minecraft mc = Minecraft.getInstance();
		if (!ensureScaffoldReady(mc)) return Steps.result(never("no_scaffold"));
		Goal goal = buildPillarGoal(mc, pos, plans);
		if (goal == null) return Steps.result(later("no_pillar_spot"));
		return Steps.seq(
			Steps.run(_ -> usingScaffoldPath = true),
			walk(task, goal, pos, plans, BlueprintPlanner.STAND_PATH_STALL_TICKS * 2),
			Steps.run(_ -> usingScaffoldPath = false),
			_ -> reachable(pos, plans) ? Outcome.OK : later("stand_not_reached"));
	}

	/** {@code body} 進行期間維持放置方案要的視角與潛行：伺服器用上一次同步的視角與蹲下狀態決定放出來的朝向。 */
	static Step posed(Kit kit, Facing.Plan plan, boolean sneak, Step body) {
		return Steps.during(body, m -> {
			Moves.lookAngles(m.player, plan.yaw(), plan.pitch());
			kit.body.press(Body.Key.SNEAK, sneak);
			return Outcome.PENDING;
		});
	}

	/** 對準、拿好建材、點下去等伺服器確認，再核對放出來的狀態。 */
	private Step click(BuildTask task, BlockPos pos, BuildTarget target, List<PlanChoice> plans) {
		PlanChoice choice = findReachablePlanNow(Minecraft.getInstance().player, pos, plans);
		if (choice == null) return Steps.result(RETRY);
		Facing.Plan plan = choice.plan();
		Item item = target.state().getBlock().asItem();
		// 有精準屬性或要潛行的方塊，先讓伺服器收到新的視角與蹲下狀態再點；純方塊當下就點
		boolean sync = !target.properties().isEmpty() || choice.sneak();
		PlaceBlock put = new PlaceBlock(kit.guard, kit.tracker, kit.hands, pos, s -> s.is(item)).hitting(plan.hit()).offhandToo();
		Step act = Steps.seq(
			m -> {
				if (m.player.containerMenu != m.player.inventoryMenu) m.player.closeContainer();
				return kit.hands.holdOrFromOffhand(m, s -> s.is(item)) ? Outcome.OK : later("missing_" + Inv.id(item));
			},
			sync ? Wait.until(_ -> true).atLeast(BlueprintPlanner.TURN_WAIT_TICKS) : Steps.result(Outcome.OK),
			m -> stillPlaceable(m, pos, target, plan),
			Steps.run(_ -> selfPlacedTargets.add(pos)),
			Steps.mapFailure(Steps.perform(put), o -> switch (o.kind()) {
				case UNMET -> later("missing_" + Inv.id(item));
				case REFUSED -> never("rule_" + o.code().name().toLowerCase(Locale.ROOT));
				case REJECTED -> put.openedMenu() ? later("opened_container") : put.reply() == null ? later("place_rejected") : Outcome.OK;
				// 伺服器沒回報：照那一格現在的樣子判斷
				default -> Outcome.OK;
			}));
		return Steps.seq(posed(kit, plan, choice.sneak(), act), Steps.defer(() -> settle(task, pos, target, put)));
	}

	/** 等同步的那幾個 tick 裡世界可能變了：點下去之前再確認一次。 */
	private static Outcome stillPlaceable(Minecraft mc, BlockPos pos, BuildTarget target, Facing.Plan plan) {
		BlockState cur = mc.level.getBlockState(pos);
		if (!cur.isAir() && !cur.canBeReplaced() && !cur.is(target.state().getBlock())) return RETRY;
		if (!Reach.canReach(mc.player, pos) || !Reach.canReach(mc.player, plan.hit().getBlockPos())) return RETRY;
		return PlaceBlock.entityBlocksPlacement(mc, pos, plan.predicted()) ? later("entity_blocked") : Outcome.OK;
	}

	/** 伺服器放下的狀態不合設計：是自己放的就拆掉重放(最多 {@link BlueprintPlanner#MAX_MISPLACE_RETRIES} 次)。 */
	private Step settle(BuildTask task, BlockPos pos, BuildTarget target, PlaceBlock put) {
		ClientLevel level = Minecraft.getInstance().level;
		BlockState st = put.reply() != null && put.reply().state() != null ? put.reply().state() : level.getBlockState(pos);
		if (target.matches(st)) return null;
		if (!st.is(target.state().getBlock()) || !ownBreakable(level, pos, st)) return Steps.result(later("not_placed"));
		if (misplaceRetries.merge(pos, 1, Integer::sum) > BlueprintPlanner.MAX_MISPLACE_RETRIES) return Steps.result(never("wrong_state"));
		return breakWrong(task, pos, target);
	}

	private void placed(BuildTask task, BlockPos pos) {
		temporaryBlocked.clear();
		blockedUntilProgress.clear();
		attempts.clear();
		misplaceRetries.remove(pos);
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
		if (bodyIn(p, pos)) return null;
		for (PlanChoice c : plans) {
			BlockPos against = c.plan().hit().getBlockPos();
			if (Reach.canReach(p, pos) && Reach.canReach(p, against)) return c;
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
			.map(e -> (Goal) Goals.at(new BlockPos(e.getKey().x(), e.getKey().y(), e.getKey().z())))
			.toList();
		return goals.size() == 1 ? goals.getFirst() : Goals.anyOf(goals.toArray(Goal[]::new));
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
				return (st.isAir() || st.canBeReplaced()) && kit.guard.canPlaceInto(level, q).allowed();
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
			.map(e -> (Goal) Goals.at(new BlockPos(e.getKey().x(), e.getKey().y(), e.getKey().z())))
			.toList();
		return goals.size() == 1 ? goals.getFirst() : Goals.anyOf(goals.toArray(Goal[]::new));
	}

	private boolean ensureScaffoldReady(Minecraft mc) {
		if (Creative.isCreative(mc)) return Creative.stageScaffold(mc, Nav.SCAFFOLD_ITEMS);
		if (Inv.hotbarOrOffhand(mc.player, Nav.SCAFFOLD_ITEMS) != null) return true;
		// 先宣告要墊腳(導航的要求跟著准許放方塊)再補墊腳方塊，同時保護藍圖還需要的建材
		usingScaffoldPath = true;
		Map<Item, Integer> needed = remainingItemNeeds(mc.level);
		boolean staged = kit.hands.stageScaffold(mc, stack -> {
			Item item = stack.getItem();
			int need = needed.getOrDefault(item, 0);
			return need > 0 && Inv.count(mc.player, item) <= need;
		});
		usingScaffoldPath = false;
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
		if (!Reach.canReach(p, pos)) return false;
		if (bodyIn(p, pos)) return false;
		if (level.getBlockState(pos).is(target.state().getBlock())) return true;
		for (Direction d : Direction.values()) {
			BlockPos n = pos.relative(d);
			if (Facing.canPlaceAgainst(level, level.getBlockState(n), n, true) && Reach.canReach(p, n)) return true;
		}
		return false;
	}

	/** 往外讓開到身體離開這一格；讓不開就記成這一輪做不成，換別格。 */
	private Step stepAside(BuildTask task, BlockPos pos) {
		Goal aside = Goals.away(STEP_ASIDE_DISTANCE, pos);
		Step walk = WalkTo.toward(task, aside, pos, m -> !bodyIn(m.player, pos), _ -> Outcome.OK);
		return Steps.seq(Steps.within(STEP_ASIDE_MAX_TICKS, walk, _ -> Outcome.OK), Steps.run(m -> {
			if (bodyIn(m.player, pos)) deferOrFail(pos, "in_the_way");
		}));
	}

	/** 自己的身體還壓在這一格裡：放不進去，要先走開。 */
	private static boolean bodyIn(LocalPlayer p, BlockPos pos) {
		var box = p.getBoundingBox();
		return BlueprintPlanner.bodyOverlapsCell(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ, pos.getX(), pos.getY(), pos.getZ());
	}

	private static Coord coord(BlockPos pos) {
		return new Coord(pos.getX(), pos.getY(), pos.getZ());
	}
}
