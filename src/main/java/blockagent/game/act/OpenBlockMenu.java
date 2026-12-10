package blockagent.game.act;

import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;

import java.util.function.Consumer;
import java.util.function.Predicate;

/** 對工作站或容器按右鍵，等客戶端換成預期的畫面。只按一次；要不要重按由呼叫的步驟決定。 */
public final class OpenBlockMenu extends Action {
	private final RuleGuard guard;
	private final Consumer<Minecraft> press;
	private final Predicate<AbstractContainerMenu> expected;
	private final String failReason;

	/**
	 * @param press      怎麼按(通常是對方塊朝向自己的那一面按右鍵)
	 * @param failReason 打不開時的失敗原因
	 */
	public OpenBlockMenu(RuleGuard guard, Consumer<Minecraft> press, Predicate<AbstractContainerMenu> expected, String failReason) {
		this.guard = guard;
		this.press = press;
		this.expected = expected;
		this.failReason = failReason;
	}

	@Override
	protected Confirm confirmation() {
		return Confirm.MENU_OPENED;
	}

	@Override
	protected boolean alreadyDone(Minecraft mc) {
		return expected.test(mc.player.containerMenu);
	}

	@Override
	protected Outcome check(Minecraft mc) {
		return Outcome.OK;
	}

	@Override
	protected Outcome send(Minecraft mc) {
		press.accept(mc);
		return Outcome.OK;
	}

	@Override
	protected Outcome confirm(Minecraft mc) {
		return alreadyDone(mc) ? Outcome.OK : Outcome.PENDING;
	}

	/** 這段時間內有動作被規矩擋下，就照實回報那個原因，不要讓 AI 以為是方塊本身打不開。 */
	@Override
	protected Outcome expired(Minecraft mc) {
		RuleGuard.Verdict v = guard.blockedWithin(waitedTicks());
		if (v != null) return Outcome.refused(v.code(), failReason + "; blocked by a rule: " + v.reason());
		return Outcome.timeout(ErrorCode.NO_STATION, failReason);
	}
}
