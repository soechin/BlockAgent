package blockagent.game.tasks.entity;


import blockagent.game.tasks.EntityTask;
import blockagent.game.act.MenuOps;
import blockagent.core.entity.TradeMath;
import blockagent.game.Agent;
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

	private enum Phase {APPROACH, OPEN, SYNC, WORK, CLOSE}

	private enum Step {SELECT, WAIT_RESULT, AFTER_TAKE}

	/** 交易畫面開了以後至少等這麼多 tick 才讀交易清單(同 {@code OpenMenu} 等容器內容：開畫面封包早於內容封包，DEV_RULES §2)。 */
	private static final int SYNC_MIN_TICKS = 3;
	/** 交易清單({@code ClientboundMerchantOffersPacket})最多等 2 秒(同 {@code Confirm.MENU_CONTENT})。 */
	private static final int SYNC_MAX_TICKS = 40;
	/** 每隔這麼多 tick 再按一次右鍵、最多等這麼久(同 {@code OpenMenu} 開容器：每次等 {@code Confirm.MENU_OPENED}、最多按 3 次)。 */
	private static final int OPEN_RETRY_TICKS = 20;
	private static final int OPEN_MAX_TICKS = 60;
	/** 選交易後至少等這麼多 tick 才拿產物：伺服器搬付款、算產物再同步回來要來回一趟(同鍛造台、鐵砧)。 */
	private static final int RESULT_MIN_TICKS = 3;
	/** 等產物的上限：1 秒內沒出現就當換不了(經驗值，同鍛造台、鐵砧；多人伺服器延遲 1 秒內都等得到)。 */
	private static final int RESULT_MAX_TICKS = 20;
	/** 拿完一份等伺服器扣付款、重算下一份產物的時間(經驗值，同 RESULT_MIN_TICKS 的來回一趟)。 */
	private static final int TAKE_GAP_TICKS = 3;
	/** 產物格空了就重選一次交易補付款；連續重選這麼多次都沒換到就停。 */
	private static final int MAX_RESELECTS = 2;

	private final Mode mode;
	/** 第幾筆交易(從 1 起算，跟 list 回報的一樣)；list 時不用。 */
	private final int offerNo;
	private final int wanted;

	private Phase phase = Phase.APPROACH;
	private Step step = Step.SELECT;
	private int wait;
	private long openedAt = -1;
	private Map<String, Integer> before;

	private int goal;
	private int traded;
	private int reselects;
	private String stopped;
	private ItemStack resultItem = ItemStack.EMPTY;
	private String resultNote;
	private ErrorCode pendingFailCode;
	private String pendingFailReason;
	private String pendingFailHint;

	public TradeTask(Agent agent, Entity merchant, Mode mode, int offerNo, int wanted) {
		super(agent, "trade", merchant);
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
			.putIf(phase != Phase.CLOSE, "state", phase.name().toLowerCase(java.util.Locale.ROOT));
		if (mode == Mode.TRADE) kv.put("offer", offerNo).put("traded", traded + "/" + wanted);
		return kv.toString();
	}

	@Override
	public Progress hudProgress() {
		return mode == Mode.TRADE ? new Progress(traded, wanted) : null;
	}

	@Override
	public boolean moves() {
		return phase == Phase.APPROACH;
	}

	@Override
	protected void start(Minecraft mc) {
		before = Inv.summary(mc.player);
	}

	@Override
	protected void tick(Minecraft mc) {
		switch (phase) {
			case APPROACH -> {
				if (!present(mc)) {
					fail(ErrorCode.NOT_FOUND, targetName + " is no longer nearby");
					return;
				}
				if (!approach(mc)) return;
				phase = Phase.OPEN;
				wait = 0;
			}
			case OPEN -> tickOpen(mc);
			case SYNC -> tickSync(mc);
			case WORK -> {
				if (!(mc.player.containerMenu instanceof MerchantMenu menu)) {
					fail(ErrorCode.INTERRUPTED, "trading screen was closed");
					return;
				}
				work(mc, menu);
			}
			case CLOSE -> {
				// 付款格剩下的東西原版關畫面時只在伺服器搬回背包，客戶端要等同步；自己先搬回來，背包差異才當下就對
				if (mc.player.containerMenu instanceof MerchantMenu menu) {
					for (int s : new int[]{MenuSlots.PAYMENT1, MenuSlots.PAYMENT2}) {
						if (!menu.getSlot(s).getItem().isEmpty()) MenuOps.quickMove(mc, menu, s);
					}
				}
				String change = Inv.diff(before, Inv.summary(mc.player));
				MenuOps.close(mc);
				markOpenedContainer(false);
				if (pendingFailCode != null) {
					fail(pendingFailCode, pendingFailReason, pendingFailHint);
					return;
				}
				if (mode == Mode.TRADE) resultNote = Kv.of().raw(resultNote).putIf(!change.isEmpty(), "inv_change", change).toString();
				done(resultNote);
			}
		}
	}

	private void tickOpen(Minecraft mc) {
		if (mc.player.containerMenu instanceof MerchantMenu) {
			markOpenedContainer(true);
			openedAt = agent.tick();
			phase = Phase.SYNC;
			return;
		}
		if (!present(mc)) {
			fail(ErrorCode.NOT_FOUND, targetName + " is no longer nearby");
			return;
		}
		if (wait++ % OPEN_RETRY_TICKS != 0) return;
		if (wait > OPEN_MAX_TICKS) {
			failToOpen(targetName + " did not open a trading screen (asleep, a baby, has no trades, or trading with someone else)");
			return;
		}
		if (!mc.player.hasLineOfSight(target) || !mc.player.isWithinEntityInteractionRange(target, 0)) {
			phase = Phase.APPROACH;
			return;
		}
		MenuOps.close(mc);
		// 拿著東西按右鍵可能是用那個東西(命名牌、拴繩、生怪蛋)，空手才只會開交易畫面
		if (!Inv.selectInHand(mc, ItemStack::isEmpty)) {
			fail(ErrorCode.INVALID_ARGUMENT, "need an empty hand to trade but the inventory has no free slot",
				"drop or store one item, then retry trade");
			return;
		}
		RuleGuard.openingTrade(target, () -> interact(mc));
	}

	private void tickSync(Minecraft mc) {
		if (!(mc.player.containerMenu instanceof MerchantMenu menu)) {
			fail(ErrorCode.INTERRUPTED, "trading screen was closed");
			return;
		}
		long since = agent.tick() - openedAt;
		boolean ready = menu.getStateId() != 0 && !menu.getOffers().isEmpty();
		if (since < SYNC_MIN_TICKS || !ready && since < SYNC_MAX_TICKS) return;
		phase = Phase.WORK;
		if (menu.getOffers().isEmpty()) {
			closeWithFailure(ErrorCode.INVALID_ARGUMENT, targetName + " has no trades", null);
			return;
		}
		if (mode == Mode.LIST) {
			resultNote = listing(menu).toString();
			finish();
			return;
		}
		planTrades(menu);
	}

	/** 開畫面後決定要換幾次：選錯編號、沒貨或付款不夠一次都換不了就直接失敗。 */
	private void planTrades(MerchantMenu menu) {
		MerchantOffers offers = menu.getOffers();
		if (offerNo < 1 || offerNo > offers.size()) {
			closeWithFailure(ErrorCode.INVALID_ARGUMENT, "offer " + offerNo + " does not exist (this merchant has " + offers.size() + ")",
				"call trade action=list first");
			return;
		}
		MerchantOffer offer = offers.get(offerNo - 1);
		resultItem = offer.getResult().copy();
		// 反射打斷後重開畫面：已經換到的照算，只規劃剩下的次數
		TradeMath.Plan plan = plan(menu, offer, wanted - traded);
		if (plan.trades() == 0 && traded > 0) {
			stopped = stopReason(plan.limit());
			finishTrades(menu);
			return;
		}
		if (plan.trades() == 0) {
			Kv need = Kv.of().put("offer", offerNo).put("pay", payment(offer));
			if (plan.limit() == TradeMath.Limit.STOCK) {
				closeWithFailure(ErrorCode.INVALID_ARGUMENT, need.put("left", 0) + " | this trade is out of stock",
					"villagers restock at their workstation a few times a day; pick another offer or come back later");
			} else {
				closeWithFailure(ErrorCode.MISSING_MATERIALS, need.put("have", have(menu, offer)) + " | not enough to pay for one trade", null);
			}
			return;
		}
		goal = traded + plan.trades();
		if (plan.limit() != TradeMath.Limit.NONE) stopped = stopReason(plan.limit());
		step = Step.SELECT;
		wait = 0;
	}

	private void work(Minecraft mc, MerchantMenu menu) {
		switch (step) {
			case SELECT -> {
				select(mc, menu);
				step = Step.WAIT_RESULT;
				wait = 0;
			}
			case WAIT_RESULT -> {
				wait++;
				ItemStack res = menu.getSlot(MenuSlots.RESULT).getItem();
				boolean right = !res.isEmpty() && ItemStack.isSameItem(res, resultItem);
				if ((!right || wait < RESULT_MIN_TICKS) && wait < RESULT_MAX_TICKS) return;
				if (!right) {
					if (++reselects <= MAX_RESELECTS && traded < goal) {
						step = Step.SELECT;
						return;
					}
					stopEarly(menu, traded == 0 ? null : "no_result");
					return;
				}
				if (Inv.mainCapacity(mc.player, res) < res.getCount()) {
					stopEarly(menu, "inventory_full");
					return;
				}
				Inv.click(mc, menu, MenuSlots.RESULT, 0, ContainerInput.PICKUP);
				MenuOps.returnCarried(mc, menu, -1);
				traded++;
				reselects = 0;
				markProgress();
				step = Step.AFTER_TAKE;
				wait = 0;
			}
			case AFTER_TAKE -> {
				if (++wait < TAKE_GAP_TICKS) return;
				if (traded >= goal) {
					finishTrades(menu);
					return;
				}
				ItemStack res = menu.getSlot(MenuSlots.RESULT).getItem();
				// 付款格還夠下一次就直接拿，不夠就重選交易讓伺服器再搬付款進來
				step = !res.isEmpty() && ItemStack.isSameItem(res, resultItem) ? Step.WAIT_RESULT : Step.SELECT;
				wait = RESULT_MIN_TICKS;
			}
		}
	}

	/** 跟原版按交易按鈕一樣：本地先搬付款，再告訴伺服器選了哪一筆。 */
	private void select(Minecraft mc, MerchantMenu menu) {
		int index = offerNo - 1;
		menu.setSelectionHint(index);
		menu.tryMoveItems(index);
		mc.getConnection().send(new ServerboundSelectTradePacket(index));
	}

	/** 中途換不下去(產物沒出來、背包滿了)：已經換到的照樣回報；一次都沒換到才算失敗。 */
	private void stopEarly(MerchantMenu menu, String reason) {
		if (traded == 0) {
			closeWithFailure(reason != null && reason.equals("inventory_full") ? ErrorCode.MISSING_MATERIALS : ErrorCode.INVALID_ARGUMENT,
				reason != null && reason.equals("inventory_full") ? "inventory is full" : "the trade gave no result",
				reason != null && reason.equals("inventory_full") ? "drop or store items first" : "call trade action=list to check the offer");
			return;
		}
		stopped = reason;
		finishTrades(menu);
	}

	private void finishTrades(MerchantMenu menu) {
		MerchantOffer offer = menu.getOffers().size() >= offerNo ? menu.getOffers().get(offerNo - 1) : null;
		ItemStack got = resultItem.copyWithCount(resultItem.getCount() * traded);
		resultNote = Kv.of().put("got", Fmt.item(got)).putIf(offer != null, "left", offer == null ? null : usesLeft(offer))
			.putIf(stopped != null, "stopped", stopped).toString();
		finish();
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

	private void closeWithFailure(ErrorCode code, String reason, String hint) {
		pendingFailCode = code;
		pendingFailReason = reason;
		pendingFailHint = hint;
		finish();
	}

	private void finish() {
		phase = Phase.CLOSE;
	}

	@Override
	protected void onStop(Minecraft mc) {
		super.onStop(mc);
		if (openedContainer) MenuOps.close(mc);
		markOpenedContainer(false);
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		if (openedAt >= 0) openedAt += pausedTicks;
	}

	/** 反射接手時畫面已經關掉(onSuspend → onStop)：回頭重新走近、開畫面，已換的次數照算。 */
	@Override
	protected void onResume(Minecraft mc) {
		super.onResume(mc);
		if (phase == Phase.CLOSE) return;
		phase = Phase.APPROACH;
		step = Step.SELECT;
		wait = 0;
		openedAt = -1;
		reselects = 0;
	}

	/** 交易畫面的格子編號(javap 26.3 {@code MerchantMenu.PAYMENT1_SLOT/PAYMENT2_SLOT/RESULT_SLOT}，protected 所以照抄)。 */
	private static final class MenuSlots {
		static final int PAYMENT1 = 0;
		static final int PAYMENT2 = 1;
		static final int RESULT = 2;
	}
}
