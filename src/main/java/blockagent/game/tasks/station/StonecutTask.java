package blockagent.game.tasks.station;


import blockagent.core.world.Station;
import blockagent.game.scan.Stations;
import blockagent.game.tasks.ContainerTask;
import blockagent.game.tasks.MenuOps;
import blockagent.game.tasks.Moves;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.StonecutterMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;

/**
 * 切石機任務：材料放進材料格、選要切的產物、shift 點產物格把材料全部切完，材料超過一組就分批。
 * 選產物照原版畫面的做法(javap 26.3 {@code StonecutterScreen.mouseClicked})：本地 {@code clickMenuButton}
 * 再送 {@code handleInventoryButtonClick}；產物由伺服器算好再同步回來，所以要等產物格出現東西才拿。
 * shift 點產物格會連續切，且把放不下的部分產物丟在地上(javap 26.3 {@code StonecutterMenu.quickMoveStack})。
 * 一批的完整產物都放得下才取貨。
 * {@code pos} 為 null 時從背包放一座切石機。
 */
public final class StonecutTask extends ContainerTask {
	private enum SubPhase {PUT, WAIT_OPTIONS, WAIT_RESULT, WAIT_TAKE}

	/** 放材料後至少等這麼多 tick 才讀選項/產物：伺服器收到點擊、算完再送回來要來回一趟(同鍛造台、鐵砧)。 */
	private static final int RESULT_MIN_TICKS = 3;
	/** 等選項或產物的上限：1 秒內沒出現就當切不出來(經驗值，同鍛造台、鐵砧；多人伺服器延遲 1 秒內都等得到)。 */
	private static final int RESULT_MAX_TICKS = 20;
	/** shift 點產物格後等伺服器切完、同步材料格的時間(同鐵砧、砂輪取產物)。 */
	private static final int TAKE_MAX_TICKS = 12;
	/** 放切石機後等方塊出現的上限(同鍛造台、釀造台)。 */
	private static final int PLACE_MAX_TICKS = 20;

	private final Item input;
	private final Item result;
	private final int resultPerCut;
	private final int cuts;
	private BlockPos cutter;
	private boolean placing;
	private boolean placedOwn;
	private int placeWait;

	private SubPhase subPhase = SubPhase.PUT;
	private int subWait;
	private int cutsDone;
	private int batch;
	private int batchLimit = Integer.MAX_VALUE;
	private int inputBeforeTake;
	private int resultBeforeTake;
	private String stopped;
	private String resultNote;
	private ErrorCode pendingFailCode;
	private String pendingFailReason;
	private String pendingFailHint;

	public StonecutTask(Agent agent, BlockPos cutter, Item input, Item result, int resultPerCut, int cuts) {
		super(agent, "stonecut");
		this.cutter = cutter == null ? null : cutter.immutable();
		this.placing = cutter == null;
		this.input = input;
		this.result = result;
		this.resultPerCut = resultPerCut;
		this.cuts = cuts;
	}

	@Override
	public String describe() {
		return "切 " + name(result);
	}

	@Override
	public String progress() {
		Kv kv = Kv.of().put("item", Inv.id(result)).put("input", Inv.id(input)).put("cuts", cutsDone + "/" + cuts);
		if (cutter != null) kv.put("cutter", Fmt.pos(cutter));
		return kv.toString();
	}

	@Override
	public Progress hudProgress() {
		return new Progress(cutsDone * resultPerCut, cuts * resultPerCut);
	}

	@Override
	protected void start(Minecraft mc) {
		if (placing) {
			containerPhase = ContainerPhase.CUSTOM;
			placeWait = 0;
		} else {
			beginContainer(mc, cutter);
		}
	}

	/** CUSTOM 階段只用來從背包放切石機(同鍛造台)。 */
	@Override
	protected void tickCustom(Minecraft mc) {
		if (placeWait++ == 0) {
			BlockPos spot = Moves.findPlaceSpot(mc, p -> agent.guard.canPlaceInto(mc.level, p).allowed());
			if (spot == null || !Inv.selectInHand(mc, s -> s.is(Stations.item(Station.STONECUTTER)))) {
				fail(ErrorCode.NO_STATION, spot == null ? "no free spot to place the stonecutter" : "no stonecutter in inventory");
				return;
			}
			Moves.useOn(mc, spot.below(), Direction.UP);
			cutter = spot;
			placedOwn = true;
		} else if (Stations.is(mc.level.getBlockState(cutter), Station.STONECUTTER)) {
			placing = false;
			beginContainer(mc, cutter);
		} else if (placeWait > PLACE_MAX_TICKS) {
			fail(ErrorCode.NO_STATION, "could not place the stonecutter");
		}
	}

	@Override
	protected boolean isExpectedMenu(AbstractContainerMenu menu) {
		return menu instanceof StonecutterMenu;
	}

	@Override
	protected String openTimeoutReason() {
		return "stonecutter screen did not open at " + Fmt.pos(cutter);
	}

	@Override
	protected void onMenuSynced(Minecraft mc) {
		if (subPhase == SubPhase.WAIT_TAKE) {
			int consumed = inputBeforeTake - Inv.count(mc.player, input);
			int received = Inv.count(mc.player, result) - resultBeforeTake;
			if (consumed < 0 || consumed > batch || received != consumed * resultPerCut) {
				fail(ErrorCode.INTERRUPTED, "could not confirm stonecut output after reopening the menu", "check the inventory before retrying");
				return;
			}
			cutsDone += consumed;
			if (consumed > 0) markProgress();
			if (cutsDone >= cuts) {
				finishCuts();
				return;
			}
		}
		subPhase = SubPhase.PUT;
		subWait = 0;
		batchLimit = Integer.MAX_VALUE;
	}

	@Override
	protected void work(Minecraft mc) {
		StonecutterMenu menu = (StonecutterMenu) mc.player.containerMenu;
		switch (subPhase) {
			case PUT -> {
				int want = Math.min(Math.min(cuts - cutsDone, batchLimit), input.getDefaultMaxStackSize());
				int placed = MenuOps.placeInto(mc, menu, StonecutterMenu.INPUT_SLOT, s -> s.is(input), want);
				if (placed <= 0) {
					stopOrFail(mc, menu, "not_enough_input", ErrorCode.MISSING_MATERIALS, "no " + Inv.id(input) + " left to cut", null);
					return;
				}
				batch = menu.getSlot(StonecutterMenu.INPUT_SLOT).getItem().getCount();
				subPhase = SubPhase.WAIT_OPTIONS;
				subWait = 0;
			}
			case WAIT_OPTIONS -> {
				subWait++;
				int option = optionIndex(mc, menu);
				if ((option < 0 || subWait < RESULT_MIN_TICKS) && subWait < RESULT_MAX_TICKS) return;
				if (option < 0) {
					stopOrFail(mc, menu, "no_result", ErrorCode.INVALID_ARGUMENT,
						Inv.id(input) + " cannot be cut into " + Inv.id(result), null);
					return;
				}
				menu.clickMenuButton(mc.player, option);
				mc.gameMode.handleInventoryButtonClick(menu.containerId, option);
				subPhase = SubPhase.WAIT_RESULT;
				subWait = 0;
			}
			case WAIT_RESULT -> {
				subWait++;
				ItemStack res = menu.getSlot(StonecutterMenu.RESULT_SLOT).getItem();
				boolean right = res.is(result);
				if ((!right || subWait < RESULT_MIN_TICKS) && subWait < RESULT_MAX_TICKS) return;
				if (!right) {
					stopOrFail(mc, menu, "no_result", ErrorCode.INVALID_ARGUMENT, "the stonecutter gave no " + Inv.id(result), null);
					return;
				}
				int fits = Inv.mainCapacity(mc.player, res) / res.getCount();
				if (fits == 0) {
					stopOrFail(mc, menu, "inventory_full", ErrorCode.MISSING_MATERIALS, "inventory is full", "drop or store items first");
					return;
				}
				if (fits < batch) {
					collectInput(mc, menu);
					if (!menu.getSlot(StonecutterMenu.INPUT_SLOT).getItem().isEmpty()) {
						stopOrFail(mc, menu, "inventory_full", ErrorCode.MISSING_MATERIALS, "inventory is full", "drop or store items first");
						return;
					}
					batchLimit = fits;
					subPhase = SubPhase.PUT;
					return;
				}
				inputBeforeTake = Inv.count(mc.player, input) + batch;
				resultBeforeTake = Inv.count(mc.player, result);
				MenuOps.quickMove(mc, menu, StonecutterMenu.RESULT_SLOT);
				subPhase = SubPhase.WAIT_TAKE;
				subWait = 0;
			}
			case WAIT_TAKE -> {
				subWait++;
				int left = menu.getSlot(StonecutterMenu.INPUT_SLOT).getItem().getCount();
				if (left > 0 && subWait < TAKE_MAX_TICKS) return;
				cutsDone += batch - left;
				markProgress();
				if (left > 0) {
					// 背包放不下了：剩下的材料收回來，切到哪算到哪
					stopOrFail(mc, menu, "inventory_full", ErrorCode.MISSING_MATERIALS, "inventory is full", "drop or store items first");
					return;
				}
				if (cutsDone >= cuts) {
					finishCuts();
					return;
				}
				subPhase = SubPhase.PUT;
				subWait = 0;
				batchLimit = Integer.MAX_VALUE;
			}
		}
	}

	/** 切石機畫面列出的選項裡，哪一個是要切的產物(客戶端照原版畫面一樣解出選項的物品)。 */
	private int optionIndex(Minecraft mc, StonecutterMenu menu) {
		var entries = menu.getVisibleRecipes().entries();
		var ctx = SlotDisplayContext.fromLevel(mc.level);
		for (int i = 0; i < entries.size(); i++) {
			if (entries.get(i).recipe().optionDisplay().resolveForFirstStack(ctx).is(result)) return i;
		}
		return -1;
	}

	/** 切到一半換不下去：已經切了就照實回報並說明原因；一次都沒切到才失敗。剩下的材料都收回背包。 */
	private void stopOrFail(Minecraft mc, StonecutterMenu menu, String reason, ErrorCode code, String failReason, String hint) {
		collectInput(mc, menu);
		if (cutsDone > 0) {
			stopped = reason;
			finishCuts();
			return;
		}
		pendingFailCode = code;
		pendingFailReason = failReason;
		pendingFailHint = hint;
		finishContainer();
	}

	private void finishCuts() {
		resultNote = Kv.of().put("result", Fmt.item(new ItemStack(result, cutsDone * resultPerCut)))
			.put("consumed", Inv.id(input) + ":" + cutsDone).putIf(stopped != null, "stopped", stopped)
			.putIf(placedOwn, "placed_cutter", true).toString();
		finishContainer();
	}

	private static void collectInput(Minecraft mc, StonecutterMenu menu) {
		if (!menu.getSlot(StonecutterMenu.INPUT_SLOT).getItem().isEmpty()) MenuOps.quickMove(mc, menu, StonecutterMenu.INPUT_SLOT);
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
			if (placedOwn && cutter != null && Stations.is(mc.level.getBlockState(cutter), Station.STONECUTTER)) {
				placing = false;
				beginContainer(mc, cutter);
			} else {
				placeWait = placedOwn ? Math.max(placeWait, 1) : 0;
			}
			return;
		}
		super.onResume(mc);
	}
}
