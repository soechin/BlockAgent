package blockagent.core.nav;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 地獄門到地獄堡壘的路(遊戲驗收情境 {@code nether_fortress_roads} 的前三條)在真實地形上離線重開：調開路的規則時看這裡，
 * 不必開遊戲跑十幾分鐘。
 * <p>
 * 地形是遊戲情境 {@code nether_fortress_terrain} 存下來的({@code src/test/resources/blockagent/nav/nether-fortress/road-N/})：
 * 起點(種子 1 主世界出生點旁那座門的地獄一側)到目的地(堡壘離起點最近那一段橋)的外框往外 45 格，y=10 到 122。
 * 第 1 條直線 156 格，起點在岩漿海上方 y=70；第 2 條 349 格；第 3 條 696 格，快到堡壘時是 16 格內下 16 格的陡坡。
 * 地形或分類規則改了就重跑那個情境，把 {@code build/nether-fortress-terrain} 下的資料夾複製過來。
 */
class FortressRoadReplayTest {
	private static final String DIR = "/blockagent/nav/nether-fortress/road-";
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

	/**
	 * 沿直線開：開到目的地，或停在直線真的被不准挖的方塊整面擋住的地方({@link RoadReplay.Road#notWalled})；開到時路長就是直線的欄數，路上每一格四邊都沒有會出事的邊，
	 * 懸空段沒有 1 格寬夾在 3 格寬中間，挖出來的每一階頭上 4 格高，沒有垂直轉彎(經過轉角的兩步不算，見 {@link RoadReplay.Road#corners})。
	 */
	@ParameterizedTest
	@ValueSource(ints = {1, 2, 3})
	void eachRoadIsOpenedAlongTheStraightLine(int road) throws IOException {
		String dir = DIR + road + "/";
		String info = CapturedTerrain.text(dir + "road.txt");
		int[] from = point(info, "from"), to = point(info, "to");
		int straight = Math.max(Math.abs(to[0] - from[0]), Math.abs(to[2] - from[2]));

		CapturedTerrain g = new CapturedTerrain(dir);
		RoadReplay.Road r = RoadReplay.open(g, from, to);
		List<String> widths = r.suspendedWidths(g);
		System.out.printf("FORTRESS-ROAD %d straight=%d %s exposed=%d suspended=%s%n", road, straight, r, r.exposed(g).size(), widths);

		if (r.status() != SearchResult.Status.REACHED) {
			assertEquals(null, r.notWalled(g, from, to), "停下只能是直線真的被不准挖的方塊整面擋住：" + r + "\n" + String.join("\n", r.stopDetail(g, from, to)));
		}
		if (r.status() == SearchResult.Status.REACHED) assertEquals(straight, r.columns(), "路長是直線的欄數：" + r);
		assertTrue(r.exposed(g).isEmpty(), "路上每一格四邊都沒有會出事的邊：" + r.exposed(g));
		assertTrue(widths.stream().noneMatch(RoadReplay.Road::sandwiched), "懸空段沒有 1 格寬夾在 3 格寬中間：" + widths);
		assertTrue(r.dugFloors().isEmpty(), "沒有挖掉前面走過的地板：" + r.dugFloors());
		assertTrue(r.lowStairs(g).isEmpty(), "挖出來的每一階頭上 4 格高：" + r.lowStairs(g));
		assertTrue(r.hotCorners(g).isEmpty(), "斜走的轉角腳下沒有岩漿塊：" + r.hotCorners(g));
		assertEquals(0, r.turns(g)[0], "沒有垂直轉彎：" + r);
	}
}
