package blockagent.core.portal;

import blockagent.core.portal.EndPortalPlanner.Cell;
import blockagent.core.portal.EndPortalPlanner.Frame;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EndPortalPlannerTest {
	/** 原版門框朝內：北排朝南、南排朝北、西排朝東、東排朝西。 */
	private static List<Frame> ringAround(int x, int y, int z, int eyes) {
		List<Frame> out = new ArrayList<>();
		int i = 0;
		for (Cell c : EndPortalPlanner.ring(x, y, z)) {
			int fx = c.x() == x - 2 ? 1 : c.x() == x + 2 ? -1 : 0;
			int fz = c.z() == z - 2 ? 1 : c.z() == z + 2 ? -1 : 0;
			out.add(new Frame(c.x(), c.y(), c.z(), fx, fz, i++ < eyes));
		}
		return out;
	}

	@Test
	void ringHasTwelveDistinctFramesWithoutCorners() {
		var ring = EndPortalPlanner.ring(0, 30, 0);
		assertEquals(12, new HashSet<>(ring).size());
		assertFalse(ring.contains(new Cell(2, 30, 2)), "四角不是門框");
		assertTrue(ring.contains(new Cell(-1, 30, -2)));
		assertTrue(ring.contains(new Cell(2, 30, 1)));
		assertEquals(9, new HashSet<>(EndPortalPlanner.interior(0, 30, 0)).size());
	}

	@Test
	void findsTheCenterOfAFullRing() {
		var r = EndPortalPlanner.find(ringAround(10, 25, -40, 3));
		assertEquals(new Cell(10, 25, -40), r.center());
		assertTrue(r.complete());
		assertEquals(3, r.eyes());
		assertEquals(9, r.empty().size());
	}

	@Test
	void reportsMissingFrames() {
		List<Frame> frames = ringAround(0, 20, 0, 0);
		frames.removeIf(f -> f.x() == 2 && f.z() == 0);
		var r = EndPortalPlanner.find(frames);
		assertEquals(new Cell(0, 20, 0), r.center());
		assertFalse(r.complete());
		assertEquals(List.of(new Cell(2, 20, 0)), r.missing());
	}

	@Test
	void noFramesGivesNull() {
		assertNull(EndPortalPlanner.find(List.of()));
	}
}
