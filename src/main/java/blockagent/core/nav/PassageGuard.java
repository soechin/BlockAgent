package blockagent.core.nav;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 開路不能把原本走得通的地方切斷。不分洞穴、礦道或誰挖的，只看「站得住的位置」與只用走的連不連得起來。
 * <p>
 * 開路的一步若把方塊放進原本站得住的位置(腳或頭那一格)，或挖掉這種位置的地板，就檢查被改動的格子周圍
 * (水平各 {@link #REACH} 欄、上下各 {@link #REACH} 格)：改動前只用走的互相走得到的站位，改動後在同一範圍內是不是仍互相走得到。
 * 走不到就是切斷了，這一步不走({@link RoadPlanner} 改排別的高度：同高接上、從下面穿過、從上面架過，或停下)。
 * <p>
 * 要保護的是動工前的世界({@code world}，排路時讀的世界)裡站得住的位置；連不連得起來看疊上這條路自己挖放的世界
 * ({@code before}、{@code before} 加上這一步)，所以新路同高接上既有通道形成的路口算連通，新路自己先前挖開的空間不算要保護的通道。
 * 「走得到」照導航只用走的展開({@link PathRules#walkOnly}：平走、斜走、上下一格，不帶開路補路邊)，只留上下不超過一格、落在範圍裡的一步。
 * <p>
 * 抓不到的：路一步步挖出長溝或墊出長牆，慢慢把大空間分成兩半，每一步檢查時都還繞得過去。
 */
final class PassageGuard {
	/**
	 * 檢查範圍離被改動的格子幾格(設計取捨：繞過一格只要偏一欄，開路一步的挖放離落腳那欄不超過一欄(見 {@code RoadPlanner.OVERLAY_STEPS})，
	 * 各留 2 格夠繞過一步的改動；超出範圍才繞得過去就當成切斷，偏保守，代價是路多繞高度或停下)。
	 */
	static final int REACH = 2;

	/** 停下原因明細裡的規則：這一步會切斷原本走得通的地方。 */
	static final String RULE = "would cut off an existing passage (walkable spots nearby that could reach each other on foot no longer could)";

	private PassageGuard() {
	}

	/**
	 * 這一步會不會切斷原本走得通的地方：會就回第一個碰到站位的改動格 {x, y, z}，不會回 null。
	 *
	 * @param world  動工前的世界(排路讀的世界)：站位照它認
	 * @param before 疊上這條路最近幾步挖放的世界(這一步之前)
	 */
	static int[] cut(NavGrid world, NavGrid before, PathRules rules, SearchConfig config, PathStep st) {
		int[] first = null;
		int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE;
		int x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
		for (PathStep.BlockChange ch : st.changes()) {
			if (!touchesStand(world, ch)) continue;
			if (first == null) first = new int[] {ch.x(), ch.y(), ch.z()};
			x0 = Math.min(x0, ch.x());
			y0 = Math.min(y0, ch.y());
			z0 = Math.min(z0, ch.z());
			x1 = Math.max(x1, ch.x());
			y1 = Math.max(y1, ch.y());
			z1 = Math.max(z1, ch.z());
		}
		if (first == null) return null;
		Box box = new Box(x0 - REACH, y0 - REACH, z0 - REACH, x1 + REACH, y1 + REACH, z1 + REACH);
		OverlayGrid after = new OverlayGrid(before);
		after.apply(st);
		PathRules walk = rules.walkOnly().builds(false);
		Graph was = new Graph(before, walk, config, box);
		Graph now = new Graph(after, walk, config, box);
		List<Long> ends = new ArrayList<>();
		for (Map.Entry<Long, int[]> e : was.pos.entrySet()) {
			int[] p = e.getValue();
			if (now.has(e.getKey()) && stands(world, p[0], p[1], p[2])) ends.add(e.getKey());
		}
		Map<Long, Set<Long>> wasReach = new HashMap<>(), nowReach = new HashMap<>();
		for (long a : ends) {
			wasReach.put(a, was.reach(a));
			nowReach.put(a, now.reach(a));
		}
		for (long a : ends) {
			for (long b : ends) {
				if (a >= b) continue;
				boolean wasBoth = wasReach.get(a).contains(b) && wasReach.get(b).contains(a);
				if (wasBoth && !(nowReach.get(a).contains(b) && nowReach.get(b).contains(a))) return first;
			}
		}
		return null;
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
	private record Box(int x0, int y0, int z0, int x1, int y1, int z1) {
		boolean contains(int x, int y, int z) {
			return x >= x0 && x <= x1 && y >= y0 && y <= y1 && z >= z0 && z <= z1;
		}
	}

	/** 範圍裡的站位與只用走的一步(上下不超過一格、終點也在範圍裡的站位)。 */
	private static final class Graph {
		private final Map<Long, List<Long>> next = new HashMap<>();
		private final Map<Long, int[]> pos = new HashMap<>();

		Graph(NavGrid grid, PathRules walk, SearchConfig config, Box box) {
			for (int x = box.x0(); x <= box.x1(); x++) {
				for (int y = box.y0(); y <= box.y1(); y++) {
					for (int z = box.z0(); z <= box.z1(); z++) {
						if (!stands(grid, x, y, z)) continue;
						next.put(Goal.key(x, y, z), new ArrayList<>());
						pos.put(Goal.key(x, y, z), new int[] {x, y, z});
					}
				}
			}
			List<PathStep> out = new ArrayList<>();
			for (Map.Entry<Long, List<Long>> e : next.entrySet()) {
				int[] p = pos.get(e.getKey());
				int x = p[0], y = p[1], z = p[2];
				out.clear();
				ActionRules.expand(grid, walk, config, x, y, z, 0, 0, false, false, config.enabledDrivers(), new ActionRules.Rejections(), out);
				for (PathStep s : out) {
					if (Math.abs(s.toY() - y) > 1 || !box.contains(s.toX(), s.toY(), s.toZ())) continue;
					long to = Goal.key(s.toX(), s.toY(), s.toZ());
					if (next.containsKey(to)) e.getValue().add(to);
				}
			}
		}

		boolean has(long k) {
			return next.containsKey(k);
		}

		/** 從 {@code from} 只用走的到得了的站位(含自己)。 */
		Set<Long> reach(long from) {
			Set<Long> seen = new HashSet<>();
			ArrayDeque<Long> todo = new ArrayDeque<>();
			seen.add(from);
			todo.add(from);
			while (!todo.isEmpty()) {
				for (long n : next.get(todo.poll())) {
					if (seen.add(n)) todo.add(n);
				}
			}
			return seen;
		}
	}
}
