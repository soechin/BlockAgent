package blockagent.game.tasks.station;


import blockagent.game.step.Kit;
import blockagent.game.scan.BlockScan;
import blockagent.core.result.Outcome;
import blockagent.game.act.Confirm;
import blockagent.game.act.PlaceBlock;
import blockagent.game.step.OpenMenu;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.core.world.Station;
import blockagent.game.scan.Stations;
import blockagent.game.tasks.Task;
import blockagent.game.act.MenuOps;
import blockagent.core.items.Recipes;
import blockagent.core.items.Recipes.FurnaceKind;
import blockagent.core.items.SmeltBatches;
import blockagent.core.items.WorkstationPolicy;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.world.RuleGuard;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 熔煉與爐子存取(docs/SPEC.md §4)：{@code smelt} 把原料與燃料分批放進附近最多 {@link #MAX_FURNACES} 座熔爐就結束，
 * 不等燒完；放進去的批次記在 {@link blockagent.game.world.Carryover#smelting}，之後用 {@code list}/{@code take} 回來查看與收取。
 */
public final class SmeltTask extends Task {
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

	/** 關上一座爐子後隔幾個 tick 再去開下一座：讓伺服器先收到關閉，下一次右鍵才不會被當成還開著畫面(1 tick 即足夠)。 */
	private static final int BETWEEN_FURNACES_TICKS = 1;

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
	/** 正在處理的爐子；處理完(或跳過)就清掉，被打斷後回來接著處理同一座。 */
	private BlockPos furnace;
	/** {@link #furnace} 是正要從背包放下去的那一格，還沒確認放成。 */
	private boolean placingOwn;
	/** 自己放的熔爐放不成或用不了，就不再從背包放下一座。 */
	private boolean placeFailed;

	// SMELT 累計
	private int remaining;
	private int fuelPut;
	private int used;
	private long longestReady;
	private final List<String> perFurnace = new ArrayList<>();
	/** 背包有熔爐但附近沒有能放的格子(見 {@link PlaceBlock#findSpot})。 */
	private static final String NO_PLACE_SPOT = "from_inventory no_place_spot";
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
	private String smeltText;

	// 走訪一座爐子期間
	/** 點了還沒結算的那一輪；下一輪開頭(或被打斷後重開這座爐子時)照爐子與背包的實際內容結算。 */
	private Clicks unconfirmed;
	/** 這次開爐已經收過產物(與清過燃料)：還收不走就不再點。 */
	private boolean tried;
	/** take 這次開爐實際收到的，例如 {@code iron_ingot:6}。 */
	private String tookText;

	/** {@code smelt}：{@code furnaces} 為開工時依優先序列出的候選(可空，空時從背包放一座)。 */
	public SmeltTask(Kit kit, Item input, Item result, int count, Item fuel, List<BlockPos> furnaces,
					 List<FurnaceKind> supported, Set<Item> pullOffhandKeep) {
		super(kit, "smelt");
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
	public SmeltTask(Kit kit, Mode mode, List<BlockPos> targets, boolean takeAll) {
		super(kit, "smelt");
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

	/**
	 * 依配方支援的爐種與優先序列出 {@link #SEARCH_RADIUS} 格內的熔爐；別人的(不是自己的、也沒放著自己的批次)
	 * 正在燒的不列入(有人在用)。
	 */
	public static List<BlockPos> findFurnaces(Kit kit, Minecraft mc, List<FurnaceKind> supported) {
		List<Block> blocks = new ArrayList<>(supported.size());
		for (FurnaceKind k : supported) blocks.addAll(Stations.blocks(Station.ofFurnace(k)));
		List<BlockPos> found = BlockScan.scan(mc, blocks, SEARCH_RADIUS, MAX_CANDIDATES, p -> true);
		BlockPos me = mc.player.blockPosition();
		String dim = RuleGuard.dim(mc.level);
		List<Recipes.FurnaceCandidate<BlockPos>> candidates = new ArrayList<>(found.size());
		for (BlockPos p : found) {
			BlockState st = mc.level.getBlockState(p);
			FurnaceKind k = Stations.furnaceKind(st);
			if (k == null) continue;
			boolean owned = kit.guard.isOwned(p);
			boolean mine = owned || kit.carry.smelting.get(dim, p.asLong()) != null;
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
			if (!kit.hands.emptyOffhand(mc, s -> pullOffhandKeep.contains(s.getItem()))) {
				fail(ErrorCode.MISSING_MATERIALS, "a needed item is in the offhand and the main inventory is full",
					"drop or store one item, then smelt again");
				return;
			}
		}
		startXp = mc.player.totalExperience;
	}

	@Override
	protected Step flow(Minecraft mc) {
		if (mode == Mode.SMELT) return Steps.seq(Steps.loop(this::nextSmelt), _ -> finishSmelt());
		return Steps.seq(
			Steps.loop(this::nextVisit),
			// 取完產物後等經驗球被吸收，回報的 xp 才是實際拿到的
			Steps.defer(() -> took.isEmpty() ? null : Wait.until(_ -> false).atMost(XP_SETTLE_TICKS)));
	}

	@Override
	protected String result(Minecraft mc) {
		return mode == Mode.SMELT ? smeltText : takeSummary(mc);
	}

	/** 走到 {@link #furnace}、打開、做 {@link #work}；多座走訪時這座去不了或開不了就換下一座。 */
	private Step useFurnace() {
		if (furnace == null) return null;
		BlockPos pos = furnace;
		OpenMenu screen = new OpenMenu(this, kit.guard, pos, menu -> menu instanceof AbstractFurnaceMenu)
			.failing("could not open the furnace at " + Fmt.pos(pos))
			.unreachable(() -> Outcome.unmet(ErrorCode.PATH_BLOCKED, "cannot reach the furnace at " + Fmt.pos(pos)))
			.closed(() -> Outcome.changed(ErrorCode.INTERRUPTED, "furnace screen was closed at " + Fmt.pos(pos) + closedNote()));
		Step visit = Steps.mapFailure(Steps.seq(screen.walkAndOpen(), screen.whileOpen(Steps.defer(this::work))), this::skipVisit);
		return Steps.seq(visit, Wait.until(_ -> true).atLeast(BETWEEN_FURNACES_TICKS));
	}

	/** 畫面中途被關掉時，附上已經做到哪裡，與還沒等到伺服器處理完的那一輪。 */
	private String closedNote() {
		String unsure = switch (unconfirmed) {
			case Load l -> "; not confirmed: " + Inv.id(input) + ":" + l.putIn() + " " + Inv.id(fuel) + ":" + l.putFuel() + " sent";
			case Collect c when c.predicted() > 0 -> "; not confirmed: took " + Inv.id(c.item()) + ":" + c.predicted();
			case null, default -> "";
		};
		if (mode == Mode.SMELT) return (used > 0 ? "; already loaded: " + smeltSummary().toString() : "") + unsure;
		return (took.isEmpty() ? "" : "; took=" + Kv.counts(took)) + unsure;
	}

	/** 這座去不了或開不了：多座走訪時記下原因換下一座，只看一座時就是任務失敗。畫面中途被關掉一律失敗。 */
	private Outcome skipVisit(Outcome failure) {
		if (failure.kind() == Outcome.Kind.CHANGED || (mode != Mode.SMELT && !takeAll)) return failure;
		String why = failure.code() == ErrorCode.PATH_BLOCKED ? "unreachable" : "cannot_open";
		(mode == Mode.SMELT ? skipped : notVisited).add(Fmt.pos(furnace) + " " + why);
		if (placedFurnaces.contains(furnace)) placeFailed = true;
		leave(Minecraft.getInstance());
		return Outcome.OK;
	}

	/** 這座處理完了(或不去了)：關上畫面，下一輪換下一座。 */
	private void leave(Minecraft mc) {
		closeOwnMenu(mc);
		furnace = null;
		unconfirmed = null;
	}

	// ---- smelt：找爐、放爐 ----

	/** 下一座要放料的爐子：候選依序用，用完了從背包放一座；放夠了、爐數到上限或沒燃料了回傳 null。 */
	private Step nextSmelt() {
		Minecraft mc = Minecraft.getInstance();
		if (furnace == null && !pickFurnace(mc)) return null;
		return Steps.seq(Steps.defer(this::placeOwn), Steps.defer(this::useFurnace));
	}

	private boolean pickFurnace(Minecraft mc) {
		if (remaining <= 0 || used >= MAX_FURNACES || fuelAvailable(mc) <= 0) return false;
		while (nextTarget < targets.size()) {
			BlockPos p = targets.get(nextTarget++);
			FurnaceKind k = Stations.furnaceKind(mc.level.getBlockState(p));
			if (k == null || !supported.contains(k)) continue;
			furnace = p;
			return true;
		}
		if (placeFailed || !supported.contains(FurnaceKind.FURNACE) || Inv.count(mc.player, Stations.item(Station.FURNACE)) <= 0) return false;
		BlockPos spot = PlaceBlock.findSpot(mc, p -> kit.guard.canPlaceInto(mc.level, p).allowed());
		if (spot == null) {
			skipped.add(NO_PLACE_SPOT);
			placeFailed = true;
			return false;
		}
		furnace = spot;
		placingOwn = true;
		return true;
	}

	/** 把背包裡的熔爐放到 {@link #furnace}；放不成就不再試(也不再從背包放下一座)。 */
	private Step placeOwn() {
		if (!placingOwn) return null;
		Step place = Steps.perform(new PlaceBlock(kit.guard, kit.tracker, kit.hands, furnace, s -> s.is(Stations.item(Station.FURNACE)))
			.unlessAlready(st -> Stations.is(st, Station.FURNACE))
			.failing(ErrorCode.NO_STATION, "no furnace in inventory", "could not place the furnace"));
		return Steps.seq(
			Steps.mapFailure(place, failure -> {
				if (failure.kind() != Outcome.Kind.UNMET) skipped.add("from_inventory place_failed");
				placeFailed = true;
				placingOwn = false;
				furnace = null;
				return Outcome.OK;
			}),
			Steps.run(_ -> {
				if (!placingOwn) return;
				placedFurnaces.add(furnace);
				placingOwn = false;
			}));
	}

	/** 身上還能拿來當燃料的數量(燃料就是原料時扣掉還沒放的原料)。 */
	private int fuelAvailable(Minecraft mc) {
		return Inv.count(mc.player, fuel) - (fuel == input ? remaining : 0);
	}

	private Outcome finishSmelt() {
		if (used == 0) {
			String busyNote = skipped.isEmpty() ? "" : " (" + String.join("; ", skipped) + ")";
			return Outcome.unmet(ErrorCode.NO_STATION, targets.isEmpty() && placedFurnaces.isEmpty()
					? "no usable furnace within " + SEARCH_RADIUS + " blocks or in inventory" + busyNote
					: "nearby furnaces are busy" + busyNote + " and none could be placed from inventory")
				.hint(skipped.contains(NO_PLACE_SPOT) ? PlaceBlock.NO_SPOT_HINT : "collect with smelt action=take, or place another furnace");
		}
		smeltText = smeltSummary().put("hint", "come back with smelt action=take (no x,y,z) after ready_in").toString();
		return Outcome.OK;
	}

	private Kv smeltSummary() {
		Kv kv = Kv.of().put("placed", Inv.id(input) + ":" + (count - remaining)).put("fuel", Inv.id(fuel) + ":" + fuelPut)
			.put("ready_in", SmeltBatches.seconds(longestReady) + "s").put("furnaces", used);
		kv.quoted("per_furnace", String.join("; ", perFurnace));
		if (remaining > 0) kv.put("left", Inv.id(input) + ":" + remaining);
		if (!collected.isEmpty()) kv.put("collected", Kv.counts(collected));
		if (!skipped.isEmpty()) kv.quoted("skipped", String.join("; ", skipped));
		if (!placedFurnaces.isEmpty()) kv.put("placed_furnace", String.join(";", placedFurnaces.stream().map(Fmt::pos).toList()));
		return kv;
	}

	// ---- list/take：走訪 ----

	/** 下一座要看的爐子；沒載入或已經不在的記下來跳過，全部看完回傳 null。 */
	private Step nextVisit() {
		Minecraft mc = Minecraft.getInstance();
		String dim = RuleGuard.dim(mc.level);
		while (furnace == null && nextTarget < targets.size()) {
			BlockPos p = targets.get(nextTarget++);
			if (!mc.level.isLoaded(p)) {
				notVisited.add(Fmt.pos(p) + " not_loaded");
				continue;
			}
			if (Stations.furnaceKind(mc.level.getBlockState(p)) == null) {
				if (!takeAll) return Steps.result(Outcome.lost(ErrorCode.NOT_FOUND, "no furnace at " + Fmt.pos(p) + " any more"));
				kit.carry.smelting.remove(dim, p.asLong());
				notVisited.add(Fmt.pos(p) + " gone");
				continue;
			}
			furnace = p;
		}
		return useFurnace();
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

	/**
	 * 爐子的畫面開著：查看就照畫面回報並關上。取出與放料一輪一輪做：每輪點完先等伺服器處理完({@link Confirm#CLICK_ROUND_TRIP})，
	 * 下一輪開頭照爐子與背包的實際內容結算、決定下一步，做完才關上。點完就關畫面的話，伺服器沒照做時送來的更正
	 * 因畫面編號對不上被丟掉，客戶端背包與回報就停在預測。
	 */
	private Step work() {
		if (mode == Mode.LIST) return Steps.run(mc -> {
			AbstractFurnaceMenu m = (AbstractFurnaceMenu) mc.player.containerMenu;
			finishText = furnaceSnapshot(mc, m, null).toString();
			refreshBatch(mc, m);
			leave(mc);
		});
		return Steps.seq(
			Steps.run(_ -> {
				tried = false;
				tookText = "none";
			}),
			// 每一輪不是點出一輪(之後等伺服器)就是關上這座，迴圈不會空轉
			Steps.loop(() -> furnace == null ? null : Steps.seq(
				Steps.run(mc -> {
					AbstractFurnaceMenu m = (AbstractFurnaceMenu) mc.player.containerMenu;
					if (mode == Mode.TAKE) workTake(mc, m);
					else workSmelt(mc, m);
				}),
				Steps.defer(() -> unconfirmed == null ? null : Wait.until(_ -> true).atLeast(Confirm.CLICK_ROUND_TRIP.ticks())))));
	}

	/** 點了還沒結算的一輪。 */
	private sealed interface Clicks permits Collect, Load, Unload {
	}

	/**
	 * Shift 收產物格(只清燃料、沒收產物時是 {@link #NONE})：收的是什麼、點之前背包有幾個、客戶端預測收到幾個。
	 * 原版 {@code FurnaceResultSlot} 取出時一併給經驗。
	 */
	private record Collect(Item item, int before, int predicted) implements Clicks {
		static final Collect NONE = new Collect(Items.AIR, 0, 0);

		/** 伺服器處理完之後實際進背包的數量：背包實際多出來的，但不超過點擊當下預測的。 */
		int confirmed(Minecraft mc) {
			if (predicted <= 0) return 0;
			return Math.clamp(Inv.count(mc.player, item) - before, 0, predicted);
		}
	}

	/** 放原料與燃料：點之前背包有幾個燃料、預測放進去的原料與燃料、這批要的燃料。燃料放不進去時原料已預測拿回來({@code putFuel} 是 0)。 */
	private record Load(int fuelBefore, int putIn, int putFuel, int needFuel) implements Clicks {
	}

	/** 原料進去了、燃料沒有：把原料拿回來。 */
	private record Unload() implements Clicks {
	}

	private void workTake(Minecraft mc, AbstractFurnaceMenu m) {
		if (unconfirmed instanceof Collect c) {
			int got = c.confirmed(mc);
			if (got > 0) {
				took.merge(Inv.id(c.item()), got, Integer::sum);
				tookText = Inv.id(c.item()) + ":" + got;
			}
		}
		unconfirmed = null;
		if (!tried && !m.getSlot(2).getItem().isEmpty()) {
			tried = true;
			unconfirmed = takeOutput(mc, m);
			return;
		}
		boolean left = tried && !m.getSlot(2).getItem().isEmpty();
		if (left) outputLeft = true;
		SmeltBatches.Batch b = refreshBatch(mc, m);
		if (takeAll) {
			if (b != null) pending.add(batchText(b, mc.level.getGameTime()));
			leave(mc);
			return;
		}
		Kv kv = furnaceSnapshot(mc, m, tookText);
		if (left) kv.put("note", "inventory full; some output remains");
		finishText = kv.toString();
		leave(mc);
	}

	/** Shift 點產物格收進背包；收到幾個等伺服器處理完再結算({@link Collect#confirmed})。 */
	private static Collect takeOutput(Minecraft mc, AbstractFurnaceMenu m) {
		Item outItem = m.getSlot(2).getItem().getItem();
		int before = Inv.count(mc.player, outItem);
		MenuOps.quickMove(mc, m, 2);
		return new Collect(outItem, before, Math.max(0, Inv.count(mc.player, outItem) - before));
	}

	/**
	 * 依爐內實況更新登記的批次：原料與產物都空了就結案移除，原料被換成別的也移除(不再是自己的)，
	 * 否則照剩下的原料與目前進度重算預估時間。回傳仍在燒的批次(沒有則 null)。
	 */
	private SmeltBatches.Batch refreshBatch(Minecraft mc, AbstractFurnaceMenu m) {
		String dim = RuleGuard.dim(mc.level);
		long key = furnace.asLong();
		SmeltBatches.Batch b = kit.carry.smelting.get(dim, key);
		if (b == null) return null;
		ItemStack in = m.getSlot(0).getItem();
		if (in.isEmpty() || !Inv.id(in).equals(b.input())) {
			// 燒完但產物還在(背包滿或只是查看)：留著登記，下次 take 再收
			if (in.isEmpty() && !m.getSlot(2).getItem().isEmpty()) return b;
			kit.carry.smelting.remove(dim, key);
			return null;
		}
		long now = mc.level.getGameTime();
		SmeltBatches.Batch nb = new SmeltBatches.Batch(dim, key, b.furnace(), b.input(), b.result(), in.getCount(), b.cookTicks(),
			SmeltBatches.readyAt(now, in.getCount(), b.cookTicks(), m.getBurnProgress()));
		kit.carry.smelting.put(nb);
		return nb;
	}

	/** 批次的一行描述，例如 {@code 1,64,2 blast_furnace raw_iron:8 -> iron_ingot ready_in=30s}。 */
	public static String batchText(SmeltBatches.Batch b, long now) {
		long t = b.readyInTicks(now);
		return Fmt.pos(BlockPos.of(b.pos())) + " " + b.furnace() + " " + b.input() + ":" + b.count() + " -> " + b.result()
			+ (t > 0 ? " ready_in=" + SmeltBatches.seconds(t) + "s" : " ready");
	}

	// ---- smelt：檢查一座並放料 ----

	/**
	 * 放料的一輪：先結算上一輪。第一輪看這座能不能用，自己的爐子裡有上次的產物或別種殘留燃料就先收走，等伺服器處理完再看一次；
	 * 能用就放原料與剛好夠的燃料，等伺服器處理完，下一輪照爐子與背包的實際內容記成一批({@link #finishLoad})。
	 */
	private void workSmelt(Minecraft mc, AbstractFurnaceMenu m) {
		Clicks last = unconfirmed;
		unconfirmed = null;
		switch (last) {
			case Load l -> {
				finishLoad(mc, m, l);
				return;
			}
			case Unload _ -> {
				skipped.add(describeBusy(furnace, "fuel_rejected", m.getSlot(0).getItem(), m.getSlot(1).getItem(), m.getSlot(2).getItem()));
				leave(mc);
				return;
			}
			case Collect c -> {
				int got = c.confirmed(mc);
				if (got > 0) collected.merge(Inv.id(c.item()), got, Integer::sum);
			}
			case null -> {
			}
		}
		String dim = RuleGuard.dim(mc.level);
		boolean own = kit.guard.isOwned(furnace) || placedFurnaces.contains(furnace);
		boolean mine = own || kit.carry.smelting.get(dim, furnace.asLong()) != null;
		ItemStack in = m.getSlot(0).getItem(), f = m.getSlot(1).getItem(), out = m.getSlot(2).getItem();
		boolean fuelOther = !f.isEmpty() && f.getItem() != fuel;
		String busy;
		if (tried) {
			// 這次開爐已經收過：產物或別種燃料還在就是收不走
			busy = WorkstationPolicy.furnaceBusyReason(mine, m.isLit(), in.isEmpty(), out.isEmpty(), false, !fuelOther);
		} else {
			boolean outTakable = mine && canReceive(mc.player, out);
			// 產物會先收走，所以產物格「收得走」也算空
			boolean clearFuel = fuelOther && canClearOwnLeftoverFuel(own, m.isLit(), in.isEmpty(), out.isEmpty() || outTakable, true,
				canReceive(mc.player, f));
			busy = WorkstationPolicy.furnaceBusyReason(mine, m.isLit(), in.isEmpty(), out.isEmpty(), outTakable, !fuelOther || clearFuel);
			if (busy == null && (!out.isEmpty() || clearFuel)) {
				// 自己的爐子裡上次燒好的東西、上次留下的別種燃料：先收走，等伺服器處理完再放新的
				tried = true;
				unconfirmed = out.isEmpty() ? Collect.NONE : takeOutput(mc, m);
				if (clearFuel) MenuOps.quickMove(mc, m, 1);
				return;
			}
		}
		if (busy != null) {
			skipped.add(describeBusy(furnace, busy, in, f, out));
			if (placedFurnaces.contains(furnace)) placeFailed = true;
			leave(mc);
			return;
		}
		int fuelRoom = m.getSlot(1).getMaxStackSize(new ItemStack(fuel)) - (f.isEmpty() ? 0 : f.getCount());
		int fuels = Math.min(fuelRoom, fuelAvailable(mc));
		int cap = Math.min(m.getSlot(0).getMaxStackSize(new ItemStack(input)), WorkstationPolicy.itemsForFuel(fuels, burnTicks));
		if (cap <= 0) {
			skipped.add(describeBusy(furnace, fuelAvailable(mc) <= 0 ? "no_fuel" : "fuel_full", in, f, out));
			leave(mc);
			return;
		}
		FurnaceKind kind = Stations.furnaceKind(mc.level.getBlockState(furnace));
		int allot = WorkstationPolicy.splitSmelt(remaining, unit, lanes(mc, kind, cap))[0];
		if (allot <= 0) {
			leave(mc);
			return;
		}
		int fuelBefore = Inv.count(mc.player, fuel);
		int putIn = MenuOps.placeInto(mc, m, 0, s -> s.getItem() == input, allot);
		if (putIn <= 0) {
			skipped.add(Fmt.pos(furnace) + " input_rejected");
			leave(mc);
			return;
		}
		int needFuel = fuelNeeded(fuel, putIn);
		int putFuel = MenuOps.placeInto(mc, m, 1, s -> s.getItem() == fuel, needFuel);
		// 燃料放不進去：原料拿回來，不留一爐沒燃料的原料
		if (putFuel <= 0) MenuOps.quickMove(mc, m, 0);
		unconfirmed = new Load(fuelBefore, putIn, putFuel, needFuel);
	}

	/**
	 * 放料等到伺服器處理完之後結算：原料以爐子原料格實際的數量為準，燃料以背包實際少掉的為準(原版熔爐有原料時，
	 * 放進燃料的下一個伺服器 tick 就點火吃掉一個，燃料格不準)，都不超過預測。原料沒進去就略過這座；原料進去了燃料沒有，
	 * 就把原料拿回來。被打斷後重開這座時讀到的也是伺服器送來的內容，那時原料可能已經燒掉一些，算少的部分分給下一座。
	 */
	private void finishLoad(Minecraft mc, AbstractFurnaceMenu m, Load l) {
		ItemStack inNow = m.getSlot(0).getItem();
		int putIn = inNow.getItem() == input ? Math.min(inNow.getCount(), l.putIn()) : 0;
		int spent = l.fuelBefore() - Inv.count(mc.player, fuel) - (fuel == input ? putIn : 0);
		int putFuel = Math.clamp(spent, 0, l.putFuel());
		if (putIn <= 0) {
			skipped.add(l.putFuel() > 0 ? Fmt.pos(furnace) + " input_rejected"
				: describeBusy(furnace, "fuel_rejected", inNow, m.getSlot(1).getItem(), m.getSlot(2).getItem()));
			if (placedFurnaces.contains(furnace)) placeFailed = true;
			leave(mc);
			return;
		}
		if (putFuel <= 0) {
			MenuOps.quickMove(mc, m, 0);
			unconfirmed = new Unload();
			return;
		}
		String dim = RuleGuard.dim(mc.level);
		boolean own = kit.guard.isOwned(furnace) || placedFurnaces.contains(furnace);
		BlockState state = mc.level.getBlockState(furnace);
		int cook = cookTicks(Stations.furnaceKind(state));
		long now = mc.level.getGameTime();
		long ready = (long) putIn * cook;
		String furnaceId = RuleGuard.shortId(state);
		kit.carry.smelting.put(new SmeltBatches.Batch(dim, furnace.asLong(), furnaceId, Inv.id(input), Inv.id(result), putIn, cook,
			now + ready));
		remaining -= putIn;
		fuelPut += putFuel;
		used++;
		longestReady = Math.max(longestReady, ready);
		perFurnace.add(Fmt.pos(furnace) + " " + furnaceId + " " + (own ? "own" : kit.guard.ownerLabel(furnace, state))
			+ " " + Inv.id(input) + ":" + putIn + " " + Inv.id(fuel) + ":" + putFuel
			+ (putFuel < l.needFuel() ? " fuel_short" : "") + " ready_in=" + SmeltBatches.seconds(ready) + "s");
		leave(mc);
	}

	/** 這座(容量 {@code cap})排第一，其餘還沒看過的候選先當空爐估，決定這座分幾件。 */
	private List<WorkstationPolicy.SmeltLane> lanes(Minecraft mc, FurnaceKind kind, int cap) {
		List<WorkstationPolicy.SmeltLane> lanes = new ArrayList<>();
		lanes.add(new WorkstationPolicy.SmeltLane(cookTicks(kind), cap));
		int fuelStack = new ItemStack(fuel).getMaxStackSize();
		int emptyCap = Math.min(input.getDefaultMaxStackSize(), WorkstationPolicy.itemsForFuel(fuelStack, burnTicks));
		for (int i = nextTarget; i < targets.size() && lanes.size() < MAX_FURNACES - used; i++) {
			FurnaceKind k = Stations.furnaceKind(mc.level.getBlockState(targets.get(i)));
			if (k != null && supported.contains(k)) lanes.add(new WorkstationPolicy.SmeltLane(cookTicks(k), emptyCap));
		}
		return lanes;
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

	/** 依燃燒時間算需要幾個燃料(高爐與煙燻爐燃燒時間折半但速度兩倍，燃料總數相同)。 */
	public static int fuelNeeded(Item fuel, int items) {
		int burn = Recipes.burnTicks(BuiltInRegistries.ITEM.getKey(fuel).toString(), true);
		return Math.max(1, (items * WorkstationPolicy.FURNACE_COOK_TICKS + burn - 1) / burn);
	}
}
