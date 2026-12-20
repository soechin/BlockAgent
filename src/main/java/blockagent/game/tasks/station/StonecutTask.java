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
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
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
public final class StonecutTask extends Task {

	/** 放材料後至少等這麼多 tick 才讀選項/產物：伺服器收到點擊、算完再送回來要來回一趟(同鍛造台、鐵砧)。 */
	private static final int RESULT_MIN_TICKS = 3;
	private final Item input;
	private final Item result;
	private final int resultPerCut;
	private final int cuts;
	private BlockPos cutter;
	private boolean placedOwn;
	private int cutsDone;
	/** 這一批放進材料格的數量。 */
	private int batch;
	/** 背包放不下整批產物時，下一批最多放幾個；取完一批或重新開畫面後恢復不設限。 */
	private int batchLimit = Integer.MAX_VALUE;
	/** 已經點了產物格、還沒結算：被打斷後要靠取出前的材料與產物數量對帳。 */
	private boolean taking;
	private int inputBeforeTake;
	private int resultBeforeTake;
	/** 這一批做不下去的原因；已經切過的話就停在這裡照實回報，不算失敗。 */
	private String haltReason;
	private String stopped;

	public StonecutTask(Kit kit, BlockPos cutter, Item input, Item result, int resultPerCut, int cuts) {
		super(kit, "stonecut");
		this.cutter = cutter == null ? null : cutter.immutable();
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
	protected Step flow(Minecraft mc) {
		return Steps.seq(Steps.defer(this::placeCutter), Steps.loop(this::nextBatch));
	}

	@Override
	protected String result(Minecraft mc) {
		return Kv.of().put("result", Fmt.item(new ItemStack(result, cutsDone * resultPerCut)))
			.put("consumed", Inv.id(input) + ":" + cutsDone).putIf(stopped != null, "stopped", stopped)
			.putIf(placedOwn, "placed_cutter", true).toString();
	}

	/** 沒指定切石機就從背包放一座；已經放好的(被打斷後回來)不再放。 */
	private Step placeCutter() {
		Minecraft mc = Minecraft.getInstance();
		if (cutter != null && (!placedOwn || Stations.is(mc.level.getBlockState(cutter), Station.STONECUTTER))) return null;
		BlockPos spot = PlaceBlock.findSpot(mc, p -> kit.guard.canPlaceInto(mc.level, p).allowed());
		if (spot == null) return Steps.result(Outcome.unmet(ErrorCode.NO_STATION, "no free spot to place the stonecutter" + PlaceBlock.NO_SPOT).hint(PlaceBlock.NO_SPOT_HINT));
		cutter = spot;
		placedOwn = true;
		return Steps.perform(new PlaceBlock(kit.guard, kit.tracker, kit.hands, spot, s -> s.is(Stations.item(Station.STONECUTTER)))
			.unlessAlready(st -> Stations.is(st, Station.STONECUTTER))
			.failing(ErrorCode.NO_STATION, "no stonecutter in inventory", "could not place the stonecutter"));
	}

	/** 下一批：確保畫面開著，先把被打斷前取出的那一批對完帳，再切一批。切夠了或停下來了就回傳 null。 */
	private Step nextBatch() {
		if (stopped != null || cutsDone >= cuts && !taking) return null;
		OpenMenu screen = new OpenMenu(this, kit.guard, cutter, menu -> menu instanceof StonecutterMenu)
			.failing("stonecutter screen did not open at " + Fmt.pos(cutter));
		Step round = Steps.seq(
			screen.walkAndOpen(),
			this::settleAfterReopen,
			Steps.defer(() -> cutsDone >= cuts ? null : screen.whileOpen(Steps.mapFailure(cutBatch(), this::stopIfCutAny))));
		return Steps.onRelease(round, _ -> batchLimit = Integer.MAX_VALUE);
	}

	private Step cutBatch() {
		return Steps.seq(
			this::put,
			Wait.until(m -> optionIndex(m, menu(m)) >= 0).atLeast(RESULT_MIN_TICKS).atMost(Confirm.SERVER_RESULT.ticks()),
			this::choose,
			Wait.until(m -> menu(m).getSlot(StonecutterMenu.RESULT_SLOT).getItem().is(result))
				.atLeast(RESULT_MIN_TICKS).atMost(Confirm.SERVER_RESULT.ticks()),
			Steps.defer(this::take));
	}

	private static StonecutterMenu menu(Minecraft mc) {
		return (StonecutterMenu) mc.player.containerMenu;
	}

	private Outcome put(Minecraft mc) {
		StonecutterMenu menu = menu(mc);
		haltReason = null;
		int want = Math.min(Math.min(cuts - cutsDone, batchLimit), input.getDefaultMaxStackSize());
		int placed = MenuOps.placeInto(mc, menu, StonecutterMenu.INPUT_SLOT, s -> s.is(input), want);
		if (placed <= 0) {
			return halt(mc, "not_enough_input", Outcome.unmet(ErrorCode.MISSING_MATERIALS, "no " + Inv.id(input) + " left to cut"));
		}
		batch = menu.getSlot(StonecutterMenu.INPUT_SLOT).getItem().getCount();
		return Outcome.OK;
	}

	private Outcome choose(Minecraft mc) {
		StonecutterMenu menu = menu(mc);
		int option = optionIndex(mc, menu);
		if (option < 0) {
			return halt(mc, "no_result", Outcome.unmet(ErrorCode.INVALID_ARGUMENT, Inv.id(input) + " cannot be cut into " + Inv.id(result)));
		}
		menu.clickMenuButton(mc.player, option);
		MenuOps.pressButton(mc, menu, option);
		return Outcome.OK;
	}

	/** 產物出來了：背包放得下整批就取走並等伺服器切完；只放得下一部分就把材料收回，下一批少放一點。 */
	private Step take() {
		Minecraft mc = Minecraft.getInstance();
		StonecutterMenu menu = menu(mc);
		ItemStack res = menu.getSlot(StonecutterMenu.RESULT_SLOT).getItem();
		if (!res.is(result)) {
			return Steps.result(halt(mc, "no_result", Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "the stonecutter gave no " + Inv.id(result))));
		}
		int fits = Inv.mainCapacity(mc.player, res) / res.getCount();
		if (fits == 0) return Steps.result(inventoryFull(mc));
		if (fits < batch) {
			collectInput(mc, menu);
			if (!menu.getSlot(StonecutterMenu.INPUT_SLOT).getItem().isEmpty()) return Steps.result(inventoryFull(mc));
			batchLimit = fits;
			return null;
		}
		inputBeforeTake = Inv.count(mc.player, input) + batch;
		resultBeforeTake = Inv.count(mc.player, result);
		taking = true;
		MenuOps.quickMove(mc, menu, StonecutterMenu.RESULT_SLOT);
		return Steps.seq(
			Wait.until(m -> menu(m).getSlot(StonecutterMenu.INPUT_SLOT).getItem().isEmpty()).atLeast(1).atMost(Confirm.RESULT_TAKEN.ticks()),
			this::settleTaken);
	}

	private Outcome settleTaken(Minecraft mc) {
		int left = menu(mc).getSlot(StonecutterMenu.INPUT_SLOT).getItem().getCount();
		cutsDone += batch - left;
		markProgress();
		taking = false;
		batchLimit = Integer.MAX_VALUE;
		// 背包放不下了：剩下的材料收回來，切到哪算到哪
		return left > 0 ? inventoryFull(mc) : Outcome.OK;
	}

	/**
	 * 點了產物格之後被打斷：畫面關掉時材料格剩下的會退回背包，重新開好畫面(背包已同步)後照取出前後的材料與產物數量算切了幾次。
	 * 兩邊對不上就不猜，直接失敗。
	 */
	private Outcome settleAfterReopen(Minecraft mc) {
		if (!taking) return Outcome.OK;
		taking = false;
		int consumed = inputBeforeTake - Inv.count(mc.player, input);
		int received = Inv.count(mc.player, result) - resultBeforeTake;
		if (consumed < 0 || consumed > batch || received != consumed * resultPerCut) {
			return Outcome.changed(ErrorCode.INTERRUPTED, "could not confirm stonecut output after reopening the menu")
				.hint("check the inventory before retrying");
		}
		cutsDone += consumed;
		if (consumed > 0) markProgress();
		return Outcome.OK;
	}

	private Outcome inventoryFull(Minecraft mc) {
		return halt(mc, "inventory_full", Outcome.unmet(ErrorCode.MISSING_MATERIALS, "inventory is full").hint("drop or store items first"));
	}

	/** 這一批做不下去：把材料收回背包，記下原因。 */
	private Outcome halt(Minecraft mc, String reason, Outcome failure) {
		collectInput(mc, menu(mc));
		haltReason = reason;
		return failure;
	}

	/** 切到一半做不下去：已經切了就照實回報並說明原因，一次都沒切到才失敗。畫面被關掉這類意外照常失敗。 */
	private Outcome stopIfCutAny(Outcome failure) {
		if (haltReason == null || cutsDone <= 0) return failure;
		stopped = haltReason;
		return Outcome.OK;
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

	private static void collectInput(Minecraft mc, StonecutterMenu menu) {
		if (!menu.getSlot(StonecutterMenu.INPUT_SLOT).getItem().isEmpty()) MenuOps.quickMove(mc, menu, StonecutterMenu.INPUT_SLOT);
	}
}
