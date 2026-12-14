package blockagent.core.nav;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * 目標端反查：從合格終點往回找「不開闢新通道就走得到終點的站位」，用來證明第一階段走不到，或接回起點交出一條路。
 * 由 {@link RouteSearch} 在正向搜尋沒有結論時排進來。
 * <p>
 * 來路不另寫規則：要知道誰走得進某一格，就對它周圍可能的來處各跑一次正向的 {@link ActionRules#expand}，
 * 留下終點落在這一格的移動。材料一律當成夠用、每個來處都當成走得到，所以查到的範圍只會比實際大，
 * 「搜完而沒有碰到起點」才能當成走不到的證明。讀到未知格就不下這個結論。
 * <p>
 * 站位分兩種：格子本來就站得住(或是水、梯子)的一般站位，以及削掉一格才站得進去的站位
 * (正向搜尋用「落在改過的地形上」這個旗標展開它)。後者有沒有人走得進去，由再往回一層的來處決定，
 * 所以只要格子的形狀符合就列為候選；半空中、岩石裡這些站不了人的格子不展開。
 */
public final class ReverseProbe {
	public enum Verdict {
		/** 搜完了，沒有碰到起點，也沒有讀到未知格：不開闢新通道走不到。 */
		CLOSED,
		/** 起點在查到的範圍裡：可能走得到，交給正向搜尋。 */
		REACHES_START,
		/** 額度用完或讀到未知格：沒有結論。 */
		UNDECIDED
	}

	/** 來處離終點的水平距離上限(格)。補一格缺口再走過去({@link MoveKind#FILL_GAP_AND_CROSS})的終點在兩格外。 */
	static final int REACH = 2;
	/** 終點最多比來處高幾格。腳下墊一格再跨上高地({@link MoveKind#STEP_PILLAR_TO_LEDGE})高兩格。 */
	static final int RISE = 2;

	private record Rev(int x, int y, int z, boolean shaved, double cost, double priority, long seq) {
	}

	private final NavGrid grid;
	private final PathRules rules;
	private final SearchConfig config;
	private final int startX, startY, startZ;
	private final int drop;

	private final Map<Long, List<PathStep>> plainMoves = new HashMap<>();
	private final Map<Long, List<PathStep>> shavedMoves = new HashMap<>();
	private final Map<Long, Double> plainCost = new HashMap<>();
	private final Map<Long, Double> shavedCost = new HashMap<>();
	private final Map<Long, PathStep> plainVia = new HashMap<>();
	private final Map<Long, PathStep> shavedVia = new HashMap<>();
	private final PriorityQueue<Rev> open = new PriorityQueue<>((a, b) -> {
		int c = Double.compare(a.priority, b.priority);
		return c != 0 ? c : Long.compare(a.seq, b.seq);
	});
	private final ActionRules.Rejections rej = new ActionRules.Rejections();
	private final int maxFall;

	private long seq;
	private int work;
	private boolean sawUnknown;
	private boolean reachedStart;
	private boolean guided;
	/** 掃到一半的站位與下一個要看的候選；額度用完時停在這裡，下次接著掃。 */
	private Rev scanning;
	private int scanIndex;

	public ReverseProbe(NavGrid grid, PathRules rules, SearchConfig config, int startX, int startY, int startZ) {
		this.grid = grid;
		this.rules = rules;
		this.config = config;
		this.startX = startX;
		this.startY = startY;
		this.startZ = startZ;
		this.maxFall = rules.maxFall() > 0 ? rules.maxFall() : NavCosts.DEFAULT_MAX_FALL;
		this.drop = Math.max(maxFall, ActionRules.WATER_LANDING_SCAN_BLOCKS);
	}

	/**
	 * 改成朝起點找：排序時加上「起點走到這一格」的時間下界(和正向搜尋同一套估計值)。
	 * 搜完的結論不變，只是有路時先展開靠近起點的那一側。
	 */
	public ReverseProbe guidedTowardStart() {
		this.guided = true;
		return this;
	}

	/** 起點到終點的成本(tick)；起點不在範圍裡時是 NaN。 */
	double costFromStart() {
		Double c = plainCost.get(Goal.key(startX, startY, startZ));
		return c == null ? Double.NaN : c;
	}

	/**
	 * 起點到終點的完整路線：把反查時每個站位採用的那一步從起點串起來。起點不在範圍裡時是空的。
	 * 反查把材料當成夠用，這條路線要再從起點整條重查({@link PathValidator})才能採用。
	 */
	public List<PathStep> pathFromStart() {
		List<PathStep> path = new ArrayList<>();
		long key = Goal.key(startX, startY, startZ);
		boolean shaved = false;
		if (!plainCost.containsKey(key)) return path;
		while (true) {
			PathStep st = (shaved ? shavedVia : plainVia).get(key);
			if (st == null) return path;
			path.add(st);
			shaved = landsShaved(st);
			key = Goal.key(st.toX(), st.toY(), st.toZ());
		}
	}

	/** 能查的都查完了(再給額度也不會有新結論)。 */
	public boolean exhausted() {
		return scanning == null && open.isEmpty();
	}

	/** 正向展開做了幾次(每個來處每種站位各算一次)。反查的工作量用它計。 */
	public int work() {
		return work;
	}

	/** 查到的站位數。 */
	public int regionSize() {
		return plainCost.size() + shavedCost.size();
	}

	/** 把目標格 (x, y, z) 納入終點；站在它下面那格的低地板上也算到了。站不了人的格子不會成為終點。 */
	public void addTarget(Goal goal, int x, int y, int z) {
		seed(goal, x, y, z);
		seed(goal, x, y - 1, z);
	}

	private void seed(Goal goal, int x, int y, int z) {
		Cell feet = grid.cell(x, y, z);
		if (!feet.isKnown()) {
			sawUnknown = true;
			return;
		}
		if (!ActionRules.reaches(goal, feet, x, y, z)) return;
		if (standsPlain(x, y, z)) relax(x, y, z, false, 0.0, null);
		else if (mayLandAfterShave(grid, x, y, z)) relax(x, y, z, true, 0.0, null);
	}

	/** (x, y, z) 這個站位在不在查到的範圍裡。 */
	boolean inRegion(int x, int y, int z, boolean shaved) {
		return (shaved ? shavedCost : plainCost).containsKey(Goal.key(x, y, z));
	}

	/** 最多再做 {@code budget} 次正向展開；額度用完就停，下次呼叫接著做。 */
	public Verdict run(int budget) {
		int limit = work + budget;
		while (!reachedStart && work < limit) {
			if (scanning == null) {
				Rev n = open.poll();
				if (n == null) break;
				Double best = (n.shaved ? shavedCost : plainCost).get(Goal.key(n.x, n.y, n.z));
				if (best == null || n.cost > best) continue;
				if (!n.shaved && n.x == startX && n.y == startY && n.z == startZ) {
					reachedStart = true;
					break;
				}
				scanning = n;
				scanIndex = 0;
			}
			scan(limit);
		}
		if (reachedStart) return Verdict.REACHES_START;
		if (scanning == null && open.isEmpty() && !sawUnknown) return Verdict.CLOSED;
		return Verdict.UNDECIDED;
	}

	/** 接著掃 {@link #scanning} 周圍的候選來處，展開次數到 {@code limit} 就先停。 */
	private void scan(int limit) {
		Rev n = scanning;
		// 比摔落上限更高的落差只有落進水裡才合法
		int above = grid.cell(n.x, n.y, n.z).isWater() ? drop : maxFall;
		int side = 2 * REACH + 1;
		int layers = RISE + above + 1;
		int total = side * side * layers;
		while (scanIndex < total) {
			if (work >= limit) return;
			int i = scanIndex++;
			int cx = n.x - REACH + i % side;
			int cz = n.z - REACH + i / side % side;
			int cy = n.y - RISE + i / (side * side);
			if (standsPlain(cx, cy, cz)) consider(cx, cy, cz, false, n);
			else if (mayLandAfterShave(grid, cx, cy, cz)) consider(cx, cy, cz, true, n);
		}
		scanning = null;
	}

	private void consider(int cx, int cy, int cz, boolean shaved, Rev n) {
		for (PathStep st : moves(cx, cy, cz, shaved)) {
			if (st.toX() == n.x && st.toY() == n.y && st.toZ() == n.z && landsShaved(st) == n.shaved) {
				relax(cx, cy, cz, shaved, n.cost + st.costTicks(), st);
			}
		}
	}

	private void relax(int x, int y, int z, boolean shaved, double cost, PathStep via) {
		Map<Long, Double> costs = shaved ? shavedCost : plainCost;
		long key = Goal.key(x, y, z);
		Double old = costs.get(key);
		if (old != null && old <= cost) return;
		costs.put(key, cost);
		if (via != null) (shaved ? shavedVia : plainVia).put(key, via);
		double h = guided ? Heuristic.estimate(new Goal.Block(x, y, z), startX, startY, startZ, rules.sprints()) : 0.0;
		open.add(new Rev(x, y, z, shaved, cost, cost + h, seq++));
	}

	/** (x, y, z) 這個站位的第一階段正向移動(每個站位只展開一次)。 */
	private List<PathStep> moves(int x, int y, int z, boolean shaved) {
		Map<Long, List<PathStep>> cache = shaved ? shavedMoves : plainMoves;
		long key = Goal.key(x, y, z);
		List<PathStep> cached = cache.get(key);
		if (cached != null) return cached;

		work++;
		int unknownBefore = rej.unloaded;
		List<PathStep> out = new ArrayList<>();
		ActionRules.expand(grid, rules, config, x, y, z, 0, Integer.MAX_VALUE / 2, false, shaved,
			config.enabledDrivers(), rej, out);
		if (rej.unloaded > unknownBefore) sawUnknown = true;
		cache.put(key, out);
		return out;
	}

	/** 這一步的終點是不是「削掉一格才站得進去」的站位(格子本來就站得住時和一般站位沒有差別)。 */
	private boolean landsShaved(PathStep st) {
		return Pathfinder.Session.landsOnSolid(st.kind())
			&& !grid.cell(st.toX(), st.toY(), st.toZ()).isWater()
			&& !standsPlain(st.toX(), st.toY(), st.toZ());
	}

	private boolean standsPlain(int x, int y, int z) {
		Cell feet = grid.cell(x, y, z);
		if (!feet.isKnown()) {
			sawUnknown = true;
			return false;
		}
		return !Double.isNaN(ActionRules.standSurfaceY(grid, x, y, z)) || feet.isWater() || feet.isClimbable();
	}

	/**
	 * 削掉一格才站得進去的必要條件：腳下有地板，腳與頭恰好一格被擋住({@code SHAVE_AND_STEP} 的兩個樣板都是這樣)。
	 * {@code ReverseProbeTest} 逐條正向移動驗證它沒有漏。
	 */
	static boolean mayLandAfterShave(NavGrid grid, int x, int y, int z) {
		Cell floor = grid.cell(x, y - 1, z);
		Cell feet = grid.cell(x, y, z);
		Cell head = grid.cell(x, y + 1, z);
		if (!floor.isKnown() || !feet.isKnown() || !head.isKnown()) return false;
		return floor.floorBelowFeet() && (!feet.passable() ^ !head.passable());
	}
}
