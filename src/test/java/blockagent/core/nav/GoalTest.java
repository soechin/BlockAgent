package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GoalTest {
	@Test
	void blockIsOnlyThatCell() {
		Goal goal = new Goal.Block(3, 64, -5);
		assertTrue(goal.reached(3, 64, -5));
		assertFalse(goal.reached(3, 65, -5));
		assertFalse(goal.reached(4, 64, -5));
		assertEquals(0, goal.distance(3, 64, -5));
		assertEquals(7, goal.distance(3, 71, -5), "上下一格算一格");
		assertEquals(3 + 2 * Math.sqrt(2), goal.distance(8, 64, -3), 1e-9, "水平走斜線");
	}

	@Test
	void describeNamesKindAndCoordinates() {
		assertEquals("near 12,-57,3 r=1", Goal.describe(new Goal.Near(12, -57, 3, 1)));
		assertEquals("column 4,5 r=2", Goal.describe(new Goal.NearColumn(4, 5, 2)));
		Goal many = new Goal.AnyOf(List.of(new Goal.Block(0, 1, 0), new Goal.Block(1, 1, 0), new Goal.Block(2, 1, 0), new Goal.Block(3, 1, 0)));
		assertEquals("any(block 0,1,0 | block 1,1,0 | block 2,1,0 | +1)", Goal.describe(many), "組合的目標只寫前幾個，其餘寫還有幾個");
		assertEquals("landing 1,2 r=3 y=64 cells=1", Goal.describe(new Goal.Landing(1, 2, 3, 64, Set.of(Goal.key(1, 64, 2)))));
	}

	@Test
	void nearIsASphere() {
		Goal goal = new Goal.Near(0, 64, 0, 3);
		assertTrue(goal.reached(3, 64, 0), "剛好在半徑上");
		assertTrue(goal.reached(2, 66, 1));
		assertFalse(goal.reached(2, 66, 2), "4+4+4 > 9");
		assertFalse(goal.reached(0, 68, 0));
		assertTrue(new Goal.Near(1, 2, 3, 0).reached(1, 2, 3));
		assertFalse(new Goal.Near(1, 2, 3, 0).reached(1, 3, 3));
		assertEquals(0, goal.distance(1, 64, 1));
		assertEquals(7, goal.distance(10, 64, 0));
	}

	@Test
	void besideTouchesTheBlockWithFeetOrHead() {
		Goal goal = new Goal.Beside(0, 64, 0);
		assertTrue(goal.reached(1, 64, 0), "腳貼著它");
		assertTrue(goal.reached(0, 64, -1));
		assertTrue(goal.reached(0, 65, 0), "站在它上面");
		assertTrue(goal.reached(1, 63, 0), "頭貼著它");
		assertTrue(goal.reached(0, 62, 0), "它在頭頂正上方");
		assertFalse(goal.reached(1, 64, 1), "斜角");
		assertFalse(goal.reached(1, 65, 0), "腳比它高又不在正上方");
		assertFalse(goal.reached(0, 66, 0));
		assertFalse(goal.reached(1, 62, 0));
		assertFalse(goal.reached(2, 64, 0));
	}

	@Test
	void columnIgnoresHeight() {
		Goal goal = new Goal.Column(10, 20);
		assertTrue(goal.reached(10, 99, 20));
		assertTrue(goal.reached(10, -64, 20));
		assertFalse(goal.reached(11, 99, 20));
		assertEquals(5, goal.distance(10, 0, 25));
	}

	@Test
	void nearColumnIgnoresHeightAndChecksHorizontalRange() {
		Goal goal = new Goal.NearColumn(100, -200, 4);
		assertTrue(goal.reached(100, 64, -200));
		assertTrue(goal.reached(103, 180, -198), "高度差不影響水平到達判定");
		assertTrue(goal.reached(104, -50, -200), "剛好在半徑邊界內");
		assertFalse(goal.reached(103, 64, -197), "斜向距離 sqrt(18) > 4");
		assertFalse(goal.reached(105, 64, -200));
		Goal exact = new Goal.NearColumn(10, 20, 0);
		assertTrue(exact.reached(10, 99, 20));
		assertFalse(exact.reached(11, 99, 20));
		assertFalse(exact.reached(10, 99, 21));
		assertEquals(6, goal.distance(110, 64, -200));
	}

	@Test
	void awayNeedsDistanceFromEveryPoint() {
		Goal goal = new Goal.Away(List.of(new Goal.Spot(0, 0), new Goal.Spot(10, 0)), 5);
		assertFalse(goal.reached(0, 64, 4));
		assertTrue(goal.reached(0, 64, 5), "剛好到距離就算");
		assertTrue(goal.reached(3, 10, 4), "高度不拘");
		assertFalse(goal.reached(7, 64, 3), "離第二個點太近");
		assertTrue(goal.reached(5, 64, 6));
		assertEquals(5, goal.distance(0, 64, 0));
		assertEquals(0, goal.distance(5, 64, 20));
		assertTrue(new Goal.Away(List.of(new Goal.Spot(0, 0)), 2.5).reached(2, 0, 2), "門檻 2.5² 取整數 6：4+4 不小於 6");
		assertFalse(new Goal.Away(List.of(new Goal.Spot(0, 0)), 2.5).reached(2, 0, 1));
		assertThrows(IllegalArgumentException.class, () -> new Goal.Away(List.of(), 3));
	}

	@Test
	void landingIsTheChosenCells() {
		Goal.Landing goal = new Goal.Landing(0, 0, 2, 64, Set.of(Goal.key(1, 64, 0), Goal.key(-1, 65, -1), Goal.key(0, -3, 1)));
		assertTrue(goal.reached(1, 64, 0));
		assertTrue(goal.reached(-1, 65, -1));
		assertTrue(goal.reached(0, -3, 1), "負座標");
		assertFalse(goal.reached(0, 64, 0));
		assertFalse(goal.reached(1, 65, 0));
		assertFalse(goal.isEmpty());
		assertTrue(new Goal.Landing(0, 0, 2, 64, Set.of()).isEmpty());
		assertEquals(3, goal.distance(0, 67, 0), "照中心那欄與參考層估");
	}

	@Test
	void keysDoNotCollideAcrossTheWorld() {
		assertFalse(Goal.key(1, 64, 0) == Goal.key(0, 64, 1));
		assertFalse(Goal.key(-1, 64, 0) == Goal.key(1, 64, 0));
		assertFalse(Goal.key(0, -64, 0) == Goal.key(0, 64, 0));
		assertFalse(Goal.key(29_999_999, 319, -29_999_999) == Goal.key(-29_999_999, 319, 29_999_999));
		assertEquals(Goal.key(-1234, -60, 5678), Goal.key(-1234, -60, 5678));
	}

	@Test
	void anyOfTakesTheNearest() {
		Goal goal = new Goal.AnyOf(List.of(new Goal.Block(0, 64, 0), new Goal.Block(10, 64, 0)));
		assertTrue(goal.reached(10, 64, 0));
		assertFalse(goal.reached(5, 64, 0));
		assertEquals(3, goal.distance(7, 64, 0));
		assertThrows(IllegalArgumentException.class, () -> new Goal.AnyOf(List.of()));
	}

	@Test
	void withinOnlyCountsCellsInsideTheRegion() {
		Goal goal = new Goal.Within(new Goal.Near(0, 64, 0, 3), (_, y, _) -> Math.abs(y - 64) <= 1);
		assertTrue(goal.reached(2, 65, 0));
		assertFalse(goal.reached(1, 66, 0), "球裡面但超出範圍");
		assertFalse(goal.reached(5, 64, 0));
		assertEquals(2, goal.distance(5, 64, 0), "距離照裡面的目標估");
	}
}
