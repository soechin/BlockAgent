package blockagent.core.world;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 放一格方塊會不會把人周圍的路堵住({@link Passage})。人腳都在 (0,64,0)。 */
class PassageTest {
	private static final Passage.Doorways NO_DOORS = (x, y, z) -> false;

	/** 列出的格子是實心，其他是空氣，全部載入、沒有液體。 */
	private static Hazards.Terrain terrain(Set<List<Integer>> solid) {
		return new Hazards.Terrain() {
			public boolean loaded(int x, int y, int z) {
				return true;
			}

			public boolean solid(int x, int y, int z) {
				return solid.contains(List.of(x, y, z));
			}

			public boolean fluid(int x, int y, int z) {
				return false;
			}

			public boolean water(int x, int y, int z) {
				return false;
			}
		};
	}

	/** y=63 一整片地板。 */
	private static Set<List<Integer>> floor() {
		Set<List<Integer>> solid = new HashSet<>();
		for (int x = -8; x <= 8; x++) for (int z = -8; z <= 8; z++) solid.add(List.of(x, 63, z));
		return solid;
	}

	/** 石頭裡沿 x 軸一條 1 格寬 2 格高的礦道。 */
	private static Set<List<Integer>> tunnel() {
		Set<List<Integer>> solid = new HashSet<>();
		for (int x = -8; x <= 8; x++) {
			for (int y = 62; y <= 68; y++) {
				for (int z = -8; z <= 8; z++) {
					if (Math.abs(x) <= 6 && z == 0 && (y == 64 || y == 65)) continue;
					solid.add(List.of(x, y, z));
				}
			}
		}
		return solid;
	}

	@Test
	void anyCellOfAOneWideTunnelCutsItOff() {
		Passage p = Passage.around(terrain(tunnel()), NO_DOORS, 0, 64, 0);
		assertTrue(p.blockedBy(1, 64, 0));
		assertTrue(p.blockedBy(-2, 64, 0));
	}

	@Test
	void aDeadEndNicheBesideTheTunnelDoesNot() {
		Set<List<Integer>> solid = tunnel();
		solid.remove(List.of(0, 64, 1));
		solid.remove(List.of(0, 65, 1));
		assertFalse(Passage.around(terrain(solid), NO_DOORS, 0, 64, 0).blockedBy(0, 64, 1));
	}

	@Test
	void inTheOpenThereIsAlwaysAWayAround() {
		Passage p = Passage.around(terrain(floor()), NO_DOORS, 0, 64, 0);
		assertFalse(p.blockedBy(1, 64, 0));
		assertFalse(p.blockedBy(0, 64, -2));
	}

	@Test
	void aNarrowLedgeIsCutOff() {
		// 懸空的一格寬窄道：只有 z=0 那一排有地板
		Set<List<Integer>> solid = new HashSet<>();
		for (int x = -8; x <= 8; x++) solid.add(List.of(x, 63, 0));
		assertTrue(Passage.around(terrain(solid), NO_DOORS, 0, 64, 0).blockedBy(1, 64, 0));
	}

	@Test
	void stepsUpAndDownCountAsAWay() {
		// 兩條平行的路(z=0 與 z=2)，中間 z=1 高一階：兩邊經過 z=1 互通，所以堵住 (1,64,0) 還繞得過去
		Set<List<Integer>> solid = new HashSet<>();
		for (int x = -8; x <= 8; x++) {
			solid.add(List.of(x, 63, 0));
			solid.add(List.of(x, 63, 2));
			solid.add(List.of(x, 64, 1));
		}
		assertFalse(Passage.around(terrain(solid), NO_DOORS, 0, 64, 0).blockedBy(1, 64, 0));
		// 中間那階頭上沒空間(z=1 的 y=66 是實心)就上不去，只剩 z=0 這條
		for (int x = -8; x <= 8; x++) solid.add(List.of(x, 66, 1));
		assertTrue(Passage.around(terrain(solid), NO_DOORS, 0, 64, 0).blockedBy(1, 64, 0));
	}

	@Test
	void theCellInFrontOfADoorIsTheOnlyWayIn() {
		// 北邊一道牆，(0,64,-1)、(0,65,-1) 是門：門裡外只靠門前 (0,64,0) 相連；旁邊的格子堵了還繞得過去
		Set<List<Integer>> solid = floor();
		for (int x = -8; x <= 8; x++) {
			solid.add(List.of(x, 64, -1));
			solid.add(List.of(x, 65, -1));
		}
		Passage.Doorways door = (x, y, z) -> x == 0 && z == -1 && (y == 64 || y == 65);
		Passage p = Passage.around(terrain(solid), door, 1, 64, 1);
		assertTrue(p.blockedBy(0, 64, 0));
		assertFalse(p.blockedBy(1, 64, 0));
		// 不把門當成走得過去，就看不出門前那一格的重要
		assertFalse(Passage.around(terrain(solid), NO_DOORS, 1, 64, 1).blockedBy(0, 64, 0));
	}

	@Test
	void aCellItCannotReachDoesNotCount() {
		// 牆後面的格子走不到，放了也不影響走得到的格子
		Set<List<Integer>> solid = floor();
		for (int x = -8; x <= 8; x++) {
			solid.add(List.of(x, 64, -1));
			solid.add(List.of(x, 65, -1));
		}
		assertFalse(Passage.around(terrain(solid), NO_DOORS, 0, 64, 0).blockedBy(0, 64, -2));
	}
}
