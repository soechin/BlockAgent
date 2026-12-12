package blockagent.game.act;

import blockagent.game.world.RuleGuard;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;

import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 對空氣按右鍵，用主手上的物品(拋竿、收竿)，等呼叫端指定的條件成立。
 * 失敗分四種：背包裡沒有這種物品({@code UNMET})、被規矩擋下({@code REFUSED}，要先 {@link #guardedBy})、
 * 這一下沒被接受({@code REJECTED})、期限內條件沒成立({@code TIMEOUT})。
 */
public final class UseItem extends Action {
	private final Hands hands;
	private final Predicate<ItemStack> item;
	private final Confirm confirm;
	private final Predicate<Minecraft> took;
	private Consumer<LocalPlayer> aim = _ -> {};
	private RuleGuard guard;
	private ErrorCode failCode = ErrorCode.INVALID_ARGUMENT;
	private String missingReason = "nothing to use in inventory";
	private String failedReason = "using the item had no effect";
	private Runnable sent = () -> {};

	/**
	 * @param confirm 憑什麼算完成、最多等多久
	 * @param took    那個條件成立了沒(浮標出現、浮標消失)；送出前就成立表示不必再按
	 */
	public UseItem(Hands hands, Predicate<ItemStack> item, Confirm confirm, Predicate<Minecraft> took) {
		this.hands = hands;
		this.item = item;
		this.confirm = confirm;
		this.took = took;
	}

	/** 按下去之前先轉頭對準。 */
	public UseItem aiming(Consumer<LocalPlayer> aim) {
		this.aim = aim;
		return this;
	}

	/** 這一下會動到方塊(裝水、倒水)：被守門員擋下時照規矩的原因以 {@code REFUSED} 回報。 */
	public UseItem guardedBy(RuleGuard guard) {
		this.guard = guard;
		return this;
	}

	/**
	 * @param code          用不成時回報的錯誤碼
	 * @param missingReason 背包裡沒有這種物品時的失敗原因
	 * @param failedReason  按下去以後條件沒成立時的失敗原因
	 */
	public UseItem failing(ErrorCode code, String missingReason, String failedReason) {
		this.failCode = code;
		this.missingReason = missingReason;
		this.failedReason = failedReason;
		return this;
	}

	/** 這一下被接受、送給伺服器時通知(結果還要幾個 tick 才回來；呼叫端要記得自己按過)。 */
	public UseItem whenSent(Runnable sent) {
		this.sent = sent;
		return this;
	}

	/** 用主手上的東西按一下右鍵，不等結果(收尾時把拋出去的浮標收回來)。斷線時沒有玩家，什麼都不做。 */
	public static void press(Minecraft mc) {
		if (mc.player == null || mc.gameMode == null) return;
		mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
	}

	@Override
	protected Confirm confirmation() {
		return confirm;
	}

	@Override
	protected boolean alreadyDone(Minecraft mc) {
		return took.test(mc);
	}

	@Override
	protected Outcome check(Minecraft mc) {
		return hands.hold(mc, item) ? Outcome.OK : Outcome.unmet(failCode, missingReason);
	}

	@Override
	protected Outcome send(Minecraft mc) {
		LocalPlayer p = mc.player;
		aim.accept(p);
		long mark = guard == null ? 0 : guard.blockMark();
		boolean accepted = mc.gameMode.useItem(p, InteractionHand.MAIN_HAND).consumesAction();
		RuleGuard.Verdict blocked = guard == null ? null : guard.blockedAfter(mark);
		if (blocked != null) return Outcome.refused(blocked.code(), blocked.reason()).hint(blocked.hint());
		if (!accepted) return Outcome.rejected(failCode, failedReason);
		sent.run();
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
		return Outcome.OK;
	}

	@Override
	protected Outcome confirm(Minecraft mc) {
		return took.test(mc) ? Outcome.OK : Outcome.PENDING;
	}

	@Override
	protected Outcome expired(Minecraft mc) {
		return Outcome.timeout(failCode, failedReason);
	}
}
