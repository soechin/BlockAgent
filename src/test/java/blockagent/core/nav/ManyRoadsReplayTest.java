package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 在擷取的地獄地形(堡壘那三塊，{@link FortressRoadReplayTest})上，照固定的種子隨機取很多條路，逐條照同一把尺檢查開路：
 * 開到目的地，或停在直線真的被不准挖的方塊整面擋住的地方(不經過排路、直接看地形，{@link RoadReplay.Road#notWalled})；開到時路長就是直線的欄數、沒有垂直轉彎(斜向改走兩步正向經過的轉角不算，見 {@link RoadReplay.Road#corners})、台階頭上 4 格高、四邊沒有會出事的邊、
 * 頭上沒有會流下來的岩漿、沒有挖掉走過的地板、沒有挖掉規則不准挖的方塊；開好之後從終點再開一次回起點，不再挖放；
 * goto 照一般設定從終點走回起點，走得到而且不挖不放(goto 不沿開好的長路走的已知問題見 docs/KNOWN_ISSUES.md R178)。
 * 每條路印一行(排路花的毫秒、挖放、上下台階、goto 走回起點的挖放)，最後印總表。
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

	@Test
	void randomRoadsAreBuiltAlongTheStraightLineOrStopWithAReason() throws IOException {
		Map<String, Integer> fails = new ConcurrentHashMap<>();
		Map<String, Integer> stops = new ConcurrentHashMap<>();
		/** 開到的路加總：{條數, 欄數, 挖, 放, 上, 下}，與最久的排路毫秒。 */
		long[] sums = new long[7];
		List<String> rows = Collections.synchronizedList(new ArrayList<>());
		for (int t = 1; t <= 3; t++) {
			String dir = DIR + t + "/";
			Sample sample = sample(new CapturedTerrain(dir), t);
			List<int[][]> pairs = new ArrayList<>(sample.roads());
			pairs.add(sample.fortress());
			int fortressIndex = pairs.size() - 1;
			int terrain = t;
			IntStream.range(0, pairs.size()).parallel().forEach(i -> {
				int[] from = pairs.get(i)[0], to = pairs.get(i)[1];
				CapturedTerrain g;
				try {
					g = new CapturedTerrain(dir);
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
				int line = new RoadLine(new Goal.Road(from[0], from[1], from[2], to[0], to[1], to[2])).size() - 1;
				RoadReplay.Road r = RoadReplay.open(g, from, to);
				List<String> bad = new ArrayList<>();
				boolean reached = r.status() == SearchResult.Status.REACHED;
				boolean fortress = i == fortressIndex;
				if (fortress && !cause(r.stop()).equals("blocked:protected")) bad.add("fortress_not_stopped_by_protected");
				if (!reached && r.stop() == null) bad.add("stopped_without_reason");
				if (!reached) stops.merge((fortress ? "fortress " : "") + cause(r.stop()), 1, Integer::sum);
				if (reached && r.columns() != line) bad.add("not_line_length");
				if (r.turns(g)[0] > 0) bad.add("perpendicular_turn");
				if (!r.exposed(g).isEmpty()) bad.add("dangerous_edge");
				if (!r.dugFloors().isEmpty()) bad.add("dug_own_floor");
				if (!protectedDug(g, r).isEmpty()) bad.add("dug_protected");
				String notWalled = reached ? null : r.notWalled(g, from, to);
				if (notWalled != null) bad.add("stopped_not_walled");
				if (!r.lowStairs(g).isEmpty()) bad.add("low_stairs");
				if (!r.lavaOverhead(g).isEmpty()) bad.add("lava_overhead");
				String back = "-";
				String gotoBack = "-";
				if (reached) {
					RoadReplay.Road again = RoadReplay.open(g, to, from);
					back = again.status() + " dug=" + again.breaks() + " placed=" + again.places();
					if (again.status() != SearchResult.Status.REACHED || again.breaks() + again.places() > 0) bad.add("return_road_works");
					int[] walk = gotoBack(g, to, from);
					gotoBack = (walk[2] == 1 ? "reached" : "not_reached") + " dug=" + walk[0] + " placed=" + walk[1];
					if (walk[2] != 1 || walk[0] + walk[1] > 0) bad.add("goto_back_works");
				}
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
				rows.add(String.format("MANYROW%s t=%d %d,%d,%d>%d,%d,%d line=%d cols=%d corners=%d ms=%d dug=%d placed=%d ups=%d downs=%d %s stop=%s | back %s | goto %s | %s",
					fortress ? "_FORTRESS" : "", terrain, from[0], from[1], from[2], to[0], to[1], to[2], line, r.columns(), r.corners(), r.millis(), r.breaks(), r.places(), r.ups(), r.downs(),
					r.status(), r.stop() + (notWalled == null ? "" : " (" + notWalled + ")"), back, gotoBack, bad.isEmpty() ? "OK" : String.join("+", bad)));
				if (notWalled != null) {
					for (String w : r.stopDetail(g, from, to)) rows.add(String.format("MANYWHY t=%d %d,%d,%d>%d,%d,%d %s", terrain, from[0], from[1], from[2], to[0], to[1], to[2], w));
				}
			});
		}
		rows.stream().sorted().forEach(System.out::println);
		System.out.println("MANYSUMMARY roads=" + rows.stream().filter(row -> row.startsWith("MANYROW")).count() + " reached=" + sums[0] + " columns=" + sums[1] + " dug=" + sums[2] + " placed=" + sums[3]
			+ " ups=" + sums[4] + " downs=" + sums[5] + " max_ms=" + sums[6] + " stops=" + new TreeMap<>(stops) + " fails=" + new TreeMap<>(fails));

		assertEquals(Map.of(), new TreeMap<>(fails), "每條路都照直線開到或說出停下的原因，路上沒有不合規格的地方：\n" + String.join("\n", rows));
	}
}
