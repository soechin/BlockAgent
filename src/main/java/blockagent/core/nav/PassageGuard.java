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
final class PassageGuard {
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
	 */
	record Cut(int step, int[] cell, Set<Long> cells, Box box) {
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
			cuts.add(new Cut(first, cell, cells, new Box(x0 - REACH, y0 - REACH, z0 - REACH, x1 + REACH, y1 + REACH, z1 + REACH)));
		}
		return cuts;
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
