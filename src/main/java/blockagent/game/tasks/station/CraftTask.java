package blockagent.game.tasks.station;

import blockagent.game.scan.BlockScan;
import blockagent.game.scan.Reach;
import blockagent.core.combat.CombatPolicy;
import blockagent.core.items.Recipes;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.core.world.Station;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.act.Confirm;
import blockagent.game.act.MenuOps;
import blockagent.game.act.PlaceBlock;
import blockagent.game.scan.Stations;
import blockagent.game.step.Attempts;
import blockagent.game.step.MenuSettle;
import blockagent.game.step.OpenMenu;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.tasks.Task;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 合成(M2.8 的 craft)：依事前檢查的計畫一步一步做。
 * 需要工作台時，附近有就走過去用(別人的也可以)，沒有就用背包材料做一個放下。
 *
 * <p>流程是一批一批做({@link #nextBatch})：每一批先確保工作台開著，再清合成格、逐格放材料、取出產物。
 * 被反射打斷時合成格清空、工作台關掉，恢復後從還沒做完的那一批重新開始。
 */
public final class CraftTask extends Task {
	/** 單格在伺服器回補後數量仍少於本批需求時，最多補填幾次。 */
	static final int MAX_CELL_REFILLS = 2;
	/** 取出產物後至少等幾個 tick 才看伺服器回了沒：回應最快也要一個來回，太早看只會看到客戶端自己預測的 1 個。 */
	static final int TAKE_MIN_TICKS = 3;
	/** 取出產物後合成格還有剩料(配方的容器類材料)時，最多清幾個 tick。 */
	static final int LEFTOVER_CLEAR_TICKS = 3;

	private static final Outcome HELD_STUCK = Outcome.unmet(ErrorCode.INTERRUPTED, "could not return held crafting item to inventory")
		.hint("drop or store one item, then craft again");
	private static final Outcome GRID_STUCK = Outcome.unmet(ErrorCode.INTERRUPTED, "crafting grid is not empty and could not be cleared")
		.hint("drop or store some items, then craft again");

	/** 計算目標合成格還差幾個材料才達到本批所需數量(純邏輯)。 */
	static int cellShortfall(int currentCount, int batch) {
		return Math.max(0, batch - Math.max(0, currentCount));
	}

	private final Recipes.Plan plan;
	private final String target;
	private final int count;
	private final java.util.Set<String> pullOffhandKeep;
	private BlockPos tablePos;
	private int stepIdx = -1;
	private int craftsLeft;
	private int batch;
	private int startTargetCount = -1;
	private boolean ownTableUsed;
	/** 剛拿出產物：拿的是什麼、拿之前背包裡有幾個、當時容器的狀態編號(null 表示這一批還沒拿，或已經結算)。 */
	private Item takeItem;
	private int takeBefore;
	private int takeState;

	public CraftTask(Agent agent, Recipes.Plan plan, String target, int count, BlockPos tableNearby) {
		this(agent, plan, target, count, tableNearby, null);
	}

	/** {@code pullOffhandKeep} 非 null 表示合成會用到副手材料，開工時先換回主背包並避開這些保留物品 ID(R12)。 */
	public CraftTask(Agent agent, Recipes.Plan plan, String target, int count, BlockPos tableNearby, java.util.Set<String> pullOffhandKeep) {
		super(agent, "craft");
		this.plan = plan;
		this.target = target;
		this.count = count;
		this.tablePos = tableNearby;
		this.pullOffhandKeep = pullOffhandKeep == null ? null : java.util.Set.copyOf(pullOffhandKeep);
	}

	static Item item(String id) {
		return BuiltInRegistries.ITEM.getValue(Identifier.parse(id));
	}

	public static BlockPos findTable(Agent agent, Minecraft mc) {
		BlockPos reachable = BlockScan.scan(mc, Stations.blocks(Station.CRAFTING_TABLE), 6, 1, p -> tableInReach(mc, p)).stream().findFirst().orElse(null);
		if (reachable != null) return reachable;
		if (avoidWalkingForTable(agent, mc)) return null;
		BlockPos owned = BlockScan.scan(mc, Stations.blocks(Station.CRAFTING_TABLE), 16, 1, agent.guard::isOwned).stream().findFirst().orElse(null);
		if (owned != null) return owned;
		return BlockScan.scan(mc, Stations.blocks(Station.CRAFTING_TABLE), 16, 1, null).stream().findFirst().orElse(null);
	}

	private static boolean avoidWalkingForTable(Agent agent, Minecraft mc) {
		return !mc.player.getAbilities().invulnerable && agent.observation.danger(mc).level() == CombatPolicy.DangerLevel.HIGH;
	}

	private static boolean localPlacementVisible(Minecraft mc, BlockPos pos) {
		Vec3 top = Vec3.atCenterOf(pos.below()).add(0, 0.49, 0);
		var hit = mc.level.clip(new ClipContext(mc.player.getEyePosition(), top,
			ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
		return hit.getBlockPos().equals(pos.below()) && hit.getDirection() == Direction.UP;
	}

	private static boolean tableInReach(Minecraft mc, BlockPos table) {
		if (!Reach.canReach(mc.player, table)) return false;
		var hit = mc.level.clip(new ClipContext(mc.player.getEyePosition(), Vec3.atCenterOf(table),
			ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
		return hit.getBlockPos().equals(table) && hit.getType() == HitResult.Type.BLOCK;
	}

	@Override
	public String describe() {
		return "合成 " + name(item(target)) + "×" + count;
	}

	static String shortId(String id) {
		return id.startsWith("minecraft:") ? id.substring(10) : id;
	}

	@Override
	public String progress() {
		Minecraft mc = Minecraft.getInstance();
		int have = mc.player == null || startTargetCount < 0 ? 0 : Inv.count(mc.player, item(target)) - startTargetCount;
		return "item=" + shortId(target) + " made=" + Math.max(0, have) + "/" + count + " step=" + Math.min(plan.steps().size(), Math.max(0, stepIdx + 1)) + "/" + plan.steps().size();
	}

	@Override
	protected void start(Minecraft mc) {
		if (pullOffhandKeep != null && !mc.player.getOffhandItem().isEmpty()) {
			if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
			if (!agent.hands.emptyOffhand(mc, s -> pullOffhandKeep.contains(BuiltInRegistries.ITEM.getKey(s.getItem()).toString()))) {
				fail(ErrorCode.MISSING_MATERIALS, "a needed material is in the offhand and the main inventory is full",
					"drop or store one item, then craft again");
				return;
			}
		}
		if (mc.player.containerMenu != mc.player.inventoryMenu
			|| (mc.player.containerMenu.getCarried().isEmpty() && !hasGridItems(mc.player.containerMenu))) {
			startTargetCount = Inv.count(mc.player, item(target));
		}
	}

	private Recipes.Step step() {
		return plan.steps().get(stepIdx);
	}

	private boolean onTable() {
		return mc().player.containerMenu instanceof CraftingMenu;
	}

	private static Minecraft mc() {
		return Minecraft.getInstance();
	}

	private static String id(ItemStack stack) {
		return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
	}

	@Override
	protected Step flow(Minecraft mc) {
		return Steps.seq(
			Steps.loop(this::nextBatch),
			Steps.run(this::closeOwnMenu));
	}

	@Override
	protected String result(Minecraft mc) {
		return ownTableUsed ? "placed_table=" + Fmt.pos(tablePos) : "";
	}

	/** 下一批要做的事；計畫的每一步都做完時回傳 null。被反射打斷後也從這裡重新開始。 */
	private Step nextBatch() {
		// 取出產物後才被打斷：暫停期間伺服器已經同步了，先把那一批算完
		Outcome settled = settleTake(mc());
		if (!settled.ok()) return Steps.result(settled);
		while (craftsLeft <= 0) {
			stepIdx++;
			if (stepIdx >= plan.steps().size()) return null;
			craftsLeft = step().crafts();
		}
		return Steps.seq(Steps.defer(this::table), Steps.defer(this::batch));
	}

	/** 這一步要用工作台而畫面還沒開：有工作台就走過去(太危險就不走)，沒有或搆不到就放一個，再打開它。 */
	private Step table() {
		if (!step().recipe().needsTable() || onTable()) return null;
		return Steps.seq(
			Steps.defer(() -> tableStands(mc()) ? new WalkTo(this, tablePos, m -> tableInReach(m, tablePos),
				_ -> Outcome.unmet(ErrorCode.PATH_BLOCKED, "cannot reach the crafting table at " + Fmt.pos(tablePos)))
				.giveUpWhen(m -> avoidWalkingForTable(agent, m)) : null),
			Steps.defer(() -> tableStands(mc()) && tableInReach(mc(), tablePos) ? null : placeTable(mc())),
			Steps.defer(() -> new OpenMenu(this, agent.guard, tablePos, menu -> menu instanceof CraftingMenu)
				.failing("could not open the crafting table").open()));
	}

	private boolean tableStands(Minecraft mc) {
		return tablePos != null && Stations.is(mc.level.getBlockState(tablePos), Station.CRAFTING_TABLE);
	}

	private Step placeTable(Minecraft mc) {
		MenuOps.close(mc);
		boolean sheltered = avoidWalkingForTable(agent, mc) && !mc.level.canSeeSky(mc.player.blockPosition().above());
		BlockPos spot = PlaceBlock.findSpot(mc, p -> agent.guard.canPlaceInto(mc.level, p).allowed()
			&& (!sheltered || !mc.level.canSeeSky(p.above()) && localPlacementVisible(mc, p)));
		if (spot == null) return Steps.result(Outcome.unmet(ErrorCode.NO_STATION, "no free spot to place a crafting table"));
		// 送出前就記下位置：放到一半被打斷時，恢復後看得到那裡已經有工作台，不會再放第二個(P3-H7)
		tablePos = spot;
		ownTableUsed = true;
		return Steps.perform(new PlaceBlock(agent.guard, agent.tracker, agent.hands, spot, s -> s.is(Stations.item(Station.CRAFTING_TABLE)))
			.unlessAlready(st -> Stations.is(st, Station.CRAFTING_TABLE))
			.failing(ErrorCode.NO_STATION, "no crafting table in inventory", "could not place the crafting table"));
	}

	/** 做一批：清掉合成格的殘留、逐格放材料、取出產物。格子編號照這時開著的畫面算，畫面中途換掉就中止。 */
	private Step batch() {
		Minecraft mc = mc();
		Recipes.Recipe r = step().recipe();
		AbstractContainerMenu open = mc.player.containerMenu;
		if (!(open instanceof CraftingMenu) && open != mc.player.inventoryMenu) {
			// 還開著別的容器(例如熔爐)：在那個畫面點「合成格」其實是點熔爐的燃料格和背包格，
			// 會誤報缺料。先關掉，改用背包的 2×2 合成格。
			MenuOps.close(mc);
			markOpenedContainer(false);
			open = mc.player.inventoryMenu;
		}
		AbstractContainerMenu m = open;
		int gridW = m instanceof CraftingMenu ? 3 : 2;
		// 每格最多放到材料的堆疊上限(弓 1、雪球 16…)，一批就只能做這麼多次(C7)
		batch = Math.min(craftsLeft, 64);
		for (Recipes.Ingredient ing : r.grid()) {
			if (ing == null) continue;
			int idx = Inv.find(mc.player, st -> ing.options().contains(id(st)));
			if (idx >= 0) batch = Math.min(batch, mc.player.getInventory().getItem(idx).getMaxStackSize());
		}
		List<Step> steps = new ArrayList<>();
		steps.add(Steps.defer(() -> cleanGrid(m)));
		if (r.kind() == Recipes.Kind.SHAPED) {
			for (int y = 0; y < r.height(); y++) {
				for (int x = 0; x < r.width(); x++) {
					Recipes.Ingredient ing = r.grid().get(y * r.width() + x);
					if (ing != null) steps.add(fillCell(m, 1 + y * gridW + x, ing));
				}
			}
		} else {
			for (int i = 0; i < r.grid().size(); i++) steps.add(fillCell(m, 1 + i, r.grid().get(i)));
		}
		steps.add(takeResult(m));
		return Steps.guard(now -> screenOpen(now, m), Steps.seq(steps.toArray(Step[]::new)));
	}

	/** 這一批綁定的畫面若在中途被關掉或換掉(不管是不是要用工作台的配方)，立刻中止，絕不把格子點進玩家盔甲欄(P3-H7)。 */
	private Outcome screenOpen(Minecraft mc, AbstractContainerMenu m) {
		if (mc.player.containerMenu != m) return Outcome.changed(ErrorCode.INTERRUPTED, "crafting screen was closed");
		if (step().recipe().needsTable() && !(m instanceof CraftingMenu)) {
			return Outcome.changed(ErrorCode.INTERRUPTED, "crafting table screen was closed");
		}
		return Outcome.OK;
	}

	private static List<Integer> gridSlots(AbstractContainerMenu m) {
		int n = m instanceof CraftingMenu ? 9 : 4;
		List<Integer> out = new ArrayList<>();
		for (int i = 1; i <= n; i++) out.add(i);
		return out;
	}

	private static boolean hasGridItems(AbstractContainerMenu m) {
		for (int g : gridSlots(m)) if (m.getSlot(g).hasItem()) return true;
		return false;
	}

	private static boolean clearGrid(Minecraft mc, AbstractContainerMenu m) {
		boolean cleared = false;
		for (int g : gridSlots(m)) {
			if (m.getSlot(g).hasItem()) {
				MenuOps.quickMove(mc, m, g);
				cleared = true;
			}
		}
		return cleared;
	}

	/** 開工前先清掉殘留在合成格或游標上的物品，避免混進這一批的配方讓結果格變空；清乾淨後才記下開工前有幾個成品。 */
	private Step cleanGrid(AbstractContainerMenu m) {
		Step counted = Steps.run(mc -> {
			if (startTargetCount < 0) startTargetCount = Inv.count(mc.player, item(target));
		});
		if (m.getCarried().isEmpty() && !hasGridItems(m)) return counted;
		Step sweep = Steps.run(mc -> {
			MenuOps.returnCarried(mc, m, -1);
			clearGrid(mc, m);
		});
		return Steps.seq(
			Steps.within(Confirm.MENU_QUIET.ticks(),
				Steps.loop(() -> m.getCarried().isEmpty() && !hasGridItems(m) ? null : Steps.seq(sweep, new MenuSettle(GRID_STUCK))),
				_ -> GRID_STUCK),
			counted);
	}

	/**
	 * 把一格放到這一批需要的數量。放完要等伺服器對齊才知道真的進去幾個：放木板這類中繼配方會讓伺服器更新結果格並補送內容，
	 * 緊接著點下一格會撞上材料還在游標上的中途狀態。對齊後數量還不夠就補，補了幾次仍不夠才算缺料。
	 */
	private Step fillCell(AbstractContainerMenu m, int slot, Recipes.Ingredient ing) {
		Attempts fills = new Attempts(1 + MAX_CELL_REFILLS);
		String label = ing.label().replace("minecraft:", "");
		return Steps.loop(() -> {
			// 上一次點擊後伺服器補送的內容還沒收斂：先等游標清空再放，不要誤判背包缺料
			if (!m.getCarried().isEmpty()) return new MenuSettle(HELD_STUCK);
			int need = cellShortfall(m.getSlot(slot).getItem().getCount(), batch);
			if (need == 0) return null;
			if (!fills.take()) return Steps.result(Outcome.unmet(ErrorCode.MISSING_MATERIALS, "not enough " + label + ": short by " + need));
			Step place = mc -> {
				int placed = MenuOps.placeInto(mc, m, slot, s -> ing.options().contains(id(s)), need);
				return placed >= need ? Outcome.OK
					: Outcome.unmet(ErrorCode.MISSING_MATERIALS, "not enough " + label + ": short by " + (need - placed));
			};
			return Steps.seq(place, new MenuSettle(HELD_STUCK));
		});
	}

	/** 等結果格出現這一步的產物，整疊取出，再照背包實際多出來的數量結算。 */
	private Step takeResult(AbstractContainerMenu m) {
		String want = step().recipe().result();
		Step take = Steps.run(mc -> {
			takeItem = m.getSlot(0).getItem().getItem();
			takeBefore = Inv.count(mc.player, takeItem);
			takeState = m.getStateId();
			MenuOps.quickMove(mc, m, 0);
		});
		return Steps.onRelease(Steps.seq(
			Wait.until(_ -> id(m.getSlot(0).getItem()).equals(want) && !m.getSlot(0).getItem().isEmpty())
				.atMost(Confirm.RESULT_SLOT.ticks()).orFail(_ -> notProduced(m, want)),
			take,
			// 一次做幾個是伺服器算的(客戶端只預測得到 1 個)：等伺服器送回更新(狀態編號變了)再數
			Wait.until(_ -> m.getStateId() != takeState).atLeast(TAKE_MIN_TICKS).atMost(Confirm.QUICK_MOVE.ticks()),
			this::settleTake,
			Wait.until(mc -> !clearGrid(mc, m)).atMost(LEFTOVER_CLEAR_TICKS)), this::settleArrived);
	}

	private static Outcome notProduced(AbstractContainerMenu m, String want) {
		ItemStack res = m.getSlot(0).getItem();
		return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "grid did not produce " + shortId(want) + " (result slot: "
			+ (res.isEmpty() ? "empty" : Inv.id(res) + ":" + res.getCount()) + "); the server's recipes may differ");
	}

	/**
	 * 照背包實際多出來的數量算這一批做了幾次(C7)：背包滿了的話只拿得到一部分，不能當成整批都做好了。
	 * 還沒取出或已經結算過就什麼都不做。
	 */
	private Outcome settleTake(Minecraft mc) {
		if (takeItem == null) return Outcome.OK;
		int crafted = Math.max(0, Inv.count(mc.player, takeItem) - takeBefore) / Math.max(1, step().recipe().resultCount());
		takeItem = null;
		craftsLeft -= crafted;
		if (crafted >= batch) return Outcome.OK;
		return Outcome.unmet(ErrorCode.INTERRUPTED, "inventory is full: crafted " + crafted + " of " + batch + " "
			+ shortId(step().recipe().result()) + " in this batch").hint("drop or store some items, then craft again");
	}

	/**
	 * 等伺服器回應時被進食或自衛打斷，而產物已經整批進了背包：趁反射還沒吃掉麵包、射掉箭之前先結算，
	 * 免得恢復後數量對不上而誤判背包滿(P3-H7)。還沒到齊就留到恢復後由 {@link #nextBatch} 結算。
	 */
	private void settleArrived(Minecraft mc) {
		if (takeItem == null || mc.player == null) return;
		int expected = batch * Math.max(1, step().recipe().resultCount());
		if (Inv.count(mc.player, takeItem) - takeBefore >= expected) {
			craftsLeft -= batch;
			takeItem = null;
		}
	}

	/** 歸還游標上的東西；沒做完就把合成格清回背包，再關掉自己開的工作台。 */
	@Override
	protected void tidy(Minecraft mc) {
		if (mc.player != null && mc.player.containerMenu != null) {
			AbstractContainerMenu m = mc.player.containerMenu;
			MenuOps.returnCarried(mc, m, -1);
			boolean craftingGrid = m instanceof CraftingMenu || m == mc.player.inventoryMenu;
			if (status != Status.DONE && craftingGrid) clearGrid(mc, m);
		}
		closeOwnMenu(mc);
	}
}
