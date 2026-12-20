package blockagent.core.nav;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 開路({@code make_path})排路：水平固定在 {@link RoadLine} 的直線上，每一步往前一欄；只決定每一欄的高度與那一步怎麼施工。
 * <p>
 * 狀態是「第幾欄 × 腳的高度」，一欄一欄往前推(動態規劃，不用 A*、不用估計值)。一個狀態往下一欄的走法照開路的規則展開
 * ({@link ActionRules#expand}：擋住的挖掉、沒地的補上、危險邊補成 3 格寬、岩漿堵住、岩漿塊換掉)，只留落在下一欄、
 * 高低差不超過一格、做完走得回去的那幾步({@link #oneWay})。斜向的一步排不出來時改走兩步正向，經過兩欄之間的轉角({@link #viaCorner})。展開時疊上這條路最近幾步的挖放({@link #OVERLAY_STEPS})。價錢是那一步的時間(走、挖、放)
 * 加上離斜線的格數乘 {@link #OFF_SLOPE_TICKS}：坡平均好走，一格高的小丘照樣走上去，不必挖一排。
 * <p>
 * 結果照 {@link SearchResult} 回報：開到目的地是 {@code REACHED}；下一欄沒載入時排到載入範圍為止，回報 {@code PARTIAL}，
 * 走到再接著排；下一欄任何高度都排不出步驟時，排到擋住之前那一欄，回報 {@code PARTIAL}，人站在擋住之前再排一次，
 * 回報 {@code NO_PATH}，{@code phase1StopReason} 寫著停在哪、被什麼擋住(搜尋擋下的次數照 {@link ActionRules.Rejections} 附上)。
 * 不繞路。
 * <p>
 * 排完再看整條路開完的世界有沒有切斷原本走得通的地方({@link PassageGuard})：有就把牽涉的改動格列為不准動、重排
 * (最多 {@link #PASSAGE_ROUNDS} 次)，排出不切斷的路，或停在切斷之前({@link #plan})。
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

	/** 停下原因的開頭：人不在直線上、也不在線的鄰格(被推開、躲避之後)，排路從線外排不起。 */
	public static final String OFF_LINE = "off_line";
	/** 停下原因的開頭：目的地的高度差比剩下的水平距離大，每欄上下一格排不下。 */
	public static final String TOO_STEEP = "too_steep";

	/**
	 * 排出來的路切斷了原本走得通的地方時，最多排幾次(含第一次)。每一次都把上一次切斷處的改動格列為不准動，同一處不會再用同一批格子；
	 * 一欄最多看 2 × {@link #OFF_SLOPE_LIMIT} + 1 個高度，一處交叉每換一個高度至少用掉一次，這個次數夠一處交叉把每個高度都試過
	 * (離線實測：{@code ManyRoadsReplayTest} 的路最多用到 5 次，地獄堡壘第 3 條 680 欄用到 7 次)。
	 */
	static final int PASSAGE_ROUNDS = 2 * OFF_SLOPE_LIMIT + 1;

	/** 排路時當作填料用不完(缺料不進價錢，採用前照身上的量截斷，見 {@code RoadFill})。 */
	private static final int PLANNING_SCAFFOLD = 1_000_000;

	private RoadPlanner() {
	}

	/** 一欄上的一個高度：怎麼走到這裡、到這裡花多少。 */
	private record State(int index, int y, double cost, State parent, PathStep step, boolean arrivedOnSolid) {
	}

	/** 從 (sx, sy, sz) 照 {@code road} 的直線排到目的地(或排得到的地方)。 */
	public static SearchResult plan(NavGrid grid, int sx, int sy, int sz, Goal.Road road, PathRules rules, SearchConfig config) {
		return plan(grid, sx, sy, sz, road, rules, config, null);
	}

	/**
	 * 同上；{@code detail} 不是 null 時，排不下去的那一欄每個狀態往下一欄的候選走法各被什麼擋下，一筆一行加進去(離線查停下原因用)。
	 */
	static SearchResult plan(NavGrid grid, int sx, int sy, int sz, Goal.Road road, PathRules rules, SearchConfig config, List<String> detail) {
		RoadLine line = new RoadLine(road);
		Set<Long> forbidden = new HashSet<>();
		boolean deferTail = true;
		int expanded = 0;
		for (int round = 1; ; round++) {
			if (detail != null) detail.clear();
			Tally tally = new Tally();
			SearchResult r = layout(grid, sx, sy, sz, road, rules, config, detail, forbidden, expanded, tally);
			expanded = r.stats().expandedNodes();
			if (!r.hasPath()) return r;
			List<PassageGuard.Cut> cuts = PassageGuard.check(grid, r.steps(), rules, config);
			if (cuts.isEmpty()) return r;
			List<PassageGuard.Cut> now = new ArrayList<>();
			List<PassageGuard.Cut> later = new ArrayList<>();
			boolean tailOpen = deferTail && r.status() == SearchResult.Status.PARTIAL;
			for (PassageGuard.Cut c : cuts) (tailOpen && nearTail(line, r.steps().getLast(), c) ? later : now).add(c);
			if (now.isEmpty()) {
				int k = first(later).step();
				if (k > 0) return truncated(r, k, r.status(), r.phase1StopReason(), expanded, sx, sy, sz, tally.rej, config);
				// 切斷前面一步都沒有：從這裡再排還是同一個尾端，沒有下一段會接回去，當成開完的世界判斷
				deferTail = false;
				now = later;
			}
			if (round == PASSAGE_ROUNDS) {
				PassageGuard.Cut c = first(now);
				PathStep st = r.steps().get(c.step());
				String why = "blocked at " + st.toX() + "," + st.toY() + "," + st.toZ() + ": "
					+ new ActionRules.Why(st.kind(), st.toX(), st.toY(), st.toZ(), RULE_CUTS_PASSAGE, c.cell()[0], c.cell()[1], c.cell()[2])
					+ " (" + PASSAGE_ROUNDS + " plans tried, each kept off the cells the one before would cut with);" + counts(tally.rej)
					+ " one_way=" + tally.oneWay + " " + CUTS + "=" + tally.cuts;
				return truncated(r, c.step(), c.step() > 0 ? SearchResult.Status.PARTIAL : SearchResult.Status.NO_PATH, why, expanded, sx, sy, sz,
					tally.rej, config);
			}
			for (PassageGuard.Cut c : now) forbidden.addAll(c.cells());
		}
	}

	/** 排一次路(不看切斷)時順便數的：展開擋下的次數、判成單向的步數、碰到不准動的格子而排掉的步數。 */
	private static final class Tally {
		private final ActionRules.Rejections rej = new ActionRules.Rejections();
		private int oneWay;
		private int cuts;
	}

	/** 最前面那一處切斷。 */
	private static PassageGuard.Cut first(List<PassageGuard.Cut> cuts) {
		PassageGuard.Cut best = cuts.getFirst();
		for (PassageGuard.Cut c : cuts) {
			if (c.step() < best.step()) best = c;
		}
		return best;
	}

	/**
	 * 這處切斷的範圍碰得到下一段排路會改動的格子：下一段的第一步從計畫的最後一欄出發(挖那一欄的頭頂)，落在線上的下一欄，
	 * 兩側補路邊離這兩欄不超過一欄；範圍外擴一欄後含這兩欄之一，就是下一段可能把它接回去。
	 */
	private static boolean nearTail(RoadLine line, PathStep end, PassageGuard.Cut c) {
		if (c.near(end.toX(), end.toZ(), 1)) return true;
		int i = line.indexOf(end.toX(), end.toZ());
		return i >= 0 && i + 1 < line.size() && c.near(line.x(i + 1), line.z(i + 1), 1);
	}

	/** {@code r} 的計畫只留前 {@code k} 步(停在第 k 步之前)，狀態與原因換成 {@code status}、{@code why}。 */
	private static SearchResult truncated(SearchResult r, int k, SearchResult.Status status, String why, int expanded, int sx, int sy, int sz,
										  ActionRules.Rejections rej, SearchConfig config) {
		List<PathStep> kept = List.copyOf(r.steps().subList(0, k));
		double cost = 0;
		for (PathStep st : kept) cost += st.costTicks();
		return result(kept.isEmpty() && status == SearchResult.Status.PARTIAL ? SearchResult.Status.NO_PATH : status, why, kept, cost, expanded,
			sx, sy, sz, rej, config);
	}

	/**
	 * 照直線排一次路：不准動 {@code forbidden} 裡的格子({@link Goal#key})，不看整條路開完有沒有切斷({@link #plan} 排完再看)。
	 * {@code expandedBefore} 是前幾次排路展開的狀態數(加進結果)。
	 */
	private static SearchResult layout(NavGrid grid, int sx, int sy, int sz, Goal.Road road, PathRules rules, SearchConfig config, List<String> detail,
									   Set<Long> forbidden, int expandedBefore, Tally tally) {
		RoadLine line = new RoadLine(road);
		ActionRules.Rejections rej = tally.rej;
		int last = line.size() - 1;
		if (road.reached(sx, sy, sz)) return result(SearchResult.Status.REACHED, null, List.of(), 0, 0, sx, sy, sz, rej, config);
		int here = line.indexOf(sx, sz);
		// 站在斜向兩欄之間的轉角上(兩步正向走到一半，見 viaCorner)：算在前一欄，下一步正向走到下一欄
		if (here < 0) here = line.cornerBefore(sx, sz);
		// 人不在線上(被推開、躲避之後)：第一步要能落到線上相鄰的下一欄
		int first = here >= 0 ? here : nearestNext(line, sx, sz);
		if (first < 0) {
			return result(SearchResult.Status.NO_PATH, blocked(OFF_LINE, sx, sy, sz, rej), List.of(), 0, 0, sx, sy, sz, rej, config);
		}
		if (road.toY() != null && Math.abs(road.toY() - sy) > last - (here >= 0 ? here : first - 1)) {
			return result(SearchResult.Status.NO_PATH, blocked(TOO_STEEP, road.toX(), road.toY(), road.toZ(), rej), List.of(), 0, 0, sx, sy, sz, rej, config);
		}
		Goal padGoal = road.destination();
		Map<Integer, State> layer = new HashMap<>();
		State start = new State(here >= 0 ? here : first - 1, sy, 0, null, null, false);
		layer.put(sy, start);
		int expanded = expandedBefore;
		int oneWay = 0;
		int cuts = 0;
		List<PathStep> scratch = new ArrayList<>();
		for (int i = start.index(); i < last; i++) {
			int next = i + 1;
			int nx = line.x(next), nz = line.z(next);
			ActionRules.Rejections stepRej = new ActionRules.Rejections();
			Map<Integer, State> reached = new HashMap<>();
			Leg leg = new Leg(grid, rules, config, line, road, last, padGoal, stepRej, scratch, forbidden);
			for (State s : layer.values()) {
				int cx = s.parent() == null ? sx : line.x(i), cz = s.parent() == null ? sz : line.z(i);
				oneWay += leg.step(s, cx, cz, nx, nz, next, next, s.y() - 1, s.y() + 1, reached);
			}
			// 斜向的一步任何高度都不成立：改走兩步正向，經過兩個轉角欄之一。斜向只有要挖放的走法時，
			// 兩步都不挖不放走得過去的(回程走在去程經過轉角開好的路上)也一起比價
			boolean cornersTried = false;
			boolean diagonalWorks = !reached.isEmpty();
			if (!diagonalWorks || reached.values().stream().allMatch(r -> !r.step().changes().isEmpty())) {
				for (State s : layer.values()) {
					int cx = s.parent() == null ? sx : line.x(i), cz = s.parent() == null ? sz : line.z(i);
					if (cx == nx || cz == nz) continue;
					cornersTried = true;
					oneWay += viaCorner(leg, s, cx, cz, i, nx, nz, diagonalWorks, reached);
				}
			}
			expanded += leg.expanded;
			cuts += leg.cuts;
			tally.oneWay = oneWay;
			tally.cuts = cuts;
			add(rej, stepRej);
			if (reached.isEmpty()) {
				State best = cheapest(layer);
				List<PathStep> steps = chain(best);
				List<ActionRules.Why> whys = explain(grid, rules, config, line, road, i, sx, sz, padGoal, last, best, forbidden);
				if (detail != null) {
					for (State s : layer.values()) {
						for (ActionRules.Why w : s == best ? whys : explain(grid, rules, config, line, road, i, sx, sz, padGoal, last, s, forbidden)) {
							int cx = s.parent() == null ? sx : line.x(i), cz = s.parent() == null ? sz : line.z(i);
							detail.add("from " + cx + "," + s.y() + "," + cz + (s == best ? " (stop) " : " ") + w);
						}
					}
				}
				String kind = unloadedAhead(grid, line, road, next, layer, last) ? "unloaded" : "blocked";
				String why = kind + " at " + nx + "," + best.y() + "," + nz + ": " + main(whys, best.y()) + cutNote(whys, best.y()) + (cornersTried ? " (two straight steps via a corner failed too)" : "")
					+ ";" + counts(stepRej) + " one_way=" + oneWay + " " + CUTS + "=" + cuts;
				if (steps.isEmpty()) {
					SearchResult.Status status = "unloaded".equals(why.split(" ")[0]) ? SearchResult.Status.CHUNK_UNLOADED : SearchResult.Status.NO_PATH;
					return result(status, why, steps, 0, expanded, sx, sy, sz, rej, config);
				}
				return result(SearchResult.Status.PARTIAL, why, steps, best.cost(), expanded, sx, sy, sz, rej, config);
			}
			layer = reached;
		}
		State end = road.toY() == null ? cheapest(layer) : layer.get(road.toY());
		if (end == null) {
			State best = cheapest(layer);
			return result(SearchResult.Status.NO_PATH, blocked(TOO_STEEP, road.toX(), road.toY(), road.toZ(), rej), chain(best), best.cost(), expanded,
				sx, sy, sz, rej, config);
		}
		return result(SearchResult.Status.REACHED, null, chain(end), end.cost(), expanded, sx, sy, sz, rej, config);
	}

	/** 排一步要用的東西，與往一欄展開一步、留下合格落點的做法。 */
	private static final class Leg {
		private final NavGrid grid;
		private final PathRules rules;
		private final SearchConfig config;
		private final RoadLine line;
		private final Goal.Road road;
		private final int last;
		private final Goal padGoal;
		private final ActionRules.Rejections rej;
		private final List<PathStep> scratch;
		/** 不准動的格子(前一次排出的路在這些格子切斷了原本走得通的地方，{@link #plan})。 */
		private final Set<Long> forbidden;
		private int expanded;
		/** 要動不准動的格子而排掉的步數。 */
		private int cuts;

		Leg(NavGrid grid, PathRules rules, SearchConfig config, RoadLine line, Goal.Road road, int last, Goal padGoal,
			ActionRules.Rejections rej, List<PathStep> scratch, Set<Long> forbidden) {
			this.grid = grid;
			this.rules = rules;
			this.config = config;
			this.line = line;
			this.road = road;
			this.last = last;
			this.padGoal = padGoal;
			this.rej = rej;
			this.scratch = scratch;
			this.forbidden = forbidden;
		}

		/**
		 * 從 {@code s}(人站在 (cx, s.y(), cz))展開一步，落在 (tx, tz)、高度在 lo–hi 而且離 {@code s} 不超過一格的步驟：
		 * 照第 {@code slopeAt} 欄的斜線檢查高度、做完走得回去，接成第 {@code index} 欄的狀態放進 {@code into}(同一個高度留便宜的)。
		 * 回傳判成單向而排掉的步數。
		 */
		int step(State s, int cx, int cz, int tx, int tz, int index, int slopeAt, int lo, int hi, Map<Integer, State> into) {
			expanded++;
			scratch.clear();
			boolean padHere = rules.padsStart() && s.parent() == null;
			NavGrid built = overlay(grid, s);
			ActionRules.expand(built, rules, config, cx, s.y(), cz, 0, PLANNING_SCAFFOLD, true, s.arrivedOnSolid(),
				config.enabledDrivers(), padHere, padGoal, rej, scratch);
			int oneWays = 0;
			for (PathStep st : scratch) {
				int ny = st.toY();
				if (st.toX() != tx || st.toZ() != tz || Math.abs(ny - s.y()) > 1 || ny < lo || ny > hi) continue;
				if (!withinSlope(line, road, slopeAt, ny, last)) continue;
				if (oneWay(built, rules, config, s, st) != null) {
					oneWays++;
					continue;
				}
				double cost = s.cost() + st.costTicks() + OFF_SLOPE_TICKS * Math.abs(ny - line.baseY(slopeAt));
				State old = into.get(ny);
				if (old != null && old.cost() <= cost) continue;
				if (forbiddenCell(st, forbidden) != null) {
					cuts++;
					continue;
				}
				boolean solidLand = Pathfinder.Session.landsOnSolid(st.kind()) && !grid.cell(tx, ny, tz).isWater();
				into.put(ny, new State(index, ny, cost, s, st, solidLand));
			}
			return oneWays;
		}
	}

	/**
	 * 斜向的一步(第 i 欄到第 i+1 欄)走不了時，改走兩步正向：先走到兩個轉角欄之一，再走到下一欄，兩步合計上下不超過一格。
	 * 兩個轉角都試，落到下一欄同一個高度的留便宜的(不挖不放的自然最便宜)；價錢一樣時留座標順序在前的(x 小的，x 一樣 z 小的)，
	 * 和開路方向無關。只試前一個不行：反方向經過同一個轉角是另一種走法(去程往下到轉角、回程往上到轉角)，去程走不通的轉角回程可能靠挖放走得通，
	 * 去程開好、不挖不放的另一個轉角就比不到(RoadSearchTest.theWayBackComparesBothCornersInsteadOfBuildingThroughTheFirst)。
	 * 轉角那一欄照第 i 欄的斜線檢查。回傳判成單向而排掉的步數。
	 */
	private static int viaCorner(Leg leg, State s, int cx, int cz, int i, int nx, int nz, boolean walkOnly, Map<Integer, State> reached) {
		int[][] corners = {{nx, cz}, {cx, nz}};
		if (corners[1][0] < corners[0][0] || corners[1][0] == corners[0][0] && corners[1][1] < corners[0][1]) {
			corners = new int[][] {corners[1], corners[0]};
		}
		int oneWays = 0;
		for (int[] c : corners) {
			Map<Integer, State> mids = new HashMap<>();
			oneWays += leg.step(s, cx, cz, c[0], c[1], i, i, s.y() - 1, s.y() + 1, mids);
			for (State mid : mids.values()) {
				Map<Integer, State> ends = new HashMap<>();
				oneWays += leg.step(mid, c[0], c[1], nx, nz, i + 1, i + 1, s.y() - 1, s.y() + 1, ends);
				for (State end : ends.values()) {
					if (walkOnly && !(mid.step().changes().isEmpty() && end.step().changes().isEmpty())) continue;
					// 只換成嚴格比較便宜的：價錢一樣時留先試的(座標順序在前的轉角)
					State old = reached.get(end.y());
					if (old == null || end.cost() < old.cost()) reached.put(end.y(), end);
				}
			}
		}
		return oneWays;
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

	/**
	 * 下一欄({@code next})排得到的高度裡，有沒有格子還沒載入：每個狀態往下一欄能落的高度(上下一格內、照 {@link #withinSlope})，
	 * 落腳面、腳、頭三格。只看下一欄：展開時往八個方向的拒絕次數也算到別欄的沒載入，前方被擋住而旁邊剛好沒載入時不能當成沒載入。
	 */
	private static boolean unloadedAhead(NavGrid grid, RoadLine line, Goal.Road road, int next, Map<Integer, State> layer, int last) {
		int nx = line.x(next), nz = line.z(next);
		for (State s : layer.values()) {
			for (int y = s.y() - 1; y <= s.y() + 1; y++) {
				if (!withinSlope(line, road, next, y, last)) continue;
				for (int k = -1; k <= 1; k++) {
					if (!grid.cell(nx, y + k, nz).isKnown()) return true;
				}
			}
		}
		return false;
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

	/** 停下原因明細裡的規則：做完這一步走不回去({@link #oneWay}，後面接哪一種)。 */
	static final String RULE_ONE_WAY = "one way";
	/** 停下原因明細裡的規則：落點離斜線超過 {@link #OFF_SLOPE_LIMIT}(後面接那一欄的斜線高度)。 */
	static final String RULE_OFF_SLOPE = "planner: more than " + OFF_SLOPE_LIMIT + " blocks off the slope";
	/** 停下原因明細裡的規則：從落點到目的地的高度差比剩下的欄數大。 */
	static final String RULE_TOO_STEEP = "planner: too steep to reach the destination height from there";
	/** 停下原因明細裡的規則：這一步會切斷原本走得通的地方({@link PassageGuard})。 */
	public static final String RULE_CUTS_PASSAGE = "planner: " + PassageGuard.RULE;
	/** 停下原因裡附註的次數：會切斷原本走得通的地方而排掉的步數。 */
	private static final String CUTS = "cuts_passage";
	private static final String ONE_WAY_BACK = RULE_ONE_WAY + ": cannot walk back to the start of the step within two steps";

	/**
	 * 這一步做完是單向的：疊上這條路最近幾步與這一步的挖放之後，從終點只用走的(摔落照同一份上限)兩步內回不到起點，
	 * 或者挖掉了這條路先前站過的某一格的地板(那一段就再也走不回去)。要助跑跳過的缺口、往下超過一格、墊高後原地被方塊佔住，
	 * 都是這樣排掉的；斜著上下一階把方塊補進自己的轉角也是({@link #fillsOwnCorner})。斜著上下一階沒有一步走回去的走法，回程經過挖開的轉角，走兩步(先橫一格、再上下一階)。
	 * 不挖不放的平走與斜走一定走得回去，不必問。回傳是哪一種單向(停下原因的明細用)，走得回去是 null。
	 */
	private static String oneWay(NavGrid here, PathRules rules, SearchConfig config, State s, PathStep st) {
		if (digsEarlierFloor(s, st)) return RULE_ONE_WAY + ": digs the floor of an earlier step";
		if (fillsOwnCorner(st)) return RULE_ONE_WAY + ": fills its own stair corner";
		if (st.changes().isEmpty() && st.fromY() == st.toY() && (st.kind() == MoveKind.WALK || st.kind() == MoveKind.DIAGONAL)) return null;
		OverlayGrid built = new OverlayGrid(here);
		built.apply(st);
		List<PathStep> first = walks(built, rules, config, st.toX(), st.toY(), st.toZ());
		for (PathStep b : first) {
			if (b.toX() == st.fromX() && b.toY() == st.fromY() && b.toZ() == st.fromZ()) return null;
		}
		for (PathStep b : first) {
			if (Math.max(Math.abs(b.toX() - st.fromX()), Math.abs(b.toZ() - st.fromZ())) > 1) continue;
			for (PathStep c : walks(built, rules, config, b.toX(), b.toY(), b.toZ())) {
				if (c.toX() == st.fromX() && c.toY() == st.fromY() && c.toZ() == st.fromZ()) return null;
			}
		}
		return ONE_WAY_BACK;
	}

	/**
	 * 排不下去的那一欄，狀態 {@code s} 往下一欄的候選走法各被什麼擋下：開著明細({@link ActionRules.Rejections#why})重跑一次展開，
	 * 只留落點是下一欄的與和走法無關的前提(站不穩)；展開得出來、被排路自己排掉的(上下超過一格、離斜線太遠、單向)也記一筆。
	 * 只在排不下去時跑，平常的排路與 goto 不收集。
	 */
	private static List<ActionRules.Why> explain(NavGrid grid, PathRules rules, SearchConfig config, RoadLine line, Goal.Road road, int i,
												 int sx, int sz, Goal padGoal, int last, State s, Set<Long> forbidden) {
		int next = i + 1;
		int nx = line.x(next), nz = line.z(next);
		int cx = s.parent() == null ? sx : line.x(i), cz = s.parent() == null ? sz : line.z(i);
		List<ActionRules.Why> whys = explainStep(grid, rules, config, line, road, last, padGoal, s, cx, cz, nx, nz, next, forbidden);
		if (cx == nx || cz == nz) return whys;
		// 斜向：兩步正向經過的轉角，第一步各被什麼擋下；走得到轉角的，第二步各被什麼擋下
		Leg leg = new Leg(grid, rules, config, line, road, last, padGoal, new ActionRules.Rejections(), new ArrayList<>(), forbidden);
		for (int[] c : new int[][] {{nx, cz}, {cx, nz}}) {
			whys.addAll(explainStep(grid, rules, config, line, road, last, padGoal, s, cx, cz, c[0], c[1], i, forbidden));
			Map<Integer, State> mids = new HashMap<>();
			leg.step(s, cx, cz, c[0], c[1], i, i, s.y() - 1, s.y() + 1, mids);
			for (State mid : mids.values()) whys.addAll(explainStep(grid, rules, config, line, road, last, padGoal, mid, c[0], c[1], nx, nz, next, forbidden));
		}
		return whys;
	}

	/** {@link #explain} 的一步：狀態 {@code s}(人站在 (cx, s.y(), cz))往 (tx, tz) 那一欄(照第 {@code slopeAt} 欄的斜線)。 */
	private static List<ActionRules.Why> explainStep(NavGrid grid, PathRules rules, SearchConfig config, RoadLine line, Goal.Road road, int last,
													 Goal padGoal, State s, int cx, int cz, int tx, int tz, int slopeAt, Set<Long> forbidden) {
		int next = slopeAt;
		int nx = tx, nz = tz;
		ActionRules.Rejections rej = new ActionRules.Rejections();
		rej.why = new ArrayList<>();
		List<PathStep> out = new ArrayList<>();
		NavGrid built = overlay(grid, s);
		ActionRules.expand(built, rules, config, cx, s.y(), cz, 0, PLANNING_SCAFFOLD, true, s.arrivedOnSolid(),
			config.enabledDrivers(), rules.padsStart() && s.parent() == null, padGoal, rej, out);
		List<ActionRules.Why> whys = new ArrayList<>();
		for (ActionRules.Why w : rej.why) {
			if (w.move() == null || w.toX() == nx && w.toZ() == nz) whys.add(w);
		}
		for (PathStep st : out) {
			if (st.toX() != nx || st.toZ() != nz) continue;
			int ny = st.toY();
			String rule = null;
			if (Math.abs(ny - s.y()) > 1) rule = "planner: more than 1 block up or down";
			else if (Math.abs(ny - line.baseY(next)) > OFF_SLOPE_LIMIT) rule = RULE_OFF_SLOPE + " (" + line.baseY(next) + ")";
			else if (!withinSlope(line, road, next, ny, last)) rule = RULE_TOO_STEEP;
			else rule = oneWay(built, rules, config, s, st);
			if (rule != null) whys.add(new ActionRules.Why(st.kind(), nx, ny, nz, rule, nx, ny, nz));
			if (rule != null && rule.startsWith(ONE_WAY_BACK)) whys.addAll(whyNotBack(built, rules, config, st));
			int[] cut = rule == null ? forbiddenCell(st, forbidden) : null;
			if (cut != null) whys.add(new ActionRules.Why(st.kind(), nx, ny, nz, RULE_CUTS_PASSAGE, cut[0], cut[1], cut[2]));
		}
		return whys;
	}

	/** 單向的那一步：做完之後從終點一步走回起點的走法各被什麼擋下(記在這一步的走法名下，規則前面加 {@code back by})。 */
	private static List<ActionRules.Why> whyNotBack(NavGrid here, PathRules rules, SearchConfig config, PathStep st) {
		OverlayGrid built = new OverlayGrid(here);
		built.apply(st);
		ActionRules.Rejections rej = new ActionRules.Rejections();
		rej.why = new ArrayList<>();
		ActionRules.expand(built, rules.walkOnly(), config, st.toX(), st.toY(), st.toZ(), 0, 0, false, false, config.enabledDrivers(), rej, new ArrayList<>());
		List<ActionRules.Why> back = new ArrayList<>();
		for (ActionRules.Why w : rej.why) {
			if (w.notApplicable() || w.move() != null && (w.toX() != st.fromX() || w.toZ() != st.fromZ())) continue;
			back.add(new ActionRules.Why(st.kind(), st.toX(), st.toY(), st.toZ(),
				RULE_ONE_WAY + ", back by " + (w.move() == null ? "any move" : w.move().name()) + " to y=" + w.toY() + ": " + w.rule(), w.x(), w.y(), w.z()));
		}
		return back;
	}

	/**
	 * 明細裡最主要的一條：不算「本來就不適用」的，先看平的、再上一階、再下一階；同一個高度先看會動工的走法(鋪、挖)，再看一般的走。
	 * 和走法無關的前提(站不穩)排在最前面。沒有就說沒有任何走法到得了下一欄。
	 */
	private static String main(List<ActionRules.Why> whys, int y) {
		ActionRules.Why best = top(whys, y, false);
		return best == null ? "no move reaches the next column" : best.toString();
	}

	/**
	 * 最主要的一條不是切斷通道、但另有走法是因為會切斷通道({@link PassageGuard})排掉的：附上其中最主要的一條。
	 * 例如平著走太陡到不了目的地、往下一階又會堵住底下的礦道，兩件事都讓 AI 看到。沒有回空字串。
	 */
	private static String cutNote(List<ActionRules.Why> whys, int y) {
		ActionRules.Why best = top(whys, y, false);
		if (best == null || best.rule().equals(RULE_CUTS_PASSAGE)) return "";
		ActionRules.Why cut = top(whys, y, true);
		return cut == null ? "" : " (another way forward " + cut + ")";
	}

	/** {@link #main} 的排序挑出的第一條；{@code cutsOnly} 時只看會切斷通道的。 */
	private static ActionRules.Why top(List<ActionRules.Why> whys, int y, boolean cutsOnly) {
		ActionRules.Why best = null;
		int bestRank = Integer.MAX_VALUE;
		for (ActionRules.Why w : whys) {
			if (w.notApplicable() || cutsOnly && !w.rule().equals(RULE_CUTS_PASSAGE)) continue;
			int rank = w.move() == null ? -1 : rank(w, y);
			if (rank < bestRank) {
				best = w;
				bestRank = rank;
			}
		}
		return best;
	}

	private static int rank(ActionRules.Why w, int y) {
		int dy = w.toY() - y;
		int height = dy == 0 ? 0 : dy == 1 ? 1 : dy == -1 ? 2 : 3;
		boolean builds = w.move().category() == MoveKind.Category.NEW_PASSAGE;
		return height * 2 + (builds ? 0 : 1);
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

	/** {@code st} 要動的第一個不准動的格子 {x, y, z}；沒有回 null。 */
	private static int[] forbiddenCell(PathStep st, Set<Long> forbidden) {
		if (forbidden.isEmpty()) return null;
		for (PathStep.BlockChange ch : st.changes()) {
			if (forbidden.contains(Goal.key(ch.x(), ch.y(), ch.z()))) return new int[] {ch.x(), ch.y(), ch.z()};
		}
		return null;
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
		return reason.startsWith("blocked ") || reason.startsWith(TOO_STEEP + " ") || reason.startsWith(OFF_LINE + " ") || reason.startsWith("unloaded ");
	}

	/**
	 * 排路停下的原因({@link #isStop})裡最主要的那一條擋法是缺工具({@link ActionRules#RULE_NEEDS_TOOL})：擋住的方塊挖得動，
	 * 只是身上沒有對的工具、徒手挖太慢。
	 */
	public static boolean stoppedForWantOfTool(String reason) {
		return reason.startsWith("blocked ") && reason.contains(": " + ActionRules.RULE_NEEDS_TOOL + " at ");
	}

	/**
	 * 排路停下的原因({@link #isStop})裡有走法是因為會切斷原本走得通的地方({@link #RULE_CUTS_PASSAGE})排掉的
	 * (最主要的那一條，或附註的另一條，見 {@link #cutNote})：直線在這裡穿過既有的通道或洞穴。
	 */
	public static boolean stoppedToKeepPassage(String reason) {
		return reason.startsWith("blocked ") && reason.contains(": " + RULE_CUTS_PASSAGE + " at ");
	}

	/** 停下的原因：{@code kind} 加上擋住的那一欄(第一個排不出步驟的位置)與擋下的次數。 */
	private static String blocked(String kind, int x, Integer y, int z, ActionRules.Rejections r) {
		return kind + " at " + x + "," + (y == null ? "?" : y) + "," + z + counts(r);
	}

	/** 展開時往八個方向擋下的次數(附註：不是往下一欄為什麼走不了，那是停下原因前面那一條)。 */
	private static String counts(ActionRules.Rejections r) {
		return " protected=" + r.protectedBlock + " missing_tool=" + r.missingTool + " danger=" + r.danger + " no_scaffold=" + r.noScaffold
			+ " unloaded=" + r.unloaded + " fall_limit=" + r.fallLimit;
	}

	private static void add(ActionRules.Rejections to, ActionRules.Rejections from) {
		to.protectedBlock += from.protectedBlock;
		to.noScaffold += from.noScaffold;
		to.danger += from.danger;
		to.breath += from.breath;
		to.unloaded += from.unloaded;
		to.fallLimit += from.fallLimit;
		to.missingMaterial += from.missingMaterial;
		to.missingTool += from.missingTool;
	}

	private static SearchResult result(SearchResult.Status status, String why, List<PathStep> steps, double cost, int expanded, int sx, int sy, int sz,
									   ActionRules.Rejections r, SearchConfig config) {
		int breaks = 0, places = 0;
		for (PathStep s : steps) {
			breaks += s.breakCount();
			places += s.placeCount();
		}
		SearchResult.SearchStats stats = new SearchResult.SearchStats(config.goalVersion(), sx, sy, sz, expanded, 0, expanded, 0, 0, false,
			r.protectedBlock, r.noScaffold, r.danger, r.breath, r.unloaded, r.fallLimit, r.missingMaterial, r.missingTool, steps.size(), breaks, places);
		return new SearchResult(status, 2, why, steps, cost, null, false, stats);
	}
}
