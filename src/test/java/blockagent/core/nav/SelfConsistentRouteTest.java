package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 搜尋排出的路自己前後一致：後面的步驟看得到前面挖開、墊好的格子，不站上前面挖掉的地板，
 * 所以採用前重查({@link PathValidator}，把前面各步的挖放疊上去再驗)不會擋下它。
 * 重查擋下時導航重搜，搜出同一條就以 {@code adoption_recheck_repeated} 結案，人停在原地。
 * <p>
 * 場景都是人站在石頭裡一格寬、兩格高的坑底，要往上挖到別的地方(撿完掉落物爬回上層、挖礦挖到一半要回去的情況)。
 */
class SelfConsistentRouteTest {
	private static final Cell ROCK = Cell.solid(15.0, true, false);
	/** 墊腳方塊給一組(設計取捨：場景最多墊 4 格，給夠不讓材料影響選路)。 */
	private static final int ONE_STACK = 64;
	private static final PathRules NO_BLOCKS = PathRules.FREE.places(false);

	/**
	 * 12-20 {@code mine_natural_return} 的 trip 135、136、140：撿掉落物時從 85,14,93 走回上層。原本排出的路第 0 步 {@code DIG_ASCEND}
	 * 挖掉 85,15,92，第 2 步 {@code STEP_UP} 卻要站上 85,16,92(地板就是剛挖掉的那一格)，每次重查都擋下、重搜又是同一條。
	 */
	@Test
	void replayedMineReturnTripsAreSelfConsistent() throws IOException {
		for (String trip : new String[]{"135", "136", "140"}) {
			SearchDump.Snapshot dump = SearchDump.fromJson(read("self-undermining-" + trip));
			SearchResult r = dump.replay();
			assertEquals(SearchResult.Status.REACHED, r.status(), "trip " + trip);
			assertConsistent(dump.grid(), r, dump.rules(), dump.config(), dump.availableScaffold(), "trip " + trip);
		}
	}

	/**
	 * 擷取的地形 blockagent-end-1 上在水底挖出的坑(頭上那一格是水)：排出的路先往旁邊挖一格、墊高、再搭橋回坑口上方，
	 * 站在剛墊的方塊上、頭在水裡往外游。搜尋站不站得住要和重查用同一個判斷(看這一格與挖放後的地板)，
	 * 不能因為「這一步是墊著方塊過來的」就當成站得住：頭在水裡時從這裡重查只能照水裡的規則展開。
	 */
	@Test
	void judgesStandingAfterABridgeTheWayTheRecheckDoes() throws IOException {
		CapturedTerrain g = new CapturedTerrain(new CapturedTerrain("/blockagent/nav/villages/blockagent-end-1/"));
		g.edits.put(Goal.key(-844, 60, 292), Cell.AIR_INDOOR);
		g.edits.put(Goal.key(-844, 61, 292), Cell.AIR_INDOOR);
		SearchConfig config = SearchConfig.defaults();
		SearchResult r = RouteSearch.find(g, -844, 60, 292, new Goal.Block(-842, 66, 295), PathRules.FREE, ONE_STACK, config);
		assertEquals(SearchResult.Status.REACHED, r.status());
		assertConsistent(g, r, PathRules.FREE, config, ONE_STACK, "水底的坑");
	}

	/** 往上挖一階時挖掉了落腳那一格(之後要當地板的格子)，後面不能再沿著它的上面走過去。 */
	@Test
	void doesNotWalkOverTheCellItDugToStandIn() {
		SyntheticGrid g = pit();
		g.fill(-3, 64, 1, -2, 66, 1, Cell.AIR_INDOOR);
		g.fill(-1, 60, -3, -1, 62, -3, Cell.AIR_INDOOR);
		assertReachesConsistently(g, new Goal.Block(0, 66, 3), NO_BLOCKS, 0, "挖進去站的那一格不能當地板走過");
	}

	/** 往上挖一階時挖掉了頭上那一格，後面不能再跨上一階站在它上面。 */
	@Test
	void doesNotStepUpOntoTheCellItDugForItsHead() {
		SyntheticGrid g = pit();
		g.fill(0, 66, 2, 1, 67, 3, Cell.AIR_INDOOR);
		assertReachesConsistently(g, new Goal.Block(0, 66, 2), PathRules.FREE, ONE_STACK, "挖掉的頭頂那一格不能當台階");
	}

	/** 原地墊高時挖掉了頭頂那一格，後面不能從旁邊跨上一階站在它上面。 */
	@Test
	void doesNotStepUpOntoTheCellItsPillarDug() {
		SyntheticGrid g = pit();
		g.fill(0, 64, 0, 1, 66, 0, Cell.AIR_INDOOR);
		assertReachesConsistently(g, new Goal.Block(-2, 66, -1), PathRules.FREE, ONE_STACK, "墊高挖掉的頭頂那一格不能當台階");
	}

	/** 沒有方塊可墊時挖之字形的階梯上去：每一階站的地板都是還沒挖過的石頭。 */
	@Test
	void zigzagStairStandsOnUndugRock() {
		assertReachesConsistently(pit(), new Goal.Block(1, 64, 0), NO_BLOCKS, 0, "之字形階梯");
	}

	/** 在自己挖開的豎井裡墊高往上：每次墊高挖掉頭頂一格，下一次把方塊墊進這一格。 */
	@Test
	void pillarsUpInsideTheShaftItDigs() {
		SyntheticGrid g = pit();
		SearchResult r = assertReachesConsistently(g, new Goal.Block(0, 64, 0), PathRules.FREE, ONE_STACK, "豎井裡墊高");
		Set<Long> dug = new HashSet<>();
		boolean placedIntoDug = false;
		for (PathStep st : r.steps()) {
			for (PathStep.BlockChange c : st.changes()) {
				long k = Goal.key(c.x(), c.y(), c.z());
				if (c.kind() == PathStep.BlockChange.ChangeKind.BREAK) dug.add(k);
				else if (dug.contains(k)) placedIntoDug = true;
			}
		}
		assertTrue(placedIntoDug, "正上方一路是石頭，最省的是一路墊上去，墊進前一步挖開的格子：" + r.steps());
	}

	/** 石頭裡挖空的坑：(0,60,0) 與 (0,61,0) 是空的，人站在坑底。 */
	private static SyntheticGrid pit() {
		SyntheticGrid g = new SyntheticGrid();
		g.fill(-6, 54, -6, 6, 70, 6, ROCK);
		g.fill(0, 60, 0, 0, 61, 0, Cell.AIR_INDOOR);
		return g;
	}

	private static SearchResult assertReachesConsistently(NavGrid g, Goal goal, PathRules rules, int scaffold, String what) {
		SearchConfig config = SearchConfig.defaults();
		SearchResult r = RouteSearch.find(g, 0, 60, 0, goal, rules, scaffold, config);
		assertEquals(SearchResult.Status.REACHED, r.status(), what);
		assertConsistent(g, r, rules, config, scaffold, what);
		return r;
	}

	private static void assertConsistent(NavGrid g, SearchResult r, PathRules rules, SearchConfig config, int scaffold, String what) {
		List<PathStep> steps = r.steps();
		int bad = PathValidator.firstInvalidStep(g, steps, rules, config, scaffold);
		assertEquals(-1, bad, what + "：第 " + bad + " 步重查不過：" + steps);
	}

	private static String read(String name) throws IOException {
		String path = "/blockagent/nav/dumps/" + name + ".search.json.gz";
		try (InputStream in = SelfConsistentRouteTest.class.getResourceAsStream(path)) {
			assertNotNull(in, "找不到 " + path);
			return new String(new GZIPInputStream(in).readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}
