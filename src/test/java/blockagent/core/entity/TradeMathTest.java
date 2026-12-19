package blockagent.core.entity;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TradeMathTest {
	// 要求、庫存、第一種單價與持有量、第二種單價與持有量、能換幾次、限制原因。
	@ParameterizedTest(name = "要求 {0}，庫存 {1}，付款 {3}/{2} 和 {5}/{4}，可換 {6} 次({7})")
	@CsvSource({
		"3, 12, 20, 64, 0, 0, 3, NONE",
		"5,  2,  1, 64, 0, 0, 2, STOCK",
		"1,  0,  1, 64, 0, 0, 0, STOCK",
		"1, -1,  1, 64, 0, 0, 0, STOCK",
		"5, 16, 20, 45, 0, 0, 2, PAYMENT_A",
		"3, 12, 10, 64, 1, 1, 1, PAYMENT_B",
		"1, 12, 10, 64, 1, 0, 0, PAYMENT_B",
		"2,  2, 20, 40, 1, 2, 2, NONE"
	})
	void wholeTradesAndLimitingResource(int wanted, int stock, int costA, int haveA, int costB, int haveB,
										int trades, TradeMath.Limit limit) {
		assertEquals(new TradeMath.Plan(trades, limit), TradeMath.plan(wanted, stock, costA, haveA, costB, haveB));
	}
}
