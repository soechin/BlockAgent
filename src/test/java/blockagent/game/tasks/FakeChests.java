package blockagent.game.tasks;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.network.HashedPatchMap;
import net.minecraft.network.HashedStack;
import net.minecraft.world.Container;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractCraftingMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.ContainerSynchronizer;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.RemoteSlot;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static blockagent.game.tasks.Blank.get;
import static blockagent.game.tasks.Blank.set;

/**
 * {@link FakeClient} 的容器與工作站。客戶端與伺服器各有自己的畫面物件，伺服器另有一份玩家背包，照原版的封包往來(javap 26.3)：
 * <ul>
 * <li>開畫面：伺服器收到右鍵時，已開著別的畫面就先關掉並通知客戶端({@code ServerPlayer.openMenu} 呼叫 {@code closeContainer})，
 *     編號照 {@code nextContainerCounter} 輪 1–100；客戶端照畫面種類自己建一個({@code MenuType.create}，跟 {@code ClientboundOpenScreenPacket} 一樣)，
 *     內容由伺服器的 {@code setSynchronizer} 整包送來，狀態編號跟著換。</li>
 * <li>點擊：客戶端先套用({@code MultiPlayerGameMode.handleContainerInput})，送出點之前的狀態編號、變了的格子與游標；
 *     {@link FakeClient#serverDelay} tick 後伺服器照 {@code ServerGamePacketListenerImpl.handleContainerClick} 處理：
 *     畫面編號不同就不理，狀態編號跟伺服器的不同就在套用後整包重送({@code broadcastFullState})，否則只送和客戶端不同的格子。
 *     伺服器送的每一格({@code ClientboundContainerSetSlotPacket})與整包都讓狀態編號加一，同一個 tick 到客戶端。</li>
 * <li>按鈕：照 {@code handleContainerButtonClick}，伺服器的 {@code clickMenuButton} 回 true 才送出不同的格子。</li>
 * <li>每個 tick 伺服器把開著的畫面和客戶端不同的格子與數值送過去({@code ServerPlayer.tick} 的 {@code broadcastChanges})；
 *     畫面已經不能用了({@code stillValid}：例如工作台被挖掉)就關掉並通知客戶端。</li>
 * <li>關畫面：客戶端立刻回到背包畫面；伺服器收到時照 {@code doCloseContainer} 關掉它開著的畫面(不比對編號)，背包畫面接手遠端狀態
 *     ({@code transferState})。原版的 {@code removed} 與 {@code clearContainer} 只對 {@code ServerPlayer} 把游標上的東西與材料格放回背包，
 *     這裡照它們的 {@code dropOrPlaceInInventory} 補做({@code placeItemBackInInventory}，放不下的由 {@link FakePlayer#drop} 丟在腳下)。</li>
 * </ul>
 * 伺服器的背包只在需要時存在：伺服器開畫面或客戶端點背包畫面時從客戶端的背包複製一份，關回背包畫面、沒有東西在路上、
 * 合成格與游標空了、兩邊背包一樣時丟掉。期間測試的 {@link FakeClient#give}、{@link FakeClient#receive} 兩邊都改。
 * 伺服器的操作在 {@link #onServer} 裡跑：玩家的背包、裝備、畫面與經驗暫時換成伺服器那份，經驗變了就同步回客戶端({@code ClientboundSetExperiencePacket})。
 * <p>
 * 只在伺服器做的事照原版放在伺服器的畫面上：合成格的產物照測試給的原版配方算，每次合成格變了就回送產物格、狀態編號加一
 * ({@code CraftingMenu.slotChangedCraftingGrid}，不管產物有沒有變)；切石機與鍛造台的產物在點擊或按鈕到了伺服器才算
 * (客戶端沒有配方本體)，和客戶端不同才送；附魔台與工作台的位置存取是伺服器世界的那一格，附魔的選項與附魔照原版程式跑。
 * <p>
 * <b>沒有的</b>(都不影響現有案例的結果)：伺服器重送整包以外的拒絕方式；Shift 取產物時切石機與鍛造台照原版的 QUICK_MOVE 迴圈由這裡接著做
 * (伺服器的畫面查不到配方本體)；關畫面時背包放不下而丟出的東西落在腳下、照一般掉落物的拾取延遲，不是原版往前丟、40 tick；
 * 背包以外的玩家狀態只同步經驗；砂輪、鐵砧、熔爐、釀造台、箱子、書台、切石機與鍛造台的位置存取是空的，方塊不見了畫面也不會關。
 */
final class FakeChests {
	/** 客戶端與伺服器比對格子內容用的雜湊(原版兩邊用同一套元件雜湊；這裡兩邊同一個程式，直接用元件的 {@code hashCode})。 */
	private static final HashedPatchMap.HashGenerator HASH = component -> component.hashCode();
	/** 背包畫面關上時伺服器退回背包的 2×2 合成格。 */
	private static final int[] INVENTORY_GRID = {1, 2, 3, 4};

	private final FakeClient c;

	/** 按右鍵會開畫面的方塊：位置 → 伺服器開的畫面。 */
	private final Map<BlockPos, Station> stations = new HashMap<>();
	private final List<Arrival> arrivals = new ArrayList<>();
	/** 伺服器那側的背包與畫面(見類別說明)，沒有則 null。 */
	private Server server;
	/** {@link #onServer} 期間客戶端的背包畫面與開著的畫面(玩家身上換成了伺服器那份)，不在其中時是 null。 */
	private InventoryMenu clientInventory;
	private AbstractContainerMenu clientOpen;
	/** 伺服器的畫面編號計數(原版 {@code ServerPlayer.containerCounter})。 */
	private int menuId;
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

	/** 伺服器開的原版畫面：參數是畫面編號與伺服器那份背包。 */
	interface MenuFactory {
		AbstractContainerMenu create(int id, Inventory inventory);
	}

	/** 伺服器開的畫面、伺服器才算得出的產物格(沒有則 null)，與關畫面時退回背包的格子。 */
	private record Station(MenuFactory menu, ServerResult result, int[] returned) {}

	/** 只有伺服器算得出、點擊或按鈕到了才算的產物格：第幾格，與伺服器照畫面現在的內容算出的產物(算不出來是空)。 */
	record ServerResult(int slot, java.util.function.Function<AbstractContainerMenu, ItemStack> compute) {}

	/** 一個封包到了伺服器的時刻，與伺服器在那時做的事。 */
	private record Arrival(long arrives, Runnable server) {}

	/** 伺服器那側的玩家：背包、裝備、背包畫面、開著的畫面與它的站台、經驗。 */
	private final class Server {
		final net.minecraft.world.entity.player.PlayerEquipment equipment = new net.minecraft.world.entity.player.PlayerEquipment(c.player);
		final Inventory inventory = new Inventory(c.player, equipment);
		final InventoryMenu inventoryMenu;
		AbstractContainerMenu menu;
		Station station;
		int level;
		float progress;
		int total;

		Server() {
			for (int i = 0; i < inventory.getContainerSize(); i++) inventory.setItem(i, c.inventory.getItem(i).copy());
			inventory.setSelectedSlot(c.inventory.getSelectedSlot());
			level = c.player.experienceLevel;
			progress = c.player.experienceProgress;
			total = c.player.totalExperience;
			inventoryMenu = new InventoryMenu(inventory, true, c.player) {
				@Override
				public void slotsChanged(Container changed) {
					craftResult(this);
				}
			};
			// 背包畫面的合成格(開場佈置留在客戶端的)伺服器也有一份
			var grid = c.player.inventoryMenu.getCraftSlots();
			for (int i = 0; i < grid.getContainerSize(); i++) inventoryMenu.getCraftSlots().setItem(i, grid.getItem(i).copy());
			// 伺服器的背包畫面早在進遊戲時就同步過了：裝上同步器但不重送，狀態編號接著客戶端的
			Sync sync = new Sync();
			sync.mute = true;
			inventoryMenu.setSynchronizer(sync);
			sync.mute = false;
			set(AbstractContainerMenu.class, inventoryMenu, "stateId", c.player.inventoryMenu.getStateId());
			menu = inventoryMenu;
		}
	}

	/**
	 * 伺服器的畫面送給客戶端的東西(原版 {@code ServerPlayer} 的 {@code containerSynchronizer})，同一個 tick 到。
	 * 客戶端照 {@code ClientPacketListener}：編號 0 給背包畫面，其餘要跟開著的畫面同一個編號才收；游標給開著的畫面。
	 */
	private final class Sync implements ContainerSynchronizer {
		boolean mute;

		@Override
		public void sendInitialData(AbstractContainerMenu menu, List<ItemStack> items, ItemStack carried, int[] data) {
			if (mute) return;
			int state = menu.incrementStateId();
			List<ItemStack> copies = items.stream().map(ItemStack::copy).toList();
			ItemStack held = carried.copy();
			AbstractContainerMenu mine = clientMenu(menu.containerId);
			if (mine != null) mine.initializeContents(state, copies, held);
			for (int i = 0; i < data.length; i++) sendDataChange(menu, i, data[i]);
		}

		@Override
		public void sendSlotChange(AbstractContainerMenu menu, int slot, ItemStack item) {
			int state = menu.incrementStateId();
			AbstractContainerMenu mine = clientMenu(menu.containerId);
			if (mine != null) mine.setItem(slot, state, item.copy());
		}

		@Override
		public void sendCarriedChange(AbstractContainerMenu menu, ItemStack item) {
			clientOpen().setCarried(item.copy());
		}

		@Override
		public void sendDataChange(AbstractContainerMenu menu, int index, int value) {
			AbstractContainerMenu mine = clientOpen();
			if (mine.containerId == menu.containerId) mine.setData(index, value);
		}

		@Override
		public RemoteSlot createSlot() {
			return new RemoteSlot.Synchronized(HASH);
		}
	}

	FakeChests(FakeClient c) {
		this.c = c;
	}

	/** 在這一格放一座熔爐(伺服器那份內容)。對它按右鍵，伺服器收到時開原版的 {@code FurnaceMenu}；{@link FakeClient#refuse} 的打不開。 */
	public FakeClient.Furnace furnace(BlockPos pos) {
		FakeClient.Furnace furnace = new FakeClient.Furnace(new net.minecraft.world.SimpleContainer(3), new net.minecraft.world.inventory.SimpleContainerData(4));
		station(pos, Blocks.FURNACE, (id, inventory) -> new net.minecraft.world.inventory.FurnaceMenu(id, inventory, furnace.slots(), furnace.data()));
		return furnace;
	}

	/** 在這一格放一個箱子，回傳它的 27 格內容(伺服器那份)。對它按右鍵，伺服器收到時開畫面；{@link FakeClient#refuse} 的箱子打不開。 */
	public net.minecraft.world.SimpleContainer chest(BlockPos pos) {
		net.minecraft.world.SimpleContainer contents = new net.minecraft.world.SimpleContainer(27);
		station(pos, Blocks.CHEST, (id, inventory) -> net.minecraft.world.inventory.ChestMenu.threeRows(id, inventory, contents));
		return contents;
	}

	/**
	 * 在這一格放一張工作台：伺服器的 {@code CraftingMenu} 位置存取是伺服器世界的這一格(離開或工作台不見了畫面就關)，
	 * 合成格一變就照 {@link #recipes} 算產物(見 {@link #craftResult})；關畫面時九格材料退回背包。
	 */
	void craftingTable(BlockPos pos) {
		station(pos, Blocks.CRAFTING_TABLE, (id, inventory) -> new net.minecraft.world.inventory.CraftingMenu(id, inventory, access(pos)) {
			@Override
			public void slotsChanged(Container changed) {
				craftResult(this);
			}
		}, null, 1, 2, 3, 4, 5, 6, 7, 8, 9);
	}

	/** 伺服器世界的這一格(原版 {@code ContainerLevelAccess.create})。 */
	ContainerLevelAccess access(BlockPos pos) {
		return ContainerLevelAccess.create(c.blocks.serverLevel, pos);
	}

	/**
	 * 在這一格放一個按右鍵會開畫面的方塊，伺服器收到右鍵時開 {@code menu} 給的原版畫面；{@link FakeClient#refuse} 的打不開。
	 * 關畫面時 {@code returned} 這幾格退回背包(原版各畫面的 {@code removed} 透過位置存取呼叫 {@code clearContainer}，只對 {@code ServerPlayer} 做)。
	 */
	void station(BlockPos pos, net.minecraft.world.level.block.Block block, MenuFactory menu, int... returned) {
		station(pos, block, menu, null, returned);
	}

	/** 同 {@link #station(BlockPos, net.minecraft.world.level.block.Block, MenuFactory, int...)}，產物格由伺服器照 {@code result} 算。 */
	void station(BlockPos pos, net.minecraft.world.level.block.Block block, MenuFactory menu, ServerResult result, int... returned) {
		c.block(pos, block);
		stations.put(pos.immutable(), new Station(menu, result, returned));
	}

	/** 在這一格放一座釀造台(見 {@link FakeBrewing})，回傳它的五格內容(伺服器那份)。 */
	net.minecraft.world.SimpleContainer brewingStand(BlockPos pos) {
		FakeBrewing stand = new FakeBrewing(brewing);
		stands.add(stand);
		station(pos, Blocks.BREWING_STAND, (id, inventory) -> new net.minecraft.world.inventory.BrewingStandMenu(id, inventory, stand.slots, stand.data));
		return stand.slots;
	}

	/** 伺服器那份背包裡有幾個這種東西；伺服器沒有另一份(兩邊已經一樣)時就是客戶端的數量。 */
	int serverCount(net.minecraft.world.item.Item item) {
		Inventory inventory = server == null ? c.inventory : server.inventory;
		int n = 0;
		for (int i = 0; i < inventory.getContainerSize(); i++) {
			if (inventory.getItem(i).is(item)) n += inventory.getItem(i).getCount();
		}
		return n;
	}

	boolean has(BlockPos pos) {
		return stations.containsKey(pos);
	}

	/** 測試改了玩家背包的這一格(伺服器同步背包)：伺服器那份也改。 */
	void gave(int slot) {
		if (server != null) server.inventory.setItem(slot, c.inventory.getItem(slot).copy());
	}

	/**
	 * 伺服器那側的一個 tick：釀造台照原版跑，開著的畫面不能用了就關掉並通知客戶端，否則送出和客戶端不同的格子與數值
	 * ({@code ServerPlayer.tick})；再處理到了的封包，最後看伺服器那份背包還要不要留著。
	 */
	void tick() {
		stands.forEach(FakeBrewing::tick);
		if (server != null) {
			AbstractContainerMenu menu = server.menu;
			boolean valid = onServer(() -> menu.stillValid(c.player));
			if (!valid) serverClose(true);
			else onServer(() -> {
				menu.broadcastChanges();
				return null;
			});
		}
		for (Arrival arrival : List.copyOf(arrivals)) {
			if (arrival.arrives() > c.harness.tick) continue;
			arrivals.remove(arrival);
			arrival.server().run();
		}
		if (server != null && settled()) server = null;
	}

	/** 伺服器那份背包可以丟掉了：關回背包畫面、沒有封包在路上、合成格與游標是空的、兩邊背包一樣。 */
	private boolean settled() {
		if (server.menu != server.inventoryMenu || !arrivals.isEmpty() || !server.menu.getCarried().isEmpty()) return false;
		for (int slot : INVENTORY_GRID) {
			if (server.menu.getSlot(slot).hasItem()) return false;
		}
		for (int i = 0; i < server.inventory.getContainerSize(); i++) {
			if (!ItemStack.matches(server.inventory.getItem(i), c.inventory.getItem(i))) return false;
		}
		return true;
	}

	private Server session() {
		if (server == null) server = new Server();
		return server;
	}

	/** 這個編號的客戶端畫面(原版 {@code ClientPacketListener}：0 是背包畫面，其餘要是開著的那一個)，沒有則 null。 */
	private AbstractContainerMenu clientMenu(int id) {
		if (id == 0) return clientInventory != null ? clientInventory : c.player.inventoryMenu;
		return clientOpen().containerId == id ? clientOpen() : null;
	}

	/** 客戶端開著的畫面。 */
	private AbstractContainerMenu clientOpen() {
		return clientOpen != null ? clientOpen : c.player.containerMenu;
	}

	/** 伺服器給玩家這麼多經驗(例如吸收了經驗球)，照 {@code ClientboundSetExperiencePacket} 同步給客戶端。 */
	void awardXp(int points) {
		if (server == null) {
			c.player.giveExperiencePoints(points);
			return;
		}
		onServer(() -> {
			c.player.giveExperiencePoints(points);
			return null;
		});
	}

	/**
	 * 在伺服器那側做一件事：玩家的背包、裝備、背包畫面、開著的畫面與經驗暫時換成伺服器那份；做完換回來，
	 * 伺服器的經驗變了就照 {@code ClientboundSetExperiencePacket} 同步給客戶端。
	 */
	private <T> T onServer(java.util.function.Supplier<T> action) {
		if (clientInventory != null) return action.get();
		FakePlayer p = (FakePlayer) c.player;
		Server s = server;
		Inventory items = p.items;
		Object equipment = get(LivingEntity.class, p, "equipment");
		InventoryMenu inventoryMenu = p.inventoryMenu;
		AbstractContainerMenu open = p.containerMenu;
		int level = p.experienceLevel;
		float progress = p.experienceProgress;
		int total = p.totalExperience;
		clientInventory = inventoryMenu;
		clientOpen = open;
		swap(p, s.inventory, s.equipment, s.inventoryMenu, s.menu);
		p.experienceLevel = s.level;
		p.experienceProgress = s.progress;
		p.totalExperience = s.total;
		try {
			return action.get();
		} finally {
			boolean xp = p.experienceLevel != s.level || p.experienceProgress != s.progress || p.totalExperience != s.total;
			s.level = p.experienceLevel;
			s.progress = p.experienceProgress;
			s.total = p.totalExperience;
			swap(p, items, equipment, inventoryMenu, open);
			clientInventory = null;
			clientOpen = null;
			if (xp) {
				p.experienceLevel = s.level;
				p.experienceProgress = s.progress;
				p.totalExperience = s.total;
			} else {
				p.experienceLevel = level;
				p.experienceProgress = progress;
				p.totalExperience = total;
			}
		}
	}

	private static void swap(FakePlayer p, Inventory items, Object equipment, InventoryMenu inventoryMenu, AbstractContainerMenu open) {
		p.items = items;
		set(Player.class, p, "inventory", items);
		set(LivingEntity.class, p, "equipment", equipment);
		set(Player.class, p, "inventoryMenu", inventoryMenu);
		p.containerMenu = open;
	}

	/** {@link FakeClient#serverDelay} tick 後伺服器處理這個封包。 */
	private void later(Runnable server) {
		arrivals.add(new Arrival(c.harness.tick + c.serverDelay, server));
	}

	/**
	 * 伺服器的合成格變了(原版 {@code CraftingMenu.slotChangedCraftingGrid}，{@code CraftingMenu} 與 {@code InventoryMenu} 的
	 * {@code slotsChanged} 只在伺服器端呼叫)：照 {@link #recipes} 算出產物放進產物格，記成客戶端已經有了，直接送給客戶端、狀態編號加一。
	 */
	private void craftResult(AbstractCraftingMenu menu) {
		ItemStack made = assemble(menu);
		menu.getSlot(0).container.setItem(0, made);
		menu.setRemoteSlot(0, made);
		new Sync().sendSlotChange(menu, 0, made);
	}

	/** 伺服器照合成格現在的內容比對配方(原版 {@code CraftingRecipe.matches}、{@code assemble})，沒有相符的回傳空。 */
	private ItemStack assemble(AbstractCraftingMenu menu) {
		List<ItemStack> grid = menu.getInputGridSlots().stream().map(Slot::getItem).toList();
		CraftingInput input = CraftingInput.of(menu.getGridWidth(), menu.getGridHeight(), grid);
		for (CraftingRecipe recipe : recipes) {
			if (recipe.matches(input, c.level)) return recipe.assemble(input);
		}
		return ItemStack.EMPTY;
	}

	private ItemStack smith(AbstractContainerMenu m) {
		var input = new net.minecraft.world.item.crafting.SmithingRecipeInput(m.getSlot(0).getItem(), m.getSlot(1).getItem(), m.getSlot(2).getItem());
		for (var recipe : smithing) {
			if (recipe.matches(input, c.level)) return recipe.assemble(input);
		}
		return ItemStack.EMPTY;
	}

	/**
	 * 伺服器收到右鍵開畫面(原版 {@code ServerPlayer.openMenu})：開著別的就先關掉並通知客戶端，客戶端照畫面種類建自己的一份，
	 * 伺服器裝上同步器時整包送過去(狀態編號從 0 換成 1)。
	 */
	void open(BlockPos pos) {
		Station station = stations.get(pos);
		Server s = session();
		if (s.menu != s.inventoryMenu) serverClose(true);
		menuId = menuId % 100 + 1;
		int id = menuId;
		AbstractContainerMenu menu = onServer(() -> station.menu().create(id, s.inventory));
		s.menu = menu;
		s.station = station;
		c.player.containerMenu = menu.getType().create(id, c.inventory);
		menu.setSynchronizer(new Sync());
	}

	/**
	 * 點畫面的一格：照原版在客戶端先套用({@code MultiPlayerGameMode.handleContainerInput} 呼叫 {@code menu.clicked})，
	 * 記下點之前的狀態編號、變了的格子與游標送出。設了 {@link FakeClient#bounceClicks} 時伺服器不套用，照樣整包重送。
	 */
	void click(int slot, int button, ContainerInput type) {
		AbstractContainerMenu menu = c.player.containerMenu;
		c.sent.add("t" + c.harness.tick + " click slot " + slot + " button " + button + " " + type);
		session();
		List<ItemStack> before = new ArrayList<>();
		for (Slot each : menu.slots) before.add(each.getItem().copy());
		menu.clicked(slot, button, type, c.player);
		Int2ObjectMap<HashedStack> changed = new Int2ObjectOpenHashMap<>();
		for (int i = 0; i < before.size(); i++) {
			ItemStack now = menu.getSlot(i).getItem();
			if (!ItemStack.matches(before.get(i), now)) changed.put(i, HashedStack.create(now, HASH));
		}
		HashedStack carried = HashedStack.create(menu.getCarried(), HASH);
		int id = menu.containerId;
		int state = menu.getStateId();
		boolean refused = c.bounceClicks;
		later(() -> serverClick(id, state, slot, button, type, changed, carried, refused));
	}

	/** 伺服器處理一下點擊(原版 {@code ServerGamePacketListenerImpl.handleContainerClick})。 */
	private void serverClick(int id, int state, int slot, int button, ContainerInput type, Int2ObjectMap<HashedStack> changed, HashedStack carried,
		boolean refused) {
		Server s = server;
		AbstractContainerMenu m = s.menu;
		if (m.containerId != id) return;
		onServer(() -> {
			if (!m.stillValid(c.player) || !m.isValidSlotIndex(slot)) return null;
			boolean full = state != m.getStateId();
			m.suppressRemoteUpdates();
			if (!refused) {
				ServerResult result = s.station == null ? null : s.station.result();
				ItemStack taken = result != null && slot == result.slot() ? m.getSlot(slot).getItem().copy() : ItemStack.EMPTY;
				m.clicked(slot, button, type, c.player);
				if (result != null) serverResult(m, result, slot == result.slot() && type == ContainerInput.QUICK_MOVE, taken);
			}
			changed.forEach(m::setRemoteSlotUnsafe);
			m.setRemoteCarried(carried);
			m.resumeRemoteUpdates();
			if (full || refused) m.broadcastFullState();
			else m.broadcastChanges();
			return null;
		});
	}

	/**
	 * 伺服器算切石機或鍛造台的產物格。Shift 點產物格時照原版 {@code AbstractContainerMenu.doClick} 的 QUICK_MOVE 迴圈，
	 * 產物格重算後還是同一種就繼續取(伺服器的畫面查不到配方本體，取完一份產物格就空了)。
	 */
	private void serverResult(AbstractContainerMenu menu, ServerResult result, boolean quickTake, ItemStack taken) {
		Slot slot = menu.getSlot(result.slot());
		if (quickTake && !taken.isEmpty()) {
			for (int guard = 0; guard < 64; guard++) {
				ItemStack made = result.compute().apply(menu);
				if (made.isEmpty() || !ItemStack.isSameItem(made, taken)) break;
				slot.set(made);
				if (menu.quickMoveStack(c.player, slot.index).isEmpty()) break;
			}
		}
		slot.set(result.compute().apply(menu));
	}

	/**
	 * 按畫面上的按鈕(切石機選產物這類)：客戶端已經自己呼叫過 {@code clickMenuButton}，這裡只送出
	 * ({@code MultiPlayerGameMode.handleInventoryButtonClick})；伺服器照 {@code handleContainerButtonClick} 處理。
	 */
	void button(int button) {
		c.sent.add("t" + c.harness.tick + " button " + button);
		int id = c.player.containerMenu.containerId;
		session();
		later(() -> {
			Server s = server;
			AbstractContainerMenu m = s.menu;
			if (m.containerId != id) return;
			onServer(() -> {
				if (!m.stillValid(c.player) || !m.clickMenuButton(c.player, button)) return null;
				ServerResult result = s.station == null ? null : s.station.result();
				if (result != null) serverResult(m, result, false, ItemStack.EMPTY);
				m.broadcastChanges();
				return null;
			});
		});
	}

	/** 鐵砧改名的封包：伺服器照 {@code handleRenameItem}，開著的是鐵砧而且還能用才改名(重算產物與花費，下一次同步送出)。 */
	void rename(String name) {
		if (server == null) return;
		later(() -> {
			AbstractContainerMenu m = server.menu;
			if (!(m instanceof net.minecraft.world.inventory.AnvilMenu anvil)) return;
			onServer(() -> anvil.stillValid(c.player) && anvil.setItemName(name));
		});
	}

	/** 關畫面({@code LocalPlayer.closeContainer})：客戶端立刻回到背包畫面，伺服器收到時關掉它開著的畫面。 */
	void close() {
		c.sent.add("t" + c.harness.tick + " close");
		AbstractContainerMenu menu = c.player.containerMenu;
		menu.removed(c.player);
		c.player.containerMenu = c.player.inventoryMenu;
		if (server != null) later(() -> serverClose(false));
	}

	/** 伺服器自己關掉開著的畫面並通知客戶端(例如被別的外掛關掉)。 */
	void serverCloses() {
		if (server != null) serverClose(true);
	}

	/**
	 * 伺服器關畫面(原版 {@code ServerPlayer.doCloseContainer})：{@code removed}，游標上的東西與材料格放回背包，
	 * 背包畫面接手遠端狀態；{@code notify} 時客戶端同一個 tick 收到關畫面({@code ClientboundContainerClosePacket} → {@code clientSideCloseContainer})。
	 */
	private void serverClose(boolean notify) {
		Server s = server;
		AbstractContainerMenu m = s.menu;
		int[] returned = m == s.inventoryMenu ? INVENTORY_GRID : s.station.returned();
		onServer(() -> {
			// 有位置存取的畫面(工作台、附魔台)在 removed 裡就呼叫 clearContainer，對不是 ServerPlayer 的玩家會把材料清掉而不放回：先取出來
			List<ItemStack> left = new ArrayList<>();
			for (int index : returned) {
				Slot slot = m.getSlot(index);
				left.add(slot.container.removeItemNoUpdate(slot.getContainerSlot()));
			}
			m.removed(c.player);
			left.add(0, m.getCarried());
			m.setCarried(ItemStack.EMPTY);
			left.forEach(stack -> placeBack(s, stack));
			s.inventoryMenu.transferState(m);
			// 原版 placeItemBackInInventory 對 ServerPlayer 立刻送出改了的背包格(ClientboundSetPlayerInventoryPacket)
			s.inventoryMenu.broadcastChanges();
			return null;
		});
		s.menu = s.inventoryMenu;
		s.station = null;
		if (notify && c.player.containerMenu != c.player.inventoryMenu) {
			c.player.containerMenu.removed(c.player);
			c.player.containerMenu = c.player.inventoryMenu;
		}
	}

	/** 原版 {@code AbstractContainerMenu.dropOrPlaceInInventory}：放回伺服器那份背包，放不下的丟出去。 */
	private void placeBack(Server s, ItemStack stack) {
		if (!stack.isEmpty()) s.inventory.placeItemBackInInventory(stack, net.minecraft.util.Prediction.SERVER_ONLY);
	}
}
