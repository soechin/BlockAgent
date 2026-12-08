package blockagent.core.world;

import blockagent.core.world.FarmWater.XZ;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FarmWaterTest {
	private static Set<XZ> rect(int x0, int z0, int x1, int z1) {
		Set<XZ> s = new HashSet<>();
		for (int x = x0; x <= x1; x++) {
			for (int z = z0; z <= z1; z++) s.add(new XZ(x, z));
		}
		return s;
	}

	@Test
	void hydrationMatchesVanillaBox() {
		assertTrue(FarmWater.hydrates(4, 0, -4));
		assertTrue(FarmWater.hydrates(0, 1, 0));
		assertFalse(FarmWater.hydrates(5, 0, 0));
		assertFalse(FarmWater.hydrates(0, 0, -5));
		assertFalse(FarmWater.hydrates(0, -1, 0), "比耕地低一層的水不算");
		assertFalse(FarmWater.hydrates(0, 2, 0));
	}

	@Test
	void wetFindsCellsWithinReachOfWater() {
		Set<XZ> field = rect(0, 0, 9, 0);
		Set<XZ> wet = FarmWater.wet(field, List.of(new XZ(-1, 0)));
		assertEquals(rect(0, 0, 3, 0), wet);
	}

	@Test
	void nineByNineGetsOneSourceInTheMiddle() {
		Set<XZ> field = rect(0, 0, 8, 8);
		var plan = FarmWater.plan(field, field, Integer.MAX_VALUE);
		assertEquals(List.of(new XZ(4, 4)), plan.water());
		assertTrue(plan.dry().isEmpty());
	}

	@Test
	void smallFieldUsesTheCenter() {
		Set<XZ> field = rect(10, 20, 14, 24);
		var plan = FarmWater.plan(field, field, Integer.MAX_VALUE);
		assertEquals(List.of(new XZ(12, 22)), plan.water());
		assertTrue(plan.dry().isEmpty());
	}

	@Test
	void longFieldIsTiledWithoutOverlap() {
		Set<XZ> field = rect(0, 0, 8, 17);
		var plan = FarmWater.plan(field, field, Integer.MAX_VALUE);
		assertEquals(List.of(new XZ(4, 4), new XZ(4, 13)), plan.water());
		assertTrue(plan.dry().isEmpty());
	}

	@Test
	void blockedCenterFallsBackToTheNearestCandidate() {
		Set<XZ> field = rect(0, 0, 8, 8);
		Set<XZ> candidates = new HashSet<>(field);
		candidates.remove(new XZ(4, 4));
		var plan = FarmWater.plan(field, candidates, Integer.MAX_VALUE);
		assertEquals(2, plan.water().size(), "偏一格後對邊那排要再補一格：" + plan.water());
		XZ w = plan.water().getFirst();
		assertEquals(1, Math.abs(w.x() - 4) + Math.abs(w.z() - 4), "應選緊鄰中央的格子：" + w);
		assertTrue(plan.dry().isEmpty());
	}

	@Test
	void singleDryCellIsNotWorthASource() {
		Set<XZ> one = Set.of(new XZ(0, 0));
		var plan = FarmWater.plan(one, one, Integer.MAX_VALUE);
		assertTrue(plan.water().isEmpty());
		assertEquals(one, plan.dry());
		Set<XZ> row = rect(0, 0, 2, 0);
		assertEquals(List.of(new XZ(1, 0)), FarmWater.plan(row, row, Integer.MAX_VALUE).water(), "三格一排放中間仍保濕兩格");
	}

	@Test
	void alreadyWetCellsAreNotCounted() {
		Set<XZ> field = rect(0, 0, 8, 8);
		Set<XZ> dry = new HashSet<>(field);
		dry.removeAll(FarmWater.wet(field, List.of(new XZ(-1, 4))));
		var plan = FarmWater.plan(dry, field, Integer.MAX_VALUE);
		assertEquals(1, plan.water().size());
		assertTrue(plan.water().getFirst().x() >= 4, "水要偏向還乾的那一側：" + plan.water());
		assertTrue(plan.dry().isEmpty());
	}

	@Test
	void limitStopsAfterTheAvailableBuckets() {
		Set<XZ> field = rect(0, 0, 8, 17);
		var plan = FarmWater.plan(field, field, 1);
		assertEquals(List.of(new XZ(4, 4)), plan.water());
		assertEquals(rect(0, 9, 8, 17), plan.dry());
		assertEquals(field, FarmWater.plan(field, field, 0).dry());
	}

	@Test
	void unreachableCellsStayDry() {
		Set<XZ> field = rect(0, 0, 20, 0);
		Set<XZ> candidates = rect(0, 0, 4, 0);
		var plan = FarmWater.plan(field, candidates, Integer.MAX_VALUE);
		assertEquals(1, plan.water().size());
		assertEquals(rect(9, 0, 20, 0), plan.dry());
	}
}
