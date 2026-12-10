package blockagent.game.tasks.station;


import blockagent.core.result.Outcome;
import blockagent.game.step.OpenMenu;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.tasks.Task;
import blockagent.core.ActionLogSummary;
import blockagent.core.items.BookReader;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.LecternMenu;
import net.minecraft.world.item.ItemStack;

/**
 * 讀取書台上的書(docs/SPEC.md S3.2a)：開啟 {@link LecternMenu} 等同步後讀出內容並立刻關閉。
 */
public final class LecternReadTask extends Task {
	private final BlockPos pos;
	private String bookResult;
	private String bookLogResult;

	public LecternReadTask(Agent agent, BlockPos pos) {
		super(agent, "use_block");
		this.pos = pos.immutable();
		this.timeoutTicks = 20 * 10;
	}

	@Override
	public String describe() {
		return "閱讀書台";
	}

	@Override
	public String progress() {
		return "block=lectern pos=" + Fmt.pos(pos);
	}

	@Override
	protected Step flow(Minecraft mc) {
		OpenMenu lectern = new OpenMenu(this, agent.guard, pos, menu -> menu instanceof LecternMenu)
			.ready(menu -> !((LecternMenu) menu).getBook().isEmpty())
			.failing("could not open the lectern at " + Fmt.pos(pos));
		return Steps.seq(lectern.walkAndOpen(), lectern.whileOpen(this::read));
	}

	private Outcome read(Minecraft mc) {
		ItemStack book = ((LecternMenu) mc.player.containerMenu).getBook();
		if (book.isEmpty()) return Outcome.unmet(ErrorCode.NOT_FOUND, "lectern has no book at " + Fmt.pos(pos));
		BookReader.BookView view = Fmt.readBook(book, 1);
		String itemId = blockagent.game.Inv.id(book);
		bookResult = Kv.of().put("item", itemId).add(Fmt.bookKv(view)).toString();
		bookLogResult = ActionLogSummary.bookSummary(itemId, view);
		return Outcome.OK;
	}

	@Override
	protected String result(Minecraft mc) {
		return bookResult == null ? "" : bookResult;
	}

	@Override
	protected String logResultText() {
		return bookLogResult == null ? "" : bookLogResult;
	}
}
