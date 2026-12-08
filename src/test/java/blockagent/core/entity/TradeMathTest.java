package blockagent.core.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TradeMathTest {
	@Test
	void enoughEverythingTradesAllWanted() {
		assertEquals(new TradeMath.Plan(3, TradeMath.Limit.NONE), TradeMath.plan(3, 12, 20, 64, 0, 0));
	}

	@Test
	void stockLimitsBeforePayment() {
		assertEquals(new TradeMath.Plan(2, TradeMath.Limit.STOCK), TradeMath.plan(5, 2, 1, 64, 0, 0));
	}

	@Test
	void outOfStockTradesNothing() {
		assertEquals(new TradeMath.Plan(0, TradeMath.Limit.STOCK), TradeMath.plan(1, 0, 1, 64, 0, 0));
	}

	@Test
	void firstPaymentLimitsUsingWholeTradesOnly() {
		// 每次 20 個麥子，有 45 個只夠換 2 次
		assertEquals(new TradeMath.Plan(2, TradeMath.Limit.PAYMENT_A), TradeMath.plan(5, 16, 20, 45, 0, 0));
	}

	@Test
	void secondPaymentLimits() {
		// 附魔書：綠寶石夠，書只有 1 本
		assertEquals(new TradeMath.Plan(1, TradeMath.Limit.PAYMENT_B), TradeMath.plan(3, 12, 10, 64, 1, 1));
	}

	@Test
	void missingSecondPaymentTradesNothing() {
		assertEquals(new TradeMath.Plan(0, TradeMath.Limit.PAYMENT_B), TradeMath.plan(1, 12, 10, 64, 1, 0));
	}

	@Test
	void negativeStockCountsAsEmpty() {
		assertEquals(new TradeMath.Plan(0, TradeMath.Limit.STOCK), TradeMath.plan(1, -1, 1, 64, 0, 0));
	}
}
