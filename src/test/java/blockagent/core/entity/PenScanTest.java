package blockagent.core.entity;

import blockagent.core.entity.HerdPlan.Cell;
import blockagent.core.entity.HerdPlan.Pen;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PenScanTest {
	/** 腳站的高度：y ≤ 63 是平地。 */
	private static final int Y = 64;

	/** 平地上的柵欄、柵欄門、方塊與水。 */
	private static final class Grid implements PenScan.World {
		final Set<Cell> blocks = new HashSet<>(), fences = new HashSet<>(), gates = new HashSet<>(), water = new HashSet<>(), holes = new HashSet<>();

		@Override
		public boolean loaded(int x, int y, int z) {
			return true;
		}

		@Override
		public boolean solid(int x, int y, int z) {
			Cell c = new Cell(x, y, z);
			if (holes.contains(c) || water.contains(c)) return false;
			return y < Y || blocks.contains(c) || fences.contains(c) || gates.contains(c);
		}

		@Override
		public boolean fluid(int x, int y, int z) {
			return water.contains(new Cell(x, y, z));
		}

		@Override
		public boolean water(int x, int y, int z) {
			return fluid(x, y, z);
		}

		@Override
		public PenScan.Wall wall(int x, int y, int z) {
			Cell c = new Cell(x, y, z);
			if (fences.contains(c)) return PenScan.Wall.FENCE;
			return gates.contains(c) ? PenScan.Wall.GATE : PenScan.Wall.NONE;
		}

		/** 把內部 (x0..x1, z0..z1) 用柵欄圍一圈。 */
		Grid ring(int x0, int z0, int x1, int z1) {
			for (int x = x0 - 1; x <= x1 + 1; x++) {
				fences.add(new Cell(x, Y, z0 - 1));
				fences.add(new Cell(x, Y, z1 + 1));
			}
			for (int z = z0; z <= z1; z++) {
				fences.add(new Cell(x0 - 1, Y, z));
				fences.add(new Cell(x1 + 1, Y, z));
			}
			return this;
		}

		Grid gate(int x, int z) {
			fences.remove(new Cell(x, Y, z));
			gates.add(new Cell(x, Y, z));
			return this;
		}

		Grid open(int x, int z) {
			fences.remove(new Cell(x, Y, z));
			return this;
		}
	}

	/**
	 * L 形畜欄：內部是 x 0..5、z 0..1 加上 x 0..2、z 2..4(右上那塊 x 3..5、z 2..4 在欄外)，西邊 (-1, 1) 是柵欄門。
	 */
	private static Grid lPen() {
		Grid g = new Grid();
		for (int x = -1; x <= 6; x++) g.fences.add(new Cell(x, Y, -1));
		for (int z = 0; z <= 5; z++) g.fences.add(new Cell(-1, Y, z));
		for (int x = 0; x <= 3; x++) g.fences.add(new Cell(x, Y, 5));
		for (int z = 2; z <= 4; z++) g.fences.add(new Cell(3, Y, z));
		for (int x = 4; x <= 6; x++) g.fences.add(new Cell(x, Y, 2));
		for (int z = 0; z <= 1; z++) g.fences.add(new Cell(6, Y, z));
		return g.gate(-1, 1);
	}

	@Test
	void fencedRectangleIsAPenWithItsGate() {
		Grid g = new Grid().ring(0, 0, 2, 2).gate(-1, 1);
		PenScan.Result r = PenScan.flood(g, 1, Y, 1);
		assertTrue(r.enclosed());
		assertEquals(9, r.cells().size());
		assertEquals(java.util.List.of(new Cell(-1, Y, 1)), r.gates());
	}

	@Test
	void lShapedPenLeavesTheNotchOutside() {
		PenScan.Result r = PenScan.flood(lPen(), 0, Y, 0);
		assertTrue(r.enclosed());
		assertEquals(6 * 2 + 3 * 3, r.cells().size());
		assertTrue(r.covers(2, Y, 4));
		assertFalse(r.covers(4, Y, 3));
	}

	@Test
	void aGapLetsAnimalsOut() {
		Grid g = new Grid().ring(0, 0, 2, 2).open(3, 1);
		assertFalse(PenScan.flood(g, 1, Y, 1).enclosed());
	}

	@Test
	void houseWallCanBeOneSideButARoomIsNotAPen() {
		// 東邊是 2 格高的屋牆，其他三邊柵欄
		Grid barn = new Grid().ring(0, 0, 2, 2);
		for (int z = -1; z <= 3; z++) {
			barn.fences.remove(new Cell(3, Y, z));
			barn.blocks.add(new Cell(3, Y, z));
			barn.blocks.add(new Cell(3, Y + 1, z));
		}
		assertTrue(PenScan.flood(barn, 1, Y, 1).enclosed());
		// 四面都是牆的房間：走不出去，但沒有柵欄
		Grid room = new Grid();
		for (int x = -1; x <= 3; x++) {
			for (int z = -1; z <= 3; z++) {
				if (x == -1 || x == 3 || z == -1 || z == 3) {
					room.blocks.add(new Cell(x, Y, z));
					room.blocks.add(new Cell(x, Y + 1, z));
				}
			}
		}
		assertFalse(PenScan.flood(room, 1, Y, 1).enclosed());
	}

	@Test
	void hayBaleAndWaterTroughStayInsideThePen() {
		Grid g = new Grid().ring(0, 0, 3, 3);
		g.blocks.add(new Cell(1, Y, 1));
		g.holes.add(new Cell(2, Y - 1, 2));
		g.water.add(new Cell(2, Y - 1, 2));
		PenScan.Result r = PenScan.flood(g, 0, Y, 0);
		assertTrue(r.enclosed());
		assertTrue(r.cells().contains(new Cell(1, Y + 1, 1)), "乾草塊上面");
		assertTrue(r.cells().contains(new Cell(2, Y - 1, 2)), "水槽裡");
		assertEquals(16, r.cells().size());
	}

	@Test
	void fenceOnLowerGroundCanBeSteppedOver() {
		// 欄內墊高一格，柵欄蓋在原本的地面上：動物踩著柵欄頂就出去了
		Grid g = new Grid().ring(0, 0, 2, 2);
		for (int x = 0; x <= 2; x++) {
			for (int z = 0; z <= 2; z++) g.blocks.add(new Cell(x, Y, z));
		}
		assertFalse(PenScan.flood(g, 1, Y + 1, 1).enclosed());
	}

	@Test
	void openFieldStopsAtTheSizeLimit() {
		PenScan.Result r = PenScan.flood(new Grid(), 0, Y, 0);
		assertFalse(r.enclosed());
		assertTrue(r.cells().size() <= PenScan.MAX_CELLS + 1);
		assertNull(PenScan.around(new Grid(), 0, Y - 3, 0));
	}

	@Test
	void locateFindsTheLFromItsBoundingBox() {
		PenScan.Located l = PenScan.locate(lPen(), Pen.between(0, Y, 0, 5, Y, 4));
		assertEquals(1, l.pens());
		assertTrue(l.pen().shaped());
		assertTrue(l.pen().contains(2, Y, 4));
		assertFalse(l.pen().contains(4, Y, 3));
		// 一格就夠
		assertEquals(21, PenScan.locate(lPen(), Pen.between(1, Y, 3, 1, Y, 3)).pen().size());
	}

	@Test
	void locateRefusesTwoPensAndFallsBackToTheBox() {
		Grid two = new Grid().ring(0, 0, 2, 2).ring(5, 0, 7, 2);
		PenScan.Located both = PenScan.locate(two, Pen.between(0, Y, 0, 7, Y, 2));
		assertNull(both.pen());
		assertEquals(2, both.pens());
		Pen box = Pen.between(0, Y, 0, 2, Y, 2);
		PenScan.Located open = PenScan.locate(new Grid(), box);
		assertSame(box, open.pen());
		assertEquals(0, open.pens());
	}

	@Test
	void shapedPenEdgesAndGateDirection() {
		Pen pen = PenScan.locate(lPen(), Pen.between(0, Y, 0, 0, Y, 0)).pen();
		assertTrue(pen.onEdge(-1, Y, 1));
		assertTrue(pen.onEdge(3, Y, 3));
		assertFalse(pen.onEdge(4, Y, 3));
		assertArrayEquals(new int[]{-1, 0}, pen.outward(-1, Y, 1));
		// 內角 (3, 2) 兩個方向都能直直穿出去：照柵欄門的通行方向挑
		assertArrayEquals(new int[]{1, 0}, pen.outward(3, Y, 2, true));
		assertArrayEquals(new int[]{0, 1}, pen.outward(3, Y, 2, false));
		assertNull(pen.outward(-1, Y, -1));
	}
}
