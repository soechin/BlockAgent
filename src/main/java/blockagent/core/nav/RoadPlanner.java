package blockagent.core.nav;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 開路({@code make_path})排路：水平固定在 {@link RoadLine} 的直線上，每一步往前一欄；只決定每一欄的高度與那一步怎麼施工。
 * <p>
 * 狀態是「第幾欄 × 腳的高度」，一欄一欄往前推(動態規劃，不用 A*、不用估計值)。一個狀態往下一欄的走法照開路的規則展開
 * ({@link ActionRules#expand}：擋住的挖掉、沒地的補上、危險邊補成 3 格寬、岩漿堵住、岩漿塊換掉)，只留落在下一欄、
 * 高低差不超過一格、做完走得回去的那幾步({@link #oneWay})。展開時疊上這條路最近幾步的挖放({@link #OVERLAY_STEPS})。價錢是那一步的時間(走、挖、放)
 * 加上離斜線的格數乘 {@link #OFF_SLOPE_TICKS}：坡平均好走，一格高的小丘照樣走上去，不必挖一排。
 * <p>
 * 結果照 {@link SearchResult} 回報：開到目的地是 {@code REACHED}；下一欄沒載入時排到載入範圍為止，回報 {@code PARTIAL}，
 * 走到再接著排；下一欄任何高度都排不出步驟時，排到擋住之前那一欄，回報 {@code PARTIAL}，人站在擋住之前再排一次，
 * 回報 {@code NO_PATH}，{@code phase1StopReason} 寫著停在哪、被什麼擋住(搜尋擋下的次數照 {@link ActionRules.Rejections} 附上)。
 * 不繞路。
 */
public final class RoadPlanner {
	/**
	 * 離斜線一格、往前一欄多算的 tick(實測調校：{@code ManyRoadsReplayTest} 的 30 條路，開到的 14 條加總，
	 * 0 / 1 / 3 / 10 時上下台階 411 / 405 / 397 / 397 次、挖放 3841 / 3910 / 4037 / 4240 格，10 時有 2 條回程要再動工；
	 * 取 1：比挖一格鬆的方塊便宜，一格高、幾欄長的小丘走上去比挖一排便宜，路照地形起伏的部分交給斜線拉平一點)。
	 */
	static final double OFF_SLOPE_TICKS = 1.0;

	/**
	 * 腳的高度最多離斜線幾格(設計取捨：限住每一欄要看的高度；路照斜線走，離得更遠的高度不是好走的坡，也不是比較省工的路)。
	 */
	static final int OFF_SLOPE_LIMIT = 8;

	/**
	 * 展開時疊上這條路最近幾步的挖放(設計取捨：一步的挖放離它落腳那一欄不超過一欄，展開下一步看的格子離它不超過兩欄；
	 * 往回 4 步就涵蓋會影響下一步的挖放，不必每個狀態疊整條路)。
	 */
	private static final int OVERLAY_STEPS = 4;

	/** 排路時當作填料用不完(缺料不進價錢，採用前照身上的量截斷，見 {@code RoadFill})。 */
	private static final int PLANNING_SCAFFOLD = 1_000_000;

	/** 展開一個狀態算幾個節點的運算量(實測調校，見 {@code ManyRoadsReplayTest} 印出的每狀態與每節點耗時)。 */
	static final int STATE_NODES = 10;

	private RoadPlanner() {
	}

	/** 一欄上的一個高度：怎麼走到這裡、到這裡花多少。 */
	private record State(int index, int y, double cost, State parent, PathStep step, boolean arrivedOnSolid) {
	}

	/** 從 (sx, sy, sz) 照 {@code road} 的直線開始排路；用 {@link Session#step} 分次推進。 */
	public static Session start(NavGrid grid, int sx, int sy, int sz, Goal.Road road, PathRules rules, SearchConfig config) {
		return new Session(grid, sx, sy, sz, road, rules, config);
	}

	/**
	 * 一次排路：一欄一欄往前推，每次推進只展開給定運算量內的狀態(一個狀態算 {@link #STATE_NODES} 個節點)，
	 * 所以可以跟著每 tick 的節點配額分次做。排程只數狀態、不讀時鐘，分幾次推進結果都一樣。
	 */
	public static final class Session {
		private final NavGrid grid;
		private final int sx, sy, sz;
		private final Goal.Road road;
		private final PathRules rules;
		private final SearchConfig config;
		private final RoadLine line;
		private final int last;
		private final Goal padGoal;
		private final ActionRules.Rejections rej = new ActionRules.Rejections();
		private final List<PathStep> scratch = new ArrayList<>();

		/** 現在要排的是從第 {@code column} 欄往下一欄的那一步。 */
		private int column;
		/** 這一欄的各個高度，以及這一輪還沒展開的那些。 */
		private Map<Integer, State> layer = new HashMap<>();
		private List<State> pending = List.of();
		private int pendingAt;
		/** 下一欄已經排得到的高度。 */
		private Map<Integer, State> reached = new HashMap<>();
		private ActionRules.Rejections stepRej = new ActionRules.Rejections();
		private int expanded;
		private int oneWay;
		private SearchResult result;

		private Session(NavGrid grid, int sx, int sy, int sz, Goal.Road road, PathRules rules, SearchConfig config) {
			this.grid = grid;
			this.sx = sx;
			this.sy = sy;
			this.sz = sz;
			this.road = road;
			this.rules = rules;
			this.config = config;
			this.line = new RoadLine(road);
			this.last = line.size() - 1;
			this.padGoal = road.destination();
			if (road.reached(sx, sy, sz)) {
				result = result(SearchResult.Status.REACHED, null, List.of(), 0);
				return;
			}
			int here = line.indexOf(sx, sz);
			// 人不在線上(被推開、躲避之後)：第一步要能落到線上相鄰的下一欄
			int first = here >= 0 ? here : nearestNext(line, sx, sz);
			if (first < 0) {
				result = result(SearchResult.Status.NO_PATH, blocked("off_line", sx, sy, sz, rej), List.of(), 0);
				return;
			}
			if (road.toY() != null && Math.abs(road.toY() - sy) > last - (here >= 0 ? here : first - 1)) {
				result = result(SearchResult.Status.NO_PATH, blocked("too_steep", road.toX(), road.toY(), road.toZ(), rej), List.of(), 0);
				return;
			}
			column = here >= 0 ? here : first - 1;
			layer.put(sy, new State(column, sy, 0, null, null, false));
			beginColumn();
		}

		public boolean isDone() {
			return result != null;
		}

		public SearchResult result() {
			return result;
		}

		/** 展開了幾個狀態。 */
		public int expanded() {
			return expanded;
		}

		/** 最多做 {@code maxNodes} 個節點的運算量(至少展開一個狀態)。 */
		public void step(int maxNodes) {
			int left = Math.max(1, maxNodes);
			while (result == null && left > 0) {
				if (pendingAt < pending.size()) {
					expand(pending.get(pendingAt++));
					left -= STATE_NODES;
				} else {
					finishColumn();
				}
			}
		}

		/** 開始排第 {@link #column} 欄往下一欄的那一步；已經到最後一欄就收尾。 */
		private void beginColumn() {
			if (column >= last) {
				finishRoad();
				return;
			}
			pending = new ArrayList<>(layer.values());
			pendingAt = 0;
			reached = new HashMap<>();
			stepRej = new ActionRules.Rejections();
		}

		private void expand(State s) {
			int next = column + 1;
			int nx = line.x(next), nz = line.z(next);
			int cx = s.parent() == null ? sx : line.x(column), cz = s.parent() == null ? sz : line.z(column);
			expanded++;
			scratch.clear();
			boolean padHere = rules.padsStart() && s.parent() == null;
			NavGrid built = overlay(grid, s);
			ActionRules.expand(built, rules, config, cx, s.y(), cz, 0, PLANNING_SCAFFOLD, true, s.arrivedOnSolid(),
				config.enabledDrivers(), padHere, padGoal, stepRej, scratch);
			for (PathStep st : scratch) {
				if (st.toX() != nx || st.toZ() != nz || Math.abs(st.toY() - s.y()) > 1) continue;
				int ny = st.toY();
				if (!withinSlope(line, road, next, ny, last)) continue;
				if (oneWay(built, rules, config, s, st)) {
					oneWay++;
					continue;
				}
				double cost = s.cost() + st.costTicks() + OFF_SLOPE_TICKS * Math.abs(ny - line.baseY(next));
				State old = reached.get(ny);
				if (old != null && old.cost() <= cost) continue;
				boolean solidLand = Pathfinder.Session.landsOnSolid(st.kind()) && !grid.cell(nx, ny, nz).isWater();
				reached.put(ny, new State(next, ny, cost, s, st, solidLand));
			}
		}

		/** 這一欄的高度都展開了：下一欄排不到就停在這裡，排得到就往前一欄。 */
		private void finishColumn() {
			add(rej, stepRej);
			int next = column + 1;
			if (reached.isEmpty()) {
				State best = cheapest(layer);
				List<PathStep> steps = chain(best);
				String kind = stepRej.unloaded > 0 ? "unloaded" : "blocked";
				String why = blocked(kind, line.x(next), best.y(), line.z(next), stepRej) + " one_way=" + oneWay;
				if (steps.isEmpty()) {
					result = result("unloaded".equals(kind) ? SearchResult.Status.CHUNK_UNLOADED : SearchResult.Status.NO_PATH, why, steps, 0);
				} else {
					result = result(SearchResult.Status.PARTIAL, why, steps, best.cost());
				}
				return;
			}
			layer = reached;
			column = next;
			beginColumn();
		}

		/** 排到最後一欄：落在目的地的高度(沒指定高度時取最便宜的)。 */
		private void finishRoad() {
			State end = road.toY() == null ? cheapest(layer) : layer.get(road.toY());
			if (end == null) {
				State best = cheapest(layer);
				result = result(SearchResult.Status.NO_PATH, blocked("too_steep", road.toX(), road.toY(), road.toZ(), rej), chain(best), best.cost());
				return;
			}
			result = result(SearchResult.Status.REACHED, null, chain(end), end.cost());
		}

		private SearchResult result(SearchResult.Status status, String why, List<PathStep> steps, double cost) {
			return RoadPlanner.result(status, why, steps, cost, expanded, sx, sy, sz, rej, config);
		}
	}

	/** 人不在線上時，線上和人相鄰的最後一欄(第一步落到那裡)；沒有回 -1。 */
	private static int nearestNext(RoadLine line, int x, int z) {
		int found = -1;
		for (int i = 0; i < line.size(); i++) {
			if (Math.max(Math.abs(line.x(i) - x), Math.abs(line.z(i) - z)) <= 1) found = i;
		}
		return found;
	}

	/** 第 {@code i} 欄高 {@code y}：離斜線不超過 {@link #OFF_SLOPE_LIMIT}，剩下的欄數也還排得下到目的地高度的台階。 */
	private static boolean withinSlope(RoadLine line, Goal.Road road, int i, int y, int last) {
		if (Math.abs(y - line.baseY(i)) > OFF_SLOPE_LIMIT) return false;
		return road.toY() == null || Math.abs(road.toY() - y) <= last - i;
	}

	/** 疊上走到 {@code s} 最近幾步的挖放。 */
	private static NavGrid overlay(NavGrid grid, State s) {
		if (s.step() == null) return grid;
		Deque<PathStep> recent = new ArrayDeque<>();
		for (State c = s; c != null && c.step() != null && recent.size() < OVERLAY_STEPS; c = c.parent()) recent.addFirst(c.step());
		OverlayGrid built = new OverlayGrid(grid);
		for (PathStep st : recent) built.apply(st);
		return built;
	}

	private static State cheapest(Map<Integer, State> layer) {
		State best = null;
		for (State s : layer.values()) {
			if (best == null || s.cost() < best.cost()) best = s;
		}
		return best;
	}

	private static List<PathStep> chain(State end) {
		List<PathStep> steps = new ArrayList<>();
		for (State s = end; s != null && s.step() != null; s = s.parent()) steps.add(s.step());
		Collections.reverse(steps);
		return steps;
	}

	/**
	 * 這一步做完是單向的：疊上這條路最近幾步與這一步的挖放之後，從終點只用走的(摔落照同一份上限)兩步內回不到起點，
	 * 或者挖掉了這條路先前站過的某一格的地板(那一段就再也走不回去)。要助跑跳過的缺口、往下超過一格、墊高後原地被方塊佔住，
	 * 都是這樣排掉的；斜著上下一階把方塊補進自己的轉角也是({@link #fillsOwnCorner})。斜著上下一階沒有一步走回去的走法，回程經過挖開的轉角，走兩步(先橫一格、再上下一階)。
	 * 不挖不放的平走與斜走一定走得回去，不必問。
	 */
	private static boolean oneWay(NavGrid here, PathRules rules, SearchConfig config, State s, PathStep st) {
		if (digsEarlierFloor(s, st) || fillsOwnCorner(st)) return true;
		if (st.changes().isEmpty() && st.fromY() == st.toY() && (st.kind() == MoveKind.WALK || st.kind() == MoveKind.DIAGONAL)) return false;
		OverlayGrid built = new OverlayGrid(here);
		built.apply(st);
		List<PathStep> first = walks(built, rules, config, st.toX(), st.toY(), st.toZ());
		for (PathStep b : first) {
			if (b.toX() == st.fromX() && b.toY() == st.fromY() && b.toZ() == st.fromZ()) return false;
		}
		for (PathStep b : first) {
			if (Math.max(Math.abs(b.toX() - st.fromX()), Math.abs(b.toZ() - st.fromZ())) > 1) continue;
			for (PathStep c : walks(built, rules, config, b.toX(), b.toY(), b.toZ())) {
				if (c.toX() == st.fromX() && c.toY() == st.fromY() && c.toZ() == st.fromZ()) return false;
			}
		}
		return true;
	}

	/**
	 * 斜著上下一階的這一步把方塊放進自己的轉角(轉角那一欄從低的那一階的腳往上 4 格，見 {@code ActionRules.tryDigDiagonal})：
	 * 轉角下面是坑，落腳處旁邊補的路面正好補在轉角上。這一步照樣走得上去，但台階從此只剩一邊的轉角，
	 * 回程沿著它往下走不過去(離線重放：回程在這裡停下)。
	 */
	private static boolean fillsOwnCorner(PathStep st) {
		int dx = st.toX() - st.fromX(), dz = st.toZ() - st.fromZ();
		if (dx == 0 || dz == 0 || st.toY() == st.fromY()) return false;
		int low = Math.min(st.fromY(), st.toY());
		for (PathStep.BlockChange ch : st.changes()) {
			if (ch.kind() != PathStep.BlockChange.ChangeKind.PLACE || ch.y() < low || ch.y() > low + 3) continue;
			boolean corner = ch.x() == st.fromX() + dx && ch.z() == st.fromZ() || ch.x() == st.fromX() && ch.z() == st.fromZ() + dz;
			if (corner) return true;
		}
		return false;
	}

	/** 從 (x, y, z) 只用走的一步到得了哪裡。 */
	private static List<PathStep> walks(NavGrid grid, PathRules rules, SearchConfig config, int x, int y, int z) {
		List<PathStep> out = new ArrayList<>();
		ActionRules.expand(grid, rules.walkOnly(), config, x, y, z, 0, 0, false, false, config.enabledDrivers(), new ActionRules.Rejections(), out);
		return out;
	}

	/** {@code st} 挖掉了走到 {@code s} 這條路上站過的某一格的地板。 */
	private static boolean digsEarlierFloor(State s, PathStep st) {
		for (PathStep.BlockChange ch : st.changes()) {
			if (ch.kind() != PathStep.BlockChange.ChangeKind.BREAK) continue;
			for (State c = s; c != null && c.step() != null; c = c.parent()) {
				if (c.step().toX() == ch.x() && c.step().toY() - 1 == ch.y() && c.step().toZ() == ch.z()) return true;
				boolean first = c.parent() == null || c.parent().step() == null;
				if (first && c.step().fromX() == ch.x() && c.step().fromY() - 1 == ch.y() && c.step().fromZ() == ch.z()) return true;
			}
		}
		return false;
	}

	/** {@code reason} 是排路停下的原因({@link SearchResult#phase1StopReason})。 */
	public static boolean isStop(String reason) {
		return reason.startsWith("blocked ") || reason.startsWith("too_steep ") || reason.startsWith("off_line ") || reason.startsWith("unloaded ");
	}

	/** 停下的原因：{@code kind} 加上擋住的那一欄(第一個排不出步驟的位置)與擋下的次數。 */
	private static String blocked(String kind, int x, Integer y, int z, ActionRules.Rejections r) {
		return kind + " at " + x + "," + (y == null ? "?" : y) + "," + z + " protected=" + r.protectedBlock + " danger=" + r.danger
			+ " no_scaffold=" + r.noScaffold + " unloaded=" + r.unloaded + " fall_limit=" + r.fallLimit;
	}

	private static void add(ActionRules.Rejections to, ActionRules.Rejections from) {
		to.protectedBlock += from.protectedBlock;
		to.noScaffold += from.noScaffold;
		to.danger += from.danger;
		to.breath += from.breath;
		to.unloaded += from.unloaded;
		to.fallLimit += from.fallLimit;
		to.missingMaterial += from.missingMaterial;
	}

	private static SearchResult result(SearchResult.Status status, String why, List<PathStep> steps, double cost, int expanded, int sx, int sy, int sz,
									   ActionRules.Rejections r, SearchConfig config) {
		int breaks = 0, places = 0;
		for (PathStep s : steps) {
			breaks += s.breakCount();
			places += s.placeCount();
		}
		SearchResult.SearchStats stats = new SearchResult.SearchStats(config.goalVersion(), sx, sy, sz, expanded, 0, expanded, 0, 0, false,
			r.protectedBlock, r.noScaffold, r.danger, r.breath, r.unloaded, r.fallLimit, r.missingMaterial, steps.size(), breaks, places);
		return new SearchResult(status, 2, why, steps, cost, null, false, stats);
	}
}
