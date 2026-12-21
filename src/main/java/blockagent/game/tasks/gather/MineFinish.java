package blockagent.game.tasks.gather;

import blockagent.game.tasks.Pickup;
import blockagent.game.step.Kit;
import blockagent.core.items.PickupReach;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.core.result.Outcome;
import blockagent.core.world.BlueprintPlanner;
import blockagent.core.world.BlueprintPlanner.Coord;
import blockagent.core.world.MinePlanner;
import blockagent.game.ActionLog;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.nav.Goals;
import blockagent.game.scan.HazardScan;
import blockagent.game.scan.Sense;
import blockagent.game.step.RemoveScaffold;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.world.Creative;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/**
 * {@link MineTask} 數量挖夠之後的三段收尾：
 * 1) 高處先敲破卡住掉落物的天然樹葉；
 * 2) 由上往下拆除本次搭出的自家鷹架；
 * 3) 在地面集中撿起目標掉落物。
 * 每一段都有自己的時限，做不完就往下一段走，不算失敗。
 */
final class MineFinish {
	/** 在地面撿掉落物合計最多 15 秒。設計取捨：不為了零星掉落物停留過久，代價是散得遠或要繞路的掉落物會留在地上(回報裡會列出)。 */
	private static final int PICKUP_TICKS = 15 * 20;
	/** 高處樹葉卡掉落物時可能需分段搭柱並逐層打破樹葉，收尾上限放寬至 30 秒。 */
	private static final int PICKUP_HIGH_TICKS = 30 * 20;
	/**
	 * 伺服器確認挖掉一格後，最多等 6 tick 讓那一格的掉落物出現，看到就不等。伺服器在挖掉方塊的同一次處理裡生成掉落物
	 * (javap 26.3 {@code ServerPlayerGameMode.destroyBlock} → {@code Block.playerDestroy} → {@code dropResources})，客戶端晚一個來回看到；
	 * 方塊回送與掉落物出現誰先到客戶端沒有核對過，所以從確認那一刻起算。
	 * 設計取捨：6 tick 涵蓋 300 ms 的來回延遲，更慢的連線會漏撿最後一格的掉落物。
	 */
	private static final int PICKUP_SPAWN_WAIT_TICKS = 6;
	/** 打掉樹葉後等掉落物落下，一次最多 2 秒。 */
	private static final int HIGH_FALL_WAIT_TICKS = 40;
	/** 掉落物比玩家腳高超過這麼多格時視為卡在高處，若走不過去可清掉下方可挖的天然支撐讓它掉下(幾何推導：站立頭高約 1.8，1.5 以上即需抬頭找)。 */
	private static final double HIGH_DROP_DELTA_Y = 1.5;
	private static final int MAX_DROP_AGE_TICKS = 20 * 120;
	/**
	 * 新出現的掉落物離一格中心水平多遠以內算是那一格的：原版從格子中心水平各偏 ±0.25 生成({@code Block.popResource}，
	 * javap 26.3 {@code Mth.nextDouble(random, -0.25, 0.25)})，{@code ItemEntity} 的建構式再給水平各 ±0.1 格/tick 的初速，會滑出一點；
	 * 取 1 格是設計取捨，滑多遠未驗證。
	 */
	private static final double DROP_FROM_CELL = 1.0;
	/** 回報最多列幾個沒撿到的掉落物：同 {@code LivestockTask} 的 drops_left 列 5 個，讓結果維持一行，多的只算數量。 */
	private static final int MAX_LISTED_MISSED = 5;

	private static BlockState blockAt(Level level, BlockPos pos) {
		return level.getBlockState(pos);
	}

	private final Kit kit;
	private final MineTask owner;

	/** 拆鷹架：進行中走路不挖不放，這時自己放的方塊也不算鷹架。 */
	private final RemoveScaffold removal;
	/** 正在地面撿東西：走路時不放方塊。 */
	private boolean collecting;
	private BlockPos trappedLeaf;
	private final MineTask.Approach toLeaf = new MineTask.Approach();
	/** 掉落物還在半空時已經等過一次了；等完還沒有可做的事就往下一段走。 */
	private boolean waitedForFall;
	/** 打不到也走不到的樹葉，不再試。 */
	private final Set<BlockPos> stuckLeaves = new HashSet<>();
	/** 走過去了還是撿不到的掉落物(用實體 id 記)與原因，留著不撿；結案時還在地上的列進回報({@link #missedNote})。 */
	private final Map<Integer, String> leftDrops = new LinkedHashMap<>();
	private int pickupRanAtMined = -1;
	private boolean pickupTimedOut;
	/** 挖掉了、還沒看到掉落物的目標格 → 等到第幾 tick(伺服器還沒確認時是 {@link Long#MAX_VALUE})。 */
	private final Map<BlockPos, Long> awaiting = new LinkedHashMap<>();
	/** 已經看過、對過是哪一格掉的掉落物(實體 id)。 */
	private final Set<Integer> seenDrops = new HashSet<>();

	MineFinish(Kit kit, MineTask owner) {
		this.kit = kit;
		this.owner = owner;
		this.removal = new RemoveScaffold(owner, kit, owner.events(), owner.scaffolds(), owner::markProgress);
	}

	boolean cleaning() {
		return removal.active();
	}

	/** 收尾沒拆掉的鷹架(回報用)；全部拆掉時回空字串。 */
	String scaffoldNote() {
		return removal.leftNote();
	}

	/** 收尾中走路的限制；不在拆鷹架也不在地面撿東西時回 null，由 {@link MineTask} 決定。 */
	PathRules pathRules() {
		if (removal.active()) {
			PathRules rules = PathRules.FREE.walkOnly();
			return Creative.isCreative(Minecraft.getInstance()) ? rules.fallUpTo(Creative.SAFE_FALL) : rules;
		}
		return collecting ? PathRules.FREE.places(false) : null;
	}

	/** 整段收尾。創造模式挖了不掉東西，也不拆鷹架。 */
	Step steps() {
		collecting = false;
		if (Creative.isCreative(Minecraft.getInstance())) return null;
		return Steps.seq(Steps.defer(this::freeHighDrops), Steps.defer(this::cleanup), Steps.defer(this::finalPickup));
	}

	/** 採礦途中順手撿取目前已落地且可撿的掉落物，不拆鷹架。 */
	Step pickupAvailable() {
		collecting = false;
		if (Creative.isCreative(Minecraft.getInstance())) return null;
		return Steps.defer(this::pickupGround);
	}

	private Step finalPickup() {
		Minecraft mc = Minecraft.getInstance();
		if (pickupTimedOut && pickupRanAtMined == owner.minedCount()) return null;
		if (owner.isGoalMet() && pickupRanAtMined == owner.minedCount() && findMinedDrops(mc, false).isEmpty()) return null;
		return pickupGround();
	}

	/** 採礦途中順手撿起玩家周圍 {@code radius} 格內已挖出的掉落物(背包滿了或找不到就不撿)。 */
	boolean hasNearbyDrop(Minecraft mc, double radius) {
		if (Creative.isCreative(mc) || full(mc)) return false;
		double rSq = radius * radius;
		for (ItemEntity e : findMinedDrops(mc)) {
			if (e.distanceToSqr(mc.player) <= rSq && !leftDrops.containsKey(e.getId()) && owner.canPickUpDrop(mc.player, e.getItem())) return true;
		}
		return false;
	}

	/** 附近還沒放棄、撿得起來的目標掉落物數量(不含遠處墜落至下方的掉落物)；撿取時挑的也是這些({@link #candidate})。 */
	int nearbyTargetDropsCount(Minecraft mc) {
		if (Creative.isCreative(mc)) return 0;
		return findMinedDrops(mc, false).stream()
			.filter(e -> candidate(mc, e) && owner.isTargetYieldItem(e.getItem().getItem()))
			.mapToInt(e -> e.getItem().getCount()).sum();
	}

	/** 試過沒撿到、還在附近地上的目標掉落物數量。 */
	int leftTargetDropsCount(Minecraft mc) {
		if (Creative.isCreative(mc) || leftDrops.isEmpty()) return 0;
		return findMinedDrops(mc, false).stream()
			.filter(e -> leftDrops.containsKey(e.getId()) && owner.isTargetYieldItem(e.getItem().getItem()))
			.mapToInt(e -> e.getItem().getCount()).sum();
	}

	/** 上一次撿取之後又挖過目標：撿取時會把試過沒撿到的再試一次(挖掉的格子可能讓路通了)。 */
	boolean minedSincePickup() {
		return pickupRanAtMined != owner.minedCount();
	}

	/** 撿取時挑得到的掉落物：還沒放棄、背包放得下。 */
	private boolean candidate(Minecraft mc, ItemEntity e) {
		return !leftDrops.containsKey(e.getId()) && owner.canPickUpDrop(mc.player, e.getItem());
	}

	// ---- 掉落物還沒出現的格子 ----

	/** 剛挖掉一格目標(伺服器還沒確認)：開始等它的掉落物。 */
	void expectDrops(BlockPos cell) {
		awaiting.put(cell, Long.MAX_VALUE);
	}

	/** 伺服器確認挖掉了：從這一 tick 起最多再等 {@link #PICKUP_SPAWN_WAIT_TICKS}。 */
	void breakConfirmed(BlockPos cell, long tick) {
		awaiting.computeIfPresent(cell, (_, _) -> tick + PICKUP_SPAWN_WAIT_TICKS);
	}

	/** 這一格沒挖成(被放回來或沒確認)：不等它的掉落物。 */
	void noDrops(BlockPos cell) {
		awaiting.remove(cell);
	}

	/**
	 * 挖掉了、掉落物還沒出現也還沒等到期限的格子數。新出現的目標掉落物算在水平 {@link #DROP_FROM_CELL} 格內、
	 * 不比它低的最近那一格；之前就看過的掉落物不算新出現。
	 */
	int awaitedDrops(Minecraft mc) {
		if (Creative.isCreative(mc)) return 0;
		long now = kit.tick();
		awaiting.values().removeIf(until -> until < now);
		for (ItemEntity e : findMinedDrops(mc, false)) {
			if (!seenDrops.add(e.getId()) || !owner.isTargetYieldItem(e.getItem().getItem())) continue;
			BlockPos from = null;
			double best = Double.MAX_VALUE;
			for (BlockPos cell : awaiting.keySet()) {
				double dx = Math.abs(e.getX() - (cell.getX() + 0.5d));
				double dz = Math.abs(e.getZ() - (cell.getZ() + 0.5d));
				if (dx > DROP_FROM_CELL || dz > DROP_FROM_CELL || e.getY() > cell.getY() + 1.0d) continue;
				double d = dx * dx + dz * dz;
				if (d < best) {
					best = d;
					from = cell;
				}
			}
			if (from != null) awaiting.remove(from);
		}
		return awaiting.size();
	}

	/** 結案或判斷實收失敗時，還留在地上沒撿起的目標掉落物數量(含從懸空平台或深井墜落至下方的掉落物)。 */
	int targetDropsLeftCount(Minecraft mc) {
		if (Creative.isCreative(mc)) return 0;
		return findMinedDrops(mc, true).stream()
			.filter(e -> owner.isTargetYieldItem(e.getItem().getItem()))
			.mapToInt(e -> e.getItem().getCount()).sum();
	}

	/** 結案時還留在地上沒撿起的採礦掉落物數量(含從懸空平台或深井墜落至下方世界的掉落物)。 */
	int dropsLeftCount(Minecraft mc) {
		if (Creative.isCreative(mc)) return 0;
		return findMinedDrops(mc, true).stream().mapToInt(e -> e.getItem().getCount()).sum();
	}

	private boolean full(Minecraft mc) {
		return !owner.canReceiveTarget(mc.player);
	}

	/** 最近挖掉的幾格，掉落物可能還沒出現：等到每一格的都出現，或過了各自的期限。 */
	private Step dropsAppear() {
		return Wait.until(m -> awaitedDrops(m) == 0).atMost(PICKUP_SPAWN_WAIT_TICKS);
	}

	// ---- 1) 高處：打掉撐著掉落物的樹葉 ----

	/** 趁還沒拆鷹架(必要時再搭)把撐著高處掉落物的天然樹葉打掉，讓東西掉回地面。沒搭鷹架也不是砍樹就沒有這一段。 */
	private Step freeHighDrops() {
		if (owner.scaffolds().isEmpty() && !owner.isTreeTarget()) return null;
		trappedLeaf = null;
		waitedForFall = false;
		stuckLeaves.clear();
		Step free = Steps.seq(dropsAppear(), Steps.loop(this::nextTrappedDrop));
		return Steps.within(PICKUP_HIGH_TICKS, Steps.until(this::full, free), _ -> Outcome.OK);
	}

	private Step nextTrappedDrop() {
		Minecraft mc = Minecraft.getInstance();
		boolean falling = false;
		BlockPos nearest = null;
		double bestDist = Double.MAX_VALUE;
		for (ItemEntity drop : findMinedDrops(mc)) {
			if (isDropMidAir(mc.level, drop)) {
				falling = true;
				continue;
			}
			BlockPos leaf = findSupportingLeaf(mc, drop);
			if (!MinePlanner.shouldBreakLeafForDrop(leaf != null, hasNonLeafPickupSpot(mc.level, drop)) || stuckLeaves.contains(leaf)) continue;
			BlockPos now = owner.diggable(mc, leaf);
			if (now != null) {
				waitedForFall = false;
				toLeaf.reset();
				return Steps.mapFailure(owner.dig(now, false), _ -> giveUpLeaf(leaf));
			}
			double d = leaf.distToCenterSqr(mc.player.position());
			if (d < bestDist) {
				bestDist = d;
				nearest = leaf;
			}
		}
		if (nearest != null) {
			BlockPos leaf = nearest;
			if (!leaf.equals(trappedLeaf)) {
				trappedLeaf = leaf;
				toLeaf.reset();
			}
			Step walk = owner.approach(mc, leaf, toLeaf, () -> buildLeafBreakGoal(mc, leaf), m -> owner.diggable(m, leaf) != null);
			return Steps.mapFailure(walk, _ -> giveUpLeaf(leaf));
		}
		if (!falling || waitedForFall) return null;
		waitedForFall = true;
		return Wait.until(m -> findMinedDrops(m).stream().noneMatch(e -> isDropMidAir(m.level, e))).atMost(HIGH_FALL_WAIT_TICKS);
	}

	private Outcome giveUpLeaf(BlockPos leaf) {
		stuckLeaves.add(leaf);
		return Outcome.OK;
	}

	// ---- 2) 拆鷹架 ----

	/** 由上往下拆掉這次搭的鷹架；拆不到的留著。 */
	private Step cleanup() {
		owner.clearUsingScaffold();
		return removal.steps();
	}

	// ---- 3) 地面：撿掉落物 ----

	/** 一個一個走去撿，最多 {@link #PICKUP_TICKS}；背包滿了就不撿。 */
	private Step pickupGround() {
		if (pickupRanAtMined != owner.minedCount()) {
			leftDrops.clear();
		}
		pickupRanAtMined = owner.minedCount();
		pickupTimedOut = false;
		Step collect = Steps.seq(dropsAppear(), Steps.loop(this::nextGroundDrop));
		return Steps.seq(Steps.run(_ -> collecting = true),
			Steps.within(PICKUP_TICKS, Steps.until(this::full, collect), m -> {
				pickupTimedOut = true;
				// 這一趟沒輪到或沒撿完的不再等：下一趟撿取(又挖過目標之後)再試
				for (ItemEntity e : findMinedDrops(m)) {
					if (candidate(m, e)) leave(e, "pickup_timeout");
				}
				return Outcome.OK;
			}),
			Steps.run(_ -> collecting = false));
	}

	private Step nextGroundDrop() {
		Minecraft mc = Minecraft.getInstance();
		ItemEntity closest = findMinedDrops(mc).stream()
			.filter(e -> candidate(mc, e))
			.min(Comparator.comparingDouble(e -> e.distanceToSqr(mc.player))).orElse(null);
		if (closest == null) return null;
		ItemEntity drop = closest;
		if (isDropMidAir(mc.level, drop)) {
			return Wait.until(m -> !drop.isAlive() || !isDropMidAir(m.level, drop)).atMost(HIGH_FALL_WAIT_TICKS);
		}
		BlockPos leaf = findSupportingLeaf(mc, drop);
		if (MinePlanner.shouldBreakLeafForDrop(leaf != null, hasNonLeafPickupSpot(mc.level, drop))) {
			BlockPos now = owner.diggable(mc, leaf);
			if (now != null) return Steps.mapFailure(owner.dig(now, false), _ -> leave(drop, "leaf_not_broken"));
			// 樹葉支撐點超出距離或被遮住：走近樹葉再打破它
			Goal near = buildLeafBreakGoal(mc, leaf);
			return walkThenLeave(near != null ? near : Goals.beside(leaf), leaf, m -> owner.diggable(m, leaf) != null, drop, "leaf_");
		}
		BlockPos at = drop.blockPosition();
		// 高處非樹葉卡住的掉落物(例如向上採掘時卡在岩架或洞頂)：先清掉底下安全的天然方塊讓它掉回地面再撿
		if (!owner.isTreeTarget() && drop.getY() > mc.player.getY() + HIGH_DROP_DELTA_Y) {
			Coord supCoord = MinePlanner.dropSupportPos(drop.getX(), drop.getY(), drop.getZ());
			BlockPos support = new BlockPos(supCoord.x(), supCoord.y(), supCoord.z());
			if (!hasNonLeafPickupSpot(mc.level, drop) && owner.canClearDropSupport(mc, support)) {
				BlockPos now = owner.diggable(mc, support);
				if (now != null) return Steps.mapFailure(owner.dig(now, false), _ -> leave(drop, "support_not_broken"));
				Goal near = buildLeafBreakGoal(mc, support);
				return walkThenLeave(near != null ? near : Goals.beside(support), support,
					m -> owner.diggable(m, support) != null, drop, "support_");
			}
		}
		// 掉落物滾到別格就重新算要站哪裡
		int had = mc.player.getInventory().countItem(drop.getItem().getItem());
		Step walk = Steps.until(_ -> !drop.blockPosition().equals(at),
			Pickup.walk(owner, Goals.pickup(mc.level, drop), drop, (_, why) -> leave(drop, why == null ? "not_picked_up" : walkReason(why))));
		return Steps.seq(walk, Steps.run(m -> {
			if (drop.isAlive()) return;
			owner.markProgress();
			// 不見了但背包沒多：別人撿走、合併進旁邊的掉落物或消失
			logPickup(drop, m.player.getInventory().countItem(drop.getItem().getItem()) > had ? "picked_up" : "gone");
		}));
	}

	/** 走去打掉 {@code block}(卡著掉落物的樹葉或支撐)；走不到就不撿這個掉落物，原因前面加上 {@code what}。 */
	private Step walkThenLeave(Goal goal, BlockPos block, java.util.function.Predicate<Minecraft> ready, ItemEntity drop, String what) {
		WalkTo[] leg = {null};
		leg[0] = WalkTo.toward(owner, goal, block, ready, _ -> leave(drop, what + walkReason(leg[0].failure())));
		return leg[0];
	}

	/** 導航交代的走不到的原因(例如 {@code budget_exhausted}、{@code no_path})；沒交代時是 {@code unreachable}。 */
	private static String walkReason(NavOutcome why) {
		return why == null ? "unreachable" : why.reason().name().toLowerCase(Locale.ROOT);
	}

	private Outcome leave(ItemEntity drop, String reason) {
		leftDrops.put(drop.getId(), reason);
		logPickup(drop, reason);
		return Outcome.OK;
	}

	/** 一次撿取的結果寫進動作紀錄({@code mine_pickup})：哪個掉落物、在哪裡、撿到或為什麼沒撿到。 */
	private void logPickup(ItemEntity drop, String result) {
		kit.log.log(ActionLog.Source.ai, "mine_pickup", "drop=" + Inv.id(drop.getItem()) + " count=" + drop.getItem().getCount()
			+ " at=" + Fmt.exact(drop.position()) + " result=" + result);
	}

	/**
	 * 試過卻沒撿到、結案時還在地上的掉落物：{@code 物品@x,y,z:原因}，最多列 {@link #MAX_LISTED_MISSED} 個，多的只算數量；
	 * 沒有時回空字串。
	 */
	String missedNote(Minecraft mc) {
		if (Creative.isCreative(mc) || leftDrops.isEmpty()) return "";
		List<String> listed = new ArrayList<>();
		int total = 0;
		for (var e : leftDrops.entrySet()) {
			if (!(mc.level.getEntity(e.getKey()) instanceof ItemEntity drop) || !drop.isAlive()) continue;
			total++;
			if (listed.size() < MAX_LISTED_MISSED) listed.add(Inv.id(drop.getItem()) + "@" + Fmt.pos(drop.blockPosition()) + ":" + e.getValue());
		}
		if (total == 0) return "";
		return "drops_missed=" + String.join(";", listed) + (total > listed.size() ? ";+" + (total - listed.size()) : "");
	}

	private static boolean isDropMidAir(Level level, ItemEntity drop) {
		// 浮在水面或液體中的掉落物(含停在水面正上方一格)不是正在下墜，直接交給 Goals.pickup 游過去撿(R103)
		if (!level.getFluidState(drop.blockPosition()).isEmpty()) return false;
		Coord supCoord = MinePlanner.dropSupportPos(drop.getX(), drop.getY(), drop.getZ());
		BlockPos support = new BlockPos(supCoord.x(), supCoord.y(), supCoord.z());
		if (!level.getFluidState(support).isEmpty()) return false;
		if (!drop.onGround()) return true;
		// 剛敲破支撐樹葉的頭幾 tick，client 端 ItemEntity.onGround() 還沒同步成 false；整個盒子往下一點都碰不到方塊才當作正在下墜。
		// 只看中心正下方那一格不夠：掉落物寬 0.25 格，停在洞口或台階邊上時中心可能在空格上方，盒子壓著旁邊的方塊
		return level.noBlockCollision(drop, drop.getBoundingBox().move(0, -MinePlanner.DROP_SUPPORT_Y_EPS, 0));
	}

	private BlockPos findSupportingLeaf(Minecraft mc, ItemEntity drop) {
		Coord supCoord = MinePlanner.dropSupportPos(drop.getX(), drop.getY(), drop.getZ());
		BlockPos support = new BlockPos(supCoord.x(), supCoord.y(), supCoord.z());
		BlockState st = blockAt(mc.level, support);
		if (st.is(BlockTags.LEAVES) && kit.guard.isNatural(st) && kit.guard.canBreak(mc.level, support).allowed()) {
			return support;
		}
		BlockPos inCell = drop.blockPosition();
		BlockState cellSt = blockAt(mc.level, inCell);
		if (cellSt.is(BlockTags.LEAVES) && kit.guard.isNatural(cellSt) && kit.guard.canBreak(mc.level, inCell).allowed()) {
			return inCell;
		}
		return null;
	}

	private boolean hasNonLeafPickupSpot(Level level, ItemEntity drop) {
		BlockPos at = drop.blockPosition();
		for (BlockPos q : BlockPos.betweenClosed(at.offset(-1, -2, -1), at.offset(1, 1, 1))) {
			BlockPos below = q.below();
			// 臨時鷹架稍後會被拆掉，不可當作永久可站撿物點，否則收尾提早拆柱會把掉落物重新困在高處樹葉上
			if (blockAt(level, below).is(BlockTags.LEAVES) || owner.scaffolds().contains(below)) continue;
			var cell = new PickupReach.Cell(q.getX(), q.getY(), q.getZ());
			if (PickupReach.reachesNearMiddle(cell, drop.getX(), drop.getY(), drop.getZ())
				&& (HazardScan.standable(level, q) || HazardScan.waterSurface(level, q))) {
				return true;
			}
		}
		return false;
	}

	private Goal buildLeafBreakGoal(Minecraft mc, BlockPos leaf) {
		double reach = Math.max(1.0d, mc.player.blockInteractionRange() - BlueprintPlanner.REACH_MARGIN);
		List<Goal> goals = new ArrayList<>();
		int r = BlueprintPlanner.MAX_STAND_SEARCH_RADIUS;
		for (BlockPos q : BlockPos.betweenClosed(leaf.offset(-r, -5, -r), leaf.offset(r, 1, r))) {
			if (q.equals(mc.player.blockPosition())) continue;
			BlockState belowSt = blockAt(mc.level, q.below());
			if (belowSt.is(BlockTags.LEAVES) || owner.isMineTarget(belowSt)) continue;
			if (HazardScan.standable(mc.level, q) && BlueprintPlanner.withinReach(q.getX(), q.getY(), q.getZ(),
				leaf.getX(), leaf.getY(), leaf.getZ(), BlueprintPlanner.EYE_HEIGHT_STANDING, reach)) {
				goals.add(Goals.at(q.immutable()));
			}
		}
		if (goals.isEmpty()) return null;
		return goals.size() == 1 ? goals.getFirst() : Goals.anyOf(goals.toArray(Goal[]::new));
	}

	private List<ItemEntity> findMinedDrops(Minecraft mc) {
		return findMinedDrops(mc, false);
	}

	private List<ItemEntity> findMinedDrops(Minecraft mc, boolean includeFallen) {
		Set<BlockPos> minedPositions = owner.minedPositions();
		Set<BlockPos> extraPositions = owner.extraDugPositions();
		if (minedPositions.isEmpty() && extraPositions.isEmpty()) return List.of();
		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		for (BlockPos p : minedPositions) {
			if (p.getX() < minX) minX = p.getX();
			if (p.getY() < minY) minY = p.getY();
			if (p.getZ() < minZ) minZ = p.getZ();
			if (p.getX() > maxX) maxX = p.getX();
			if (p.getY() > maxY) maxY = p.getY();
			if (p.getZ() > maxZ) maxZ = p.getZ();
		}
		if (!owner.isTreeTarget()) {
			for (BlockPos p : extraPositions) {
				if (p.getX() < minX) minX = p.getX();
				if (p.getY() < minY) minY = p.getY();
				if (p.getZ() < minZ) minZ = p.getZ();
				if (p.getX() > maxX) maxX = p.getX();
				if (p.getY() > maxY) maxY = p.getY();
				if (p.getZ() > maxZ) maxZ = p.getZ();
			}
		}
		BlockPos origin = owner.origin();
		int floorY = includeFallen ? mc.level.getMinY()
			: (origin != null ? Math.min(origin.getY() - 8, minY - 6) : minY - 6);
		AABB box = new AABB(minX - 4, floorY, minZ - 4, maxX + 5, maxY + 4, maxZ + 5);
		return Sense.now(mc).in(ItemEntity.class, box, e -> {
			if (!e.isAlive() || e.tickCount >= MAX_DROP_AGE_TICKS) return false;
			if (owner.isTreeTarget()) {
				// 砍樹只撿目標原木本身的掉落物，避免被周邊樹葉自然凋落的小樹苗/蘋果/木棒拉走
				return e.getItem().getItem() instanceof BlockItem bi && owner.isMineTarget(bi.getBlock().defaultBlockState());
			}
			for (BlockPos mp : minedPositions) {
				if (nearDrop(e, mp)) return true;
			}
			for (BlockPos ep : extraPositions) {
				if (nearDrop(e, ep)) return true;
			}
			return false;
		});
	}

	private static boolean nearDrop(ItemEntity e, BlockPos pos) {
		return Math.abs(e.getX() - (pos.getX() + 0.5d)) <= 4.0d
			&& Math.abs(e.getZ() - (pos.getZ() + 0.5d)) <= 4.0d
			&& e.getY() <= pos.getY() + 1.5d;
	}
}
