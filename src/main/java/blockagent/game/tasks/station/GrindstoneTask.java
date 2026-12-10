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
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.inventory.GrindstoneMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;

import java.util.function.Predicate;

/**
 * 砂輪任務(docs/SPEC.md S4.2h)：拆除非詛咒附魔換取經驗，或將兩件同種裝備合修並清附魔。
 * 關閉介面後原地短暫停留讓掉出的經驗球吸收再回報結果。
 */
public final class GrindstoneTask extends Task {
	/** 結果格有東西以後再等到第幾個 tick 才拿：結果會隨第二格的內容再更新一次。 */
	private static final int RESULT_MIN_TICKS = 2;
	/** 拿走成品後至少等幾個 tick、最多等幾個 tick 讓拆附魔噴出的經驗球被吸進來，再回報拿到多少經驗。 */
	private static final int ABSORB_MIN_TICKS = 3;
	private static final int ABSORB_MAX_TICKS = 15;

	private final BlockPos pos;
	private final Item item;
	private final ItemMatcher matcher;
	private final Item secondItem;
	private final ItemMatcher secondMatcher;
	private final Predicate<ItemStack> pullOffhandKeep;

	private ItemStack expectedResult = ItemStack.EMPTY;
	private int beforeXp;

	public GrindstoneTask(Agent agent, BlockPos pos, Item item, ItemMatcher matcher,
						  Item secondItem, ItemMatcher secondMatcher, Predicate<ItemStack> pullOffhandKeep) {
		super(agent, "grindstone");
		this.pos = pos.immutable();
		this.item = item;
		this.matcher = matcher == null ? ItemMatcher.ANY : matcher;
		this.secondItem = secondItem;
		this.secondMatcher = secondMatcher == null ? ItemMatcher.ANY : secondMatcher;
		this.pullOffhandKeep = pullOffhandKeep;
	}

	@Override
	public String describe() {
		return secondItem == null ? "砂輪拆附魔" : "砂輪合修";
	}

	@Override
	public String progress() {
		return Kv.of().put("pos", Fmt.pos(pos)).put("item", Inv.id(item)).toString();
	}

	@Override
	protected void start(Minecraft mc) {
		if (pullOffhandKeep != null && !mc.player.getOffhandItem().isEmpty()) {
			if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
			if (!agent.hands.emptyOffhand(mc, pullOffhandKeep)) {
				fail(ErrorCode.MISSING_MATERIALS, "a needed item is in the offhand and the main inventory is full",
					"drop or store one item, then retry grindstone");
			}
		}
	}

	@Override
	protected Step flow(Minecraft mc) {
		OpenMenu grindstone = new OpenMenu(this, agent.guard, pos, menu -> menu instanceof GrindstoneMenu)
			.emptyHanded(agent.hands).failing("grindstone screen did not open at " + Fmt.pos(pos));
		return Steps.seq(
			grindstone.walkAndOpen(),
			grindstone.whileOpen(Steps.seq(
				this::put,
				Wait.until(m -> !menu(m).getSlot(GrindstoneMenu.RESULT_SLOT).getItem().isEmpty())
					.atLeast(RESULT_MIN_TICKS).atMost(Confirm.SERVER_RESULT.ticks()),
				this::take,
				Wait.until(m -> menu(m).getSlot(GrindstoneMenu.RESULT_SLOT).getItem().isEmpty()).atLeast(1).atMost(Confirm.RESULT_TAKEN.ticks()),
				this::collect)),
			Steps.run(this::closeOwnMenu),
			Wait.until(m -> Sense.now(m).in(ExperienceOrb.class, new AABB(m.player.blockPosition()).inflate(4.0), ExperienceOrb::isAlive).isEmpty())
				.atLeast(ABSORB_MIN_TICKS).atMost(ABSORB_MAX_TICKS));
	}

	private static GrindstoneMenu menu(Minecraft mc) {
		return (GrindstoneMenu) mc.player.containerMenu;
	}

	private Outcome put(Minecraft mc) {
		GrindstoneMenu menu = menu(mc);
		int placed1 = MenuOps.placeInto(mc, menu, GrindstoneMenu.INPUT_SLOT,
			s -> Inv.matches(s, item, matcher), Inv.comparator(matcher), 1);
		if (placed1 < 1 || menu.getSlot(GrindstoneMenu.INPUT_SLOT).getItem().isEmpty()) {
			return giveUp(mc, Outcome.unmet(ErrorCode.MISSING_MATERIALS, "could not place " + Inv.id(item) + " into grindstone"));
		}
		if (secondItem != null) {
			int placed2 = MenuOps.placeInto(mc, menu, GrindstoneMenu.ADDITIONAL_SLOT,
				s -> Inv.matches(s, secondItem, secondMatcher), Inv.comparator(secondMatcher), 1);
			if (placed2 < 1 || menu.getSlot(GrindstoneMenu.ADDITIONAL_SLOT).getItem().isEmpty()) {
				return giveUp(mc, Outcome.unmet(ErrorCode.MISSING_MATERIALS,
					"could not place " + Inv.id(secondItem) + " into grindstone second slot"));
			}
		}
		return Outcome.OK;
	}

	private Outcome take(Minecraft mc) {
		GrindstoneMenu menu = menu(mc);
		ItemStack res = menu.getSlot(GrindstoneMenu.RESULT_SLOT).getItem();
		if (res.isEmpty()) {
			return giveUp(mc, Outcome.unmet(ErrorCode.INVALID_ARGUMENT,
					"grindstone produced no result (no removable enchantments or items cannot be combined)")
				.hint("provide an enchanted item or two identical damageable items"));
		}
		expectedResult = res.copy();
		beforeXp = mc.player.totalExperience;
		MenuOps.quickMove(mc, menu, GrindstoneMenu.RESULT_SLOT);
		return Outcome.OK;
	}

	private Outcome collect(Minecraft mc) {
		GrindstoneMenu menu = menu(mc);
		boolean taken = menu.getSlot(GrindstoneMenu.RESULT_SLOT).getItem().isEmpty();
		collectInputs(mc, menu);
		if (taken) return Outcome.OK;
		return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "could not take grindstone result (inventory may be full)")
			.hint("free an inventory slot and retry");
	}

	@Override
	protected String result(Minecraft mc) {
		int gained = Math.max(0, mc.player.totalExperience - beforeXp);
		return Kv.of()
			.put("result", Fmt.item(expectedResult))
			.put("level", mc.player.experienceLevel)
			.put("xp_gained", gained)
			.toString();
	}

	private static void collectInputs(Minecraft mc, GrindstoneMenu menu) {
		for (int s : new int[]{GrindstoneMenu.INPUT_SLOT, GrindstoneMenu.ADDITIONAL_SLOT}) {
			if (!menu.getSlot(s).getItem().isEmpty()) MenuOps.quickMove(mc, menu, s);
		}
	}

	/** 做不下去時先把放進去的東西收回背包，再以 {@code failure} 結束。 */
	private static Outcome giveUp(Minecraft mc, Outcome failure) {
		collectInputs(mc, menu(mc));
		return failure;
	}
}
