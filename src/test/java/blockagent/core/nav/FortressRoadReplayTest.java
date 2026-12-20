package blockagent.core.nav;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
	 * 沿直線開：三條都開到目的地，路長就是直線的欄數，路上每一格四邊都沒有會出事的邊，
	 * 懸空段沒有 1 格寬夾在 3 格寬中間，挖出來的每一階頭上 4 格高，沒有垂直轉彎(經過轉角的兩步不算，見 {@link RoadReplay.Road#corners})，
	 * 岩石裡連經過轉角的兩步也沒有(見 {@link RoadReplay.Road#turns})。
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

		assertEquals(SearchResult.Status.REACHED, r.status(), () -> "開到目的地：" + r + "\n" + String.join("\n", r.stopDetail(g, from, to)));
		assertEquals(straight, r.columns(), "路長是直線的欄數：" + r);
		assertTrue(r.exposed(g).isEmpty(), "路上每一格四邊都沒有會出事的邊：" + r.exposed(g));
		assertTrue(widths.stream().noneMatch(RoadReplay.Road::sandwiched), "懸空段沒有 1 格寬夾在 3 格寬中間：" + widths);
		assertTrue(r.dugFloors().isEmpty(), "沒有挖掉前面走過的地板：" + r.dugFloors());
		assertTrue(r.lowStairs(g).isEmpty(), "挖出來的每一階頭上 4 格高：" + r.lowStairs(g));
		assertTrue(r.hotCorners(g).isEmpty(), "斜走的轉角腳下沒有岩漿塊：" + r.hotCorners(g));
		assertEquals(0, r.turns(g)[0], "沒有垂直轉彎：" + r);
		assertEquals(0, r.turns(g)[1], "岩石裡沒有垂直轉彎(經過轉角的兩步也算)：" + r);
	}

	/**
	 * 第 2 條照遊戲情境現在的目的地(347,67,-41；{@code road.txt} 存的是改目的地之前的 347,67,-22)：直線在 188..190,-22 經過一道
	 * 1 格深的溝(腳在 y=60)，溝的東頭往下一格接到岩漿池邊的一條窄邊(腳在 y=59)，是西邊(腳在 186,59,-24 那一帶)和岩漿池邊之間只用走的
	 * 通過的地方。路走到那裡時腳在 y=61，已經比斜線低 7 格多，下到溝裡會離斜線超過 8 格，平著鋪過去要把溝填平，溝填平之後
	 * 岩漿池邊比路面低 2 格、走不上來(離線量過：填平後兩邊在 32 格內互相走不到)。開路不能把這條通道切斷：開完之後兩頭仍只用走的互相走得到；
	 * 因此停下時，停下原因寫的兩個站位與改動在開好那一段的世界上重新判斷也成立(遊戲測試核對停下原因用同一份判斷)。
	 */
	@Test
	void theSecondRoadDoesNotFillTheGrooveBesideTheLavaPool() throws IOException {
		CapturedTerrain g = new CapturedTerrain(DIR + "2/");
		int[] west = {186, 59, -24}, ledge = {190, 59, -20};
		assertTrue(walks(g, west, ledge) && walks(g, ledge, west), "開路前溝的兩頭只用走的互相走得到");

		RoadReplay.Road r = RoadReplay.open(g, new int[] {-1, 70, 1}, new int[] {347, 67, -41});
		System.out.println("FORTRESS-ROAD 2 to 347,67,-41 " + r);

		assertTrue(walks(g, west, ledge) && walks(g, ledge, west), "開完之後溝的兩頭仍只用走的互相走得到：" + r);
		if (r.stop() != null && RoadPlanner.stoppedToKeepPassage(r.stop())) {
			PassageGuard.Apart apart = PassageGuard.Apart.find(r.stop());
			assertNotNull(apart, "停下原因寫出被切開的兩個站位：" + r.stop());
			assertTrue(apart.holds(g, PathRules.FREE.builds(true).fallAtMost(1), SearchConfig.defaults()),
				"停下時兩個站位互相走得到、做了列出的改動之後走不到：" + apart);
		}
	}

	private static boolean walks(NavGrid g, int[] a, int[] b) {
		SearchResult r = RouteSearch.find(g, a[0], a[1], a[2], new Goal.Block(b[0], b[1], b[2]), PathRules.FREE.walkOnly(), 0, SearchConfig.defaults());
		return r.status() == SearchResult.Status.REACHED;
	}
}
