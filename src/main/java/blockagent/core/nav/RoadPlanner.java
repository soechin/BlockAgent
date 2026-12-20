package blockagent.core.nav;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 開路({@code make_path})排路：水平固定在 {@link RoadLine} 的直線上，每一步往前一欄；只決定每一欄的高度與那一步怎麼施工。
 * <p>
 * 狀態是「第幾欄 × 腳的高度」，一欄一欄往前推(動態規劃，不用 A*、不用估計值)。一個狀態往下一欄的走法照開路的規則展開
 * ({@link ActionRules#expand}：擋住的挖掉、沒地的補上、危險邊補成 3 格寬、岩漿堵住、岩漿塊換掉)，只留落在下一欄、
 * 高低差不超過一格、做完走得回去的那幾步({@link #oneWay})。斜向的一步排不出來時改走兩步正向，經過兩欄之間的轉角({@link #viaCorner})。展開時疊上這條路最近幾步的挖放({@link #OVERLAY_STEPS})。價錢是那一步的時間(走、挖、放)
 * 加上離斜線的格數乘 {@link #OFF_SLOPE_TICKS}：坡平均好走，一格高的小丘照樣走上去，不必挖一排。
 * <p>
 * 結果照 {@link SearchResult} 回報：開到目的地是 {@code REACHED}；一次最多往前排 {@link #HORIZON} 欄，排滿了或下一欄沒載入時
 * 停在那裡，只留前 {@link #KEEP} 欄回報 {@code PARTIAL}，走到再接著排({@link #near})；下一欄任何高度都排不出步驟時，
 * 排到擋住之前那一欄，回報 {@code PARTIAL}，人站在擋住之前再排一次，回報 {@code NO_PATH}，{@code phase1StopReason} 寫著停在哪、被什麼擋住(搜尋擋下的次數照 {@link ActionRules.Rejections} 附上)。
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
	 * 腳的高度最多離斜線幾格。限住每一欄要看的高度(最多 2 × 上限 + 1 個，排路的時間跟著變)，也限住一次只排 {@link #HORIZON} 欄時，
	 * 排滿那一欄選的最便宜高度能離斜線多遠：後面看不到的那段要回到斜線的台階不會多到排不下。
	 * <p>
	 * 實測調校(離線重放 {@code ManyRoadsReplayTest} 的 33 條與 {@code FortressRoadReplayTest} 的 3 條，加上第 2 條改到遊戲情境現在的目的地
	 * 347,67,-41；排路時間的量法同 {@link #HORIZON})：
	 * <ul>
	 * <li>堡壘第 3 條(680 欄)上限 4、5、7–9 開到；6 停在 -629,-135(沒有地板)，10 以上在終點前 50 欄往下偏離斜線(上限 10 時到斜線下 10 格)，最後幾欄爬不回目的地高度、
	 * 被堡壘方塊擋住，停在 -674,-144(太陡)。整條一次排完時 10、16、不設上限都開到：上限越寬，排滿那一欄選的高度離斜線越遠，這是只看 48 欄的代價。
	 * 堡壘第 2 條上限 4、5 停在半路，6 以上開到。{@code ManyRoadsReplayTest} 上限 7 以上都開到同樣 22 條，4–6 少 1 條。</li>
	 * <li>開到的路裡從終點再開回起點要動工或開不回去的：7–9 只有堡壘第 3 條(回程放 12 格)；10、12 換成另 1 條，16 以上 2 條；
	 * 4 有 2 條(1 條回程開不回起點)。岩石裡的垂直轉彎 4 與 16 以上各有 1 條。
	 * 各上限都開到的 22 條挖放：4 / 8 / 16 挖 2375 / 2262 / 2210、放 3205 / 3192 / 3187(挖相差 7%，放不到 1%)。</li>
	 * <li>單次排路最長 / 九成 / 中位數：上限 4 是 117 / 76 / 35 ms、6 是 149 / 98 / 41、<b>8 是 199 / 118 / 51</b>、10 是 262 / 130 / 60、
	 * 12 是 308 / 143 / 69、16 是 413 / 167 / 78、不設上限 597 / 189 / 95。</li>
	 * <li>代價：堡壘第 2 條到 347,67,-41 要上限 24 以上才開到(往下挖到斜線下 22 格、在 y=50 左右走 60 多欄再爬 31 階上去，溝沒有填)，
	 * 20 以下停在溝附近(8 停在 188,-22：會切斷通道)；{@code 2 346,58,-27>208,89,16} 只看 48 欄時任何上限都開不到，上限越寬只是停得越後面。</li>
	 * </ul>
	 * 取 8：堡壘三條都開到的 7–9 的中間(6、10 各少堡壘第 3 條)。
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
	/** 停下原因的開頭：這一次排滿了 {@link #HORIZON} 欄，只留前 {@link #KEEP} 欄，走到再接著排(和 {@code unloaded} 一樣不算失敗)。 */
	public static final String HORIZON_STOP = "horizon";

	/**
	 * 一次排路最多往前排幾欄(從人站的那一欄起算，經過轉角的兩步算一欄)。排滿了就停在那一欄，只留前 {@link #KEEP} 欄、走到再接著排，
	 * 不再一路排到載入範圍的邊上：排路在遊戲主執行緒上同步算，排多遠原本跟著視距走(視距 5 區塊約 60 欄、16 區塊約 250 欄)，
	 * 每次卻只走二十幾欄就重排(停下來插火把)。開路水平固定在直線上，斜線與到不到得了終點的高度不靠往前看，要往前看的是近處的地形。
	 * <p>
	 * 實測調校(離線重放 {@code ManyRoadsReplayTest} 的 33 條與 {@code FortressRoadReplayTest} 的 3 條，同一台機器連續跑，熱身後每次排路取
	 * 3 次裡最短的時間；對照是不設上限、整條一次排完，36 條開到 25 條)：
	 * <ul>
	 * <li>只設上限、排到的整段照走：排滿那一欄沒有往後看，常選到幾欄後走不下去的高度。上限 16 / 24 / 32 / 48 / 64 欄開到
	 * 19 / 22 / 23 / 22 / 25 條，停下或開到的結果和對照不同的 9 / 7 / 4 / 5 / 2 條。所以排到的只留前 {@link #KEEP} 欄。</li>
	 * <li>留前 24 欄：上限 40 到 160 欄都開到 25 條，開到的路挖放沒有變多(上限 48 欄：挖少 2.5%、放少 1.9%)。單次最長 / 九成 / 中位數是 40 欄 219 / 96 / 47 ms、
	 * <b>48 欄 204 / 123 / 54 ms</b>、64 欄 381 / 173 / 83 ms、96 欄 350 / 254 / 113 ms；照遊戲原本的做法(排到載入邊上、走 24 欄重排)，
	 * 視距 5 區塊(排到 60 欄)是 348 / 168 / 75 ms，16 區塊(250 欄)是 836 / 701 / 195 ms。48 欄以下最長的那幾次都是同一處直線穿過通道、
	 * 切斷後重排十幾次({@link #PASSAGE_ROUNDS})，再縮短也不會更短；取 48，比 40 多往後看 8 欄。</li>
	 * <li>代價：{@code 2 346,58,-27>208,89,16} 在空中要往上爬，路照最便宜的走法平鋪、離斜線越來越遠，離斜線超過上限的死路要上限 96 欄
	 * 以上才看得到，48 欄時停在 288,-9(空中要往上)；不設上限時看得到、停在 229,9 被堡壘的方塊整面擋住的地方。兩者都開不到目的地。
	 * 照上面模擬的遊戲原本做法，視距 5 區塊時也停在空中(283,-7)。</li>
	 * </ul>
	 */
	static final int HORIZON = 48;

	/**
	 * 排到看不到的地方(排滿 {@link #HORIZON} 欄或下一欄沒載入)而停下的計畫只留前幾欄({@link #near})，後面 {@link #HORIZON} − KEEP 欄
	 * 是用來往前看的(設計取捨：和遊戲裡停下來插火把前大約走的欄數相當，堡壘第 3 條 691 欄排了 29 次，所以重排次數不因此變多；
	 * 留得越少重排越多。量測方法見 {@link #HORIZON}：上限 32 欄留 16 欄、48 欄留 32 欄，結果和 48 欄留 24 欄一樣，單次最長 223、206 ms)。
	 */
	static final int KEEP = 24;

	/**
	 * 排出來的路切斷了原本走得通的地方時，最多排幾次(含第一次)。每一次都把上一次切斷處的改動格列為不准動，同一處不會再用同一批格子；
	 * 一欄最多看 2 × {@link #OFF_SLOPE_LIMIT} + 1 個高度，一處交叉每換一個高度至少用掉一次，這個次數夠一處交叉把每個高度都試過
	 * (離線實測：{@code ManyRoadsReplayTest} 的路最多用到 5 次，地獄堡壘第 3 條 680 欄用到 4 次)。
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
		Map<Long, PassageGuard.Cut> forbidden = new HashMap<>();
		Run run = new Run();
		boolean deferTail = true;
		int expanded = 0;
		for (int round = 1; ; round++) {
			if (detail != null) detail.clear();
			Tally tally = new Tally();
			SearchResult r = layout(grid, sx, sy, sz, road, rules, config, detail, forbidden, expanded, tally, run);
			expanded = r.stats().expandedNodes();
			if (!r.hasPath()) return r;
			List<PassageGuard.Cut> cuts = PassageGuard.check(grid, r.steps(), rules, config);
			if (cuts.isEmpty()) return near(grid, line, r, rules, config);
			List<PassageGuard.Cut> now = new ArrayList<>();
			List<PassageGuard.Cut> later = new ArrayList<>();
			boolean tailOpen = deferTail && r.status() == SearchResult.Status.PARTIAL;
			for (PassageGuard.Cut c : cuts) (tailOpen && nearTail(line, r.steps().getLast(), c) ? later : now).add(c);
			if (now.isEmpty()) {
				int k = first(later).step();
				if (k > 0) return near(grid, line, truncated(r, k, r.status(), r.phase1StopReason()), rules, config);
				// 切斷前面一步都沒有：從這裡再排還是同一個尾端，沒有下一段會接回去，當成開完的世界判斷
				deferTail = false;
				now = later;
			}
			if (round == PASSAGE_ROUNDS) {
				PassageGuard.Cut c = first(now);
				PathStep st = r.steps().get(c.step());
				String why = "blocked at " + st.toX() + "," + st.toY() + "," + st.toZ() + ": "
					+ new ActionRules.Why(st.kind(), st.toX(), st.toY(), st.toZ(), RULE_CUTS_PASSAGE, c.cell()[0], c.cell()[1], c.cell()[2])
					+ " " + c.apart() + " (" + PASSAGE_ROUNDS + " plans tried, each kept off the cells the one before would cut with);" + counts(tally.rej)
					+ " one_way=" + tally.oneWay + " " + CUTS + "=" + tally.cuts;
				return truncated(r, c.step(), c.step() > 0 ? SearchResult.Status.PARTIAL : SearchResult.Status.NO_PATH, why);
			}
			Set<Long> added = new HashSet<>();
			for (PassageGuard.Cut c : now) {
				for (long k : c.cells()) {
					if (forbidden.putIfAbsent(k, c) == null) added.add(k);
				}
			}
			run.dirty = affected(line, added);
			run.prevEnd = tally.end;
			run.prevOneWay = tally.oneWay;
			run.prevCuts = tally.cuts;
			set(run.prevRej, tally.rej);
			run.prevResult = r;
			run.prevDetail = detail == null ? null : new ArrayList<>(detail);
		}
	}

	/**
	 * 排到看不到的地方({@link #HORIZON_STOP}、{@code unloaded})而停下的計畫只留前 {@link #KEEP} 欄：後面那幾欄是留來看前面的，
	 * 走到第 {@link #KEEP} 欄再從那裡往前排，每一欄採用時都看過後面至少 {@link #HORIZON} − {@link #KEEP} 欄(看得到的範圍內)。
	 * 留下的這一段單獨開完也不能切斷原本走得通的地方：整段計畫沒有切斷，是後面的步驟把前面暫時切開的地方接回去，
	 * 只走前段就會留下切斷，所以截在那處切斷之前(同 {@link #plan} 對計畫尾端的處理)；截到一步都不剩就整段照走。
	 * 擋住而停下的計畫(停下那一欄就是要回報的地方)與開到的計畫照原樣。
	 */
	static SearchResult near(NavGrid grid, RoadLine line, SearchResult r, PathRules rules, SearchConfig config) {
		String why = r.phase1StopReason();
		if (r.status() != SearchResult.Status.PARTIAL || why == null || !(why.startsWith(HORIZON_STOP + " ") || why.startsWith("unloaded "))) return r;
		List<PathStep> steps = r.steps();
		int k = steps.size();
		int columns = 0;
		for (int i = 0; i < steps.size(); i++) {
			PathStep st = steps.get(i);
			boolean forward = st.toX() != st.fromX() || st.toZ() != st.fromZ();
			// 經過轉角的兩步，第一步落在轉角上、不在線上，第二步才算到下一欄
			if (forward && line.indexOf(st.toX(), st.toZ()) >= 0 && ++columns == KEEP) {
				k = i + 1;
				break;
			}
		}
		if (k == steps.size()) return r;
		for (List<PassageGuard.Cut> cuts = PassageGuard.check(grid, steps.subList(0, k), rules, config); !cuts.isEmpty();
			 cuts = PassageGuard.check(grid, steps.subList(0, k), rules, config)) {
			k = first(cuts).step();
			if (k == 0) return r;
		}
		PathStep end = steps.get(k - 1);
		String kept = HORIZON_STOP + " at " + end.toX() + "," + end.toY() + "," + end.toZ() + ": keeps " + KEEP + " columns of a plan looking up to " + HORIZON
			+ " ahead (" + why.substring(0, why.indexOf(' ')) + " there);" + why.substring(why.indexOf(';') + 1);
		return truncated(r, k, SearchResult.Status.PARTIAL, kept);
	}

	/**
	 * 第 i 欄往第 i+1 欄展開的走法，挖放離這兩欄水平最多幾欄：一步的挖放(出發那格的頭頂、落腳那格、斜走的轉角、落腳兩側的路邊、
	 * 旁邊的岩漿與頭上的封口)離這一步的起點或終點不超過一欄；起點或終點本身不在這兩欄上時(經過轉角的兩步、人不在線上時的第一步)
	 * 離其中一欄一欄，合計兩欄(離線實測：{@code ManyRoadsReplayTest} 與地獄堡壘三條路每個候選走法的最大值也是 2)。
	 */
	private static final int STEP_REACH = 2;

	/**
	 * 哪幾欄往下一欄的展開會讀到 {@code cells}：第 k 欄往第 k+1 欄的走法只動得到離這兩欄 {@link #STEP_REACH} 內的格子，
	 * 所以第 k 欄或第 k+1 欄離某格不超過 {@link #STEP_REACH} 時，第 k 欄的展開可能和上一次不同；其餘各欄的展開讀的格子一樣。
	 */
	private static boolean[] affected(RoadLine line, Set<Long> cells) {
		boolean[] near = new boolean[line.size() + 1];
		for (long k : cells) {
			int x = (int) (k >> 38), z = (int) (k << 26 >> 38);
			for (int j = 0; j < line.size(); j++) {
				if (Math.max(Math.abs(line.x(j) - x), Math.abs(line.z(j) - z)) <= STEP_REACH) near[j] = true;
			}
		}
		boolean[] dirty = new boolean[line.size()];
		for (int j = 0; j < line.size(); j++) dirty[j] = near[j] || near[j + 1];
		return dirty;
	}

	/** 排路排到第 i 欄(還沒往下一欄展開)時的狀態與數字，重排時從這裡接著排。 */
	private record Snapshot(Map<Integer, State> layer, int oneWay, int cuts, ActionRules.Rejections rej) {
	}

	/**
	 * 同一次 {@link #plan} 裡幾次排路之間沿用的東西：上一次排到各欄時的狀態({@link #memo})、這一次新列為不准動的格子會影響哪幾欄的展開
	 * ({@link #dirty})、上一次排出的結果，與接回時換掉的狀態({@link #grafts})。
	 *
	 * <p>重排不整條重排，依據：排路一欄一欄往前推，第 k 欄往第 k+1 欄的展開只讀第 k 欄的狀態({@link #converged} 列的那幾樣)
	 * 與離這兩欄 {@link #STEP_REACH} 內的格子。這一次和上一次只差新列為不准動的格子，所以某一欄的狀態和上一次一樣、
	 * 而它到下一個讀得到新格子的欄({@link #affected})之間的欄，展開出來都和上一次一樣，直接沿用上一次那幾欄的狀態，
	 * 從讀得到新格子的那一欄接著排；第一欄的狀態一定一樣，所以第一個讀得到新格子的欄之前都不重排。排到某一欄又和上一次一樣、
	 * 後面再也沒有讀得到新格子的欄，結果就是上一次的結果。
	 */
	private static final class Run {
		private final Map<Integer, Snapshot> memo = new HashMap<>();
		/** 接回上一次結果時，上一次那一欄的狀態換成這一次的(後面各欄的狀態還連著上一次的，走回頭時照這裡換過去)。 */
		private final Map<State, State> grafts = new IdentityHashMap<>();
		/** 第一次排路是 null(沒有上一次可沿用)。 */
		private boolean[] dirty;
		private State prevEnd;
		private int prevOneWay;
		private int prevCuts;
		private final ActionRules.Rejections prevRej = new ActionRules.Rejections();
		private SearchResult prevResult;
		private List<String> prevDetail;
	}

	/**
	 * 第 {@code i} 欄這一次的狀態和上一次的一樣：同一組高度、落地與否一樣、最近 {@link #CONVERGE_BACK} 欄的步驟一樣，每個高度的價錢差同一個數。
	 * 一欄往下一欄的展開只讀這些(落點、價錢的相對大小、疊上最近 {@link #OVERLAY_STEPS} 步的挖放、挖不挖到走過的地板，
	 * 挖得到的地板都在最近幾欄，見 {@link #CONVERGE_BACK})與這一欄附近的格子，所以附近沒有新列為不准動的格子({@link Run#dirty})時，
	 * 展開出的下一欄也和上一次的一樣。
	 */
	private static boolean converged(Run run, Map<Integer, State> layer, int i) {
		Snapshot old = run.memo.get(i);
		if (old == null || !old.layer().keySet().equals(layer.keySet())) return false;
		Double delta = null;
		for (Map.Entry<Integer, State> e : layer.entrySet()) {
			State a = e.getValue(), b = old.layer().get(e.getKey());
			if (a.arrivedOnSolid() != b.arrivedOnSolid() || !sameRecent(run, a, b, i - CONVERGE_BACK)) return false;
			double d = a.cost() - b.cost();
			if (delta == null) delta = d;
			else if (d != delta) return false;
		}
		return true;
	}

	/**
	 * 第 {@code i} 欄和上一次的一樣({@link #converged})：上一次第 i 欄的狀態換成這一次的({@link Run#grafts})，上一次第 i 欄以後
	 * 各欄的計數換成這一次第 i 欄的起算。之後上一次第 i 欄以後排過的欄都當成這一次排的沿用。
	 */
	private static void graft(Run run, Map<Integer, State> layer, int i, int oneWay, int cuts, ActionRules.Rejections rej) {
		Snapshot old = run.memo.get(i);
		int dOneWay = oneWay - old.oneWay(), dCuts = cuts - old.cuts();
		ActionRules.Rejections dRej = copy(rej);
		subtract(dRej, old.rej());
		for (Map.Entry<Integer, Snapshot> e : run.memo.entrySet()) {
			if (e.getKey() <= i) continue;
			Snapshot o = e.getValue();
			ActionRules.Rejections r = copy(o.rej());
			add(r, dRej);
			e.setValue(new Snapshot(o.layer(), o.oneWay() + dOneWay, o.cuts() + dCuts, r));
		}
		for (Map.Entry<Integer, State> e : layer.entrySet()) run.grafts.put(old.layer().get(e.getKey()), e.getValue());
		run.memo.put(i, new Snapshot(layer, oneWay, cuts, copy(rej)));
		run.prevOneWay += dOneWay;
		run.prevCuts += dCuts;
		add(run.prevRej, dRej);
	}

	/** 第 i 欄以後到上一次排完都沒有新列為不准動的格子：上一次的結果就是這一次的，路線照接回過的狀態走回頭。 */
	private static SearchResult spliced(Run run, Goal.Road road, int expanded, int sx, int sy, int sz, SearchConfig config, Tally tally, List<String> detail) {
		// 停下那一欄在接回那一欄之後，各狀態被什麼擋下也和上一次一樣
		if (detail != null && run.prevDetail != null) detail.addAll(run.prevDetail);
		State end = latest(run, run.prevEnd);
		tally.end = end;
		tally.oneWay = run.prevOneWay;
		tally.cuts = run.prevCuts;
		add(tally.rej, run.prevRej);
		String why = run.prevResult.phase1StopReason();
		if (why != null && why.startsWith(TOO_STEEP + " ")) why = blocked(TOO_STEEP, road.toX(), road.toY(), road.toZ(), tally.rej);
		else if (why != null) why = why.replaceFirst(" one_way=-?\\d+ " + CUTS + "=-?\\d+$", " one_way=" + tally.oneWay + " " + CUTS + "=" + tally.cuts);
		return result(run.prevResult.status(), why, chain(run, end), cost(run, end), expanded, sx, sy, sz, tally.rej, config);
	}

	/**
	 * 比對兩個狀態時往回比幾欄的步驟。展開時讀的走過的路有兩樣：疊上最近 {@link #OVERLAY_STEPS} 步的挖放，與挖不挖到走過的地板
	 * ({@code digsEarlierFloor})。第 k 欄展開的挖放離第 k 欄不超過 {@link #STEP_REACH} + 1 欄，走到第 j 欄那一步的地板離第 j 欄不超過一欄(轉角)，
	 * 直線上第 j 欄離第 k 欄 k - j 欄，挖得到的只有 j ≥ k - {@link #STEP_REACH} - 2 的地板；從第 i 欄起接著展開(k ≥ i)時，
	 * 往回比到第 i - 4 欄就涵蓋兩樣。
	 */
	private static final int CONVERGE_BACK = Math.max(OVERLAY_STEPS, STEP_REACH + 2);

	/** {@code a}、{@code b} 往回到第 {@code from} 欄為止的步驟一樣。 */
	private static boolean sameRecent(Run run, State a, State b, int from) {
		while (a != null && b != null && (a.index() >= from || b.index() >= from)) {
			if (a.index() != b.index() || a.y() != b.y() || !Objects.equals(a.step(), b.step())) return false;
			a = back(run, a);
			b = back(run, b);
		}
		return a == null == (b == null);
	}

	/** 往回一步(接回過的狀態照 {@link Run#grafts} 換成這一次的)。 */
	private static State back(Run run, State s) {
		return s.parent() == null ? null : latest(run, s.parent());
	}

	/** 接回過的狀態換成最新的(同一欄可能在幾次重排各接回一次)。 */
	private static State latest(Run run, State s) {
		for (State g = run.grafts.get(s); g != null; g = run.grafts.get(s)) s = g;
		return s;
	}

	private static ActionRules.Rejections copy(ActionRules.Rejections from) {
		ActionRules.Rejections r = new ActionRules.Rejections();
		add(r, from);
		return r;
	}

	private static void set(ActionRules.Rejections to, ActionRules.Rejections from) {
		subtract(to, copy(to));
		add(to, from);
	}

	private static void subtract(ActionRules.Rejections to, ActionRules.Rejections from) {
		to.protectedBlock -= from.protectedBlock;
		to.noScaffold -= from.noScaffold;
		to.danger -= from.danger;
		to.breath -= from.breath;
		to.unloaded -= from.unloaded;
		to.fallLimit -= from.fallLimit;
		to.missingMaterial -= from.missingMaterial;
		to.missingTool -= from.missingTool;
	}

	/**
	 * 走到 {@code s} 的價錢。沿用上一次排的欄時，狀態的價錢是照上一次的起算(和這一次差一個數，見 {@link #converged})，
	 * 所以照每一步加上的價錢(狀態和它真正的上一個狀態相減)一路加回來。
	 */
	private static double cost(Run run, State s) {
		if (run.grafts.isEmpty()) return s.cost();
		double cost = 0;
		for (State c = s; c != null && c.parent() != null; c = back(run, c)) cost += c.cost() - c.parent().cost();
		return cost;
	}

	/** 排一次路(不看切斷)時順便數的：展開擋下的次數、判成單向的步數、碰到不准動的格子而排掉的步數。 */
	private static final class Tally {
		private final ActionRules.Rejections rej = new ActionRules.Rejections();
		private int oneWay;
		private int cuts;
		/** 排出的路線最後那個狀態(沒有路線是 null)。 */
		private State end;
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
	private static SearchResult truncated(SearchResult r, int k, SearchResult.Status status, String why) {
		List<PathStep> kept = r.steps().subList(0, k);
		return r.withSteps(kept.isEmpty() && status == SearchResult.Status.PARTIAL ? SearchResult.Status.NO_PATH : status, why, kept);
	}

	/**
	 * 照直線排一次路：不准動 {@code forbidden} 裡的格子({@link Goal#key})，不看整條路開完有沒有切斷({@link #plan} 排完再看)。
	 * {@code expandedBefore} 是前幾次排路展開的狀態數(加進結果)。
	 */
	private static SearchResult layout(NavGrid grid, int sx, int sy, int sz, Goal.Road road, PathRules rules, SearchConfig config, List<String> detail,
									   Map<Long, PassageGuard.Cut> forbidden, int expandedBefore, Tally tally, Run run) {
		Map<Integer, Snapshot> memo = run.memo;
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
		// 一次最多排到第 end 欄(同一次 plan 裡幾次重排的起點一樣，排滿的欄也一樣)
		int end = Math.min(last, start.index() + HORIZON);
		for (int i = start.index(); i < end; i++) {
			// 重排：這一欄和上一次一樣，到下一個會讀到新不准動格子的欄之前都照上一次排的沿用
			if (run.dirty != null && !run.dirty[i] && converged(run, layer, i)) {
				graft(run, layer, i, oneWay, cuts, rej);
				int n = i;
				while (n < end && !run.dirty[n]) n++;
				Snapshot jump = memo.get(n);
				// 上一次在第 n 欄之前就排完了(到了、停下或排滿)：結果就是上一次的
				if (n == end || jump == null) return spliced(run, road, expanded, sx, sy, sz, config, tally, detail);
				i = n;
				layer = jump.layer();
				oneWay = jump.oneWay();
				cuts = jump.cuts();
				set(rej, jump.rej());
			}
			memo.put(i, new Snapshot(layer, oneWay, cuts, copy(rej)));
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
				// 上一次排得比這一次遠的欄不能再沿用
				int stop = i;
				memo.keySet().removeIf(k -> k > stop);
				State best = cheapest(layer);
				List<PathStep> steps = chain(run, best);
				tally.end = steps.isEmpty() ? null : best;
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
				String why = kind + " at " + nx + "," + best.y() + "," + nz + ": " + main(whys, best.y(), forbidden) + cutNote(whys, best.y(), forbidden) + (cornersTried ? " (two straight steps via a corner failed too)" : "")
					+ ";" + counts(stepRej) + " one_way=" + oneWay + " " + CUTS + "=" + cuts;
				if (steps.isEmpty()) {
					SearchResult.Status status = "unloaded".equals(why.split(" ")[0]) ? SearchResult.Status.CHUNK_UNLOADED : SearchResult.Status.NO_PATH;
					return result(status, why, steps, 0, expanded, sx, sy, sz, rej, config);
				}
				return result(SearchResult.Status.PARTIAL, why, steps, cost(run, best), expanded, sx, sy, sz, rej, config);
			}
			layer = reached;
		}
		if (end < last) {
			// 排滿了：停在這一欄最便宜的高度，走到再接著排(和沒載入一樣)
			State best = cheapest(layer);
			tally.end = best;
			String why = HORIZON_STOP + " at " + line.x(end) + "," + best.y() + "," + line.z(end) + ": plans at most " + HORIZON + " columns at a time;"
				+ " one_way=" + oneWay + " " + CUTS + "=" + cuts;
			return result(SearchResult.Status.PARTIAL, why, chain(run, best), cost(run, best), expanded, sx, sy, sz, rej, config);
		}
		State arrive = road.toY() == null ? cheapest(layer) : layer.get(road.toY());
		if (arrive == null) {
			State best = cheapest(layer);
			tally.end = best;
			return result(SearchResult.Status.NO_PATH, blocked(TOO_STEEP, road.toX(), road.toY(), road.toZ(), rej), chain(run, best), cost(run, best), expanded,
				sx, sy, sz, rej, config);
		}
		tally.end = arrive;
		return result(SearchResult.Status.REACHED, null, chain(run, arrive), cost(run, arrive), expanded, sx, sy, sz, rej, config);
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
		private final Map<Long, PassageGuard.Cut> forbidden;
		private int expanded;
		/** 要動不准動的格子而排掉的步數。 */
		private int cuts;

		Leg(NavGrid grid, PathRules rules, SearchConfig config, RoadLine line, Goal.Road road, int last, Goal padGoal,
			ActionRules.Rejections rej, List<PathStep> scratch, Map<Long, PassageGuard.Cut> forbidden) {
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

	private static List<PathStep> chain(Run run, State end) {
		List<PathStep> steps = new ArrayList<>();
		for (State s = end; s != null && s.step() != null; s = back(run, s)) steps.add(s.step());
		Collections.reverse(steps);
		return steps;
	}

	/** 停下原因明細裡的規則：做完這一步走不回去({@link #oneWay}，後面接哪一種)。 */
	static final String RULE_ONE_WAY = "one way";
	/** 停下原因明細裡的規則：落點比起點到目的地的斜線高或低超過 {@link #OFF_SLOPE_LIMIT}(後面括號接那一欄的斜線高度)。 */
	static final String RULE_OFF_SLOPE = "planner: more than " + OFF_SLOPE_LIMIT + " blocks above or below the straight slope from the start to the destination";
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
												 int sx, int sz, Goal padGoal, int last, State s, Map<Long, PassageGuard.Cut> forbidden) {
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
													 Goal padGoal, State s, int cx, int cz, int tx, int tz, int slopeAt, Map<Long, PassageGuard.Cut> forbidden) {
		int next = slopeAt;
		int nx = tx, nz = tz;
		NavGrid built = overlay(grid, s);
		ActionRules.Rejections rej = new ActionRules.Rejections();
		rej.detail(built);
		List<PathStep> out = new ArrayList<>();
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
			else if (Math.abs(ny - line.baseY(next)) > OFF_SLOPE_LIMIT) rule = RULE_OFF_SLOPE + " (the slope is at y=" + String.format(Locale.ROOT, "%.1f", line.baseY(next)) + " there)";
			else if (!withinSlope(line, road, next, ny, last)) rule = RULE_TOO_STEEP;
			else rule = oneWay(built, rules, config, s, st);
			if (rule != null) whys.add(new ActionRules.Why(st.kind(), nx, ny, nz, rule, nx, ny, nz));
			if (rule != null && rule.startsWith(ONE_WAY_BACK)) whys.addAll(whyNotBack(built, rules, config, st));
			int[] cut = rule == null ? forbiddenCell(st, forbidden) : null;
			if (cut != null) whys.add(new ActionRules.Why(st.kind(), nx, ny, nz, RULE_CUTS_PASSAGE, cut[0], cut[1], cut[2], built.describe(cut[0], cut[1], cut[2])));
		}
		return whys;
	}

	/** 單向的那一步：做完之後從終點一步走回起點的走法各被什麼擋下(記在這一步的走法名下，規則前面加 {@code back by})。 */
	private static List<ActionRules.Why> whyNotBack(NavGrid here, PathRules rules, SearchConfig config, PathStep st) {
		OverlayGrid built = new OverlayGrid(here);
		built.apply(st);
		ActionRules.Rejections rej = new ActionRules.Rejections();
		rej.detail(built);
		ActionRules.expand(built, rules.walkOnly(), config, st.toX(), st.toY(), st.toZ(), 0, 0, false, false, config.enabledDrivers(), rej, new ArrayList<>());
		List<ActionRules.Why> back = new ArrayList<>();
		for (ActionRules.Why w : rej.why) {
			if (w.notApplicable() || w.move() != null && (w.toX() != st.fromX() || w.toZ() != st.fromZ())) continue;
			back.add(new ActionRules.Why(st.kind(), st.toX(), st.toY(), st.toZ(),
				RULE_ONE_WAY + ", back by " + (w.move() == null ? "any move" : w.move().name()) + " to y=" + w.toY() + ": " + w.rule(), w.x(), w.y(), w.z(), w.block()));
		}
		return back;
	}

	/**
	 * 明細裡最主要的一條：不算「本來就不適用」的，先看平的、再上一階、再下一階；同一個高度先看會動工的走法(鋪、挖)，再看一般的走。
	 * 和走法無關的前提(站不穩)排在最前面。沒有就說沒有任何走法到得了下一欄。
	 */
	private static String main(List<ActionRules.Why> whys, int y, Map<Long, PassageGuard.Cut> forbidden) {
		ActionRules.Why best = top(whys, y, false);
		return best == null ? "no move reaches the next column" : best + apart(best, forbidden);
	}

	/** 這一條是會切斷通道排掉的：附上被切開的那一對站位與做到切開的改動({@link PassageGuard.Apart})；不是回空字串。 */
	private static String apart(ActionRules.Why w, Map<Long, PassageGuard.Cut> forbidden) {
		if (!w.rule().equals(RULE_CUTS_PASSAGE)) return "";
		PassageGuard.Cut c = forbidden.get(Goal.key(w.x(), w.y(), w.z()));
		return c == null ? "" : " " + c.apart();
	}

	/**
	 * 最主要的一條不是切斷通道、但另有走法是因為會切斷通道({@link PassageGuard})排掉的：附上其中最主要的一條。
	 * 例如平著走太陡到不了目的地、往下一階又會堵住底下的礦道，兩件事都讓 AI 看到。沒有回空字串。
	 */
	private static String cutNote(List<ActionRules.Why> whys, int y, Map<Long, PassageGuard.Cut> forbidden) {
		ActionRules.Why best = top(whys, y, false);
		if (best == null || best.rule().equals(RULE_CUTS_PASSAGE)) return "";
		ActionRules.Why cut = top(whys, y, true);
		return cut == null ? "" : " (another way forward " + cut + apart(cut, forbidden) + ")";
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
	private static int[] forbiddenCell(PathStep st, Map<Long, PassageGuard.Cut> forbidden) {
		if (forbidden.isEmpty()) return null;
		for (PathStep.BlockChange ch : st.changes()) {
			if (forbidden.containsKey(Goal.key(ch.x(), ch.y(), ch.z()))) return new int[] {ch.x(), ch.y(), ch.z()};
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
		return reason.startsWith("blocked ") || reason.startsWith(TOO_STEEP + " ") || reason.startsWith(OFF_LINE + " ") || reason.startsWith("unloaded ")
			|| reason.startsWith(HORIZON_STOP + " ");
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

	/** 給 AI 看的停下原因的寫法(工具回報寫在原因前面)。 */
	public static final String STOP_FORMAT = "blocked at <the column it could not reach>: <the move tried> to <its feet cell>: <what stopped it> at <cell> = <block there>";

	/** 停下原因後面附註的次數從這裡開始({@link #counts})。 */
	private static final String COUNTS_START = " protected=";

	/**
	 * 停下原因({@link #isStop})只留給 AI 看的那一條：擋在哪、哪個走法、被什麼在哪一格擋下、那一格是什麼方塊，與切斷通道的那一對站位。
	 * 後面附註的次數(展開時往八個方向各種擋下的總數，與這一欄為什麼過不去無關)與導航附上的 {@code rejected_moves} 拿掉，留在動作紀錄。
	 */
	public static String stopReason(String reason) {
		int cut = reason.length();
		for (String tail : new String[] {";" + COUNTS_START, COUNTS_START, "; one_way=", "; rejected_moves "}) {
			int i = reason.indexOf(tail);
			if (i >= 0 && i < cut) cut = i;
		}
		return reason.substring(0, cut);
	}

	/** 停下的原因：{@code kind} 加上擋住的那一欄(第一個排不出步驟的位置)與擋下的次數。 */
	private static String blocked(String kind, int x, Integer y, int z, ActionRules.Rejections r) {
		return kind + " at " + x + "," + (y == null ? "?" : y) + "," + z + counts(r);
	}

	/** 展開時往八個方向擋下的次數(附註：不是往下一欄為什麼走不了，那是停下原因前面那一條)。 */
	private static String counts(ActionRules.Rejections r) {
		return COUNTS_START + r.protectedBlock + " missing_tool=" + r.missingTool + " danger=" + r.danger + " no_scaffold=" + r.noScaffold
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
