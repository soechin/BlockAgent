package blockagent.game.tasks.station;


import blockagent.core.world.Station;
import blockagent.game.scan.Stations;
import blockagent.game.tasks.ContainerTask;
import blockagent.game.tasks.MenuOps;
import blockagent.game.tasks.Moves;
import blockagent.core.items.ItemMatcher;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.inventory.AbstractContainerMenu;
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
public final class SmithingTask extends ContainerTask {
	public enum Mode {PREVIEW, APPLY}

	private enum SubPhase {PUT, WAIT_RESULT, WAIT_TAKE}

	/** 放完三格後至少等這麼多 tick 才讀產物：伺服器收到點擊、算完配方再送回產物格要來回一趟(同鐵砧)。 */
	private static final int RESULT_MIN_TICKS = 3;
	/** 等產物的上限：1 秒內沒出現就當配方不成立(經驗值，同鐵砧、砂輪；多人伺服器延遲 1 秒內都等得到)。 */
	private static final int RESULT_MAX_TICKS = 20;
	/** 等產物被取走的上限(同鐵砧、砂輪)。 */
	private static final int TAKE_MAX_TICKS = 12;
	/** 放鍛造台後等方塊出現的上限(同釀造台)。 */
	private static final int PLACE_MAX_TICKS = 20;

	private final Mode mode;
	private final Item base;
	private final ItemMatcher matcher;
	private final Item template;
	private final Item material;
	private final boolean trim;
	private final Predicate<ItemStack> pullOffhandKeep;
	private BlockPos table;
	private boolean placing;
	private boolean placedOwn;
	private int placeWait;

	private SubPhase subPhase = SubPhase.PUT;
	private int subWait;
	private ItemStack before = ItemStack.EMPTY;
	private ItemStack expectedResult = ItemStack.EMPTY;
	private String resultNote;
	private ErrorCode pendingFailCode;
	private String pendingFailReason;
	private String pendingFailHint;

	public SmithingTask(Agent agent, Mode mode, BlockPos table, Item base, ItemMatcher matcher, Item template, Item material,
						boolean trim, Predicate<ItemStack> pullOffhandKeep) {
		super(agent, "smithing");
		this.mode = mode;
		this.table = table == null ? null : table.immutable();
		this.placing = table == null;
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
			if (!Inv.pullOffhandToMain(mc, pullOffhandKeep)) {
				fail(ErrorCode.MISSING_MATERIALS, "a needed item is in the offhand and the main inventory is full",
					"drop or store one item, then retry smithing");
				return;
			}
		}
		if (placing) {
			containerPhase = ContainerPhase.CUSTOM;
			placeWait = 0;
		} else {
			beginContainer(mc, table);
		}
	}

	/** CUSTOM 階段只用來從背包放鍛造台(同釀造台)。 */
	@Override
	protected void tickCustom(Minecraft mc) {
		if (placeWait++ == 0) {
			BlockPos spot = Moves.findPlaceSpot(mc, p -> agent.guard.canPlaceInto(mc.level, p).allowed());
			if (spot == null || !Inv.selectInHand(mc, s -> s.is(Stations.item(Station.SMITHING_TABLE)))) {
				fail(ErrorCode.NO_STATION, spot == null ? "no free spot to place the smithing table" : "no smithing_table in inventory");
				return;
			}
			Moves.useOn(mc, spot.below(), Direction.UP);
			table = spot;
			placedOwn = true;
		} else if (Stations.is(mc.level.getBlockState(table), Station.SMITHING_TABLE)) {
			placing = false;
			beginContainer(mc, table);
		} else if (placeWait > PLACE_MAX_TICKS) {
			fail(ErrorCode.NO_STATION, "could not place the smithing table");
		}
	}

	@Override
	protected boolean isExpectedMenu(AbstractContainerMenu menu) {
		return menu instanceof SmithingMenu;
	}

	@Override
	protected void openContainerBlock(Minecraft mc) {
		Inv.selectInHand(mc, ItemStack::isEmpty);
		super.openContainerBlock(mc);
	}

	@Override
	protected String openTimeoutReason() {
		return "smithing table screen did not open at " + Fmt.pos(table);
	}

	@Override
	protected void onMenuSynced(Minecraft mc) {
		subPhase = SubPhase.PUT;
		subWait = 0;
	}

	@Override
	protected void work(Minecraft mc) {
		SmithingMenu menu = (SmithingMenu) mc.player.containerMenu;
		switch (subPhase) {
			case PUT -> {
				if (!put(mc, menu, SmithingMenu.TEMPLATE_SLOT, s -> s.is(template), null, template)
					|| !put(mc, menu, SmithingMenu.BASE_SLOT, s -> Inv.matches(s, base, matcher), Inv.comparator(matcher), base)
					|| !put(mc, menu, SmithingMenu.ADDITIONAL_SLOT, s -> s.is(material), null, material)) {
					return;
				}
				before = menu.getSlot(SmithingMenu.BASE_SLOT).getItem().copy();
				subPhase = SubPhase.WAIT_RESULT;
				subWait = 0;
			}
			case WAIT_RESULT -> {
				subWait++;
				ItemStack res = menu.getSlot(SmithingMenu.RESULT_SLOT).getItem();
				if ((res.isEmpty() || subWait < RESULT_MIN_TICKS) && subWait < RESULT_MAX_TICKS) return;
				if (res.isEmpty()) {
					closeWithFailure(mc, menu, ErrorCode.INVALID_ARGUMENT, "smithing table produced no result",
						trim ? "the armor may already have this trim and material" : null);
					return;
				}
				expectedResult = res.copy();
				if (mode == Mode.PREVIEW) {
					resultNote = report().toString();
					collectInputs(mc, menu);
					finishContainer();
					return;
				}
				MenuOps.quickMove(mc, menu, SmithingMenu.RESULT_SLOT);
				subPhase = SubPhase.WAIT_TAKE;
				subWait = 0;
			}
			case WAIT_TAKE -> {
				subWait++;
				boolean taken = menu.getSlot(SmithingMenu.RESULT_SLOT).getItem().isEmpty();
				if (!taken && subWait < TAKE_MAX_TICKS) return;
				collectInputs(mc, menu);
				if (!taken) {
					pendingFailCode = ErrorCode.MISSING_MATERIALS;
					pendingFailReason = "could not take smithing result (inventory may be full)";
					pendingFailHint = "free an inventory slot and retry";
					finishContainer();
					return;
				}
				resultNote = report().put("consumed", Inv.id(template) + "," + Inv.id(material)).toString();
				finishContainer();
			}
		}
	}

	/** 放 1 個進指定格；放不進去就收回已放的東西並準備失敗收尾。 */
	private boolean put(Minecraft mc, SmithingMenu menu, int slot, Predicate<ItemStack> pred,
						java.util.Comparator<ItemStack> order, Item item) {
		int placed = MenuOps.placeInto(mc, menu, slot, pred, order, 1);
		if (placed >= 1 && !menu.getSlot(slot).getItem().isEmpty()) return true;
		closeWithFailure(mc, menu, ErrorCode.MISSING_MATERIALS, "could not place " + Inv.id(item) + " into the smithing table", null);
		return false;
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

	private void closeWithFailure(Minecraft mc, SmithingMenu menu, ErrorCode code, String reason, String hint) {
		collectInputs(mc, menu);
		pendingFailCode = code;
		pendingFailReason = reason;
		pendingFailHint = hint;
		finishContainer();
	}

	@Override
	protected void onClosed(Minecraft mc) {
		if (pendingFailCode != null) fail(pendingFailCode, pendingFailReason, pendingFailHint);
		else done(resultNote);
	}

	@Override
	protected void onResume(Minecraft mc) {
		if (containerPhase == ContainerPhase.CUSTOM && placing) {
			markOpenedContainer(false);
			if (placedOwn && table != null && Stations.is(mc.level.getBlockState(table), Station.SMITHING_TABLE)) {
				placing = false;
				beginContainer(mc, table);
			} else {
				placeWait = placedOwn ? Math.max(placeWait, 1) : 0;
			}
			return;
		}
		super.onResume(mc);
	}
}
