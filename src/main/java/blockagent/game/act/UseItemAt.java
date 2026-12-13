package blockagent.game.act;

import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.Fmt;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.block.state.BlockState;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * 用主手上的物品，效果落在某一格上(把水桶倒進洞裡)：對空氣按右鍵，等伺服器回報那一格的方塊。
 * 客戶端會先預測出結果，所以只認 {@code OwnershipTracker} 轉來的伺服器回報。
 * 失敗分四種：沒有這種物品或瞄不到那一格({@code UNMET})、被規矩擋下({@code REFUSED})、
 * 這一下沒被接受或伺服器那一格不是要的樣子({@code REJECTED})、伺服器一直沒回報({@code TIMEOUT})。
 */
public final class UseItemAt extends Action {
	private final RuleGuard guard;
	private final OwnershipTracker tracker;
	private final Hands hands;
	private final Predicate<ItemStack> item;
	private final BlockPos spot;
	private final Predicate<BlockState> wanted;
	private Predicate<Minecraft> aim = _ -> true;
	private CompletableFuture<OwnershipTracker.Confirmation> pending;

	/** @param wanted 伺服器回報 {@code spot} 是這個樣子才算成 */
	public UseItemAt(RuleGuard guard, OwnershipTracker tracker, Hands hands, Predicate<ItemStack> item, BlockPos spot, Predicate<BlockState> wanted) {
		this.guard = guard;
		this.tracker = tracker;
		this.hands = hands;
		this.item = item;
		this.spot = spot.immutable();
		this.wanted = wanted;
	}

	/** 按下去之前先轉頭對準；回 false 表示找不到打得到那一格的視角，就不按。 */
	public UseItemAt aiming(Predicate<Minecraft> aim) {
		this.aim = aim;
		return this;
	}

	/** 這一下送出後伺服器對那一格的回報；還沒送出是 null。動作被打斷後，呼叫端憑它等到結果，不看客戶端的預測。 */
	public CompletableFuture<OwnershipTracker.Confirmation> report() {
		return pending;
	}

	@Override
	protected Confirm confirmation() {
		return Confirm.BLOCK_PLACED;
	}

	/** 客戶端看到的可能只是預測，不能憑它認定已經成了；要不要按由呼叫端先判斷。 */
	@Override
	protected boolean alreadyDone(Minecraft mc) {
		return false;
	}

	@Override
	protected Outcome check(Minecraft mc) {
		if (!hands.hold(mc, item)) return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "nothing to use in inventory");
		return aim.test(mc) ? Outcome.OK : Outcome.unmet(ErrorCode.PATH_BLOCKED, "no line of sight into " + Fmt.pos(spot));
	}

	@Override
	protected Outcome send(Minecraft mc) {
		long mark = guard.blockMark();
		boolean accepted = mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND).consumesAction();
		RuleGuard.Verdict blocked = guard.blockedAfter(mark);
		if (blocked != null) return Outcome.refused(blocked.code(), blocked.reason()).hint(blocked.hint());
		if (!accepted) return Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "using the item had no effect");
		mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		pending = tracker.confirmBlockUpdate(mc.level, spot);
		return Outcome.OK;
	}

	@Override
	protected Outcome confirm(Minecraft mc) {
		if (!pending.isDone()) return Outcome.PENDING;
		BlockState state = pending.join().state();
		if (state == null) return expired(mc);
		if (wanted.test(state)) return Outcome.OK;
		return Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "the server shows " + RuleGuard.shortId(state) + " at " + Fmt.pos(spot));
	}

	@Override
	protected Outcome expired(Minecraft mc) {
		return Outcome.timeout(ErrorCode.TIMEOUT, "the server did not report " + Fmt.pos(spot));
	}
}
