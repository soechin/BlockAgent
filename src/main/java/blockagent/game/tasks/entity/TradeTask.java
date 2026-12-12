package blockagent.game.tasks.entity;


import blockagent.game.step.Kit;
import blockagent.core.result.Outcome;
import blockagent.game.act.Confirm;
import blockagent.game.step.Attempts;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.tasks.EntityTask;
import blockagent.game.act.MenuOps;
import blockagent.core.entity.TradeMath;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.world.RuleGuard;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;

import java.util.Map;

/**
 * 跟村民或流浪商人交易：走近、空手按右鍵開交易畫面({@link RuleGuard#openingTrade} 只放行這一下)，
 * {@code list} 讀完交易清單就關；{@code trade} 選一筆交易、換指定次數後關。
 * 選交易照原版按鈕的做法(javap 26.3 {@code MerchantScreen.postButtonClick})：本地 {@code setSelectionHint}、
 * {@code tryMoveItems} 再送 {@link ServerboundSelectTradePacket}，伺服器自己把付款物品搬進付款格。
 * 每次從產物格拿一份(PICKUP)就是換一次(javap 26.3 {@code MerchantResultSlot.onTake} 扣付款)，不用 shift 點，
 * 因為 shift 點會一直換到付款格用完。
 */
public final class TradeTask extends EntityTask {
	public enum Mode {LIST, TRADE}

	/** 交易畫面開了以後至少等這麼多 tick 才讀交易清單(同 {@code OpenMenu} 等容器內容：開畫面封包早於內容封包，DEV_RULES §2)。 */
	private static final int SYNC_MIN_TICKS = 3;
	/** 按右鍵最多按幾次(同 {@code OpenMenu} 開容器：每次等 {@link Confirm#MENU_OPENED})。 */
	private static final int OPEN_ATTEMPTS = 3;
	/** 選交易後至少等這麼多 tick 才拿產物：伺服器搬付款、算產物再同步回來要來回一趟(同鍛造台、鐵砧)。 */
	private static final int RESULT_MIN_TICKS = 3;
	/** 拿完一份後固定等 3 tick 再選下一份。設計取捨：讓伺服器扣付款、重算產物的結果先同步回來(同 {@link #RESULT_MIN_TICKS} 的來回一趟)；少等會怎樣沒有量過。 */
	private static final int TAKE_GAP_TICKS = 3;
	/** 產物格空了就重選一次交易補付款；連續重選這麼多次都沒換到就停。 */
	private static final int MAX_RESELECTS = 2;

	private final Mode mode;
	/** 第幾筆交易(從 1 起算，跟 list 回報的一樣)；list 時不用。 */
	private final int offerNo;
	private final int wanted;
	/** 做到哪一段(給進度顯示)。 */
	private String state = "approach";
	private Map<String, Integer> before;
	private int goal;
	private int traded;
	private Attempts reselects = new Attempts(MAX_RESELECTS);
	/** 換到一半換不下去了(產物沒出來、背包滿了)：已經換到的照樣回報。 */
	private boolean halted;
	private String stopped;
	private ItemStack resultItem = ItemStack.EMPTY;
	/** 結果已經寫好了(被打斷後回來不再重開畫面)。 */
	private String resultNote;

	public TradeTask(Kit kit, Entity merchant, Mode mode, int offerNo, int wanted) {
		super(kit, "trade", merchant);
		this.mode = mode;
		this.offerNo = offerNo;
		this.wanted = wanted;
	}

	@Override
	public String describe() {
		return (mode == Mode.LIST ? "看 " + hudName() + " 的交易" : "跟 " + hudName() + " 交易");
	}

	@Override
	public String progress() {
		Kv kv = Kv.of().put("action", mode == Mode.LIST ? "list" : "trade").put("target", targetName)
			.putIf(running(), "state", state);
		if (mode == Mode.TRADE) kv.put("offer", offerNo).put("traded", traded + "/" + wanted);
		return kv.toString();
	}

	@Override
	public Progress hudProgress() {
		return mode == Mode.TRADE ? new Progress(traded, wanted) : null;
	}

	@Override
	protected void start(Minecraft mc) {
		before = Inv.summary(mc.player);
	}

	/**
	 * 走近 → 空手按右鍵開交易畫面 → 等交易清單 → 讀清單或逐次換 → 把付款格剩下的收回來、關畫面。
	 * 被打斷時畫面會關掉：回來重新走近、開畫面，已經換到的次數照算。
	 */
	@Override
	protected Step flow(Minecraft mc) {
		return Steps.defer(() -> resultNote != null ? null : visit());
	}

	@Override
	protected String result(Minecraft mc) {
		if (mode == Mode.LIST) return resultNote;
		String change = Inv.diff(before, Inv.summary(mc.player));
		return Kv.of().raw(resultNote).putIf(!change.isEmpty(), "inv_change", change).toString();
	}

	private Step label(String name) {
		return Steps.run(_ -> state = name);
	}

	private static MerchantMenu menu(Minecraft mc) {
		return (MerchantMenu) mc.player.containerMenu;
	}

	private static boolean open(Minecraft mc) {
		return mc.player.containerMenu instanceof MerchantMenu;
	}

	private Step visit() {
		String notOpened = targetName + " did not open a trading screen (asleep, a baby, has no trades, or trading with someone else)";
		// 拿著東西按右鍵可能是用那個東西(命名牌、拴繩、生怪蛋)，空手才只會開交易畫面
		Step press = Steps.retry(OPEN_ATTEMPTS, () -> Steps.seq(
			label("approach"),
			approach(),
			label("open"),
			Steps.run(m -> {
				if (!open(m)) MenuOps.close(m);
			}),
			Steps.mapFailure(Steps.perform(use().asTrade()
				.holding(ItemStack::isEmpty, ErrorCode.INVALID_ARGUMENT, "need an empty hand to trade but the inventory has no free slot")
				.until(Confirm.MENU_OPENED, TradeTask::open).failing(notOpened, notOpened)), o -> switch (o.kind()) {
					// 走近之後牠又走開了：當成這一次沒開成，重來
					case UNMET -> o.code() == ErrorCode.PATH_BLOCKED ? Outcome.timeout(ErrorCode.NO_STATION, notOpened)
						: o.hint("drop or store one item, then retry trade");
					case REJECTED -> Outcome.timeout(ErrorCode.NO_STATION, notOpened);
					default -> o;
				})));
		Step opened = Steps.mapFailure(press, o -> {
			if (o.kind() != Outcome.Kind.TIMEOUT) return o;
			var v = kit.guard.blockedWithin(OPEN_ATTEMPTS * Confirm.MENU_OPENED.ticks());
			return v != null ? Outcome.refused(v.code(), notOpened + "; blocked by a rule: " + v.reason()) : Outcome.unmet(ErrorCode.NO_STATION, notOpened);
		});
		Step inside = Steps.guard(m -> open(m) ? Outcome.OK : Outcome.changed(ErrorCode.INTERRUPTED, "trading screen was closed"), Steps.seq(
			label("sync"),
			Wait.until(m -> menu(m).getStateId() != 0 && !menu(m).getOffers().isEmpty()).atLeast(SYNC_MIN_TICKS).atMost(Confirm.MENU_CONTENT.ticks()),
			label("work"),
			Steps.defer(this::work)));
		// 不論成敗都把畫面收好再回報
		Step closing = Steps.mapFailure(inside, o -> {
			closeScreen(Minecraft.getInstance());
			return o;
		});
		return Steps.seq(opened, Steps.run(_ -> markOpenedContainer(true)), closing, Steps.run(this::closeScreen));
	}

	/** 付款格剩下的東西原版關畫面時只在伺服器搬回背包，客戶端要等同步；自己先搬回來，背包差異才當下就對。 */
	private void closeScreen(Minecraft mc) {
		if (open(mc)) {
			MerchantMenu menu = menu(mc);
			for (int s : new int[]{MenuSlots.PAYMENT1, MenuSlots.PAYMENT2}) {
				if (!menu.getSlot(s).getItem().isEmpty()) MenuOps.quickMove(mc, menu, s);
			}
		}
		closeOwnMenu(mc);
	}

	/** 交易清單送來了：讀清單，或決定要換幾次再逐次換。選錯編號、沒貨或付款不夠一次都換不了就直接失敗。 */
	private Step work() {
		MerchantMenu menu = menu(Minecraft.getInstance());
		MerchantOffers offers = menu.getOffers();
		if (offers.isEmpty()) return Steps.result(Outcome.unmet(ErrorCode.INVALID_ARGUMENT, targetName + " has no trades"));
		if (mode == Mode.LIST) {
			resultNote = listing(menu).toString();
			return null;
		}
		if (offerNo < 1 || offerNo > offers.size()) {
			return Steps.result(Outcome.unmet(ErrorCode.INVALID_ARGUMENT, "offer " + offerNo + " does not exist (this merchant has " + offers.size() + ")")
				.hint("call trade action=list first"));
		}
		MerchantOffer offer = offers.get(offerNo - 1);
		resultItem = offer.getResult().copy();
		// 被打斷後重開畫面：已經換到的照算，只規劃剩下的次數
		TradeMath.Plan plan = plan(menu, offer, wanted - traded);
		if (plan.trades() == 0 && traded == 0) {
			Kv need = Kv.of().put("offer", offerNo).put("pay", payment(offer));
			if (plan.limit() == TradeMath.Limit.STOCK) {
				return Steps.result(Outcome.unmet(ErrorCode.INVALID_ARGUMENT, need.put("left", 0) + " | this trade is out of stock")
					.hint("villagers restock at their workstation a few times a day; pick another offer or come back later"));
			}
			return Steps.result(Outcome.unmet(ErrorCode.MISSING_MATERIALS, need.put("have", have(menu, offer)) + " | not enough to pay for one trade"));
		}
		goal = traded + plan.trades();
		if (plan.limit() != TradeMath.Limit.NONE) stopped = stopReason(plan.limit());
		halted = false;
		reselects = new Attempts(MAX_RESELECTS);
		return Steps.seq(Steps.loop(this::nextTrade), Steps.run(m -> summarize(menu(m))));
	}

	private boolean resultReady(Minecraft mc) {
		ItemStack res = menu(mc).getSlot(MenuSlots.RESULT).getItem();
		return !res.isEmpty() && ItemStack.isSameItem(res, resultItem);
	}

	/** 換一次：產物格還沒有這筆交易的產物就(重新)選交易讓伺服器搬付款進來，等產物出現後拿走一份。 */
	private Step nextTrade() {
		Minecraft mc = Minecraft.getInstance();
		if (halted || traded >= goal) return null;
		Step select = resultReady(mc) ? Steps.result(Outcome.OK) : Steps.run(m -> select(m, menu(m)));
		return Steps.seq(
			select,
			Wait.until(this::resultReady).atLeast(RESULT_MIN_TICKS).atMost(Confirm.SERVER_RESULT.ticks()),
			this::take,
			Wait.until(_ -> true).atLeast(TAKE_GAP_TICKS));
	}

	private Outcome take(Minecraft mc) {
		MerchantMenu menu = menu(mc);
		if (!resultReady(mc)) {
			// 產物沒出來：下一輪重選一次，連續幾次都沒有就停
			return reselects.take() ? Outcome.OK : stopEarly(traded == 0 ? null : "no_result");
		}
		ItemStack res = menu.getSlot(MenuSlots.RESULT).getItem();
		if (Inv.mainCapacity(mc.player, res) < res.getCount()) return stopEarly("inventory_full");
		Inv.click(mc, menu, MenuSlots.RESULT, 0, ContainerInput.PICKUP);
		MenuOps.returnCarried(mc, menu, -1);
		traded++;
		reselects = new Attempts(MAX_RESELECTS);
		markProgress();
		return Outcome.OK;
	}

	/** 跟原版按交易按鈕一樣：本地先搬付款，再告訴伺服器選了哪一筆。 */
	private void select(Minecraft mc, MerchantMenu menu) {
		int index = offerNo - 1;
		menu.setSelectionHint(index);
		menu.tryMoveItems(index);
		mc.getConnection().send(new ServerboundSelectTradePacket(index));
	}

	/** 中途換不下去(產物沒出來、背包滿了)：已經換到的照樣回報；一次都沒換到才算失敗。 */
	private Outcome stopEarly(String reason) {
		boolean full = "inventory_full".equals(reason);
		if (traded == 0) {
			return Outcome.unmet(full ? ErrorCode.MISSING_MATERIALS : ErrorCode.INVALID_ARGUMENT, full ? "inventory is full" : "the trade gave no result")
				.hint(full ? "drop or store items first" : "call trade action=list to check the offer");
		}
		stopped = reason;
		halted = true;
		return Outcome.OK;
	}

	private void summarize(MerchantMenu menu) {
		MerchantOffer offer = menu.getOffers().size() >= offerNo ? menu.getOffers().get(offerNo - 1) : null;
		ItemStack got = resultItem.copyWithCount(resultItem.getCount() * traded);
		resultNote = Kv.of().put("got", Fmt.item(got)).putIf(offer != null, "left", offer == null ? null : usesLeft(offer))
			.putIf(stopped != null, "stopped", stopped).toString();
	}

	/** 交易清單：每筆編號、付什麼、得到什麼、補貨前還能換幾次、身上的東西夠換幾次。 */
	private Kv listing(MerchantMenu menu) {
		Kv kv = Kv.of();
		if (target instanceof Villager v) {
			kv.put("profession", Fmt.profession(v)).put("level", menu.getTraderLevel());
		}
		MerchantOffers offers = menu.getOffers();
		kv.put("offers", offers.size());
		for (int i = 0; i < offers.size(); i++) {
			MerchantOffer o = offers.get(i);
			int can = plan(menu, o, Integer.MAX_VALUE).trades();
			kv.put("offer" + (i + 1), "pay=" + payment(o) + " get=" + Fmt.item(o.getResult()) + " left=" + usesLeft(o) + " can=" + can);
		}
		return kv;
	}

	private static TradeMath.Plan plan(MerchantMenu menu, MerchantOffer offer, int wanted) {
		ItemStack a = offer.getCostA();
		ItemStack b = offer.getCostB();
		return TradeMath.plan(wanted, usesLeft(offer), a.getCount(), countPayment(menu, offer.getItemCostA()::test),
			b.isEmpty() ? 0 : b.getCount(), b.isEmpty() ? 0 : countPayment(menu, s -> offer.getItemCostB().get().test(s)));
	}

	/** 付款物品在背包和付款格裡的數量(付款格裡的東西選交易時會先搬回背包)。 */
	private static int countPayment(MerchantMenu menu, java.util.function.Predicate<ItemStack> pred) {
		int n = MenuOps.countInPlayer(menu, pred);
		for (int s : new int[]{MenuSlots.PAYMENT1, MenuSlots.PAYMENT2}) {
			ItemStack st = menu.getSlot(s).getItem();
			if (!st.isEmpty() && pred.test(st)) n += st.getCount();
		}
		return n;
	}

	private static int usesLeft(MerchantOffer o) {
		return Math.max(0, o.getMaxUses() - o.getUses());
	}

	/** 付款(含價格調整)：{@code emerald:12} 或 {@code emerald:12,book}。 */
	private static String payment(MerchantOffer o) {
		ItemStack b = o.getCostB();
		return Fmt.item(o.getCostA()) + (b.isEmpty() ? "" : "," + Fmt.item(b));
	}

	private static String have(MerchantMenu menu, MerchantOffer o) {
		ItemStack b = o.getCostB();
		String a = BuiltInRegistries.ITEM.getKey(o.getCostA().getItem()).getPath() + ":" + countPayment(menu, o.getItemCostA()::test);
		if (b.isEmpty()) return a;
		return a + "," + BuiltInRegistries.ITEM.getKey(b.getItem()).getPath() + ":" + countPayment(menu, s -> o.getItemCostB().get().test(s));
	}

	private static String stopReason(TradeMath.Limit limit) {
		return limit == TradeMath.Limit.STOCK ? "out_of_stock" : "not_enough_payment";
	}

	/** 交易畫面的格子編號(javap 26.3 {@code MerchantMenu.PAYMENT1_SLOT/PAYMENT2_SLOT/RESULT_SLOT}，protected 所以照抄)。 */
	private static final class MenuSlots {
		static final int PAYMENT1 = 0;
		static final int PAYMENT2 = 1;
		static final int RESULT = 2;
	}
}
