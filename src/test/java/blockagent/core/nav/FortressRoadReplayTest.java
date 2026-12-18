package blockagent.core.nav;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 地獄門到地獄堡壘的路(遊戲驗收情境 {@code nether_fortress_roads} 的前三條)在真實地形上離線重開：調長路的分段與路寬時看這裡，
 * 不必開遊戲跑十幾分鐘。
 * <p>
 * 地形是遊戲情境 {@code nether_fortress_terrain} 存下來的({@code src/test/resources/blockagent/nav/nether-fortress/road-N/})：
 * 起點(種子 1 主世界出生點旁那座門的地獄一側)到目的地(堡壘離起點最近那一段橋)的外框往外 45 格，y=10 到 122。
 * 第 1 條直線 156 格，起點在岩漿海上方 y=70；第 2 條 349 格，分段之前停在半路(搜尋在原地打轉)；第 3 條 696 格，
 * 遊戲裡在離堡壘 18 格的陡坡用完搜尋額度。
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

	/**
	 * 一段一段開：開得到、搜尋不用完額度、接近直線，路上每一格四邊都沒有會出事的邊，懸空段沒有 1 格寬夾在 3 格寬中間，
	 * 挖出來的每一階頭上 4 格高。
	 */
	@ParameterizedTest
	@ValueSource(ints = {1, 2, 3})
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
		assertTrue(r.lowStairs(g).isEmpty(), "挖出來的每一階頭上 4 格高：" + r.lowStairs(g));
		assertTrue(r.hotCorners(g).isEmpty(), "斜走的轉角腳下沒有岩漿塊：" + r.hotCorners(g));
		assertEquals(0, r.turns(g)[1], "挖出來的路段沒有垂直轉彎(要轉用斜挖)：" + r);
	}

	/**
	 * 第 3 條快到堡壘的陡坡(16 格內要從 y=72 下到 56 附近)，套上遊戲那次開到這裡為止的挖放({@code game-changes-before-steep-leg.txt}，
	 * 該次 {@code nav_step} 記下的格子，加上最後一步計畫裡挖的 4 格)，從遊戲停下前搜尋的起點出發、接著遊戲走到那裡的那一步：
	 * 開路的節點額度內算完。遊戲裡照預設額度(15,000)用完、走不下去。
	 */
	@Test
	void theSteepLegBeforeTheThirdFortressIsFoundWithinTheRoadBudget() throws IOException {
		String dir = DIR + 3 + "/";
		CapturedTerrain g = new CapturedTerrain(dir);
		for (String line : CapturedTerrain.text(dir + "game-changes-before-steep-leg.txt").split("\n")) {
			if (line.isBlank()) continue;
			String[] p = line.split(" ");
			g.edits.put(Goal.key(Integer.parseInt(p[1]), Integer.parseInt(p[2]), Integer.parseInt(p[3])), "place".equals(p[0]) ? RoadReplay.PLACED : Cell.AIR);
		}
		String info = CapturedTerrain.text(dir + "road.txt");
		int[] from = point(info, "from"), to = point(info, "to");
		Goal destination = new Goal.Block(to[0], to[1], to[2]);
		Goal leg = RoadLegs.next(from[0], from[2], to[0], to[1], to[2], destination, -668, 72, -127);
		SearchConfig config = SearchConfig.defaults();
		config = config.withBudget(SearchConfig.ROAD_TOTAL_BUDGET, config.perTickNodeQuota()).withPartial(true, config.allowBoundaryPartial())
			.withArrival(new SearchConfig.Arrival(-667, 72, -127, -668, 72, -127, true));
		SearchResult r = RouteSearch.find(g, -668, 72, -127, leg, g.rules, RoadReplay.PLENTY, config);
		System.out.println("FORTRESS-ROAD 3 steep leg " + r.status() + " expanded=" + r.stats().expandedNodes() + " len=" + r.steps().size());

		assertEquals(SearchResult.Status.REACHED, r.status(), "陡坡這一段在額度內算完：" + r.status() + " expanded=" + r.stats().expandedNodes());
	}
}
