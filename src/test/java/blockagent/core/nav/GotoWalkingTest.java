package blockagent.core.nav;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code goto} 走路品質的離線驗收：有現成的路、牆旁邊可以繞、小坑與小高差、必須搭橋、連續的障礙、確實到不了，六種情境各幾個場景。
 * 用 {@code goto} 宣告的走路規則從 {@link RouteSearch} 算路；算出「先走一段」時照導航的做法從停點接著算，路線上的挖放先套到場地再算下一段。
 * 每個場景的地面都往四面延伸到看不到邊，和實際的世界一樣：沒有任何搜尋能靠「走到邊」來確定沒有路。
 * 還沒達成的場景列在 {@link #NOT_YET}：它們現在必須不合格，合格之後要從名單移除。
 * 表格印在標準輸出：「輪」是一個 tick 的運算量。
 */
class GotoWalkingTest {
	/** {@code GotoTask} 宣告的走路規則(爬高時才開的便宜墊腳不在這裡驗)。 */
	static final PathRules GOTO = PathRules.FREE.cheapScaffold(false).approach(true);
	private static final int ROUND = SearchConfig.DEFAULT_PER_TICK_QUOTA;
	/** 先走一段再接著算，最多接幾段(設計取捨：這裡的場景障礙最多三道，每道至多停一次，再留一段餘裕)。 */
	private static final int MAX_LEGS = 5;
	/** 背包裡的墊腳材料：一組。 */
	private static final int ONE_STACK = 64;
	private static final Cell ROCK = Cell.solid(15.0, true, true);

	/**
	 * 還沒達成的場景，都是「搜尋額度用完」：八格寬的裂縫要搭的橋太長，在額度內比不完；
	 * 另外兩個要回報到不了，得先確定怎麼走都走不到，而四面都是開闊地時這件事在額度內確定不了
	 * (挖不動的保險庫不算：挖掘下界場算得出它的外面到處都進不去)。
	 */
	private static final Set<String> NOT_YET = Set.of("chasm_8", "chasm_no_blocks", "tower_no_blocks");

	/** 一趟走下來的結果：最後一段的狀態、接了幾段、等了幾輪、走了幾步、放了與挖了幾格。 */
	record Trip(SearchResult.Status status, int legs, int rounds, int steps, int places, int breaks) {
	}

	/** 期望：抵達與否，以及最多放幾格、挖幾格。 */
	record Expect(SearchResult.Status status, int maxPlaces, int maxBreaks) {
		static Expect walks() {
			return new Expect(SearchResult.Status.REACHED, 0, 0);
		}

		static Expect shapes(int maxPlaces, int maxBreaks) {
			return new Expect(SearchResult.Status.REACHED, maxPlaces, maxBreaks);
		}

		static Expect gives(SearchResult.Status reason) {
			return new Expect(reason, 0, 0);
		}

		boolean metBy(Trip trip) {
			return trip.status() == status && trip.places() <= maxPlaces && trip.breaks() <= maxBreaks;
		}
	}

	record Case(String situation, String name, Supplier<SyntheticGrid> grid, Goal goal, int scaffold, Expect expect) {
	}

	static Trip travel(SyntheticGrid g, Goal goal, int scaffold) {
		int x = 0;
		int y = 1;
		int z = 0;
		int legs = 0;
		int rounds = 0;
		int steps = 0;
		int places = 0;
		int breaks = 0;
		SearchResult leg;
		do {
			RouteSearch search = RouteSearch.start(g, x, y, z, goal, GOTO, scaffold - places, SearchConfig.defaults());
			while (!search.isDone()) {
				search.step(ROUND);
				rounds++;
			}
			leg = search.result();
			legs++;
			steps += leg.steps().size();
			for (PathStep step : leg.steps()) {
				for (PathStep.BlockChange c : step.changes()) {
					boolean place = c.kind() == PathStep.BlockChange.ChangeKind.PLACE;
					g.set(c.x(), c.y(), c.z(), place ? ROCK : Cell.AIR);
					if (place) {
						places++;
					} else {
						breaks++;
					}
				}
			}
			if (!leg.steps().isEmpty()) {
				PathStep end = leg.steps().get(leg.steps().size() - 1);
				x = end.toX();
				y = end.toY();
				z = end.toZ();
			}
		} while (leg.status() == SearchResult.Status.PARTIAL && !leg.steps().isEmpty() && legs < MAX_LEGS);
		return new Trip(leg.status(), legs, rounds, steps, places, breaks);
	}

	static List<Case> cases() {
		Goal.Block behind = new Goal.Block(30, 1, 0);
		List<Case> all = new ArrayList<>();
		all.add(new Case("現成的路", "wall3_gate_20", () -> wall(3, 20), behind, ONE_STACK, Expect.walks()));
		all.add(new Case("現成的路", "road_with_gate", () -> road(10), new Goal.Block(35, 1, 30), ONE_STACK, Expect.walks()));
		all.add(new Case("現成的路", "road_gate_far", () -> road(30), new Goal.Block(35, 1, 30), ONE_STACK, Expect.walks()));

		all.add(new Case("牆旁可繞", "wall2_gate_10", () -> wall(2, 10), behind, ONE_STACK, Expect.walks()));
		all.add(new Case("牆旁可繞", "ledge_stairs_5", () -> ledge(5), new Goal.Block(30, 3, 0), ONE_STACK, Expect.walks()));
		all.add(new Case("牆旁可繞", "ledge_stairs_10", () -> ledge(10), new Goal.Block(30, 3, 0), ONE_STACK, Expect.walks()));
		all.add(new Case("牆旁可繞", "crack_ends_at_8", () -> crack(1, 8), behind, ONE_STACK, Expect.walks()));

		all.add(new Case("小坑高差", "shallow_pit", GotoWalkingTest::shallowPit, behind, ONE_STACK, Expect.walks()));
		all.add(new Case("小坑高差", "ledge_no_stairs", () -> ledge(-1), new Goal.Block(30, 3, 0), ONE_STACK, Expect.shapes(1, 0)));
		all.add(new Case("小坑高差", "crack_1_wide", () -> crack(1, 190), behind, ONE_STACK, Expect.shapes(1, 0)));
		all.add(new Case("小坑高差", "trench_3x2", GotoWalkingTest::trench, behind, ONE_STACK, Expect.shapes(1, 0)));
		// 開口太遠時墊腳翻過去比走過去便宜(牆高 2、3 格各墊 1、2 格)，不挖牆；多遠算太遠由成本決定，量測在 DigRulesTest
		all.add(new Case("小坑高差", "wall2_gate_30", () -> wall(2, 30), behind, ONE_STACK, Expect.shapes(1, 0)));
		all.add(new Case("小坑高差", "wall3_gate_100", () -> wall(3, 100), behind, ONE_STACK, Expect.shapes(2, 0)));

		all.add(new Case("必須搭橋", "chasm_4", () -> crack(4, 190), behind, ONE_STACK, Expect.shapes(4, 0)));
		all.add(new Case("必須搭橋", "chasm_8", () -> crack(8, 190), behind, ONE_STACK, Expect.shapes(8, 0)));

		all.add(new Case("連續障礙", "three_terraces", GotoWalkingTest::threeTerraces, new Goal.Block(30, 7, 0), ONE_STACK, Expect.shapes(3, 0)));
		all.add(new Case("連續障礙", "road_no_gate", () -> road(-1), new Goal.Block(35, 1, 30), ONE_STACK, Expect.shapes(4, 4)));
		all.add(new Case("連續障礙", "road_to_far_gate", () -> road(-1), new Goal.Block(45, 6, 29), ONE_STACK, Expect.shapes(8, 4)));

		all.add(new Case("到不了", "chasm_no_blocks", () -> crack(4, 190), behind, 0, Expect.gives(SearchResult.Status.MISSING_MATERIALS)));
		all.add(new Case("到不了", "bedrock_vault", GotoWalkingTest::vault, new Goal.Block(30, 1, 0), ONE_STACK, Expect.gives(SearchResult.Status.NO_PATH)));
		all.add(new Case("到不了", "tower_no_blocks", GotoWalkingTest::tower, new Goal.Block(30, 11, 0), 0, Expect.gives(SearchResult.Status.MISSING_MATERIALS)));
		return all;
	}

	@Test
	void walksLikeAPlayer() {
		System.out.printf(Locale.ROOT, "%-8s %-18s %-18s %4s %5s %5s %3s %3s  %s%n",
			"情境", "scenario", "status", "legs", "wait", "steps", "plc", "brk", "verdict");
		List<String> wrong = new ArrayList<>();
		for (Case c : cases()) {
			Trip trip = travel(c.grid().get(), c.goal(), c.scaffold());
			boolean ok = c.expect().metBy(trip);
			boolean pending = NOT_YET.contains(c.name());
			System.out.printf(Locale.ROOT, "%-8s %-18s %-18s %4d %5d %5d %3d %3d  %s%n", c.situation(), c.name(), trip.status(),
				trip.legs(), trip.rounds(), trip.steps(), trip.places(), trip.breaks(), ok ? "ok" : pending ? "not yet" : "FAIL");
			// 已知缺口只接受預算耗盡且未施工，其他失敗或途中破壞都必須另查。
			if (pending && !ok && (trip.status() != SearchResult.Status.BUDGET_EXHAUSTED || trip.breaks() != 0 || trip.places() != 0)) {
				wrong.add(c.name() + " 已知缺口的停因或挖放改變：" + trip);
			}
			if (ok && pending) wrong.add(c.name() + " 已經達成，請從 NOT_YET 移除");
			if (!ok && !pending) wrong.add(c.name() + " 期望 " + c.expect() + "，實際 " + trip);
		}
		assertEquals(List.of(), wrong);
	}

	private static SyntheticGrid field() {
		return new SyntheticGrid().ground(0, 0);
	}

	/** 橫在路上的一道牆，沿牆 {@code gateAt} 格外有一個缺口。 */
	private static SyntheticGrid wall(int height, int gateAt) {
		SyntheticGrid g = field();
		g.fill(5, 1, -190, 5, height, 190, ROCK);
		for (int y = 1; y <= height; y++) g.air(5, y, gateAt);
		return g;
	}

	/** 兩格高的台地橫在路上；{@code stairsAt} 不是負數時，沿台地邊緣那麼遠的地方有一階天然台階。 */
	private static SyntheticGrid ledge(int stairsAt) {
		SyntheticGrid g = field();
		g.fill(5, 1, -190, 200, 2, 190, ROCK);
		if (stairsAt >= 0) g.stone(4, 1, stairsAt);
		return g;
	}

	/** 橫在路上的裂縫：深二十格、有底，寬 {@code width} 格，往兩側各延伸 {@code halfLength} 格。 */
	private static SyntheticGrid crack(int width, int halfLength) {
		SyntheticGrid g = new SyntheticGrid().ground(0, -30);
		g.fill(10, -19, -halfLength, 9 + width, 0, halfLength, Cell.AIR);
		return g;
	}

	/** 橫在路上的淺坑：寬三格、深一格，走下去再走上來就過了。 */
	private static SyntheticGrid shallowPit() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -12);
		g.fill(10, 0, -190, 12, 0, 190, Cell.AIR);
		return g;
	}

	/** 橫在路上的溝：寬三格、深兩格，跳得下去、走不上來。 */
	private static SyntheticGrid trench() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -12);
		g.fill(10, -1, -190, 12, 0, 190, Cell.AIR);
		return g;
	}

	/** 三層梯田，每層高兩格、深十格，沒有天然台階。 */
	private static SyntheticGrid threeTerraces() {
		SyntheticGrid g = field();
		g.fill(5, 1, -190, 200, 2, 190, ROCK);
		g.fill(15, 3, -190, 200, 4, 190, ROCK);
		g.fill(25, 5, -190, 200, 6, 190, ROCK);
		return g;
	}

	/**
	 * 實玩基準的道路場地(見 {@code bin/baseline/gen.py})：比四周高四格的平台上依序是三格高兩格厚的矮牆、三格寬兩格深的溝、
	 * 一小池岩漿和五格高的高台，矮牆與溝都橫越整個平台。{@code gateAt} 不是負數時，矮牆在那裡開一個缺口、溝上鋪一格橋。
	 */
	private static SyntheticGrid road(int gateAt) {
		SyntheticGrid g = new SyntheticGrid().ground(-4, -12);
		g.fill(0, -3, -4, 52, 0, 34, ROCK);
		g.fill(16, 1, -4, 17, 3, 34, ROCK);
		g.fill(27, -1, -4, 29, 0, 34, Cell.AIR);
		for (int x = 21; x <= 23; x++) {
			for (int z = 13; z <= 15; z++) g.lava(x, 0, z);
		}
		g.fill(40, 1, 22, 52, 5, 34, ROCK);
		if (gateAt >= 0) {
			g.fill(16, 1, gateAt, 17, 3, gateAt, Cell.AIR);
			g.fill(27, -1, gateAt, 29, 0, gateAt, ROCK);
		}
		return g;
	}

	/** 目的地關在基岩盒子裡。 */
	private static SyntheticGrid vault() {
		SyntheticGrid g = field();
		for (int x = 28; x <= 32; x++) {
			for (int y = 0; y <= 4; y++) {
				for (int z = -2; z <= 2; z++) {
					boolean inside = x > 28 && x < 32 && y > 0 && y < 4 && z > -2 && z < 2;
					if (!inside) g.bedrock(x, y, z);
				}
			}
		}
		return g;
	}

	/** 目的地在十格高的石柱頂上，四周沒有可以爬的東西。 */
	private static SyntheticGrid tower() {
		SyntheticGrid g = field();
		g.fill(30, 1, 0, 30, 10, 0, ROCK);
		return g;
	}
}
