package blockagent.game.step;

import blockagent.game.act.Hands;
import blockagent.game.scan.Reach;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.Fmt;
import blockagent.game.act.Confirm;
import blockagent.game.act.Moves;
import blockagent.game.act.OpenBlockMenu;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;

import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 一座工作站或容器的畫面：走過去、打開並等伺服器把內容送來，以及「畫面開著的期間」做事。
 * 先描述是哪一座、要開出哪種畫面，再用 {@link #walkAndOpen}、{@link #open}、{@link #whileOpen} 取出步驟。
 */
public final class OpenMenu {
	/** 按右鍵最多按幾次：每次等 {@link Confirm#MENU_OPENED}，3 次共 3 秒，足以涵蓋走到定點後伺服器位置還沒跟上的那幾個 tick。 */
	static final int PRESS_ATTEMPTS = 3;
	/** 畫面出現後至少等幾個 tick 才讀內容：開畫面與送內容是兩個封包，內容通常晚 1–2 tick 到。 */
	static final int CONTENT_MIN_TICKS = 3;

	private final StepHost host;
	private final RuleGuard guard;
	private final BlockPos pos;
	private final Predicate<AbstractContainerMenu> expected;
	private Predicate<AbstractContainerMenu> ready = _ -> true;
	private Consumer<Minecraft> press;
	private String failReason;
	private Supplier<Outcome> unreachable;
	private Supplier<Outcome> closed;

	/** @param expected 畫面是不是要開的那一種 */
	public OpenMenu(StepHost host, RuleGuard guard, BlockPos pos, Predicate<AbstractContainerMenu> expected) {
		this.host = host;
		this.guard = guard;
		this.pos = pos.immutable();
		this.expected = expected;
		this.press = mc -> Moves.useOn(mc, this.pos, Reach.faceToward(mc.player, this.pos));
		this.failReason = "could not open " + Fmt.pos(this.pos);
		this.unreachable = () -> Outcome.unmet(ErrorCode.PATH_BLOCKED, "cannot reach " + Fmt.pos(this.pos));
		this.closed = () -> Outcome.changed(ErrorCode.INTERRUPTED, "container screen was closed at " + Fmt.pos(this.pos));
	}

	/** 除了狀態編號以外，內容要滿足這個條件才算送齊(例如講台上的書)。 */
	public OpenMenu ready(Predicate<AbstractContainerMenu> contentReady) {
		ready = contentReady;
		return this;
	}

	/** 按之前先換成空手：手上拿著方塊時右鍵會變成往工作站旁邊放方塊。 */
	public OpenMenu emptyHanded(Hands hands) {
		press = mc -> {
			hands.hold(mc, ItemStack::isEmpty);
			Moves.useOn(mc, pos, Reach.faceToward(mc.player, pos));
		};
		return this;
	}

	/** 打不開時的失敗原因。 */
	public OpenMenu failing(String reason) {
		failReason = reason;
		return this;
	}

	/** 走不到時的失敗結果(發生時才問，可以依任務做到哪裡給不同的說明)。 */
	public OpenMenu unreachable(Supplier<Outcome> outcome) {
		unreachable = outcome;
		return this;
	}

	/** 畫面中途被關掉時的失敗結果(發生時才問)。 */
	public OpenMenu closed(Supplier<Outcome> outcome) {
		closed = outcome;
		return this;
	}

	/** 走到搆得到的地方再打開。 */
	public Step walkAndOpen() {
		return Steps.seq(
			new WalkTo(host, pos, mc -> Reach.canReach(mc.player, pos), _ -> unreachable.get()),
			open());
	}

	/** 打開並等內容送來；畫面已經開著就只等內容。 */
	public Step open() {
		return Steps.seq(
			Steps.retry(PRESS_ATTEMPTS, () -> Steps.perform(new OpenBlockMenu(guard, press, expected, failReason))),
			Steps.run(_ -> host.markOpenedContainer(true)),
			whileOpen(Wait.until(mc -> mc.player.containerMenu.getStateId() != 0 && ready.test(mc.player.containerMenu))
				.atLeast(CONTENT_MIN_TICKS).atMost(Confirm.MENU_CONTENT.ticks())));
	}

	/** {@code body} 進行期間畫面必須一直開著；被關掉(別人拆了方塊、伺服器關畫面)就失敗。 */
	public Step whileOpen(Step body) {
		return Steps.guard(mc -> isOpen(mc) ? Outcome.OK : closed.get(), body);
	}

	public boolean isOpen(Minecraft mc) {
		return expected.test(mc.player.containerMenu);
	}
}
