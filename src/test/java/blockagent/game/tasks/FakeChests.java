package blockagent.game.tasks;

import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractCraftingMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * {@link FakeClient} 的容器與工作站：伺服器開畫面、容器點擊的預測與彈回、關畫面。時序的依據見 {@link FakeClient}。
 * 熔爐只有畫面與三格內容，不會自己燒(燃燒與進度由測試照原版的 {@code ContainerData} 四個值設定)。
 * 有些畫面的產物格只有伺服器會算(合成格：原版 {@code CraftingMenu.slotsChanged} 與 {@code InventoryMenu.slotsChanged}
 * 只在伺服器端呼叫 {@code slotChangedCraftingGrid}；切石機與鍛造台：客戶端沒有配方本體)：點擊到了伺服器，
 * 才照測試給的原版配方算、回送產物格(見 {@link ServerResult})。附魔台的選項與附魔也只在伺服器做，點擊與按鈕到了伺服器才跑原版的程式(見 {@link #enchantOnServer})。
 */
final class FakeChests {
	private final FakeClient c;

	/** 按右鍵會開畫面的方塊：位置 → 伺服器開的畫面。 */
	private final Map<BlockPos, Station> stations = new HashMap<>();
	/** 開著的畫面關上時伺服器退回背包的格子(工作台、砂輪、鐵砧這類材料格不存在方塊裡的)。 */
	private int[] returnedOnClose = new int[0];
	/** 開著的畫面裡伺服器才算得出的產物格(沒有則 null)。 */
	private ServerResult openResult;
	/** 開著的畫面裡點擊或按鈕到了伺服器時還要做的事(沒有則 null)。 */
	private ServerHook openHook;
	private final List<Bounce> bounces = new ArrayList<>();
	private final List<Arrival> arrivals = new ArrayList<>();
	/** 伺服器認得的合成配方(原版的配方物件，由測試給)。 */
	final List<CraftingRecipe> recipes = new ArrayList<>();
	/** 伺服器認得的切石配方(原版的配方物件，由測試給；客戶端的選項清單照同樣的順序，見 {@link FakeClient#knows})。 */
	final List<net.minecraft.world.item.crafting.StonecutterRecipe> cuts = new ArrayList<>();
	/** 伺服器認得的釀造配方(原版的配方物件，由測試給)與放著的釀造台(每個 tick 在伺服器那側跑)。 */
	final List<net.minecraft.world.item.crafting.BrewingRecipe> brewing = new ArrayList<>();
	private final List<FakeBrewing> stands = new ArrayList<>();
	/** 伺服器認得的鍛造配方(原版的配方物件，由測試給)。 */
	final List<net.minecraft.world.item.crafting.SmithingRecipe> smithing = new ArrayList<>();
	/** 鍛造台的產物格：第 3 格照樣板、底材、材料三格比對 {@link #smithing}(原版 {@code SmithingMenu.createResult} 只在伺服器端查配方)。 */
	final ServerResult smithingResult = new ServerResult(3, this::smith);
	/** 工作台與背包 2×2 合成格的產物格：第 0 格照 {@link #recipes} 算。 */
	final ServerResult crafting = new ServerResult(0, m -> assemble((AbstractCraftingMenu) m));
	/**
	 * 切石機的產物格：第 1 格。伺服器照材料挑出可切的配方(與客戶端清單同順序)，取選中的那一個
	 * (原版 {@code StonecutterMenu.setupResultSlot}；客戶端的選項沒有配方本體，算不出產物)。
	 */
	final ServerResult stonecutting = new ServerResult(1, m -> {
		var menu = (net.minecraft.world.inventory.StonecutterMenu) m;
		ItemStack input = menu.getSlot(0).getItem();
		var options = cuts.stream().filter(r -> r.input().test(input)).toList();
		int index = menu.getSelectedRecipeIndex();
		if (index < 0 || index >= options.size()) return ItemStack.EMPTY;
		return options.get(index).assemble(new net.minecraft.world.item.crafting.SingleRecipeInput(input));
	});
	private int menuId;

	/** 伺服器改回或補送的東西：到客戶端的 tick，與到了以後怎麼改(被拒絕的點擊改回點之前的樣子、關工作台時放回背包的材料)。 */
	private record Bounce(long arrives, Runnable restore) {}

	/** 伺服器開的原版畫面(參數是畫面編號)、伺服器才算得出的產物格與點擊到了伺服器時要做的事(沒有則 null)，與關畫面時退回背包的格子。 */
	private record Station(IntFunction<AbstractContainerMenu> menu, ServerResult result, ServerHook hook, int[] returned) {}

	/** 畫面上只在伺服器做的事：一下點擊(按鈕編號是 -1)或按鈕到了伺服器時做。 */
	interface ServerHook {
		void arrived(AbstractContainerMenu menu, int button);
	}

	/** 只有伺服器算得出的產物格：第幾格，與伺服器照畫面現在的內容算出的產物(算不出來是空)。 */
	record ServerResult(int slot, java.util.function.Function<AbstractContainerMenu, ItemStack> compute) {}

	/** 一下點擊或按鈕到了伺服器的時刻，與伺服器在那時做的事。 */
	private record Arrival(long arrives, Runnable server) {}

	FakeChests(FakeClient c) {
		this.c = c;
	}

	/** 在這一格放一座熔爐(伺服器與客戶端看同一份內容)。對它按右鍵，伺服器收到時開原版的 {@code FurnaceMenu}；{@link FakeClient#refuse} 的打不開。 */
	public FakeClient.Furnace furnace(BlockPos pos) {
		FakeClient.Furnace furnace = new FakeClient.Furnace(new net.minecraft.world.SimpleContainer(3), new net.minecraft.world.inventory.SimpleContainerData(4));
		station(pos, Blocks.FURNACE, id -> new net.minecraft.world.inventory.FurnaceMenu(id, c.inventory, furnace.slots(), furnace.data()));
		return furnace;
	}

	/** 在這一格放一個箱子，回傳它的 27 格內容(伺服器與客戶端看同一份)。對它按右鍵，伺服器收到時開畫面；{@link FakeClient#refuse} 的箱子打不開。 */
	public net.minecraft.world.SimpleContainer chest(BlockPos pos) {
		net.minecraft.world.SimpleContainer contents = new net.minecraft.world.SimpleContainer(27);
		station(pos, Blocks.CHEST, id -> net.minecraft.world.inventory.ChestMenu.threeRows(id, c.inventory, contents));
		return contents;
	}

	/**
	 * 在這一格放一個按右鍵會開畫面的方塊，伺服器收到右鍵時開 {@code menu} 給的原版畫面；{@link FakeClient#refuse} 的打不開。
	 * 例如工作台開 {@code CraftingMenu}、砂輪開 {@code GrindstoneMenu}：這些畫面的位置存取是空的({@code ContainerLevelAccess.NULL})，
	 * 跟客戶端自己建的一樣，只在伺服器端做的事由這裡補：合成格的產物，與關畫面時把 {@code returned} 這幾格退回背包
	 * (原版各畫面的 {@code removed} 透過位置存取呼叫 {@code clearContainer}，只在伺服器端做)。
	 */
	void station(BlockPos pos, net.minecraft.world.level.block.Block block, IntFunction<AbstractContainerMenu> menu, int... returned) {
		station(pos, block, menu, null, null, returned);
	}

	/** 同 {@link #station(BlockPos, net.minecraft.world.level.block.Block, IntFunction, int...)}，產物格由伺服器照 {@code result} 算。 */
	void station(BlockPos pos, net.minecraft.world.level.block.Block block, IntFunction<AbstractContainerMenu> menu, ServerResult result, int... returned) {
		station(pos, block, menu, result, null, returned);
	}

	/** 同 {@link #station(BlockPos, net.minecraft.world.level.block.Block, IntFunction, int...)}，點擊與按鈕到了伺服器時再做 {@code hook}。 */
	void station(BlockPos pos, net.minecraft.world.level.block.Block block, IntFunction<AbstractContainerMenu> menu, ServerHook hook, int... returned) {
		station(pos, block, menu, null, hook, returned);
	}

	private void station(BlockPos pos, net.minecraft.world.level.block.Block block, IntFunction<AbstractContainerMenu> menu, ServerResult result,
		ServerHook hook, int... returned) {
		c.block(pos, block);
		stations.put(pos.immutable(), new Station(menu, result, hook, returned));
	}

	/**
	 * 附魔台的點擊或按鈕到了伺服器：畫面的位置存取暫時換成伺服器世界的這一格，跑原版的程式
	 * (點擊：{@code slotsChanged} 照書櫃與種子算三個選項；按鈕：{@code clickMenuButton} 檢查青金石與等級、附魔、扣等級與青金石)。
	 * 畫面已經不是這一個就不做。
	 */
	void enchantOnServer(BlockPos pos, AbstractContainerMenu m, int button) {
		if (c.player.containerMenu != m) return;
		var menu = (net.minecraft.world.inventory.EnchantmentMenu) m;
		Blank.set(net.minecraft.world.inventory.EnchantmentMenu.class, menu, "access",
			net.minecraft.world.inventory.ContainerLevelAccess.create(c.blocks.serverLevel, pos));
		try {
			if (button < 0) menu.slotsChanged(menu.getSlot(0).container);
			else menu.clickMenuButton(c.player, button);
		} finally {
			Blank.set(net.minecraft.world.inventory.EnchantmentMenu.class, menu, "access", net.minecraft.world.inventory.ContainerLevelAccess.NULL);
		}
	}


	/** 在這一格放一座釀造台(見 {@link FakeBrewing})，回傳它的五格內容。 */
	net.minecraft.world.SimpleContainer brewingStand(BlockPos pos) {
		FakeBrewing stand = new FakeBrewing(brewing);
		stands.add(stand);
		station(pos, Blocks.BREWING_STAND, id -> new net.minecraft.world.inventory.BrewingStandMenu(id, c.inventory, stand.slots, stand.data));
		return stand.slots;
	}

	boolean has(BlockPos pos) {
		return stations.containsKey(pos);
	}

	/** 被伺服器彈回的點擊到了。同一 tick 的幾下各存了一份點之前的樣子：倒著套用，最後留下的是最早那一份(伺服器的樣子)。 */
	void tick() {
		stands.forEach(FakeBrewing::tick);
		for (Bounce bounce : List.copyOf(bounces).reversed()) {
			if (bounce.arrives() > c.harness.tick) continue;
			bounces.remove(bounce);
			bounce.restore().run();
		}
		for (Arrival arrival : List.copyOf(arrivals)) {
			if (arrival.arrives() > c.harness.tick) continue;
			arrivals.remove(arrival);
			arrival.server().run();
		}
	}

	/**
	 * 伺服器處理產物格只有它算得出的畫面上的一下點擊：Shift 點產物格時照原版 {@code AbstractContainerMenu.doClick} 的 QUICK_MOVE 迴圈，
	 * 產物格重算後還是同一種就繼續取(客戶端預測時產物格已經空了，只拿得到一份)；最後回送重算的產物格，狀態編號跟著換
	 * ({@code ClientboundContainerSetSlotPacket})。畫面已經不是這一個(關掉或換了)就不回送。
	 */
	private void serverResult(AbstractContainerMenu menu, ServerResult result, boolean quickTake, ItemStack taken) {
		if (c.player.containerMenu != menu) return;
		var slot = menu.getSlot(result.slot());
		if (quickTake && !taken.isEmpty()) {
			for (int guard = 0; guard < 64; guard++) {
				ItemStack made = result.compute().apply(menu);
				if (made.isEmpty() || !ItemStack.isSameItem(made, taken)) break;
				slot.set(made);
				if (menu.quickMoveStack(c.player, slot.index).isEmpty()) break;
			}
		}
		slot.set(result.compute().apply(menu));
		menu.incrementStateId();
	}

	private ItemStack smith(AbstractContainerMenu m) {
		var input = new net.minecraft.world.item.crafting.SmithingRecipeInput(m.getSlot(0).getItem(), m.getSlot(1).getItem(), m.getSlot(2).getItem());
		for (var recipe : smithing) {
			if (recipe.matches(input, c.level)) return recipe.assemble(input);
		}
		return ItemStack.EMPTY;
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

	/** 伺服器開畫面：開畫面與內容同一個 tick 到客戶端。 */
	void open(BlockPos pos) {
		Station station = stations.get(pos);
		AbstractContainerMenu menu = station.menu().apply(++menuId);
		returnedOnClose = station.returned();
		openResult = station.result();
		openHook = station.hook();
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
		ServerResult result = menu == c.player.inventoryMenu ? crafting : openResult;
		ItemStack taken = result != null && slot == result.slot() ? menu.getSlot(slot).getItem().copy() : ItemStack.EMPTY;
		menu.clicked(slot, button, type, c.player);
		if (c.bounceClicks) return;
		if (result != null) {
			boolean quickTake = slot == result.slot() && type == ContainerInput.QUICK_MOVE;
			arrivals.add(new Arrival(c.harness.tick + c.serverDelay, () -> serverResult(menu, result, quickTake, taken)));
		}
		ServerHook hook = menu == c.player.inventoryMenu ? null : openHook;
		if (hook != null) arrivals.add(new Arrival(c.harness.tick + c.serverDelay, () -> hook.arrived(menu, -1)));
	}

	/**
	 * 按畫面上的按鈕(切石機選產物這類)：客戶端已經自己呼叫過 {@code clickMenuButton}，這裡只送出
	 * ({@code MultiPlayerGameMode.handleInventoryButtonClick})；產物格由伺服器算的畫面在送達時回送產物格。
	 */
	void button(int id) {
		c.sent.add("t" + c.harness.tick + " button " + id);
		AbstractContainerMenu menu = c.player.containerMenu;
		ServerResult result = openResult;
		ServerHook hook = openHook;
		if (result != null) arrivals.add(new Arrival(c.harness.tick + c.serverDelay, () -> serverResult(menu, result, false, ItemStack.EMPTY)));
		if (hook != null) arrivals.add(new Arrival(c.harness.tick + c.serverDelay, () -> hook.arrived(menu, id)));
	}

	/**
	 * 關畫面。材料格裡剩下的東西由伺服器放回背包(見 {@link #station}；背包滿了丟在地上的那部分沒做)，
	 * {@link FakeClient#serverDelay} tick 後才到客戶端。
	 */
	void close() {
		c.sent.add("t" + c.harness.tick + " close");
		AbstractContainerMenu menu = c.player.containerMenu;
		List<ItemStack> left = new ArrayList<>();
		for (int slot : returnedOnClose) {
			ItemStack item = menu.getSlot(slot).getItem();
			if (!item.isEmpty()) left.add(item.copy());
			menu.getSlot(slot).set(ItemStack.EMPTY);
		}
		returnedOnClose = new int[0];
		openResult = null;
		openHook = null;
		if (!left.isEmpty()) bounces.add(new Bounce(c.harness.tick + c.serverDelay, () -> left.forEach(c.inventory::add)));
		menu.removed(c.player);
		c.player.containerMenu = c.player.inventoryMenu;
	}
}
