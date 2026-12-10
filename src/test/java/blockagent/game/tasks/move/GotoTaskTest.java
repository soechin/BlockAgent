package blockagent.game.tasks.move;

import blockagent.core.nav.Goal;
import blockagent.game.nav.Nav;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
		assertTrue(GotoTask.isTallClimb(0, 64, 0, 0, 64 + Nav.TALL_CLIMB_BLOCKS, 0));
	}

	@Test
	void wallsFarTargetsAndOmittedYAreNotTallClimbs() {
		// 翻牆的高度照平常的成本算
		assertFalse(GotoTask.isTallClimb(0, 64, 0, 0, 64 + Nav.TALL_CLIMB_BLOCKS - 1, 0));
		// 主要是往遠處走，不是往上
		assertFalse(GotoTask.isTallClimb(0, 64, 0, 30, 74, 0));
		// 往下或同高
		assertFalse(GotoTask.isTallClimb(0, 64, 0, 0, 40, 0));
		// 省略 y 時沒有高度可比
		assertFalse(GotoTask.isTallClimb(0, 64, 0, 0, null, 0));
	}

	@Test
	void overVoidOnlyWhenEveryColumnInRangeIsLoadedAndEmpty() {
		var goal = new Goal.NearColumn(0, 0, 4);
		assertTrue(GotoTask.overVoid(goal, (_, _) -> GotoTask.Column.EMPTY));
		assertFalse(GotoTask.overVoid(goal, (x, z) -> x == 4 && z == 0 ? GotoTask.Column.SOLID : GotoTask.Column.EMPTY),
			"範圍邊上有一欄陸地就走得到");
		assertTrue(GotoTask.overVoid(goal, (x, z) -> x == 4 && z == 1 ? GotoTask.Column.SOLID : GotoTask.Column.EMPTY),
			"陸地在範圍外(sqrt(17) > 4)不算");
		assertFalse(GotoTask.overVoid(goal, (x, z) -> x == -2 && z == 3 ? GotoTask.Column.UNLOADED : GotoTask.Column.EMPTY),
			"有一欄沒載入就不知道");
		assertTrue(GotoTask.overVoid(new Goal.NearColumn(5, 5, 0), (x, z) -> x == 5 && z == 5 ? GotoTask.Column.EMPTY : GotoTask.Column.SOLID),
			"range=0 只看目標那一欄");
	}

	@Test
	void distanceBlocksMeasuresLinearDistance() {
		assertEquals(100, GotoTask.distanceBlocks(0, 64, 0, 100, 64, 0));
		assertEquals(5, GotoTask.distanceBlocks(0, 64, 0, 3, 64, 4));
		assertEquals(13, GotoTask.distanceBlocks(0, 64, 0, 3, 76, 4), "有 y 時算三維直線距離");
		assertEquals(5, GotoTask.distanceBlocks(0, 64, 0, 3, null, 4), "省略 y 時只算水平距離");
		assertEquals(0, GotoTask.distanceBlocks(10, 64, -20, 10, null, -20));
	}
}
