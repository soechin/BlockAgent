package blockagent.game.act;

import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.BlockHitResult;
import blockagent.core.world.Passage;
import blockagent.game.scan.HazardScan;
import blockagent.game.scan.Reach;
import blockagent.game.scan.Sense;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.Fmt;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * 把背包裡的方塊放到一格：拿到手上、對支撐面按右鍵，等伺服器回報那一格的方塊。
 * 失敗分四種：被規矩擋下({@code REFUSED})、背包裡沒有({@code UNMET})、這一下沒被接受、打開了別的方塊或伺服器改成別的({@code REJECTED})、
 * 伺服器一直沒回報({@code TIMEOUT})。
 */
public final class PlaceBlock extends Action {
	/** {@link #findSpot} 找不到格子時，接在「沒有地方放」後面的說明。 */
	public static final String NO_SPOT = " (spots that would cut off a passage or block a doorway are skipped)";
	/** {@link #findSpot} 找不到格子時給 AI 的下一步。 */
	public static final String NO_SPOT_HINT = "move to a wider spot or dig a side niche next to the passage, or place_block the station where you want it";

	private final RuleGuard guard;
	private final OwnershipTracker tracker;
	private final Hands hands;
	private final BlockPos spot;
	private final Predicate<ItemStack> item;
	private BlockPos support;
	private Direction face = Direction.UP;
	private BlockHitResult exact;
	private AbstractContainerMenu menuBefore;
	private boolean openedMenu;
	private boolean offhandToo;
	private boolean pathScaffold;
	private Predicate<BlockState> already = _ -> false;
	private ErrorCode failCode = ErrorCode.INVALID_ARGUMENT;
	private String missingReason = "nothing to place in inventory";
	private String failedReason;
	private CompletableFuture<OwnershipTracker.Confirmation> pending;
	private CompletableFuture<OwnershipTracker.Confirmation> unconfirmed;
	private OwnershipTracker.Confirmation reply;
	private long attempted = -1;

	/** 放到 {@code spot}；預設點它下面那一格的頂面。 */
	public PlaceBlock(RuleGuard guard, OwnershipTracker tracker, Hands hands, BlockPos spot, Predicate<ItemStack> item) {
		this.hands = hands;
		this.guard = guard;
		this.tracker = tracker;
		this.spot = spot.immutable();
		this.item = item;
		this.support = this.spot.below();
		this.failedReason = "could not place the block at " + Fmt.pos(this.spot);
	}

	/**
	 * 找一個可以放下工作台/熔爐的位置：玩家旁邊、空氣、下面是實心方塊、不擋住自己，也不把路堵住：
	 * 放下去會讓原本走得到的落腳格走不到的({@link Passage}，例如一格寬的礦道、剛開好的路、門裡外只靠它相連的門前那一格)都不放。
	 * 回傳要放的位置(沒有就是 null)；放的時候對它下面那格的上方按右鍵。
	 */
	public static BlockPos findSpot(Minecraft mc, Predicate<BlockPos> allowed) {
		LocalPlayer p = mc.player;
		BlockPos feet = p.blockPosition();
		Passage passage = Passage.around(HazardScan.terrain(mc.level), HazardScan.doorways(mc.level), feet.getX(), feet.getY(), feet.getZ());
		BlockPos best = null;
		double bestD = Double.MAX_VALUE;
		for (int dx = -2; dx <= 2; dx++) {
			for (int dz = -2; dz <= 2; dz++) {
				for (int dy = -1; dy <= 1; dy++) {
					if (Math.abs(dx) <= 0 && Math.abs(dz) <= 0) continue;
					BlockPos pos = feet.offset(dx, dy, dz);
					if (pos.equals(feet) || pos.equals(feet.above())) continue;
					BlockState st = mc.level.getBlockState(pos);
					BlockState below = mc.level.getBlockState(pos.below());
					if (!(st.isAir() || st.canBeReplaced()) || !below.isFaceSturdy(mc.level, pos.below(), Direction.UP)) continue;
					// 底下是箱子、工作台這類方塊時，按右鍵會打開它而不是放東西；有生物(包括自己)擋著也放不下(L6)
					if (RuleGuard.isInteractive(mc.level, below, pos.below())) continue;
					if (!Sense.now(mc).in(Entity.class, new AABB(pos), e -> e.isAlive() && e.blocksBuilding).isEmpty()) continue;
					if (!Reach.canReach(p, pos.below()) || (allowed != null && !allowed.test(pos))) continue;
					if (passage.blockedBy(pos.getX(), pos.getY(), pos.getZ())) continue;
					double d = pos.distSqr(feet);
					if (d < bestD) {
						bestD = d;
						best = pos;
					}
				}
			}
		}
		return best;
	}

	/** 這一格(含門、床這類雙格方塊的另一格)是不是被自己或其他實體的碰撞箱擋住，放不下 {@code state}。 */
	public static boolean entityBlocksPlacement(Minecraft mc, BlockPos pos, BlockState state) {
		AABB box = new AABB(pos);
		BlockPos companion = RuleGuard.companionCell(state, pos);
		if (companion != null) box = box.minmax(new AABB(companion));
		return !Sense.now(mc).in(Entity.class, box, e -> e.isAlive() && e.blocksBuilding).isEmpty();
	}

	/** 改點 {@code support} 的 {@code face} 這一面(例如把火把插在牆上)。 */
	public PlaceBlock against(BlockPos support, Direction face) {
		this.support = support.immutable();
		this.face = face;
		return this;
	}

	/**
	 * 照 {@code hit} 這一下點，不轉頭：朝向由伺服器用上一次同步的視角決定，呼叫端已經先轉好了({@code Facing.Plan})。
	 */
	public PlaceBlock hitting(BlockHitResult hit) {
		this.exact = hit;
		return this;
	}

	/** 副手上的也算：主背包沒有時把副手的換到主手。 */
	public PlaceBlock offhandToo() {
		offhandToo = true;
		return this;
	}

	/** 標記這一次放置為尋路順手墊腳，入帳後後續尋路遇阻時可再拆掉。 */
	public PlaceBlock asPathScaffold() {
		pathScaffold = true;
		return this;
	}

	/** 那一格已經是這個樣子就不必再放(被打斷後回來)。 */
	public PlaceBlock unlessAlready(Predicate<BlockState> placed) {
		already = placed;
		return this;
	}

	/**
	 * @param code          放不成時回報的錯誤碼(被規矩擋下時照規矩的錯誤碼回報)
	 * @param missingReason 背包裡沒有這種方塊時的失敗原因
	 * @param failedReason  送出後方塊沒出現時的失敗原因
	 */
	public PlaceBlock failing(ErrorCode code, String missingReason, String failedReason) {
		this.failCode = code;
		this.missingReason = missingReason;
		this.failedReason = failedReason;
		return this;
	}

	/** 伺服器的回報(狀態與收發 tick)；還沒等到是 null。 */
	public OwnershipTracker.Confirmation reply() {
		return reply;
	}

	/** 這一下右鍵沒放成，反而打開了點到的那個方塊的畫面(箱子、工作台)；畫面已經關掉。 */
	public boolean openedMenu() {
		return openedMenu;
	}

	/** 寫進 ActionLog 的確認時序；還沒等到伺服器回報是 null。 */
	public String logNote() {
		return reply == null ? null : reply.logNote(null, null);
	}

	@Override
	protected Confirm confirmation() {
		return Confirm.BLOCK_PLACED;
	}

	@Override
	protected boolean alreadyDone(Minecraft mc) {
		return there(mc) && tracker.pendingPlacement(spot) == null && !tracker.placementUnanswered(spot);
	}

	/** 那一格看起來已經是要的樣子(可能只是客戶端的預測)。 */
	private boolean there(Minecraft mc) {
		return already.test(mc.level.getBlockState(spot));
	}

	@Override
	protected Outcome check(Minecraft mc) {
		attempted = -1;
		reply = null;
		openedMenu = false;
		// 那裡已經是要的方塊，但只是先前送出的那一下的客戶端預測(被打斷後重來)：不再點，接回去等伺服器回報
		unconfirmed = there(mc) ? tracker.pendingPlacement(spot) : null;
		if (unconfirmed != null) return Outcome.OK;
		// 先前那一下等到期限伺服器都沒回報，畫面上留著的預測不能當成放好了
		if (tracker.placementUnanswered(spot) && there(mc)) return Outcome.timeout(failCode, failedReason);
		RuleGuard.Verdict v = guard.canPlaceInto(mc.level, spot);
		if (!v.allowed()) return Outcome.refused(v.code(), v.reason()).hint(v.hint());
		boolean inHand = offhandToo ? hands.holdOrFromOffhand(mc, item) : hands.hold(mc, item);
		return inHand ? Outcome.OK : Outcome.unmet(failCode, missingReason);
	}

	@Override
	protected Outcome send(Minecraft mc) {
		long mark = guard.blockMark();
		attempted = tracker.actionTick();
		menuBefore = mc.player.containerMenu;
		if (unconfirmed != null) {
			pending = unconfirmed;
			return Outcome.OK;
		}
		InteractionResult res;
		if (pathScaffold) tracker.markNextPathScaffold(true);
		try {
			res = click(mc);
		} finally {
			if (pathScaffold) tracker.markNextPathScaffold(false);
		}
		if (!res.consumesAction()) {
			RuleGuard.Verdict blocked = guard.blockedAfter(mark);
			if (blocked != null) return Outcome.refused(blocked.code(), blocked.reason()).hint(blocked.hint());
			return Outcome.rejected(failCode, failedReason);
		}
		// 放出來的方塊不一定是物品自己(種子放出作物、火把貼牆變牆上火把)：等的是客戶端這一下預測放出的那種。
		// 這一下沒放出東西(null)就是被點到的方塊吃掉了，由 confirm 等它的畫面打開
		pending = tracker.confirmAttempt(mc.level, spot);
		return Outcome.OK;
	}

	private InteractionResult click(Minecraft mc) {
		if (exact == null) return Moves.useOn(mc, support, face);
		InteractionResult r = mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, exact);
		if (r.consumesAction()) mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		return r;
	}

	@Override
	protected Outcome confirm(Minecraft mc) {
		if (mc.player.containerMenu != menuBefore) {
			mc.player.closeContainer();
			openedMenu = true;
			return Outcome.rejected(failCode, failedReason + "; the right-click opened the block it was placed against");
		}
		if (pending == null) return waitedTicks() < Confirm.MENU_OPENED.ticks() ? Outcome.PENDING : Outcome.rejected(failCode, failedReason);
		if (!pending.isDone()) return Outcome.PENDING;
		reply = pending.join();
		if (reply.state() == null) return unanswered();
		if ("updated".equals(reply.outcome())) return Outcome.OK;
		return Outcome.rejected(failCode, failedReason + "; the server shows " + RuleGuard.shortId(reply.state()));
	}

	@Override
	protected Outcome expired(Minecraft mc) {
		return pending == null ? Outcome.rejected(failCode, failedReason) : unanswered();
	}

	@Override
	protected void failed(Outcome outcome) {
		tracker.logFailure("place", spot, outcome, attempted, reply);
	}

	private Outcome unanswered() {
		RuleGuard.Verdict v = guard.blockedWithin(waitedTicks());
		if (v != null) return Outcome.refused(v.code(), failedReason + "; blocked by a rule: " + v.reason());
		return Outcome.timeout(failCode, failedReason);
	}
}
