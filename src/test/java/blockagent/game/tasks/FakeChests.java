package blockagent.game.tasks;

import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link FakeClient} 的箱子與熔爐：伺服器開畫面、容器點擊的預測與彈回、關畫面。時序的依據見 {@link FakeClient}。
 * 熔爐只有畫面與三格內容，不會自己燒(燃燒與進度由測試照原版的 {@code ContainerData} 四個值設定)。
 */
final class FakeChests {
	private final FakeClient c;

	private final Map<BlockPos, net.minecraft.world.SimpleContainer> chests = new HashMap<>();
	private final Map<BlockPos, FakeClient.Furnace> furnaces = new HashMap<>();
	private final List<Bounce> bounces = new ArrayList<>();
	private int menuId;

	/** 伺服器不接受的一下點擊：到客戶端的 tick，與把畫面改回點之前的樣子。 */
	private record Bounce(long arrives, Runnable restore) {}

	FakeChests(FakeClient c) {
		this.c = c;
	}

	/** 在這一格放一座熔爐(伺服器與客戶端看同一份內容)。對它按右鍵，伺服器收到時開原版的 {@code FurnaceMenu}；{@link FakeClient#refuse} 的打不開。 */
	public FakeClient.Furnace furnace(BlockPos pos) {
		c.block(pos, Blocks.FURNACE);
		FakeClient.Furnace furnace = new FakeClient.Furnace(new net.minecraft.world.SimpleContainer(3), new net.minecraft.world.inventory.SimpleContainerData(4));
		furnaces.put(pos.immutable(), furnace);
		return furnace;
	}

	/** 在這一格放一個箱子，回傳它的 27 格內容(伺服器與客戶端看同一份)。對它按右鍵，伺服器收到時開畫面；{@link FakeClient#refuse} 的箱子打不開。 */
	public net.minecraft.world.SimpleContainer chest(BlockPos pos) {
		c.block(pos, Blocks.CHEST);
		net.minecraft.world.SimpleContainer contents = new net.minecraft.world.SimpleContainer(27);
		chests.put(pos.immutable(), contents);
		return contents;
	}

	boolean has(BlockPos pos) {
		return chests.containsKey(pos) || furnaces.containsKey(pos);
	}

	/** 被伺服器彈回的點擊到了。同一 tick 的幾下各存了一份點之前的樣子：倒著套用，最後留下的是最早那一份(伺服器的樣子)。 */
	void tick() {
		for (Bounce bounce : List.copyOf(bounces).reversed()) {
			if (bounce.arrives() > c.harness.tick) continue;
			bounces.remove(bounce);
			bounce.restore().run();
		}
	}

	/** 伺服器開箱子或熔爐：開畫面與內容同一個 tick 到客戶端。 */
	void open(BlockPos pos) {
		FakeClient.Furnace furnace = furnaces.get(pos);
		net.minecraft.world.inventory.AbstractContainerMenu menu = furnace != null
			? new net.minecraft.world.inventory.FurnaceMenu(++menuId, c.inventory, furnace.slots(), furnace.data())
			: net.minecraft.world.inventory.ChestMenu.threeRows(++menuId, c.inventory, chests.get(pos));
		// 內容封包帶的狀態編號(ClientboundContainerSetContentPacket)：不是 0 才代表內容到了
		List<ItemStack> items = new ArrayList<>();
		for (var each : menu.slots) items.add(each.getItem());
		menu.initializeContents(1, items, ItemStack.EMPTY);
		c.player.containerMenu = menu;
	}

	/**
	 * 點容器的一格：照原版在客戶端先套用({@code MultiPlayerGameMode.handleContainerInput} 呼叫 {@code menu.clicked})。
	 * 設了 {@link FakeClient#bounceClicks} 時伺服器不接受，{@link FakeClient#serverDelay} tick 後把箱子、背包與游標改回點之前的樣子。
	 */
	void click(int slot, int button, net.minecraft.world.inventory.ContainerInput type) {
		var menu = c.player.containerMenu;
		c.sent.add("t" + c.harness.tick + " click slot " + slot + " button " + button + " " + type);
		if (c.bounceClicks) {
			List<ItemStack> before = new ArrayList<>();
			for (var each : menu.slots) before.add(each.getItem().copy());
			ItemStack carried = menu.getCarried().copy();
			bounces.add(new Bounce(c.harness.tick + c.serverDelay, () -> {
				// 伺服器重送整個畫面的內容，狀態編號跟著換(ClientboundContainerSetContentPacket)
				menu.initializeContents(menu.getStateId() + 1, before.stream().map(ItemStack::copy).toList(), carried.copy());
			}));
		}
		menu.clicked(slot, button, type, c.player);
	}

	void close() {
		c.sent.add("t" + c.harness.tick + " close");
		c.player.containerMenu.removed(c.player);
		c.player.containerMenu = c.player.inventoryMenu;
	}
}
