package blockagent.core.world;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FillBoxesTest {
	private static long key(int x, int y, int z) {
		return ((long) x & 0xFFFF) << 32 | ((long) y & 0xFFFF) << 16 | (long) z & 0xFFFF;
	}

	private static Set<Long> cube(int dx, int dy, int dz) {
		Set<Long> cells = new HashSet<>();
		for (int x = 0; x < dx; x++) for (int y = 0; y < dy; y++) for (int z = 0; z < dz; z++) cells.add(key(x, y, z));
		return cells;
	}

	/** 照施工順序(y、z、x)反覆取第一格擴張，回傳每個長方體的大小，並確認剛好蓋滿所有格子。 */
	private static List<FillBoxes.Size> pack(Set<Long> cells, int maxVolume) {
		Set<Long> left = new HashSet<>(cells);
		List<FillBoxes.Size> boxes = new ArrayList<>();
		while (!left.isEmpty()) {
			int[] start = null;
			outer:
			for (int y = 0; y < 64; y++) for (int z = 0; z < 64; z++) for (int x = 0; x < 64; x++) {
				if (left.contains(key(x, y, z))) {
					start = new int[]{x, y, z};
					break outer;
				}
			}
			int[] s = start;
			var size = FillBoxes.grow(s[0], s[1], s[2], (x, y, z) -> left.contains(key(x, y, z)), maxVolume);
			for (int x = 0; x < size.dx(); x++) for (int y = 0; y < size.dy(); y++) for (int z = 0; z < size.dz(); z++) {
				assertTrue(left.remove(key(s[0] + x, s[1] + y, s[2] + z)), "box covers a cell twice or outside the set");
			}
			boxes.add(size);
		}
		return boxes;
	}

	@Test
	void singleCellStaysSingle() {
		assertEquals(new FillBoxes.Size(1, 1, 1), FillBoxes.grow(0, 0, 0, (x, y, z) -> x == 0 && y == 0 && z == 0, 4096));
	}

	@Test
	void solidCuboidIsOneBox() {
		assertEquals(List.of(new FillBoxes.Size(7, 3, 7)), pack(cube(7, 3, 7), 4096));
	}

	@Test
	void hollowShellNeedsFourWalls() {
		Set<Long> shell = cube(7, 5, 7);
		for (int x = 1; x < 6; x++) for (int y = 0; y < 5; y++) for (int z = 1; z < 6; z++) shell.remove(key(x, y, z));
		var boxes = pack(shell, 4096);
		assertEquals(4, boxes.size(), boxes::toString);
		assertEquals(120, boxes.stream().mapToInt(FillBoxes.Size::volume).sum());
	}

	@Test
	void volumeCapSplitsLargeCuboid() {
		var boxes = pack(cube(20, 20, 20), 4096);
		assertTrue(boxes.stream().allMatch(b -> b.volume() <= 4096), boxes::toString);
		assertEquals(8000, boxes.stream().mapToInt(FillBoxes.Size::volume).sum());
		assertTrue(boxes.size() <= 4, boxes::toString);
	}

	@Test
	void volumeLimitIncludesTheLastCellAndExcludesTheNext() {
		// SPEC §4 的單則上限等於一個區段的體積。沿單軸擴張，隔離分割順序的影響。
		int limit = 16 * 16 * 16;
		for (int length : new int[]{limit - 1, limit, limit + 1}) {
			int expected = Math.min(length, limit);
			assertEquals(expected, FillBoxes.grow(0, 0, 0, (x, y, z) -> x < length && y == 0 && z == 0, limit).volume());
			assertEquals(expected, FillBoxes.grow(0, 0, 0, (x, y, z) -> y < length && x == 0 && z == 0, limit).volume());
			assertEquals(expected, FillBoxes.grow(0, 0, 0, (x, y, z) -> z < length && x == 0 && y == 0, limit).volume());
		}
	}

	@Test
	void capOfOneGivesSingleCells() {
		assertEquals(new FillBoxes.Size(1, 1, 1), FillBoxes.grow(0, 0, 0, (x, y, z) -> true, 1));
	}
}
