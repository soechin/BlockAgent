package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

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
 * 和遊戲的差別：只算路、不走，一段算完就把它的挖放套回地形、從終點接著算下一段(遊戲裡走完一段才算下一段，
 * 途中可能因為地形變了重算)；放下的方塊一律當成實心的填料；礫石掉落、撿拾、受傷與伺服器回送都沒有。
 */
class NetherRoadReplayTest {
	private static final String DIR = "/blockagent/nav/nether-road/";
	private static final int[] FROM = {1020, 44, -1500};
	private static final int[] TO = {1117, 32, -1500};
	/** 搜尋當作身上的填料夠用(同 {@code OwnNav.ROAD_PLANNING_SCAFFOLD})。 */
	private static final int PLENTY = 1_000_000;
	/** 一段最多幾段(設計取捨：遊戲裡這條線 3、4 段就到，連 20 段都沒到就是卡住了)。 */
	private static final int MAX_LEGS = 20;
	private static final Cell PLACED = Cell.solid(15.0, true, true);
	/**
	 * 沿著開好的路回起點最多再挖放幾格(設計取捨：回程的搜尋照自己的方向算，去程在轉彎處留下的台階，回程可能補一格切掉轉角，
	 * 省下的路每趟都賺；實測補 1 格。整段重開會是幾十格)。
	 */
	private static final int BACK_WORK = 2;

	/** 開出來的路：走過的每一步、挖放的數量、分了幾段、每段展開的節點數。 */
	private record Road(SearchResult.Status status, List<PathStep> steps, int breaks, int places, int paves, int legs, List<Integer> nodes,
						List<PathStep> narrowOverLava) {
		/** 水平長度(斜走算 1 格，和遊戲裡數走過幾欄一樣)。 */
		int columns() {
			int n = 0;
			for (PathStep s : steps) {
				if (s.toX() != s.fromX() || s.toZ() != s.fromZ()) n++;
			}
			return n;
		}

		@Override
		public String toString() {
			StringBuilder work = new StringBuilder();
			for (PathStep s : steps) {
				if (!s.changes().isEmpty()) work.append(' ').append(s.kind()).append('>').append(s.toX()).append(',').append(s.toY()).append(',').append(s.toZ());
			}
			return status + " steps=" + steps.size() + " columns=" + columns() + " dug=" + breaks + " placed=" + places + " pave_steps=" + paves
				+ " legs=" + legs + " nodes=" + nodes + " work:" + work;
		}
	}

	/** 照開路的做法一段段開：一段算完把挖放套回地形，從這段的終點接著算。 */
	private static Road open(CapturedTerrain g, int[] from, int[] to) {
		Goal goal = new Goal.Block(to[0], to[1], to[2]);
		SearchConfig config = SearchConfig.defaults();
		config = config.withPartial(true, config.allowBoundaryPartial());
		int x = from[0], y = from[1], z = from[2];
		List<PathStep> all = new ArrayList<>();
		List<Integer> nodes = new ArrayList<>();
		List<PathStep> narrow = new ArrayList<>();
		int breaks = 0, places = 0, paves = 0, legs = 0;
		SearchResult leg;
		do {
			leg = RouteSearch.find(g, x, y, z, goal, g.rules, PLENTY, config);
			legs++;
			nodes.add(leg.stats().expandedNodes());
			for (PathStep step : leg.steps()) {
				all.add(step);
				// 一格寬的橋或補缺口放在岩漿上方(套上這一步的改動之前看)
				if ((step.kind() == MoveKind.BRIDGE || step.kind() == MoveKind.FILL_GAP_AND_CROSS)
					&& ActionRules.opensOntoLava(g, g.rules, step.changes().getFirst().x(), step.changes().getFirst().y(), step.changes().getFirst().z())) {
					narrow.add(step);
				}
				if (step.kind() == MoveKind.PAVE) paves++;
				for (PathStep.BlockChange c : step.changes()) {
					boolean place = c.kind() == PathStep.BlockChange.ChangeKind.PLACE;
					g.edits.put(Goal.key(c.x(), c.y(), c.z()), place ? PLACED : Cell.AIR);
					if (place) places++;
					else breaks++;
				}
			}
			if (!leg.steps().isEmpty()) {
				PathStep end = leg.steps().getLast();
				x = end.toX();
				y = end.toY();
				z = end.toZ();
			}
		} while (leg.status() == SearchResult.Status.PARTIAL && !leg.steps().isEmpty() && legs < MAX_LEGS);
		return new Road(leg.status(), all, breaks, places, paves, legs, nodes, narrow);
	}

	/**
	 * 只靠走要沿現成地形繞 124 格；路要走很多趟，開路接近直線(直線 97 欄)、真的動工，岩漿上方不搭一格寬的橋；
	 * 開好之後從終點再開一次回起點，開好的路就在那裡，頂多切掉一兩個轉角。
	 */
	@Test
	void theNetherLineIsBuiltNearlyStraightAndTheWayBackNeedsNoWork() throws IOException {
		CapturedTerrain g = new CapturedTerrain(DIR);
		assertTrue(g.rules.builds(), "存的是開路的規則：" + g.rules);

		Road there = open(g, FROM, TO);
		System.out.println("NETHER-ROAD there " + there);

		assertEquals(SearchResult.Status.REACHED, there.status(), there.toString());
		assertTrue(there.columns() <= 110, "接近直線(直線 97 欄)：" + there);
		assertTrue(there.breaks() + there.places() >= 30, "真的動工：" + there);
		assertTrue(there.narrowOverLava().isEmpty(), "岩漿上方不搭一格寬的橋：" + there.narrowOverLava());
		// 整條路開完之後，路上站過的每一格都還站得住(後面的步驟沒有挖掉前面台階的地板)
		for (PathStep st : there.steps()) {
			assertTrue(!Double.isNaN(ActionRules.standSurfaceY(g, st.toX(), st.toY(), st.toZ())), "開完之後還站得住：" + st);
		}

		// 開好之後 goto 回起點(goto 的規則：不是開路、摔落照預設、可以先走到更近的地方)：只用走的
		PathRules gotoRules = new PathRules(true, true, g.rules.sprints(), NavCosts.DEFAULT_MAX_FALL, false, false, true, g.rules.closesDoors(), false);
		SearchResult walk = RouteSearch.find(g, TO[0], TO[1], TO[2], new Goal.Near(FROM[0], FROM[1], FROM[2], 1), gotoRules, 64,
			SearchConfig.defaults());
		System.out.println("NETHER-ROAD goto back " + walk.status() + " steps=" + walk.steps().size() + " breaks=" + walk.breakCount()
			+ " places=" + walk.placeCount() + " " + walk.steps().stream().filter(st -> !st.changes().isEmpty()).toList());
		assertEquals(SearchResult.Status.REACHED, walk.status(), walk.toString());
		assertEquals(0, walk.breakCount() + walk.placeCount(), "goto 沿開好的路只用走的回起點：" + walk.steps());

		Road back = open(g, TO, FROM);
		System.out.println("NETHER-ROAD back " + back);

		assertEquals(SearchResult.Status.REACHED, back.status(), back.toString());
		assertTrue(back.breaks() + back.places() <= BACK_WORK, "沿著開好的路回起點幾乎不再動工：" + back);
		assertTrue(back.narrowOverLava().isEmpty(), "岩漿上方不搭一格寬的橋：" + back.narrowOverLava());
	}
}
