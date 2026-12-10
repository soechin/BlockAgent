package blockagent.game.tasks.station;


import blockagent.core.result.Outcome;
import blockagent.game.act.Confirm;
import blockagent.game.step.OpenMenu;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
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
import net.minecraft.core.registries.Registries;
import net.minecraft.world.inventory.EnchantmentMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.function.Predicate;

/**
 * 附魔台任務(docs/SPEC.md S4.2f)：支援 {@code preview}(讀取 3 格附魔選項與最高等級)與 {@code apply}(執行附魔)。
 */
public final class EnchantTask extends Task {
	public enum Mode {PREVIEW, APPLY}

	/** 選項出現後再等到第幾個 tick 才讀：三個選項的等級與提示分好幾個封包送來。 */
	private static final int OFFERS_MIN_TICKS = 2;

	private final Mode mode;
	private final BlockPos pos;
	private final Item item;
	private final ItemMatcher matcher;
	private final int option;
	private final Predicate<ItemStack> pullOffhandKeep;

	private ItemStack beforeItem = ItemStack.EMPTY;
	private int beforeLevel;
	private int beforeLapis;
	private String resultNote;

	public EnchantTask(Agent agent, Mode mode, BlockPos pos, Item item, ItemMatcher matcher, int option,
					   Predicate<ItemStack> pullOffhandKeep) {
		super(agent, "enchant");
		this.mode = mode;
		this.pos = pos.immutable();
		this.item = item;
		this.matcher = matcher == null ? ItemMatcher.ANY : matcher;
		this.option = option;
		this.pullOffhandKeep = pullOffhandKeep;
	}

	@Override
	public String describe() {
		return mode == Mode.PREVIEW ? "預覽附魔" : "附魔裝備";
	}

	@Override
	public String progress() {
		Kv kv = Kv.of().put("action", mode == Mode.PREVIEW ? "preview" : "apply").put("pos", Fmt.pos(pos));
		if (mode == Mode.APPLY) kv.put("option", option);
		return kv.toString();
	}

	@Override
	protected void start(Minecraft mc) {
		if (pullOffhandKeep != null && !mc.player.getOffhandItem().isEmpty()) {
			if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
			if (!agent.hands.emptyOffhand(mc, pullOffhandKeep)) {
				fail(ErrorCode.MISSING_MATERIALS, "a needed item is in the offhand and the main inventory is full",
					"drop or store one item, then enchant again");
			}
		}
	}

	@Override
	protected Step flow(Minecraft mc) {
		OpenMenu table = new OpenMenu(this, agent.guard, pos, menu -> menu instanceof EnchantmentMenu)
			.emptyHanded(agent.hands).failing("enchanting table screen did not open at " + Fmt.pos(pos));
		return Steps.seq(
			table.walkAndOpen(),
			table.whileOpen(Steps.seq(
				this::put,
				Wait.until(m -> WorkstationPolicy.enchantOffersReady(menu(m).costs, menu(m).enchantClue))
					.atLeast(OFFERS_MIN_TICKS).atMost(Confirm.SERVER_RESULT.ticks()),
				this::choose,
				Steps.defer(() -> mode == Mode.PREVIEW ? null : Steps.seq(
					Wait.until(this::enchanted).atLeast(1).atMost(Confirm.SERVER_RESULT.ticks()),
					this::finishApply)))));
	}

	@Override
	protected String result(Minecraft mc) {
		return resultNote;
	}

	private static EnchantmentMenu menu(Minecraft mc) {
		return (EnchantmentMenu) mc.player.containerMenu;
	}

	private Outcome put(Minecraft mc) {
		EnchantmentMenu menu = menu(mc);
		int placed = MenuOps.placeInto(mc, menu, 0, s -> Inv.matches(s, item, matcher), Inv.comparator(matcher), 1);
		if (placed < 1 || menu.getSlot(0).getItem().isEmpty()) {
			return giveUp(mc, Outcome.unmet(ErrorCode.MISSING_MATERIALS, "could not place " + Inv.id(item) + " into enchanting table"));
		}
		if (mode == Mode.APPLY && !Creative.isCreative(mc)) {
			int haveLapis = menu.getGoldCount();
			if (haveLapis < option) {
				MenuOps.placeInto(mc, menu, 1, s -> s.is(Items.LAPIS_LAZULI), option - haveLapis);
			}
			if (menu.getGoldCount() < option) {
				return giveUp(mc, Outcome.unmet(ErrorCode.MISSING_MATERIALS,
					"need " + option + " lapis_lazuli (have " + menu.getGoldCount() + ")").hint("get lapis_lazuli first"));
			}
		}
		return Outcome.OK;
	}

	/** 讀三個選項：預覽就記下來收工；要附魔就確認選項與等級夠，按下去。 */
	private Outcome choose(Minecraft mc) {
		EnchantmentMenu menu = menu(mc);
		String[] clues = decodeClues(mc, menu);
		WorkstationPolicy.EnchantPreview preview = WorkstationPolicy.buildEnchantPreview(menu.costs, clues, menu.levelClue);
		if (!preview.hasAny()) {
			return giveUp(mc, Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "item cannot be enchanted (already enchanted or not enchantable)")
				.hint("use an unenchanted enchantable item"));
		}
		if (mode == Mode.PREVIEW) {
			resultNote = Kv.of()
				.put("item", Fmt.item(menu.getSlot(0).getItem()))
				.put("offers", preview.summary())
				.put("max_level", preview.maxLevel())
				.put("have_level", mc.player.experienceLevel)
				.toString();
			collectInputs(mc, menu);
			return Outcome.OK;
		}
		int idx = option - 1;
		int needLv = menu.costs[idx];
		if (needLv <= 0) {
			return giveUp(mc, Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "enchant option " + option + " is not available")
				.hint("call enchant action=preview first"));
		}
		if (!Creative.isCreative(mc) && mc.player.experienceLevel < needLv) {
			return giveUp(mc, Outcome.unmet(ErrorCode.MISSING_MATERIALS,
					"need_level=" + needLv + " have_level=" + mc.player.experienceLevel + " | not enough experience levels")
				.hint("gain more levels or pick a lower option"));
		}
		beforeItem = menu.getSlot(0).getItem().copy();
		beforeLevel = mc.player.experienceLevel;
		beforeLapis = menu.getGoldCount();
		MenuOps.pressButton(mc, menu, idx);
		return Outcome.OK;
	}

	/** 伺服器附魔了：物品變了、等級扣了或青金石少了，任一樣成立就算。 */
	private boolean enchanted(Minecraft mc) {
		EnchantmentMenu menu = menu(mc);
		ItemStack cur = menu.getSlot(0).getItem();
		return (!cur.isEmpty() && !ItemStack.isSameItemSameComponents(beforeItem, cur))
			|| mc.player.experienceLevel < beforeLevel
			|| menu.getGoldCount() < beforeLapis;
	}

	private Outcome finishApply(Minecraft mc) {
		EnchantmentMenu menu = menu(mc);
		boolean changed = enchanted(mc);
		ItemStack result = menu.getSlot(0).getItem().copy();
		collectInputs(mc, menu);
		if (!changed) {
			return Outcome.timeout(ErrorCode.TIMEOUT, "enchantment did not apply").hint("check levels and lapis_lazuli, then retry");
		}
		resultNote = Kv.of()
			.put("result", Fmt.item(result))
			.put("level", mc.player.experienceLevel)
			.put("lapis_left", Inv.countWithOffhand(mc.player, Items.LAPIS_LAZULI))
			.toString();
		return Outcome.OK;
	}

	private static String[] decodeClues(Minecraft mc, EnchantmentMenu menu) {
		String[] out = new String[3];
		var reg = mc.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
		for (int i = 0; i < 3; i++) {
			int id = menu.enchantClue[i];
			if (id < 0) continue;
			final int slotIdx = i;
			reg.get(id).ifPresent(h -> {
				String n = h.getRegisteredName();
				out[slotIdx] = n.startsWith("minecraft:") ? n.substring(10) : n;
			});
		}
		return out;
	}

	private static void collectInputs(Minecraft mc, EnchantmentMenu menu) {
		for (int s = 0; s <= 1; s++) {
			if (!menu.getSlot(s).getItem().isEmpty()) MenuOps.quickMove(mc, menu, s);
		}
	}

	/** 做不下去時先把放進去的東西收回背包，再以 {@code failure} 結束。 */
	private static Outcome giveUp(Minecraft mc, Outcome failure) {
		collectInputs(mc, menu(mc));
		return failure;
	}
}
