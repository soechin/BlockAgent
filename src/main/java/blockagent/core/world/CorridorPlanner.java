package blockagent.core.world;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 開路({@code make_path})的逐段決策：不算全程，只看眼前 {@link #LOOKAHEAD} 段，挑一條「盡量直、少挖少放、高度平順」的走法，
 * 呼叫端只做第一段、走進去後再從新位置重算(滾動規劃)。不依賴 Minecraft 類別，便於單元測試。
 *
 * <p>幾何：起點到目的地取位移較大的軸當主軸，一段等於主軸前進一格；另一軸照「從起點累積的比例」四捨五入，
 * 每段最多偏一格，所以斜線是均勻的階梯狀而不是先斜後直。路寬(1 或 3 格)量在另一軸上；3 格寬時出發後與到達前各兩段縮成 1 格，免得挖到兩端的門框。
 * 每段有自己的腳下高度 {@code h} 與側移 {@code shift}：相鄰兩段高度最多差 1、側移最多差 1。
 * 側移過的段做完後呼叫端以那一段為新起點重新對準目的地(見 {@link Line})，所以繞開之後是重新朝目的地直走，不是硬回原線。
 *
 * <p>一段裡每條車道：腳下那格({@code h-1})是路面，{@code h}、{@code h+1} 是淨空；相鄰兩段有高低差時，較低那段多挖 {@code h+2}
 * (上下坡時頭會經過)，上下坡就是一格一格的台階(人跳上去、走下來)。路面是空的、液體或軟的就填：往下 {@link #FILL_MAX} 格內有地面就整柱填到地面，
 * 更深就只放路面那一格：底下是空氣叫搭橋，只跨看得到對岸的缺口；路面那格是岩漿表層(底下還是岩漿)就直接鋪在岩漿面上，不算搭橋。
 * 別人的方塊、受保護或挖不動的方塊、淨空裡的液體、挖開後會流進液體的格子、旁邊或上面貼著岩漿的淨空格、沒載入的格子都不能用，規劃只能繞開。
 */
public final class CorridorPlanner {
	/**
	 * 一次往前看 12 段(設計取捨)：1:1 的樓梯坡最多看得到 12 格高的落差並提前起坡，繞路也看得到 12 段內有沒有出口；
	 * 客戶端視野最小 2 個 chunk(32 格)，前方 12 段通常已載入。代價是每段在 client thread 上重算一次：
	 * 狀態 12 段 × 25 種高度 × 17 種側移 × 3，同一格只讀一次。實測(離線替身世界，用 {@code MakePathTask} 正式的格子分類，
	 * 含守門員判斷；地形是石頭與空氣交錯的棋盤，每段都要挖要填，預熱 5 次後量 20 次)：一次規劃讀 4011 格，
	 * 9.5–14.4 毫秒，約一個 tick(50 毫秒)的 19–29%；真實客戶端世界讀格子的速度沒有量過。看更遠能更早起坡，但耗時跟著變多。
	 */
	public static final int LOOKAHEAD = 12;
	/**
	 * 側移最多 8 格(設計取捨)：中線兩側各偏 8 格，繞得過約 15 格寬的障礙；更寬的就停下回報，交給 AI 換方向。
	 * 值越大越少停下，但繞出來的路離直線越遠、規劃要算的狀態也越多。
	 */
	public static final int MAX_SHIFT = 8;
	/**
	 * 路面下最多再填 2 格到地面；更深只放路面那一格搭橋(幾何)：人站在上一段，眼睛在腳底上 1.62 格({@code Player} 站姿眼高)，
	 * 路面下第 2 格的頂面在眼睛下方 3.62 格、水平約半格，在原版方塊互動距離 4.5 格內；第 3 格的頂面在下方 4.62 格，搆不到。
	 */
	public static final int FILL_MAX = 2;
	/** 路寬只收 1 格(預設，和隧道一樣)或 3 格(設計取捨：3 格是兩邊各留一格的中線；2 格沒有中線，偏左偏右都不對稱)。 */
	public static final int NARROW = 1;
	public static final int WIDE = 3;
	/**
	 * 3 格寬時出發後與到達前各有 2 段只開 1 格寬(設計取捨)：兩端常在門口或屋內，3 格寬會挖到門框或牆；
	 * 走 2 段就離開門口一般的厚度(門 1 格、牆 1 格)，代價是兩端的路比較窄。
	 */
	public static final int NARROW_ENDS = 2;
	/**
	 * 橋只用來跨缺口(設計取捨)：中線要搭橋的那一段，往前 8 段內、同一高度要有不用搭橋的對岸。8 段涵蓋常見的溝、坑、小河，
	 * 而且在前瞻 12 段內看得到；對岸比這邊低(底下是實地、只是比較低)不算缺口，路要先下去。數值未驗證。
	 */
	public static final int MAX_BRIDGE = 8;

	/*
	 * 成本(設計取捨的權重)：挖一格 1、放一格 2(放要材料、要找貼靠面，比挖貴)；換高度 3，每條車道再加 2(見 {@link #STEP})；側移 4，偏離直線每格每段 1；
	 * 高點只有一段(上去馬上下來)再加 3；路面鋪在岩漿面上每條車道再加 4(見 {@link #ON_LAVA})。換高度比挖一兩格貴，所以小土丘直接削平；
	 * 側移比挖穿一段 3 格寬的牆(約 6 格)便宜，所以整片別人的牆或岩漿池會繞，一兩格的天然石頭會直接挖穿。
	 */
	static final int DIG = 1;
	static final int PLACE = 2;
	static final int CHANGE = 3;
	static final int SHIFT = 4;
	static final int OFF_LINE = 1;
	static final int PEAK = 3;
	/** 換高度時每條車道多一個台階，人要跳上去或走下來，和放一格一樣貴：淺溝填平比下溝再上來便宜，路寬越寬越是如此。 */
	static final int STEP = PLACE;
	/**
	 * 路面鋪在岩漿面上的額外成本，每條車道每段和側移一次一樣(設計取捨)：岩漿面上一腳踩空就是死，所以能繞就繞；
	 * 側移幾次就繞得過的岩漿池會繞，岩漿海寬到側移上限 {@link #MAX_SHIFT} 內繞不過時才鋪過去。代價是有時多繞一點路。
	 */
	static final int ON_LAVA = SHIFT;
	static final int INF = Integer.MAX_VALUE / 4;

	public enum Kind {
		/** 空的(空氣、可直接取代的草)：走得過、放得進去。 */
		OPEN,
		/** 沒有碰撞但不能直接取代(花、火把這類)：可以挖，站不上去。 */
		SOFT,
		/** 可以挖的實心方塊(天然的，或自己走路墊的腳)。 */
		SOLID,
		/** 不能動：別人的、受保護的、挖不動的，或沒有對應工具就挖不出來的。 */
		FIXED,
		LAVA,
		WATER,
		/** 沒載入。 */
		UNKNOWN
	}

	/**
	 * @param sturdy 頂面站得住
	 * @param falls  會往下掉的方塊(沙、礫石)
	 */
	public record Cell(Kind kind, boolean sturdy, boolean falls) {
		public static final Cell OPEN = new Cell(Kind.OPEN, false, false);
		public static final Cell UNKNOWN = new Cell(Kind.UNKNOWN, false, false);
	}

	public interface World {
		Cell at(int x, int y, int z);
	}

	/**
	 * 從 {@code (ox,oz)} 朝 {@code (tx,tz)} 的一條線；{@code xMajor} 是主軸(整趟固定，重新對準時沿用)。
	 * 第 {@code i} 段在主軸上離起點 {@code i} 格，另一軸偏 {@code round(i × 另一軸位移 / 主軸長度)} 格，每段最多多偏一格。
	 * {@code width} 是路寬({@link #NARROW} 或 {@link #WIDE})。{@code departure} 是真正的出發點(通常在門口或屋內)，3 格寬時頭兩段只開 1 格寬；
	 * 繞路後重新對準的起點不是，照常開滿。
	 */
	public record Line(int ox, int oz, int tx, int tz, boolean xMajor, int width, boolean departure) {
		/** 從出發點開始的線。 */
		public static Line between(int ox, int oz, int tx, int tz, int width) {
			return new Line(ox, oz, tx, tz, Math.abs(tx - ox) >= Math.abs(tz - oz), width, true);
		}

		/** 繞路後從 {@code (x,z)} 重新對準：目的地、主軸與路寬不變，不是出發點。 */
		public Line from(int x, int z) {
			return new Line(x, z, tx, tz, xMajor, width, false);
		}

		public int length() {
			return Math.abs(xMajor ? tx - ox : tz - oz);
		}

		/** 主軸前進方向：{@code {dx, dz}}。 */
		public int[] forward() {
			int s = Integer.signum(xMajor ? tx - ox : tz - oz);
			return xMajor ? new int[]{s, 0} : new int[]{0, s};
		}

		int minorAt(int i) {
			int n = length();
			if (n == 0) return 0;
			int dm = xMajor ? tz - oz : tx - ox;
			int v = Math.floorDiv(2 * i * dm + n, 2 * n);
			return Math.max(-i, Math.min(i, v));
		}

		/** 第 {@code i} 段、側移 {@code shift}、車道 {@code lane}(另一軸上 -1、0、1)的那一欄：{@code {x, z}}。 */
		public int[] column(int i, int shift, int lane) {
			int major = i * Integer.signum(xMajor ? tx - ox : tz - oz);
			int minor = minorAt(i) + shift + lane;
			return xMajor ? new int[]{ox + major, oz + minor} : new int[]{ox + minor, oz + major};
		}

		/** 第 {@code i} 段有幾條車道：1 格寬一律 1 條；3 格寬時到達前與出發後各 {@link #NARROW_ENDS} 段 1 條，其餘 3 條。 */
		public int[] lanes(int i) {
			if (width == NARROW || length() - i < NARROW_ENDS || departure && i <= NARROW_ENDS) return new int[]{0};
			return new int[]{0, -1, 1};
		}

		/**
		 * 從側移 {@code sp} 的第 {@code i - 1} 段走進側移 {@code s} 的第 {@code i} 段，兩段的車道沒有一條在另一軸上同一列時
		 * (1 格寬的路側移或斜線換列)，只在斜角相連；斜角兩邊是實心就走不過去。回傳第 {@code i} 段要多開的轉角車道
		 * (相對於側移 {@code s})：從上一段最近的那一列直走進來，再橫走到這一段的車道。有共用的列時是空的。
		 */
		public int[] corner(int i, int sp, int s) {
			int ph = lanes(i - 1).length / 2;
			int ch = lanes(i).length / 2;
			int pc = minorAt(i - 1) + sp;
			int cc = minorAt(i) + s;
			int pLo = pc - ph;
			int pHi = pc + ph;
			int cLo = cc - ch;
			int cHi = cc + ch;
			if (pHi >= cLo && cHi >= pLo) return new int[0];
			int from = pHi < cLo ? pHi : pLo;
			int to = pHi < cLo ? cLo : cHi;
			int n = Math.abs(to - from);
			int[] out = new int[n];
			for (int k = 0; k < n; k++) out[k] = from + k * Integer.signum(to - from) - cc;
			return out;
		}
	}

	/** 規劃出的一段：線上第 {@code index} 段，腳下高度 {@code h}，側移 {@code shift}。 */
	public record Stop(int index, int h, int shift) {
	}

	public enum Status {
		/** 找到至少一段可走的。 */
		OK,
		/** 已經在線的終點。 */
		DONE,
		/** 下一段還沒載入。 */
		UNLOADED,
		/** 下一段怎麼走都不行(含繞開)。 */
		BLOCKED
	}

	public record Plan(Status status, List<Stop> stops) {
		public Stop first() {
			return stops.getFirst();
		}
	}

	/**
	 * @param from     目前站在線上第幾段(側移 0)
	 * @param h0       目前腳下高度
	 * @param lastDh   走進目前這段時的高度變化(-1、0、1)
	 * @param targetY  終點高度；null 不限
	 * @param filler   身上有填料
	 */
	public record Query(World world, Line line, int from, int h0, int lastDh, Integer targetY, boolean filler) {
	}

	/**
	 * 一條車道這一段要做的事。
	 *
	 * @param below        路面下要先填的格子高度(由下往上)
	 * @param surfaceY     路面那格的高度
	 * @param surfaceDig   路面那格有軟的或站不住的方塊，要先挖掉
	 * @param surfacePlace 路面那格要放方塊
	 * @param bridge       路面底下是空的，沒有地面(搭橋)
	 * @param onLava       路面那格是岩漿表層，底下還是岩漿(路面直接鋪在岩漿面上)
	 * @param dig          要挖開的淨空格高度(由上往下)
	 */
	public record Lane(int x, int z, List<Integer> below, int surfaceY, boolean surfaceDig, boolean surfacePlace, boolean bridge,
					   boolean onLava, List<Integer> dig, int cost) {
	}

	/**
	 * 做一段的工作清單。
	 *
	 * @param lanes     這一段每條車道(中線在前，轉角車道在最後)
	 * @param prevExtra 上坡時上一段要多挖的頭頂格：{@code {x, y, z}}
	 * @param guards    站上這一段之後要補成實心的兩側格({@link #guards})：{@code {x, y, z}}
	 */
	public record Work(List<Lane> lanes, List<int[]> prevExtra, List<int[]> guards) {
	}

	private CorridorPlanner() {
	}

	/** 從目前位置往前規劃：回傳走得到最遠的那一串段(同樣遠挑成本最低)。 */
	public static Plan plan(Query q) {
		Line line = q.line();
		int total = line.length();
		if (q.from() >= total) return new Plan(Status.DONE, List.of());
		Memo w = new Memo(q.world());
		int window = Math.min(LOOKAHEAD, total - q.from());
		for (int t = 1; t <= window; t++) {
			int[] c = line.column(q.from() + t, 0, 0);
			if (w.at(c[0], q.h0(), c[1]).kind() == Kind.UNKNOWN) {
				window = t - 1;
				break;
			}
		}
		if (window == 0) return new Plan(Status.UNLOADED, List.of());

		int hs = 2 * window + 1;
		int ss = 2 * MAX_SHIFT + 1;
		int[][][][] cost = new int[window + 1][hs][ss][3];
		int[][][][] parent = new int[window + 1][hs][ss][3];
		for (int[][][] a : cost) for (int[][] b : a) for (int[] c : b) java.util.Arrays.fill(c, INF);
		cost[0][window][MAX_SHIFT][q.lastDh() + 1] = 0;
		Map<Long, Integer> stepCosts = new HashMap<>();
		Map<Long, Integer> bridges = new HashMap<>();
		int reached = 0;
		for (int t = 1; t <= window; t++) {
			int index = q.from() + t;
			boolean any = false;
			for (int hi = 0; hi < hs; hi++) {
				for (int si = 0; si < ss; si++) {
					for (int d = 0; d < 3; d++) {
						int base = cost[t - 1][hi][si][d];
						if (base >= INF) continue;
						int hp = q.h0() - window + hi;
						int sp = si - MAX_SHIFT;
						for (int dh = -1; dh <= 1; dh++) {
							int h = hp + dh;
							int nhi = hi + dh;
							if (nhi < 0 || nhi >= hs) continue;
							if (q.targetY() != null && Math.abs(h - q.targetY()) > total - index) continue;
							for (int ds = -1; ds <= 1; ds++) {
								int s = sp + ds;
								if (Math.abs(s) > MAX_SHIFT) continue;
								int step = stepCosts.computeIfAbsent(key(t, h, s), _ -> stepCost(w, line, index, h, s, q.filler()));
								if (step >= INF) continue;
								int bridge = bridges.computeIfAbsent(key(t, h, s), _ -> bridgeKind(w, line, index, h, s));
								if (bridge == OPEN_GAP || bridge != GROUNDED && !bridgeHolds(line, index, hp, sp, h, s)) continue;
								int move = transition(w, line, index, hp, sp, h, s, d - 1, q.filler());
								if (move >= INF) continue;
								int c = base + step + move;
								int nd = dh + 1;
								if (c < cost[t][nhi][s + MAX_SHIFT][nd]) {
									cost[t][nhi][s + MAX_SHIFT][nd] = c;
									parent[t][nhi][s + MAX_SHIFT][nd] = (hi * ss + si) * 3 + d;
									any = true;
								}
							}
						}
					}
				}
			}
			if (!any) break;
			reached = t;
		}
		if (reached == 0) return new Plan(Status.BLOCKED, List.of());

		int best = INF;
		int bh = 0;
		int bs = 0;
		int bd = 0;
		for (int hi = 0; hi < hs; hi++) {
			for (int si = 0; si < ss; si++) {
				for (int d = 0; d < 3; d++) {
					if (cost[reached][hi][si][d] < best) {
						best = cost[reached][hi][si][d];
						bh = hi;
						bs = si;
						bd = d;
					}
				}
			}
		}
		List<Stop> stops = new ArrayList<>();
		for (int t = reached; t >= 1; t--) {
			stops.addFirst(new Stop(q.from() + t, q.h0() - window + bh, bs - MAX_SHIFT));
			int p = parent[t][bh][bs][bd];
			bd = p % 3;
			bs = (p / 3) % ss;
			bh = p / 3 / ss;
		}
		return new Plan(Status.OK, stops);
	}

	private static long key(int t, int h, int s) {
		return ((long) t << 40) ^ ((long) (h + 4096) << 20) ^ (s + 512);
	}

	/**
	 * 1 格寬的段，路面兩側同高的格子是岩漿時要補成實心(鋪在岩漿面上就變成 3 格寬)。導航把碰到岩漿(相鄰含斜角，腳下、腳、頭
	 * 三層)的落腳格成本乘 10，兩邊都是岩漿的 1 格寬路它寧可繞遠或墊腳也不走；人被擊退也會掉進去。腳與頭那兩層旁邊是岩漿的格子
	 * 本來就不站({@link #lavaNear})，所以只要補路面那一層。3 格寬的段兩側本來就是車道。
	 */
	public static List<int[]> guards(World w, Line line, int index, int h, int s) {
		if (line.lanes(index).length != 1) return List.of();
		List<int[]> out = new ArrayList<>();
		for (int lane = -1; lane <= 1; lane += 2) {
			int[] c = line.column(index, s, lane);
			if (w.at(c[0], h - 1, c[1]).kind() == Kind.LAVA) out.add(new int[]{c[0], h - 1, c[1]});
		}
		return out;
	}

	/** 一段本身的成本：每條車道的路面與 2 格淨空，加上要補實心的兩側({@link #guards}，沒有填料就走不了)。 */
	private static int stepCost(World w, Line line, int index, int h, int s, boolean filler) {
		int guards = guards(w, line, index, h, s).size();
		if (guards > 0 && !filler) return INF;
		int sum = PLACE * guards;
		for (int lane : line.lanes(index)) {
			int[] c = line.column(index, s, lane);
			Lane l = lane(w, c[0], c[1], h, h + 1, filler);
			if (l == null) return INF;
			sum += l.cost();
		}
		return sum + Math.abs(s) * OFF_LINE;
	}

	/** 從上一段走進這一段的額外成本：換高度(含較低那段多挖的頭頂格)、轉角車道({@link Line#corner})、側移、只有一段的高點。 */
	private static int transition(World w, Line line, int index, int hp, int sp, int h, int s, int lastDh, boolean filler) {
		int c = 0;
		int dh = h - hp;
		if (dh > 0) {
			for (int lane : line.lanes(index - 1)) {
				int[] col = line.column(index - 1, sp, lane);
				int e = extraCost(w, col[0], hp + 2, col[1]);
				if (e >= INF) return INF;
				c += e;
			}
		}
		if (dh < 0) {
			for (int lane : line.lanes(index)) {
				int[] col = line.column(index, s, lane);
				int e = clearCost(w, col[0], h + 2, col[1]);
				if (e >= INF) return INF;
				c += e;
			}
		}
		for (int lane : line.corner(index, sp, s)) {
			int[] col = line.column(index, s, lane);
			Lane l = lane(w, col[0], col[1], h, h + 1 + (dh < 0 ? 1 : 0), filler);
			if (l == null) return INF;
			c += l.cost();
		}
		if (dh != 0) c += CHANGE + STEP * line.lanes(index).length;
		if (s != sp) c += SHIFT;
		if (lastDh > 0 && dh < 0) c += PEAK;
		return c;
	}

	private static final int GROUNDED = 0;
	private static final int SPANS = 1;
	private static final int OPEN_GAP = 2;
	private static final int ON_LAVA_SURFACE = 3;

	/**
	 * 這一段的中線在高度 {@code h}：底下墊得到地面({@code GROUNDED})、鋪在岩漿面上({@code ON_LAVA_SURFACE})、
	 * 搭橋而且 {@link #MAX_BRIDGE} 段內同高有對岸({@code SPANS})、搭橋卻看不到對岸({@code OPEN_GAP}，不能走：路要先下到地面)。
	 * 對岸是同一側移、同一高度、不用搭橋的中線(鋪在岩漿面上也算)；目的地那一段懸空也算看不到對岸。
	 */
	private static int bridgeKind(World w, Line line, int index, int h, int s) {
		int[] c = line.column(index, s, 0);
		Lane center = lane(w, c[0], c[1], h, h + 1, true);
		if (center != null && center.onLava()) return ON_LAVA_SURFACE;
		if (center == null || !center.bridge()) return GROUNDED;
		for (int k = 1; k <= MAX_BRIDGE && index + k <= line.length(); k++) {
			int[] f = line.column(index + k, s, 0);
			Lane far = lane(w, f[0], f[1], h, h + 1, true);
			if (far != null && !far.bridge()) return SPANS;
		}
		return OPEN_GAP;
	}

	/**
	 * 搭橋或鋪在岩漿面上(中線路面底下沒有可以貼的地面)時，中線路面只能貼著上一段某條車道的路面放：要同高、水平相鄰。
	 * 同時升降一格，新路面和上一段的路面只在斜對角相接，沒有可以點的面；底下要墊超過 {@link #FILL_MAX} 格(或是岩漿)，
	 * 那些格子站在上一段搆不到或墊不進去，所以這種段一律和上一段同高。
	 */
	private static boolean bridgeHolds(Line line, int index, int hp, int sp, int h, int s) {
		if (h != hp) return false;
		int[] c = line.column(index, s, 0);
		for (int lane : line.lanes(index - 1)) {
			int[] p = line.column(index - 1, sp, lane);
			if (Math.abs(p[0] - c[0]) + Math.abs(p[1] - c[1]) == 1) return true;
		}
		return false;
	}

	/** 上坡時上一段頭頂多挖的那格：人就站在底下，上面是會掉的方塊就不挖(會砸在頭上)。 */
	private static int extraCost(World w, int x, int y, int z) {
		int c = clearCost(w, x, y, z);
		if (c > 0 && c < INF && w.at(x, y + 1, z).falls()) return INF;
		return c;
	}

	/**
	 * 淨空的一格：空的免費，能挖而且挖開後不會流進液體的算挖一格，其餘不行。旁邊或上面貼著岩漿的空格也不行：
	 * 人站進去離岩漿不到一格，路面或岩漿流動一變就會碰到。
	 */
	private static int clearCost(World w, int x, int y, int z) {
		Cell c = w.at(x, y, z);
		return switch (c.kind()) {
			case OPEN -> lavaNear(w, x, y, z) ? INF : 0;
			case SOFT, SOLID -> floods(w, x, y, z) ? INF : DIG;
			default -> INF;
		};
	}

	/** 挖開這格後旁邊或上面的液體會流進來。 */
	private static boolean floods(World w, int x, int y, int z) {
		return fluid(w.at(x + 1, y, z)) || fluid(w.at(x - 1, y, z)) || fluid(w.at(x, y, z + 1)) || fluid(w.at(x, y, z - 1))
			|| fluid(w.at(x, y + 1, z));
	}

	/** 這格旁邊或上面是岩漿。 */
	private static boolean lavaNear(World w, int x, int y, int z) {
		return w.at(x + 1, y, z).kind() == Kind.LAVA || w.at(x - 1, y, z).kind() == Kind.LAVA || w.at(x, y, z + 1).kind() == Kind.LAVA
			|| w.at(x, y, z - 1).kind() == Kind.LAVA || w.at(x, y + 1, z).kind() == Kind.LAVA;
	}

	private static boolean fluid(Cell c) {
		return c.kind() == Kind.LAVA || c.kind() == Kind.WATER;
	}

	/** 一條車道在高度 {@code h}、淨空挖到 {@code clearTop} 時要做的事；走不了回 null。 */
	public static Lane lane(World w, int x, int z, int h, int clearTop, boolean filler) {
		int cost = 0;
		List<Integer> dig = new ArrayList<>();
		for (int y = clearTop; y >= h; y--) {
			int c = clearCost(w, x, y, z);
			if (c >= INF) return null;
			if (c > 0) dig.add(y);
			cost += c;
		}
		if (!dig.isEmpty() && w.at(x, clearTop + 1, z).falls()) cost += 2 * DIG;

		int sy = h - 1;
		Cell s = w.at(x, sy, z);
		boolean surfaceDig = false;
		boolean place;
		switch (s.kind()) {
			case SOLID -> {
				place = !s.sturdy();
				surfaceDig = place;
			}
			case FIXED -> {
				if (!s.sturdy()) return null;
				place = false;
			}
			case SOFT -> {
				place = true;
				surfaceDig = true;
			}
			case OPEN, WATER, LAVA -> place = true;
			default -> {
				return null;
			}
		}
		if (surfaceDig && floods(w, x, sy, z)) return null;
		if (surfaceDig) cost += DIG;
		List<Integer> below = new ArrayList<>();
		boolean bridge = false;
		boolean onLava = false;
		if (place) {
			if (!filler) return null;
			int depth = -1;
			for (int d = 1; d <= FILL_MAX + 1; d++) {
				Cell b = w.at(x, sy - d, z);
				if (b.sturdy() && (b.kind() == Kind.SOLID || b.kind() == Kind.FIXED)) {
					depth = d - 1;
					break;
				}
				if (d > FILL_MAX || b.kind() != Kind.OPEN && !fluid(b)) break;
			}
			if (depth < 0 && s.kind() == Kind.LAVA) {
				onLava = true;
				cost += ON_LAVA;
			} else if (depth < 0) {
				bridge = true;
			} else {
				for (int d = depth; d >= 1; d--) below.add(sy - d);
			}
			cost += PLACE * (1 + below.size());
		}
		return new Lane(x, z, below, sy, surfaceDig, place, bridge, onLava, dig, cost);
	}

	/**
	 * 做 {@code cur} 這一段的工作清單：{@code prev} 是現在站的那段。
	 * 走不了(世界在規劃後變了)回 null。
	 */
	public static Work work(World world, Line line, Stop prev, Stop cur, boolean filler) {
		Memo w = new Memo(world);
		int clearTop = cur.h() + 1 + (prev.h() > cur.h() ? 1 : 0);
		List<Lane> lanes = new ArrayList<>();
		for (int lane : line.lanes(cur.index())) {
			int[] c = line.column(cur.index(), cur.shift(), lane);
			Lane l = lane(w, c[0], c[1], cur.h(), clearTop, filler);
			if (l == null) return null;
			lanes.add(l);
		}
		for (int lane : line.corner(cur.index(), prev.shift(), cur.shift())) {
			int[] c = line.column(cur.index(), cur.shift(), lane);
			Lane l = lane(w, c[0], c[1], cur.h(), clearTop, filler);
			if (l == null) return null;
			lanes.add(l);
		}
		List<int[]> extra = new ArrayList<>();
		if (cur.h() > prev.h()) {
			for (int lane : line.lanes(prev.index())) {
				int[] c = line.column(prev.index(), prev.shift(), lane);
				int e = extraCost(w, c[0], prev.h() + 2, c[1]);
				if (e >= INF) return null;
				if (e > 0) extra.add(new int[]{c[0], prev.h() + 2, c[1]});
			}
		}
		return new Work(lanes, extra, guards(w, line, cur.index(), cur.h(), cur.shift()));
	}

	/** 同一次規劃裡同一格只讀一次。 */
	private static final class Memo implements World {
		private final World world;
		private final Map<Long, Cell> cells = new HashMap<>();

		Memo(World world) {
			this.world = world;
		}

		@Override
		public Cell at(int x, int y, int z) {
			long k = ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
			return cells.computeIfAbsent(k, _ -> world.at(x, y, z));
		}
	}
}
