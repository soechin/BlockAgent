package blockagent.core.nav;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 開路不能把原本走得通的地方切斷。不分洞穴、礦道或誰挖的，只看「站得住的位置」與只用走的連不連得起來。
 * <p>
 * 看的是整條計畫開完的世界，不是施工中的世界：把計畫每一步的挖放全部疊上去，找出碰到站位的改動
 * (放方塊進動工前站得住的位置的腳或頭、或挖掉它的地板)。範圍 B 是這些改動格各自外擴水平 {@link #REACH} 欄、上下 {@link #REACH} 格的聯集。
 * 保護的是「穿越」：只看範圍<b>邊界上</b>的站位(只用走的一步走得到範圍外的站位，人從外面走進、走出這塊區域的地方)。
 * 動工前在範圍裡互相走得到、開完也都還站得住的邊界站位，開完要仍互相走得到；開完找繞路的範圍是 B 再外擴 {@link #DETOUR} 格。
 * 完全在範圍內部、碰不到邊界的一小塊(孤立的小平台、凹洞)被切掉不算切斷：原本就沒有人從那裡穿過去。
 * 新路同高接上既有通道、在路上走得過去，都算連通；施工中途暫時挖出的坑、後面幾步才接回去的，不算切斷。
 * 新路自己挖開的空間在動工前不是站位，不算要保護的通道。
 * 「走得到」照導航只用走的展開({@link PathRules#walkOnly}：平走、斜走、上下一格，不帶開路補路邊)，只留上下不超過一格、落在範圍裡的一步；
 * 互相走得到是同一個強連通分量。
 * <p>
 * 切斷了怎麼辦由 {@link RoadPlanner} 決定(把牽涉的改動格列為不准動、重排)。
 */
public final class PassageGuard {
	/**
	 * 範圍離被改動的格子幾格(設計取捨：繞過一格只要偏一欄，開路一步的挖放離落腳那欄不超過一欄(見 {@code RoadPlanner.OVERLAY_STEPS})，
	 * 各留 2 格夠繞過一步的改動；超出範圍才繞得過去就當成切斷，偏保守，代價是路改走別的高度或停下)。
	 */
	static final int REACH = 2;

	/**
	 * 開完找繞路時，範圍再外擴幾格(水平與上下)：「繞一下」是在改動處旁邊多偏兩欄就過得去；坡一欄升一格時，
	 * 多偏兩欄高度也多變兩格，所以上下也外擴 2 格。動工前的連通仍只看 {@link #REACH} 的範圍。
	 */
	static final int DETOUR = 2;

	/** 停下原因明細裡的規則：這一步會切斷原本走得通的地方。 */
	static final String RULE = "would cut off an existing passage (walkable spots nearby that could reach each other on foot no longer could)";

	private PassageGuard() {
	}

	/**
	 * 一處切斷：動工前互相走得到的一群站位，開完分成了幾塊。{@code cells} 是夾在兩塊之間的改動格({@link Goal#key}：外擴 {@link #REACH} 的範圍裡
	 * 碰得到兩塊以上)；{@code step} 是這些格子所屬最前面的那一步，{@code cell} 是那一步裡的第一格 {x, y, z}；{@code box} 是這些格子的外框外擴 {@link #REACH}。
	 * {@code apart} 是回報給 AI 的那一對被切開的站位與做到切開的改動(見 {@link Apart})。
	 */
	record Cut(int step, int[] cell, Set<Long> cells, Box box, Apart apart) {
		/** 範圍水平外擴 {@code d} 欄後含 (x, z) 那一欄。 */
		boolean near(int x, int z, int d) {
			return x >= box.x0() - d && x <= box.x1() + d && z >= box.z0() - d && z <= box.z1() + d;
		}
	}

	/**
	 * 計畫 {@code steps} 開完之後切斷了哪些地方；沒有回空清單。
	 *
	 * @param world 動工前的世界(排路讀的世界)：站位與原本的連通照它認
	 */
	static List<Cut> check(NavGrid world, List<PathStep> steps, PathRules rules, SearchConfig config) {
		OverlayGrid done = new OverlayGrid(world);
		for (PathStep st : steps) done.apply(st);
		// 碰到站位的改動格(格子 → 第一個動它的步)、範圍 B 與繞路範圍(B 外擴 DETOUR)
		Map<Long, Integer> touched = new LinkedHashMap<>();
		Map<Long, int[]> where = new HashMap<>();
		Set<Long> region = new HashSet<>();
		Set<Long> wide = new HashSet<>();
		for (int k = 0; k < steps.size(); k++) {
			for (PathStep.BlockChange ch : steps.get(k).changes()) {
				long key = Goal.key(ch.x(), ch.y(), ch.z());
				if (touched.containsKey(key) || !touchesStand(world, ch)) continue;
				touched.put(key, k);
				where.put(key, new int[] {ch.x(), ch.y(), ch.z()});
				around(ch.x(), ch.y(), ch.z(), REACH, region);
				around(ch.x(), ch.y(), ch.z(), REACH + DETOUR, wide);
			}
		}
		if (touched.isEmpty()) return List.of();
		PathRules walk = rules.walkOnly().builds(false);
		Graph was = new Graph(world, walk, config, region);
		Graph now = new Graph(done, walk, config, wide);
		Map<Long, Integer> wasPart = was.components(), nowPart = now.components();
		// 動工前同一群(強連通分量)裡的邊界站位，開完還站得住的各在哪一塊
		Map<Integer, Set<Integer>> pieces = new HashMap<>();
		for (long k : was.boundary) {
			Integer piece = nowPart.get(k);
			if (piece != null) pieces.computeIfAbsent(wasPart.get(k), c -> new HashSet<>()).add(piece);
		}
		List<Cut> cuts = new ArrayList<>();
		for (Map.Entry<Integer, Set<Integer>> broken : pieces.entrySet()) {
			Set<Integer> ends = broken.getValue();
			if (ends.size() < 2) continue;
			int group = broken.getKey();
			// 夾在兩塊之間的改動格：外擴 REACH 裡碰得到這一群、開完屬於邊界站位所在的兩塊以上；一格都沒有(整段被填掉)時改用碰得到這一群的
			Set<Long> between = new LinkedHashSet<>(), near = new LinkedHashSet<>();
			for (Map.Entry<Long, int[]> t : where.entrySet()) {
				int[] c = t.getValue();
				Set<Integer> seen = new HashSet<>();
				boolean any = false;
				for (int x = c[0] - REACH; x <= c[0] + REACH; x++) {
					for (int y = c[1] - REACH; y <= c[1] + REACH; y++) {
						for (int z = c[2] - REACH; z <= c[2] + REACH; z++) {
							long k = Goal.key(x, y, z);
							Integer g = wasPart.get(k);
							if (g == null || g != group) continue;
							any = true;
							Integer piece = nowPart.get(k);
							if (piece != null && ends.contains(piece)) seen.add(piece);
						}
					}
				}
				if (seen.size() >= 2) between.add(t.getKey());
				if (any) near.add(t.getKey());
			}
			Set<Long> cells = between.isEmpty() ? near : between;
			if (cells.isEmpty()) continue;
			int first = Integer.MAX_VALUE;
			int[] cell = null;
			int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE;
			int x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
			for (long k : cells) {
				int[] c = where.get(k);
				if (touched.get(k) < first) {
					first = touched.get(k);
					cell = c;
				}
				x0 = Math.min(x0, c[0]);
				y0 = Math.min(y0, c[1]);
				z0 = Math.min(z0, c[2]);
				x1 = Math.max(x1, c[0]);
				y1 = Math.max(y1, c[1]);
				z1 = Math.max(z1, c[2]);
			}
			int[][] pair = nearestPair(was.boundary, wasPart, nowPart, group, cell);
			Box box = new Box(x0 - REACH, y0 - REACH, z0 - REACH, x1 + REACH, y1 + REACH, z1 + REACH);
			Apart apart = reported(world, steps, rules, config, pair, cells, box);
			cuts.add(new Cut(first, cell, cells, box, apart));
		}
		return cuts;
	}

	/**
	 * 回報給 AI 的那一對站位與改動({@link Apart})：改動先只取夾在兩塊之間的那幾格({@code cells})；只改那幾格還切不開這一對時
	 * (要連旁邊的改動一起才切開)，改取這一帶(外框 {@code box} 再外擴 {@link #DETOUR})計畫裡的改動，再不行取整個計畫的改動
	 * (和 {@link #check} 的判斷相同，一定成立)。多取進來的改動逐一試著拿掉，拿掉仍切得開就不列，只留切開這一對少不了的；
	 * {@code cells} 一律列出(停下原因裡擋住的那一格是其中之一)。
	 */
	private static Apart reported(NavGrid world, List<PathStep> steps, PathRules rules, SearchConfig config, int[][] pair, Set<Long> cells, Box box) {
		Apart only = new Apart(pair[0], pair[1], lastChanges(steps, cells::contains));
		if (only.holds(world, rules, config)) return only;
		Apart wider = new Apart(pair[0], pair[1], lastChanges(steps, k -> {
			int[] c = unpack(k);
			return c[0] >= box.x0() - DETOUR && c[0] <= box.x1() + DETOUR && c[1] >= box.y0() - DETOUR && c[1] <= box.y1() + DETOUR
				&& c[2] >= box.z0() - DETOUR && c[2] <= box.z1() + DETOUR;
		}));
		if (!wider.holds(world, rules, config)) wider = new Apart(pair[0], pair[1], lastChanges(steps, k -> true));
		List<PathStep.BlockChange> kept = new ArrayList<>(wider.changes());
		for (int i = kept.size() - 1; i >= 0; i--) {
			PathStep.BlockChange ch = kept.get(i);
			if (cells.contains(Goal.key(ch.x(), ch.y(), ch.z()))) continue;
			List<PathStep.BlockChange> without = new ArrayList<>(kept);
			without.remove(i);
			if (new Apart(pair[0], pair[1], without).holds(world, rules, config)) kept = without;
		}
		return new Apart(pair[0], pair[1], kept);
	}

	/** 計畫裡動到 {@code wanted} 格子的改動，每一格只留最後一次(照計畫的先後)。 */
	private static List<PathStep.BlockChange> lastChanges(List<PathStep> steps, java.util.function.LongPredicate wanted) {
		Map<Long, PathStep.BlockChange> last = new LinkedHashMap<>();
		for (PathStep st : steps) {
			for (PathStep.BlockChange ch : st.changes()) {
				long k = Goal.key(ch.x(), ch.y(), ch.z());
				if (!wanted.test(k)) continue;
				last.remove(k);
				last.put(k, ch);
			}
		}
		return new ArrayList<>(last.values());
	}

	/**
	 * 一處切斷，照回報的寫法：腳在 {@code a} 與 {@code b} 的兩個站位 {x, y, z}，現在只用走的互相走得到，做了 {@code changes} 之後走不到。
	 * 寫進停下原因({@link #toString})、從停下原因讀回來({@link #find})、在世界上重新判斷一次({@link #holds})都是這一份，
	 * 遊戲測試核對停下原因也用它。
	 */
	public record Apart(int[] a, int[] b, List<PathStep.BlockChange> changes) {
		private static final Pattern TEXT = Pattern.compile(
			"\\[walkable spots cut apart: feet at (-?\\d+),(-?\\d+),(-?\\d+) and (-?\\d+),(-?\\d+),(-?\\d+); by ([^\\]]+)\\]");
		private static final Pattern CHANGE = Pattern.compile("(place|dig) (-?\\d+),(-?\\d+),(-?\\d+)");

		/** 停下原因裡的寫法，例：{@code [walkable spots cut apart: feet at 186,59,-24 and 190,59,-20; by place 188,60,-22, place 189,60,-22]}。 */
		@Override
		public String toString() {
			StringBuilder by = new StringBuilder();
			for (PathStep.BlockChange ch : changes) {
				if (!by.isEmpty()) by.append(", ");
				by.append(ch.kind() == PathStep.BlockChange.ChangeKind.PLACE ? "place " : "dig ").append(ch.x()).append(',').append(ch.y()).append(',')
					.append(ch.z());
			}
			return "[walkable spots cut apart: feet at " + a[0] + "," + a[1] + "," + a[2] + " and " + b[0] + "," + b[1] + "," + b[2] + "; by " + by + "]";
		}

		/** 從停下原因讀出第一處切斷；沒有回 null。 */
		public static Apart find(String reason) {
			Matcher m = TEXT.matcher(reason);
			if (!m.find()) return null;
			List<PathStep.BlockChange> changes = new ArrayList<>();
			Matcher c = CHANGE.matcher(m.group(7));
			while (c.find()) {
				int x = Integer.parseInt(c.group(2)), y = Integer.parseInt(c.group(3)), z = Integer.parseInt(c.group(4));
				changes.add("place".equals(c.group(1)) ? PathStep.BlockChange.placeBlock(x, y, z, x, y - 1, z) : PathStep.BlockChange.breakBlock(x, y, z));
			}
			int[] a = {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))};
			int[] b = {Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)), Integer.parseInt(m.group(6))};
			return new Apart(a, b, changes);
		}

		/**
		 * 在 {@code world} 上照 {@link #check} 同一個判斷再看一次：範圍是這些改動裡碰到站位的格子各自外擴 {@link #REACH}(改完找繞路外擴
		 * {@link #REACH} + {@link #DETOUR})，{@code a}、{@code b} 動工前在範圍裡互相走得到，做完這些改動之後都還站得住、互相走不到。
		 */
		public boolean holds(NavGrid world, PathRules rules, SearchConfig config) {
			OverlayGrid done = new OverlayGrid(world);
			done.apply(new PathStep(MoveKind.WALK, a[0], a[1], a[2], a[0], a[1], a[2], changes, 0, 0, 0, false, false));
			Set<Long> region = new HashSet<>();
			Set<Long> wide = new HashSet<>();
			for (PathStep.BlockChange ch : changes) {
				if (!touchesStand(world, ch)) continue;
				around(ch.x(), ch.y(), ch.z(), REACH, region);
				around(ch.x(), ch.y(), ch.z(), REACH + DETOUR, wide);
			}
			PathRules walk = rules.walkOnly().builds(false);
			Map<Long, Integer> was = new Graph(world, walk, config, region).components();
			Map<Long, Integer> now = new Graph(done, walk, config, wide).components();
			long ka = Goal.key(a[0], a[1], a[2]), kb = Goal.key(b[0], b[1], b[2]);
			Integer wa = was.get(ka), wb = was.get(kb), na = now.get(ka), nb = now.get(kb);
			return wa != null && wa.equals(wb) && na != null && nb != null && !na.equals(nb);
		}
	}

	/**
	 * 動工前在第 {@code group} 群、開完分屬兩塊的邊界站位裡，離 {@code cell} 最近的一對：每一塊取離 {@code cell} 最近的那個站位，
	 * 再取其中最近的兩塊。
	 */
	private static int[][] nearestPair(Set<Long> boundary, Map<Long, Integer> wasPart, Map<Long, Integer> nowPart, int group, int[] cell) {
		Map<Integer, Long> best = new HashMap<>();
		for (long k : boundary) {
			Integer piece = nowPart.get(k);
			if (piece == null || wasPart.get(k) != group) continue;
			Long cur = best.get(piece);
			if (cur == null || distance(k, cell) < distance(cur, cell) || distance(k, cell) == distance(cur, cell) && k < cur) best.put(piece, k);
		}
		List<Long> ends = new ArrayList<>(best.values());
		ends.sort((p, q) -> distance(p, cell) != distance(q, cell) ? Integer.compare(distance(p, cell), distance(q, cell)) : Long.compare(p, q));
		return new int[][] {unpack(ends.get(0)), unpack(ends.get(1))};
	}

	/** 兩格的距離(三個方向的差取最大)。 */
	private static int distance(long k, int[] c) {
		int[] p = unpack(k);
		return Math.max(Math.abs(p[0] - c[0]), Math.max(Math.abs(p[1] - c[1]), Math.abs(p[2] - c[2])));
	}

	/** {@link Goal#key} 還原成 {x, y, z}。 */
	static int[] unpack(long k) {
		return new int[] {(int) (k >> 38), (int) (k << 52 >> 52), (int) (k << 26 >> 38)};
	}

	/** 把 (x, y, z) 外擴 {@code r} 格的方塊加進 {@code into}。 */
	private static void around(int cx, int cy, int cz, int r, Set<Long> into) {
		for (int x = cx - r; x <= cx + r; x++) {
			for (int y = cy - r; y <= cy + r; y++) {
				for (int z = cz - r; z <= cz + r; z++) into.add(Goal.key(x, y, z));
			}
		}
	}

	/** 這個改動碰到動工前站得住的位置：放進它的腳或頭那一格，或挖掉它的地板。 */
	private static boolean touchesStand(NavGrid world, PathStep.BlockChange ch) {
		int x = ch.x(), y = ch.y(), z = ch.z();
		if (ch.kind() == PathStep.BlockChange.ChangeKind.PLACE) return stands(world, x, y, z) || stands(world, x, y - 1, z);
		return stands(world, x, y + 1, z) || world.cell(x, y, z).lowFloor() && stands(world, x, y, z);
	}

	private static boolean stands(NavGrid grid, int x, int y, int z) {
		return !Double.isNaN(ActionRules.standSurfaceY(grid, x, y, z));
	}

	/** 檢查範圍(含兩端)。 */
	record Box(int x0, int y0, int z0, int x1, int y1, int z1) {
	}

	/** 範圍裡的站位與只用走的一步(上下不超過一格、終點也在範圍裡的站位)。 */
	private static final class Graph {
		private final Map<Long, List<Long>> next = new HashMap<>();
		/** 邊界站位：只用走的一步走得到範圍外的站位(人從外面走進、走出這塊區域的地方)。 */
		private final Set<Long> boundary = new HashSet<>();

		Graph(NavGrid grid, PathRules walk, SearchConfig config, Set<Long> region) {
			Map<Long, int[]> pos = new HashMap<>();
			for (long k : region) {
				int x = (int) (k >> 38), z = (int) (k << 26 >> 38), y = (int) (k << 52 >> 52);
				if (!stands(grid, x, y, z)) continue;
				next.put(k, new ArrayList<>());
				pos.put(k, new int[] {x, y, z});
			}
			List<PathStep> out = new ArrayList<>();
			for (Map.Entry<Long, List<Long>> e : next.entrySet()) {
				int[] p = pos.get(e.getKey());
				out.clear();
				ActionRules.expand(grid, walk, config, p[0], p[1], p[2], 0, 0, false, false, config.enabledDrivers(), new ActionRules.Rejections(), out);
				for (PathStep s : out) {
					if (Math.abs(s.toY() - p[1]) > 1) continue;
					long to = Goal.key(s.toX(), s.toY(), s.toZ());
					if (next.containsKey(to)) e.getValue().add(to);
					else if (!region.contains(to) && stands(grid, s.toX(), s.toY(), s.toZ())) boundary.add(e.getKey());
				}
			}
		}

		/** 每個站位屬於哪個強連通分量(互相走得到的同一個編號)。 */
		Map<Long, Integer> components() {
			Map<Long, List<Long>> back = new HashMap<>();
			for (long k : next.keySet()) back.put(k, new ArrayList<>());
			for (Map.Entry<Long, List<Long>> e : next.entrySet()) {
				for (long to : e.getValue()) back.get(to).add(e.getKey());
			}
			// 第一趟：照完成的先後排(不用遞迴)
			List<Long> order = new ArrayList<>();
			Set<Long> seen = new HashSet<>();
			for (long root : next.keySet()) {
				if (!seen.add(root)) continue;
				ArrayDeque<long[]> stack = new ArrayDeque<>();
				stack.push(new long[] {root, 0});
				while (!stack.isEmpty()) {
					long[] top = stack.peek();
					List<Long> out = next.get(top[0]);
					if (top[1] < out.size()) {
						long n = out.get((int) top[1]++);
						if (seen.add(n)) stack.push(new long[] {n, 0});
					} else {
						order.add(top[0]);
						stack.pop();
					}
				}
			}
			// 第二趟：倒著從反向邊收
			Map<Long, Integer> part = new HashMap<>();
			int id = 0;
			for (int i = order.size() - 1; i >= 0; i--) {
				long root = order.get(i);
				if (part.containsKey(root)) continue;
				ArrayDeque<Long> todo = new ArrayDeque<>();
				part.put(root, id);
				todo.add(root);
				while (!todo.isEmpty()) {
					for (long n : back.get(todo.poll())) {
						if (part.putIfAbsent(n, id) == null) todo.add(n);
					}
				}
				id++;
			}
			return part;
		}
	}
}
