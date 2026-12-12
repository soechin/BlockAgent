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
	void ownCellAlwaysReachesAndNeighboursReachItemsNearTheSharedEdge() {
		assertTrue(PickupReach.reaches(FEET, 0.5, 64, 0.5));
		assertTrue(PickupReach.reaches(FEET, 0.01, 64, 0.99));
		assertTrue(PickupReach.reaches(FEET, 1.2, 64, 0.5));
		assertTrue(PickupReach.reaches(FEET, 1.2, 64, 1.2));
		// 隔壁格正中央的掉落物：剛踏進這格、停在遠的那一邊時搆不到(0 + 0.3 + 1 < 1.5 - 0.125)
		assertFalse(PickupReach.reaches(FEET, 1.5, 64, 0.5));
	}

	/** 玩家中心在 (px, pz) 時原版撿不撿得到底部中心在 (ix, iz) 的掉落物(同一高度)。 */
	private static boolean touches(double px, double pz, double ix, double iz) {
		double r = PickupReach.PLAYER_WIDTH / 2 + PickupReach.REACH_XZ + PickupReach.ITEM_SIZE / 2;
		return Math.abs(ix - px) < r && Math.abs(iz - pz) < r;
	}

	@Test
	void aReachingCellPicksTheItemUpWhereverThePlayerStopsInIt() {
		// livestock_shear_5x5 實測：走到 (7, 1) 那格停在 (7.498, 1.167)，羊毛在 (6.576, 2.698)，沒撿到
		assertFalse(touches(7.498, 1.167, 6.576, 2.698));
		assertFalse(PickupReach.reaches(new Cell(7, -60, 1), 6.576, -60, 2.698));
		assertTrue(PickupReach.reaches(new Cell(6, -60, 2), 6.576, -60, 2.698));
		// 算得到的格子，停在格內四個角落都撿得到
		for (double ix = -1.5; ix <= 2.5; ix += 0.05) {
			for (double iz = -1.5; iz <= 2.5; iz += 0.05) {
				if (!PickupReach.reaches(FEET, ix, 64, iz)) continue;
				for (double[] corner : new double[][]{{0, 0}, {0, 1}, {1, 0}, {1, 1}}) {
					assertTrue(touches(corner[0], corner[1], ix, iz), "item " + ix + "," + iz + " from corner " + corner[0] + "," + corner[1]);
				}
			}
		}
	}

	@Test
	void nearMiddleEstimateCoversDropsNoCellSurelyReaches() {
		// livestock_shear_5x5 實測：羊毛落在圍欄角落的柵欄柱頂，欄內最近的 (9, -2) 那格差 0.075 格不算穩撿得到
		Cell corner = new Cell(9, -60, -2);
		assertFalse(PickupReach.reaches(corner, 10.5, -58.5, -2.5));
		assertTrue(PickupReach.reachesNearMiddle(corner, 10.5, -58.5, -2.5));
		// 穩撿得到的一定也算在寬鬆的估算裡
		assertTrue(PickupReach.reachesNearMiddle(FEET, 1.2, 64, 1.2));
		assertFalse(PickupReach.reachesNearMiddle(FEET, 0.5 + 1.25, 64, 0.5));
	}

	@Test
	void horizontalLimitKeepsTheMarginForWhereThePlayerStops() {
		// 格中心到極限：0.3 + 1 + 0.125 - 0.5 = 0.925 格
		assertTrue(PickupReach.reaches(FEET, 0.5 + 0.9, 64, 0.5));
		assertFalse(PickupReach.reaches(FEET, 0.5 + 0.95, 64, 0.5));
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
		assertEquals(List.of(new Cell(0, 64, 0), new Cell(1, 64, 1)), PickupReach.spots(standable, 1.2, 64, 0.8));
	}
}
