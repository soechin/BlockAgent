package blockagent.game.act;

import blockagent.core.body.Channel;
import blockagent.core.body.Claims;
import blockagent.core.combat.Busy;
import java.util.function.LongSupplier;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import blockagent.game.world.Projectiles;
import blockagent.mixin.MultiPlayerGameModeInvoker;
import blockagent.mixin.MinecraftAccessor;
import blockagent.core.items.ItemMatcher;
import blockagent.game.Inv;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.SolidBucketItem;
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 主手、副手與快捷列的唯一出口。各處只說手上要拿什麼、快捷列要備什麼，從哪一格拿、換上快捷列時擠掉哪一格都在這裡決定。
 *
 * <p>擠掉哪一格看 {@link Cost}：先用空格，再換掉一般物品，其次是食物、水桶、火把這類補給，再來才是工具與武器，
 * 最後才動任務宣告要留在快捷列的東西。每種請求各有願意付的上限：要拿到手上的請求一定換得到，預先備料的請求換不到就算了。
 * 同樣代價的格子先用呼叫端偏好的那一格(通常是目前選的)，所以手上本來就是空的或一般物品時，仍換到手上那一格。
 *
 * <p>所有方法只在 client thread 呼叫；換格子走玩家背包畫面的 SWAP，開著別的容器時只用得到快捷列上已有的東西。
 */
public final class Hands {
	/** 把快捷列的一格換出去的代價，由小到大。 */
	enum Cost {
		EMPTY,
		/** 方塊、材料這類換出去也不影響行動的東西 */
		PLAIN,
		/** 食物、水桶、火把、不死圖騰：隨時可能要用 */
		VALUABLE,
		/** 有耐久的工具、武器、盾與弓 */
		DAMAGEABLE,
		/** 任務或這次請求宣告要留在快捷列的 */
		KEPT,
		/** 主手正在使用中的那一格 */
		IN_USE
	}

	private static final Predicate<ItemStack> NOTHING = _ -> false;
	/** 原版每次右鍵後的冷卻。 */
	private static final int USE_REPEAT_DELAY = 4;

	private final Supplier<Predicate<ItemStack>> taskKeep;
	private final Supplier<List<Item>> scaffoldItems;
	private final BooleanSupplier scaffoldAllowed;
	private final Occupancy busy;
	private final LongSupplier clock;
	private final Claims claims;
	/** 使用鍵是這裡按下的；這一 tick 有人說要繼續用。 */
	private boolean usePressed;
	private boolean useWanted;

	/**
	 * @param taskKeep        目前任務宣告要留在快捷列的物品；沒有任務時可回傳 {@code null}
	 * @param scaffoldItems   導航可以拿來墊腳的物品
	 * @param scaffoldAllowed 導航現在准不准放方塊墊腳
	 * @param busy            吃東西時在這裡宣告佔用
	 * @param clock           目前的 tick
	 * @param claims          通道現在讓給誰；任務在反射拿著手的時候動手會被擋下
	 */
	public Hands(Supplier<Predicate<ItemStack>> taskKeep, Supplier<List<Item>> scaffoldItems, BooleanSupplier scaffoldAllowed,
		Occupancy busy, LongSupplier clock, Claims claims) {
		this.taskKeep = taskKeep;
		this.scaffoldItems = scaffoldItems;
		this.scaffoldAllowed = scaffoldAllowed;
		this.busy = busy;
		this.clock = clock;
		this.claims = claims;
	}

	// ---- 使用鍵 ----

	/**
	 * 開始用這隻手上的物品(吃東西、舉盾、拉弓)：按住使用鍵並按一次使用。之後每個還要用的 tick 都說一次
	 * {@link #keepUsing}；沒有人說，tick 結尾就收掉({@link #commit})，不必各自記得放開。
	 */
	public void startUsing(Minecraft mc, InteractionHand hand) {
		claims.need(Channel.HANDS);
		usePressed = true;
		useWanted = true;
		mc.options.keyUse.setDown(true);
		holdOffRepeat(mc);
		mc.gameMode.useItem(mc.player, hand);
		var p = mc.player;
		// 一口食物吃到一半被打斷等於白吃：佔用到吃完
		if (p.isUsingItem() && p.getUseItem().has(DataComponents.FOOD)) {
			busy.claim(Occupancy.BITE, Occupancy.Grip.UNLESS_CORNERED, clock.getAsLong() + p.getUseItemRemainingTicks());
		}
		// 盾舉起來要預熱才擋得住：預熱完之前佔用，免得剛舉就被換手放下
		if (p.isUsingItem() && p.getUseItem().has(DataComponents.BLOCKS_ATTACKS)) {
			busy.claim(Occupancy.SHIELD_WARMUP, Occupancy.Grip.FIRM, clock.getAsLong() + Busy.SHIELD_WARMUP);
		}
	}

	/** 按一下使用(丟出投擲物、射出上好弦的弩)，不按住使用鍵；回傳這一下有沒有被接受。 */
	public boolean useOnce(Minecraft mc, InteractionHand hand) {
		claims.need(Channel.HANDS);
		return mc.gameMode.useItem(mc.player, hand).consumesAction();
	}

	/** 這一 tick 繼續用著；使用鍵不是這裡按下的就不管。 */
	public void keepUsing(Minecraft mc) {
		if (!usePressed) return;
		useWanted = true;
		holdOffRepeat(mc);
	}

	/**
	 * 原版 {@code handleKeybinds} 在「使用鍵按著、右鍵冷卻是 0、沒在使用物品」時會自己再按一次右鍵。吃完的那一 tick 正好符合：
	 * 準星對著熔爐、箱子、工作台會把它打開，對著門會開關門。所以按著使用鍵的每一 tick 都把右鍵冷卻撐在 0 以上；
	 * 正在使用時原版不看這個冷卻，不影響吃東西。
	 */
	private static void holdOffRepeat(Minecraft mc) {
		MinecraftAccessor acc = (MinecraftAccessor) mc;
		if (acc.blockagent$getRightClickDelay() < USE_REPEAT_DELAY) acc.blockagent$setRightClickDelay(USE_REPEAT_DELAY);
	}

	/** 用完了：放開使用鍵，還在用就送出放開(放箭、丟三叉戟、放下盾牌、不吃了)。 */
	public void stopUsing(Minecraft mc) {
		letGo(mc);
		if (mc.player != null && mc.gameMode != null && mc.player.isUsingItem()) mc.gameMode.releaseUsingItem(mc.player);
	}

	/** 只放開使用鍵，不另外送出放開：還在用的物品由原版下一 tick 看到鍵放開了自己停。 */
	public void letGo(Minecraft mc) {
		usePressed = false;
		useWanted = false;
		busy.release(Occupancy.BITE);
		busy.release(Occupancy.SHIELD_WARMUP);
		if (mc.options != null) mc.options.keyUse.setDown(false);
	}

	/**
	 * 取消正在使用的物品，不放出去(拉到一半的弓、三叉戟)。原版沒有「取消使用」的動作，所以：
	 * <ul>
	 *   <li>主手：換一格快捷列並立刻刷出換格封包({@code ensureHasSentCarriedItem})，避免同 tick 又選回原格時伺服器完全沒收到取消。</li>
	 *   <li>副手：送一對 {@code SWAP_ITEM_WITH_OFFHAND}(原版伺服器端收到會呼叫 {@code stopUsingItem()} 且不會放箭、丟三叉戟，兩次交換後雙手物品不變)。</li>
	 * </ul>
	 * 最後停下客戶端這邊，免得原版每 tick 又試著放開。
	 */
	public void cancelUse(Minecraft mc) {
		letGo(mc);
		var p = mc.player;
		if (p == null || !p.isUsingItem()) return;
		if (p.getUsedItemHand() == InteractionHand.MAIN_HAND) {
			cancelUse(mc, p.getInventory().getSelectedSlot());
			return;
		} else if (mc.getConnection() != null && !p.isSpectator()) {
			var swap = new ServerboundPlayerActionPacket(ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN);
			mc.getConnection().send(swap);
			mc.getConnection().send(swap);
		}
		p.stopUsingItem();
	}

	/** 取消從快捷列第 {@code usedSlot} 格送出的主手使用，即使舊的同步封包暫時清掉了客戶端的使用狀態。 */
	public void cancelUse(Minecraft mc, int usedSlot) {
		letGo(mc);
		var player = mc.player;
		if (player == null) return;
		var inventory = player.getInventory();
		if (inventory.getSelectedSlot() == usedSlot) inventory.setSelectedSlot((usedSlot + 1) % 9);
		if (mc.gameMode != null) ((MultiPlayerGameModeInvoker) mc.gameMode).blockagent$ensureHasSentCarriedItem();
		player.stopUsingItem();
	}

	/** tick 結尾：這一 tick 沒有人說要繼續用，就把自己按著的使用鍵收掉。 */
	public void commit(Minecraft mc) {
		if (usePressed && !useWanted) surrender(mc);
		useWanted = false;
		var p = mc.player;
		if (p == null || !p.isUsingItem()) busy.release(Occupancy.BITE);
		// 容器點到一半(游標上還拿著東西)：這串點擊做完之前別讓進食或撤退插進來，每 tick 續約
		if (p != null && !p.containerMenu.getCarried().isEmpty() && busy.held(clock.getAsLong()) == null) {
			busy.claim(Occupancy.MENU_CLICKS, Occupancy.Grip.UNLESS_CORNERED, clock.getAsLong() + 1);
		}
	}

	/** 換人接手(任務被反射暫停、任務結束、反射結束)：自己按著的使用鍵立刻收掉，不等 tick 結尾。 */
	public void handOver(Minecraft mc) {
		if (usePressed) surrender(mc);
	}

	/** 把使用鍵交還：還在用的東西停下來；放開才會出手的(拉著的弓、三叉戟)取消，不射出去。 */
	public void surrender(Minecraft mc) {
		var p = mc.player;
		if (p == null || mc.gameMode == null || !p.isUsingItem()) {
			letGo(mc);
		} else if (Projectiles.releaseModel(p) != null || p.getUseItem().useOnRelease()) {
			cancelUse(mc);
		} else {
			stopUsing(mc);
		}
	}

	// ---- 主手 ----

	/**
	 * 把符合條件的物品拿到主手。條件接受空手而快捷列全滿時，把快捷列的一格收進主背包的空格。
	 * 開著別的容器時只能用快捷列上的。
	 */
	public boolean hold(Minecraft mc, Predicate<ItemStack> want) {
		claims.need(Channel.HANDS);
		Player p = mc.player;
		Inventory inv = p.getInventory();
		if (want.test(inv.getSelectedItem())) return true;
		for (int i = 0; i < Inventory.SELECTION_SIZE; i++) {
			if (want.test(inv.getItem(i))) {
				inv.setSelectedSlot(i);
				return true;
			}
		}
		int idx = Inv.find(p, want);
		if (idx < 0 && want.test(ItemStack.EMPTY)) {
			boolean[] empty = new boolean[Inv.MAIN_SIZE];
			for (int i = 0; i < Inv.MAIN_SIZE; i++) empty[i] = inv.getItem(i).isEmpty();
			idx = Inv.firstEmptyMainSlot(empty);
		}
		return idx >= 0 && bringToHand(mc, idx) && want.test(inv.getSelectedItem());
	}

	/** 把符合條件的物品拿到主手；主背包沒有時把副手的換過來。 */
	public boolean holdOrFromOffhand(Minecraft mc, Predicate<ItemStack> want) {
		claims.need(Channel.HANDS);
		if (hold(mc, want)) return true;
		Player p = mc.player;
		if (p.getOffhandItem().isEmpty() || !want.test(p.getOffhandItem())) return false;
		fromOffhand(mc);
		return want.test(p.getMainHandItem());
	}

	/** 依 {@link ItemMatcher} 從主背包與副手挑最優先的一件拿到主手。 */
	public boolean holdBest(Minecraft mc, Item item, ItemMatcher matcher) {
		claims.need(Channel.HANDS);
		LocalPlayer p = mc.player;
		Inventory inv = p.getInventory();
		int best = Inv.findBestWithOffhand(p, item, matcher);
		if (best < 0) return false;
		ItemStack cur = inv.getSelectedItem();
		if (Inv.matches(cur, item, matcher) && (matcher == null || matcher.durPref() == ItemMatcher.DurPref.NONE
			|| matcher.comparePreference(Inv.infoOf(cur), Inv.infoOf(Inv.stackAt(p, best))) <= 0)) {
			return true;
		}
		if (best >= Inventory.SELECTION_SIZE && best != Inv.OFFHAND_SLOT && p.containerMenu != p.inventoryMenu) p.closeContainer();
		return holdSlot(mc, best) && Inv.matches(inv.getSelectedItem(), item, matcher);
	}

	/**
	 * 把指定格子的物品拿到主手：快捷列上的直接切過去，主背包的換上快捷列，{@link Inv#OFFHAND_SLOT} 則與主手對調
	 * (開著別的容器時先關掉，背包畫面才點得到副手格)。
	 */
	public boolean holdSlot(Minecraft mc, int idx) {
		claims.need(Channel.HANDS);
		if (idx == Inv.OFFHAND_SLOT) {
			fromOffhand(mc);
			return true;
		}
		if (idx < 0 || idx >= Inv.MAIN_SIZE) return false;
		if (idx >= Inventory.SELECTION_SIZE) return bringToHand(mc, idx);
		mc.player.getInventory().setSelectedSlot(idx);
		return true;
	}

	/** 把最好的劍或斧頭拿到主手；沒有可用的武器回傳 false。 */
	public boolean holdWeapon(Minecraft mc, Predicate<ItemStack> allowed) {
		claims.need(Channel.HANDS);
		Inv.Weapon w = Inv.bestWeapon(mc.player, allowed);
		if (w.index() < 0) return false;
		ItemStack target = mc.player.getInventory().getItem(w.index());
		return hold(mc, s -> s == target);
	}

	/**
	 * 把剛換的快捷列格立刻告訴伺服器。原版的 {@code startDestroyBlock} 不會先送換格封包(javap 26.3：只有 {@code continueDestroyBlock}、
	 * {@code useItemOn}、{@code attack} 等與每 tick 的 {@code tick} 會呼叫 {@code ensureHasSentCarriedItem})，
	 * 換格後同一個 tick 就開挖時，伺服器會用換格前手上的東西算這一下：那把夠快的話方塊當場就碎，耗損也記在它身上。
	 */
	public void syncHeld(Minecraft mc) {
		if (mc.gameMode != null) ((MultiPlayerGameModeInvoker) mc.gameMode).blockagent$ensureHasSentCarriedItem();
	}

	/** 把挖這種方塊的預設最佳工具拿到主手；沒有合適的工具回傳 false，手上的東西不動。 */
	public boolean holdTool(Minecraft mc, BlockState state) {
		claims.need(Channel.HANDS);
		int slot = stageTool(mc, state);
		if (slot < 0) return false;
		mc.player.getInventory().setSelectedSlot(slot);
		return true;
	}

	// ---- 副手 ----

	/** 背包第 idx 格跟副手對調(跟玩家在背包按 F 一樣)。開著別的容器時不做(點背包畫面的格子會跟伺服器對不上)。 */
	public void swapOffhand(Minecraft mc, int idx) {
		claims.need(Channel.HANDS);
		Player p = mc.player;
		if (p.containerMenu != p.inventoryMenu) return;
		Inv.click(mc, p.inventoryMenu, Inv.menuSlot(idx), Inventory.SLOT_OFFHAND, ContainerInput.SWAP);
	}

	/**
	 * 從主背包拿一個符合條件的物品換到副手；開著別的容器畫面也行，用那個畫面裡自己背包的格子
	 * (SWAP 按鈕 40 是副手，javap 26.3 {@code AbstractContainerMenu.doClick})。回傳副手現在是不是符合條件。
	 */
	public boolean fillOffhand(Minecraft mc, Predicate<ItemStack> want) {
		claims.need(Channel.HANDS);
		Player p = mc.player;
		AbstractContainerMenu m = p.containerMenu;
		if (!m.getCarried().isEmpty()) return false;
		for (int i = 0; i < m.slots.size(); i++) {
			var slot = m.getSlot(i);
			if (slot.container instanceof Inventory && slot.getContainerSlot() < Inv.MAIN_SIZE && want.test(slot.getItem())) {
				Inv.click(mc, m, i, Inventory.SLOT_OFFHAND, ContainerInput.SWAP);
				return want.test(p.getOffhandItem());
			}
		}
		return false;
	}

	/**
	 * 把副手的東西換回主背包：3×3 工作台畫面沒有副手格，合成材料在副手就點不到。
	 * 優先換到空格；沒有空格時換掉一格 {@code keepInMain} 不要的東西。回傳是否換成功。
	 */
	public boolean emptyOffhand(Minecraft mc, Predicate<ItemStack> keepInMain) {
		claims.need(Channel.HANDS);
		Player p = mc.player;
		if (p.containerMenu != p.inventoryMenu || p.getOffhandItem().isEmpty()) return false;
		int slot = Inv.findOffhandPullSlot(p, keepInMain);
		if (slot < 0) return false;
		swapOffhand(mc, slot);
		return true;
	}

	/**
	 * 對方塊使用主手物品，副手的盾牌不擋路。MC 26.3 的 BlockTransformer(斧/鏟/鋤)在副手拿盾牌且沒蹲下時會回 PASS
	 * 讓位給舉盾，鋤地、削皮、鏟草徑都沒反應。同一 tick 先用正常的容器 SWAP 暫時換走副手盾牌，用完立刻換回；
	 * 封包照順序送，伺服器看得到同樣的順序。
	 */
	public InteractionResult useOnPastShield(Minecraft mc, BlockPos pos, Direction face) {
		claims.need(Channel.HANDS);
		LocalPlayer p = mc.player;
		boolean needsBypass = p.getMainHandItem().has(DataComponents.BLOCK_TRANSFORMER)
			&& p.getOffhandItem().has(DataComponents.BLOCKS_ATTACKS)
			&& !p.isSecondaryUseActive()
			&& p.containerMenu == p.inventoryMenu;
		int swapIdx = needsBypass ? Inv.findOffhandShieldSwapSlot(p) : -1;
		if (swapIdx < 0) return Moves.useOn(mc, pos, face);
		swapOffhand(mc, swapIdx);
		try {
			return Moves.useOn(mc, pos, face);
		} finally {
			swapOffhand(mc, swapIdx);
		}
	}

	/**
	 * 怪物來了自動備戰：空著的護甲欄穿上背包裡最好的護甲；副手不是盾牌也不是不死圖騰時把盾牌換上去
	 * (副手原本的東西換回那一格)。開著別的容器時不做。回傳做了什麼，例如 {@code iron_chestplate,shield}；沒做事回傳空字串。
	 */
	public String equipForCombat(Minecraft mc) {
		claims.need(Channel.HANDS);
		Player p = mc.player;
		// 開著別的容器、或游標上拿著東西(合成到一半)時不動背包
		if (p.containerMenu != p.inventoryMenu || !p.containerMenu.getCarried().isEmpty()) return "";
		List<String> done = new ArrayList<>(Inv.wearMissingArmor(mc));
		ItemStack off = p.getOffhandItem();
		if (!off.has(DataComponents.BLOCKS_ATTACKS) && !off.is(Items.TOTEM_OF_UNDYING)) {
			int idx = Inv.find(p, s -> s.has(DataComponents.BLOCKS_ATTACKS));
			if (idx >= 0) {
				swapOffhand(mc, idx);
				if (p.getOffhandItem().has(DataComponents.BLOCKS_ATTACKS)) done.add(Inv.id(p.getOffhandItem()));
			}
		}
		return String.join(",", done);
	}

	// ---- 快捷列備料(不改手上選的格子) ----

	/**
	 * 確保挖 {@code state} 用的預設最佳工具在快捷列上，讓只看快捷列的 Baritone 用得到。
	 * 回傳工具所在的快捷列格；沒有合適工具、或換不上來時回傳 -1。
	 */
	public int stageTool(Minecraft mc, BlockState state) {
		claims.need(Channel.HANDS);
		Player p = mc.player;
		boolean canSwap = p.containerMenu == p.inventoryMenu && p.inventoryMenu.getCarried().isEmpty();
		int best = Inv.findDefaultMiningTool(p, state, canSwap ? Inv.MAIN_SIZE : Inventory.SELECTION_SIZE);
		if (best < Inventory.SELECTION_SIZE) return best;
		return bringToHotbar(mc, best, Cost.KEPT, p.getInventory().getSelectedSlot(), NOTHING);
	}

	/** 確保符合 {@code matcher} 的最佳開採工具在快捷列上；沒有條件時同 {@link #stageTool(Minecraft, BlockState)}。 */
	public int stageTool(Minecraft mc, BlockState state, ItemMatcher matcher) {
		claims.need(Channel.HANDS);
		if (matcher == null || matcher.isAny()) return stageTool(mc, state);
		Player p = mc.player;
		int best = Inv.findBestMiningTool(p, state, matcher, false);
		if (best < Inventory.SELECTION_SIZE) return best;
		return bringToHotbar(mc, best, Cost.KEPT, p.getInventory().getSelectedSlot(), NOTHING);
	}

	/**
	 * 尋路開路要挖 {@code state}：快捷列沒有合格工具({@code hotbarSlot < 0})，或主背包有依預設保護規則更優先的合格工具時，
	 * 把主背包那把換上快捷列並回傳它的格子；不需要或不能換時回傳 -1。不擠掉任務宣告要留的工具。
	 */
	public int stageBetterTool(Minecraft mc, BlockState state, int hotbarSlot) {
		claims.need(Channel.HANDS);
		Player p = mc.player;
		if (hotbarSlot >= Inventory.SELECTION_SIZE || p.containerMenu != p.inventoryMenu
			|| !p.inventoryMenu.getCarried().isEmpty()) return -1;
		int better = Inv.betterMainTool(p, state, hotbarSlot);
		if (better < 0) return -1;
		int prefer = hotbarSlot >= 0 ? hotbarSlot : p.getInventory().getSelectedSlot();
		return bringToHotbar(mc, better, Cost.DAMAGEABLE, prefer, NOTHING);
	}

	/**
	 * 快捷列全是會耗損的東西時，從主背包把空格或不會耗損的東西換到 {@code hotbarSlot}，免得拿工具去挖不需要工具的方塊。
	 * 開著其他介面時不換。回傳是否換成功。
	 */
	public boolean stageSpare(Minecraft mc, int hotbarSlot) {
		claims.need(Channel.HANDS);
		Player p = mc.player;
		if (p.containerMenu != p.inventoryMenu) return false;
		int idx = -1;
		for (int i = Inventory.SELECTION_SIZE; i < Inv.MAIN_SIZE; i++) {
			ItemStack s = p.getInventory().getItem(i);
			if (s.isEmpty()) {
				idx = i;
				break;
			}
			if (idx < 0 && !s.isDamageableItem()) idx = i;
		}
		if (idx < 0) return false;
		Inv.click(mc, p.inventoryMenu, Inv.menuSlot(idx), hotbarSlot, ContainerInput.SWAP);
		return !p.getInventory().getItem(hotbarSlot).isDamageableItem();
	}

	/**
	 * 尋路准許放方塊、而快捷列與副手都沒有墊腳方塊時，從主背包換一疊上來，讓導航第一次算路就讀得到。
	 * 只佔空格或換掉一般物品。回傳這次是否換了。
	 *
	 * @param alsoKeep 除了任務宣告的以外，這次也不要換掉的物品
	 */
	public boolean stageScaffold(Minecraft mc, Predicate<ItemStack> alsoKeep) {
		claims.need(Channel.HANDS);
		Player p = mc.player;
		List<Item> items = scaffoldItems.get();
		if (p == null || mc.gameMode == null || !scaffoldAllowed.getAsBoolean() || !p.inventoryMenu.getCarried().isEmpty()
			|| Inv.hotbarOrOffhand(p, items) != null) return false;
		int source = Inv.find(p, s -> items.contains(s.getItem()));
		if (source < Inventory.SELECTION_SIZE) return false;
		int slot = bringToHotbar(mc, source, Cost.PLAIN, -1, alsoKeep);
		return slot >= 0 && items.contains(p.getInventory().getItem(slot).getItem());
	}

	/**
	 * 把符合條件的物品備在快捷列上(已經在快捷列就不動)。只佔空格，或換掉沒有宣告要留的東西；回傳現在是否在快捷列上。
	 */
	public boolean stage(Minecraft mc, Predicate<ItemStack> want) {
		claims.need(Channel.HANDS);
		Player p = mc.player;
		int source = Inv.find(p, want);
		if (source < Inventory.SELECTION_SIZE) return source >= 0;
		if (!p.inventoryMenu.getCarried().isEmpty()) return false;
		return bringToHotbar(mc, source, Cost.DAMAGEABLE, -1, NOTHING) >= 0;
	}

	// ---- 內部 ----

	private void fromOffhand(Minecraft mc) {
		LocalPlayer p = mc.player;
		if (p.containerMenu != p.inventoryMenu) p.closeContainer();
		swapOffhand(mc, p.getInventory().getSelectedSlot());
	}

	private boolean bringToHand(Minecraft mc, int idx) {
		Inventory inv = mc.player.getInventory();
		int slot = bringToHotbar(mc, idx, Cost.IN_USE, inv.getSelectedSlot(), NOTHING);
		if (slot < 0) return false;
		inv.setSelectedSlot(slot);
		return true;
	}

	/** 把主背包第 idx 格(9–35)換上快捷列，回傳換到哪一格；開著別的容器、或沒有代價在上限內的格子時回傳 -1。 */
	private int bringToHotbar(Minecraft mc, int idx, Cost limit, int prefer, Predicate<ItemStack> alsoKeep) {
		Player p = mc.player;
		// 開著別的容器時不能點背包畫面的格子(伺服器那邊開的是另一個畫面)
		if (p.containerMenu != p.inventoryMenu) return -1;
		Inventory inv = p.getInventory();
		Predicate<ItemStack> task = taskKeep.get();
		Predicate<ItemStack> kept = task == null ? alsoKeep : task.or(alsoKeep);
		int inUse = p.isUsingItem() && p.getUsedItemHand() == InteractionHand.MAIN_HAND ? inv.getSelectedSlot() : -1;
		int slot = pickSlot(costs(inv.getNonEquipmentItems(), inUse, kept), limit, prefer);
		if (slot < 0) return -1;
		Inv.click(mc, p.inventoryMenu, Inv.menuSlot(idx), slot, ContainerInput.SWAP);
		return slot;
	}

	static Cost[] costs(List<ItemStack> stacks, int inUse, Predicate<ItemStack> kept) {
		Cost[] out = new Cost[Inventory.SELECTION_SIZE];
		for (int i = 0; i < out.length; i++) out[i] = i == inUse ? Cost.IN_USE : cost(stacks.get(i), kept);
		return out;
	}

	private static Cost cost(ItemStack s, Predicate<ItemStack> kept) {
		if (s.isEmpty()) return Cost.EMPTY;
		if (kept.test(s)) return Cost.KEPT;
		if (s.has(DataComponents.MAX_DAMAGE)) return Cost.DAMAGEABLE;
		return isSupply(s) ? Cost.VALUABLE : Cost.PLAIN;
	}

	private static boolean isSupply(ItemStack s) {
		Item item = s.getItem();
		return s.has(DataComponents.TOOL) || s.has(DataComponents.WEAPON) || s.has(DataComponents.BLOCKS_ATTACKS)
			|| s.has(DataComponents.FOOD) || item instanceof BucketItem || item instanceof SolidBucketItem
			|| item instanceof BlockItem block && block.getBlock() instanceof BaseTorchBlock
			|| s.is(Items.TOTEM_OF_UNDYING);
	}

	/**
	 * 挑代價最小、且不超過 {@code limit} 的快捷列格子；同樣代價先用 {@code prefer}，再來是編號小的。沒有可用的格子回傳 -1。
	 */
	static int pickSlot(Cost[] costs, Cost limit, int prefer) {
		int best = -1;
		for (int i = 0; i < costs.length; i++) {
			if (costs[i].compareTo(limit) > 0) continue;
			if (best < 0 || costs[i].compareTo(costs[best]) < 0 || costs[i] == costs[best] && i == prefer) best = i;
		}
		return best;
	}
}
