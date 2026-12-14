package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 目標端反查({@link ReverseProbe})的驗證：來路列得全不全、結論和正向搜尋對不對得上。
 * 反查漏掉一條合法來路，就會把有路的地方判成走不到，所以這裡逐條正向移動檢查。
 */
class ReverseProbeTest {
	private static final int SIZE = 10;
	private static final int TOP = 12;
	private static final int ENOUGH = 5_000_000;

	/** 只留「利用既有通道」與「局部修整」的動作，和搜尋的第一階段相同。 */
	private static SearchConfig firstPhaseOnly() {
		Set<MoveKind> kinds = EnumSet.noneOf(MoveKind.class);
		for (MoveKind k : MoveKind.values()) {
			if (k.category() != MoveKind.Category.NEW_PASSAGE) kinds.add(k);
		}
		return SearchConfig.defaults().withDrivers(kinds).withDetourCap(false, 1.0, 0.0)
			.withDiagnosticRelaxation(false).withPartial(false, false).withBudget(ENOUGH, ENOUGH);
	}

	/** 高低不平的小島：有台階、兩三格的落差、缺口、擋頭的突出物、水與梯子。島外是虛空。 */
	private static SyntheticGrid randomIsland(long seed) {
		Random rnd = new Random(seed);
		SyntheticGrid g = new SyntheticGrid();
		int[] heights = {-9, 0, 0, 0, 0, 1, 1, 2, 3, 7};
		for (int x = 0; x < SIZE; x++) {
			for (int z = 0; z < SIZE; z++) {
				int h = heights[rnd.nextInt(heights.length)];
				if (h < 0) continue;
				for (int y = -2; y <= h; y++) g.stone(x, y, z);
				int extra = rnd.nextInt(20);
				if (extra == 0) g.stone(x, h + 2, z);
				else if (extra == 1) g.stone(x, h + 3, z);
				else if (extra == 2) g.water(x, h, z);
				else if (extra == 3) g.ladder(x, h + 1, z).ladder(x, h + 2, z);
			}
		}
		return g;
	}

	private static List<PathStep> firstPhaseMoves(SyntheticGrid g, SearchConfig cfg, int x, int y, int z, boolean shaved) {
		List<PathStep> out = new ArrayList<>();
		ActionRules.expand(g, PathRules.FREE, cfg, x, y, z, 0, 64, false, shaved, cfg.enabledDrivers(),
			new ActionRules.Rejections(), out);
		return out;
	}

	@Test
	void everyFirstPhaseMoveIsFoundAgainFromItsDestination() {
		SearchConfig cfg = firstPhaseOnly();
		Set<MoveKind> seen = EnumSet.noneOf(MoveKind.class);
		int checked = 0, shavedLandings = 0;
		for (long seed = 1; seed <= 12; seed++) {
			SyntheticGrid g = randomIsland(seed);
			for (int x = 0; x < SIZE; x++) {
				for (int z = 0; z < SIZE; z++) {
					for (int y = 0; y <= TOP; y++) {
						for (boolean shaved : new boolean[]{false, true}) {
							// 削過才站得進去的站位，正向搜尋只會在格子本來站不住時用這個旗標展開
							if (shaved && !ReverseProbe.mayLandAfterShave(g, x, y, z)) continue;
							for (PathStep st : firstPhaseMoves(g, cfg, x, y, z, shaved)) {
								if (Pathfinder.Session.landsOnSolid(st.kind())
									&& Double.isNaN(ActionRules.standSurfaceY(g, st.toX(), st.toY(), st.toZ()))
									&& !g.cell(st.toX(), st.toY(), st.toZ()).isWater()) {
									assertTrue(ReverseProbe.mayLandAfterShave(g, st.toX(), st.toY(), st.toZ()),
										"削完才站得進去的終點要符合候選條件 " + st);
									shavedLandings++;
								}
								assertTrue(Math.abs(st.toX() - x) <= ReverseProbe.REACH && Math.abs(st.toZ() - z) <= ReverseProbe.REACH
									&& st.toY() - y <= ReverseProbe.RISE, "來處的範圍要涵蓋 " + st);
								ReverseProbe probe = new ReverseProbe(g, PathRules.FREE, cfg, x, y, z);
								probe.addTarget(new Goal.Block(st.toX(), st.toY(), st.toZ()), st.toX(), st.toY(), st.toZ());
								probe.run(ENOUGH);
								assertTrue(probe.inRegion(x, y, z, shaved),
									"seed " + seed + "：從終點反查要找得到這一步的起點 " + st + (shaved ? "(削過的站位)" : ""));
								seen.add(st.kind());
								checked++;
							}
						}
					}
				}
			}
		}
		assertTrue(checked > 2_000 && shavedLandings > 20, "檢查了 " + checked + " 條移動，其中 " + shavedLandings + " 條落在削過的站位");
		for (MoveKind k : List.of(MoveKind.WALK, MoveKind.DIAGONAL, MoveKind.STEP_UP, MoveKind.STEP_DOWN, MoveKind.FALL,
			MoveKind.SWIM, MoveKind.EXIT_WATER, MoveKind.CLIMB_UP, MoveKind.CLIMB_DOWN,
			MoveKind.SHAVE_AND_STEP, MoveKind.STEP_PILLAR_TO_LEDGE, MoveKind.FILL_GAP_AND_CROSS)) {
			assertTrue(seen.contains(k), "隨機地形要照得到 " + k + "，實際照到 " + seen);
		}
	}

	@Test
	void neverCallsAReachableGoalClosed() {
		SearchConfig cfg = firstPhaseOnly();
		int reachable = 0, closed = 0;
		for (long seed = 1; seed <= 40; seed++) {
			SyntheticGrid g = randomIsland(seed);
			Random rnd = new Random(seed * 31);
			List<int[]> stands = new ArrayList<>();
			for (int x = 0; x < SIZE; x++) {
				for (int z = 0; z < SIZE; z++) {
					for (int y = 0; y <= TOP; y++) {
						if (!Double.isNaN(ActionRules.standSurfaceY(g, x, y, z))) stands.add(new int[]{x, y, z});
					}
				}
			}
			for (int i = 0; i < 12 && stands.size() >= 2; i++) {
				int[] s = stands.get(rnd.nextInt(stands.size()));
				int[] t = stands.get(rnd.nextInt(stands.size()));
				if (s == t) continue;
				Goal goal = new Goal.Block(t[0], t[1], t[2]);
				SearchResult forward = Pathfinder.find(g, s[0], s[1], s[2], goal, PathRules.FREE, 64, cfg);
				ReverseProbe probe = new ReverseProbe(g, PathRules.FREE, cfg, s[0], s[1], s[2]);
				probe.addTarget(goal, t[0], t[1], t[2]);
				ReverseProbe.Verdict verdict = probe.run(ENOUGH);
				String where = "seed " + seed + " " + s[0] + "," + s[1] + "," + s[2] + " -> " + t[0] + "," + t[1] + "," + t[2];
				if (forward.status() == SearchResult.Status.REACHED) {
					reachable++;
					assertEquals(ReverseProbe.Verdict.REACHES_START, verdict, where + "：正向走得到，反查不能說走不到");
				} else {
					assertEquals(SearchResult.Status.NO_PATH, forward.status(), where);
					assertNotEquals(ReverseProbe.Verdict.UNDECIDED, verdict, where + "：小島搜得完，要有結論");
					if (verdict == ReverseProbe.Verdict.CLOSED) closed++;
				}
			}
		}
		assertTrue(reachable > 100 && closed > 10, "走得到 " + reachable + " 組、反查證明走不到 " + closed + " 組");
	}

	@Test
	void targetNobodyCanStandOnIsClosedWithoutAnyWork() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -20);
		SearchConfig cfg = firstPhaseOnly();

		ReverseProbe midAir = new ReverseProbe(g, PathRules.FREE, cfg, 0, 1, 0);
		midAir.addTarget(new Goal.Block(3, 6, 0), 3, 6, 0);
		assertEquals(ReverseProbe.Verdict.CLOSED, midAir.run(ENOUGH));
		assertEquals(0, midAir.work(), "懸空的目標不必展開任何來處");

		ReverseProbe buried = new ReverseProbe(g, PathRules.FREE, cfg, 0, 1, 0);
		buried.addTarget(new Goal.Block(0, -9, 0), 0, -9, 0);
		assertEquals(ReverseProbe.Verdict.CLOSED, buried.run(ENOUGH));
		assertEquals(0, buried.work(), "埋在岩石裡的目標不必展開任何來處");
	}

	@Test
	void targetBehindOneLooseBlockStaysInTheFirstPhase() {
		// 目標有地板，腳那一格被一塊露天的突出物擋住：削掉它再走進去是第一階段的走法
		SyntheticGrid g = new SyntheticGrid().ground(0, -3);
		g.stone(3, 1, 0);
		g.stone(4, 1, 0).stone(4, 2, 0).stone(3, 1, 1).stone(3, 2, 1).stone(3, 1, -1).stone(3, 2, -1);
		SearchConfig cfg = firstPhaseOnly();
		Goal goal = new Goal.Block(3, 1, 0);
		SearchResult forward = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE, 0, cfg);
		assertEquals(SearchResult.Status.REACHED, forward.status());
		assertTrue(forward.steps().stream().anyMatch(s -> s.kind() == MoveKind.SHAVE_AND_STEP), forward.steps().toString());

		ReverseProbe probe = new ReverseProbe(g, PathRules.FREE, cfg, 0, 1, 0);
		probe.addTarget(goal, 3, 1, 0);
		assertEquals(ReverseProbe.Verdict.REACHES_START, probe.run(ENOUGH));
	}

	@Test
	void guidedProbeFindsTheSameCostAsForwardSearch() {
		SearchConfig cfg = firstPhaseOnly();
		int compared = 0;
		for (long seed = 1; seed <= 40; seed++) {
			SyntheticGrid g = randomIsland(seed);
			Random rnd = new Random(seed * 17);
			List<int[]> stands = new ArrayList<>();
			for (int x = 0; x < SIZE; x++) {
				for (int z = 0; z < SIZE; z++) {
					for (int y = 0; y <= TOP; y++) {
						if (!Double.isNaN(ActionRules.standSurfaceY(g, x, y, z))) stands.add(new int[]{x, y, z});
					}
				}
			}
			for (int i = 0; i < 8 && stands.size() >= 2; i++) {
				int[] s = stands.get(rnd.nextInt(stands.size()));
				int[] t = stands.get(rnd.nextInt(stands.size()));
				if (s == t) continue;
				Goal goal = new Goal.Block(t[0], t[1], t[2]);
				SearchResult forward = Pathfinder.find(g, s[0], s[1], s[2], goal, PathRules.FREE, 64, cfg);
				if (forward.status() != SearchResult.Status.REACHED || forward.placeCount() > 0) continue;
				ReverseProbe probe = new ReverseProbe(g, PathRules.FREE, cfg, s[0], s[1], s[2]).guidedTowardStart();
				probe.addTarget(goal, t[0], t[1], t[2]);
				assertEquals(ReverseProbe.Verdict.REACHES_START, probe.run(ENOUGH));
				assertEquals(forward.totalCost(), probe.costFromStart(), 1e-6,
					"seed " + seed + " " + s[0] + "," + s[1] + "," + s[2] + " -> " + t[0] + "," + t[1] + "," + t[2]);
				compared++;
			}
		}
		assertTrue(compared > 100, "比對了 " + compared + " 組");
	}

	@Test
	void sealedRoomIsClosedAndARoomWithADoorIsNot() {
		SearchConfig cfg = firstPhaseOnly();
		SyntheticGrid sealed = new SyntheticGrid().ground(0, 0);
		sealed.fill(5, 1, -2, 9, 3, 2, Cell.solid(15.0, true, true));
		sealed.fill(6, 1, -1, 8, 2, 1, Cell.AIR_INDOOR);
		ReverseProbe a = new ReverseProbe(sealed, PathRules.FREE, cfg, 0, 1, 0);
		a.addTarget(new Goal.Block(7, 1, 0), 7, 1, 0);
		assertEquals(ReverseProbe.Verdict.CLOSED, a.run(ENOUGH));
		assertEquals(9, a.regionSize(), "屋內九個站位");

		SyntheticGrid open = new SyntheticGrid().ground(0, 0);
		open.fill(5, 1, -2, 9, 3, 2, Cell.solid(15.0, true, true));
		open.fill(6, 1, -1, 8, 2, 1, Cell.AIR_INDOOR);
		open.set(9, 1, 0, Cell.AIR_INDOOR).set(9, 2, 0, Cell.AIR_INDOOR);
		ReverseProbe b = new ReverseProbe(open, PathRules.FREE, cfg, 0, 1, 0);
		b.addTarget(new Goal.Block(7, 1, 0), 7, 1, 0);
		assertEquals(ReverseProbe.Verdict.REACHES_START, b.run(ENOUGH));
	}

	@Test
	void unknownCellsNeverProveClosed() {
		// 密室的一面牆外還沒讀到：那裡可能有門，不能下「走不到」的結論
		SearchConfig cfg = firstPhaseOnly();
		SyntheticGrid g = new SyntheticGrid().ground(0, 0);
		g.fill(5, 1, -2, 9, 3, 2, Cell.solid(15.0, true, true));
		g.fill(6, 1, -1, 8, 2, 1, Cell.AIR_INDOOR);
		g.unload(9, 1, 0);
		ReverseProbe probe = new ReverseProbe(g, PathRules.FREE, cfg, 0, 1, 0);
		probe.addTarget(new Goal.Block(7, 1, 0), 7, 1, 0);
		assertEquals(ReverseProbe.Verdict.UNDECIDED, probe.run(ENOUGH));
	}
}
