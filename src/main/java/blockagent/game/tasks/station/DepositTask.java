package blockagent.game.tasks.station;


import blockagent.game.step.Kit;
import blockagent.game.scan.BlockScan;
import blockagent.core.result.Outcome;
import blockagent.game.step.OpenMenu;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.core.world.Station;
import blockagent.game.scan.Stations;
import blockagent.game.tasks.Task;
import blockagent.game.act.Confirm;
import blockagent.game.act.MenuOps;
import blockagent.core.items.ItemMatcher;
import blockagent.core.items.StashPlan;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 背包一次分類存進附近的箱子(deposit)：先逐箱打開讀內容，用 {@link StashPlan} 分配，再逐箱放進去；
 * 放完還有剩就依最新內容再分配一輪。隨身物品(工具、武器、護甲、食物、火把…)預設不存，副手與護甲欄不動，
 * 箱子裡原有的東西一律不拿出來。開不了或到不了的箱子跳過。
 */
public final class DepositTask extends Task {
	/** 關上一個箱子後隔幾個 tick 再去開下一個：讓伺服器先收到關閉，下一次右鍵才不會被當成還開著畫面(1 tick 即足夠)。 */
	private static final int BETWEEN_CHESTS_TICKS = 1;
	/** 放完東西等幾個 tick 再數箱子裡實際多了多少：等伺服器處理完點擊的一個來回({@link Confirm#CLICK_ROUND_TRIP})。 */
	static final int STORE_SETTLE_TICKS = Confirm.CLICK_ROUND_TRIP.ticks();

	/** 預設找多遠的箱子(16 格)。設計取捨：只收身邊這一區的倉庫；更遠的由 AI 給 radius(上限 {@link #MAX_RADIUS})。 */
	public static final int DEFAULT_RADIUS = 16;
	/** 最遠找多遠：與熔煉找熔爐的半徑相同({@code SmeltTask.SEARCH_RADIUS})，再遠先 goto 過去。 */
	public static final int MAX_RADIUS = 32;
	/** 最少找多遠：比伸手可及(約 4.5 格)稍遠，身邊的箱子一定找得到(幾何推導)。 */
	public static final int MIN_RADIUS = 4;
	/** 最多用幾個箱子。設計取捨：限制一次呼叫的時間，每箱要走過去開兩次(讀內容、存放)；24 箱花多久沒有量過，超過的箱子不用、東西留在背包並回報。 */
	public static final int MAX_CHESTS = 24;
	/**
	 * 存放最多幾輪：第一輪照開箱讀到的內容分配；箱子或背包在存放前變動，或排定的箱子開不了時，
	 * 第二輪依重新讀到的容量再分配。設計取捨：只重排一次，避免來回開箱；第二輪還放不完的留在背包。
	 */
	static final int MAX_STORE_ROUNDS = 2;

	/** 額外保留：符合 {@code item[matcher]} 的最多留 {@code count} 個。 */
	public record Keep(Item item, ItemMatcher matcher, int count) {
	}

	/** 強制存放：符合 {@code item[matcher]} 的即使是隨身物品也存。 */
	public record Force(Item item, ItemMatcher matcher) {
	}

	/** 找到的箱子：能用的(雙箱只留較近那一格)與一開始就排除的(原因)。 */
	public record Found(List<BlockPos> usable, Map<BlockPos, String> skipped) {
	}

	private final List<BlockPos> chests;
	private final boolean others;
	private final List<Keep> keeps;
	private final List<Force> forces;
	private final Map<BlockPos, StashPlan.ChestView> views = new LinkedHashMap<>();
	private final Map<BlockPos, String> skipped = new LinkedHashMap<>();
	private final Map<BlockPos, Map<String, Integer>> storedAt = new LinkedHashMap<>();
	/** 放進箱子的東西有被伺服器改回去的。 */
	private boolean undone;
	private final Map<String, Integer> stored = new LinkedHashMap<>();
	private final Deque<BlockPos> queue = new ArrayDeque<>();
	private Map<BlockPos, Map<StashPlan.StackKey, Integer>> assigned = Map.of();
	/** false 是在逐箱讀內容，true 是在照分配放進去。 */
	private boolean storing;
	private int round;
	private int visited;
	private int planned;
	/** 正在處理的箱子；處理完(或跳過)就清掉，被打斷後回來接著處理同一個。 */
	private BlockPos current;
	private String summaryText;

	public DepositTask(Kit kit, Found found, List<Keep> keeps, List<Force> forces, boolean others) {
		super(kit, "deposit");
		this.chests = List.copyOf(found.usable());
		this.others = others;
		this.skipped.putAll(found.skipped());
		this.keeps = List.copyOf(keeps);
		this.forces = List.copyOf(forces);
	}

	@Override
	public String describe() {
		return "把背包分類存進箱子";
	}

	@Override
	public String progress() {
		Kv kv = Kv.of();
		if (running()) kv.put("stage", storing ? "store" : "scan").put("visits", visited + "/" + totalVisits());
		return kv.put("stored", Kv.counts(stored)).toString();
	}

	@Override
	public Progress hudProgress() {
		return new Progress(visited, totalVisits());
	}

	private int totalVisits() {
		return chests.size() + planned;
	}

	@Override
	protected void start(Minecraft mc) {
		queue.addAll(chests);
	}

	@Override
	protected Step flow(Minecraft mc) {
		return Steps.seq(Steps.loop(this::nextVisit), this::finish);
	}

	@Override
	protected String result(Minecraft mc) {
		return summaryText;
	}

	/** 下一個要開的箱子；這一輪的都開過了就分配下一輪，沒得分配了回傳 null。 */
	private Step nextVisit() {
		Minecraft mc = Minecraft.getInstance();
		if (current == null) {
			if (queue.isEmpty() && !planNextRound(mc)) return null;
			current = queue.poll();
		}
		BlockPos pos = current;
		OpenMenu chest = new OpenMenu(this, kit.guard, pos, menu -> menu instanceof ChestMenu).emptyHanded(kit.hands)
			.failing("chest screen did not open at " + Fmt.pos(pos))
			.unreachable(() -> Outcome.unmet(ErrorCode.PATH_BLOCKED, "unreachable"))
			.closed(() -> Outcome.changed(ErrorCode.INTERRUPTED, "chest screen was closed at " + Fmt.pos(pos) + "; " + summary(mc))
				.hint("call deposit again"));
		Step visit = Steps.guard(this::stillUsable, Steps.seq(chest.walkAndOpen(), chest.whileOpen(work())));
		return Steps.seq(Steps.mapFailure(visit, this::skipUnusable), Wait.until(_ -> true).atLeast(BETWEEN_CHESTS_TICKS));
	}

	/** 箱子還在、(只用自己的箱子時)還是自己的；走過去的路上隨時可能變。 */
	private Outcome stillUsable(Minecraft mc) {
		if (current == null) return Outcome.OK;
		BlockState state = mc.level.getBlockState(current);
		if (!Stations.sortedStorage(state)) return Outcome.lost(ErrorCode.NOT_FOUND, "gone");
		if (!others && !ownsStorage(kit, mc.level, current, state)) return Outcome.lost(ErrorCode.NOT_FOUND, "ownership_changed");
		return Outcome.OK;
	}

	/** 這個箱子用不了(不見了、到不了、開不了)就跳過換下一個；畫面中途被關掉則整個任務失敗。 */
	private Outcome skipUnusable(Outcome failure) {
		if (failure.kind() == Outcome.Kind.CHANGED) return failure;
		boolean named = failure.kind() == Outcome.Kind.LOST || failure.code() == ErrorCode.PATH_BLOCKED;
		skipped.put(current, named ? failure.reason() : "cannot_open");
		views.remove(current);
		visited++;
		closeOwnMenu(Minecraft.getInstance());
		current = null;
		return Outcome.OK;
	}

	/** 掃完全部箱子就分配；存完一輪還有剩就再分配一輪，直到沒得放或到輪數上限。有排到箱子回傳 true。 */
	private boolean planNextRound(Minecraft mc) {
		if (!storing) storing = true;
		else if (++round >= MAX_STORE_ROUNDS) return false;
		List<StashPlan.Load> loads = loads(mc.player.getInventory());
		if (loads.isEmpty() || views.isEmpty()) return false;
		List<BlockPos> order = new ArrayList<>(views.keySet());
		StashPlan.Plan plan = StashPlan.plan(order.stream().map(views::get).toList(), loads);
		if (plan.isEmpty()) return false;
		Map<BlockPos, Map<StashPlan.StackKey, Integer>> next = new LinkedHashMap<>();
		for (int i = 0; i < order.size(); i++) {
			if (!plan.perChest().get(i).isEmpty()) next.put(order.get(i), plan.perChest().get(i));
		}
		assigned = next;
		planned += next.size();
		queue.addAll(next.keySet());
		return true;
	}

	/**
	 * 箱子開著：存放階段先把分到的放進去，等畫面與伺服器對齊，再以箱子實際多出來的數量計數；最後記下它現在的內容，關上。
	 * 點完當下看到的只是客戶端自己的預測，伺服器不接受時(例如箱子受保護)會把整個畫面改回去。
	 */
	private Step work() {
		Map<String, Integer> before = new LinkedHashMap<>();
		Map<String, Integer> put = new LinkedHashMap<>();
		return Steps.seq(
			Steps.run(mc -> {
				if (!storing) return;
				AbstractContainerMenu m = mc.player.containerMenu;
				before.putAll(view(m).counts());
				store(mc, m, assigned.getOrDefault(current, Map.of()), put);
			}),
			Steps.defer(() -> put.isEmpty() ? null : Wait.until(_ -> true).atLeast(STORE_SETTLE_TICKS)),
			mc -> record(mc, before, put));
	}

	/** 這一箱實際存進去的：每種物品取「放進去的數量」與「箱子多出來的數量」較小者。 */
	private Outcome record(Minecraft mc, Map<String, Integer> before, Map<String, Integer> put) {
		AbstractContainerMenu m = mc.player.containerMenu;
		Map<String, Integer> now = view(m).counts();
		put.forEach((id, amount) -> {
			int kept = Math.min(amount, now.getOrDefault(id, 0) - before.getOrDefault(id, 0));
			if (kept < amount) undone = true;
			if (kept <= 0) return;
			storedAt.computeIfAbsent(current, _ -> new LinkedHashMap<>()).merge(id, kept, Integer::sum);
			stored.merge(id, kept, Integer::sum);
		});
		views.put(current, view(m));
		visited++;
		markProgress();
		closeOwnMenu(mc);
		current = null;
		return Outcome.OK;
	}

	/** 把分到這個箱子的物品放進去：每格只動該存的數量，先補未滿的堆疊再用空格。放了多少(客戶端的預測)記在 {@code put}。 */
	private void store(Minecraft mc, AbstractContainerMenu m, Map<StashPlan.StackKey, Integer> want, Map<String, Integer> put) {
		Inventory inv = mc.player.getInventory();
		for (var e : want.entrySet()) {
			int left = e.getValue();
			int[] amounts = storeAmounts(mainStacks(inv), keeps, forces);
			for (int i = 0; i < amounts.length && left > 0; i++) {
				if (amounts[i] <= 0 || !stackKey(inv.getItem(i)).equals(e.getKey())) continue;
				int slot = menuSlotOf(m, i);
				if (slot < 0) continue;
				int moved = putSlot(mc, m, slot, Math.min(left, amounts[i]));
				if (moved <= 0) continue;
				left -= moved;
				put.merge(e.getKey().id(), moved, Integer::sum);
			}
		}
	}

	/**
	 * 從背包的 {@code src} 格放 {@code amount} 個進箱子：先合併進元件相同的未滿堆疊，再放空格。
	 * 回傳實際放進去的數量(以箱子格子的變化為準，點擊被彈回不算)。
	 */
	private static int putSlot(Minecraft mc, AbstractContainerMenu m, int src, int amount) {
		int moved = 0;
		for (int pass = 0; pass < 2 && moved < amount; pass++) {
			for (int target : MenuOps.containerSlots(m)) {
				if (moved >= amount) break;
				ItemStack s = m.getSlot(src).getItem();
				if (s.isEmpty()) return moved;
				Slot slot = m.getSlot(target);
				ItemStack t = slot.getItem();
				boolean partial = !t.isEmpty() && ItemStack.isSameItemSameComponents(s, t) && t.getCount() < slot.getMaxStackSize(t);
				if (pass == 0 ? !partial : !t.isEmpty()) continue;
				if (!slot.mayPlace(s)) continue;
				int before = t.isEmpty() ? 0 : t.getCount();
				int srcCount = s.getCount();
				int k = Math.min(Math.min(amount - moved, srcCount), slot.getMaxStackSize(s) - before);
				if (k <= 0) continue;
				Inv.click(mc, m, src, 0, ContainerInput.PICKUP);
				if (k == srcCount) {
					Inv.click(mc, m, target, 0, ContainerInput.PICKUP);
				} else {
					for (int j = 0; j < k; j++) Inv.click(mc, m, target, 1, ContainerInput.PICKUP);
				}
				ItemStack after = slot.getItem();
				int added = (after.isEmpty() ? 0 : after.getCount()) - before;
				MenuOps.returnCarried(mc, m, src);
				if (added <= 0) return moved;
				moved += added;
			}
		}
		return moved;
	}

	/** 背包第 {@code invIndex} 格在這個畫面裡的格子編號；找不到回傳 -1。 */
	private static int menuSlotOf(AbstractContainerMenu m, int invIndex) {
		for (int i = 0; i < m.slots.size(); i++) {
			Slot s = m.getSlot(i);
			if (s.container instanceof Inventory && s.getContainerSlot() == invIndex) return i;
		}
		return -1;
	}

	/** 箱子目前的內容：每種物品數量、未滿堆疊還能塞幾個、空格數。 */
	private static StashPlan.ChestView view(AbstractContainerMenu m) {
		Map<String, Integer> counts = new LinkedHashMap<>();
		Map<StashPlan.StackKey, Integer> room = new LinkedHashMap<>();
		int free = 0;
		for (int i : MenuOps.containerSlots(m)) {
			ItemStack s = m.getSlot(i).getItem();
			if (s.isEmpty()) {
				free++;
				continue;
			}
			String id = Inv.id(s);
			counts.merge(id, s.getCount(), Integer::sum);
			int space = m.getSlot(i).getMaxStackSize(s) - s.getCount();
			if (space > 0) room.merge(stackKey(s), space, Integer::sum);
		}
		return new StashPlan.ChestView(counts, room, free);
	}

	private Outcome finish(Minecraft mc) {
		summaryText = summary(mc);
		if (stored.isEmpty() && undone) {
			return Outcome.rejected(ErrorCode.NO_STATION, "stored nothing: the server put the items back; " + summaryText)
				.hint("these chests do not accept items from you (they may be protected): use other chests");
		}
		if (stored.isEmpty() && !loads(mc.player.getInventory()).isEmpty()) {
			return Outcome.unmet(ErrorCode.NO_STATION, "stored nothing; " + summaryText)
				.hint("the chests are full or could not be opened: place another chest nearby, or drop junk");
		}
		if (!stored.isEmpty()) {
			var recent = kit.carry.recentHarvest();
			if (!recent.isEmpty() && recent.stream().anyMatch(i -> stored.containsKey(net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(i).getPath()))) {
				kit.carry.clearHarvest();
			}
		}
		return Outcome.OK;
	}

	/**
	 * 放不下的、保留的、用了幾個箱子，以及每箱放了什麼(引號內以分號分隔)，例如
	 * {@code left=dirt:20 kept=bread:5 chests=2 per_chest="1,64,2 own cobblestone:64 free=3; ..."}。
	 */
	private String summary(Minecraft mc) {
		Inventory inv = mc.player.getInventory();
		List<ItemStack> main = mainStacks(inv);
		int[] amounts = storeAmounts(main, keeps, forces);
		Map<String, Integer> left = new LinkedHashMap<>(), kept = new LinkedHashMap<>();
		for (int i = 0; i < main.size(); i++) {
			ItemStack s = main.get(i);
			if (s.isEmpty()) continue;
			if (amounts[i] > 0) left.merge(Inv.id(s), amounts[i], Integer::sum);
			if (s.getCount() > amounts[i]) kept.merge(Inv.id(s), s.getCount() - amounts[i], Integer::sum);
		}
		List<String> perChest = new ArrayList<>();
		storedAt.forEach((p, items) -> {
			StashPlan.ChestView v = views.get(p);
			perChest.add(Fmt.pos(p) + " " + kit.guard.ownerLabel(p, mc.level.getBlockState(p)) + " " + Kv.counts(items)
				+ (v == null ? "" : " free=" + v.free()));
		});
		List<String> skips = new ArrayList<>();
		skipped.forEach((p, why) -> skips.add(Fmt.pos(p) + " " + why));
		Kv kv = Kv.of().put("left", Kv.counts(left)).put("kept", Kv.counts(kept)).put("chests", views.size());
		if (!perChest.isEmpty()) kv.quoted("per_chest", String.join("; ", perChest));
		if (!skips.isEmpty()) kv.quoted("skipped", String.join("; ", skips));
		return kv.toString();
	}

	// ---- 純邏輯(單元測試直接用真物品驗證) ----

	/** 預設不存的隨身物品種類；不是隨身物品回傳 null。 */
	static StashPlan.Carry carry(ItemStack s) {
		boolean weapon = s.has(DataComponents.WEAPON) || s.has(DataComponents.BLOCKS_ATTACKS) || s.has(DataComponents.PIERCING_WEAPON)
			|| s.has(DataComponents.KINETIC_WEAPON);
		return StashPlan.carry(Inv.id(s), new StashPlan.Traits(s.has(DataComponents.TOOL), weapon, Inv.isArmor(s),
			s.has(DataComponents.FOOD)));
	}

	/**
	 * 主背包每一格要存幾個：符合 {@code forces} 的、或不是隨身物品的整格可存；再依 {@code keeps} 由快捷列往後保留。
	 */
	static int[] storeAmounts(List<ItemStack> main, List<Keep> keeps, List<Force> forces) {
		int[] amounts = new int[main.size()];
		for (int i = 0; i < main.size(); i++) {
			ItemStack s = main.get(i);
			if (s.isEmpty()) continue;
			boolean forced = forces.stream().anyMatch(f -> Inv.matches(s, f.item(), f.matcher()));
			if (forced || carry(s) == null) amounts[i] = s.getCount();
		}
		for (Keep k : keeps) {
			int budget = k.count();
			for (int i = 0; i < main.size() && budget > 0; i++) {
				if (amounts[i] <= 0 || !Inv.matches(main.get(i), k.item(), k.matcher())) continue;
				int keep = Math.min(budget, amounts[i]);
				amounts[i] -= keep;
				budget -= keep;
			}
		}
		return amounts;
	}

	/** 保存獨立的物品快照，以原版 26.3 ItemStack.isSameItemSameComponents 判斷能否合併。 */
	private record StackComponents(ItemStack stack) {
		@Override
		public boolean equals(Object other) {
			return other instanceof StackComponents c && ItemStack.isSameItemSameComponents(stack, c.stack);
		}

		@Override
		public int hashCode() {
			return ItemStack.hashItemAndComponents(stack);
		}
	}

	private static StashPlan.StackKey stackKey(ItemStack stack) {
		return new StashPlan.StackKey(Inv.id(stack), new StackComponents(stack.copy()));
	}

	/** 要存的相容堆疊，照背包順序。 */
	private List<StashPlan.Load> loads(Inventory inv) {
		return toStore(inv, keeps, forces);
	}

	/** 背包裡要存的物品；工具開任務前用來判斷有沒有東西可存。 */
	public static List<StashPlan.Load> toStore(Inventory inv, List<Keep> keeps, List<Force> forces) {
		return loads(mainStacks(inv), keeps, forces);
	}

	static List<StashPlan.Load> loads(List<ItemStack> main, List<Keep> keeps, List<Force> forces) {
		int[] amounts = storeAmounts(main, keeps, forces);
		Map<StashPlan.StackKey, Integer> counts = new LinkedHashMap<>(), stacks = new LinkedHashMap<>();
		for (int i = 0; i < main.size(); i++) {
			if (amounts[i] <= 0) continue;
			ItemStack s = main.get(i);
			StashPlan.StackKey key = stackKey(s);
			counts.merge(key, amounts[i], Integer::sum);
			stacks.putIfAbsent(key, s.getMaxStackSize());
		}
		List<StashPlan.Load> out = new ArrayList<>();
		counts.forEach((key, n) -> out.add(new StashPlan.Load(key, n, stacks.get(key))));
		return out;
	}

	private static List<ItemStack> mainStacks(Inventory inv) {
		List<ItemStack> out = new ArrayList<>(Inv.MAIN_SIZE);
		for (int i = 0; i < Inv.MAIN_SIZE; i++) out.add(inv.getItem(i));
		return out;
	}

	// ---- 找箱子 ----

	/**
	 * {@code radius} 格內近的先、最多 {@link #MAX_CHESTS} 個可用的箱子。雙箱兩格都要符合所有權才用，只留較近那一格；
	 * 蓋子被擋住(上方實心方塊或坐著貓，javap 26.3 {@code ChestBlock.isChestBlockedAt}，雙箱任一半被擋就打不開)的列為跳過。
	 *
	 * @param others false 時只用自己放的箱子
	 */
	public static Found find(Kit kit, Minecraft mc, int radius, boolean others) {
		List<BlockPos> scanned = BlockScan.scan(mc, Stations.blocks(Station.sortedStorage()), radius, MAX_CHESTS * 2,
			others ? null : kit.guard::isOwned);
		List<BlockPos> usable = new ArrayList<>();
		Map<BlockPos, String> skipped = new LinkedHashMap<>();
		Set<BlockPos> seen = new HashSet<>();
		for (BlockPos p : scanned) {
			if (!seen.add(p) || usable.size() >= MAX_CHESTS) continue;
			BlockState st = mc.level.getBlockState(p);
			List<BlockPos> halves = new ArrayList<>(List.of(p));
			BlockPos other = connectedHalf(p, st);
			if (other != null) {
				seen.add(other);
				halves.add(other);
			}
			if (!others && !ownsStorage(kit, mc.level, p, st)) continue;
			if (st.getBlock() instanceof ChestBlock && halves.stream().anyMatch(h -> ChestBlock.isChestBlockedAt(mc.level, h))) {
				skipped.put(p, "lid_blocked");
				continue;
			}
			usable.add(p);
		}
		return new Found(usable, skipped);
	}

	private static BlockPos connectedHalf(BlockPos pos, BlockState state) {
		return state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
			? ChestBlock.getConnectedBlockPos(pos, state) : null;
	}

	private static boolean ownsStorage(Kit kit, Level level, BlockPos pos, BlockState state) {
		if (!kit.guard.isOwned(level, pos, state)) return false;
		BlockPos other = connectedHalf(pos, state);
		return other == null || kit.guard.isOwned(level, other);
	}
}
