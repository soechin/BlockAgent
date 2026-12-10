package blockagent.game.tasks.station;


import blockagent.core.result.Outcome;
import blockagent.game.act.Confirm;
import blockagent.game.step.OpenMenu;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.core.world.Station;
import blockagent.game.scan.Stations;
import blockagent.game.tasks.Task;
import blockagent.game.act.MenuOps;
import blockagent.core.items.ItemMatcher;
import blockagent.core.items.WorkstationPolicy;
import blockagent.game.Agent;
import blockagent.game.world.Creative;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundRenameItemPacket;
import net.minecraft.world.inventory.AnvilMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.function.Predicate;

/**
 * 鐵砧任務(docs/SPEC.md S4.2g)：支援 {@code preview} 與 {@code apply}(合併裝備、附魔書、修補材料與改名/命名牌)。
 * 處理完成時鐵砧 12% 機率降級或碎裂關閉介面的原版行為。
 */
public final class AnvilTask extends Task {
	public enum Mode {PREVIEW, APPLY}

	/** 放好材料後至少等幾個 tick 才讀結果：改名的封包與花費是分開送的，太早讀會拿到改名前的花費。 */
	private static final int RESULT_MIN_TICKS = 3;

	private final Mode mode;
	private final BlockPos pos;
	private final Item item;
	private final ItemMatcher matcher;
	private final Item secondItem;
	private final ItemMatcher secondMatcher;
	private final String rename;
	private final Predicate<ItemStack> pullOffhandKeep;

	/** 已經從結果格取走的成品；空的表示還沒取(預覽不取)。 */
	private ItemStack expectedResult = ItemStack.EMPTY;
	private int appliedCost;
	private String resultNote;

	public AnvilTask(Agent agent, Mode mode, BlockPos pos, Item item, ItemMatcher matcher,
					 Item secondItem, ItemMatcher secondMatcher, String rename,
					 Predicate<ItemStack> pullOffhandKeep) {
		super(agent, "anvil");
		this.mode = mode;
		this.pos = pos.immutable();
		this.item = item;
		this.matcher = matcher == null ? ItemMatcher.ANY : matcher;
		this.secondItem = secondItem;
		this.secondMatcher = secondMatcher == null ? ItemMatcher.ANY : secondMatcher;
		this.rename = rename;
		this.pullOffhandKeep = pullOffhandKeep;
	}

	@Override
	public String describe() {
		return mode == Mode.PREVIEW ? "預覽鐵砧" : "使用鐵砧";
	}

	@Override
	public String progress() {
		return Kv.of().put("action", mode == Mode.PREVIEW ? "preview" : "apply").put("pos", Fmt.pos(pos)).toString();
	}

	@Override
	protected void start(Minecraft mc) {
		if (pullOffhandKeep != null && !mc.player.getOffhandItem().isEmpty()) {
			if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
			if (!agent.hands.emptyOffhand(mc, pullOffhandKeep)) {
				fail(ErrorCode.MISSING_MATERIALS, "a needed item is in the offhand and the main inventory is full",
					"drop or store one item, then retry anvil");
			}
		}
	}

	@Override
	protected Step flow(Minecraft mc) {
		OpenMenu anvil = new OpenMenu(this, agent.guard, pos, menu -> menu instanceof AnvilMenu)
			.emptyHanded(agent.hands).failing("anvil screen did not open at " + Fmt.pos(pos));
		return Steps.seq(
			anvil.walkAndOpen(),
			anvil.whileOpen(Steps.seq(
				this::put,
				Wait.until(AnvilTask::priced).atLeast(RESULT_MIN_TICKS).atMost(Confirm.SERVER_RESULT.ticks()),
				this::decide)),
			// 鐵砧用完有 12% 機率碎裂，伺服器會直接關掉畫面：取成品的這一段不要求畫面開著
			Steps.defer(() -> expectedResult.isEmpty() ? null : Steps.seq(
				Wait.until(m -> !anvil.isOpen(m) || menu(m).getSlot(AnvilMenu.RESULT_SLOT).getItem().isEmpty())
					.atLeast(1).atMost(Confirm.RESULT_TAKEN.ticks()),
				m -> finishApply(m, anvil.isOpen(m)))));
	}

	@Override
	protected String result(Minecraft mc) {
		return resultNote;
	}

	private static AnvilMenu menu(Minecraft mc) {
		return (AnvilMenu) mc.player.containerMenu;
	}

	private Outcome put(Minecraft mc) {
		AnvilMenu menu = menu(mc);
		int placed1 = MenuOps.placeInto(mc, menu, AnvilMenu.INPUT_SLOT,
			s -> Inv.matches(s, item, matcher), Inv.comparator(matcher), 1);
		if (placed1 < 1 || menu.getSlot(AnvilMenu.INPUT_SLOT).getItem().isEmpty()) {
			return giveUp(mc, Outcome.unmet(ErrorCode.MISSING_MATERIALS, "could not place " + Inv.id(item) + " into anvil"));
		}
		if (secondItem != null) {
			int want = secondItem.getDefaultMaxStackSize() > 1 ? 4 : 1;
			int placed2 = MenuOps.placeInto(mc, menu, AnvilMenu.ADDITIONAL_SLOT,
				s -> Inv.matches(s, secondItem, secondMatcher), Inv.comparator(secondMatcher), want);
			if (placed2 < 1 || menu.getSlot(AnvilMenu.ADDITIONAL_SLOT).getItem().isEmpty()) {
				return giveUp(mc, Outcome.unmet(ErrorCode.MISSING_MATERIALS, "could not place " + Inv.id(secondItem) + " into anvil second slot"));
			}
		}
		if (rename != null) {
			menu.setItemName(rename);
			if (mc.player.connection != null) {
				mc.player.connection.send(new ServerboundRenameItemPacket(rename));
			}
		}
		return Outcome.OK;
	}

	/** 伺服器算出結果與花費了(太貴時沒有結果但有花費)。 */
	private static boolean priced(Minecraft mc) {
		AnvilMenu menu = menu(mc);
		int cost = menu.getCost();
		boolean tooExpensive = WorkstationPolicy.anvilTooExpensive(cost, Creative.isCreative(mc));
		return cost > 0 && (tooExpensive || !menu.getSlot(AnvilMenu.RESULT_SLOT).getItem().isEmpty());
	}

	/** 讀結果與花費：預覽就記下來收工；要做就確認做得出來、等級夠，取走成品。 */
	private Outcome decide(Minecraft mc) {
		AnvilMenu menu = menu(mc);
		ItemStack res = menu.getSlot(AnvilMenu.RESULT_SLOT).getItem();
		int cost = menu.getCost();
		boolean creative = Creative.isCreative(mc);
		boolean tooExpensive = WorkstationPolicy.anvilTooExpensive(cost, creative);
		if (tooExpensive && mode == Mode.APPLY) {
			return giveUp(mc, Outcome.unmet(ErrorCode.INVALID_ARGUMENT,
					"cost=" + cost + " | too expensive (limit is " + WorkstationPolicy.ANVIL_MAX_COST + " levels)")
				.hint("combine in a cheaper order or use a fresh item"));
		}
		if (!tooExpensive && res.isEmpty()) {
			return giveUp(mc, Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "anvil produced no result (incompatible items or unchanged name)")
				.hint("check item compatibility or provide a different rename"));
		}
		if (mode == Mode.PREVIEW) {
			resultNote = Kv.of()
				.put("result", res.isEmpty() ? "none" : Fmt.item(res))
				.put("cost", cost)
				.put("have_level", mc.player.experienceLevel)
				.put("too_expensive", tooExpensive)
				.toString();
			collectInputs(mc, menu);
			return Outcome.OK;
		}
		if (!creative && mc.player.experienceLevel < cost) {
			return giveUp(mc, Outcome.unmet(ErrorCode.MISSING_MATERIALS,
					"need_level=" + cost + " have_level=" + mc.player.experienceLevel + " | not enough experience levels")
				.hint("gain more levels before using the anvil"));
		}
		expectedResult = res.copy();
		appliedCost = cost;
		MenuOps.quickMove(mc, menu, AnvilMenu.RESULT_SLOT);
		return Outcome.OK;
	}

	private Outcome finishApply(Minecraft mc, boolean stillOpen) {
		boolean broken = mc.level != null && !Stations.is(mc.level.getBlockState(pos), Station.ANVIL);
		if (stillOpen) {
			AnvilMenu menu = menu(mc);
			boolean taken = menu.getSlot(AnvilMenu.RESULT_SLOT).getItem().isEmpty();
			collectInputs(mc, menu);
			if (!taken) {
				return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "could not take anvil result (inventory may be full)")
					.hint("free an inventory slot and retry");
			}
		} else {
			markOpenedContainer(false);
		}
		resultNote = formatApplyResult(mc, broken);
		return Outcome.OK;
	}

	private String formatApplyResult(Minecraft mc, boolean anvilBroken) {
		return Kv.of()
			.put("result", Fmt.item(expectedResult))
			.put("cost", appliedCost)
			.put("level", mc.player.experienceLevel)
			.putIf(anvilBroken, "anvil_broken", true)
			.toString();
	}

	private static void collectInputs(Minecraft mc, AnvilMenu menu) {
		for (int s : new int[]{AnvilMenu.INPUT_SLOT, AnvilMenu.ADDITIONAL_SLOT}) {
			if (!menu.getSlot(s).getItem().isEmpty()) MenuOps.quickMove(mc, menu, s);
		}
	}

	/** 做不下去時先把放進去的東西收回背包，再以 {@code failure} 結束。 */
	private static Outcome giveUp(Minecraft mc, Outcome failure) {
		collectInputs(mc, menu(mc));
		return failure;
	}
}
