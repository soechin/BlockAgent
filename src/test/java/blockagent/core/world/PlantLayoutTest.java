package blockagent.core.world;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlantLayoutTest {
	private static PlantLayout.Cell ok(int x, int z) {
		return new PlantLayout.Cell(x, 64, z, null);
	}

	@Test
	void spacingStartsAtMinCornerAndKeepsInsideArea() {
		var r = PlantLayout.layout(0, 0, 6, 2, 3, false, PlantLayoutTest::ok);
		assertEquals(List.of(ok(0, 0), ok(3, 0), ok(6, 0)), r.plant().stream().filter(c -> c.z() == 0).toList());
		// z 方向 0..2 間距 3 只取得到 z=0
		assertEquals(3, r.plant().size());
		assertTrue(r.skipped().isEmpty());
	}

	@Test
	void spacingOnePlantsEveryCell() {
		assertEquals(9, PlantLayout.layout(-1, -1, 1, 1, 1, false, PlantLayoutTest::ok).plant().size());
	}

	@Test
	void badCellsAreReportedWithTheirReason() {
		var r = PlantLayout.layout(0, 0, 2, 0, 1, false,
			(x, z) -> x == 1 ? new PlantLayout.Cell(x, 64, z, "occupied") : ok(x, z));
		assertEquals(2, r.plant().size());
		assertEquals(List.of(new PlantLayout.Cell(1, 64, 0, "occupied")), r.skipped());
	}

	@Test
	void twoByTwoPlantsWholeGroupsAndDropsEdgeLeftovers() {
		// 5x5 間距 3：x/z 起點 0、3，3+1=4 仍在範圍內，共 2x2=4 組
		var r = PlantLayout.layout(0, 0, 4, 4, 3, true, PlantLayoutTest::ok);
		assertEquals(16, r.plant().size());
		var origins = PlantLayout.layout(0, 0, 4, 4, 4, true, PlantLayoutTest::ok);
		// 間距 4：只有 (0,0) 一組，x=4 起點湊不滿 2 格
		assertEquals(4, origins.plant().size());
		assertEquals(Set.of(0, 1), Set.copyOf(origins.plant().stream().map(PlantLayout.Cell::x).toList()));
	}

	@Test
	void twoByTwoWithOneBadCellSkipsTheWholeGroup() {
		var r = PlantLayout.layout(0, 0, 1, 1, 2, true,
			(x, z) -> x == 1 && z == 1 ? new PlantLayout.Cell(x, 64, z, "wrong_ground") : ok(x, z));
		assertTrue(r.plant().isEmpty());
		assertEquals(4, r.skipped().size());
		assertEquals(3, r.skipped().stream().filter(c -> c.reason().equals(PlantLayout.INCOMPLETE_2X2)).count());
		assertEquals(1, r.skipped().stream().filter(c -> c.reason().equals("wrong_ground")).count());
	}

	@Test
	void twoByTwoOnUnevenGroundIsSkipped() {
		var r = PlantLayout.layout(0, 0, 1, 1, 2, true, (x, z) -> new PlantLayout.Cell(x, x == 0 ? 64 : 65, z, null));
		assertTrue(r.plant().isEmpty());
		assertTrue(r.skipped().stream().allMatch(c -> c.reason().equals(PlantLayout.UNEVEN_2X2)));
	}

	@Test
	void twoByTwoNeedsSpacingTwo() {
		assertThrows(IllegalArgumentException.class, () -> PlantLayout.layout(0, 0, 3, 3, 1, true, PlantLayoutTest::ok));
		assertThrows(IllegalArgumentException.class, () -> PlantLayout.layout(0, 0, 3, 3, 0, false, PlantLayoutTest::ok));
	}

	@Test
	void reasonsGroupInOrderAndCapSamples() {
		int extra = 2;
		var skipped = new java.util.ArrayList<PlantLayout.Cell>();
		for (int i = 0; i < PlantLayout.SAMPLES_PER_REASON + extra; i++) skipped.add(new PlantLayout.Cell(i, 64, 0, "no_water"));
		skipped.add(1, new PlantLayout.Cell(-5, 70, -3, "occupied"));
		Map<String, String> out = PlantLayout.reasons(skipped);
		assertEquals(List.of("no_water", "occupied"), List.copyOf(out.keySet()));
		assertEquals("-5,70,-3", out.get("occupied"));
		assertEquals("0,64,0;1,64,0;2,64,0;3,64,0;+" + extra, out.get("no_water"));
	}
}
