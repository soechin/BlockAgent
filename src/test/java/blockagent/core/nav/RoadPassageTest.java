package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 開路不能把原本走得通的地方切斷({@link PassageGuard})：路穿過既有的礦道、通道或洞穴之後，原本只用走的互相走得到的地方仍走得到。
 */
class RoadPassageTest {
	private static final PathRules ROAD = PathRules.FREE.builds(true).fallAtMost(1);
	private static final PathRules WALK = PathRules.FREE.walkOnly();
	private static final Cell ROCK = Cell.solid(15.0, true, true);

	private static SearchResult road(NavGrid g, int sx, int sy, int sz, int tx, int ty, int tz) {
		return RouteSearch.find(g, sx, sy, sz, new Goal.Road(sx, sy, sz, tx, ty, tz), ROAD, 0, SearchConfig.defaults());
	}

	private static OverlayGrid built(NavGrid g, SearchResult r) {
		OverlayGrid built = new OverlayGrid(g);
		for (PathStep s : r.steps()) built.apply(s);
		return built;
	}

	/** 只用走的從 a 走得到 b，也從 b 走得到 a。 */
	private static boolean walkableBothWays(NavGrid g, int[] a, int[] b) {
		return walks(g, a, b) && walks(g, b, a);
	}

	private static boolean walks(NavGrid g, int[] a, int[] b) {
		SearchResult r = RouteSearch.find(g, a[0], a[1], a[2], new Goal.Block(b[0], b[1], b[2]), WALK, 0, SearchConfig.defaults());
		return r.status() == SearchResult.Status.REACHED;
	}

	/** 在 (x, z) 這一欄、腳在 y 挖出 4 格高的空間(開路挖的階梯每一階頭上 4 格高)。 */
	private static void stair(SyntheticGrid g, int x, int y, int z) {
		g.fill(x, y, z, x, y + 3, z, Cell.AIR);
	}

	/**
	 * 實玩重現(X 形交叉)：同一條直線上先有一條往北下的階梯礦道，再開一條往南下的。兩條階梯側面交叉成 X，
	 * 新路在交叉處需要地板的格子正是舊礦道人走的那兩格空氣。開完新路之後，舊礦道兩端仍只用走的互相走得到。
	 */
	@Test
	void aSecondStairCrossingTheFirstInAnXKeepsTheFirstWalkable() {
		SyntheticGrid g = new SyntheticGrid().fill(-8, 20, 0, 8, 90, 50, ROCK);
		// 舊礦道：沿 x=0 往北(z 變小)每欄下一格，z=40 腳在 y=73，z=12 腳在 y=45
		for (int z = 12; z <= 40; z++) stair(g, 0, z + 33, z);
		int[] oldTop = {0, 73, 40}, oldBottom = {0, 45, 12};
		assertTrue(walkableBothWays(g, oldTop, oldBottom), "開路前舊礦道兩端走得通");
		// 新路的起點：舊礦道上方的一小間(實玩是人站在 -29,64,22，往 -28,52,35 開)
		g.fill(0, 64, 21, 0, 65, 22, Cell.AIR);

		SearchResult r = road(g, 0, 64, 22, 1, 52, 35);

		assertTrue(walkableBothWays(built(g, r), oldTop, oldBottom), "開完新路之後舊礦道兩端仍走得通：" + r.steps());
		// 目的地太陡，排不出同高接上或上下錯開的高度：停在交叉之前，停下原因說出會切斷既有通道
		assertEquals(SearchResult.Status.PARTIAL, r.status(), r.toString());
		assertTrue(RoadPlanner.stoppedToKeepPassage(r.phase1StopReason()), r.phase1StopReason());
		// 停下原因寫出被切開的兩個站位與做到切開的改動，停下時(開好的那一段已經做了)在世界上重新判斷也成立
		PassageGuard.Apart apart = PassageGuard.Apart.find(r.phase1StopReason());
		assertNotNull(apart, r.phase1StopReason());
		assertTrue(apart.holds(built(g, r), ROAD, SearchConfig.defaults()), "停下時兩個站位互相走得到、做了列出的改動之後走不到：" + apart);
	}

	/**
	 * 1 格寬、2 格高的通道被路斜著穿過，路的兩頭比通道高一格或兩格：路在交叉處需要的地板正是通道人走的那兩格。
	 * 開完之後通道兩端仍只用走的互相走得到，路也開得到(同高接上通道再爬回去)。
	 */
	@Test
	void aOneWideTunnelCrossedDiagonallyStaysWalkable() {
		for (int roadY = 11; roadY <= 12; roadY++) {
			SyntheticGrid g = new SyntheticGrid().fill(-12, 0, -12, 12, 24, 12, ROCK);
			g.fill(-9, 10, 0, 9, 11, 0, Cell.AIR);
			int[] west = {-9, 10, 0}, east = {9, 10, 0};
			g.fill(-6, roadY, -6, -6, roadY + 1, -6, Cell.AIR);

			SearchResult r = road(g, -6, roadY, -6, 6, roadY, 6);

			assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
			assertTrue(walkableBothWays(built(g, r), west, east), "通道兩端仍走得通(路高 " + roadY + ")：" + r.steps());
		}
	}

	/**
	 * 同一條 1 格寬的通道被斜著往下的路穿過，坡度沒有餘裕(每欄下一格)，路經過交叉處時比通道高兩格：
	 * 地板只能墊在通道人走的頭那一格。開完(或停下)之後通道兩端仍只用走的互相走得到。
	 */
	@Test
	void aSteepDiagonalRoadOverAOneWideTunnelDoesNotBlockIt() {
		SyntheticGrid g = new SyntheticGrid().fill(-12, 0, -12, 12, 30, 12, ROCK);
		g.fill(-9, 10, 0, 9, 11, 0, Cell.AIR);
		int[] west = {-9, 10, 0}, east = {9, 10, 0};
		g.fill(-6, 18, -6, -6, 19, -6, Cell.AIR);

		SearchResult r = road(g, -6, 18, -6, 6, 6, 6);

		assertTrue(walkableBothWays(built(g, r), west, east), "通道兩端仍走得通：" + r.steps());
	}

	/** 從地表往下開進地底、再從地底往上開到地表：挖掉地表站位的地板照樣挖得下去，開得到。 */
	@Test
	void roadsIntoAndOutOfTheGroundFromTheSurfaceStillDig() {
		SyntheticGrid down = new SyntheticGrid().ground(0, -30);
		SearchResult r = road(down, 0, 1, 0, 20, -8, 3);
		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.stats().breaksInPath() > 0, "挖了：" + r);

		SyntheticGrid up = new SyntheticGrid().ground(0, -30).fill(0, -8, 0, 0, -7, 0, Cell.AIR);
		r = road(up, 0, -8, 0, 20, 1, -3);
		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
	}

	/** 起伏的地表(一格高的土丘與一格深的坑)：沿地表開路照樣開得到。 */
	@Test
	void aRoadOverBumpySurfaceStillReaches() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -30);
		g.fill(4, 1, -3, 6, 1, 3, ROCK).fill(10, 0, -3, 12, 0, 3, Cell.AIR).fill(15, 1, -3, 15, 2, 3, ROCK);
		SearchResult r = road(g, 0, 1, 0, 20, 1, 0);
		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
	}

	/**
	 * 大洞穴(15 × 15、6 格高)被路從洞壁的半高處橫穿：開完之後洞穴兩邊(路的南北兩側的洞底)仍只用走的互相走得到；
	 * 路下到洞底走過去，兩端都和洞底接得上(規則不要求接上，這是現在排出來的樣子)。
	 */
	@Test
	void aLargeCaveCrossedByARoadStaysConnectedAcrossIt() {
		SyntheticGrid g = new SyntheticGrid().fill(-20, -6, -14, 20, 16, 14, ROCK);
		g.fill(-7, 1, -7, 7, 6, 7, Cell.AIR);
		int[] north = {0, 1, -6}, south = {0, 1, 6};
		g.fill(-16, 3, 0, -16, 4, 0, Cell.AIR);

		SearchResult r = road(g, -16, 3, 0, 16, 3, 0);
		OverlayGrid built = built(g, r);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(walkableBothWays(built, north, south), "洞穴兩邊仍走得通：" + r.steps());
		// 路下到洞底走過去：路的兩端都和洞底接得上
		assertTrue(walkableBothWays(built, new int[] {-16, 3, 0}, north), "路的起點走得到洞底：" + r.steps());
		assertTrue(walkableBothWays(built, new int[] {16, 3, 0}, south), "路的終點走得到洞底：" + r.steps());
	}

	/**
	 * 很深的大洞穴(洞底在路下面 8 格)被路從高處架過：洞穴兩邊經由橋下仍互相走得到。
	 * 路是 3 格寬的橋，和洞底接不上(規則不要求接上：洞底原本就到不了路的高度)。
	 */
	@Test
	void aDeepCaveBridgedHighAboveStaysConnectedUnderTheBridge() {
		SyntheticGrid g = new SyntheticGrid().fill(-20, -12, -14, 20, 16, 14, ROCK);
		g.fill(-7, -5, -7, 7, 6, 7, Cell.AIR);
		int[] north = {0, -5, -6}, south = {0, -5, 6};
		g.fill(-16, 3, 0, -16, 4, 0, Cell.AIR);

		SearchResult r = road(g, -16, 3, 0, 16, 3, 0);
		OverlayGrid built = built(g, r);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(walkableBothWays(built, north, south), "洞穴兩邊仍走得通：" + r.steps());
	}

	/**
	 * 封在岩石裡的一小塊平台(三格站位、沒有路通到外面)，路從它正下方直直穿過、挖掉中間那格的地板：平台兩頭從此走不到對方，
	 * 但它不通到開路影響範圍外面，不是通道(規則只保護有人從外面走進走出的地方)，路照直線開過去，不繞也不停。
	 */
	@Test
	void aSealedLittleLedgeCutByTheRoadDoesNotStopIt() {
		SyntheticGrid g = new SyntheticGrid().fill(-12, 0, -12, 12, 24, 12, ROCK);
		g.fill(-1, 12, 0, 1, 13, 0, Cell.AIR);
		int[] west = {-1, 12, 0}, east = {1, 12, 0};
		g.fill(0, 10, -6, 0, 11, -6, Cell.AIR);
		assertTrue(walkableBothWays(g, west, east), "開路前平台兩頭走得通");

		SearchResult r = road(g, 0, 10, -6, 0, 10, 6);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().allMatch(s -> s.toY() == 10 && s.toX() == 0), "路照直線同高開過去：" + r.steps());
		assertFalse(walkableBothWays(built(g, r), west, east), "路挖掉了平台中間的地板(這一題要的情況)：" + r.steps());
	}
}
