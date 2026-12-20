package blockagent.game.tasks.station;


import blockagent.game.step.Kit;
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
import blockagent.core.items.ItemMatcher;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.SmithingMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.Objects;
import java.util.function.Predicate;

/**
 * 鍛造台任務：{@code preview} 放進模板、底材與材料後讀產物再全部收回；{@code apply} 取出產物(原版取出時三格各扣 1，
 * javap 26.3 {@code SmithingMenu.onTake})。{@code pos} 為 null 時從背包放一座鍛造台。
 * 產物由伺服器算好再同步回來(javap 26.3 {@code SmithingMenu.createResult} 只在 {@code ServerLevel} 查配方)，
 * 所以要等產物格出現東西才讀。
 */
public final class SmithingTask extends Task {
	public enum Mode {PREVIEW, APPLY}


	/** 放完三格後至少等這麼多 tick 才讀產物：伺服器收到點擊、算完配方再送回產物格要來回一趟(同鐵砧)。 */
	private static final int RESULT_MIN_TICKS = 3;
	private final Mode mode;
	private final Item base;
	private final ItemMatcher matcher;
	private final Item template;
	private final Item material;
	private final boolean trim;
	private final Predicate<ItemStack> pullOffhandKeep;
	private BlockPos table;
	private boolean placedOwn;
	private ItemStack before = ItemStack.EMPTY;
	private ItemStack expectedResult = ItemStack.EMPTY;
	private String resultNote;

	public SmithingTask(Kit kit, Mode mode, BlockPos table, Item base, ItemMatcher matcher, Item template, Item material,
						boolean trim, Predicate<ItemStack> pullOffhandKeep) {
		super(kit, "smithing");
		this.mode = mode;
		this.table = table == null ? null : table.immutable();
		this.base = base;
		this.matcher = matcher == null ? ItemMatcher.ANY : matcher;
		this.template = template;
		this.material = material;
		this.trim = trim;
		this.pullOffhandKeep = pullOffhandKeep;
	}

	@Override
	public String describe() {
		return (mode == Mode.PREVIEW ? "預覽鍛造 " : "鍛造 ") + name(base);
	}

	@Override
	public String progress() {
		Kv kv = Kv.of().put("action", mode == Mode.PREVIEW ? "preview" : "apply").put("item", Inv.id(base));
		if (table != null) kv.put("pos", Fmt.pos(table));
		return kv.toString();
	}

	@Override
	protected void start(Minecraft mc) {
		if (pullOffhandKeep != null && !mc.player.getOffhandItem().isEmpty()) {
			if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
			if (!kit.hands.emptyOffhand(mc, pullOffhandKeep)) {
				fail(ErrorCode.MISSING_MATERIALS, "a needed item is in the offhand and the main inventory is full",
					"drop or store one item, then retry smithing");
			}
		}
	}

	@Override
	protected Step flow(Minecraft mc) {
		return Steps.seq(Steps.defer(this::placeTable), Steps.defer(this::useTable));
	}

	@Override
	protected String result(Minecraft mc) {
		return resultNote;
	}

	/** 沒指定鍛造台就從背包放一座；已經放好的(被打斷後回來)不再放。 */
	private Step placeTable() {
		Minecraft mc = Minecraft.getInstance();
		if (table != null && (!placedOwn || Stations.is(mc.level.getBlockState(table), Station.SMITHING_TABLE))) return null;
		BlockPos spot = PlaceBlock.findSpot(mc, p -> kit.guard.canPlaceInto(mc.level, p).allowed());
		if (spot == null) return Steps.result(Outcome.unmet(ErrorCode.NO_STATION, "no free spot to place the smithing table" + PlaceBlock.NO_SPOT).hint(PlaceBlock.NO_SPOT_HINT));
		table = spot;
		placedOwn = true;
		return Steps.perform(new PlaceBlock(kit.guard, kit.tracker, kit.hands, spot, s -> s.is(Stations.item(Station.SMITHING_TABLE)))
			.unlessAlready(st -> Stations.is(st, Station.SMITHING_TABLE))
			.failing(ErrorCode.NO_STATION, "no smithing_table in inventory", "could not place the smithing table"));
	}

	private Step useTable() {
		OpenMenu smithing = new OpenMenu(this, kit.guard, table, menu -> menu instanceof SmithingMenu)
			.emptyHanded(kit.hands).failing("smithing table screen did not open at " + Fmt.pos(table));
		return Steps.seq(
			smithing.walkAndOpen(),
			smithing.whileOpen(Steps.seq(
				this::putAll,
				Wait.until(m -> !menu(m).getSlot(SmithingMenu.RESULT_SLOT).getItem().isEmpty())
					.atLeast(RESULT_MIN_TICKS).atMost(Confirm.SERVER_RESULT.ticks()),
				this::decide,
				Steps.defer(() -> mode == Mode.PREVIEW ? null : Steps.seq(
					Wait.until(m -> menu(m).getSlot(SmithingMenu.RESULT_SLOT).getItem().isEmpty())
						.atLeast(1).atMost(Confirm.RESULT_TAKEN.ticks()),
					this::finishApply)))));
	}

	private static SmithingMenu menu(Minecraft mc) {
		return (SmithingMenu) mc.player.containerMenu;
	}

	private Outcome putAll(Minecraft mc) {
		SmithingMenu menu = menu(mc);
		Outcome placed = put(mc, menu, SmithingMenu.TEMPLATE_SLOT, s -> s.is(template), null, template);
		if (placed.ok()) placed = put(mc, menu, SmithingMenu.BASE_SLOT, s -> Inv.matches(s, base, matcher), Inv.comparator(matcher), base);
		if (placed.ok()) placed = put(mc, menu, SmithingMenu.ADDITIONAL_SLOT, s -> s.is(material), null, material);
		if (placed.ok()) before = menu.getSlot(SmithingMenu.BASE_SLOT).getItem().copy();
		return placed;
	}

	/** 讀產物：預覽就記下來收工；要做就取走。 */
	private Outcome decide(Minecraft mc) {
		SmithingMenu menu = menu(mc);
		ItemStack res = menu.getSlot(SmithingMenu.RESULT_SLOT).getItem();
		if (res.isEmpty()) {
			return giveUp(mc, Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "smithing table produced no result")
				.hint(trim ? "the armor may already have this trim and material" : null));
		}
		expectedResult = res.copy();
		if (mode == Mode.PREVIEW) {
			resultNote = report().toString();
			collectInputs(mc, menu);
		} else {
			MenuOps.quickMove(mc, menu, SmithingMenu.RESULT_SLOT);
		}
		return Outcome.OK;
	}

	private Outcome finishApply(Minecraft mc) {
		SmithingMenu menu = menu(mc);
		boolean taken = menu.getSlot(SmithingMenu.RESULT_SLOT).getItem().isEmpty();
		collectInputs(mc, menu);
		if (!taken) {
			return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "could not take smithing result (inventory may be full)")
				.hint("free an inventory slot and retry");
		}
		resultNote = report().put("consumed", Inv.id(template) + "," + Inv.id(material)).toString();
		return Outcome.OK;
	}

	/** 放 1 個進指定格；放不進去就收回已放的東西。 */
	private static Outcome put(Minecraft mc, SmithingMenu menu, int slot, Predicate<ItemStack> pred,
							   java.util.Comparator<ItemStack> order, Item item) {
		int placed = MenuOps.placeInto(mc, menu, slot, pred, order, 1);
		if (placed >= 1 && !menu.getSlot(slot).getItem().isEmpty()) return Outcome.OK;
		return giveUp(mc, Outcome.unmet(ErrorCode.MISSING_MATERIALS, "could not place " + Inv.id(item) + " into the smithing table"));
	}

	/** 前後物品，以及附魔與耐久(已用掉的量)有沒有原樣保留。 */
	private Kv report() {
		return Kv.of().put("before", Fmt.item(before)).put("result", Fmt.item(expectedResult))
			.put("ench_kept", Objects.equals(before.getEnchantments(), expectedResult.getEnchantments()))
			.putIf(before.isDamageableItem(), "damage_kept", before.getDamageValue() == expectedResult.getDamageValue())
			.putIf(placedOwn, "placed_table", true);
	}

	private static void collectInputs(Minecraft mc, SmithingMenu menu) {
		for (int s : new int[]{SmithingMenu.TEMPLATE_SLOT, SmithingMenu.BASE_SLOT, SmithingMenu.ADDITIONAL_SLOT}) {
			if (!menu.getSlot(s).getItem().isEmpty()) MenuOps.quickMove(mc, menu, s);
		}
	}

	/** 做不下去時先把放進去的東西收回背包，再以 {@code failure} 結束。 */
	private static Outcome giveUp(Minecraft mc, Outcome failure) {
		collectInputs(mc, menu(mc));
		return failure;
	}
}
