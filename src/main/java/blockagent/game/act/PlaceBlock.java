package blockagent.game.act;

import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.Inv;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.util.function.Predicate;

/** 把背包裡的方塊放到 {@code spot}(對它下面那格的上方按右鍵)，等那一格出現預期的方塊。 */
public final class PlaceBlock extends Action {
	private final RuleGuard guard;
	private final BlockPos spot;
	private final Predicate<ItemStack> item;
	private final Predicate<BlockState> placed;
	private final ErrorCode failCode;
	private final String missingReason;
	private final String failedReason;

	/**
	 * @param failCode      放不成時回報的錯誤碼(被規矩擋下時照規矩的錯誤碼回報)
	 * @param missingReason 背包裡沒有這種方塊時的失敗原因
	 * @param failedReason  送出後方塊沒出現時的失敗原因
	 */
	public PlaceBlock(RuleGuard guard, BlockPos spot, Predicate<ItemStack> item, Predicate<BlockState> placed,
					  ErrorCode failCode, String missingReason, String failedReason) {
		this.guard = guard;
		this.spot = spot.immutable();
		this.item = item;
		this.placed = placed;
		this.failCode = failCode;
		this.missingReason = missingReason;
		this.failedReason = failedReason;
	}

	@Override
	protected Confirm confirmation() {
		return Confirm.BLOCK_PLACED;
	}

	@Override
	protected boolean alreadyDone(Minecraft mc) {
		return placed.test(mc.level.getBlockState(spot));
	}

	@Override
	protected Outcome check(Minecraft mc) {
		RuleGuard.Verdict v = guard.canPlaceInto(mc.level, spot);
		if (!v.allowed()) return Outcome.refused(v.code(), v.reason()).hint(v.hint());
		if (!Inv.selectInHand(mc, item)) return Outcome.unmet(failCode, missingReason);
		return Outcome.OK;
	}

	@Override
	protected void send(Minecraft mc) {
		Moves.useOn(mc, spot.below(), Direction.UP);
	}

	@Override
	protected Outcome confirm(Minecraft mc) {
		return alreadyDone(mc) ? Outcome.OK : Outcome.PENDING;
	}

	@Override
	protected Outcome expired(Minecraft mc) {
		RuleGuard.Verdict v = guard.blockedWithin(waitedTicks());
		if (v != null) return Outcome.refused(v.code(), failedReason + "; blocked by a rule: " + v.reason());
		return Outcome.timeout(failCode, failedReason);
	}
}
