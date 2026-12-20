package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 挖掘下界場({@link DigField})：加在走路下界上仍不超過真正的最低成本、分幾次建都一樣、挖不穿的房間外面是無限大，
 * 以及建場的運算量與搜尋節點的換算({@link DigField#CELLS_PER_NODE})的量測。
 */
class DigFieldTest {
	private static final Cell STONE = Cell.solid(15.0, true, false);
	private static final Cell DIRT = Cell.solid(7.5, true, false);
	private static final Cell LEAVES = Cell.solid(4.0, true, true);
	private static final int R = 6;

	private record Layout(String name, Supplier<SyntheticGrid> grid, Goal goal) {
	}

	/** 一塊有邊的地(外面未載入)：地表 y=0、往下 {@code depth} 層石頭、地表上四格空氣，精確的 Dijkstra 查得完。 */
	private static SyntheticGrid island(int depth) {
		SyntheticGrid g = new SyntheticGrid().defaultCell(Cell.UNLOADED);
		g.fill(-R, -depth, -R, R, -1, R, STONE);
		g.fill(-R, 0, -R, R, 0, R, Cell.solid(15.0, true, true));
		g.fill(-R, 1, -R, R, 4, R, Cell.AIR);
		return g;
	}

	private static List<Layout> layouts() {
		List<Layout> all = new ArrayList<>();
		all.add(new Layout("ore", () -> island(10), new Goal.Beside(2, -5, 1)));
		all.add(new Layout("mixed", () -> {
			SyntheticGrid g = island(10);
			g.fill(-R, -2, -R, R, -1, R, DIRT);
			g.fill(0, -8, -1, 1, -2, -1, Cell.solid(Double.POSITIVE_INFINITY, false, false));
			for (int y = -4; y <= 0; y++) g.water(-3, y, -3);
			for (int y = -6; y <= 0; y++) g.ladder(3, y, -3);
			g.fill(-2, -7, 2, 0, -6, 4, Cell.AIR_INDOOR);
			g.protectBox(-1, -5, 2, 0, -5, 4);
			g.unloadColumn(-5, 5, -10, 0);
			return g;
		}, new Goal.Block(-1, -7, 3)));
		all.add(new Layout("canopy", () -> {
			SyntheticGrid g = island(2);
			g.fill(1, 2, -1, 3, 3, 1, LEAVES);
			return g;
		}, new Goal.Near(2, 1, 0, 0)));
		all.add(new Layout("notch", () -> {
			SyntheticGrid g = island(2);
			g.fill(2, 1, -2, 4, 2, 2, STONE);
			g.air(3, 1, 0);
			return g;
		}, new Goal.Near(3, 1, 0, 0)));
		all.add(new Layout("sealed_hut", () -> {
			SyntheticGrid g = island(2);
			g.fill(1, 1, -2, 5, 4, 2, STONE);
			g.fill(2, 1, -1, 4, 3, 1, Cell.AIR_INDOOR);
			return g;
		}, new Goal.Block(3, 1, 0)));
		all.add(new Layout("cave_any", () -> {
			SyntheticGrid g = island(10);
			g.fill(-4, -6, -4, -2, -5, -2, Cell.AIR_INDOOR);
			return g;
		}, new Goal.AnyOf(List.of(new Goal.Block(-3, -6, -3), new Goal.Beside(4, -8, 4)))));
		return all;
	}

	/**
	 * 下界：在有邊的地上從地表各處用精確的 Dijkstra 找最便宜的路，路上每一個狀態的「走路下界加挖掘下界場」
	 * 都不超過從那裡走完剩下的路真正要花的成本。
	 */
	@Test
	void neverOverestimatesTheExactCost() {
		PathRules rules = PathRules.FREE;
		SearchConfig cfg = SearchConfig.defaults().withBudget(2_000_000, 2_000_000);
		for (Layout l : layouts()) {
			SyntheticGrid g = l.grid().get();
			DigField field = DigField.prepare(g, l.goal(), rules);
			assertNotNull(field, l.name());
			field.build();
			Heuristic.Prepared walk = Heuristic.prepare(l.goal(), rules.sprints());
			int checked = 0;
			double tightest = 0.0;
			for (int sx = -R; sx <= R; sx += 3) {
				for (int sz = -R; sz <= R; sz += 3) {
					SearchResult exact = Pathfinder.dijkstra(g, sx, 1, sz, l.goal(), rules, 2, cfg, true);
					if (!exact.isReached()) continue;
					List<PathStep> steps = exact.steps();
					double remaining = exact.totalCost();
					double sum = 0.0;
					for (PathStep st : steps) sum += st.costTicks();
					assertEquals(exact.totalCost(), sum, 1e-6, l.name() + " 每一步的成本加起來是總成本");
					for (PathStep st : steps) {
						double h = walk.estimate(st.fromX(), st.fromY(), st.fromZ()) + field.at(st.fromX(), st.fromY(), st.fromZ());
						assertTrue(h <= remaining + 1e-6, String.format(Locale.ROOT, "%s 從 %d,%d,%d 估 %.1f 大於剩下的 %.1f",
							l.name(), st.fromX(), st.fromY(), st.fromZ(), h, remaining));
						if (remaining > 0) tightest = Math.max(tightest, h / remaining);
						checked++;
						remaining -= st.costTicks();
					}
				}
			}
			System.out.printf(Locale.ROOT, "[dig-field-bound] %-10s checked=%4d tightest=%.3f floor=%.0f settled=%d%n",
				l.name(), checked, tightest, field.floor(), field.settledCells());
			assertTrue(checked > 0, l.name() + " 至少要有一條路可以對照");
		}
	}

	/** 分幾次建、每次多少，建好的場與換算的節點數都一樣(搜尋分幾個 tick 做都得到同一個結果)。 */
	@Test
	void sameFieldHoweverItIsSliced() {
		for (Layout l : layouts()) {
			DigField whole = DigField.prepare(l.grid().get(), l.goal(), PathRules.FREE);
			assertNotNull(whole);
			whole.build();
			for (int slice : new int[]{1, 7, 500}) {
				DigField sliced = DigField.prepare(l.grid().get(), l.goal(), PathRules.FREE);
				assertNotNull(sliced);
				int charged = 0;
				while (!sliced.done()) charged += sliced.advance(slice);
				assertEquals(whole.chargedNodes(), charged, l.name() + " slice=" + slice);
				for (int x = -R; x <= R; x++) {
					for (int y = -10; y <= 4; y++) {
						for (int z = -R; z <= R; z++) {
							assertEquals(whole.at(x, y, z), sliced.at(x, y, z), l.name() + " " + x + "," + y + "," + z);
						}
					}
				}
			}
		}
	}

	/** 挖不動的房間：外面每一格都是無限大，搜尋不必展開就知道進不去；不准挖、開路、沒有固定範圍的目標不建。 */
	@Test
	void unbreakableVaultIsOutOfReachAndSomeSearchesNeedNoField() {
		SyntheticGrid g = new SyntheticGrid().floor(-3, -5, 15, 5, 0);
		g.fill(8, 0, -2, 12, 3, 2, Cell.solid(Double.POSITIVE_INFINITY, false, false));
		g.fill(9, 1, -1, 11, 2, 1, Cell.AIR_INDOOR);
		Goal goal = new Goal.Block(10, 1, 0);
		DigField field = DigField.prepare(g, goal, PathRules.FREE);
		assertNotNull(field);
		field.build();
		assertEquals(0.0, field.at(10, 1, 0));
		assertEquals(Double.POSITIVE_INFINITY, field.at(0, 1, 0));
		assertEquals(Double.POSITIVE_INFINITY, field.at(10, 5, 0));

		assertEquals(null, DigField.prepare(g, goal, PathRules.FREE.walkOnly()));
		assertEquals(null, DigField.prepare(g, goal, PathRules.FREE.builds(true)));
		assertEquals(null, DigField.prepare(g, new Goal.Column(10, 0), PathRules.FREE));
	}

	/**
	 * 量測：建場每格運算量的時間對照搜尋每個節點的時間，作為 {@link DigField#CELLS_PER_NODE} 的依據(不設門檻，數字印在標準輸出)。
	 * 地底的礦(往下挖 8、20 格)與開闊地(到處都是 0)各建一次；搜尋的節點時間取繞過一道長牆的路(只走不挖，不建場)。
	 */
	@Test
	void buildCostPerCellComparedWithASearchNode() {
		Goal[] goals = {new Goal.Beside(0, -8, 0), new Goal.Beside(20, -20, 0), new Goal.Block(60, 1, 20)};
		for (int warm = 0; warm < 3; warm++) {
			for (Goal goal : goals) {
				DigField f = DigField.prepare(new SyntheticGrid().ground(0, -64), goal, PathRules.FREE);
				assertNotNull(f);
				f.build();
			}
		}
		for (Goal goal : goals) {
			DigField f = DigField.prepare(new SyntheticGrid().ground(0, -64), goal, PathRules.FREE);
			assertNotNull(f);
			long t0 = System.nanoTime();
			f.build();
			long ns = System.nanoTime() - t0;
			System.out.printf(Locale.ROOT, "[dig-field-cost] goal=%s settled=%d work=%d charged_nodes=%d build=%.2fms ns_per_cell=%.0f floor=%.0f%n",
				Goal.describe(goal), f.settledCells(), f.work(), f.chargedNodes(), ns / 1e6, (double) ns / f.work(), f.floor());
		}
		SearchConfig cfg = SearchConfig.defaults();
		Supplier<SyntheticGrid> wall = () -> {
			SyntheticGrid g = new SyntheticGrid().ground(0, 0);
			g.fill(4, 1, -150, 4, 3, 150, STONE);
			g.fill(4, 1, 60, 4, 2, 60, Cell.AIR);
			return g;
		};
		Goal behind = new Goal.Block(7, 1, 0);
		for (int warm = 0; warm < 3; warm++) {
			Pathfinder.find(wall.get(), 0, 1, 0, behind, PathRules.FREE.walkOnly(), 0, cfg);
		}
		long t0 = System.nanoTime();
		SearchResult r = Pathfinder.find(wall.get(), 0, 1, 0, behind, PathRules.FREE.walkOnly(), 0, cfg);
		long ns = System.nanoTime() - t0;
		System.out.printf(Locale.ROOT, "[dig-field-cost] search nodes=%d time=%.2fms ns_per_node=%.0f%n",
			r.stats().expandedNodes(), ns / 1e6, (double) ns / Math.max(1, r.stats().expandedNodes()));
	}
}
