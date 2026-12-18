package blockagent.core.nav;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 地獄門到地獄堡壘的路(遊戲驗收情境 {@code nether_fortress_roads} 的前兩條)在真實地形上離線重開：調長路的分段與路寬時看這裡，
 * 不必開遊戲跑十幾分鐘。
 * <p>
 * 地形是遊戲情境 {@code nether_fortress_terrain} 存下來的({@code src/test/resources/blockagent/nav/nether-fortress/road-N/})：
 * 起點(種子 1 主世界出生點旁那座門的地獄一側)到目的地(堡壘離起點最近那一段橋)的外框往外 45 格，y=10 到 122。
 * 第 1 條直線 156 格，起點在岩漿海上方 y=70；第 2 條 349 格，分段之前停在半路(搜尋在原地打轉)。
 * 地形或分類規則改了就重跑那個情境，把 {@code build/nether-fortress-terrain} 下的資料夾複製過來。
 */
class FortressRoadReplayTest {
	private static final String DIR = "/blockagent/nav/nether-fortress/road-";
	/** 路長最多是直線的幾倍(設計取捨：主管定的驗收，斜的路也要接近直線)。 */
	private static final double MAX_RATIO = 1.1;

	/** 讀 {@code road.txt} 的一個座標。 */
	private static int[] point(String text, String key) {
		for (String line : text.split("\n")) {
			if (line.startsWith(key + "=")) {
				String[] p = line.substring(key.length() + 1).split(",");
				return new int[] {Integer.parseInt(p[0].strip()), Integer.parseInt(p[1].strip()), Integer.parseInt(p[2].strip())};
			}
		}
		throw new IllegalArgumentException("road.txt 沒有 " + key);
	}

	/** 一段一段開：開得到、搜尋不用完額度、接近直線，路上每一格四邊都沒有會出事的邊，懸空段沒有 1 格寬夾在 3 格寬中間。 */
	@ParameterizedTest
	@ValueSource(ints = {1, 2})
	void eachRoadIsOpenedLegByLegWithoutExhaustingTheSearch(int road) throws IOException {
		String dir = DIR + road + "/";
		String info = CapturedTerrain.text(dir + "road.txt");
		int[] from = point(info, "from"), to = point(info, "to");
		double straight = Math.hypot(to[0] - from[0], to[2] - from[2]);

		CapturedTerrain g = new CapturedTerrain(dir);
		long t0 = System.nanoTime();
		RoadReplay.Road r = RoadReplay.open(g, from, to);
		long ms = (System.nanoTime() - t0) / 1_000_000;
		List<String> widths = r.suspendedWidths(g);
		System.out.printf("FORTRESS-ROAD %d straight=%.0f %s ratio=%.2f ms=%d exposed=%d suspended=%s%n", road, straight, r, r.columns() / straight, ms,
			r.exposed(g).size(), widths);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertEquals(0, r.exhausted(), "搜尋不用完額度：" + r);
		assertTrue(r.columns() <= straight * MAX_RATIO, "接近直線：" + r);
		assertTrue(r.exposed(g).isEmpty(), "路上每一格四邊都沒有會出事的邊：" + r.exposed(g));
		assertTrue(widths.stream().noneMatch(RoadReplay.Road::sandwiched), "懸空段沒有 1 格寬夾在 3 格寬中間：" + widths);
		assertTrue(r.dugFloors().isEmpty(), "沒有挖掉前面走過的地板：" + r.dugFloors());
	}
}
