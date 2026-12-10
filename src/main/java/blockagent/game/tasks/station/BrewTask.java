package blockagent.game.tasks.station;


import blockagent.core.result.Outcome;
import blockagent.game.act.PlaceBlock;
import blockagent.game.step.OpenMenu;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.core.world.Station;
import blockagent.game.scan.Stations;
import blockagent.game.tasks.Task;
import blockagent.game.act.MenuOps;
import blockagent.game.act.Moves;
import blockagent.core.items.WorkstationPolicy;
import blockagent.core.items.WorkstationPolicy.BrewState;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.inventory.BrewingStandMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BrewingStandBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * 釀造台(docs/SPEC.md S4.2l)：{@code brew} 補烈焰粉、放瓶子與藥材、等釀好再取出；{@code list} 讀內部狀態；
 * {@code take} 取出瓶子格。
 * 槽位(已用 javap 確認 BrewingStandMenu 建構順序)：0–2 瓶子、3 藥材、4 燃料；資料 0=剩餘釀造 tick、1=剩餘燃料次數。
 */
public final class BrewTask extends Task {
	public enum Mode {BREW, LIST, TAKE}


	static final int BOTTLE_SLOTS = 3;
	static final int INGREDIENT_SLOT = 3;
	static final int FUEL_SLOT = 4;

	private final Mode mode;
	private final Item reagent;
	private final Predicate<ItemStack> brewable;
	private final int count;
	private final Predicate<ItemStack> pullOffhandKeep;
	private BlockPos stand;
	private boolean placedOwn;
	/** 做到哪裡(給 AI 看的進度)：check、fuel、bottles、ingredient、wait。 */
	private String phase = "check";
	/** 這座釀造台開工前已確認是空的；放了自己的瓶子以後不再檢查。 */
	private boolean checked;
	/** 瓶子與藥材都放好了，接下來只是等它釀完。 */
	private boolean loaded;
	private final ItemStack[] placed = new ItemStack[BOTTLE_SLOTS];
	private boolean putIngredient;
	private boolean seenBrewing;
	private String finishText;

	/** {@code action=brew}；{@code stand} 為 null 時從背包放一座釀造台。 */
	public BrewTask(Agent agent, BlockPos stand, Item reagent, Predicate<ItemStack> brewable, int count,
					Predicate<ItemStack> pullOffhandKeep) {
		super(agent, "brew");
		this.mode = Mode.BREW;
		this.stand = stand == null ? null : stand.immutable();
		this.reagent = reagent;
		this.brewable = brewable;
		this.count = count;
		this.pullOffhandKeep = pullOffhandKeep;
	}

	/** {@code action=list|take}。 */
	public BrewTask(Agent agent, Mode mode, BlockPos stand) {
		super(agent, "brew");
		this.mode = mode;
		this.stand = stand.immutable();
		this.reagent = null;
		this.brewable = null;
		this.count = 0;
		this.pullOffhandKeep = null;
	}

	public static boolean hasBottles(BlockState st) {
		if (!Stations.is(st, Station.BREWING_STAND)) return false;
		for (var prop : BrewingStandBlock.HAS_BOTTLE) if (st.getValue(prop)) return true;
		return false;
	}

	@Override
	public String describe() {
		return switch (mode) {
			case BREW -> "釀造 " + name(reagent);
			case LIST -> "查看釀造台";
			case TAKE -> "取出釀造台藥水";
		};
	}

	@Override
	public String progress() {
		Kv kv = Kv.of().put("action", mode.name().toLowerCase(Locale.ROOT));
		if (stand != null) kv.put("pos", Fmt.pos(stand));
		if (mode == Mode.BREW) kv.put("ingredient", Inv.id(reagent)).put("phase", phase);
		return kv.toString();
	}

	@Override
	protected void start(Minecraft mc) {
		if (pullOffhandKeep != null && !mc.player.getOffhandItem().isEmpty()) {
			if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
			if (!Inv.pullOffhandToMain(mc, pullOffhandKeep)) {
				fail(ErrorCode.MISSING_MATERIALS, "a needed item is in the offhand and the main inventory is full",
					"drop or store one item, then brew again");
			}
		}
	}

	@Override
	protected Step flow(Minecraft mc) {
		return Steps.seq(Steps.defer(this::placeStand), Steps.defer(this::useStand));
	}

	@Override
	protected String result(Minecraft mc) {
		return finishText == null ? "" : finishText;
	}

	/** 沒指定釀造台就從背包放一座；已經放好的(被打斷後回來)不再放。 */
	private Step placeStand() {
		Minecraft mc = Minecraft.getInstance();
		if (stand != null && (!placedOwn || Stations.is(mc.level.getBlockState(stand), Station.BREWING_STAND))) return null;
		String hint = "craft brewing_stand (blaze_rod + 3 cobblestone)";
		BlockPos spot = Moves.findPlaceSpot(mc, p -> agent.guard.canPlaceInto(mc.level, p).allowed());
		if (spot == null) return Steps.result(Outcome.unmet(ErrorCode.NO_STATION, "no free spot to place the brewing stand").hint(hint));
		stand = spot;
		placedOwn = true;
		return Steps.mapFailure(Steps.perform(new PlaceBlock(agent.guard, agent.tracker, spot, s -> s.is(Stations.item(Station.BREWING_STAND)))
			.unlessAlready(st -> Stations.is(st, Station.BREWING_STAND))
			.failing(ErrorCode.NO_STATION, "no brewing_stand in inventory", "could not place the brewing stand")),
			o -> o.kind() == Outcome.Kind.UNMET ? o.hint(hint) : o);
	}

	private Step useStand() {
		OpenMenu screen = new OpenMenu(this, agent.guard, stand, menu -> menu instanceof BrewingStandMenu)
			.emptyHanded().failing("brewing stand screen did not open at " + Fmt.pos(stand))
			.unreachable(() -> Outcome.unmet(ErrorCode.PATH_BLOCKED, loaded
				? "cannot get back to the brewing stand at " + Fmt.pos(stand) + "; the bottles are in it"
				: "cannot reach the brewing stand at " + Fmt.pos(stand)))
			.closed(() -> Outcome.changed(ErrorCode.INTERRUPTED, loaded
					? "brewing stand screen was closed; the bottles remain in the stand at " + Fmt.pos(stand)
					: "brewing stand screen was closed at " + Fmt.pos(stand))
				.hint(loaded ? "brew action=take to collect them" : null));
		Step work = switch (mode) {
			case LIST -> Steps.run(m -> finishText = snapshot(menu(m), null).toString());
			case TAKE -> Steps.run(this::takeOut);
			case BREW -> Steps.seq(
				// 瓶子與藥材放好以後被打斷，回來只要接著等：這時燃料格空了、瓶子在裡面都是正常的
				Steps.defer(() -> loaded ? null : Steps.seq(this::check, this::fuel, this::bottles, this::ingredient)),
				// 伺服器下一個 tick 就會開始釀；期限內沒看到開始，由 settle 判定沒釀起來
				Wait.until(m -> seenBrewing || observe(m, 0) != BrewState.WAITING).atMost(WorkstationPolicy.BREW_START_TICKS),
				Wait.until(m -> observe(m, WorkstationPolicy.BREW_START_TICKS + 1) != BrewState.WAITING),
				this::settle);
		};
		return Steps.seq(screen.walkAndOpen(), screen.whileOpen(work));
	}

	private static BrewingStandMenu menu(Minecraft mc) {
		return (BrewingStandMenu) mc.player.containerMenu;
	}

	private void takeOut(Minecraft mc) {
		BrewingStandMenu m = menu(mc);
		List<String> took = new ArrayList<>();
		boolean left = false;
		for (int i = 0; i < BOTTLE_SLOTS; i++) {
			ItemStack s = m.getSlot(i).getItem();
			if (s.isEmpty()) continue;
			String label = Fmt.item(s);
			MenuOps.quickMove(mc, m, i);
			if (m.getSlot(i).getItem().isEmpty()) took.add(label);
			else left = true;
		}
		Kv kv = snapshot(m, took.isEmpty() ? "none" : String.join(",", took));
		if (left) kv.put("note", "inventory full; some bottles remain");
		finishText = kv.toString();
	}

	/** 開工前這座釀造台必須是空的、沒在釀，藥材格也沒有別的東西。 */
	private Outcome check(Minecraft mc) {
		if (checked) return Outcome.OK;
		BrewingStandMenu m = menu(mc);
		ItemStack ing = m.getSlot(INGREDIENT_SLOT).getItem();
		boolean bottlesInside = false;
		for (int i = 0; i < BOTTLE_SLOTS; i++) bottlesInside |= !m.getSlot(i).getItem().isEmpty();
		if (bottlesInside || m.getBrewingTicks() > 0 || (!ing.isEmpty() && !ing.is(reagent))) {
			return Outcome.unmet(ErrorCode.NO_STATION, "the brewing stand at " + Fmt.pos(stand) + " is in use (" + snapshot(m, null) + ")")
				.hint("brew action=take x,y,z to collect its bottles, or pass x,y,z of another stand");
		}
		checked = true;
		phase = "fuel";
		return Outcome.OK;
	}

	private Outcome fuel(Minecraft mc) {
		BrewingStandMenu m = menu(mc);
		if (m.getFuel() <= 0 && m.getSlot(FUEL_SLOT).getItem().isEmpty()) {
			int put = MenuOps.placeInto(mc, m, FUEL_SLOT, s -> s.is(Items.BLAZE_POWDER), 1);
			if (put < 1) put = MenuOps.placeInto(mc, m, FUEL_SLOT, s -> s.has(DataComponents.BREWING_FUEL), 1);
			if (put < 1) {
				return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "the brewing stand has no fuel and there is no blaze_powder in inventory")
					.hint("craft blaze_powder from a blaze_rod");
			}
		}
		phase = "bottles";
		return Outcome.OK;
	}

	/** 放瓶子；被打斷前已經放進去的不重放。 */
	private Outcome bottles(Minecraft mc) {
		BrewingStandMenu m = menu(mc);
		int n = 0;
		for (int i = 0; i < count; i++) {
			if (placed[i] == null) {
				if (MenuOps.placeInto(mc, m, i, brewable, 1) < 1) break;
				placed[i] = m.getSlot(i).getItem().copy();
			}
			n++;
		}
		if (n < count) {
			collectBottles(mc, m);
			return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "could only put " + n + "/" + count + " bottles into the brewing stand");
		}
		phase = "ingredient";
		return Outcome.OK;
	}

	private Outcome ingredient(Minecraft mc) {
		BrewingStandMenu m = menu(mc);
		if (m.getSlot(INGREDIENT_SLOT).getItem().isEmpty()) {
			if (MenuOps.placeInto(mc, m, INGREDIENT_SLOT, s -> s.is(reagent), 1) < 1) {
				collectBottles(mc, m);
				return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "could not put " + Inv.id(reagent) + " into the brewing stand");
			}
			putIngredient = true;
		}
		loaded = true;
		phase = "wait";
		return Outcome.OK;
	}

	/** 看一眼釀造台現在的狀態；{@code waited} 是放好之後算等了幾個 tick(決定「還沒開始」算不算沒釀起來)。 */
	private BrewState observe(Minecraft mc, int waited) {
		BrewingStandMenu m = menu(mc);
		if (m.getBrewingTicks() > 0) seenBrewing = true;
		boolean present = true, changed = true;
		for (int i = 0; i < count; i++) {
			ItemStack now = m.getSlot(i).getItem();
			if (now.isEmpty()) present = false;
			else if (ItemStack.isSameItemSameComponents(now, placed[i])) changed = false;
		}
		return WorkstationPolicy.brewState(m.getBrewingTicks(), seenBrewing, present, changed, waited);
	}

	private Outcome settle(Minecraft mc) {
		BrewingStandMenu m = menu(mc);
		return switch (observe(mc, WorkstationPolicy.BREW_START_TICKS + 1)) {
			case WAITING -> Outcome.PENDING;
			case DONE -> {
				takeResults(mc, m);
				yield Outcome.OK;
			}
			case NOT_STARTED -> {
				collectBottles(mc, m);
				if (putIngredient && !m.getSlot(INGREDIENT_SLOT).getItem().isEmpty()) MenuOps.quickMove(mc, m, INGREDIENT_SLOT);
				yield Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "the brewing stand did not start brewing (" + snapshot(m, null) + ")")
					.hint("check the bottles and ingredient with brew action=list");
			}
			case INTERRUPTED -> Outcome.changed(ErrorCode.INTERRUPTED, "brewing stopped before finishing (" + snapshot(m, null) + ")")
				.hint("brew action=take to collect the bottles");
		};
	}

	private void takeResults(Minecraft mc, BrewingStandMenu m) {
		List<String> brewed = new ArrayList<>();
		boolean left = false;
		for (int i = 0; i < count; i++) {
			ItemStack s = m.getSlot(i).getItem();
			brewed.add(Fmt.item(s));
			MenuOps.quickMove(mc, m, i);
			if (!m.getSlot(i).getItem().isEmpty()) left = true;
		}
		Kv kv = Kv.of().put("stand", Fmt.pos(stand)).put("brewed", String.join(",", brewed))
			.put("fuel", m.getFuel());
		ItemStack ing = m.getSlot(INGREDIENT_SLOT).getItem();
		if (!ing.isEmpty()) kv.put("ingredient_left", Fmt.item(ing));
		if (placedOwn) kv.put("placed_stand", Fmt.pos(stand));
		if (left) kv.put("note", "inventory full; some potions remain in the stand");
		finishText = kv.toString();
	}

	/** 把這次放進去的瓶子收回背包(失敗收尾用)。 */
	private void collectBottles(Minecraft mc, BrewingStandMenu m) {
		for (int i = 0; i < BOTTLE_SLOTS; i++) {
			if (placed[i] != null && !m.getSlot(i).getItem().isEmpty()) MenuOps.quickMove(mc, m, i);
		}
	}

	private Kv snapshot(BrewingStandMenu m, String took) {
		List<String> bottles = new ArrayList<>(BOTTLE_SLOTS);
		for (int i = 0; i < BOTTLE_SLOTS; i++) bottles.add(Fmt.item(m.getSlot(i).getItem()));
		Kv kv = Kv.of().put("stand", Fmt.pos(stand));
		if (took != null) kv.put("took", took);
		int ticks = m.getBrewingTicks();
		return kv.put("bottles", String.join(",", bottles))
			.put("ingredient", Fmt.item(m.getSlot(INGREDIENT_SLOT).getItem()))
			.put("fuel_item", Fmt.item(m.getSlot(FUEL_SLOT).getItem()))
			.put("fuel", m.getFuel())
			.put("brewing", ticks > 0)
			.putIf(ticks > 0, "progress", WorkstationPolicy.brewProgressPercent(ticks, m.getTotalBrewingTicks()) + "%")
			.putIf(ticks > 0, "left_sec", (ticks + 19) / 20);
	}
}
