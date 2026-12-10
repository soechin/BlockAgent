package blockagent.game.tasks.move;

import blockagent.game.Bari;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class GotoTaskTest {
	@Test
	void tallClimbIsMostlyUpAndHighEnough() {
		// 站在柱腳，目標在正上方 18 格
		assertTrue(GotoTask.isTallClimb(9, 61, 37, 9, 79, 37));
		// 水平距離不超過高度差也算
		assertTrue(GotoTask.isTallClimb(0, 64, 0, 6, 72, 0));
		// 剛好到門檻
		assertTrue(GotoTask.isTallClimb(0, 64, 0, 0, 64 + Bari.TALL_CLIMB_BLOCKS, 0));
	}

	@Test
	void wallsFarTargetsAndOmittedYAreNotTallClimbs() {
		// 翻牆的高度照平常的成本算
		assertFalse(GotoTask.isTallClimb(0, 64, 0, 0, 64 + Bari.TALL_CLIMB_BLOCKS - 1, 0));
		// 主要是往遠處走，不是往上
		assertFalse(GotoTask.isTallClimb(0, 64, 0, 30, 74, 0));
		// 往下或同高
		assertFalse(GotoTask.isTallClimb(0, 64, 0, 0, 40, 0));
		// 省略 y 時沒有高度可比
		assertFalse(GotoTask.isTallClimb(0, 64, 0, 0, null, 0));
	}
}
