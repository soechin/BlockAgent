package blockagent.game.tasks;

import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractCraftingMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link FakeClient} 的箱子、熔爐與合成格：伺服器開畫面、容器點擊的預測與彈回、關畫面。時序的依據見 {@link FakeClient}。
 * 熔爐只有畫面與三格內容，不會自己燒(燃燒與進度由測試照原版的 {@code ContainerData} 四個值設定)。
 * 合成格(工作台與背包的 2×2)的產物格只有伺服器會算(原版 {@code CraftingMenu.slotsChanged} 與 {@code InventoryMenu.slotsChanged}
 * 只在伺服器端呼叫 {@code slotChangedCraftingGrid})：點擊到了伺服器，才照測試給的原版配方({@link #recipes})比對、回送產物格。
 */
final class FakeChests {
	private final FakeClient c;

	private final Map<BlockPos, net.minecraft.world.SimpleContainer> chests = new HashMap<>();
	private final Map<BlockPos, FakeClient.Furnace> furnaces = new HashMap<>();
	private final Set<BlockPos> tables = new HashSet<>();
	private final List<Bounce> bounces = new ArrayList<>();
	private final List<Craft> crafts = new ArrayList<>();
	/** 伺服器認得的合成配方(原版的配方物件，由測試給)。 */
	final List<CraftingRecipe> recipes = new ArrayList<>();
	private int menuId;

	/** 伺服器改回或補送的東西：到客戶端的 tick，與到了以後怎麼改(被拒絕的點擊改回點之前的樣子、關工作台時放回背包的材料)。 */
	private record Bounce(long arrives, Runnable restore) {}

	/** 合成畫面上的一下點擊到了伺服器的時刻；Shift 點產物格時記下客戶端拿走的產物，伺服器照它繼續做。 */
	private record Craft(long arrives, AbstractCraftingMenu menu, boolean quickCraft, ItemStack taken) {}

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

	/** 在這一格放一張工作台。對它按右鍵，伺服器收到時開原版的 {@code CraftingMenu}；{@link FakeClient#refuse} 的打不開。 */
	void craftingTable(BlockPos pos) {
		c.block(pos, Blocks.CRAFTING_TABLE);
		tables.add(pos.immutable());
	}

	boolean has(BlockPos pos) {
		return chests.containsKey(pos) || furnaces.containsKey(pos) || tables.contains(pos);
	}

	/** 被伺服器彈回的點擊到了。同一 tick 的幾下各存了一份點之前的樣子：倒著套用，最後留下的是最早那一份(伺服器的樣子)。 */
	void tick() {
		for (Bounce bounce : List.copyOf(bounces).reversed()) {
			if (bounce.arrives() > c.harness.tick) continue;
			bounces.remove(bounce);
			bounce.restore().run();
		}
		for (Craft craft : List.copyOf(crafts)) {
			if (craft.arrives() > c.harness.tick) continue;
			crafts.remove(craft);
			serverCrafts(craft);
		}
	}

	/**
	 * 伺服器處理合成畫面上的一下點擊：Shift 點產物格時照原版 {@code AbstractContainerMenu.doClick} 的 QUICK_MOVE 迴圈，
	 * 產物格重算後還是同一種就繼續取(客戶端預測時產物格已經空了，只拿得到一份)；最後回送重算的產物格，狀態編號跟著換
	 * ({@code ClientboundContainerSetSlotPacket})。畫面已經不是這一個(關掉或換了)就不回送。
	 */
	private void serverCrafts(Craft craft) {
		AbstractCraftingMenu menu = craft.menu();
		if (c.player.containerMenu != menu) return;
		if (craft.quickCraft() && !craft.taken().isEmpty()) {
			for (int guard = 0; guard < 64; guard++) {
				ItemStack result = assemble(menu);
				if (result.isEmpty() || !ItemStack.isSameItem(result, craft.taken())) break;
				menu.getResultSlot().set(result);
				if (menu.quickMoveStack(c.player, menu.getResultSlot().index).isEmpty()) break;
			}
		}
		menu.getResultSlot().set(assemble(menu));
		menu.incrementStateId();
	}

	/** 伺服器照合成格現在的內容比對配方(原版 {@code CraftingRecipe.matches}、{@code assemble})，沒有相符的回傳空。 */
	private ItemStack assemble(AbstractCraftingMenu menu) {
		List<ItemStack> grid = menu.getInputGridSlots().stream().map(net.minecraft.world.inventory.Slot::getItem).toList();
		CraftingInput input = CraftingInput.of(menu.getGridWidth(), menu.getGridHeight(), grid);
		for (CraftingRecipe recipe : recipes) {
			if (recipe.matches(input, c.level)) return recipe.assemble(input);
		}
		return ItemStack.EMPTY;
	}

	/** 伺服器開箱子或熔爐：開畫面與內容同一個 tick 到客戶端。 */
	void open(BlockPos pos) {
		FakeClient.Furnace furnace = furnaces.get(pos);
		AbstractContainerMenu menu = tables.contains(pos) ? new CraftingMenu(++menuId, c.inventory)
			: furnace != null ? new net.minecraft.world.inventory.FurnaceMenu(++menuId, c.inventory, furnace.slots(), furnace.data())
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
		ItemStack taken = slot == 0 && menu instanceof AbstractCraftingMenu ? menu.getSlot(0).getItem().copy() : ItemStack.EMPTY;
		menu.clicked(slot, button, type, c.player);
		if (menu instanceof AbstractCraftingMenu crafting && !c.bounceClicks) {
			crafts.add(new Craft(c.harness.tick + c.serverDelay, crafting, slot == 0 && type == ContainerInput.QUICK_MOVE, taken));
		}
	}

	/**
	 * 關畫面。工作台合成格裡剩下的東西由伺服器放回背包(原版 {@code CraftingMenu.removed} 的 {@code clearContainer} 只在伺服器端做；背包滿了丟在地上的那部分沒做)，
	 * {@link FakeClient#serverDelay} tick 後才到客戶端。
	 */
	void close() {
		c.sent.add("t" + c.harness.tick + " close");
		AbstractContainerMenu menu = c.player.containerMenu;
		if (menu instanceof CraftingMenu table) {
			List<ItemStack> left = table.getInputGridSlots().stream().map(s -> s.getItem().copy()).filter(s -> !s.isEmpty()).toList();
			table.getInputGridSlots().forEach(s -> s.set(ItemStack.EMPTY));
			if (!left.isEmpty()) bounces.add(new Bounce(c.harness.tick + c.serverDelay, () -> left.forEach(c.inventory::add)));
		}
		menu.removed(c.player);
		c.player.containerMenu = c.player.inventoryMenu;
	}
}
