package blockagent.core.nav;

import java.util.ArrayList;
import java.util.List;

/**
 * 在存下來的地形上離線照 make_path 的做法開一條路：沿起點到目的地的直線排路({@link RoadPlanner}，和遊戲同一個入口 {@link RouteSearch})，
 * 排到一部分(排到看不到的地方只留前 {@link RoadPlanner#KEEP} 欄、擋住)就把挖放套回地形、從終點接著排，直到開到或停下。
 * <p>
 * 這次自己放下的方塊和遊戲一樣同一次開路准挖、走過的地板不准挖({@link CapturedTerrain#clearing}、{@link CapturedTerrain#kept})。
 * <p>
 * 和遊戲的差別：只算路、不走(遊戲裡走完排好的路才接著排，途中可能因為地形變了重排)；放下的方塊一律當成實心的填料；
 * 礫石掉落、撿拾、受傷與伺服器回送都沒有。
 */
final class RoadReplay {
	/** 身上的填料(排路本身當作用不完，這個數只是傳給同一個入口)。 */
	static final int PLENTY = 1_000_000;
	/**
	 * 一條路除了每次只留 {@link RoadPlanner#KEEP} 欄而分的次數，最多再排幾次(設計取捨：擋住、切斷通道截短才會多分次；超過就是卡住了)。
	 */
	private static final int EXTRA_PLANS = 50;
	static final Cell PLACED = Cell.solid(15.0, true, true);
	/** 頭上往上看幾格有沒有會流下來的岩漿(同 {@code ActionRules.LAVA_FALL_LOOKUP})。 */
	private static final int LAVA_LOOKUP = 8;
	/** 停下明細的地形註記裡，標示這一格是這條路自己挖放過的({@link Road#stopDetail})。 */
	static final String ROAD_EDIT = "road-edit";

	private RoadReplay() {
	}

	/**
	 * 開出來的路：走過的每一步、挖放的數量、每次排路看了幾個狀態、排路一共花的毫秒數；停下時的原因({@code stop}，開到是 null)。
	 */
	record Road(SearchResult.Status status, List<PathStep> steps, int breaks, int places, int paves, List<Integer> nodes, long millis,
		String stop, List<String> dugFloors) {
		/** 水平長度：經過直線上幾欄(斜走算 1 格；斜向走不了改走兩步正向、經過轉角的那兩步也算 1 格，見 {@link #corners})。 */
		int columns() {
			int n = 0;
			for (PathStep s : steps) {
				if (s.toX() != s.fromX() || s.toZ() != s.fromZ()) n++;
			}
			return n - corners();
		}

		/**
		 * 斜向走不了、改走兩步正向經過轉角的次數({@code RoadPlanner.viaCorner})：相鄰兩個有水平移動的步都是正向、方向夾 90 度。
		 * 排路只在直線的欄上往前，相鄰兩欄是正向或斜向，兩個正向步夾 90 度只會是經過轉角。
		 */
		int corners() {
			int n = 0;
			PathStep prev = null;
			for (PathStep s : steps) {
				if (s.toX() == s.fromX() && s.toZ() == s.fromZ()) continue;
				boolean pair = prev != null && viaCorner(prev, s);
				if (pair) n++;
				prev = pair ? null : s;
			}
			return n;
		}

		/** 兩步都是正向、方向夾 90 度(經過轉角的兩步)。 */
		private static boolean viaCorner(PathStep prev, PathStep s) {
			int ax = Integer.signum(prev.toX() - prev.fromX()), az = Integer.signum(prev.toZ() - prev.fromZ());
			int bx = Integer.signum(s.toX() - s.fromX()), bz = Integer.signum(s.toZ() - s.fromZ());
			return ax * az == 0 && bx * bz == 0 && ax * bx + az * bz == 0;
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
		 * 垂直轉彎不算經過轉角的兩步(見 {@link #corners})中間那個 90 度。
		 * 岩石裡的垂直轉彎連經過轉角的兩步也算(和遊戲情境 {@code nether_fortress_roads} 的 {@code turns} 同一個判斷)：兩步都有挖、
		 * 而且規則不放行(轉彎內側的另一個轉角不是空的，也沒有岩漿、水或挖不動、不准挖的方塊，見 {@link #cornerExempt})。
		 * 岩石裡斜向一步排得出來(兩個轉角一起挖開，腳下是空的就斜著鋪)，經過轉角只在另一個轉角照規則挖不了時才會發生；
		 * 開路的規格：必須是 0。沒給地形時不算這一項。
		 */
		int[] turns(CapturedTerrain g) {
			if (g == null) return turnCounts(null);
			// 轉角照規則挖不挖得了看擷取的地形本身：這條路自己放的方塊(同一次開路准挖)不算
			java.util.Set<Long> clearing = new java.util.HashSet<>(g.clearing);
			g.clearing.clear();
			try {
				return turnCounts(g);
			} finally {
				g.clearing.addAll(clearing);
			}
		}

		private int[] turnCounts(CapturedTerrain g) {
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
							if (!viaCorner(prev, s)) n[0]++;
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
		 * 挖不動或不准挖的方塊(斜著挖要把它挖開，挖不了只能經過轉角)。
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

		/**
		 * 停下的地方往前那一欄是不是真的被不准挖的方塊整面擋住(不經過 {@link RoadPlanner}，直接看地形)：
		 * 從停下的高度上下一格內、離斜線不超過 {@link RoadPlanner#OFF_SLOPE_LIMIT} 的每個高度，腳或頭那一格都是擷取的地形裡
		 * 不准挖的實心方塊(這條路自己放下的不算)。是就回 null；不是就回哪些高度沒被擋住(停下不能算及格)。
		 * 只看擷取的地形本身准不准挖：開路時記下的走過的地板不算。
		 */
		String notWalled(CapturedTerrain g, int[] from, int[] to) {
			java.util.Set<Long> kept = new java.util.HashSet<>(g.kept);
			g.kept.clear();
			try {
				int x = last() == null ? from[0] : last().toX(), y = last() == null ? from[1] : last().toY(), z = last() == null ? from[2] : last().toZ();
				RoadLine line = new RoadLine(new Goal.Road(from[0], from[1], from[2], to[0], to[1], to[2]));
				int i = line.indexOf(x, z);
				if (i < 0) return "stopped off the line at " + x + "," + y + "," + z;
				if (i + 1 >= line.size()) return "stopped on the destination column at " + x + "," + y + "," + z;
				int nx = line.x(i + 1), nz = line.z(i + 1);
				double base = line.baseY(i + 1);
				List<Integer> open = new ArrayList<>();
				for (int ny = y - 1; ny <= y + 1; ny++) {
					if (Math.abs(ny - base) > RoadPlanner.OFF_SLOPE_LIMIT) continue;
					if (!protectedSolid(g, nx, ny, nz) && !protectedSolid(g, nx, ny + 1, nz)) open.add(ny);
				}
				return open.isEmpty() ? null : "next column " + nx + "," + nz + " not walled at feet y=" + open;
			} finally {
				g.kept.addAll(kept);
			}
		}

		/**
		 * 停下的那一段照同一個起點重排一次，開著明細({@link RoadPlanner#plan(NavGrid, int, int, int, Goal.Road, PathRules, SearchConfig, List)})：
		 * 排不下去的那一欄每個狀態往下一欄的候選走法各被什麼擋下，一筆一行。開到目的地是空的。
		 */
		List<String> stopDetail(CapturedTerrain g, int[] from, int[] to) {
			List<String> detail = new ArrayList<>();
			if (status == SearchResult.Status.REACHED) return detail;
			int x = last() == null ? from[0] : last().toX(), y = last() == null ? from[1] : last().toY(), z = last() == null ? from[2] : last().toZ();
			Goal.Road road = new Goal.Road(from[0], from[1], from[2], to[0], to[1], to[2]);
			RoadPlanner.plan(g, x, y, z, road, g.rules.padsStart(steps.isEmpty()), SearchConfig.defaults(), detail);
			List<String> out = new ArrayList<>();
			// 明細一行的最後是「at x,y,z = 方塊」：取座標
			for (String d : detail) out.add(d + " [" + describe(g, d.substring(d.lastIndexOf(" at ") + 4).split(" ")[0]) + "]");
			return out;
		}

		/** 明細最後那一格在擷取的地形裡是什麼(實心與否、准不准挖、液體、危險)。 */
		private static String describe(CapturedTerrain g, String xyz) {
			String[] p = xyz.split(",");
			int x = Integer.parseInt(p[0]), y = Integer.parseInt(p[1]), z = Integer.parseInt(p[2]);
			Cell c = g.cell(x, y, z);
			String what = c.passable() ? "open" : c.solidSupport() ? "solid" : "blocking";
			return what + (c.isLava() ? " lava" : c.isWater() ? " water" : "") + (c.isHarmful() ? " harmful" : "") + (g.canBreak(x, y, z) ? " breakable" : " protected")
				+ (g.edits.containsKey(Goal.key(x, y, z)) ? " " + ROAD_EDIT : "");
		}

		private static boolean protectedSolid(CapturedTerrain g, int x, int y, int z) {
			return !g.edits.containsKey(Goal.key(x, y, z)) && !g.cell(x, y, z).passable() && !g.canBreak(x, y, z);
		}

		PathStep last() {
			return steps.isEmpty() ? null : steps.getLast();
		}

		@Override
		public String toString() {
			int max = nodes.stream().mapToInt(Integer::intValue).max().orElse(0);
			long avg = Math.round(nodes.stream().mapToInt(Integer::intValue).average().orElse(0));
			return status + " columns=" + columns() + " dug=" + breaks + " placed=" + places + " floors=" + floors() + " pave_steps=" + paves + " ups=" + ups() + " downs=" + downs() + " right_turns=" + turns(null)[0] + " diagonal_turns=" + turns(null)[2] + " corners=" + corners() + " searches=" + nodes.size()
				+ " dug_floors=" + dugFloors.size() + " ms=" + millis + " nodes_avg=" + avg + " nodes_max=" + max + " nodes=" + nodes + " stop=" + stop + " end=" + (last() == null ? "-" : last().toX() + "," + last().toY()
				+ "," + last().toZ());
		}
	}

	/** 照 make_path 開(走過的地板記成不准挖)。 */
	static Road open(CapturedTerrain g, int[] from, int[] to) {
		return open(g, from, to, true);
	}

	/**
	 * @param keepFloors 走過的地板記成不准挖；false 是不記的對照
	 */
	static Road open(CapturedTerrain g, int[] from, int[] to, boolean keepFloors) {
		Goal.Road road = new Goal.Road(from[0], from[1], from[2], to[0], to[1], to[2]);
		PathRules rules = g.rules.padsStart(true);
		SearchConfig config = SearchConfig.defaults();
		int x = from[0], y = from[1], z = from[2];
		List<PathStep> all = new ArrayList<>();
		List<Integer> nodes = new ArrayList<>();
		int breaks = 0, places = 0, paves = 0;
		g.kept.clear();
		g.clearing.clear();
		java.util.Set<Long> walked = new java.util.HashSet<>();
		List<String> dugFloors = new ArrayList<>();
		walked.add(Goal.key(x, y - 1, z));
		if (keepFloors) g.kept.add(Goal.key(x, y - 1, z));
		SearchResult.Status status = SearchResult.Status.PARTIAL;
		String stop = null;
		long t0 = System.nanoTime();
		int maxPlans = new RoadLine(road).size() / RoadPlanner.KEEP + EXTRA_PLANS;
		while (nodes.size() < maxPlans) {
			SearchResult leg = RouteSearch.find(g, x, y, z, road, rules, PLENTY, config);
			rules = rules.padsStart(false);
			nodes.add(leg.stats().expandedNodes());
			for (PathStep step : leg.steps()) {
				all.add(step);
				if (step.kind() == MoveKind.PAVE) paves++;
				for (PathStep.BlockChange c : step.changes()) {
					boolean place = c.kind() == PathStep.BlockChange.ChangeKind.PLACE;
					if (!place && walked.contains(Goal.key(c.x(), c.y(), c.z()))) dugFloors.add(c.x() + "," + c.y() + "," + c.z());
					long key = Goal.key(c.x(), c.y(), c.z());
					g.edits.put(key, place ? PLACED : Cell.AIR);
					// 和遊戲一樣：這次自己放下的方塊同一次開路准挖(走過的地板另記在 kept，不准挖)
					if (place) g.clearing.add(key);
					else g.clearing.remove(key);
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
			if (road.reached(x, y, z)) {
				status = SearchResult.Status.REACHED;
				break;
			}
			if (leg.status() != SearchResult.Status.PARTIAL || leg.steps().isEmpty()) {
				status = leg.status() == SearchResult.Status.REACHED ? SearchResult.Status.PARTIAL : leg.status();
				stop = leg.phase1StopReason();
				break;
			}
		}
		long millis = (System.nanoTime() - t0) / 1_000_000;
		return new Road(status, all, breaks, places, paves, nodes, millis, stop, dugFloors);
	}
}
