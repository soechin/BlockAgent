package blockagent.core.items;

import blockagent.core.items.PickupReach.Cell;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PickupReachTest {
	private static final Cell FEET = new Cell(0, 64, 0);

	@Test
	void sameAndNeighbourCellsReachAnItemLyingInTheMiddle() {
		assertTrue(PickupReach.reaches(FEET, 0.5, 64, 0.5));
		assertTrue(PickupReach.reaches(FEET, 1.5, 64, 0.5));
		assertTrue(PickupReach.reaches(FEET, 1.5, 64, 1.5));
	}

	@Test
	void horizontalLimitKeepsTheMarginForWhereThePlayerStops() {
		// 格中心到極限：0.3 + 1 + 0.125 - 0.2 = 1.225 格
		assertTrue(PickupReach.reaches(FEET, 0.5 + 1.2, 64, 0.5));
		assertFalse(PickupReach.reaches(FEET, 0.5 + 1.25, 64, 0.5));
		assertFalse(PickupReach.reaches(FEET, 2.5, 64, 0.5));
	}

	@Test
	void anItemTwoCellsAwayIsNotCountedAsReachable() {
		// 站在 x=0 那格，x=1 是柵欄，掉落物在圍欄內 x=2 那格：貼著柵欄或許撿得到，但站在格內任何位置都撿得到才算
		assertFalse(PickupReach.reaches(FEET, 2.1, 64, 0.5));
	}

	@Test
	void verticalRangeIsHalfABlockBelowAndAboveTheBody() {
		assertTrue(PickupReach.reaches(FEET, 0.5, 63.4, 0.5));
		assertFalse(PickupReach.reaches(FEET, 0.5, 63.2, 0.5));
		assertTrue(PickupReach.reaches(FEET, 0.5, 66.2, 0.5));
		assertFalse(PickupReach.reaches(FEET, 0.5, 66.3, 0.5));
	}

	@Test
	void spotsKeepsOnlyCellsThatReach() {
		List<Cell> standable = List.of(new Cell(0, 64, 0), new Cell(3, 64, 0), new Cell(1, 64, 1));
		assertEquals(List.of(new Cell(0, 64, 0), new Cell(1, 64, 1)), PickupReach.spots(standable, 1.5, 64, 0.5));
	}
}
