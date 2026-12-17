package blockagent.game.step;

import blockagent.core.OwnershipLedger;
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
import blockagent.game.world.OwnershipTracker.Confirmation;
import blockagent.game.world.RuleGuard;
import blockagent.game.world.WorldEvents;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 由上往下拆掉任務自己墊的鷹架(蓋東西、砍樹收尾共用)：先拆搆得到、正上方已經清空的最高那一格，搆不到就走到搆得到的站位；
 * 踩著的那格拆掉後等落地再拆下一格。走不到或拆不掉的留著並記下來，全部最多花 {@link BlueprintPlanner#CLEAN_MAX_TICKS}。
 * <p>
 * 挖掉只是客戶端的預測：等那一格的伺服器回送(所有權追蹤的 {@code confirmBlockUpdate})才算拆掉。伺服器放回原本的方塊、
 * 或期限內沒有回送的，算沒拆掉、留在原地；拆完時沒拆掉的記進 {@code Carryover}，下一個建造任務接手。判斷只看回送，不看所有權帳本。
 */
public final class RemoveScaffold {
	/** 回報裡列出沒拆掉的鷹架格數上限。設計取捨：回報維持一行；代價是超過的只回報還有幾格，位置要另外查。 */
	private static final int LEFT_LISTED = 6;
	/** 拆掉腳下那格後最多等這麼久落地：半空中挖掘速度只剩五分之一，尋路的起點也會懸空。從 3 格高掉下來約 16 tick。 */
	private static final int FALL_SETTLE_TICKS = 20;
	/** 每輪交給導航比對的候選站位上限，優先試近處。設計取捨：限制尋路每個節點要比對的目標數；代價是只有較遠的站位走得到時這一格拆不到。 */
	private static final int MAX_REACH_GOALS = 24;

	/** 挖下去(客戶端預測挖掉)、還沒結算的一格：挖之前是什麼方塊，與那一格的伺服器回送。 */
	private record Sent(BlockState before, CompletableFuture<Confirmation> reply) {
	}

	private final StepHost host;
	private final Kit kit;
	private final RuleGuard guard;
	private final Hands hands;
	private final ActionLog log;
	private final Set<BlockPos> scaffold;
	/** 挖下去了、等伺服器回送的鷹架格(被打斷後回來接著等同一下)。 */
	private final Map<BlockPos, Sent> sent = new HashMap<>();
	private final Runnable progressed;
	private final List<BlockPos> left = new ArrayList<>();
	private int removed;
	private boolean active;
	private boolean waitedForPending;

	/**
	 * @param events     任務的世界事件：拆的期間自己挖掉鷹架時登記等那一格的回送
	 * @param scaffold   任務記下來的鷹架格；拆掉的、不再是自己的會從裡面移除，結束時清空
	 * @param progressed 每拆掉一格呼叫一次(任務記進度)
	 */
	public RemoveScaffold(StepHost host, Kit kit, WorldEvents events, Set<BlockPos> scaffold, Runnable progressed) {
		this.host = host;
		this.kit = kit;
		this.guard = kit.guard;
		this.hands = kit.hands;
		this.log = kit.log;
		this.scaffold = scaffold;
		this.progressed = progressed;
		events.whenSelfBroke(this::onSelfBroke);
	}

	/** 拆的期間自己挖掉一格鷹架(客戶端預測)：等那一格的伺服器回送才算數。只在拆的期間登記，不和任務自己的等待搶同一格。 */
	private void onSelfBroke(BlockPos pos, BlockState before) {
		Minecraft mc = Minecraft.getInstance();
		if (!active || mc.level == null || !scaffold.contains(pos)) return;
		BlockPos cell = pos.immutable();
		sent.put(cell, new Sent(before, kit.tracker.confirmBlockUpdate(mc.level, cell)));
	}

	/** 正在拆(任務據此要求導航只走路、不挖不放)。 */
	public boolean active() {
		return active;
	}

	/** 拆掉了幾格。 */
	public int removed() {
		return removed;
	}

	/** 沒拆掉、還立在那裡(或伺服器沒確認拆掉)的鷹架。 */
	public List<BlockPos> left() {
		return left;
	}

	/** 結案回報的 {@code scaffold_left}(前幾格的位置與拆掉的提示)；全部拆掉時回空字串。 */
	public String leftNote() {
		if (left.isEmpty()) return "";
		return leftField(left) + " hint=\"break_block them\"";
	}

	/**
	 * 留在世界上的鷹架或墊腳方塊的回報欄位 {@code scaffold_left=x,y,z;…}：最多列 {@link #LEFT_LISTED} 格，其餘寫成 {@code ;...+N}。
	 * 沒有留下的回空字串。拆鷹架的收尾與 {@code goto} 的路上墊腳共用這一個寫法。
	 */
	public static String leftField(Collection<BlockPos> cells) {
		if (cells.isEmpty()) return "";
		List<String> at = cells.stream().map(blockagent.game.Fmt::pos).toList();
		return "scaffold_left=" + String.join(";", at.subList(0, Math.min(LEFT_LISTED, at.size())))
			+ (at.size() > LEFT_LISTED ? ";...+" + (at.size() - LEFT_LISTED) : "");
	}

	public Step steps() {
		return Steps.defer(() -> {
			if (scaffold.isEmpty()) return null;
			waitedForPending = false;
			Step all = Steps.within(BlueprintPlanner.CLEAN_MAX_TICKS, Steps.loop(this::next), _ -> Outcome.OK);
			Step whole = Steps.seq(Steps.run(_ -> active = true), all, Steps.run(mc -> {
				settle();
				// 期限到了還沒回送的：沒確認拆掉，照沒拆掉算
				for (BlockPos b : List.copyOf(sent.keySet())) keep(b, "unconfirmed");
				sent.clear();
				for (BlockPos b : scaffold) if (standing(mc, b)) addLeft(b);
				scaffold.clear();
				active = false;
				if (!left.isEmpty()) kit.carry.rememberScaffolds(mc.level.dimension().identifier().toString(), left);
			}));
			return Steps.onRelease(whole, _ -> active = false);
		});
	}

	private Step next() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		settle();
		// 不是這裡挖掉的(或不再是自己的)只移出名單，不算拆掉
		scaffold.removeIf(b -> !sent.containsKey(b) && !retain(mc, b));
		if (scaffold.isEmpty()) return null;
		List<Coord> standing = new ArrayList<>();
		for (BlockPos b : scaffold) {
			if (!sent.containsKey(b) && standing(mc, b)) standing.add(new Coord(b.getX(), b.getY(), b.getZ()));
		}
		if (standing.isEmpty() && !sent.isEmpty()) {
			// 剩下的都挖下去了、還在等回送；所有權追蹤到期會以逾時結算
			return Wait.until(_ -> sent.values().stream().anyMatch(s -> s.reply().isDone())).atMost(OwnershipLedger.CONFIRM_TICKS + 1);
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

	/**
	 * 結算已經有回送的那幾格：伺服器那格換掉了才算拆掉；回送的還是挖之前的方塊就是伺服器放回來了，期限內沒有回送算沒確認，
	 * 兩種都留在原地。之後又在那一格出手(回送被蓋掉)的不在這裡判斷，交給下一輪照世界重看。
	 */
	private void settle() {
		var it = sent.entrySet().iterator();
		while (it.hasNext()) {
			var entry = it.next();
			if (!entry.getValue().reply().isDone()) continue;
			it.remove();
			BlockPos b = entry.getKey();
			Confirmation reply = entry.getValue().reply().join();
			if (reply.state() == null) {
				if (!"overwritten".equals(reply.outcome())) keep(b, "unconfirmed");
			} else if (reply.state().is(entry.getValue().before().getBlock())) {
				keep(b, "server_refused");
			} else {
				scaffold.remove(b);
				removed++;
				progressed.run();
			}
		}
	}

	/** 這一格沒拆掉(伺服器放回或沒確認)：移出名單、記下來，不再試。 */
	private void keep(BlockPos b, String why) {
		log.log(ActionLog.Source.ai, "scaffold_kept", b.toShortString() + " " + why);
		scaffold.remove(b);
		addLeft(b);
	}

	private void addLeft(BlockPos b) {
		if (!left.contains(b)) left.add(b);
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
		addLeft(cell);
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
