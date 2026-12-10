package blockagent.game.step;

import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.act.Confirm;
import blockagent.game.act.OpenBlockMenu;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.AbstractContainerMenu;

import java.util.function.Consumer;
import java.util.function.Predicate;

/** 打開工作站或容器的畫面，並等伺服器把內容送來。 */
public final class OpenMenu {
	/** 按右鍵最多按幾次：每次等 {@link Confirm#MENU_OPENED}，3 次共 3 秒，足以涵蓋走到定點後伺服器位置還沒跟上的那幾個 tick。 */
	static final int PRESS_ATTEMPTS = 3;
	/** 畫面出現後至少等幾個 tick 才讀內容：開畫面與送內容是兩個封包，內容通常晚 1–2 tick 到。 */
	static final int CONTENT_MIN_TICKS = 3;

	private OpenMenu() {
	}

	/**
	 * @param press      怎麼按開(通常是對方塊朝向自己的那一面按右鍵)
	 * @param expected   畫面是不是要開的那一種
	 * @param ready      除了狀態編號以外，內容是否已經齊了(例如講台上的書)
	 * @param failReason 打不開時的失敗原因
	 */
	public static Step open(StepHost host, RuleGuard guard, Consumer<Minecraft> press, Predicate<AbstractContainerMenu> expected,
							Predicate<AbstractContainerMenu> ready, String failReason) {
		return Steps.seq(
			Steps.retry(PRESS_ATTEMPTS, () -> Steps.perform(new OpenBlockMenu(guard, press, expected, failReason))),
			Steps.run(_ -> host.markOpenedContainer(true)),
			Steps.guard(mc -> expected.test(mc.player.containerMenu) ? Outcome.OK
					: Outcome.changed(ErrorCode.INTERRUPTED, "container screen was closed"),
				Wait.until(mc -> mc.player.containerMenu.getStateId() != 0 && ready.test(mc.player.containerMenu))
					.atLeast(CONTENT_MIN_TICKS).atMost(Confirm.MENU_CONTENT.ticks())));
	}
}
