package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 在種子 1 地獄的真實地形上離線重跑開路的搜尋(遊戲情境 {@code make_path_nether} 那條線，1020,44,-1500 到 1117,32,-1500)：
 * 調開路的價錢時看路線長度與挖放數用這裡，幾秒一輪，不必開遊戲。
 * <p>
 * 地形是遊戲情境 {@code nether_terrain_capture} 存下來的({@code src/test/resources/blockagent/nav/nether-road/})：
 * 線的兩側與上下留了繞路、翻山的空間，格子照 make_path 的規則與那個情境帶的工具分類。地形或分類規則改了就重跑那個情境，
 * 把 {@code build/nether-road} 整個複製過來。
 * <p>
 * 開路照 make_path 的做法一段一段開({@link RoadReplay}，和遊戲的差別寫在那裡)。
 */
class NetherRoadReplayTest {
	private static final String DIR = "/blockagent/nav/nether-road/";
	private static final int[] FROM = {1020, 44, -1500};
	private static final int[] TO = {1117, 32, -1500};
	/**
	 * 沿著開好的路回起點最多再挖放幾格(設計取捨：回程的搜尋照自己的方向算，去程在轉彎處繞的路，回程可能補幾格切掉轉角，
	 * 省下的路每趟都賺。實測 20 格(挖 4 放 16)：去程終點前從高一格的隧道繞下來、中段斜著走的台階，回程各切直一段；
	 * 反方向沿原路走的每一步都排得出來，只是照 {@code ROAD_TRIPS} 的價錢切直比較划算。整段重開會是上百格)。
	 */
	private static final int BACK_WORK = 24;

	/**
	 * 只靠走要沿現成地形繞 124 格；路要走很多趟，開路接近直線(直線 97 欄)、真的動工，掉下去會出事的地方都是 3 格寬；
	 * 開好之後從終點再開一次回起點，開好的路就在那裡，頂多切掉一兩個轉角；之後再去、再回都不再動工。
	 */
	@Test
	void theNetherLineIsBuiltNearlyStraightAndTheWayBackNeedsNoWork() throws IOException {
		CapturedTerrain g = new CapturedTerrain(DIR);
		assertTrue(g.rules.builds(), "存的是開路的規則：" + g.rules);

		RoadReplay.Road there = RoadReplay.open(g, FROM, TO);
		System.out.println("NETHER-ROAD there " + there + " suspended=" + there.suspendedWidths(g));

		assertEquals(SearchResult.Status.REACHED, there.status(), there.toString());
		assertTrue(there.columns() <= 110, "接近直線(直線 97 欄)：" + there);
		assertTrue(there.breaks() + there.places() >= 30, "真的動工：" + there);
		assertTrue(there.exposed(g).isEmpty(), "路上每一格四邊都沒有會出事的邊：" + there.exposed(g));
		assertTrue(there.suspendedWidths(g).stream().noneMatch(RoadReplay.Road::sandwiched), "懸空段沒有 1 格寬夾在 3 格寬中間：" + there.suspendedWidths(g));
		assertTrue(there.dugFloors().isEmpty(), "沒有挖掉前面走過的地板：" + there.dugFloors());
		assertTrue(there.lowStairs(g).isEmpty(), "挖出來的每一階頭上 4 格高：" + there.lowStairs(g));
		assertTrue(there.hotCorners(g).isEmpty(), "斜走的轉角腳下沒有岩漿塊：" + there.hotCorners(g));
		assertEquals(0, there.turns(g)[1], "挖出來的路段沒有垂直轉彎(要轉用斜挖)：" + there);
		// 整條路開完之後，路上站過的每一格都還站得住(後面的步驟沒有挖掉前面台階的地板)
		for (PathStep st : there.steps()) {
			assertTrue(!Double.isNaN(ActionRules.standSurfaceY(g, st.toX(), st.toY(), st.toZ())), "開完之後還站得住：" + st);
		}

		// 開好之後 goto 回起點(goto 的規則：不是開路、摔落照預設、可以先走到更近的地方)：只用走的
		PathRules gotoRules = new PathRules(true, true, g.rules.sprints(), NavCosts.DEFAULT_MAX_FALL, false, false, true, g.rules.closesDoors(), false, false);
		SearchResult walk = RouteSearch.find(g, TO[0], TO[1], TO[2], new Goal.Near(FROM[0], FROM[1], FROM[2], 1), gotoRules, 64,
			SearchConfig.defaults());
		System.out.println("NETHER-ROAD goto back " + walk.status() + " steps=" + walk.steps().size() + " breaks=" + walk.breakCount()
			+ " places=" + walk.placeCount() + " " + walk.steps().stream().filter(st -> !st.changes().isEmpty()).toList());
		assertEquals(SearchResult.Status.REACHED, walk.status(), walk.toString());
		assertEquals(0, walk.breakCount() + walk.placeCount(), "goto 沿開好的路只用走的回起點：" + walk.steps());

		RoadReplay.Road back = RoadReplay.open(g, TO, FROM);
		System.out.println("NETHER-ROAD back " + back);

		assertEquals(SearchResult.Status.REACHED, back.status(), back.toString());
		assertTrue(back.breaks() + back.places() <= BACK_WORK, "沿著開好的路回起點幾乎不再動工：" + back);
		assertTrue(back.exposed(g).isEmpty(), "路上每一格四邊都沒有會出事的邊：" + back.exposed(g));

		// 再開一次去、一次回：路已經在那裡，不再動工(回程切掉的轉角之後就是路的一部分)
		RoadReplay.Road third = RoadReplay.open(g, FROM, TO);
		RoadReplay.Road fourth = RoadReplay.open(g, TO, FROM);
		System.out.println("NETHER-ROAD third " + third + " | fourth " + fourth);
		assertEquals(SearchResult.Status.REACHED, third.status(), third.toString());
		assertEquals(SearchResult.Status.REACHED, fourth.status(), fourth.toString());
		assertEquals(0, third.breaks() + third.places() + fourth.breaks() + fourth.places(), "第三、四次開同一條路不再動工：" + third + " | " + fourth);
	}

	/**
	 * 遊戲情境 {@code make_path_nether} 某一次的去程與回程(到 1099,32,-1502 為止的 {@code nav_step} 挖放，存在
	 * {@code game-changes-before-lava-fall.txt})套到存的地形上，從那裡往西開兩格。旁邊 1098,-1503 那一欄頭上三格有岩漿、底下是空的：
	 * 遊戲裡這一步只堵了旁邊腳與頭那兩層，上一層的岩漿往旁邊流、掉進人的頭那一格。路上站過的每一格，頭上都不能有一路空著會流下來的岩漿。
	 */
	@Test
	void theWayBackSealsLavaThatWouldFallOntoThePlayer() throws IOException {
		CapturedTerrain g = new CapturedTerrain(DIR);
		applyChanges(g, "game-changes-before-lava-fall.txt");

		RoadReplay.Road past = RoadReplay.open(g, new int[] {1099, 32, -1502}, new int[] {1097, 32, -1502});
		System.out.println("NETHER-ROAD past the lava fall " + past + " steps=" + past.steps() + " overhead=" + past.lavaOverhead(g));

		assertEquals(SearchResult.Status.REACHED, past.status(), past.toString());
		assertTrue(past.lavaOverhead(g).isEmpty(), "頭上沒有會流下來的岩漿：" + past.lavaOverhead(g));
	}

	private static void applyChanges(CapturedTerrain g, String file) throws IOException {
		try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(
			NetherRoadReplayTest.class.getResourceAsStream(DIR + file), java.nio.charset.StandardCharsets.UTF_8))) {
			for (String line = in.readLine(); line != null; line = in.readLine()) {
				if (line.isBlank()) continue;
				String[] p = line.split(" ");
				g.edits.put(Goal.key(Integer.parseInt(p[1]), Integer.parseInt(p[2]), Integer.parseInt(p[3])), "place".equals(p[0]) ? RoadReplay.PLACED : Cell.AIR);
			}
		}
	}

	/**
	 * 遊戲裡開出來的去程(遊戲情境 {@code make_path_nether} 某一次的 {@code nav_step} 挖放，存在 {@code game-outbound-changes.txt})
	 * 套到存的地形上，再從終點開回起點。這條去程在 1068→1100 先爬到 y=41、終點前才降到 32，和這裡自己開的去程不同。
	 * <p>
	 * 現況：回程不走去程的路，在低處另開一條，挖放幾十格(遊戲裡同一件事挖 72 放 55)。這是 docs/KNOWN_ISSUES.md R180，
	 * 這裡記下現況：回程開得到、挖放超過 {@link #BACK_WORK}。R180 修好時改成驗回程挖放不超過 {@link #BACK_WORK}，這個案例就是它的驗收。
	 */
	@Test
	void afterTheGamesOutboundRoadTheWayBackBuildsAnotherOne() throws IOException {
		CapturedTerrain g = new CapturedTerrain(DIR);
		applyChanges(g, "game-outbound-changes.txt");

		RoadReplay.Road back = RoadReplay.open(g, TO, FROM);
		System.out.println("NETHER-ROAD back after the game's outbound road " + back);

		assertEquals(SearchResult.Status.REACHED, back.status(), back.toString());
		assertTrue(back.breaks() + back.places() > BACK_WORK, "R180 現況：回程另開一條；修好了就把這條改成不超過 BACK_WORK：" + back);
	}
}
