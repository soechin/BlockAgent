package blockagent.game.world;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 任務執行期間收得到的世界事件。要聽的一方用 {@code when…} 訂閱，事件來源呼叫同名的通知方法。
 * 全部在 client thread 上。
 */
public final class WorldEvents {
	@FunctionalInterface
	public interface ServerBlock {
		void accept(ClientLevel level, BlockPos pos, BlockState state);
	}

	@FunctionalInterface
	public interface Pickup {
		void accept(ItemEntity item, int amount);
	}

	private final List<BiConsumer<BlockPos, BlockState>> selfBroke = new ArrayList<>();
	private final List<BiConsumer<BlockPos, BlockState>> selfPlaced = new ArrayList<>();
	private final List<ServerBlock> serverBlock = new ArrayList<>();
	private final List<Consumer<ItemEntity>> itemSpawned = new ArrayList<>();
	private final List<Pickup> itemPickedUp = new ArrayList<>();
	private final List<Consumer<Entity>> loveHearts = new ArrayList<>();
	private final List<Consumer<String>> systemMessage = new ArrayList<>();
	private final List<Runnable> escapeEnded = new ArrayList<>();

	/** 自己挖掉一格方塊(客戶端預測成功)。 */
	public void whenSelfBroke(BiConsumer<BlockPos, BlockState> handler) {
		selfBroke.add(handler);
	}

	/** 自己放下一格方塊(客戶端預測成功，不管是任務、導航還是反射放的)。 */
	public void whenSelfPlaced(BiConsumer<BlockPos, BlockState> handler) {
		selfPlaced.add(handler);
	}

	/** 伺服器確認或預測結算一格方塊的狀態。 */
	public void whenServerBlock(ServerBlock handler) {
		serverBlock.add(handler);
	}

	/** 附近有新的掉落物實體載入。 */
	public void whenItemSpawned(Consumer<ItemEntity> handler) {
		itemSpawned.add(handler);
	}

	/** 伺服器通知自己撿起掉落物(實體還沒移除)。 */
	public void whenItemPickedUp(Pickup handler) {
		itemPickedUp.add(handler);
	}

	/** 伺服器通知某隻動物冒出發情的愛心。 */
	public void whenLoveHearts(Consumer<Entity> handler) {
		loveHearts.add(handler);
	}

	/** 收到一則系統訊息。 */
	public void whenSystemMessage(Consumer<String> handler) {
		systemMessage.add(handler);
	}

	/** 撤退或保命反射結束、任務即將恢復。 */
	public void whenEscapeEnded(Runnable handler) {
		escapeEnded.add(handler);
	}

	public void selfBroke(BlockPos pos, BlockState before) {
		for (var h : selfBroke) h.accept(pos, before);
	}

	public void selfPlaced(BlockPos pos, BlockState state) {
		for (var h : selfPlaced) h.accept(pos, state);
	}

	public void serverBlock(ClientLevel level, BlockPos pos, BlockState state) {
		for (var h : serverBlock) h.accept(level, pos, state);
	}

	public void itemSpawned(ItemEntity item) {
		for (var h : itemSpawned) h.accept(item);
	}

	public void itemPickedUp(ItemEntity item, int amount) {
		for (var h : itemPickedUp) h.accept(item, amount);
	}

	public void loveHearts(Entity entity) {
		for (var h : loveHearts) h.accept(entity);
	}

	public void systemMessage(String text) {
		for (var h : systemMessage) h.accept(text);
	}

	public void escapeEnded() {
		for (var h : escapeEnded) h.run();
	}
}
