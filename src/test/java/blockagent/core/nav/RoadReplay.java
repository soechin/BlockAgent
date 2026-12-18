package blockagent.core.nav;

import java.util.ArrayList;
import java.util.List;

/**
 * 在存下來的地形上離線照 make_path 的做法開一條路：一段一段照 {@link RoadLegs} 定目標，搜尋只走得到一部分就從那裡接著算，
 * 一次搜尋算完就把它的挖放套回地形、從終點接著算；走過的地板記成不准挖(同 make_path 交給尋路的任務標的)。
 * <p>
 * 和遊戲的差別：只算路、不走(遊戲裡走完一段才算下一段，途中可能因為地形變了重算)；放下的方塊一律當成實心的填料；
 * 礫石掉落、撿拾、受傷與伺服器回送都沒有。和遊戲一樣，對同一個目標連續 {@link #STALLED_SEARCHES} 次搜尋都沒更靠近就停。
 */
final class RoadReplay {
	/** 搜尋當作身上的填料夠用(同 {@code OwnNav.ROAD_PLANNING_SCAFFOLD})。 */
	static final int PLENTY = 1_000_000;
	/** 一條路最多搜尋幾次(設計取捨：一段 32 格、一千格的路三十多段，每段算到兩三次還有餘裕；超過就是卡住了)。 */
	private static final int MAX_SEARCHES = 200;
	/** 對同一個目標連續幾次搜尋都沒更靠近就停(同遊戲的 {@code OwnNav.ROAD_STALLED_SEGMENTS})。 */
	private static final int STALLED_SEARCHES = 3;
	static final Cell PLACED = Cell.solid(15.0, true, true);
	/** 頭上往上看幾格有沒有會流下來的岩漿(同 {@code ActionRules.LAVA_FALL_LOOKUP})。 */
	private static final int LAVA_LOOKUP = 8;

	private RoadReplay() {
	}

	/** 開出來的路：走過的每一步、挖放的數量、搜尋了幾次、每次展開的節點數。 */
	record Road(SearchResult.Status status, List<PathStep> steps, int breaks, int places, int paves, List<Integer> nodes, int budget,
		List<String> dugFloors) {
		/** 水平長度(斜走算 1 格，和遊戲裡數走過幾欄一樣)。 */
		int columns() {
			int n = 0;
			for (PathStep s : steps) {
				if (s.toX() != s.fromX() || s.toZ() != s.fromZ()) n++;
			}
			return n;
		}

		/** 往上走的步數(上台階、墊高)。 */
		int ups() {
			return (int) steps.stream().filter(s -> s.toY() > s.fromY()).count();
		}

		/** 往下走的步數(下台階、往下挖、跳下)。 */
		int downs() {
			return (int) steps.stream().filter(s -> s.toY() < s.fromY()).count();
		}

		/**
		 * 開完之後轉彎的次數 {垂直轉彎, 岩石裡的垂直轉彎, 45 度轉彎}：相鄰兩個有水平移動的步，方向夾 90 度(含以上)或 45 度。
		 * 岩石裡的是兩步都有挖、而且規則不放行(轉彎內側的另一個轉角不是空的，也沒有岩漿、水或挖不動的方塊，見 {@link #cornerExempt}；
		 * 開路的規格：必須是 0)；沒給地形時不算這一項。
		 */
		int[] turns(CapturedTerrain g) {
			int[] n = new int[3];
			PathStep prev = null;
			for (PathStep s : steps) {
				if (s.toX() == s.fromX() && s.toZ() == s.fromZ()) continue;
				if (prev != null) {
					int ax = Integer.signum(prev.toX() - prev.fromX()), az = Integer.signum(prev.toZ() - prev.fromZ());
					int bx = Integer.signum(s.toX() - s.fromX()), bz = Integer.signum(s.toZ() - s.fromZ());
					if (ax != bx || az != bz) {
						if (ax * bx + az * bz > 0) {
							n[2]++;
						} else {
							n[0]++;
							if (g != null && prev.breakCount() > 0 && s.breakCount() > 0 && !cornerExempt(g, prev, bx, bz, s.toY())) n[1]++;
						}
					}
				}
				prev = s;
			}
			return n;
		}

		/**
		 * 轉彎內側的另一個轉角(上一步的起點往這一步的方向一格，從兩步較低的腳到較高的頭)照規則放行：都是空的，或有一格是岩漿、水、
		 * 挖不動的方塊(同 {@code Pathfinder} 的 {@code zigzagInRock})。
		 */
		private static boolean cornerExempt(CapturedTerrain g, PathStep prev, int bx, int bz, int toY) {
			int x = prev.fromX() + bx, z = prev.fromZ() + bz;
			boolean open = true;
			for (int y = Math.min(prev.fromY(), toY); y <= Math.max(prev.fromY(), toY) + 1; y++) {
				Cell c = g.cell(x, y, z);
				if (!c.isKnown() || c.isLava() || c.isWater()) return true;
				if (!c.passable() && (!c.breakable() || !g.canBreak(x, y, z))) return true;
				open &= c.passable();
			}
			return open;
		}

		/**
		 * 開完之後，挖出來的階梯裡頭上不到 4 格的(開路的規格：每一階比剛好過得去多留一格)：往下挖是下一階那一欄，往上挖是起點那一欄。
		 */
		List<String> lowStairs(CapturedTerrain g) {
			List<String> out = new ArrayList<>();
			for (PathStep s : steps) {
				if (s.kind() != MoveKind.DIG_ASCEND && s.kind() != MoveKind.DIG_DESCEND) continue;
				boolean down = s.kind() == MoveKind.DIG_DESCEND;
				int x = down ? s.toX() : s.fromX(), y = down ? s.toY() : s.fromY(), z = down ? s.toZ() : s.fromZ();
				for (int h = 0; h < 4; h++) {
					if (!g.cell(x, y + h, z).passable()) {
						out.add(s.kind() + ">" + x + "," + y + "," + z + " headroom=" + h);
						break;
					}
				}
			}
			return out;
		}

		/**
		 * 開完之後，斜著走的那幾步兩個轉角腳下是會傷人的方塊(岩漿塊)的：身體寬 0.6 格，斜走時掃過轉角，原版把轉角腳下當成踩著的方塊。
		 * 照規則應該是空的。
		 */
		List<String> hotCorners(CapturedTerrain g) {
			List<String> out = new ArrayList<>();
			for (PathStep s : steps) {
				int dx = s.toX() - s.fromX(), dz = s.toZ() - s.fromZ();
				if (dx == 0 || dz == 0) continue;
				int fy = Math.min(s.fromY(), s.toY()) - 1;
				for (int[] c : new int[][] {{s.fromX() + dx, s.fromZ()}, {s.fromX(), s.fromZ() + dz}}) {
					Cell floor = g.cell(c[0], fy, c[1]);
					if (floor.isHarmful() || floor.isLava()) out.add(s.kind() + ">" + c[0] + "," + fy + "," + c[1]);
				}
			}
			return out;
		}

		/**
		 * 開完之後，路上站過的格子裡，頭上一格往上一路是空的、幾格內碰到岩漿的欄(人站的那一欄與周圍八欄)：岩漿會流下來燒到人。
		 * 照規則應該是空的。
		 */
		List<String> lavaOverhead(CapturedTerrain g) {
			List<String> out = new ArrayList<>();
			for (PathStep s : steps) {
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						for (int y = s.toY() + 2; y < s.toY() + 2 + LAVA_LOOKUP; y++) {
							Cell c = g.cell(s.toX() + dx, y, s.toZ() + dz);
							if (c.isLava()) out.add(s.kind() + ">" + s.toX() + "," + s.toY() + "," + s.toZ() + " lava@" + (s.toX() + dx) + "," + y + "," + (s.toZ() + dz));
							if (c.isLava() || !c.isKnown() || !c.passable() || c.isWater()) break;
						}
					}
				}
			}
			return out;
		}

		/** 用完額度的搜尋次數。 */
		int exhausted() {
			return (int) nodes.stream().filter(n -> n >= budget).count();
		}

		/**
		 * 開完之後，路上站過的格子裡四邊(路面那一層)還有會出事的邊的({@link ActionRules#dangerousEdge})：照規則應該是空的。
		 * 落腳那一格不是實心地板的(水裡、梯子)不看。
		 */
		List<String> exposed(CapturedTerrain g) {
			List<String> out = new ArrayList<>();
			for (PathStep s : steps) {
				int fy = s.toY() - 1;
				if (!g.cell(s.toX(), fy, s.toZ()).solidSupport()) continue;
				for (int[] d : ActionRules.CARDINALS) {
					if (ActionRules.dangerousEdge(g, g.rules, s.toX() + d[0], fy, s.toZ() + d[1])) {
						out.add(s.kind() + ">" + s.toX() + "," + s.toY() + "," + s.toZ() + " side " + (s.toX() + d[0]) + "," + fy + "," + (s.toZ() + d[1]));
					}
				}
			}
			return out;
		}

		/** 放下的方塊裡，當作落腳面的(放在某一步落腳那格的正下方)；其餘是補在路兩側的。 */
		int floors() {
			java.util.Set<Long> feet = new java.util.HashSet<>();
			for (PathStep s : steps) feet.add(Goal.key(s.toX(), s.toY() - 1, s.toZ()));
			int n = 0;
			for (PathStep s : steps) {
				for (PathStep.BlockChange c : s.changes()) {
					if (c.kind() == PathStep.BlockChange.ChangeKind.PLACE && feet.contains(Goal.key(c.x(), c.y(), c.z()))) n++;
				}
			}
			return n;
		}

		/**
		 * 開完之後的懸空段(連續站過的格子，落腳面底下是空的)：每段照順序列出寬度變化，3 是四邊都是路面、1 是有一邊空著。
		 * 例如 {@code 3,1,3} 是 3 格寬中間夾一段 1 格寬。
		 */
		List<String> suspendedWidths(CapturedTerrain g) {
			List<String> out = new ArrayList<>();
			List<Integer> run = new ArrayList<>();
			for (PathStep s : steps) {
				int fy = s.toY() - 1;
				boolean suspended = g.cell(s.toX(), fy, s.toZ()).solidSupport() && g.cell(s.toX(), fy - 1, s.toZ()).passable();
				if (!suspended) {
					if (!run.isEmpty()) out.add(run.toString());
					run.clear();
					continue;
				}
				boolean wide = true;
				for (int[] d : ActionRules.CARDINALS) {
					if (g.cell(s.toX() + d[0], fy, s.toZ() + d[1]).passable()) wide = false;
				}
				int w = wide ? 3 : 1;
				if (run.isEmpty() || run.getLast() != w) run.add(w);
			}
			if (!run.isEmpty()) out.add(run.toString());
			return out;
		}

		/** 懸空段裡有 1 格寬夾在兩段 3 格寬中間的。 */
		static boolean sandwiched(String widths) {
			return widths.contains("3, 1, 3");
		}

		PathStep last() {
			return steps.isEmpty() ? null : steps.getLast();
		}

		@Override
		public String toString() {
			int max = nodes.stream().mapToInt(Integer::intValue).max().orElse(0);
			long avg = Math.round(nodes.stream().mapToInt(Integer::intValue).average().orElse(0));
			return status + " columns=" + columns() + " dug=" + breaks + " placed=" + places + " floors=" + floors() + " pave_steps=" + paves + " ups=" + ups() + " downs=" + downs() + " right_turns=" + turns(null)[0] + " diagonal_turns=" + turns(null)[2] + " searches=" + nodes.size()
				+ " dug_floors=" + dugFloors.size() + " exhausted=" + exhausted() + " nodes_avg=" + avg + " nodes_max=" + max + " nodes=" + nodes + " end=" + (last() == null ? "-" : last().toX() + "," + last().toY()
				+ "," + last().toZ());
		}
	}

	/** 照 make_path 一段一段開。 */
	static Road open(CapturedTerrain g, int[] from, int[] to) {
		return open(g, from, to, true);
	}

	/**
	 * @param keepFloors 走過的地板記成不准挖；false 是不記的對照(一次搜尋只認得自己這段路上的地板)
	 */
	static Road open(CapturedTerrain g, int[] from, int[] to, boolean keepFloors) {
		Goal destination = new Goal.Block(to[0], to[1], to[2]);
		SearchConfig config = SearchConfig.defaults();
		config = config.withBudget(SearchConfig.ROAD_TOTAL_BUDGET, config.perTickNodeQuota()).withPartial(true, config.allowBoundaryPartial());
		int x = from[0], y = from[1], z = from[2];
		List<PathStep> all = new ArrayList<>();
		List<Integer> nodes = new ArrayList<>();
		int breaks = 0, places = 0, paves = 0;
		g.kept.clear();
		java.util.Set<Long> walked = new java.util.HashSet<>();
		List<String> dugFloors = new ArrayList<>();
		walked.add(Goal.key(x, y - 1, z));
		if (keepFloors) g.kept.add(Goal.key(x, y - 1, z));
		SearchResult.Status status = SearchResult.Status.PARTIAL;
		Goal lastGoal = null;
		double best = Double.MAX_VALUE;
		int stalled = 0;
		while (nodes.size() < MAX_SEARCHES) {
			Goal goal = RoadLegs.next(from[0], from[2], to[0], to[1], to[2], destination, x, y, z);
			SearchConfig legConfig = all.isEmpty() ? config : config.withArrival(SearchConfig.Arrival.of(all.getLast()));
			SearchResult leg = RouteSearch.find(g, x, y, z, goal, g.rules, PLENTY, legConfig);
			nodes.add(leg.stats().expandedNodes());
			for (PathStep step : leg.steps()) {
				all.add(step);
				if (step.kind() == MoveKind.PAVE) paves++;
				for (PathStep.BlockChange c : step.changes()) {
					boolean place = c.kind() == PathStep.BlockChange.ChangeKind.PLACE;
					if (!place && walked.contains(Goal.key(c.x(), c.y(), c.z()))) dugFloors.add(c.x() + "," + c.y() + "," + c.z());
					g.edits.put(Goal.key(c.x(), c.y(), c.z()), place ? PLACED : Cell.AIR);
					if (place) places++;
					else breaks++;
				}
				long floor = Goal.key(step.toX(), step.toY() - 1, step.toZ());
				walked.add(floor);
				if (keepFloors) g.kept.add(floor);
			}
			if (!leg.steps().isEmpty()) {
				PathStep end = leg.steps().getLast();
				x = end.toX();
				y = end.toY();
				z = end.toZ();
			}
			if (destination.reached(x, y, z)) {
				status = SearchResult.Status.REACHED;
				break;
			}
			double dist = goal.distance(x, y, z);
			if (goal.equals(lastGoal) && dist >= best) {
				stalled++;
			} else {
				stalled = 0;
				best = dist;
			}
			best = Math.min(best, dist);
			lastGoal = goal;
			boolean goesOn = stalled < STALLED_SEARCHES && (leg.status() == SearchResult.Status.REACHED || leg.status() == SearchResult.Status.PARTIAL);
			if (!goesOn || leg.steps().isEmpty()) {
				status = leg.status() == SearchResult.Status.REACHED ? SearchResult.Status.PARTIAL : leg.status();
				break;
			}
		}
		return new Road(status, all, breaks, places, paves, nodes, config.totalNodeBudget(), dugFloors);
	}
}
