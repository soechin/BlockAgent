package blockagent.game.act;

import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.world.OwnershipTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 用 /fill 把一塊長方體裡原本是 {@code previous} 的格子換成 {@code material}，等伺服器逐格回報。
 * 指令額度還沒輪到時先等，不算失敗；送出後 {@link Confirm#COMMAND_CHANGE} 內沒有全部回報就是逾時。
 */
public final class Fill extends Action {
	private final FillCommands commands;
	private final OwnershipTracker tracker;
	private final ClientLevel level;
	private final BlockPos from;
	private final BlockPos to;
	private final BlockState previous;
	private final BlockState material;
	private final Predicate<BlockState> matches;
	private final int volume;
	/** 送出後還沒收到伺服器回報的格子。 */
	private final Set<BlockPos> waiting = new HashSet<>();
	private Supplier<Outcome> precheck = () -> Outcome.OK;
	private Consumer<BlockPos> onCell = _ -> {
	};
	private boolean sent;

	/** {@code matches}：伺服器回報的狀態算不算換好了(藍圖只比指定的屬性)。 */
	public Fill(FillCommands commands, OwnershipTracker tracker, ClientLevel level, BlockPos from, BlockPos to,
				BlockState previous, BlockState material, Predicate<BlockState> matches) {
		this.commands = commands;
		this.tracker = tracker;
		this.level = level;
		this.from = from.immutable();
		this.to = to.immutable();
		this.previous = previous;
		this.material = material;
		this.matches = matches;
		this.volume = FillCommands.volume(from, to);
	}

	/** 送出前再問一次呼叫端(規矩准不准、那一格還是不是原樣)；不是 {@link Outcome#OK} 就不送。 */
	public Fill precheck(Supplier<Outcome> check) {
		this.precheck = check;
		return this;
	}

	/** 每收到一格的回報就通知一次。 */
	public Fill onCell(Consumer<BlockPos> confirmed) {
		this.onCell = confirmed;
		return this;
	}

	/** 指令送出去過了沒有。 */
	public boolean sent() {
		return sent;
	}

	@Override
	protected Confirm confirmation() {
		return Confirm.COMMAND_CHANGE;
	}

	/** 送出後被打斷，回來時伺服器已經全部回報過就不再送。 */
	@Override
	protected boolean alreadyDone(Minecraft mc) {
		return sent && waiting.isEmpty();
	}

	@Override
	protected Outcome check(Minecraft mc) {
		Outcome allowed = precheck.get();
		if (!allowed.ok()) return allowed;
		return commands.ready(mc, volume) ? Outcome.OK : Outcome.PENDING;
	}

	@Override
	protected Outcome send(Minecraft mc) {
		if (!commands.fill(mc, from, to, previous, material)) return Outcome.rejected(ErrorCode.INTERRUPTED, "block command could not be sent");
		sent = true;
		long deadline = commands.now() + Confirm.COMMAND_CHANGE.ticks();
		for (BlockPos pos : BlockPos.betweenClosed(from, to)) {
			BlockPos cell = pos.immutable();
			waiting.add(cell);
			tracker.expectCommandChange(level, cell, matches, deadline, this::confirmed);
		}
		return Outcome.OK;
	}

	@Override
	protected Outcome confirm(Minecraft mc) {
		return waiting.isEmpty() ? Outcome.OK : Outcome.PENDING;
	}

	@Override
	protected Outcome expired(Minecraft mc) {
		return Outcome.timeout(ErrorCode.TIMEOUT, "no server confirmation within 5 s");
	}

	private void confirmed(BlockPos cell) {
		if (waiting.remove(cell)) onCell.accept(cell);
	}
}
