package blockagent.core.nav;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 不得不挖的時候挖哪裡：傢俱旁邊加價、自己墊的方塊恢復原價、翻牆還是走門。
 * 場景用 {@link DigCostGrid} 照遊戲的規則回答挖掘代價，從 {@link RouteSearch} 算路；算出「先走一段」時從停點接著算。
 */
class DigRulesTest {
	private static final int ROUND = SearchConfig.DEFAULT_PER_TICK_QUOTA;
	/** 先走一段再接著算，最多接幾段(同 {@link GotoWalkingTest})。 */
	private static final int MAX_LEGS = 5;
	private static final Cell INDOOR_ROCK = Cell.solid(15.0, true, false);
	private static final Cell RUBBLE = Cell.solid(5.0, true, false);
	/** 箱子、床、熔爐這類別人的方塊：實心、搜尋不能挖。 */
	private static final Cell FURNITURE = Cell.solid(Double.POSITIVE_INFINITY, false, false);
	private static final int ONE_STACK = 64;
	// 走門案例的保證範圍：近門一律走，昂貴的高牆則整段取樣都要走門。
	private static final int NEAR_GATE = 10;
	private static final int TALL_WALL = 4;
	private static final int FARTHEST_GATE = 60;

	/** 一趟的結果：最後一段的狀態、路線成本、挖掉與放下的格子({@link Goal#key})。 */
	private record Trip(SearchResult.Status status, double cost, Set<Long> broke, Set<Long> placed) {
	}

	private static Trip travel(Supplier<SyntheticGrid> scene, Set<Long> guarded, Set<Long> ownScaffold, int[] start, Goal goal, PathRules rules,
							   int scaffold) {
		SyntheticGrid g = scene.get();
		NavGrid seen = new DigCostGrid(g, guarded, ownScaffold);
		int x = start[0], y = start[1], z = start[2];
		double cost = 0;
		Set<Long> broke = new HashSet<>();
		Set<Long> placed = new HashSet<>();
		SearchResult leg;
		int legs = 0;
		do {
			RouteSearch search = RouteSearch.start(seen, x, y, z, goal, rules, scaffold - placed.size(), SearchConfig.defaults());
			while (!search.isDone()) search.step(ROUND);
			leg = search.result();
			legs++;
			cost += leg.totalCost();
			for (PathStep step : leg.steps()) {
				for (PathStep.BlockChange c : step.changes()) {
					boolean place = c.kind() == PathStep.BlockChange.ChangeKind.PLACE;
					g.set(c.x(), c.y(), c.z(), place ? Cell.solid(15.0, true, true) : Cell.AIR);
					(place ? placed : broke).add(Goal.key(c.x(), c.y(), c.z()));
				}
			}
			if (!leg.steps().isEmpty()) {
				PathStep end = leg.steps().get(leg.steps().size() - 1);
				x = end.toX();
				y = end.toY();
				z = end.toZ();
			}
		} while (leg.status() == SearchResult.Status.PARTIAL && !leg.steps().isEmpty() && legs < MAX_LEGS);
		return new Trip(leg.status(), cost, broke, placed);
	}

	private static Set<Long> keys(int[]... cells) {
		Set<Long> out = new HashSet<>();
		for (int[] c : cells) out.add(Goal.key(c[0], c[1], c[2]));
		return out;
	}

	/** {@code cells} 裡離 {@code furniture} 最近的一格有多近(三個方向差距的最大值)。 */
	private static int nearest(Set<Long> cells, int[][] furniture) {
		int best = Integer.MAX_VALUE;
		for (long k : cells) {
			int x = (int) (k >> 38), y = (int) (k << 52 >> 52), z = (int) (k << 26 >> 38);
			for (int[] f : furniture) {
				best = Math.min(best, Math.max(Math.abs(x - f[0]), Math.max(Math.abs(y - f[1]), Math.abs(z - f[2]))));
			}
		}
		return best;
	}

	/**
	 * 石頭裡挖出來的 5×3 房間，一面牆邊排著床、箱子、熔爐；正下方是一樣大的洞穴，隔著 3 格厚的石頭地板。
	 * 人在洞穴裡箱子的正下方，要去傢俱旁邊的角落：只能挖穿地板，洞要開在離傢俱兩格的地方。
	 * 往上挖穿地板是挖成階梯一階一階上去(地板 3 格厚，挖 6 格、墊 2 格)：搜尋看的是動工前的世界，同一次計畫裡不在自己挖開的那一格
	 * 原地墊高往上。先前預期「只挖一欄 3 格」只在合成地形成立。
	 */
	@Test
	void digsUpThroughTheFloorAwayFromFurniture() {
		int[][] furniture = {{-1, 65, -1}, {0, 65, -1}, {1, 65, -1}};
		Supplier<SyntheticGrid> room = () -> {
			SyntheticGrid g = new SyntheticGrid();
			g.fill(-5, 58, -4, 5, 69, 4, INDOOR_ROCK);
			g.fill(-2, 60, -1, 2, 61, 1, Cell.AIR_INDOOR);
			g.fill(-2, 65, -1, 2, 66, 1, Cell.AIR_INDOOR);
			for (int[] f : furniture) g.set(f[0], f[1], f[2], FURNITURE);
			return g;
		};
		Trip trip = travel(room, keys(furniture), Set.of(), new int[]{0, 60, -1}, new Goal.Block(-2, 65, -1), PathRules.FREE, 16);
		assertEquals(SearchResult.Status.REACHED, trip.status());
		assertEquals(6, trip.broke().size(), "地板 3 格厚，挖成階梯上去：" + trip);
		assertEquals(2, trip.placed().size(), "階梯底下墊 2 格：" + trip);
		assertTrue(nearest(trip.broke(), furniture) >= 2, "挖掉的每一格都要離傢俱兩格以上：" + trip);
	}

	/** 兩個石室隔著一格厚的石牆，箱子壓在隔牆正上方。隔牆三格寬時挖旁邊那一格，只有一格寬時沒有別的路、照挖。 */
	@Test
	void digsBesideTheBlockUnderAChestWhenTheWallHasRoom() {
		int[][] chest = {{3, 62, 0}};
		for (int half : new int[]{1, 0}) {
			Supplier<SyntheticGrid> rooms = () -> {
				SyntheticGrid g = new SyntheticGrid();
				g.fill(-3, 58, -4, 9, 66, 4, INDOOR_ROCK);
				g.fill(0, 60, -half, 2, 61, half, Cell.AIR_INDOOR);
				g.fill(4, 60, -half, 6, 61, half, Cell.AIR_INDOOR);
				g.fill(3, 62, -1, 3, 63, 1, Cell.AIR_INDOOR);
				g.set(3, 62, 0, FURNITURE);
				return g;
			};
			Trip trip = travel(rooms, keys(chest), Set.of(), new int[]{0, 60, 0}, new Goal.Block(6, 60, 0), PathRules.FREE, 16);
			assertEquals(SearchResult.Status.REACHED, trip.status());
			assertEquals(2, trip.broke().size(), "隔牆一格厚、兩格高：" + trip);
			assertEquals(half == 0, trip.broke().contains(Goal.key(3, 61, 0)), "箱子正下方那一格只在沒有別的路時才挖(half=" + half + ")：" + trip);
		}
	}

	/**
	 * 坍塌的礦道(4 格落石)正上方是儲藏室。儲藏室裡有箱子時，鑿穿地板一定會挖到箱子旁邊，比清掉落石貴：清落石、沿礦道走上去。
	 * 沒有箱子時也清落石：從礦坑正上方鑿穿地板要在自己挖開的那一格原地墊高往上，搜尋看的是動工前的世界，同一次計畫裡不這樣走
	 * (先前預期「鑿穿 3 格地板」只在合成地形成立)。四種擺法找到的都要是最便宜的路。
	 */
	@Test
	void clearsRubbleRatherThanDigUpBesideAChest() {
		int[][][] arrangements = {
			{},
			{{1, 65, 0}},
			{{1, 65, -1}},
			{{-1, 65, -1}, {0, 65, -1}, {1, 65, -1}, {-1, 65, 0}, {1, 65, 0}, {-1, 65, 1}},
		};
		for (int[][] chests : arrangements) {
			Supplier<SyntheticGrid> mine = () -> {
				SyntheticGrid g = mineAndStorage();
				for (int[] c : chests) g.set(c[0], c[1], c[2], FURNITURE);
				return g;
			};
			Trip trip = travel(mine, keys(chests), Set.of(), new int[]{0, 60, 0}, new Goal.Block(0, 65, 0), PathRules.FREE, 16);
			assertEquals(SearchResult.Status.REACHED, trip.status());
			Set<Long> rubble = keys(new int[]{15, 60, 0}, new int[]{15, 61, 0}, new int[]{16, 60, 0}, new int[]{16, 61, 0});
			assertEquals(rubble, trip.broke(), "只清落石：" + trip);
			assertTrue(trip.placed().isEmpty(), "沿礦道走上去不用墊：" + trip);
			SearchResult cheapest = Pathfinder.dijkstra(new DigCostGrid(mine.get(), keys(chests), Set.of()), 0, 60, 0, new Goal.Block(0, 65, 0),
				PathRules.FREE, 16, SearchConfig.defaults().withBudget(200_000, ROUND), true);
			assertEquals(cheapest.totalCost(), trip.cost(), 1e-6, "找到的要是最便宜的路(箱子 " + chests.length + " 個)");
		}
	}

	/**
	 * 礦坑在 (0,60,0)、儲藏室在正上方 (0,65,0)，中間隔三格天然石頭。礦道往東走 30 格、上五階，再從上層走廊折回來，
	 * 由 (1,65,1) 進儲藏室。礦道中段 (15..16, 60..61, 0) 是 4 格落石。
	 */
	private static SyntheticGrid mineAndStorage() {
		int half = 30;
		SyntheticGrid g = new SyntheticGrid();
		g.fill(-2, 59, -2, half + 6, 68, 3, INDOOR_ROCK);
		g.fill(0, 60, 0, half, 61, 0, Cell.AIR_INDOOR);
		g.set(half, 62, 0, Cell.AIR_INDOOR);
		for (int step = 0; step < 5; step++) {
			g.fill(half + 1 + step, 61 + step, 0, half + 1 + step, 63 + step, 0, Cell.AIR_INDOOR);
		}
		g.fill(0, 65, 1, half + 5, 66, 1, Cell.AIR_INDOOR);
		g.fill(half + 5, 65, 0, half + 5, 66, 0, Cell.AIR_INDOOR);
		g.fill(-1, 65, -1, 1, 66, 1, Cell.AIR_INDOOR);
		g.fill(15, 60, 0, 16, 61, 0, RUBBLE);
		return g;
	}

	/**
	 * 封頂的盲室只有一條走廊通進去，走廊口被自己先前墊的三格泥土堵住，其餘都是不能拆的牆。
	 * 自己墊的方塊照原價算：拆掉泥土走進去(同遊戲題庫 {@code path_prefers_gate_over_pillaring_and_tracks_scaffold} 的第三段)。
	 */
	@Test
	void tearsDownOwnScaffoldBlockingTheOnlyWayIn() {
		Set<Long> walls = new HashSet<>();
		Supplier<SyntheticGrid> chamber = () -> {
			SyntheticGrid g = new SyntheticGrid().ground(0, 0);
			Cell wall = Cell.solid(Double.POSITIVE_INFINITY, false, true);
			for (int dy = 1; dy <= 3; dy++) {
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -3; dz <= 1; dz++) {
						if (dx == 0 && dz >= -2 && dy <= 2) continue;
						g.set(dx, dy, dz, wall);
						walls.add(Goal.key(dx, dy, dz));
					}
				}
			}
			g.set(0, 4, 0, wall);
			walls.add(Goal.key(0, 4, 0));
			for (int dy = 1; dy <= 3; dy++) g.set(0, dy, 0, Cell.solid(10.0, true, true));
			return g;
		};
		Set<Long> ownDirt = keys(new int[]{0, 1, 0}, new int[]{0, 2, 0}, new int[]{0, 3, 0});
		Trip trip = travel(chamber, walls, ownDirt, new int[]{0, 1, 4}, new Goal.Block(0, 1, -2), GotoWalkingTest.GOTO, 0);
		assertEquals(SearchResult.Status.REACHED, trip.status());
		assertEquals(keys(new int[]{0, 1, 0}, new int[]{0, 2, 0}), trip.broke(), "只拆擋路的兩格泥土：" + trip);
	}

	/**
	 * 門離多遠還會走門(量測)：平地起點 (0,1,0)，x=5 一道一格厚的牆，牆上一格寬的開口沿牆從 z=0 移到 60，目的地在牆後 2 格與 25 格。
	 * 印出每種牆高仍走開口的最遠距離與超過之後怎麼過去。成本決定的事只斷言不會錯的部分：任何距離都不挖牆；
	 * 4 格以上的牆翻過去要墊的格數多，60 格內都走開口。
	 */
	@Test
	void walksToTheGateWithinTheDistanceCostsAllow() {
		for (int height : new int[]{2, 3, 4, 5}) {
			for (int goalX : new int[]{7, 30}) {
				int farthest = -1;
				String beyond = "";
				List<String> dug = new ArrayList<>();
				for (int at = 0; at <= FARTHEST_GATE; at++) {
					int gateAt = at;
					Supplier<SyntheticGrid> wall = () -> {
						SyntheticGrid g = new SyntheticGrid().ground(0, 0);
						g.fill(5, 1, -190, 5, height, 190, Cell.solid(15.0, true, true));
						for (int y = 1; y <= height; y++) g.set(5, y, gateAt, Cell.AIR);
						return g;
					};
					Trip trip = travel(wall, Set.of(), Set.of(), new int[]{0, 1, 0}, new Goal.Block(goalX, 1, 0), GotoWalkingTest.GOTO, ONE_STACK);
					assertEquals(SearchResult.Status.REACHED, trip.status(), "height=" + height + " gate=" + at);
					// 最遠走到的開口不能代表中間每一個開口都走得到。
					if (height >= TALL_WALL || at <= NEAR_GATE) {
						assertTrue(trip.placed().isEmpty(), "應走開口，不墊腳：height=" + height + " goal=" + goalX + " gate=" + at);
					}
					if (!trip.broke().isEmpty()) dug.add("gate=" + at);
					if (trip.placed().isEmpty() && trip.broke().isEmpty()) {
						farthest = at;
					} else if (beyond.isEmpty()) {
						beyond = String.format(Locale.ROOT, "+%d -%d", trip.placed().size(), trip.broke().size());
					}
				}
				System.out.printf(Locale.ROOT, "GATE height=%d goal_x=%d farthest_gate=%d beyond=[%s]%n", height, goalX, farthest, beyond);
				assertTrue(dug.isEmpty(), "不挖牆：height=" + height + " " + dug);
				if (height >= TALL_WALL) assertEquals(FARTHEST_GATE, farthest, "4 格以上的牆 60 格內都走開口：height=" + height);
				assertFalse(farthest < NEAR_GATE, "開口在 10 格內一定走開口：height=" + height + " farthest=" + farthest);
			}
		}
	}
}
