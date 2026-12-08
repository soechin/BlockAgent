package blockagent.core.entity;


import blockagent.core.Plan;
/** 交易次數上限：要換幾次、這筆交易還剩幾次、身上的付款夠換幾次，取最小的並說明是誰卡住。 */
public final class TradeMath {
	private TradeMath() {
	}

	/** 卡住換更多次的原因；{@link #NONE} 表示換得到要求的次數。 */
	public enum Limit {NONE, STOCK, PAYMENT_A, PAYMENT_B}

	public record Plan(int trades, Limit limit) {}

	/**
	 * @param wanted   要換的次數(≥ 1)
	 * @param usesLeft 這筆交易補貨前還能換幾次(原版 {@code maxUses - uses})
	 * @param costA    第一個付款物品每次的數量(含價格調整，≥ 1)
	 * @param haveA    身上有多少第一個付款物品
	 * @param costB    第二個付款物品每次的數量；沒有第二個付款物品時是 0
	 * @param haveB    身上有多少第二個付款物品
	 */
	public static Plan plan(int wanted, int usesLeft, int costA, int haveA, int costB, int haveB) {
		int n = wanted;
		Limit limit = Limit.NONE;
		int stock = Math.max(0, usesLeft);
		if (stock < n) {
			n = stock;
			limit = Limit.STOCK;
		}
		int byA = costA <= 0 ? Integer.MAX_VALUE : haveA / costA;
		if (byA < n) {
			n = byA;
			limit = Limit.PAYMENT_A;
		}
		int byB = costB <= 0 ? Integer.MAX_VALUE : haveB / costB;
		if (byB < n) {
			n = byB;
			limit = Limit.PAYMENT_B;
		}
		return new Plan(Math.max(0, n), limit);
	}
}
