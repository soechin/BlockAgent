package blockagent.game.tasks.station;


import blockagent.core.world.Station;
import blockagent.game.scan.Stations;
import blockagent.game.tasks.ContainerTask;
import blockagent.game.tasks.MenuOps;
import blockagent.game.tasks.Moves;
import blockagent.core.items.WorkstationPolicy;
import blockagent.core.items.WorkstationPolicy.BrewState;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.inventory.AbstractContainerMenu;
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
 * {@code take} 取出瓶子格。繼承 {@link ContainerTask} 共用開啟、同步與反射恢復流程。
 * 槽位(已用 javap 確認 BrewingStandMenu 建構順序)：0–2 瓶子、3 藥材、4 燃料；資料 0=剩餘釀造 tick、1=剩餘燃料次數。
 */
public final class BrewTask extends ContainerTask {
	public enum Mode {BREW, LIST, TAKE}

	private enum WorkPhase {CHECK, FUEL, BOTTLES, INGREDIENT, WAIT}

	static final int BOTTLE_SLOTS = 3;
	static final int INGREDIENT_SLOT = 3;
	static final int FUEL_SLOT = 4;

	private final Mode mode;
	private final Item reagent;
	private final Predicate<ItemStack> brewable;
	private final int count;
	private final Predicate<ItemStack> pullOffhandKeep;
	private BlockPos stand;
	private boolean placing;
	private boolean placedOwn;
	private int placeWait;

	private WorkPhase workPhase = WorkPhase.CHECK;
	private final ItemStack[] placed = new ItemStack[BOTTLE_SLOTS];
	private boolean putIngredient;
	private boolean seenBrewing;
	private int waited;
	private ErrorCode pendingFailCode;
	private String pendingFailReason;
	private String pendingFailHint;
	private String finishText;

	/** {@code action=brew}；{@code stand} 為 null 時從背包放一座釀造台。 */
	public BrewTask(Agent agent, BlockPos stand, Item reagent, Predicate<ItemStack> brewable, int count,
					Predicate<ItemStack> pullOffhandKeep) {
		super(agent, "brew");
		this.mode = Mode.BREW;
		this.stand = stand == null ? null : stand.immutable();
		this.placing = stand == null;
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
		if (mode == Mode.BREW) kv.put("ingredient", Inv.id(reagent)).put("phase", workPhase.name().toLowerCase(Locale.ROOT));
		return kv.toString();
	}

	@Override
	protected void start(Minecraft mc) {
		if (pullOffhandKeep != null && !mc.player.getOffhandItem().isEmpty()) {
			if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
			if (!Inv.pullOffhandToMain(mc, pullOffhandKeep)) {
				fail(ErrorCode.MISSING_MATERIALS, "a needed item is in the offhand and the main inventory is full",
					"drop or store one item, then brew again");
				return;
			}
		}
		if (placing) {
			containerPhase = ContainerPhase.CUSTOM;
			placeWait = 0;
		} else {
			beginContainer(mc, stand);
		}
	}

	/** CUSTOM 階段只用來從背包放釀造台(和 SmeltTask 放熔爐一樣)。 */
	@Override
	protected void tickCustom(Minecraft mc) {
		if (placeWait++ == 0) {
			BlockPos spot = Moves.findPlaceSpot(mc, p -> agent.guard.canPlaceInto(mc.level, p).allowed());
			if (spot == null || !Inv.selectInHand(mc, s -> s.is(Stations.item(Station.BREWING_STAND)))) {
				fail(ErrorCode.NO_STATION, spot == null ? "no free spot to place the brewing stand"
					: "no brewing_stand in inventory", "craft brewing_stand (blaze_rod + 3 cobblestone)");
				return;
			}
			Moves.useOn(mc, spot.below(), Direction.UP);
			stand = spot;
			placedOwn = true;
		} else if (Stations.is(mc.level.getBlockState(stand), Station.BREWING_STAND)) {
			placing = false;
			beginContainer(mc, stand);
		} else if (placeWait > 20) {
			fail(ErrorCode.NO_STATION, "could not place the brewing stand");
		}
	}

	@Override
	protected boolean isExpectedMenu(AbstractContainerMenu menu) {
		return menu instanceof BrewingStandMenu;
	}

	@Override
	protected void openContainerBlock(Minecraft mc) {
		Inv.selectInHand(mc, ItemStack::isEmpty);
		super.openContainerBlock(mc);
	}

	@Override
	protected String openTimeoutReason() {
		return "brewing stand screen did not open at " + Fmt.pos(stand);
	}

	@Override
	protected void onWalkFailed(Minecraft mc) {
		fail(ErrorCode.PATH_BLOCKED, workPhase == WorkPhase.WAIT
			? "cannot get back to the brewing stand at " + Fmt.pos(stand) + "; the bottles are in it"
			: "cannot reach the brewing stand at " + Fmt.pos(stand));
	}

	@Override
	protected void onMenuClosedUnexpectedly(Minecraft mc) {
		fail(ErrorCode.INTERRUPTED, workPhase == WorkPhase.WAIT
			? "brewing stand screen was closed; the bottles remain in the stand at " + Fmt.pos(stand)
			: "brewing stand screen was closed at " + Fmt.pos(stand),
			workPhase == WorkPhase.WAIT ? "brew action=take to collect them" : null);
	}

	@Override
	protected void work(Minecraft mc) {
		BrewingStandMenu m = (BrewingStandMenu) mc.player.containerMenu;
		if (mode == Mode.LIST) {
			finishText = snapshot(m, null).toString();
			finishContainer();
			return;
		}
		if (mode == Mode.TAKE) {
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
			finishContainer();
			return;
		}
		switch (workPhase) {
			case CHECK -> {
				ItemStack ing = m.getSlot(INGREDIENT_SLOT).getItem();
				boolean bottlesInside = false;
				for (int i = 0; i < BOTTLE_SLOTS; i++) bottlesInside |= !m.getSlot(i).getItem().isEmpty();
				if (bottlesInside || m.getBrewingTicks() > 0 || (!ing.isEmpty() && !ing.is(reagent))) {
					pendingFail(ErrorCode.NO_STATION, "the brewing stand at " + Fmt.pos(stand) + " is in use ("
							+ snapshot(m, null) + ")",
						"brew action=take x,y,z to collect its bottles, or pass x,y,z of another stand");
					return;
				}
				workPhase = WorkPhase.FUEL;
			}
			case FUEL -> {
				if (m.getFuel() <= 0 && m.getSlot(FUEL_SLOT).getItem().isEmpty()) {
					int put = MenuOps.placeInto(mc, m, FUEL_SLOT, s -> s.is(Items.BLAZE_POWDER), 1);
					if (put < 1) put = MenuOps.placeInto(mc, m, FUEL_SLOT, s -> s.has(DataComponents.BREWING_FUEL), 1);
					if (put < 1) {
						pendingFail(ErrorCode.MISSING_MATERIALS, "the brewing stand has no fuel and there is no blaze_powder in inventory",
							"craft blaze_powder from a blaze_rod");
						return;
					}
				}
				workPhase = WorkPhase.BOTTLES;
			}
			case BOTTLES -> {
				int n = 0;
				for (int i = 0; i < count; i++) {
					if (MenuOps.placeInto(mc, m, i, brewable, 1) < 1) break;
					placed[i] = m.getSlot(i).getItem().copy();
					n++;
				}
				if (n < count) {
					collectBottles(mc, m);
					pendingFail(ErrorCode.MISSING_MATERIALS, "could only put " + n + "/" + count + " bottles into the brewing stand", null);
					return;
				}
				workPhase = WorkPhase.INGREDIENT;
			}
			case INGREDIENT -> {
				if (m.getSlot(INGREDIENT_SLOT).getItem().isEmpty()) {
					if (MenuOps.placeInto(mc, m, INGREDIENT_SLOT, s -> s.is(reagent), 1) < 1) {
						collectBottles(mc, m);
						pendingFail(ErrorCode.MISSING_MATERIALS, "could not put " + Inv.id(reagent) + " into the brewing stand", null);
						return;
					}
					putIngredient = true;
				}
				workPhase = WorkPhase.WAIT;
				waited = 0;
			}
			case WAIT -> {
				waited++;
				if (m.getBrewingTicks() > 0) seenBrewing = true;
				boolean present = true, changed = true;
				for (int i = 0; i < count; i++) {
					ItemStack now = m.getSlot(i).getItem();
					if (now.isEmpty()) present = false;
					else if (ItemStack.isSameItemSameComponents(now, placed[i])) changed = false;
				}
				BrewState state = WorkstationPolicy.brewState(m.getBrewingTicks(), seenBrewing, present, changed, waited);
				switch (state) {
					case WAITING -> {
					}
					case DONE -> takeResults(mc, m);
					case NOT_STARTED -> {
						collectBottles(mc, m);
						if (putIngredient && !m.getSlot(INGREDIENT_SLOT).getItem().isEmpty()) MenuOps.quickMove(mc, m, INGREDIENT_SLOT);
						pendingFail(ErrorCode.INVALID_ARGUMENT, "the brewing stand did not start brewing (" + snapshot(m, null) + ")",
							"check the bottles and ingredient with brew action=list");
					}
					case INTERRUPTED -> pendingFail(ErrorCode.INTERRUPTED,
						"brewing stopped before finishing (" + snapshot(m, null) + ")", "brew action=take to collect the bottles");
				}
			}
		}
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
		finishContainer();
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

	private void pendingFail(ErrorCode code, String reason, String hint) {
		pendingFailCode = code;
		pendingFailReason = reason;
		pendingFailHint = hint;
		finishContainer();
	}

	@Override
	protected void onClosed(Minecraft mc) {
		if (pendingFailCode != null) fail(pendingFailCode, pendingFailReason, pendingFailHint);
		else done(finishText == null ? "" : finishText);
	}

	@Override
	protected void onResume(Minecraft mc) {
		if (containerPhase == ContainerPhase.CUSTOM && placing) {
			markOpenedContainer(false);
			if (placedOwn && stand != null && Stations.is(mc.level.getBlockState(stand), Station.BREWING_STAND)) {
				placing = false;
				beginContainer(mc, stand);
			} else {
				placeWait = placedOwn ? Math.max(placeWait, 1) : 0;
			}
			return;
		}
		waited = 0;
		super.onResume(mc);
	}
}
