package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 在擷取的地獄地形(堡壘那三塊，{@link FortressRoadReplayTest})上，照固定的種子隨機取很多條路，逐條檢查開路。
 * <p>
 * 每條路都必須做到的：沒有垂直轉彎(斜向改走兩步正向經過的轉角不算，見 {@link RoadReplay.Road#corners})、岩石裡連經過轉角的兩步也沒有
 * (見 {@link RoadReplay.Road#turns})、台階頭上 4 格高、四邊沒有會出事的邊、
 * 頭上沒有會流下來的岩漿、沒有挖掉走過的地板、沒有挖掉規則不准挖的方塊；開到時路長就是直線的欄數、從終點再開一次回起點開得到而且不挖不放；
 * 停下時原因帶明細(哪個走法、哪一格、哪條規則)。
 * <p>
 * 開到或停下照預期表({@link #EXPECTED})逐條比對。規格是開到目的地，或停在直線真的被不准挖的方塊整面擋住的地方
 * ({@link Gap#WALLED}，不經過排路、直接看地形，{@link RoadReplay.Road#notWalled})，而且 goto 照一般設定從終點走回起點，走得到、不挖不放。
 * 表裡標成其他 {@link Gap} 的路是<b>已知做不到</b>的，不是規格准許的結果：它們照實記下現在停在哪一欄、為什麼停，讓結果一變就失敗
 * (開到的變成停下是退步；停下的變成開到要更新這張表)。這幾類缺口與條數登記在 docs/KNOWN_ISSUES.md 開路那一段。
 * 每條路印一行(排路花的毫秒、挖放、上下台階、goto 走回起點的挖放、歸到哪一類)，最後印總表。
 * <p>
 * 三塊地形各 {@link #PER_TERRAIN} 條，平行跑。取樣避開直線穿過堡壘的路(斜線上不准挖的實心格超過 {@link #PROTECTED_ON_LINE} 格就換一組：
 * 碰到堡壘停下是規格)；另外每塊留一條穿過堡壘、而且直線上有一欄排路准用的每個高度都被不准挖的方塊佔住的路({@link #walled}：
 * 從上面或下面都過不去)，要停下並說出被保護方塊擋住。
 */
class ManyRoadsReplayTest {
	private static final String DIR = "/blockagent/nav/nether-fortress/road-";
	/** 每塊地形取幾條路(設計取捨：主管定的量測，三塊共 30 條)。 */
	private static final int PER_TERRAIN = 10;
	/** 起訖點離地形外框至少幾格(設計取捨：路兩側補的路面與找 goto 回程的空間留在擷取範圍裡)。 */
	private static final int MARGIN = 24;
	/** 起訖點腳的高度從這裡往上取(地獄岩漿海面 y=31，往上 60 格內)。 */
	private static final int MIN_Y = 32;
	private static final int Y_RANGE = 60;
	/** 一條路水平長度的範圍(設計取捨：短的不考驗排路，長的超出擷取範圍)。 */
	private static final int MIN_LENGTH = 40;
	private static final int MAX_LENGTH = 160;
	/** 斜線上(腳與頭兩格)最多幾格不准挖的實心方塊還當一般的路取樣(設計取捨：0，堡壘牆擋在斜線上的路另當「該停下」的案例)。 */
	private static final int PROTECTED_ON_LINE = 0;
	/** goto 回程最多搜尋幾次(每次接著上一次停下的地方)。 */
	private static final int GOTO_SEARCHES = 12;
	/** 一塊地形最多取幾組起訖點(設計取捨：取不滿就是取樣條件在這塊地形上不成立，讓測試失敗而不是一直取下去)。 */
	private static final int SAMPLE_TRIES = 200_000;

	/** 站得住、四邊與腳下旁邊沒有岩漿的格子(當起訖點)。 */
	private static boolean standable(CapturedTerrain g, int x, int y, int z) {
		Cell floor = g.cell(x, y - 1, z), feet = g.cell(x, y, z), head = g.cell(x, y + 1, z);
		if (!floor.solidSupport() || floor.isHarmful() || floor.isLava()) return false;
		if (!feet.passable() || !head.passable() || feet.isLava() || head.isLava() || feet.isWater() || head.isWater()) return false;
		for (int[] d : ActionRules.CARDINALS) {
			if (g.cell(x + d[0], y, z + d[1]).isLava() || g.cell(x + d[0], y - 1, z + d[1]).isLava()) return false;
		}
		return true;
	}

	private static int[] pick(CapturedTerrain g, Random rnd) {
		for (int i = 0; i < 100_000; i++) {
			int x = g.minX + MARGIN + rnd.nextInt(g.sizeX - 2 * MARGIN), z = g.minZ + MARGIN + rnd.nextInt(g.sizeZ - 2 * MARGIN);
			int y = MIN_Y + rnd.nextInt(Y_RANGE);
			if (standable(g, x, y, z)) return new int[] {x, y, z};
		}
		throw new IllegalStateException("no standable cell");
	}

	/** 一塊地形取樣的路：一般的路，與一條穿過堡壘、該停下的路。 */
	private record Sample(List<int[][]> roads, int[][] fortress) {
	}

	/** 照固定種子取第 {@code t} 塊地形的路。 */
	private static Sample sample(CapturedTerrain g, int t) {
		Random rnd = new Random(20261218L + t);
		List<int[][]> roads = new ArrayList<>();
		int[][] fortress = null;
		for (int tries = 0; roads.size() < PER_TERRAIN || fortress == null; tries++) {
			if (tries >= SAMPLE_TRIES) throw new IllegalStateException("terrain " + t + ": roads=" + roads.size() + " fortress=" + (fortress != null));
			int[] a = pick(g, rnd), b = pick(g, rnd);
			double d = Math.hypot(a[0] - b[0], a[2] - b[2]);
			if (d < MIN_LENGTH || d > MAX_LENGTH) continue;
			if (protectedOnLine(g, a, b) <= PROTECTED_ON_LINE) {
				if (roads.size() < PER_TERRAIN) roads.add(new int[][] {a, b});
			} else if (fortress == null && walled(g, a, b)) {
				fortress = new int[][] {a, b};
			}
		}
		return new Sample(roads, fortress);
	}

	/**
	 * 起點到終點的直線上有一欄，排路准用的每個高度都被不准挖的實心方塊佔住(腳或頭那一格)：路一定過不去，不管從上面、下面還是中間。
	 * 准用的高度照 {@link RoadPlanner} 的限制：離斜線不超過 {@link RoadPlanner#OFF_SLOPE_LIMIT}、每欄最多上下一格(離起點與終點的高度差不超過欄數)。
	 */
	private static boolean walled(CapturedTerrain g, int[] a, int[] b) {
		RoadLine line = new RoadLine(new Goal.Road(a[0], a[1], a[2], b[0], b[1], b[2]));
		int last = line.size() - 1;
		for (int i = 1; i <= last; i++) {
			int lo = Math.max((int) Math.ceil(line.baseY(i) - RoadPlanner.OFF_SLOPE_LIMIT), Math.max(a[1] - i, b[1] - (last - i)));
			int hi = Math.min((int) Math.floor(line.baseY(i) + RoadPlanner.OFF_SLOPE_LIMIT), Math.min(a[1] + i, b[1] + (last - i)));
			boolean all = lo <= hi;
			for (int y = lo; y <= hi && all; y++) {
				all = walls(g, line.x(i), y, line.z(i)) || walls(g, line.x(i), y + 1, line.z(i));
			}
			if (all) return true;
		}
		return false;
	}

	/** 不准挖的實心方塊。 */
	private static boolean walls(CapturedTerrain g, int x, int y, int z) {
		return !g.cell(x, y, z).passable() && !g.canBreak(x, y, z);
	}

	/** 起點到終點的斜線上(每一欄斜線高度的腳與頭兩格)有幾格不准挖的實心方塊。 */
	private static int protectedOnLine(CapturedTerrain g, int[] a, int[] b) {
		RoadLine line = new RoadLine(new Goal.Road(a[0], a[1], a[2], b[0], b[1], b[2]));
		int n = 0;
		for (int i = 0; i < line.size(); i++) {
			int base = (int) Math.round(line.baseY(i));
			for (int y = base; y <= base + 1; y++) {
				if (!g.cell(line.x(i), y, line.z(i)).passable() && !g.canBreak(line.x(i), y, line.z(i))) n++;
			}
		}
		return n;
	}

	/** goto 照一般設定從 {@code from} 走到 {@code to}：{挖, 放, 到了沒(1/0)}。 */
	private static int[] gotoBack(CapturedTerrain g, int[] from, int[] to) {
		g.kept.clear();
		PathRules rules = PathRules.FREE.cheapScaffold(false).approach(true);
		Goal goal = new Goal.Block(to[0], to[1], to[2]);
		int x = from[0], y = from[1], z = from[2], b = 0, p = 0;
		for (int searches = 0; searches < GOTO_SEARCHES && !goal.reached(x, y, z); searches++) {
			SearchResult back = RouteSearch.find(g, x, y, z, goal, rules, 64, SearchConfig.defaults());
			if (back.steps().isEmpty()) break;
			for (PathStep s : back.steps()) {
				for (PathStep.BlockChange c : s.changes()) {
					boolean place = c.kind() == PathStep.BlockChange.ChangeKind.PLACE;
					g.edits.put(Goal.key(c.x(), c.y(), c.z()), place ? RoadReplay.PLACED : Cell.AIR);
					if (place) p++;
					else b++;
				}
			}
			PathStep end = back.steps().getLast();
			x = end.toX();
			y = end.toY();
			z = end.toZ();
		}
		return new int[] {b, p, goal.reached(x, y, z) ? 1 : 0};
	}

	/**
	 * 開出來的路挖掉的方塊裡，規則不准挖的({@link CapturedTerrain#canBreak} 為 false，看擷取的地形本身，不算開路時記下的走過的地板)。
	 * 這條路自己先放下再挖掉的不算。
	 */
	private static List<String> protectedDug(CapturedTerrain g, RoadReplay.Road r) {
		g.kept.clear();
		java.util.Set<Long> placed = new java.util.HashSet<>();
		List<String> out = new ArrayList<>();
		for (PathStep s : r.steps()) {
			for (PathStep.BlockChange c : s.changes()) {
				long k = Goal.key(c.x(), c.y(), c.z());
				if (c.kind() == PathStep.BlockChange.ChangeKind.PLACE) placed.add(k);
				else if (!placed.contains(k) && !g.canBreak(c.x(), c.y(), c.z())) out.add(c.x() + "," + c.y() + "," + c.z());
			}
		}
		return out;
	}

	/** 停下的原因裡擋下最多次的那一項(例如 {@code blocked:protected})；沒有原因是 {@code none}。 */
	private static String cause(String stop) {
		if (stop == null) return "none";
		String[] parts = stop.split(" ");
		String best = null;
		int most = 0;
		for (String p : parts) {
			int eq = p.indexOf('=');
			if (eq < 0) continue;
			int n = Integer.parseInt(p.substring(eq + 1));
			if (n > most) {
				most = n;
				best = p.substring(0, eq);
			}
		}
		return parts[0] + (best == null ? "" : ":" + best);
	}

	/** 這條路的結果屬於哪一類：開到而且全部合規格({@link #NONE})，或哪一種已知的缺口。 */
	enum Gap {
		/** 開到，開路回程與 goto 走回都不挖不放。 */
		NONE,
		/** 照規格停下：直線上有一欄准用的每個高度都被不准挖的方塊佔住({@link RoadReplay.Road#notWalled} 是 null)。 */
		WALLED,
		/** 已知做不到：路離斜線已到上限，前面是空中要往上，空中沒有往上一階的走法(主要原因是 {@link RoadPlanner#RULE_OFF_SLOPE})。 */
		CLIMB_OVER_AIR,
		/** 已知做不到：做完這一步走回去的檢查要求懸空路面維持 3 格寬，回程不放方塊補不了(主要原因是 {@link RoadPlanner#RULE_ONE_WAY})。 */
		WALK_BACK_NEEDS_WIDTH,
		/** 已知做不到：終點前坡太陡，上下挖又碰到不准挖的方塊(主要原因是 {@link RoadPlanner#RULE_TOO_STEEP})。 */
		STEEP_AT_END,
		/**
		 * 重放比遊戲嚴：候選走法要挖這條路自己放的方塊，{@link CapturedTerrain#canBreak} 照原始地形(空氣)判不准挖；
		 * 遊戲裡同一次 make_path 自己放的方塊是可以清掉的格子(MakePathTask 的 clearing)。
		 */
		REPLAY_OWN_BLOCK,
		/** 開到，但 goto 從終點走回起點挖放了方塊(離開開好的路、墊了方塊，docs/KNOWN_ISSUES.md R178)；現在表裡沒有這一類，出現就是退步。 */
		GOTO_BACK_PILLARS,
		/** 照規格停下：路要穿過原本走得通的通道，排得到的走法都會把通道兩頭切斷(主要原因是 {@link RoadPlanner#RULE_CUTS_PASSAGE})。 */
		KEEPS_PASSAGE
	}

	/** 一條路的預期：開到({@code stopX}、{@code stopZ} 不用)，或停在哪一欄；與屬於哪一類。 */
	private record Expect(boolean reached, int stopX, int stopZ, Gap gap) {
		static Expect arrive() {
			return new Expect(true, 0, 0, Gap.NONE);
		}

		static Expect arrive(Gap gap) {
			return new Expect(true, 0, 0, gap);
		}

		static Expect stop(int x, int z, Gap gap) {
			return new Expect(false, x, z, gap);
		}

		@Override
		public String toString() {
			return (reached ? "REACHED" : "stop at " + stopX + "," + stopZ) + " " + gap;
		}
	}

	/**
	 * 固定種子取出的 33 條路各自的預期結果(鍵是「地形 起點>終點」)。標成缺口的是已知做不到的，不是規格准許；條數登記在
	 * docs/KNOWN_ISSUES.md 開路那一段。結果變了要逐條看：開到的變成停下是退步，停下的變成開到要更新這張表。
	 */
	private static final Map<String, Expect> EXPECTED = Map.ofEntries(
		Map.entry("1 -101,91,-7>-46,81,16", Expect.arrive()),
		Map.entry("1 -108,44,79>-62,50,42", Expect.arrive()),
		Map.entry("1 -25,81,-15>18,57,99", Expect.arrive()),
		Map.entry("1 -54,45,34>-12,83,144", Expect.stop(-48, 49, Gap.CLIMB_OVER_AIR)),
		Map.entry("1 -75,84,53>8,91,76", Expect.arrive()),
		Map.entry("1 -90,81,105>-59,46,53", Expect.arrive()),
		Map.entry("1 -94,81,104>-68,58,135", Expect.arrive()),
		Map.entry("1 -96,37,-15>-40,81,-12", Expect.stop(-85, -14, Gap.CLIMB_OVER_AIR)),
		Map.entry("1 0,59,77>-114,62,2", Expect.stop(-80, 24, Gap.WALK_BACK_NEEDS_WIDTH)),
		Map.entry("1 14,91,78>-53,85,135", Expect.arrive()),
		Map.entry("1 -86,58,122>-36,81,-14", Expect.stop(-86, 121, Gap.WALLED)),
		Map.entry("2 140,82,-37>78,38,-32", Expect.arrive()),
		Map.entry("2 143,83,-43>257,82,-25", Expect.stop(254, -25, Gap.STEEP_AT_END)),
		Map.entry("2 168,64,-18>281,75,-2", Expect.stop(240, -8, Gap.CLIMB_OVER_AIR)),
		Map.entry("2 241,42,3>329,84,-21", Expect.stop(258, -2, Gap.CLIMB_OVER_AIR)),
		Map.entry("2 332,91,-27>279,65,-28", Expect.arrive()),
		Map.entry("2 337,86,-7>279,73,2", Expect.arrive()),
		Map.entry("2 346,58,-27>208,89,16", Expect.stop(229, 9, Gap.WALLED)),
		Map.entry("2 53,87,2>155,69,-30", Expect.arrive()),
		Map.entry("2 77,44,-3>43,38,20", Expect.arrive()),
		Map.entry("2 91,86,9>36,42,8", Expect.arrive()),
		Map.entry("2 194,55,7>342,87,-28", Expect.stop(198, 6, Gap.WALLED)),
		Map.entry("3 -101,63,-21>-195,44,-20", Expect.arrive()),
		Map.entry("3 -177,41,-101>-94,42,-142", Expect.arrive()),
		Map.entry("3 -270,87,-45>-398,32,-17", Expect.arrive()),
		Map.entry("3 -287,79,-50>-152,44,-11", Expect.arrive()),
		Map.entry("3 -37,81,-23>-139,37,-73", Expect.arrive()),
		Map.entry("3 -437,45,-119>-486,63,-55", Expect.arrive()),
		Map.entry("3 -482,42,-133>-569,34,-104", Expect.arrive()),
		Map.entry("3 -488,84,-145>-548,46,-30", Expect.arrive()),
		Map.entry("3 -514,62,-3>-475,86,-81", Expect.stop(-496, -39, Gap.CLIMB_OVER_AIR)),
		Map.entry("3 -626,83,-29>-623,88,13", Expect.arrive()),
		Map.entry("3 -630,57,-86>-700,46,-134", Expect.stop(-699, -133, Gap.STEEP_AT_END)));

	/** 停下原因：開頭、停在哪一格，接著是哪個走法、到哪一格、被哪條規則在哪一格擋下(見 {@code RoadPlanner})。 */
	private static final Pattern STOP = Pattern.compile("^(?:blocked|unloaded) at (-?\\d+),-?\\d+,(-?\\d+): [A-Z_]+ to -?\\d+,-?\\d+,-?\\d+: (.+?) at -?\\d+,-?\\d+,-?\\d+");

	/**
	 * 停下而不是被牆擋住的路屬於哪一類：先看主要原因的規則，都不是再看明細裡有沒有候選走法要挖這條路自己放的方塊
	 * (明細最後的地形註記，見 {@link RoadReplay.Road#stopDetail})。都不是回 null(新的、沒分類的停下)。
	 */
	private static Gap stopGap(String rule, List<String> detail) {
		if (rule.startsWith(RoadPlanner.RULE_OFF_SLOPE)) return Gap.CLIMB_OVER_AIR;
		if (rule.startsWith(RoadPlanner.RULE_ONE_WAY)) return Gap.WALK_BACK_NEEDS_WIDTH;
		if (rule.startsWith(RoadPlanner.RULE_TOO_STEEP)) return Gap.STEEP_AT_END;
		if (rule.startsWith(RoadPlanner.RULE_CUTS_PASSAGE)) return Gap.KEEPS_PASSAGE;
		boolean ownBlock = detail.stream().anyMatch(d -> d.contains(ActionRules.RULE_NOT_ALLOWED_TO_BREAK) && d.contains(" " + RoadReplay.ROAD_EDIT + "]"));
		return ownBlock ? Gap.REPLAY_OWN_BLOCK : null;
	}

	/** 實際結果與預期不符的說明；相符回 null。 */
	private static String mismatch(Expect want, Expect got) {
		if (want == null) return "不在預期表裡：實際 " + got;
		if (want.equals(got)) return null;
		if (want.reached() && !got.reached()) return "退步：預期 " + want + "，實際 " + got;
		if (got.reached() && got.gap() == Gap.NONE) return "變好了，請更新預期：預期 " + want + "，實際 " + got;
		return "結果變了：預期 " + want + "，實際 " + got;
	}

	/**
	 * 每條路都必須做到的(不分預期)：不挖不准挖的方塊、沒有垂直轉彎、四邊沒有會出事的邊、沒有挖掉走過的地板、台階頭上 4 格高、
	 * 頭上沒有會流下來的岩漿；開到的路長是直線的欄數、從終點再開回起點開得到而且不挖不放；停下的原因帶明細(哪個走法、哪一格、哪條規則)。
	 * 其餘照 {@link #EXPECTED} 逐條比對：哪幾條開到、停下的停在哪一欄、屬於哪一類缺口。
	 */
	@Test
	void randomRoadsAreBuiltAlongTheStraightLineOrStopWithAReason() throws IOException {
		Map<String, Integer> fails = new ConcurrentHashMap<>();
		Map<String, Integer> stops = new ConcurrentHashMap<>();
		Map<String, String> mismatches = new ConcurrentHashMap<>();
		Map<Gap, Integer> gaps = new ConcurrentHashMap<>();
		Set<String> seen = ConcurrentHashMap.newKeySet();
		/** 開到的路加總：{條數, 欄數, 挖, 放, 上, 下}，與最久的排路毫秒。 */
		long[] sums = new long[7];
		List<String> rows = Collections.synchronizedList(new ArrayList<>());
		for (int t = 1; t <= 3; t++) {
			String dir = DIR + t + "/";
			CapturedTerrain original = new CapturedTerrain(dir);
			Sample sample = sample(original, t);
			List<int[][]> pairs = new ArrayList<>(sample.roads());
			pairs.add(sample.fortress());
			int fortressIndex = pairs.size() - 1;
			int terrain = t;
			IntStream.range(0, pairs.size()).parallel().forEach(i -> {
				int[] from = pairs.get(i)[0], to = pairs.get(i)[1];
				String key = terrain + " " + from[0] + "," + from[1] + "," + from[2] + ">" + to[0] + "," + to[1] + "," + to[2];
				seen.add(key);
				CapturedTerrain g = new CapturedTerrain(original);
				int line = new RoadLine(new Goal.Road(from[0], from[1], from[2], to[0], to[1], to[2])).size() - 1;
				RoadReplay.Road r = RoadReplay.open(g, from, to);
				List<String> bad = new ArrayList<>();
				boolean reached = r.status() == SearchResult.Status.REACHED;
				boolean fortress = i == fortressIndex;
				if (fortress && !cause(r.stop()).equals("blocked:protected")) bad.add("fortress_not_stopped_by_protected");
				if (!reached) stops.merge((fortress ? "fortress " : "") + cause(r.stop()), 1, Integer::sum);
				if (reached && r.columns() != line) bad.add("not_line_length");
				if (r.turns(g)[0] > 0) bad.add("perpendicular_turn");
				if (r.turns(g)[1] > 0) bad.add("turn_in_rock");
				if (!r.exposed(g).isEmpty()) bad.add("dangerous_edge");
				if (!r.dugFloors().isEmpty()) bad.add("dug_own_floor");
				if (!protectedDug(g, r).isEmpty()) bad.add("dug_protected");
				if (!r.lowStairs(g).isEmpty()) bad.add("low_stairs");
				if (!r.lavaOverhead(g).isEmpty()) bad.add("lava_overhead");
				Matcher m = reached || r.stop() == null ? null : STOP.matcher(r.stop());
				boolean detailed = m != null && m.find();
				if (!reached && !detailed) bad.add("stop_without_detail");
				String notWalled = reached ? null : r.notWalled(g, from, to);
				List<String> detail = notWalled == null ? List.of() : r.stopDetail(g, from, to);
				String back = "-";
				String gotoBack = "-";
				Expect got;
				if (reached) {
					RoadReplay.Road again = RoadReplay.open(g, to, from);
					back = again.status() + " dug=" + again.breaks() + " placed=" + again.places();
					if (again.status() != SearchResult.Status.REACHED || again.breaks() + again.places() > 0) bad.add("return_road_works");
					int[] walk = gotoBack(g, to, from);
					gotoBack = (walk[2] == 1 ? "reached" : "not_reached") + " dug=" + walk[0] + " placed=" + walk[1];
					if (walk[2] != 1) bad.add("goto_back_unreachable");
					got = Expect.arrive(walk[0] + walk[1] == 0 ? Gap.NONE : Gap.GOTO_BACK_PILLARS);
				} else if (!detailed) {
					got = null;
				} else {
					Gap gap = notWalled == null ? Gap.WALLED : stopGap(m.group(3), detail);
					got = gap == null ? null : Expect.stop(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), gap);
				}
				if (got == null && !reached) bad.add("stop_not_classified");
				String miss = got == null ? null : mismatch(EXPECTED.get(key), got);
				if (miss != null) mismatches.put(key, miss);
				if (got != null) gaps.merge(got.gap(), 1, Integer::sum);
				for (String f : bad) fails.merge(f, 1, Integer::sum);
				synchronized (sums) {
					if (reached && !fortress) {
						sums[0]++;
						sums[1] += r.columns();
						sums[2] += r.breaks();
						sums[3] += r.places();
						sums[4] += r.ups();
						sums[5] += r.downs();
					}
					sums[6] = Math.max(sums[6], r.millis());
				}
				rows.add(String.format("MANYROW%s t=%d %d,%d,%d>%d,%d,%d line=%d cols=%d corners=%d ms=%d dug=%d placed=%d ups=%d downs=%d %s stop=%s | back %s | goto %s | %s | %s",
					fortress ? "_FORTRESS" : "", terrain, from[0], from[1], from[2], to[0], to[1], to[2], line, r.columns(), r.corners(), r.millis(), r.breaks(), r.places(), r.ups(), r.downs(),
					r.status(), r.stop() + (notWalled == null ? "" : " (" + notWalled + ")"), back, gotoBack, got, bad.isEmpty() ? "OK" : String.join("+", bad)));
				for (String w : detail) rows.add(String.format("MANYWHY t=%d %d,%d,%d>%d,%d,%d %s", terrain, from[0], from[1], from[2], to[0], to[1], to[2], w));
			});
		}
		rows.stream().sorted().forEach(System.out::println);
		System.out.println("MANYSUMMARY roads=" + seen.size() + " reached=" + sums[0] + " columns=" + sums[1] + " dug=" + sums[2] + " placed=" + sums[3]
			+ " ups=" + sums[4] + " downs=" + sums[5] + " max_ms=" + sums[6] + " stops=" + new TreeMap<>(stops) + " gaps=" + new TreeMap<>(gaps) + " fails=" + new TreeMap<>(fails));

		for (String key : EXPECTED.keySet()) {
			if (!seen.contains(key)) mismatches.put(key, "預期表裡有、這次沒取樣到(取樣變了，請更新預期)");
		}
		// 快照符合與玩法達標分開報。未分類的路另見 fails。
		int clean = gaps.getOrDefault(Gap.NONE, 0);
		int walled = gaps.getOrDefault(Gap.WALLED, 0);
		int deviations = gaps.values().stream().mapToInt(Integer::intValue).sum() - clean - walled;
		System.out.println("MANYCHECK clean_round_trips=" + clean + " walled=" + walled + " gaps=" + deviations
			+ " safety_or_route_failures=" + fails + " snapshot_differences=" + mismatches.size());
		assertEquals(Map.of(), new TreeMap<>(fails), "每條路都必須做到的規格：\n" + String.join("\n", rows));
		assertEquals(Map.of(), new TreeMap<>(mismatches), "逐條結果與預期表不符：\n" + String.join("\n", rows));
	}
}
