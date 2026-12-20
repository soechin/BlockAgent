package blockagent.core.nav;

import java.util.Arrays;

/**
 * 挖掘下界場：從目標反向做 Dijkstra，算每一格「到目標至少還要清掉多少實心格」的成本(挖的時間加上 {@link NavGrid#breakPenaltyTicks}
 * 經 {@link NavCosts#breakPenalty} 換算的加價)。准許開闢新通道的搜尋把它加在走路的下界({@link Heuristic})上，挖一格的加價才進得了
 * 估計值：路線非挖不可時，地表上的狀態不必全部展開一遍。
 * <p>
 * <b>什麼時候是下界</b>：一條路線的挖掘成本是每一步挖的格子加總。搜尋裡後面的步驟看得到前面挖開的格子({@link Pathfinder} 的
 * {@code viewAt})，經過自己先前挖開的格子不必再付一次；這裡卻照動工前的世界算，不知道走到某個節點之前挖開了什麼。從那個節點到目標的
 * 剩下那段路要經過之前挖開的格子時(例如在自己挖開的豎井裡往上墊)，場會多算那幾格，估計值比實際還要付的高，所以不保證找到的是最便宜的路。
 * 剩下那段路只經過動工前的格子時仍是下界，理由如下。這裡的模型只有一格一格的移動：
 * <ul>
 *   <li>往上一格(墊高、攀爬、上浮)：新的頭那一格；往下一格(往下挖、落下、下潛)：新的腳那一格。</li>
 *   <li>東南西北一格，可以同時上下一格(走、上下台階、挖過去、挖著上下一階)：新的腳與頭兩格。</li>
 *   <li>斜走一格：只在同一層，終點與兩個轉角的腳與頭都不必挖時才有，代價是 0(開路以外，搜尋裡唯一的斜向移動是不挖的斜走)。</li>
 * </ul>
 * 每一格要清掉的代價：整格實心({@link #solidCube})而且挖得掉的是挖的時間加上加價，挖不掉的不能進去；其餘(空氣、水、梯子、門、低地板、
 * 未載入)是 0。搜尋的每一個動作都拆得成上面這些移動：終點的腳與頭若是整格實心，那一步一定把它挖掉(或那個動作要它本來就空著)，
 * 落下、游泳、爬梯、填缺口、墊上台地經過的格子都要本來就空著，所以每一步實際付的挖掘成本不少於拆成的移動加總。
 * 走路的部分另由 {@link Heuristic} 估：每一步的成本是移動時間加上挖掘(乘危險倍數、加短暫加價都只會更大)，兩者分開取下界再相加仍是下界。
 * <p>
 * 不必算完：Dijkstra 照成本由小到大定下每一格，停下時還沒定下的格子都不小於佇列裡最小的成本({@link #at} 就回它)，什麼時候停都是下界。
 * 走進一大片同樣成本的區域(地表上的空氣)時停：那一片外面的格子不會更便宜，再算下去只是把同一個值填滿整片地表。
 * 開路({@link PathRules#builds})拿掉了挖一格的固定加價，不建。可以分次建({@link #advance})，格子與挖掘代價照用到才查。
 */
final class DigField {
	/**
	 * 同一個成本連續定下幾格就當成走進了一大片同樣成本的區域而停下(設計取捨：地表的空氣、目標旁邊不必挖就走得到的大片空間；
	 * 2,048 格約是一片 45 格見方的地面。封閉的空間(礦洞、凹槽、樹冠下、封死的小屋)比這小得多，算得完。
	 * 代價是比這更大的封閉空間(大洞穴)裡，空間外面的格子只拿到這一片的值)。
	 */
	static final int PLATEAU_CELLS = 2_048;
	/**
	 * 成本 0 的區域(不必挖就走得到目標的地方)定下幾格就停(設計取捨：目標在開闊地時場到處都是 0、沒有用，越早看出來越省；
	 * 封住目標的空間(小屋、凹槽、樹冠下、礦脈旁)都遠小於 256 格。代價是比這大的封閉空間裡的目標不建場，和沒有這個場時一樣)。
	 */
	static final int OPEN_CELLS = 256;
	/**
	 * 最多定下幾格(設計取捨：埋在 20 格深、橫向 20 格的礦，定到地表共 8,249 格(見 {@code DigFieldTest} 的輸出)，取 32,768 格留餘裕；
	 * 用到上限時運算量約一千多個節點)。
	 */
	static final int MAX_SETTLED = 32_768;
	/**
	 * 建場的運算量換算：多少格算一個搜尋節點(實測調校，見 {@code DigFieldTest} 的輸出：一格(查一次要清掉的代價或定下一格)
	 * 離線約 80–140 ns，搜尋一個節點約 6,400 ns，約 50 格抵一個節點。遊戲裡查挖掘加價要讀周圍的方塊，比離線貴，取 32 留一倍餘裕)。
	 */
	static final int CELLS_PER_NODE = 16;

	private static final long EMPTY = Long.MIN_VALUE;
	private static final double EPS = 1e-9;

	private final NavGrid grid;
	private final Goal goal;
	private final PathRules rules;
	/** 目標外框(含站在低地板上的那一格)。 */
	private final int gx0, gy0, gz0, gx1, gy1, gz1;

	// ---- 格子表：座標 → 編號(開放定址)，編號對到 dist、clear ----
	private long[] slotKeys = new long[1 << 14];
	private int[] slotIdx = new int[1 << 14];
	private int count;
	private int[] cx = new int[1 << 12];
	private int[] cy = new int[1 << 12];
	private int[] cz = new int[1 << 12];
	/** 到目標的最低成本(暫定)；還沒碰到是無限大。 */
	private double[] dist = new double[1 << 12];
	/** 這一格要清掉的代價；NaN 是還沒查。 */
	private double[] clear = new double[1 << 12];
	private boolean[] settled = new boolean[1 << 12];

	private int[] heapIdx = new int[1024];
	private double[] heapKey = new double[1024];
	private int heapSize;

	/** 下一個要查的目標外框格(依序撒種)；撒完是 -1。 */
	private int seedCursor;
	private int settledCount;
	private double plateauKey = Double.NaN;
	private int plateauRun;
	/** 建完時：還沒定下的格子都不小於這個值。 */
	private double floor;
	private boolean done;
	private int work;

	private DigField(NavGrid grid, Goal goal, PathRules rules, int[] goalBox) {
		this.grid = grid;
		this.goal = goal;
		this.rules = rules;
		this.gx0 = goalBox[0];
		this.gy0 = goalBox[1];
		this.gz0 = goalBox[2];
		this.gx1 = goalBox[3];
		this.gy1 = goalBox[4];
		this.gz1 = goalBox[5];
		Arrays.fill(slotKeys, EMPTY);
	}

	/**
	 * 這次搜尋用不用得到挖掘下界場；用得到就回傳還沒開始建的場，用不到回 null：規則不准挖、開路(沒有挖一格的固定加價)、
	 * 目標沒有固定範圍(整欄、遠離、開路的直線)，或目標的外框大到撒種就超過格數上限。
	 */
	static DigField prepare(NavGrid grid, Goal goal, PathRules rules) {
		if (!rules.breaks() || rules.builds()) return null;
		int[] g = goalBox(goal);
		if (g == null) return null;
		// 站在低地板上時腳在目標那一格的下面一格也算到了(ActionRules.reaches)
		g[1] -= 1;
		long box = (long) (g[3] - g[0] + 1) * (g[4] - g[1] + 1) * (g[5] - g[2] + 1);
		if (box > MAX_SETTLED) return null;
		return new DigField(grid, goal, rules, g);
	}

	/** 腳站上哪些格子算到的外框 {minX, minY, minZ, maxX, maxY, maxZ}；沒有固定範圍回 null。 */
	private static int[] goalBox(Goal goal) {
		return switch (goal) {
			case Goal.Block b -> new int[] {b.x(), b.y(), b.z(), b.x(), b.y(), b.z()};
			case Goal.Near n -> new int[] {n.x() - n.range(), n.y() - n.range(), n.z() - n.range(),
				n.x() + n.range(), n.y() + n.range(), n.z() + n.range()};
			// Goal.Beside.reached：腳或頭與方塊同格或貼著一面
			case Goal.Beside b -> new int[] {b.x() - 1, b.y() - 2, b.z() - 1, b.x() + 1, b.y() + 1, b.z() + 1};
			case Goal.Landing l -> {
				if (l.isEmpty()) yield null;
				int[] box = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
				for (long k : l.cells()) {
					include(box, (int) (k >> 38), (int) (k << 52 >> 52), (int) (k << 26 >> 38));
				}
				yield box;
			}
			case Goal.AnyOf any -> {
				int[] box = null;
				for (Goal part : any.goals()) {
					int[] p = goalBox(part);
					if (p == null) yield null;
					if (box == null) {
						box = p;
					} else {
						include(box, p[0], p[1], p[2]);
						include(box, p[3], p[4], p[5]);
					}
				}
				yield box;
			}
			case Goal.Within w -> goalBox(w.goal());
			case Goal.Column _, Goal.NearColumn _, Goal.Away _, Goal.Road _ -> null;
		};
	}

	private static void include(int[] box, int x, int y, int z) {
		box[0] = Math.min(box[0], x);
		box[1] = Math.min(box[1], y);
		box[2] = Math.min(box[2], z);
		box[3] = Math.max(box[3], x);
		box[4] = Math.max(box[4], y);
		box[5] = Math.max(box[5], z);
	}

	boolean done() {
		return done;
	}

	/** 建完而且到處都是 0：目標不必挖就走得到一大片地方，加上去不會改變任何估計值。 */
	boolean trivial() {
		return done && floor <= 0.0;
	}

	/** 建完時還沒定下的格子的值(到處都不小於它；供量測)。 */
	double floor() {
		return floor;
	}

	/** 定下的格數(供量測)。 */
	int settledCells() {
		return settledCount;
	}

	/** 到目前為止建場做了幾格的運算量(查要清掉的代價與定下一格各算一格)。 */
	int work() {
		return work;
	}

	/** 到目前為止的運算量換算成幾個搜尋節點(無條件進位)。 */
	int chargedNodes() {
		return (work + CELLS_PER_NODE - 1) / CELLS_PER_NODE;
	}

	/**
	 * 最多做到 {@code nodes} 個搜尋節點的運算量(每個節點 {@link #CELLS_PER_NODE} 格)，回傳這次多算了幾個節點。
	 * 運算量從頭累計再換算成節點，所以分幾次做，累計的節點數都一樣。
	 */
	int advance(int nodes) {
		int before = chargedNodes();
		long limit = ((long) before + Math.max(1, nodes)) * CELLS_PER_NODE;
		while (!done && work < limit) {
			if (seedCursor >= 0) seedNext();
			else settleNext();
		}
		return chargedNodes() - before;
	}

	/** 一口氣建完(離線量測用)。 */
	void build() {
		while (!done) advance(1 << 20);
	}

	/** (x, y, z) 到目標至少還要清掉的代價(tick)；還沒建完時是 0，挖不穿挖不動的方塊就到不了時是無限大。 */
	double at(int x, int y, int z) {
		if (!done) return 0.0;
		int i = find(x, y, z);
		return i >= 0 && settled[i] ? dist[i] : floor;
	}

	/** 撒種：目標外框裡腳站上去就算到的格子成本是 0。 */
	private void seedNext() {
		int w = gx1 - gx0 + 1, h = gy1 - gy0 + 1, d = gz1 - gz0 + 1;
		int i = seedCursor;
		if (i >= w * h * d) {
			seedCursor = -1;
			return;
		}
		seedCursor++;
		work++;
		int x = gx0 + i / (h * d), y = gy0 + (i / d) % h, z = gz0 + i % d;
		if (!ActionRules.reaches(goal, grid.cell(x, y, z), x, y, z)) return;
		relax(x, y, z, 0.0);
	}

	/** 定下一格：從它往回放鬆所有能一步走到它的格子。 */
	private void settleNext() {
		if (heapSize == 0 || settledCount >= MAX_SETTLED) {
			finish();
			return;
		}
		int v = heapIdx[0];
		double key = heapKey[0];
		if (settled[v] || key > dist[v]) {
			pop();
			return;
		}
		if (key - plateauKey <= EPS) {
			if (++plateauRun >= (key <= 0.0 ? OPEN_CELLS : PLATEAU_CELLS)) {
				finish();
				return;
			}
		} else {
			plateauKey = key;
			plateauRun = 1;
		}
		pop();
		work++;
		settled[v] = true;
		settledCount++;
		int vx = cx[v], vy = cy[v], vz = cz[v];
		// 往上一格到 v：新的頭那一格；往下一格到 v：新的腳那一格
		relax(vx, vy - 1, vz, key + clearAt(vx, vy + 1, vz));
		relax(vx, vy + 1, vz, key + clearAt(vx, vy, vz));
		// 東南西北一格(可同時上下一格)到 v：新的腳與頭
		double body = clearAt(vx, vy, vz) + clearAt(vx, vy + 1, vz);
		for (int[] c : ActionRules.CARDINALS) {
			for (int dy = -1; dy <= 1; dy++) relax(vx - c[0], vy - dy, vz - c[1], key + body);
		}
		// 斜走到 v：同一層、終點與兩個轉角都不必挖才有，代價 0
		if (body == 0.0) {
			for (int[] d : ActionRules.DIAGONALS) {
				int ux = vx - d[0], uz = vz - d[1];
				if (clearAt(vx, vy, uz) + clearAt(vx, vy + 1, uz) != 0.0) continue;
				if (clearAt(ux, vy, vz) + clearAt(ux, vy + 1, vz) != 0.0) continue;
				relax(ux, vy, uz, key);
			}
		}
	}

	/** 停下：還沒定下的格子都不小於佇列裡最小的成本。 */
	private void finish() {
		while (heapSize > 0 && (settled[heapIdx[0]] || heapKey[0] > dist[heapIdx[0]])) pop();
		floor = heapSize == 0 ? Double.POSITIVE_INFINITY : heapKey[0];
		done = true;
	}

	private void relax(int x, int y, int z, double nd) {
		if (nd == Double.POSITIVE_INFINITY) return;
		int u = slot(x, y, z);
		if (!settled[u] && nd < dist[u]) {
			dist[u] = nd;
			push(u, nd);
		}
	}

	/** (x, y, z) 那一格要清掉的代價(查過就記下來)。 */
	private double clearAt(int x, int y, int z) {
		int i = slot(x, y, z);
		double c = clear[i];
		if (Double.isNaN(c)) {
			work++;
			c = clearCost(grid, rules, x, y, z);
			clear[i] = c;
		}
		return c;
	}

	/**
	 * 一格要清掉的最低代價：整格實心({@link #solidCube})而且挖得掉的是挖的時間加上加價，挖不掉的是無限大(不能進去)，其餘是 0。
	 * 挖得掉的條件與代價照 {@code ActionRules} 挖掘動作的寫法(那裡另外還有岩漿、門的限制，只會更嚴)。
	 */
	static double clearCost(NavGrid grid, PathRules rules, int x, int y, int z) {
		Cell c = grid.cell(x, y, z);
		if (!solidCube(c)) return 0.0;
		if (!c.breakable() || !Double.isFinite(c.breakTicks()) || !grid.canBreak(x, y, z)) return Double.POSITIVE_INFINITY;
		return c.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(x, y, z));
	}

	/**
	 * 整格實心：腳或頭在這一格的動作一定要先挖掉它。已載入、不可通行、不是門、不是水岩漿梯子，而且碰撞箱從底到頂(比低地板高)。
	 * 柵欄這類以外的部分方塊一律當成不必挖(只會讓下界更低)。
	 */
	static boolean solidCube(Cell c) {
		if (!c.isKnown() || c.passable() || c.isWater() || c.isLava() || c.isClimbable() || c.isDoorLike() || c.lowFloor()) return false;
		return c.solidSupport() && c.minY() <= 0.0 && c.maxY() >= 1.0;
	}

	// ---- 格子表 ----

	private static int hash(long key) {
		long h = key * 0x9E3779B97F4A7C15L;
		return (int) (h ^ (h >>> 32));
	}

	/** 已經在表裡的格子的編號；沒有回 -1。 */
	private int find(int x, int y, int z) {
		long key = Goal.key(x, y, z);
		int mask = slotKeys.length - 1;
		for (int s = hash(key) & mask; ; s = (s + 1) & mask) {
			long k = slotKeys[s];
			if (k == EMPTY) return -1;
			if (k == key) return slotIdx[s];
		}
	}

	/** 格子的編號；第一次碰到時加進表裡。 */
	private int slot(int x, int y, int z) {
		long key = Goal.key(x, y, z);
		int mask = slotKeys.length - 1;
		int s = hash(key) & mask;
		while (true) {
			long k = slotKeys[s];
			if (k == key) return slotIdx[s];
			if (k == EMPTY) break;
			s = (s + 1) & mask;
		}
		int i = count++;
		if (i == dist.length) grow();
		cx[i] = x;
		cy[i] = y;
		cz[i] = z;
		dist[i] = Double.POSITIVE_INFINITY;
		clear[i] = Double.NaN;
		slotKeys[s] = key;
		slotIdx[s] = i;
		if (count * 2 > slotKeys.length) rehash();
		return i;
	}

	private void grow() {
		int n = dist.length * 2;
		cx = Arrays.copyOf(cx, n);
		cy = Arrays.copyOf(cy, n);
		cz = Arrays.copyOf(cz, n);
		dist = Arrays.copyOf(dist, n);
		clear = Arrays.copyOf(clear, n);
		settled = Arrays.copyOf(settled, n);
	}

	private void rehash() {
		long[] oldKeys = slotKeys;
		int[] oldIdx = slotIdx;
		slotKeys = new long[oldKeys.length * 2];
		slotIdx = new int[oldKeys.length * 2];
		Arrays.fill(slotKeys, EMPTY);
		int mask = slotKeys.length - 1;
		for (int j = 0; j < oldKeys.length; j++) {
			if (oldKeys[j] == EMPTY) continue;
			int s = hash(oldKeys[j]) & mask;
			while (slotKeys[s] != EMPTY) s = (s + 1) & mask;
			slotKeys[s] = oldKeys[j];
			slotIdx[s] = oldIdx[j];
		}
	}

	// ---- 最小堆(允許重複，取出時略過過期的) ----

	private void push(int idx, double key) {
		if (heapSize == heapIdx.length) {
			heapIdx = Arrays.copyOf(heapIdx, heapSize * 2);
			heapKey = Arrays.copyOf(heapKey, heapSize * 2);
		}
		int i = heapSize++;
		while (i > 0) {
			int p = (i - 1) >>> 1;
			if (heapKey[p] <= key) break;
			heapIdx[i] = heapIdx[p];
			heapKey[i] = heapKey[p];
			i = p;
		}
		heapIdx[i] = idx;
		heapKey[i] = key;
	}

	private void pop() {
		int lastIdx = heapIdx[--heapSize];
		double lastKey = heapKey[heapSize];
		int i = 0;
		while (true) {
			int l = 2 * i + 1;
			if (l >= heapSize) break;
			int r = l + 1;
			int m = r < heapSize && heapKey[r] < heapKey[l] ? r : l;
			if (heapKey[m] >= lastKey) break;
			heapIdx[i] = heapIdx[m];
			heapKey[i] = heapKey[m];
			i = m;
		}
		heapIdx[i] = lastIdx;
		heapKey[i] = lastKey;
	}
}
