package blockagent.game.tasks.station;


import blockagent.game.tasks.ContainerTask;
import blockagent.game.tasks.MenuOps;
import blockagent.game.tasks.Moves;
import blockagent.core.items.Recipes;
import blockagent.core.items.Recipes.FurnaceKind;
import blockagent.core.items.SmeltBatches;
import blockagent.core.items.WorkstationPolicy;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.world.RuleGuard;
import blockagent.mcp.ErrorCode;
import blockagent.mcp.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 熔煉與爐子存取(docs/SPEC.md §4 熔煉)：{@code smelt} 把原料與燃料分批放進附近最多 {@link #MAX_FURNACES} 座熔爐就結束，
 * 不等燒完；放進去的批次記在 {@link Agent#smelting}，之後用 {@code list}/{@code take} 回來查看與收取。
 * 繼承 {@link ContainerTask} 共用開啟、同步與反射恢復流程。
 */
public final class SmeltTask extends ContainerTask {
	public enum Mode {SMELT, LIST, TAKE}

	/** 一次最多分到幾座熔爐(實測調校：常見爐陣 4–8 座；再多時來回走訪的時間會蓋過平行燒省下的時間)。 */
	public static final int MAX_FURNACES = 8;
	/** 找爐半徑(格)。 */
	public static final int SEARCH_RADIUS = 32;
	/** 找爐時最多列出幾座候選(比 {@link #MAX_FURNACES} 多留一些給被佔用的爐子)。 */
	private static final int MAX_CANDIDATES = 24;
	/**
	 * 取完產物後等經驗球被吸收的 tick(實測調校：原版玩家每 2 tick 吸一顆經驗球，一爐產物的經驗多半分成 1–3 顆，
	 * 再加上伺服器生成經驗球到客戶端同步經驗值的延遲)。
	 */
	static final int XP_SETTLE_TICKS = 20;

	private enum CustomPhase {FIND, PLACE, NEXT, SETTLE}

	private final Mode mode;
	private final Item input;
	private final Item result;
	private final int count;
	private final Item fuel;
	private final int burnTicks;
	private final int unit;
	private final List<FurnaceKind> supported;
	private final Set<Item> pullOffhandKeep;
	/** SMELT：依優先序排好的候選爐；LIST/TAKE：要走訪的爐子。 */
	private final List<BlockPos> targets;
	private final boolean takeAll;
	private int nextTarget;
	private BlockPos furnace;
	private CustomPhase customPhase = CustomPhase.FIND;
	private int customWaitTicks;
	private boolean placingOwn;
	/** 自己放的熔爐放不成或用不了，就不再從背包放下一座。 */
	private boolean placeFailed;

	// SMELT 累計
	private int remaining;
	private int fuelPut;
	private int used;
	private long maxReadyTicks;
	private final List<String> perFurnace = new ArrayList<>();
	private final List<String> skipped = new ArrayList<>();
	private final Map<String, Integer> collected = new LinkedHashMap<>();
	private final List<BlockPos> placedFurnaces = new ArrayList<>();

	// LIST/TAKE 累計
	private final Map<String, Integer> took = new LinkedHashMap<>();
	private final List<String> pending = new ArrayList<>();
	private final List<String> notVisited = new ArrayList<>();
	private int startXp;
	private boolean outputLeft;
	private String finishText;

	/** {@code smelt}：{@code furnaces} 為開工時依優先序列出的候選(可空，空時從背包放一座)。 */
	public SmeltTask(Agent agent, Item input, Item result, int count, Item fuel, List<BlockPos> furnaces,
					 List<FurnaceKind> supported, Set<Item> pullOffhandKeep) {
		super(agent, "smelt");
		this.mode = Mode.SMELT;
		this.input = input;
		this.result = result;
		this.count = count;
		this.remaining = count;
		this.fuel = fuel;
		this.burnTicks = Recipes.burnTicks(BuiltInRegistries.ITEM.getKey(fuel).toString(), true);
		this.unit = WorkstationPolicy.smeltUnit(burnTicks, input.getDefaultMaxStackSize());
		this.targets = List.copyOf(furnaces);
		this.takeAll = false;
		this.supported = supported == null || supported.isEmpty() ? List.of(FurnaceKind.FURNACE) : List.copyOf(supported);
		this.pullOffhandKeep = pullOffhandKeep == null ? null : Set.copyOf(pullOffhandKeep);
	}

	/** {@code list}/{@code take}：{@code takeAll} 時依序走訪 {@code targets}(登記過的批次)，否則只看那一座。 */
	public SmeltTask(Agent agent, Mode mode, List<BlockPos> targets, boolean takeAll) {
		super(agent, "smelt");
		this.mode = mode;
		this.input = null;
		this.result = null;
		this.count = 0;
		this.fuel = null;
		this.burnTicks = 0;
		this.unit = 1;
		this.supported = List.of();
		this.pullOffhandKeep = null;
		this.targets = List.copyOf(targets);
		this.takeAll = takeAll;
	}

	public static boolean isFurnaceBlock(BlockState st) {
		return furnaceKind(st) != null;
	}

	public static FurnaceKind furnaceKind(BlockState st) {
		if (st.is(Blocks.BLAST_FURNACE)) return FurnaceKind.BLAST_FURNACE;
		if (st.is(Blocks.SMOKER)) return FurnaceKind.SMOKER;
		if (st.is(Blocks.FURNACE)) return FurnaceKind.FURNACE;
		return null;
	}

	private static Block blockFor(FurnaceKind kind) {
		return switch (kind) {
			case BLAST_FURNACE -> Blocks.BLAST_FURNACE;
			case SMOKER -> Blocks.SMOKER;
			case FURNACE -> Blocks.FURNACE;
		};
	}

	/**
	 * 依配方支援的爐種與優先序列出 {@link #SEARCH_RADIUS} 格內的熔爐；別人的(不是自己的、也沒放著自己的批次)
	 * 正在燒的不列入(有人在用)。
	 */
	public static List<BlockPos> findFurnaces(Agent agent, Minecraft mc, List<FurnaceKind> supported) {
		List<Block> blocks = new ArrayList<>(supported.size());
		for (FurnaceKind k : supported) blocks.add(blockFor(k));
		List<BlockPos> found = Moves.scan(mc, blocks, SEARCH_RADIUS, MAX_CANDIDATES, p -> true);
		BlockPos me = mc.player.blockPosition();
		String dim = RuleGuard.dim(mc.level);
		List<Recipes.FurnaceCandidate<BlockPos>> candidates = new ArrayList<>(found.size());
		for (BlockPos p : found) {
			BlockState st = mc.level.getBlockState(p);
			FurnaceKind k = furnaceKind(st);
			if (k == null) continue;
			boolean owned = agent.guard.isOwned(p);
			boolean mine = owned || agent.smelting.get(dim, p.asLong()) != null;
			if (!mine && st.hasProperty(BlockStateProperties.LIT) && st.getValue(BlockStateProperties.LIT)) continue;
			candidates.add(new Recipes.FurnaceCandidate<>(p.immutable(), k, owned, p.distSqr(me)));
		}
		return Recipes.orderFurnaces(candidates, supported);
	}

	private static int cookTicks(FurnaceKind kind) {
		return WorkstationPolicy.cookTicks(kind != FurnaceKind.FURNACE);
	}

	@Override
	public String describe() {
		return switch (mode) {
			case SMELT -> "熔煉 " + name(input) + " → " + name(result);
			case LIST -> "查看熔爐";
			case TAKE -> "取出熔爐產物";
		};
	}

	@Override
	public Progress hudProgress() {
		if (mode == Mode.SMELT) return new Progress(count - remaining, count);
		return takeAll ? new Progress(Math.min(nextTarget, targets.size()), targets.size()) : null;
	}

	@Override
	public String progress() {
		// 結束時 task_done 會接上結果(placed、took 等)，這裡的計數只在進行中附上
		if (mode == Mode.SMELT) {
			return Kv.of().put("input", Inv.id(input)).putIf(running(), "placed", (count - remaining) + "/" + count)
				.putIf(running(), "furnaces", used).toString();
		}
		Kv kv = Kv.of().put("action", mode.name().toLowerCase(java.util.Locale.ROOT));
		if (takeAll) kv.putIf(running(), "furnaces", Math.min(nextTarget, targets.size()) + "/" + targets.size());
		else kv.put("pos", Fmt.pos(targets.getFirst()));
		return kv.putIf(running() && !took.isEmpty(), "took", Kv.counts(took)).toString();
	}

	@Override
	protected void start(Minecraft mc) {
		if (pullOffhandKeep != null && !mc.player.getOffhandItem().isEmpty()) {
			if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
			if (!Inv.pullOffhandToMain(mc, s -> pullOffhandKeep.contains(s.getItem()))) {
				fail(ErrorCode.MISSING_MATERIALS, "a needed item is in the offhand and the main inventory is full",
					"drop or store one item, then smelt again");
				return;
			}
		}
		startXp = mc.player.totalExperience;
		containerPhase = ContainerPhase.CUSTOM;
		customPhase = mode == Mode.SMELT ? CustomPhase.FIND : CustomPhase.NEXT;
	}

	@Override
	protected boolean isExpectedMenu(AbstractContainerMenu menu) {
		return menu instanceof AbstractFurnaceMenu;
	}

	@Override
	protected String openTimeoutReason() {
		return "could not open the furnace at " + Fmt.pos(containerPos);
	}

	@Override
	protected void onOpenFailed(Minecraft mc) {
		if (mode == Mode.SMELT || takeAll) {
			skipVisit(mc, "cannot_open");
			return;
		}
		super.onOpenFailed(mc);
	}

	@Override
	protected void onWalkFailed(Minecraft mc) {
		if (mode == Mode.SMELT || takeAll) {
			skipVisit(mc, "unreachable");
			return;
		}
		fail(ErrorCode.PATH_BLOCKED, "cannot reach the furnace at " + Fmt.pos(furnace));
	}

	/** 這座去不了或開不了：記下原因換下一座。 */
	private void skipVisit(Minecraft mc, String why) {
		(mode == Mode.SMELT ? skipped : notVisited).add(Fmt.pos(furnace) + " " + why);
		if (placedFurnaces.contains(furnace)) placeFailed = true;
		closeAndCustom(mc);
		customPhase = mode == Mode.SMELT ? CustomPhase.FIND : CustomPhase.NEXT;
	}

	@Override
	protected void onMenuClosedUnexpectedly(Minecraft mc) {
		if (mode == Mode.SMELT) {
			fail(ErrorCode.INTERRUPTED, "furnace screen was closed at " + Fmt.pos(furnace)
				+ (used > 0 ? "; already loaded: " + smeltSummary().toString() : ""));
			return;
		}
		fail(ErrorCode.INTERRUPTED, "furnace screen was closed at " + Fmt.pos(furnace)
			+ (took.isEmpty() ? "" : "; took=" + Kv.counts(took)));
	}

	@Override
	protected void tickCustom(Minecraft mc) {
		switch (customPhase) {
			case FIND -> findNext(mc);
			case PLACE -> placeOwn(mc);
			case NEXT -> visitNext(mc);
			case SETTLE -> {
				if (customWaitTicks++ >= XP_SETTLE_TICKS) done(takeSummary(mc));
			}
		}
	}

	// ---- smelt：找爐、放爐 ----

	private void findNext(Minecraft mc) {
		if (remaining <= 0 || used >= MAX_FURNACES || fuelAvailable(mc) <= 0) {
			finishSmelt();
			return;
		}
		while (nextTarget < targets.size()) {
			BlockPos p = targets.get(nextTarget++);
			FurnaceKind k = furnaceKind(mc.level.getBlockState(p));
			if (k == null || !supported.contains(k)) continue;
			furnace = p;
			beginContainer(mc, p);
			return;
		}
		boolean canPlace = !placeFailed && supported.contains(FurnaceKind.FURNACE) && Inv.count(mc.player, Items.FURNACE) > 0;
		if (canPlace) {
			customPhase = CustomPhase.PLACE;
			customWaitTicks = 0;
		} else {
			finishSmelt();
		}
	}

	private void placeOwn(Minecraft mc) {
		if (customWaitTicks++ == 0) {
			BlockPos spot = Moves.findPlaceSpot(mc, p -> agent.guard.canPlaceInto(mc.level, p).allowed());
			if (spot == null || !Inv.selectInHand(mc, s -> s.is(Items.FURNACE))) {
				if (spot == null) skipped.add("from_inventory no_place_spot");
				placeFailed = true;
				finishSmelt();
				return;
			}
			Moves.useOn(mc, spot.below(), Direction.UP);
			furnace = spot;
			placingOwn = true;
		} else if (mc.level.getBlockState(furnace).is(Blocks.FURNACE)) {
			placedFurnaces.add(furnace);
			placingOwn = false;
			beginContainer(mc, furnace);
		} else if (customWaitTicks > 20) {
			placingOwn = false;
			placeFailed = true;
			skipped.add("from_inventory place_failed");
			finishSmelt();
		}
	}

	/** 身上還能拿來當燃料的數量(燃料就是原料時扣掉還沒放的原料)。 */
	private int fuelAvailable(Minecraft mc) {
		return Inv.count(mc.player, fuel) - (fuel == input ? remaining : 0);
	}

	private void finishSmelt() {
		if (used == 0) {
			String busyNote = skipped.isEmpty() ? "" : " (" + String.join("; ", skipped) + ")";
			fail(ErrorCode.NO_STATION, targets.isEmpty() && placedFurnaces.isEmpty()
					? "no usable furnace within " + SEARCH_RADIUS + " blocks or in inventory" + busyNote
					: "nearby furnaces are busy" + busyNote + " and none could be placed from inventory",
				"collect with smelt action=take, or place another furnace");
			return;
		}
		done(smeltSummary().put("hint", "come back with smelt action=take (no x,y,z) after ready_in").toString());
	}

	private Kv smeltSummary() {
		Kv kv = Kv.of().put("placed", Inv.id(input) + ":" + (count - remaining)).put("fuel", Inv.id(fuel) + ":" + fuelPut)
			.put("ready_in", SmeltBatches.seconds(maxReadyTicks) + "s").put("furnaces", used);
		kv.quoted("per_furnace", String.join("; ", perFurnace));
		if (remaining > 0) kv.put("left", Inv.id(input) + ":" + remaining);
		if (!collected.isEmpty()) kv.put("collected", Kv.counts(collected));
		if (!skipped.isEmpty()) kv.quoted("skipped", String.join("; ", skipped));
		if (!placedFurnaces.isEmpty()) kv.put("placed_furnace", String.join(";", placedFurnaces.stream().map(Fmt::pos).toList()));
		return kv;
	}

	// ---- list/take：走訪 ----

	private void visitNext(Minecraft mc) {
		String dim = RuleGuard.dim(mc.level);
		while (nextTarget < targets.size()) {
			BlockPos p = targets.get(nextTarget++);
			furnace = p;
			if (!mc.level.isLoaded(p)) {
				notVisited.add(Fmt.pos(p) + " not_loaded");
				continue;
			}
			if (!isFurnaceBlock(mc.level.getBlockState(p))) {
				if (!takeAll) {
					fail(ErrorCode.NOT_FOUND, "no furnace at " + Fmt.pos(p) + " any more");
					return;
				}
				agent.smelting.remove(dim, p.asLong());
				notVisited.add(Fmt.pos(p) + " gone");
				continue;
			}
			beginContainer(mc, p);
			return;
		}
		finishTake(mc);
	}

	private void finishTake(Minecraft mc) {
		if (!took.isEmpty()) {
			customPhase = CustomPhase.SETTLE;
			customWaitTicks = 0;
			containerPhase = ContainerPhase.CUSTOM;
			return;
		}
		done(takeSummary(mc));
	}

	private String takeSummary(Minecraft mc) {
		if (!takeAll && finishText != null) {
			if (mode == Mode.LIST || took.isEmpty()) return finishText;
			return Kv.of().raw(finishText).put("xp", mc.player.totalExperience - startXp).toString();
		}
		Kv kv = Kv.of().put("took", Kv.counts(took)).put("xp", mc.player.totalExperience - startXp)
			.put("furnaces", targets.size());
		if (!pending.isEmpty()) kv.quoted("pending", String.join("; ", pending));
		if (!notVisited.isEmpty()) kv.quoted("not_visited", String.join("; ", notVisited));
		if (outputLeft) kv.put("note", "inventory full; some output remains");
		return kv.toString();
	}

	@Override
	protected void work(Minecraft mc) {
		AbstractFurnaceMenu m = (AbstractFurnaceMenu) mc.player.containerMenu;
		switch (mode) {
			case LIST -> {
				finishText = furnaceSnapshot(mc, m, null).toString();
				refreshBatch(mc, m);
				finishContainer();
			}
			case TAKE -> workTake(mc, m);
			case SMELT -> workSmelt(mc, m);
		}
	}

	private void workTake(Minecraft mc, AbstractFurnaceMenu m) {
		String tookText = "none";
		ItemStack out = m.getSlot(2).getItem();
		if (!out.isEmpty()) {
			Item outItem = out.getItem();
			int got = takeOutput(mc, m);
			if (got > 0) {
				took.merge(Inv.id(outItem), got, Integer::sum);
				tookText = Inv.id(outItem) + ":" + got;
			}
			if (!m.getSlot(2).getItem().isEmpty()) outputLeft = true;
		}
		SmeltBatches.Batch b = refreshBatch(mc, m);
		if (takeAll) {
			if (b != null) pending.add(batchText(b, mc.level.getGameTime()));
			closeAndCustom(mc);
			customPhase = CustomPhase.NEXT;
			return;
		}
		Kv kv = furnaceSnapshot(mc, m, tookText);
		if (!m.getSlot(2).getItem().isEmpty() && !out.isEmpty()) kv.put("note", "inventory full; some output remains");
		finishText = kv.toString();
		finishContainer();
	}

	/** Shift 取出產物格(原版 FurnaceResultSlot 取出時一併給經驗)，回傳實際進背包的數量。 */
	private static int takeOutput(Minecraft mc, AbstractFurnaceMenu m) {
		Item outItem = m.getSlot(2).getItem().getItem();
		int before = Inv.count(mc.player, outItem);
		MenuOps.quickMove(mc, m, 2);
		return Math.max(0, Inv.count(mc.player, outItem) - before);
	}

	/**
	 * 依爐內實況更新登記的批次：原料與產物都空了就結案移除，原料被換成別的也移除(不再是自己的)，
	 * 否則照剩下的原料與目前進度重算預估時間。回傳仍在燒的批次(沒有則 null)。
	 */
	private SmeltBatches.Batch refreshBatch(Minecraft mc, AbstractFurnaceMenu m) {
		String dim = RuleGuard.dim(mc.level);
		long key = furnace.asLong();
		SmeltBatches.Batch b = agent.smelting.get(dim, key);
		if (b == null) return null;
		ItemStack in = m.getSlot(0).getItem();
		if (in.isEmpty() || !Inv.id(in).equals(b.input())) {
			// 燒完但產物還在(背包滿或只是查看)：留著登記，下次 take 再收
			if (in.isEmpty() && !m.getSlot(2).getItem().isEmpty()) return b;
			agent.smelting.remove(dim, key);
			return null;
		}
		long now = mc.level.getGameTime();
		SmeltBatches.Batch nb = new SmeltBatches.Batch(dim, key, b.furnace(), b.input(), b.result(), in.getCount(), b.cookTicks(),
			SmeltBatches.readyAt(now, in.getCount(), b.cookTicks(), m.getBurnProgress()));
		agent.smelting.put(nb);
		return nb;
	}

	/** 批次的一行描述，例如 {@code 1,64,2 blast_furnace raw_iron:8 -> iron_ingot ready_in=30s}。 */
	public static String batchText(SmeltBatches.Batch b, long now) {
		long t = b.readyInTicks(now);
		return Fmt.pos(BlockPos.of(b.pos())) + " " + b.furnace() + " " + b.input() + ":" + b.count() + " -> " + b.result()
			+ (t > 0 ? " ready_in=" + SmeltBatches.seconds(t) + "s" : " ready");
	}

	// ---- smelt：檢查一座並放料 ----

	private void workSmelt(Minecraft mc, AbstractFurnaceMenu m) {
		String dim = RuleGuard.dim(mc.level);
		boolean own = agent.guard.isOwned(furnace) || placedFurnaces.contains(furnace);
		boolean mine = own || agent.smelting.get(dim, furnace.asLong()) != null;
		ItemStack in = m.getSlot(0).getItem(), f = m.getSlot(1).getItem(), out = m.getSlot(2).getItem();
		boolean fuelOther = !f.isEmpty() && f.getItem() != fuel;
		boolean outTakable = mine && canReceive(mc.player, out);
		// 產物會先收走，所以產物格「收得走」也算空
		boolean clearFuel = fuelOther && canClearOwnLeftoverFuel(own, m.isLit(), in.isEmpty(), out.isEmpty() || outTakable, true,
			canReceive(mc.player, f));
		String busy = WorkstationPolicy.furnaceBusyReason(mine, m.isLit(), in.isEmpty(), out.isEmpty(), outTakable, !fuelOther || clearFuel);
		if (busy == null && !out.isEmpty()) {
			// 自己的爐子裡上次燒好的東西：先收走再放新的
			Item outItem = out.getItem();
			int got = takeOutput(mc, m);
			if (got > 0) collected.merge(Inv.id(outItem), got, Integer::sum);
			out = m.getSlot(2).getItem();
			if (!out.isEmpty()) busy = "output";
		}
		if (busy == null && clearFuel) {
			MenuOps.quickMove(mc, m, 1);
			f = m.getSlot(1).getItem();
			if (!f.isEmpty()) busy = "fuel";
		}
		if (busy != null) {
			skipped.add(describeBusy(furnace, busy, in, f, out));
			if (placedFurnaces.contains(furnace)) placeFailed = true;
			nextFurnace(mc);
			return;
		}
		int fuelRoom = m.getSlot(1).getMaxStackSize(new ItemStack(fuel)) - (f.isEmpty() ? 0 : f.getCount());
		int fuels = Math.min(fuelRoom, fuelAvailable(mc));
		int cap = Math.min(m.getSlot(0).getMaxStackSize(new ItemStack(input)), WorkstationPolicy.itemsForFuel(fuels, burnTicks));
		if (cap <= 0) {
			skipped.add(describeBusy(furnace, fuelAvailable(mc) <= 0 ? "no_fuel" : "fuel_full", in, f, out));
			nextFurnace(mc);
			return;
		}
		FurnaceKind kind = furnaceKind(mc.level.getBlockState(furnace));
		int allot = WorkstationPolicy.splitSmelt(remaining, unit, lanes(mc, kind, cap))[0];
		if (allot <= 0) {
			nextFurnace(mc);
			return;
		}
		int putIn = MenuOps.placeInto(mc, m, 0, s -> s.getItem() == input, allot);
		if (putIn <= 0) {
			skipped.add(Fmt.pos(furnace) + " input_rejected");
			nextFurnace(mc);
			return;
		}
		int needFuel = fuelNeeded(fuel, putIn);
		int putFuel = MenuOps.placeInto(mc, m, 1, s -> s.getItem() == fuel, needFuel);
		if (putFuel <= 0) {
			// 燃料放不進去：原料拿回來，不留一爐沒燃料的原料
			MenuOps.quickMove(mc, m, 0);
			skipped.add(describeBusy(furnace, "fuel_rejected", in, f, out));
			nextFurnace(mc);
			return;
		}
		int cook = cookTicks(kind);
		long now = mc.level.getGameTime();
		long ready = (long) putIn * cook;
		String furnaceId = RuleGuard.shortId(mc.level.getBlockState(furnace));
		agent.smelting.put(new SmeltBatches.Batch(dim, furnace.asLong(), furnaceId, Inv.id(input), Inv.id(result), putIn, cook,
			now + ready));
		remaining -= putIn;
		fuelPut += putFuel;
		used++;
		maxReadyTicks = Math.max(maxReadyTicks, ready);
		perFurnace.add(Fmt.pos(furnace) + " " + furnaceId + " " + (own ? "own" : Fmt.owner(agent, furnace, mc.level.getBlockState(furnace)))
			+ " " + Inv.id(input) + ":" + putIn + " " + Inv.id(fuel) + ":" + putFuel
			+ (putFuel < needFuel ? " fuel_short" : "") + " ready_in=" + SmeltBatches.seconds(ready) + "s");
		nextFurnace(mc);
	}

	/** 這座(容量 {@code cap})排第一，其餘還沒看過的候選先當空爐估，決定這座分幾件。 */
	private List<WorkstationPolicy.SmeltLane> lanes(Minecraft mc, FurnaceKind kind, int cap) {
		List<WorkstationPolicy.SmeltLane> lanes = new ArrayList<>();
		lanes.add(new WorkstationPolicy.SmeltLane(cookTicks(kind), cap));
		int fuelStack = new ItemStack(fuel).getMaxStackSize();
		int emptyCap = Math.min(input.getDefaultMaxStackSize(), WorkstationPolicy.itemsForFuel(fuelStack, burnTicks));
		for (int i = nextTarget; i < targets.size() && lanes.size() < MAX_FURNACES - used; i++) {
			FurnaceKind k = furnaceKind(mc.level.getBlockState(targets.get(i)));
			if (k != null && supported.contains(k)) lanes.add(new WorkstationPolicy.SmeltLane(cookTicks(k), emptyCap));
		}
		return lanes;
	}

	private void nextFurnace(Minecraft mc) {
		closeAndCustom(mc);
		customPhase = CustomPhase.FIND;
	}

	private Kv furnaceSnapshot(Minecraft mc, AbstractFurnaceMenu m, String tookText) {
		Kv kv = Kv.of().put("furnace", RuleGuard.shortId(mc.level.getBlockState(furnace)));
		if (tookText != null) kv.put("took", tookText);
		kv.put("in", Fmt.item(m.getSlot(0).getItem()))
			.put("fuel", Fmt.item(m.getSlot(1).getItem()))
			.put("out", Fmt.item(m.getSlot(2).getItem()))
			.put("lit", m.isLit());
		if (tookText == null) kv.put("progress", Math.round(m.getBurnProgress() * 100) + "%");
		return kv;
	}

	@Override
	protected void onClosed(Minecraft mc) {
		finishTake(mc);
	}

	/** 自己擁有且已熄火的空熔爐，只有燃料格殘留別種燃料時可自動取回(純邏輯，供單元測試直接驗證)。 */
	public static boolean canClearOwnLeftoverFuel(boolean ownFurnace, boolean lit, boolean inputEmpty, boolean outputEmpty,
											boolean fuelBlocked, boolean canReceive) {
		return ownFurnace && !lit && inputEmpty && outputEmpty && fuelBlocked && canReceive;
	}

	private static boolean canReceive(net.minecraft.world.entity.player.Player player, ItemStack stack) {
		if (stack.isEmpty()) return false;
		if (Inv.freeSlots(player) > 0) return true;
		var inv = player.getInventory();
		int space = 0;
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			ItemStack slot = inv.getItem(i);
			if (ItemStack.isSameItemSameComponents(slot, stack)) {
				space += Math.max(0, slot.getMaxStackSize() - slot.getCount());
				if (space >= stack.getCount()) return true;
			}
		}
		return false;
	}

	private static String describeBusy(BlockPos pos, String why, ItemStack in, ItemStack f, ItemStack out) {
		List<String> parts = new ArrayList<>();
		if (!in.isEmpty()) parts.add("in=" + Inv.id(in) + ":" + in.getCount());
		if (!f.isEmpty()) parts.add("fuel=" + Inv.id(f) + ":" + f.getCount());
		if (!out.isEmpty()) parts.add("out=" + Inv.id(out) + ":" + out.getCount());
		return Fmt.pos(pos) + " " + why + (parts.isEmpty() ? "" : "[" + String.join(",", parts) + "]");
	}

	@Override
	protected void onResume(Minecraft mc) {
		if (containerPhase == ContainerPhase.CUSTOM && customPhase == CustomPhase.PLACE) {
			markOpenedContainer(false);
			if (placingOwn && furnace != null && mc.level.getBlockState(furnace).is(Blocks.FURNACE)) {
				placedFurnaces.add(furnace);
				placingOwn = false;
				beginContainer(mc, furnace);
			} else {
				customWaitTicks = placingOwn && furnace != null ? Math.max(customWaitTicks, 1) : 0;
			}
			return;
		}
		super.onResume(mc);
	}

	/** 依燃燒時間算需要幾個燃料(S4.4、S4.2e：高爐與煙燻爐燃燒時間折半但速度兩倍，燃料總數相同)。 */
	public static int fuelNeeded(Item fuel, int items) {
		int burn = Recipes.burnTicks(BuiltInRegistries.ITEM.getKey(fuel).toString(), true);
		return Math.max(1, (items * WorkstationPolicy.FURNACE_COOK_TICKS + burn - 1) / burn);
	}
}
