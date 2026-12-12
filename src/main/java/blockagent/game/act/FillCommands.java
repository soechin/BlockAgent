package blockagent.game.act;


import blockagent.game.ChatGateway;
import blockagent.game.world.Creative;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.PlainTextContents;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.function.LongSupplier;

/** 模組允許的方塊操作指令(/fill)的出口：送出、限速與回饋訊息都在這裡。改方塊並等伺服器回報用 {@link Fill}。 */
public final class FillCommands {
	private static final ThreadLocal<String> AUTHORIZED_FILL = new ThreadLocal<>();
	private static final int CONFIRM_TICKS = Confirm.COMMAND_CHANGE.ticks();
	/**
	 * 會被限速時的送出間隔。原版 26.3 {@code ServerGamePacketListenerImpl} 的 commandSpamThrottler 每則指令加 20、每 tick 扣 1，
	 * 累積到 20 × {@code command-spam-threshold-seconds}(專用伺服器預設 10)就踢人；每秒 1 則永遠不會累積。
	 */
	private static final int SEND_INTERVAL = 20;
	/**
	 * 不會被限速時每 tick 最多送幾則、合計最多改幾格。原版 detectRateSpam 不踢 OP 和單人世界房主，
	 * 單人世界的 IntegratedServer.getCommandSpamThresholdSeconds() 是 0(門檻 0 = 不限)。
	 * 設計取捨：每 tick 最多改一個區段(16×16×16 = 4096)的格數，是原版單一指令上限的八分之一
	 * (javap 26.3 {@code GameRules} 的 {@code max_block_modifications} 預設 32768)，目的是限制每輪的方塊更新量；對畫格時間的影響沒有量過。
	 */
	private static final int UNTHROTTLED_PER_TICK = 8;
	private static final int BLOCKS_PER_TICK = 16 * 16 * 16;
	/** 一則 /fill 最多改的格數：不超過每 tick 的總量，也遠低於原版 gamerule max_block_modifications 預設的 32768。 */
	public static final int MAX_FILL_VOLUME = BLOCKS_PER_TICK;
	private final LongSupplier tick;
	private WeakReference<ClientPacketListener> lastConnection = new WeakReference<>(null);
	private long sentAt;
	private int sentThisTick;
	private int blocksThisTick;
	/** 還沒收到回饋的 /fill 數量。連續送出時每則各有一則回饋，用計數才不會讓後面的回饋漏進聊天事件。 */
	private int awaitingFeedback;

	public FillCommands(LongSupplier tick) {
		this.tick = tick;
	}

	long now() {
		return tick.getAsLong();
	}

	public static boolean available(Minecraft mc) {
		var connection = mc.getConnection();
		return Creative.isCreative(mc) && connection != null
			&& connection.getCommands().findNode(List.of("fill", "from", "to", "block", "replace", "filter")) != null;
	}

	public static boolean isAuthorized(String command) {
		return command.equals(AUTHORIZED_FILL.get());
	}

	/**
	 * 這格能不能用指令放這種方塊：原本的方塊有方塊實體(箱子、熔爐、告示牌…)就走一般操作，指令會連內容一起蓋掉；
	 * 要放的方塊可以有方塊實體(放出來是空的)，但創造物品欄裡沒有的管理員方塊(屏障、光源方塊…)不能用指令變出來。
	 */
	public static boolean directAllowed(Minecraft mc, BlockState current, net.minecraft.world.item.BlockItem item) {
		return !current.hasBlockEntity() && Creative.inCreativeTabs(mc, item);
	}

	/** 這個伺服器不會因為指令太多踢掉自己：單人世界(門檻 0)，或伺服器給了 OP 權限等級(原版 detectRateSpam 不踢 OP)。 */
	static boolean unthrottled(Minecraft mc) {
		return mc.hasSingleplayerServer() || mc.player != null && mc.player.permissions() instanceof LevelBasedPermissionSet set
			&& set.level().isEqualOrHigherThan(PermissionLevel.MODERATORS);
	}

	public boolean ready(Minecraft mc) {
		return ready(mc, 1);
	}

	/** 現在能不能再送一則改 {@code blocks} 格的 /fill。 */
	public boolean ready(Minecraft mc, int blocks) {
		if (lastConnection.get() != mc.getConnection()) return true;
		long since = now() - sentAt;
		if (!unthrottled(mc)) return since >= SEND_INTERVAL;
		return since > 0 || sentThisTick < UNTHROTTLED_PER_TICK && blocksThisTick + blocks <= BLOCKS_PER_TICK;
	}

	/** 這塊長方體有幾格。 */
	static int volume(BlockPos from, BlockPos to) {
		return (Math.abs(to.getX() - from.getX()) + 1) * (Math.abs(to.getY() - from.getY()) + 1) * (Math.abs(to.getZ() - from.getZ()) + 1);
	}

	boolean fill(Minecraft mc, BlockPos from, BlockPos to, BlockState previous, BlockState material) {
		int blocks = volume(from, to);
		if (!available(mc) || !ready(mc, blocks)) return false;
		var connection = mc.getConnection();
		String command = "fill " + coordinates(from) + " " + coordinates(to) + " " + BlockStateParser.serialize(material)
			+ " replace " + BlockStateParser.serialize(previous);
		AUTHORIZED_FILL.set(command);
		try {
			ChatGateway.withAiFlag(() -> connection.sendCommand(command));
		} finally {
			AUTHORIZED_FILL.remove();
		}
		boolean sameConnection = lastConnection.get() == connection && now() - sentAt <= CONFIRM_TICKS;
		lastConnection = new WeakReference<>(connection);
		if (now() != sentAt || !sameConnection) {
			sentThisTick = 0;
			blocksThisTick = 0;
		}
		sentThisTick++;
		blocksThisTick += blocks;
		sentAt = now();
		// 換了連線或上一批早就逾時：舊的計數不算
		if (!sameConnection) awaitingFeedback = 0;
		awaitingFeedback++;
		return true;
	}

	public boolean consumeFeedback(Component message) {
		if (awaitingFeedback <= 0 || lastConnection.get() != Minecraft.getInstance().getConnection()
			|| now() - sentAt > CONFIRM_TICKS) {
			awaitingFeedback = 0;
			return false;
		}
		// 原版的指令失敗訊息會包在一個空的紅色元件下。
		if (message.getContents().equals(PlainTextContents.EMPTY) && message.getSiblings().size() == 1) {
			message = message.getSiblings().getFirst();
		}
		if (!(message.getContents() instanceof TranslatableContents contents)) return false;
		switch (contents.getKey()) {
			case "commands.fill.success", "commands.fill.failed", "commands.fill.toobig",
				"argument.pos.unloaded", "argument.pos.outofworld", "argument.pos.outofbounds" -> {
				awaitingFeedback--;
				return true;
			}
			default -> {
				return false;
			}
		}
	}

	private static String coordinates(BlockPos pos) {
		return pos.getX() + " " + pos.getY() + " " + pos.getZ();
	}
}
