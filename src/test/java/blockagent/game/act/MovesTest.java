package blockagent.game.act;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 方塊掃描上限的邊界。 */
class MovesTest {
	@Test
	void scanQuotaNeverExceedsMaxScan() {
		int q = Moves.clampScanQuota(Math.max(4096 * 4, 64), Moves.MAX_SCAN);
		assertEquals(16_384, q);
		int next = Moves.nextScanQuota(q, Moves.MAX_SCAN);
		assertEquals(Moves.MAX_SCAN, next, "放大 8 倍後必須封頂在 MAX_SCAN，不可飆到 131,072");

		// 模擬完整掃描迴圈：每一步皆 <= MAX_SCAN 且有限步終止
		for (int max : new int[]{1, 20, 50, 64, 4096, 100_000}) {
			int cur = Moves.clampScanQuota(Math.max(max * 4, 64), Moves.MAX_SCAN);
			int steps = 0;
			while (true) {
				assertTrue(cur >= 1 && cur <= Moves.MAX_SCAN, "quota=" + cur);
				steps++;
				assertTrue(steps <= 6, "掃描迴圈步數過多");
				if (cur >= Moves.MAX_SCAN) break;
				cur = Moves.nextScanQuota(cur, Moves.MAX_SCAN);
			}
		}
	}
}
