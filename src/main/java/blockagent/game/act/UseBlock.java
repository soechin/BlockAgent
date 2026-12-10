package blockagent.game.act;

import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.scan.Reach;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import java.util.List;
import java.util.function.Predicate;

/**
 * 對搆得到的方塊按右鍵(採甜莓這類不開畫面的)，等那一格變成呼叫端要的樣子。
 * 失敗分四種：搆不到、手上沒有能拿來按的東西({@code UNMET})、被規矩擋下({@code REFUSED})、這一下沒被接受({@code REJECTED})、
 * 期限內那一格沒變({@code TIMEOUT})。
 */
public final class UseBlock extends Action {
	private final RuleGuard guard;
	private final Hands hands;
	private final BlockPos pos;
	private final Predicate<BlockState> changed;
	private List<Predicate<ItemStack>> holding = List.of();
	private Direction face;
	private boolean pastShield;
	private Confirm confirmation = Confirm.BLOCK_USED;

	/** @param changed 那一格變成這樣就算按成了；送出前就成立表示不必再按 */
	public UseBlock(RuleGuard guard, Hands hands, BlockPos pos, Predicate<BlockState> changed) {
		this.guard = guard;
		this.hands = hands;
		this.pos = pos.immutable();
		this.changed = changed;
	}

	/** 按的時候主手要拿什麼：依序試，第一個拿得到的就用(手上的東西會決定按下去的效果，例如骨粉是施肥)。沒給就不換手上的東西。 */
	@SafeVarargs
	public final UseBlock holding(Predicate<ItemStack>... preferences) {
		this.holding = List.of(preferences);
		return this;
	}

	/** 指定點哪一面(鋤地要點頂面)；沒指定就點朝向自己的那一面。 */
	public UseBlock face(Direction face) {
		this.face = face;
		return this;
	}

	/** 手上是鋤、斧、鏟時副手的盾牌會搶走這一下({@link Hands#useOnPastShield})：按的當下先把盾牌換開。 */
	public UseBlock pastShield() {
		this.pastShield = true;
		return this;
	}

	/** 結果不是那一格的方塊狀態(綁拴繩)時，改用那種結果的期限。 */
	public UseBlock confirmedWithin(Confirm limit) {
		this.confirmation = limit;
		return this;
	}

	@Override
	protected Confirm confirmation() {
		return confirmation;
	}

	@Override
	protected boolean alreadyDone(Minecraft mc) {
		return changed.test(mc.level.getBlockState(pos));
	}

	@Override
	protected Outcome check(Minecraft mc) {
		if (!Reach.canReach(mc.player, pos)) return Outcome.unmet(ErrorCode.PATH_BLOCKED, "out of reach; goto closer first");
		if (holding.isEmpty()) return Outcome.OK;
		for (Predicate<ItemStack> preference : holding) {
			if (hands.hold(mc, preference)) return Outcome.OK;
		}
		return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "nothing suitable to hold for this");
	}

	@Override
	protected Outcome send(Minecraft mc) {
		long mark = guard.blockMark();
		Direction side = face != null ? face : Reach.faceToward(mc.player, pos);
		InteractionResult r = pastShield ? hands.useOnPastShield(mc, pos, side) : Moves.useOn(mc, pos, side);
		if (r.consumesAction()) return Outcome.OK;
		RuleGuard.Verdict v = guard.blockedAfter(mark);
		if (v != null) return Outcome.refused(v.code(), v.reason()).hint(v.hint());
		return Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "using the block had no effect");
	}

	@Override
	protected Outcome confirm(Minecraft mc) {
		return alreadyDone(mc) ? Outcome.OK : Outcome.PENDING;
	}

	@Override
	protected Outcome expired(Minecraft mc) {
		return Outcome.timeout(ErrorCode.TIMEOUT, "the block did not change after using it");
	}
}
