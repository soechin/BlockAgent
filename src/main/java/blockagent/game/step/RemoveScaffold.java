package blockagent.game.step;

import blockagent.core.nav.Goal;
import blockagent.core.result.Outcome;
import blockagent.core.world.BlueprintPlanner;
import blockagent.core.world.BlueprintPlanner.Coord;
import blockagent.game.ActionLog;
import blockagent.game.Fmt;
import blockagent.game.act.BreakBlock;
import blockagent.game.act.Hands;
import blockagent.game.nav.Goals;
import blockagent.game.scan.HazardScan;
import blockagent.game.scan.Reach;
import blockagent.game.world.RuleGuard;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 由上往下拆掉任務自己墊的鷹架(蓋東西、砍樹收尾共用)：先拆搆得到、正上方已經清空的最高那一格，搆不到就走到搆得到的站位；
 * 踩著的那格拆掉後等落地再拆下一格。走不到或拆不掉的留著並記下來，全部最多花 {@link BlueprintPlanner#CLEAN_MAX_TICKS}。
 */
public final class RemoveScaffold {
	/** 拆掉腳下那格後最多等這麼久落地：半空中挖掘速度只剩五分之一，尋路的起點也會懸空。從 3 格高掉下來約 16 tick。 */
	private static final int FALL_SETTLE_TICKS = 20;
	/** 每輪交給導航比對的候選站位上限，優先試近處。設計取捨：限制尋路每個節點要比對的目標數；代價是只有較遠的站位走得到時這一格拆不到。 */
	private static final int MAX_REACH_GOALS = 24;

	private final StepHost host;
	private final RuleGuard guard;
	private final Hands hands;
	private final ActionLog log;
	private final Set<BlockPos> scaffold;
	private final Runnable progressed;
	private final List<BlockPos> left = new ArrayList<>();
	private int removed;
	private boolean active;
	private boolean waitedForPending;

	/**
	 * @param scaffold   任務記下來的鷹架格；拆掉的、不再是自己的會從裡面移除，結束時清空
	 * @param progressed 每拆掉一格呼叫一次(任務記進度)
	 */
	public RemoveScaffold(StepHost host, RuleGuard guard, Hands hands, ActionLog log, Set<BlockPos> scaffold, Runnable progressed) {
		this.host = host;
		this.guard = guard;
		this.hands = hands;
		this.log = log;
		this.scaffold = scaffold;
		this.progressed = progressed;
	}

	/** 正在拆(任務據此要求導航只走路、不挖不放)。 */
	public boolean active() {
		return active;
	}

	/** 拆掉了幾格。 */
	public int removed() {
		return removed;
	}

	/** 沒拆掉、還立在那裡的鷹架。 */
	public List<BlockPos> left() {
		return left;
	}

	public Step steps() {
		return Steps.defer(() -> {
			if (scaffold.isEmpty()) return null;
			waitedForPending = false;
			Step all = Steps.within(BlueprintPlanner.CLEAN_MAX_TICKS, Steps.loop(this::next), _ -> Outcome.OK);
			Step whole = Steps.seq(Steps.run(_ -> active = true), all, Steps.run(mc -> {
				for (BlockPos b : scaffold) if (standing(mc, b)) left.add(b);
				scaffold.clear();
				active = false;
			}));
			return Steps.onRelease(whole, _ -> active = false);
		});
	}

	private Step next() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		int before = scaffold.size();
		scaffold.removeIf(b -> !retain(mc, b));
		if (scaffold.size() < before) {
			removed += before - scaffold.size();
			progressed.run();
		}
		if (scaffold.isEmpty()) return null;
		List<Coord> standing = new ArrayList<>();
		for (BlockPos b : scaffold) {
			if (standing(mc, b)) standing.add(new Coord(b.getX(), b.getY(), b.getZ()));
		}
		if (standing.isEmpty()) {
			// 剩下的都還在等伺服器確認放置：等一下，還是沒有確認就不拆了
			if (waitedForPending) return null;
			waitedForPending = true;
			return Wait.until(m -> scaffold.stream().anyMatch(b -> standing(m, b))).atMost(BlueprintPlanner.CLEAN_STALL_TICKS);
		}
		Coord next = BlueprintPlanner.pickNextCleanupTarget(standing, new Coord(p.getBlockX(), p.getBlockY(), p.getBlockZ()),
			c -> Reach.canReach(p, new BlockPos(c.x(), c.y(), c.z())), Set.of());
		BlockPos top = new BlockPos(next.x(), next.y(), next.z());
		if (!Reach.canReach(p, top)) {
			return WalkTo.toward(host, reachGoal(mc.level, top, p), top, m -> Reach.canReach(m.player, top), m -> giveUp(m, top, "搆不到"));
		}
		return Steps.seq(
			Steps.run(m -> log.log(ActionLog.Source.ai, "scaffold_break", top.toShortString() + " " + RuleGuard.shortId(m.level.getBlockState(top)))),
			Steps.mapFailure(Steps.perform(new BreakBlock(hands, top)), o -> giveUp(Minecraft.getInstance(), top, o.reason())),
			// 腳下那格拆掉後人會往下掉：落地了再拆下一格
			Wait.until(m -> m.player.onGround() || m.player.isInWater() || m.player.getAbilities().flying).atMost(FALL_SETTLE_TICKS));
	}

	/** 還是自己墊的鷹架(或剛放下、正等伺服器確認)；已經被拆掉或換掉的才移出名單。 */
	private boolean retain(Minecraft mc, BlockPos b) {
		BlockState st = mc.level.getBlockState(b);
		return BlueprintPlanner.shouldRetainScaffold(st.isAir() || st.canBeReplaced(), guard.isOwned(mc.level, b, st),
			guard.canBreak(mc.level, b).allowed(), guard.isPendingPlacement(mc.level, b));
	}

	/** 這一格鷹架還立在那裡、是自己的、可以拆。 */
	private boolean standing(Minecraft mc, BlockPos b) {
		BlockState st = mc.level.getBlockState(b);
		return !st.isAir() && guard.isOwned(mc.level, b, st) && guard.canBreak(mc.level, b).allowed();
	}

	/** 這一格不拆了：留在原地並記下來。 */
	private Outcome giveUp(Minecraft mc, BlockPos cell, String why) {
		LocalPlayer p = mc.player;
		log.log(ActionLog.Source.ai, "scaffold_skip", cell.toShortString() + " " + why + "；站在 " + Fmt.pos(p.blockPosition()));
		scaffold.remove(cell);
		left.add(cell);
		return Outcome.OK;
	}

	/** 搆得到那一格的站位(不站在樹葉上：樹葉會自己消失)，離自己近的優先。 */
	private static Goal reachGoal(Level level, BlockPos target, LocalPlayer p) {
		double safeReach = Math.max(1.0, p.blockInteractionRange() - BlueprintPlanner.REACH_MARGIN);
		List<BlockPos> spots = new ArrayList<>();
		int r = BlueprintPlanner.MAX_STAND_SEARCH_RADIUS;
		for (BlockPos q : BlockPos.betweenClosed(target.offset(-r, -5, -r), target.offset(r, 2, r))) {
			if (!level.getBlockState(q.below()).is(BlockTags.LEAVES) && HazardScan.standable(level, q)
				&& BlueprintPlanner.withinReach(q.getX(), q.getY(), q.getZ(), target.getX(), target.getY(), target.getZ(),
				BlueprintPlanner.EYE_HEIGHT_STANDING, safeReach)) {
				spots.add(q.immutable());
			}
		}
		if (spots.isEmpty()) return Goals.near(target, 3);
		spots.sort(Comparator.comparingDouble(q -> q.distToCenterSqr(p.position())));
		Goal[] goals = spots.stream().limit(MAX_REACH_GOALS).map(Goals::at).toArray(Goal[]::new);
		return goals.length == 1 ? goals[0] : Goals.anyOf(goals);
	}
}
