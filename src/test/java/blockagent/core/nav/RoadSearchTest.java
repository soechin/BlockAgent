package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 開路({@link PathRules#builds})沿直線排({@link RoadPlanner})：只照時間計價、每一步做完都走得回去、站的每一格四邊掉下去會出事的都補成實心
 * (岩漿上因此鋪成三格寬)、不挖會進水的格子。地面頂在 y=0，人站在 y=1。
 */
class RoadSearchTest {
	private static final PathRules ROAD = PathRules.FREE.builds(true).fallAtMost(1);

	private static SearchResult road(SyntheticGrid g, int sx, int sy, int sz, Goal goal) {
		return road(g, sx, sy, sz, goal, ROAD);
	}

	/** 從 (sx, sy, sz) 沿直線開到 {@code goal}(一格或一欄)。 */
	private static SearchResult road(SyntheticGrid g, int sx, int sy, int sz, Goal goal, PathRules rules) {
		Goal.Road road = switch (goal) {
			case Goal.Block b -> new Goal.Road(sx, sy, sz, b.x(), b.y(), b.z());
			case Goal.Column c -> new Goal.Road(sx, sy, sz, c.x(), null, c.z());
			default -> throw new IllegalArgumentException(goal.toString());
		};
		return RouteSearch.find(g, sx, sy, sz, road, rules, 0, SearchConfig.defaults());
	}

	/**
	 * 照 make_path 的做法開到底：排到一段(排滿 {@link RoadPlanner#HORIZON} 欄只留前 {@link RoadPlanner#KEEP} 欄)就疊上那一段的挖放、
	 * 從盡頭接著排，直到不再是 {@code PARTIAL}。回傳最後一次的狀態與停下原因，路線是每一段接起來的。
	 */
	private static SearchResult open(SyntheticGrid g, int sx, int sy, int sz, Goal.Block goal, PathRules rules) {
		Goal.Road road = new Goal.Road(sx, sy, sz, goal.x(), goal.y(), goal.z());
		OverlayGrid built = new OverlayGrid(g);
		List<PathStep> all = new ArrayList<>();
		int x = sx, y = sy, z = sz;
		SearchResult r;
		do {
			r = RouteSearch.find(built, x, y, z, road, all.isEmpty() ? rules : rules.padsStart(false), 0, SearchConfig.defaults());
			for (PathStep st : r.steps()) built.apply(st);
			all.addAll(r.steps());
			if (!r.steps().isEmpty()) {
				x = r.steps().getLast().toX();
				y = r.steps().getLast().toY();
				z = r.steps().getLast().toZ();
			}
		} while (r.status() == SearchResult.Status.PARTIAL && !r.steps().isEmpty());
		return r.withSteps(r.status(), r.phase1StopReason(), all);
	}

	/** 這一步做完之後(疊上整條路的挖放)，能不能從終點只用走的回到起點(斜著上下一階經過轉角，走兩步)。 */
	private static void assertWalkableBothWays(NavGrid g, List<PathStep> steps) {
		OverlayGrid built = new OverlayGrid(g);
		for (PathStep step : steps) built.apply(step);
		for (PathStep step : steps) {
			boolean back = false;
			for (PathStep b : walks(built, step.toX(), step.toY(), step.toZ())) {
				back |= b.toX() == step.fromX() && b.toY() == step.fromY() && b.toZ() == step.fromZ();
				for (PathStep c : walks(built, b.toX(), b.toY(), b.toZ())) {
					back |= c.toX() == step.fromX() && c.toY() == step.fromY() && c.toZ() == step.fromZ();
				}
			}
			assertTrue(back, "走不回去：" + step);
		}
	}

	private static List<PathStep> walks(NavGrid g, int x, int y, int z) {
		List<PathStep> out = new ArrayList<>();
		ActionRules.expand(g, ROAD.walkOnly(), SearchConfig.defaults(), x, y, z, 0, 0, false, false, SearchConfig.defaults().enabledDrivers(),
			new ActionRules.Rejections(), out);
		return out;
	}

	/** 整條路做完之後，站過的每一格四邊(路面那一層)沒有掉下去會出事的邊。 */
	private static void assertNoDangerousEdge(NavGrid g, List<PathStep> steps) {
		OverlayGrid built = new OverlayGrid(g);
		for (PathStep step : steps) built.apply(step);
		for (PathStep step : steps) {
			for (int[] d : ActionRules.CARDINALS) {
				assertFalse(ActionRules.dangerousEdge(built, ROAD, step.toX() + d[0], step.toY() - 1, step.toZ() + d[1]),
					"站在 " + step.toX() + "," + step.toY() + "," + step.toZ() + " 旁邊有會出事的邊：" + steps);
			}
		}
	}

	/** 原本是岩漿的格子裡，整條路放了幾格。 */
	private static long placedIntoLava(NavGrid g, List<PathStep> steps) {
		return steps.stream().flatMap(st -> st.changes().stream())
			.filter(ch -> ch.kind() == PathStep.BlockChange.ChangeKind.PLACE && g.cell(ch.x(), ch.y(), ch.z()).isLava()).count();
	}

	@Test
	void roadPricesDigAndPlaceByTimeOnlyWhileGotoKeepsItsPenalties() {
		assertEquals(NavCosts.PLACE_ACTION_TICKS, NavCosts.placeTicks(ROAD));
		assertEquals(NavCosts.PLACE_ACTION_TICKS + NavCosts.PLACE_PENALTY_TICKS, NavCosts.placeTicks(PathRules.FREE));
		assertEquals(0.0, NavCosts.breakPenalty(ROAD, NavCosts.BREAK_PENALTY_TICKS));
		assertEquals(0.0, NavCosts.breakPenalty(ROAD, NavCosts.OWN_SCAFFOLD_BREAK_PENALTY_TICKS));
		assertEquals(NavCosts.BESIDE_PROTECTED_BREAK_PENALTY_TICKS - NavCosts.BREAK_PENALTY_TICKS,
			NavCosts.breakPenalty(ROAD, NavCosts.BESIDE_PROTECTED_BREAK_PENALTY_TICKS), "離受保護方塊遠一點的差額留著");
		assertEquals(NavCosts.BREAK_PENALTY_TICKS, NavCosts.breakPenalty(PathRules.FREE, NavCosts.BREAK_PENALTY_TICKS));
	}

	/**
	 * 前方整面是不准挖的方塊、旁邊一欄沒載入：停下的原因是被擋住(blocked)，不是沒載入。旁邊沒載入的格子是展開時往側面試到的，
	 * 和往前那一欄無關。
	 */
	@Test
	void aProtectedWallAheadWithAnUnloadedColumnBesideIsBlockedNotUnloaded() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10).fill(5, -10, -3, 5, 12, 3, Cell.solid(15.0, true, true)).protectBox(5, -10, -3, 5, 12, 3);
		g.unloadColumn(4, 1, -10, 12);
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(10, 0));

		assertEquals(SearchResult.Status.PARTIAL, r.status(), r.toString());
		assertTrue(r.phase1StopReason().startsWith("blocked at 5,"), r.phase1StopReason());

		SearchResult atWall = road(g, 4, 1, 0, new Goal.Column(10, 0));
		assertEquals(SearchResult.Status.NO_PATH, atWall.status(), atWall.toString());
		assertTrue(atWall.phase1StopReason().startsWith("blocked at 5,"), atWall.phase1StopReason());
	}

	/** 前方那一欄沒載入：停下的原因是沒載入。 */
	@Test
	void anUnloadedColumnAheadIsUnloaded() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		g.unloadColumn(5, 0, -10, 12);
		SearchResult r = road(g, 4, 1, 0, new Goal.Column(10, 0));

		assertEquals(SearchResult.Status.CHUNK_UNLOADED, r.status(), r.toString());
		assertTrue(r.phase1StopReason().startsWith("unloaded at 5,"), r.phase1StopReason());
	}

	/**
	 * 長的路一次只往前排 {@link RoadPlanner#HORIZON} 欄、只留前 {@link RoadPlanner#KEEP} 欄(停下原因 {@code horizon}，不算失敗)，
	 * 從留下的盡頭接著排，一段一段開到目的地；剩下不到 {@link RoadPlanner#HORIZON} 欄時一次排到。
	 */
	@Test
	void aLongRoadIsPlannedAStretchAtATime() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		int far = 2 * RoadPlanner.HORIZON + 10;
		Goal.Road road = new Goal.Road(0, 1, 0, far, null, 0);
		int x = 0, plans = 0;
		SearchResult r;
		do {
			r = RouteSearch.find(g, x, 1, 0, road, ROAD, 0, SearchConfig.defaults());
			plans++;
			if (r.status() == SearchResult.Status.PARTIAL) {
				assertTrue(r.phase1StopReason().startsWith(RoadPlanner.HORIZON_STOP + " at " + (x + RoadPlanner.KEEP) + ",1,0:"), r.phase1StopReason());
				assertEquals(x + RoadPlanner.KEEP, r.steps().getLast().toX(), r.toString());
			}
			x = r.steps().getLast().toX();
		} while (r.status() == SearchResult.Status.PARTIAL);

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertEquals(far, x);
		assertEquals((far - RoadPlanner.HORIZON + RoadPlanner.KEEP - 1) / RoadPlanner.KEEP + 1, plans, "排滿的每一段走 KEEP 欄");
	}

	/** 下一欄沒載入、而且比 {@link RoadPlanner#KEEP} 遠：排到那裡停下，也只留前 {@link RoadPlanner#KEEP} 欄，走到再接著排(載入的範圍到時候也往前了)。 */
	@Test
	void anUnloadedColumnFartherThanTheKeptStretchKeepsOnlyThatStretch() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		int edge = RoadPlanner.KEEP + 10;
		g.unloadColumn(edge, 0, -10, 12);
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(edge + 10, 0));

		assertEquals(SearchResult.Status.PARTIAL, r.status(), r.toString());
		assertEquals(RoadPlanner.KEEP, r.steps().getLast().toX(), r.toString());
		assertTrue(r.phase1StopReason().startsWith(RoadPlanner.HORIZON_STOP + " at " + RoadPlanner.KEEP + ",1,0:")
			&& r.phase1StopReason().contains("(unloaded there)"), r.phase1StopReason());
	}

	/**
	 * 留下的前段單獨開完會切斷通道、整段計畫沒有(後面的步驟挖出繞路接回去)：截在切斷那一步之前，不留下切斷的通道等下一段。
	 * 岩石裡沿 z=0 有一條 2 格高的通道(路走在裡面)，x=10 有一條南北向的通道和它交叉；計畫第 10 欄那一步把 (10,1,1) 填實，
	 * 北段只剩那個口，第 {@code detourAt} + 1 欄那一步在 x=11..12 挖出繞路接回北段。
	 */
	@Test
	void aKeptStretchThatWouldLeaveAPassageCutStopsBeforeTheCut() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10).fill(-5, 1, -8, 70, 4, 8, Cell.solid(15.0, true, true));
		for (int x = -5; x <= 70; x++) g.air(x, 1, 0).air(x, 2, 0);
		for (int z = -6; z <= 6; z++) g.air(10, 1, z).air(10, 2, z);
		RoadLine line = new RoadLine(new Goal.Road(0, 1, 0, 60, 1, 0));

		int beyondKept = RoadPlanner.KEEP + 5;
		SearchResult cut = RoadPlanner.near(g, line, plan(g, beyondKept), ROAD, SearchConfig.defaults());
		assertEquals(9, cut.steps().size(), "停在把通道口填實的那一步之前：" + cut);
		assertTrue(cut.phase1StopReason().startsWith(RoadPlanner.HORIZON_STOP + " at 9,1,0:"), cut.phase1StopReason());

		SearchResult kept = RoadPlanner.near(g, line, plan(g, RoadPlanner.KEEP - 5), ROAD, SearchConfig.defaults());
		assertEquals(RoadPlanner.KEEP, kept.steps().size(), "繞路也在留下的那一段裡：照常留 KEEP 欄：" + kept);
	}

	/** {@link #aKeptStretchThatWouldLeaveAPassageCutStopsBeforeTheCut} 的計畫：沿 z=0 走到 x=60，排滿而停下。 */
	private static SearchResult plan(SyntheticGrid g, int detourAt) {
		List<PathStep> steps = new ArrayList<>();
		for (int i = 0; i < 60; i++) {
			List<PathStep.BlockChange> changes = new ArrayList<>();
			if (i == 9) changes.add(PathStep.BlockChange.placeBlock(10, 1, 1, 10, 0, 1));
			if (i == detourAt) {
				for (int[] c : new int[][] {{12, 1}, {12, 2}, {12, 3}, {11, 3}}) {
					changes.add(PathStep.BlockChange.breakBlock(c[0], 1, c[1]));
					changes.add(PathStep.BlockChange.breakBlock(c[0], 2, c[1]));
				}
			}
			steps.add(new PathStep(MoveKind.WALK, i, 1, 0, i + 1, 1, 0, changes, i == 9 ? 1 : 0, 5.0, 40, false, true));
		}
		assertTrue(PassageGuard.check(g, steps, ROAD, SearchConfig.defaults()).isEmpty(), "整段計畫沒有切斷");
		assertFalse(PassageGuard.check(g, steps.subList(0, 10), ROAD, SearchConfig.defaults()).isEmpty(), "只開到填實那一步會切斷");
		SearchResult.SearchStats stats = new SearchResult.SearchStats(0, 0, 1, 0, 0, 0, 0, 0, 0, false, 0, 0, 0, 0, 0, 0, 0, 0, steps.size(), 8, 1);
		return new SearchResult(SearchResult.Status.PARTIAL, 2, RoadPlanner.HORIZON_STOP + " at 60,1,0: plans at most " + RoadPlanner.HORIZON
			+ " columns at a time; one_way=0 cuts_passage=0", steps, 0, Set.of(), false, stats);
	}

	/** 從 3 格高的高台往下：不跳下去(單向)，在高台裡一格一格往下挖成台階。 */
	@Test
	void fromAPlateauTheRoadStepsDownOneBlockAtATime() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10).fill(-3, 1, -3, 5, 3, 3, Cell.solid(15.0, true, true));
		SearchResult r = road(g, 0, 4, 0, new Goal.Column(12, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		for (PathStep s : r.steps()) {
			assertTrue(Math.abs(s.toY() - s.fromY()) <= 1, "一步最多升降一格：" + s);
			assertFalse(s.kind() == MoveKind.FALL, "不跳下去：" + s);
		}
		assertWalkableBothWays(g, r.steps());
	}

	/** 上 3 格高的山壁：不原地墊高(墊完原地被方塊佔住，走不回去)，挖進山壁一格一格往上。 */
	@Test
	void upACliffTheRoadDigsStepsInsteadOfPillaring() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10).fill(5, 1, -3, 15, 3, 3, Cell.solid(15.0, true, true));
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(10, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().noneMatch(s -> s.kind() == MoveKind.PILLAR_UP), "沒有原地墊高：" + r.steps());
		assertWalkableBothWays(g, r.steps());
	}

	/** 挖出來的每一階頭上的淨空(格)：往下挖是下一階那一欄，往上挖是起點那一欄，從腳那一格往上數到第一個擋住的。 */
	private static List<Integer> stairHeadroom(NavGrid built, List<PathStep> steps) {
		List<Integer> heights = new ArrayList<>();
		for (PathStep s : steps) {
			if (s.kind() != MoveKind.DIG_ASCEND && s.kind() != MoveKind.DIG_DESCEND) continue;
			boolean down = s.kind() == MoveKind.DIG_DESCEND;
			int x = down ? s.toX() : s.fromX(), y = down ? s.toY() : s.fromY(), z = down ? s.toZ() : s.fromZ();
			int h = 0;
			while (h < 8 && built.cell(x, y + h, z).passable()) h++;
			heights.add(h);
		}
		return heights;
	}

	/**
	 * 在整片岩石裡(上面也是岩石)挖階梯往下、再往上(使用者定的路的規格)：每一階頭上比剛好過得去多留一格，共 4 格高，往下走時看得到下面的路；
	 * 只多這一格。goto 自己挖的階梯不多留(3 格)。
	 */
	@Test
	void stairsDugForARoadHaveOneMoreBlockOfHeadroom() {
		Cell rock = Cell.solid(15.0, true, true);
		SyntheticGrid down = new SyntheticGrid().fill(-4, -20, -6, 20, 12, 6, rock).fill(0, 1, 0, 0, 2, 0, Cell.AIR);
		SearchResult r = road(down, 0, 1, 0, new Goal.Block(10, -5, 0));
		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		List<Integer> heights = stairHeadroom(built(down, r.steps()), r.steps());
		assertTrue(heights.size() >= 5 && heights.stream().allMatch(h -> h == 4), "往下每一階 4 格高：" + heights + " " + r.steps());

		SyntheticGrid up = new SyntheticGrid().fill(-4, -20, -6, 20, 12, 6, rock).fill(0, -6, 0, 0, -5, 0, Cell.AIR);
		r = road(up, 0, -6, 0, new Goal.Block(10, 1, 0));
		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		heights = stairHeadroom(built(up, r.steps()), r.steps());
		assertTrue(heights.size() >= 5 && heights.stream().allMatch(h -> h == 4), "往上每一階 4 格高：" + heights + " " + r.steps());

		SearchResult walk = Pathfinder.find(down, 0, 1, 0, new Goal.Block(10, -5, 0), PathRules.FREE, 0, SearchConfig.defaults().withBudget(60_000, 60_000));
		assertEquals(SearchResult.Status.REACHED, walk.status(), walk.toString());
		List<Integer> gotoHeights = stairHeadroom(built(down, walk.steps()), walk.steps());
		assertTrue(!gotoHeights.isEmpty() && gotoHeights.stream().allMatch(h -> h == 3), "goto 挖的不多留：" + gotoHeights + " " + walk.steps());
	}

	/**
	 * 斜著穿過整片岩石(使用者要求：路是給玩家走的，不能一直轉彎)：每一步都斜著走、兩個轉角一起挖開，沿對角線直走不轉彎，
	 * 開好之後只用走的來回都走得通。goto 自己挖照東南西北一格一格挖(不多挖轉角)。
	 */
	@Test
	void aDiagonalTunnelIsDugStraightAlongTheDiagonal() {
		Cell rock = Cell.solid(15.0, true, true);
		SyntheticGrid g = new SyntheticGrid().fill(-4, -10, -4, 14, 12, 14, rock).fill(0, 1, 0, 0, 2, 0, Cell.AIR);
		SearchResult r = road(g, 0, 1, 0, new Goal.Block(10, 1, 10));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().allMatch(s -> s.toX() - s.fromX() == 1 && s.toZ() - s.fromZ() == 1 && s.toY() == 1),
			"每一步都沿對角線斜著走：" + r.steps());
		OverlayGrid built = built(g, r.steps());
		for (PathStep s : r.steps()) {
			for (int y = 1; y <= 2; y++) {
				assertTrue(built.cell(s.toX(), y, s.fromZ()).passable() && built.cell(s.fromX(), y, s.toZ()).passable(), "兩個轉角挖開：" + s);
			}
		}
		assertWalkableBothWays(g, r.steps());

		SearchResult walk = Pathfinder.find(g, 0, 1, 0, new Goal.Block(10, 1, 10), PathRules.FREE, 0, SearchConfig.defaults().withBudget(60_000, 60_000));
		assertEquals(SearchResult.Status.REACHED, walk.status(), walk.toString());
		assertTrue(walk.steps().stream().allMatch(s -> s.toX() == s.fromX() || s.toZ() == s.fromZ()), "goto 照東南西北挖：" + walk.steps());
	}

	/**
	 * 頭頂是岩石、腳下一路空到底(地獄堡壘第 3 條在 -656,49,-140 那一段：路貼著岩石頂鋪在空中；起點站在一根柱子上，第一步把落腳處補好)：
	 * 斜向的一步要挖開兩個轉角與終點的頭，
	 * 再鋪上終點的路面。斜著鋪照斜著平挖一樣挖開，沿對角線直走；不因為斜著挖要有地板、斜著鋪又不挖，就改走兩步正向經過轉角
	 * (那樣在岩石裡是東一格、北一格的鋸齒)。開好之後只用走的來回都走得通。
	 */
	@Test
	void underARockCeilingOverAVoidTheDiagonalIsDugAndPavedStraight() {
		Cell rock = Cell.solid(15.0, true, true);
		SyntheticGrid g = new SyntheticGrid().ground(0, -20).fill(-4, -19, -4, 14, 0, 14, Cell.AIR).fill(-4, 2, -4, 14, 6, 14, rock).set(0, 0, 0, rock)
			.set(0, 2, 0, Cell.AIR);
		SearchResult r = road(g, 0, 1, 0, new Goal.Block(10, 1, 10), ROAD.padsStart(true));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().allMatch(s -> s.toX() - s.fromX() == 1 && s.toZ() - s.fromZ() == 1 && s.toY() == 1),
			"每一步都沿對角線斜著走：" + r.steps());
		OverlayGrid built = built(g, r.steps());
		for (PathStep s : r.steps()) {
			assertTrue(built.cell(s.toX(), 2, s.fromZ()).passable() && built.cell(s.fromX(), 2, s.toZ()).passable(), "兩個轉角的頭挖開：" + s);
			assertTrue(built.cell(s.toX(), 0, s.toZ()).solidSupport(), "終點鋪上路面：" + s);
		}
		assertWalkableBothWays(g, r.steps());
		assertNoDangerousEdge(g, r.steps());
	}

	/**
	 * 岩石裡斜著往下、以及不是 45 度的斜線：每一步往前一欄，落在起點到目的地那條直線上，一次最多轉 45 度(直走與斜走交替)，
	 * 不開東一格、南一格的鋸齒。
	 */
	@Test
	void tunnelsThroughRockFollowTheStraightLineColumnByColumn() {
		Cell rock = Cell.solid(15.0, true, true);
		for (int[] goal : new int[][] {{12, -5, 12}, {16, 1, 8}, {-12, 4, 10}}) {
			SyntheticGrid g = new SyntheticGrid().fill(-20, -20, -4, 24, 12, 18, rock).fill(0, 1, 0, 0, 2, 0, Cell.AIR);
			SearchResult r = road(g, 0, 1, 0, new Goal.Block(goal[0], goal[1], goal[2]));
			assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
			RoadLine line = new RoadLine(new Goal.Road(0, 1, 0, goal[0], goal[1], goal[2]));
			assertEquals(line.size() - 1, r.steps().size(), "每一步往前一欄：" + r.steps());
			PathStep prev = null;
			for (int i = 0; i < r.steps().size(); i++) {
				PathStep s = r.steps().get(i);
				assertTrue(s.toX() == line.x(i + 1) && s.toZ() == line.z(i + 1), "落在直線上：" + s);
				if (prev != null) {
					int dot = Integer.signum(prev.toX() - prev.fromX()) * Integer.signum(s.toX() - s.fromX())
						+ Integer.signum(prev.toZ() - prev.fromZ()) * Integer.signum(s.toZ() - s.fromZ());
					assertTrue(dot > 0, "一次最多轉 45 度：" + prev + " → " + s);
				}
				prev = s;
			}
			assertWalkableBothWays(g, r.steps());
		}
	}

	/**
	 * 繞不過的寬岩漿池：直直鋪過去，岩漿上的路三格寬。每一步把前方與兩側補成實心(前方那格就是下一步的路面)，
	 * 價錢是走一格加上每一格放置的時間。
	 */
	@Test
	void lavaIsPavedThreeWideAndPricedAsThreePlacements() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = 3; x <= 8; x++) {
			for (int z = -60; z <= 60; z++) {
				g.lava(x, 0, z);
				g.lava(x, -1, z);
			}
		}
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(12, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().allMatch(s -> s.toZ() == 0), "直直鋪過去：" + r.steps());
		assertEquals(18, placedIntoLava(g, r.steps()), "岩漿上 6 格長、3 格寬：" + r.steps());
		assertNoDangerousEdge(g, r.steps());
		for (PathStep s : r.steps()) {
			assertEquals(NavCosts.flatOneBlockTicks(ROAD.sprints()) + s.placeCount() * NavCosts.PLACE_ACTION_TICKS, s.costTicks(), 1e-6, "只算時間：" + s);
		}
		assertWalkableBothWays(g, r.steps());
	}

	/** 兩層厚的岩漿塊當地板(挖不出底下站得住的溝)：挖掉換成實心方塊再走上去，不站在岩漿塊上。 */
	@Test
	void aMagmaFloorIsReplaced() {
		Cell magma = new Cell(Cell.StateKind.KNOWN, 0.0, 1.0, List.of(Box3.FULL), false, false, false, Cell.FluidKind.NONE,
			Cell.ClimbKind.NONE, Cell.DoorKind.NONE, null, false, false, false, Cell.HazardKind.CONTACT_DAMAGE, false, true, true, 10.0);
		SyntheticGrid g = new SyntheticGrid().ground(0, -10).fill(3, -1, -60, 6, 0, 60, magma);
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(10, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		List<PathStep> paved = r.steps().stream().filter(s -> s.kind() == MoveKind.PAVE).toList();
		assertEquals(4, paved.size(), r.steps().toString());
		for (PathStep s : paved) {
			assertEquals(1, s.breakCount(), "挖掉岩漿塊：" + s);
			assertEquals(1, s.placeCount(), "換成實心方塊：" + s);
		}
	}

	/**
	 * 靈魂沙(比整格矮)的地面夾在兩排岩漿塊中間：人靠邊站時身體架在比較高的岩漿塊上，原版當成踩著岩漿塊(遊戲測試：地獄開路下一階落在
	 * 靈魂沙上、旁邊是岩漿塊，被燙到)。路不站在這種格子；斜走的轉角腳下也不是岩漿塊。
	 */
	@Test
	void theRoadDoesNotStandOnALowFloorBesideMagma() {
		Cell magma = new Cell(Cell.StateKind.KNOWN, 0.0, 1.0, List.of(Box3.FULL), false, false, false, Cell.FluidKind.NONE,
			Cell.ClimbKind.NONE, Cell.DoorKind.NONE, null, false, false, false, Cell.HazardKind.CONTACT_DAMAGE, false, true, true, 10.0);
		Cell soulSand = new Cell(Cell.StateKind.KNOWN, 0.0, 0.875, List.of(new Box3(0, 0, 0, 1, 0.875, 1)), true, false, false,
			Cell.FluidKind.NONE, Cell.ClimbKind.NONE, Cell.DoorKind.NONE, null, false, false, false, Cell.HazardKind.NONE, false, true, true, 10.0);
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = 3; x <= 8; x++) {
			g.set(x, 0, 0, soulSand);
			for (int z = -3; z <= 3; z += 2) g.set(x, 0, z, magma);
		}
		for (int x = 3; x <= 8; x++) {
			g.set(x, 0, -2, soulSand);
			g.set(x, 0, 2, soulSand);
		}
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(12, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		for (PathStep s : r.steps()) {
			Cell floor = g.cell(s.toX(), 0, s.toZ());
			boolean replaced = s.changes().stream().anyMatch(c -> c.y() == 0 && c.x() == s.toX() && c.z() == s.toZ());
			if (s.toY() != 1 || replaced || floor.maxY() >= 1.0) continue;
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					assertFalse(g.cell(s.toX() + dx, 0, s.toZ() + dz).isHarmful(), "站在矮地板上、旁邊是岩漿塊：" + s);
				}
			}
			if (s.toX() != s.fromX() && s.toZ() != s.fromZ()) {
				assertFalse(g.cell(s.toX(), 0, s.fromZ()).isHarmful() || g.cell(s.fromX(), 0, s.toZ()).isHarmful(), "斜走的轉角是岩漿塊：" + s);
			}
		}
	}

	/**
	 * 一條岩漿塊堤道，兩側地面是岩漿、身體高度是基岩牆(只能走堤道)：岩漿塊挖掉換成填料，旁邊是岩漿也照換
	 * (挖掉後同一步馬上放回)，兩側的岩漿一起補成實心。
	 */
	@Test
	void aMagmaCausewayBesideLavaIsReplacedToo() {
		Cell magma = new Cell(Cell.StateKind.KNOWN, 0.0, 1.0, List.of(Box3.FULL), false, false, false, Cell.FluidKind.NONE,
			Cell.ClimbKind.NONE, Cell.DoorKind.NONE, null, false, false, false, Cell.HazardKind.CONTACT_DAMAGE, false, true, true, 10.0);
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = 3; x <= 8; x++) {
			for (int z = -60; z <= 60; z++) {
				g.lava(x, -1, z);
				if (z == 0) g.set(x, 0, z, magma);
				else g.lava(x, 0, z);
			}
		}
		g.fill(3, 1, -60, 8, 3, -1, Cell.solid(Double.POSITIVE_INFINITY, false, true));
		g.fill(3, 1, 1, 8, 3, 60, Cell.solid(Double.POSITIVE_INFINITY, false, true));
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(12, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		List<PathStep> onMagma = r.steps().stream().filter(s -> s.kind() == MoveKind.PAVE && s.breakCount() == 1).toList();
		assertEquals(6, onMagma.size(), "堤道每一格都換掉：" + r.steps());
		for (PathStep s : onMagma) assertEquals(3, s.placeCount(), "換掉的落腳面加兩側：" + s);
	}

	/** 牆裡有水：開路不挖貼著水的格子(水會把路淹掉)，goto 照舊會挖。 */
	@Test
	void theRoadDoesNotDigBesideWaterButGotoStillDoes() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10).fill(5, 1, -2, 5, 3, 2, Cell.solid(15.0, true, true));
		for (int z = -2; z <= 2; z++) if (z != 0) g.water(6, 1, z);
		g.water(6, 2, 0);
		for (int z = -40; z <= 40; z++) {
			if (Math.abs(z) > 2) g.fill(5, 1, z, 5, 3, z, Cell.solid(Double.POSITIVE_INFINITY, false, true));
		}
		SearchResult roadResult = road(g, 0, 1, 0, new Goal.Column(10, 0));
		assertEquals(SearchResult.Status.REACHED, roadResult.status(), "可降一層安全穿過牆下");
		assertTrue(roadResult.breakCount() > 0, "確實有挖掘才驗得到防水限制");
		for (PathStep s : roadResult.steps()) {
			for (PathStep.BlockChange ch : s.changes()) {
				if (ch.kind() != PathStep.BlockChange.ChangeKind.BREAK) continue;
				for (int[] d : ActionRules.CARDINALS) assertFalse(g.cell(ch.x() + d[0], ch.y(), ch.z() + d[1]).isWater(), "挖了貼著水的格子：" + ch);
				assertFalse(g.cell(ch.x(), ch.y() + 1, ch.z()).isWater(), "挖了水底下的格子：" + ch);
			}
		}
		SearchResult gotoResult = Pathfinder.find(g, 0, 1, 0, new Goal.Column(10, 0), PathRules.FREE, 64, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, gotoResult.status(), gotoResult.toString());
	}

	@Test
	void onlyRoadRefusesTheOnlyTunnelBesideWater() {
		// 基岩牆只開一條可挖通道，側面一格水，水的另一端仍是基岩。
		Cell fixed = Cell.solid(Double.POSITIVE_INFINITY, false, true);
		SyntheticGrid g = new SyntheticGrid().defaultCell(fixed).fill(0, 1, 0, 10, 3, 0, Cell.AIR);
		// 不論平挖或往上挖階梯都要打掉頭部這一格。
		g.stone(5, 1, 0).stone(5, 2, 0).water(5, 2, 1);
		SearchResult ordinary = Pathfinder.find(g, 0, 1, 0, new Goal.Block(10, 1, 0), PathRules.FREE, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, ordinary.status());
		assertTrue(ordinary.steps().stream().flatMap(s -> s.changes().stream())
			.anyMatch(c -> c.kind() == PathStep.BlockChange.ChangeKind.BREAK && c.x() == 5 && c.y() == 2 && c.z() == 0), ordinary.toString());
		SearchResult blocked = road(g, 0, 1, 0, new Goal.Column(10, 0));
		assertEquals(SearchResult.Status.PARTIAL, blocked.status(), blocked.toString());
		assertEquals(4, blocked.steps().getLast().toX());
		assertTrue(blocked.phase1StopReason().startsWith("blocked at 5,"), blocked.phase1StopReason());
		g.stone(5, 2, 1);
		assertEquals(SearchResult.Status.REACHED, road(g, 0, 1, 0, new Goal.Column(10, 0)).status(), "移除水後通道可挖");
	}

	/**
	 * 在岩漿湖上鋪路途中轉彎(目的地偏向一側)：前一步補的側邊就是下一步的落腳面，搜尋看得到自己鋪好的路面，
	 * 不再鋪一次，整條路通過採用前的重查。
	 */
	@Test
	void aRoadTurningOnLavaPassesTheAdoptionRecheck() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = 3; x <= 20; x++) {
			for (int z = -30; z <= 30; z++) {
				g.lava(x, 0, z);
				g.lava(x, -1, z);
			}
		}
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(24, 12));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().anyMatch(st -> st.kind() == MoveKind.PAVE), r.steps().toString());
		assertEquals(-1, PathValidator.firstInvalidStep(g, r.steps(), ROAD, SearchConfig.defaults(), 256), r.steps().toString());
	}

	/** 圓心 (cx, cz)、半徑 r 的兩層深岩漿湖(湖面在地面那一層)；邊界取 r² + r，免得上下左右各凸出孤零零的一格。 */
	private static SyntheticGrid roundLavaLake(int cx, int cz, int r) {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = cx - r; x <= cx + r; x++) {
			for (int z = cz - r; z <= cz + r; z++) {
				if ((x - cx) * (x - cx) + (z - cz) * (z - cz) > r * r + r) continue;
				g.lava(x, 0, z);
				g.lava(x, -1, z);
			}
		}
		return g;
	}

	/** 路線穿過半徑 12 的圓形岩漿湖正中間：照直線鋪過去，不沿岸繞。 */
	@Test
	void aRoadThroughTheMiddleOfARoundLavaLakeIsPavedAcross() {
		SyntheticGrid g = roundLavaLake(20, 0, 12);
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(40, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().allMatch(st -> st.toZ() == 0), "直直鋪過湖：" + r.steps());
		assertNoDangerousEdge(g, r.steps());
	}

	/**
	 * 路線只擦到半徑 12 的圓形岩漿湖的邊(切進 2 格)：照直線走，踩進湖的那幾格鋪過去，岸邊與湖上每一格四邊都沒有會出事的邊。
	 */
	@Test
	void aRoadThatOnlyGrazesARoundLavaLakeStaysOnTheLine() {
		SyntheticGrid g = roundLavaLake(20, 10, 12);
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(40, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().allMatch(st -> st.toZ() == 0), "照直線走：" + r.steps());
		assertNoDangerousEdge(g, r.steps());
		assertWalkableBothWays(g, r.steps());
	}

	/**
	 * 岩漿海比路面低一格(地獄常見：岸比岩漿面高一格)：路面放在岩漿正上方的空格，一腳踩空就落進岩漿，
	 * 和鋪在岩漿面上一樣鋪成 3 格寬，不搭一格寬的橋。
	 */
	@Test
	void aRoadJustAboveLavaIsPavedThreeWideNotBridged() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = 3; x <= 8; x++) {
			for (int z = -60; z <= 60; z++) {
				g.set(x, 0, z, Cell.AIR);
				g.lava(x, -1, z);
			}
		}
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(12, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().noneMatch(st -> st.kind() == MoveKind.BRIDGE || st.kind() == MoveKind.FILL_GAP_AND_CROSS),
			"不搭一格寬的橋：" + r.steps());
		assertTrue(r.steps().stream().allMatch(s -> s.toZ() == 0 && s.toY() == 1), "直直鋪過去：" + r.steps());
		assertEquals(18, r.placeCount(), "岩漿上方 6 格長、3 格寬：" + r.steps());
		assertNoDangerousEdge(g, r.steps());
	}

	/**
	 * 橫過深谷的橋，中間經過一座石台，橋面底下隔一格空氣就是石台(掉到石台上落差 2 格，沒事)：橋整段都是 3 格寬，
	 * 不在石台上方縮成 1 格寬再變回 3 格(一段懸空的路，寬度最多變一次)。
	 */
	@Test
	void aHighBridgeStaysThreeWideOverAShallowSpotInTheMiddle() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -30);
		g.fill(3, -30, -20, 12, 0, 20, Cell.AIR);
		g.fill(7, -30, -20, 8, -3, 20, Cell.solid(Double.POSITIVE_INFINITY, false, true));
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(16, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertNoDangerousEdge(g, r.steps());
		OverlayGrid built = new OverlayGrid(g);
		for (PathStep step : r.steps()) built.apply(step);
		for (PathStep step : r.steps()) {
			if (step.toX() < 3 || step.toX() > 12) continue;
			for (int[] d : ActionRules.CARDINALS) {
				assertTrue(built.cell(step.toX() + d[0], 0, step.toZ() + d[1]).solidSupport(),
					"橋上每一格四邊都是路面(石台上方也是)：" + step + " " + r.steps());
			}
		}
	}

	/**
	 * 從 12 格高的高台開到深谷對岸的低地(堡壘驗收第 1 條結尾那種在半空往下的階梯)：一步最多降一格，懸空的每一階都是 3 格寬，
	 * 開好之後只用走的上下都走得通、不必再挖放。
	 */
	@Test
	void aStaircaseDownInTheAirIsThreeWideAndWalkableBothWays() {
		Cell rock = Cell.solid(15.0, true, true);
		SyntheticGrid g = new SyntheticGrid().ground(0, -30);
		g.fill(-4, 1, -4, 0, 12, 4, rock);
		g.fill(1, -30, -20, 16, 0, 20, Cell.AIR);
		SearchResult r = road(g, -2, 13, 0, new Goal.Block(20, 1, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		for (PathStep s : r.steps()) assertTrue(Math.abs(s.toY() - s.fromY()) <= 1, "一步最多升降一格：" + s);
		assertNoDangerousEdge(g, r.steps());
		assertWalkableBothWays(g, r.steps());
		OverlayGrid built = new OverlayGrid(g);
		for (PathStep step : r.steps()) built.apply(step);
		int suspended = 0;
		for (PathStep step : r.steps()) {
			if (step.toX() < 1 || step.toX() > 16) continue;
			suspended++;
			for (int dz : new int[] {-1, 1}) {
				assertTrue(built.cell(step.toX(), step.toY() - 1, step.toZ() + dz).solidSupport(), "懸空的每一階兩側都是路面(3 格寬)：" + step + " " + r.steps());
			}
		}
		assertTrue(suspended >= 12, "真的在半空往下：" + r.steps());

		PathRules walkOnly = ROAD.walkOnly();
		SearchResult up = Pathfinder.find(built, 20, 1, 0, new Goal.Block(-2, 13, 0), walkOnly, 0, SearchConfig.defaults());
		SearchResult down = Pathfinder.find(built, -2, 13, 0, new Goal.Block(20, 1, 0), walkOnly, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, up.status(), "走得上去：" + up);
		assertEquals(SearchResult.Status.REACHED, down.status(), "走得下來：" + down);
		assertEquals(0, up.breakCount() + up.placeCount() + down.breakCount() + down.placeCount(), "上下都不必再挖放");
	}

	/** (x, y, z) 站的格子周圍八格(路面那一層)裡，掉下去會出事的。 */
	private static List<String> dangerousAround(NavGrid g, int x, int y, int z) {
		List<String> open = new ArrayList<>();
		for (int[][] dirs : new int[][][] {ActionRules.CARDINALS, ActionRules.DIAGONALS}) {
			for (int[] d : dirs) {
				if (ActionRules.dangerousEdge(g, ROAD, x + d[0], y - 1, z + d[1])) open.add((x + d[0]) + "," + (y - 1) + "," + (z + d[1]));
			}
		}
		return open;
	}

	private static OverlayGrid built(NavGrid g, List<PathStep> steps) {
		OverlayGrid built = new OverlayGrid(g);
		for (PathStep step : steps) built.apply(step);
		return built;
	}

	/**
	 * 起點在半空(像地獄門開在半空，門外只有一格站得住)：開路的第一步先把起點周圍八格裡掉下去會出事的補成實心，
	 * 不准放的那一格(門框、別人的方塊)跳過，照樣開得出去。只有從路的起點出發時才補(PathRules.padsStart)。
	 */
	@Test
	void aStartInMidAirGetsFirmFootingAroundItWithTheFirstStep() {
		Cell rock = Cell.solid(15.0, true, true);
		SyntheticGrid g = new SyntheticGrid().ground(0, -30);
		g.fill(0, 1, 0, 0, 12, 0, rock);
		g.noScaffold(-1, 12, 1);
		SearchResult r = road(g, 0, 13, 0, new Goal.Block(20, 1, 0), ROAD.padsStart(true));

		assertEquals(8, dangerousAround(g, 0, 13, 0).size(), "起點周圍八格都會出事");
		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertEquals(List.of("-1,12,1"), dangerousAround(built(g, r.steps()), 0, 13, 0), "起點周圍只剩不准放的那一格：" + r.steps());
		assertEquals(List.of("-1,12,1"), dangerousAround(built(g, List.of(r.steps().getFirst())), 0, 13, 0),
			"起點的落腳處在第一步就補好：" + r.steps().getFirst());
		assertNoDangerousEdge(g, r.steps());
		assertWalkableBothWays(g, r.steps());
	}

	/** 終點在半空(高崖往外開到懸空的一格)：走到終點的那一步把終點周圍八格裡掉下去會出事的一起補好。 */
	@Test
	void aDestinationInMidAirGetsFirmFootingAroundIt() {
		Cell rock = Cell.solid(15.0, true, true);
		SyntheticGrid g = new SyntheticGrid().ground(0, -30);
		g.fill(-10, 1, -6, 0, 12, 6, rock);
		SearchResult r = road(g, -5, 13, 0, new Goal.Block(8, 13, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertEquals(List.of(), dangerousAround(built(g, r.steps()), 8, 13, 0), "終點周圍沒有會出事的格子：" + r.steps());
		assertNoDangerousEdge(g, r.steps());
		assertWalkableBothWays(g, r.steps());
	}

	/**
	 * 整條路做完之後，人站過的每一格周圍八格(腳與頭那兩層)沒有岩漿，補的路面上方與它四邊(腳與頭那兩層)也沒有岩漿：
	 * 人寬 0.6 格，靠邊站時身體伸進隔壁那一格；路面旁邊腳那麼高的岩漿也會流上新補的路面。
	 */
	private static List<String> lavaBesideRoad(NavGrid built, List<PathStep> steps) {
		List<String> lava = new ArrayList<>();
		for (PathStep s : steps) {
			for (int y = s.toY(); y <= s.toY() + 1; y++) {
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						if (built.cell(s.toX() + dx, y, s.toZ() + dz).isLava()) lava.add("站 " + s.toX() + "," + s.toY() + "," + s.toZ() + " 旁 " + (s.toX() + dx) + "," + y + "," + (s.toZ() + dz));
					}
				}
			}
			for (PathStep.BlockChange c : s.changes()) {
				if (c.kind() != PathStep.BlockChange.ChangeKind.PLACE || c.y() != s.toY() - 1) continue;
				for (int y = c.y() + 1; y <= c.y() + 2; y++) {
					for (int[] d : new int[][] {{0, 0}, {1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
						if (built.cell(c.x() + d[0], y, c.z() + d[1]).isLava()) lava.add("路面 " + c.x() + "," + c.y() + "," + c.z() + " 上方旁 " + (c.x() + d[0]) + "," + y + "," + (c.z() + d[1]));
					}
				}
			}
		}
		return lava;
	}

	/**
	 * 深谷上的橋，路旁有腳那麼高的岩漿(堡壘驗收第 4 條：從崖邊流下來的岩漿，在人站的那一欄隔壁、比路面高一格，人靠邊時燒到)：
	 * 一格在路面兩側補的那一欄上面，一格在那一欄再過去一格，一格在頭那麼高、斜對著人站的格子(底下墊著一格石頭)。
	 * 照直線開到第一格岩漿之前：那一格懸在谷上，四周都是空的，堵不住(放不上去)，停在那裡回報被擋住；開到的路上人站的格子周圍、
	 * 補的路面上方與四邊都沒有岩漿。
	 */
	@Test
	void lavaBesideTheRoadThatCannotBeSealedStopsTheRoadBeforeIt() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -30);
		g.fill(3, -30, -20, 14, 0, 20, Cell.AIR);
		g.lava(6, 1, 1);
		g.lava(9, 1, 2);
		g.set(12, 1, -1, Cell.solid(15.0, true, true));
		g.lava(12, 2, -1);
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(18, 0));

		assertEquals(SearchResult.Status.PARTIAL, r.status(), r.toString());
		assertTrue(r.phase1StopReason().startsWith("blocked at 5,1,0"), r.phase1StopReason());
		assertTrue(r.steps().stream().allMatch(s -> s.toZ() == 0), "照直線開：" + r.steps());
		assertEquals(List.of(), lavaBesideRoad(built(g, r.steps()), r.steps()));
		assertNoDangerousEdge(g, r.steps());
	}

	/**
	 * 同一座深谷，岩漿在路旁腳那麼高、底下墊著石頭(堵得住)：照直線鋪過去，那格岩漿堵成路的一部分，人站的格子周圍、
	 * 補的路面上方與四邊都沒有岩漿。
	 */
	@Test
	void lavaBesideTheRoadAtFeetHeightIsSealedOff() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -30);
		g.fill(3, -30, -20, 14, 0, 20, Cell.AIR);
		g.set(6, 0, 1, Cell.solid(15.0, true, true));
		g.lava(6, 1, 1);
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(18, 0));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().allMatch(s -> s.toZ() == 0), "照直線開：" + r.steps());
		assertEquals(List.of(), lavaBesideRoad(built(g, r.steps()), r.steps()));
		assertNoDangerousEdge(g, r.steps());
	}

	/** 平地上斜著走：每一步落在直線上，不先把斜走用完再直走。 */
	@Test
	void onEqualTimeTheRoadKeepsToTheStraightLine() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(20, 6));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		double len = Math.hypot(20, 6);
		for (PathStep s : r.steps()) {
			double off = Math.abs(s.toX() * 6.0 / len - s.toZ() * 20.0 / len);
			assertTrue(off <= 1.0, "離直線不到一格：" + s + " off=" + off + " steps=" + r.steps());
		}
	}

	/**
	 * 遊戲端的 {@code canPlace} 對岩漿格也說可以(原版岩漿可以直接放方塊取代，開路的鋪岩漿要用)，合成地形同樣如此。
	 * goto(不開路)的每一個放置動作仍然不往岩漿裡放：搭橋、墊高、補缺口都自己擋掉岩漿格，只有開路的鋪岩漿會放進去。
	 */
	@Test
	void gotoNeverPlacesIntoLavaEvenThoughLavaCellsArePlaceable() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = 3; x <= 8; x++) {
			for (int z = -60; z <= 60; z++) {
				g.lava(x, 0, z);
				g.lava(x, -1, z);
				if (x == 5) g.lava(x, 1, z);
			}
		}
		assertTrue(g.canPlace(5, 0, 0), "岩漿格准許放置(和遊戲端同一個語意)");
		checkLavaCrossing(g, false);
		// 同一片湖留一條石路，確保兩種目標都實際產生跨湖步驟。
		g.floor(3, 2, 8, 2, 0);
		checkLavaCrossing(g, true);
	}

	private static void checkLavaCrossing(SyntheticGrid g, boolean hasCauseway) {
		for (Goal goal : List.of(new Goal.Column(12, 0), new Goal.Block(12, 1, 0))) {
			SearchResult r = Pathfinder.find(g, 0, 1, 0, goal, PathRules.FREE, 256, SearchConfig.defaults().withBudget(60_000, 60_000));
			assertTrue(r.stats().expandedNodes() > 0, goal.toString());
			if (hasCauseway) {
				assertEquals(SearchResult.Status.REACHED, r.status(), goal.toString());
				assertTrue(r.steps().stream().anyMatch(s -> s.toX() == 5 && s.toZ() == 2), "應從石路通過湖中央");
			}
			for (PathStep st : r.steps()) {
				for (PathStep.BlockChange ch : st.changes()) {
					if (ch.kind() == PathStep.BlockChange.ChangeKind.PLACE) {
						assertFalse(g.cell(ch.x(), ch.y(), ch.z()).isLava(), "goto 往岩漿裡放了：" + st);
					}
				}
				assertFalse(st.kind() == MoveKind.PAVE, "goto 不鋪岩漿：" + st);
			}
		}
	}

	/** 地面頂在 y=0；{@code x1..x2 × z1..z2} 是 4 格深的岩漿湖(y=-3..0)。 */
	private static SyntheticGrid lavaLake(int x1, int z1, int x2, int z2) {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10);
		for (int x = x1; x <= x2; x++) {
			for (int z = z1; z <= z2; z++) {
				for (int y = -3; y <= 0; y++) g.lava(x, y, z);
			}
		}
		return g;
	}

	/**
	 * 記錄現況：60 格寬的平坦岩漿湖，起點在岸邊 y=1，終點在對岸高 12 格的平台上。鋪路面只有平鋪與東南西北往下一階，
	 * 沒有在空中往上一階：路貼著湖面平鋪過去，到第 41 欄時斜線已經高出 8 格以上(離斜線最多 {@link RoadPlanner#OFF_SLOPE_LIMIT} 格)，
	 * 下一欄排不出步驟，停在第 40 欄回報被擋住。
	 */
	@Test
	void aRoadOverALavaLakeToAHigherBankStopsWhereItLeavesTheSlope() {
		SyntheticGrid g = lavaLake(1, -20, 60, 20);
		g.fill(61, 1, -20, 75, 12, 20, Cell.solid(15.0, true, true));
		SearchResult r = road(g, 0, 1, 0, new Goal.Block(61, 13, 0), ROAD.padsStart(true));

		assertEquals(SearchResult.Status.PARTIAL, r.status(), r.toString());
		assertTrue(r.phase1StopReason().startsWith("blocked at 41,1,0"), r.phase1StopReason());
		assertTrue(r.steps().stream().allMatch(s -> s.toY() == 1), "一直貼著湖面平鋪：" + r.steps());
		assertNoDangerousEdge(g, r.steps());
	}

	/**
	 * 45 度斜著越過 60 格寬的岩漿湖，起點在高 12 格的平台上、終點在對岸的地面。斜著鋪只有平的，沒有斜著往下一階：
	 * 斜向的那一步排不出來的欄，改走兩步正向經過轉角(往東南西北可以往下鋪一階)，一路照斜線往下開到對岸。
	 * 路比一次排路的欄數長，照 make_path 一段一段排({@link #open})。
	 */
	@Test
	void aDiagonalRoadOverALavaLakeDownToALowerBankGoesDownThroughCorners() {
		SyntheticGrid g = lavaLake(1, 1, 60, 60);
		g.fill(-15, 1, -15, 0, 12, 0, Cell.solid(15.0, true, true));
		SearchResult r = open(g, 0, 13, 0, new Goal.Block(61, 1, 61), ROAD.padsStart(true));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		assertTrue(r.steps().stream().anyMatch(s -> s.toX() != s.fromX() && s.toZ() == s.fromZ() && s.toY() < s.fromY()), "經過轉角往下鋪：" + r.steps());
		assertWalkableBothWays(g, r.steps());
		assertNoDangerousEdge(g, r.steps());
	}


	/**
	 * 起點站在岩漿湖中間的一格石柱上，不補起點的落腳處(不是路的起點)：往外鋪出去的第一步做完，從那裡走回石柱，
	 * 石柱四邊是岩漿、站不上去，這一步是單向的。開路不走這種回不去的步驟：開出來的每一步都走得回去，這裡是在石柱上停下回報被擋住，
	 * 擋下的原因記成單向(要從這裡開出去，起點的落腳處要一起補，見 {@code PathRules.padsStart})。
	 */
	@Test
	void aStepThatCannotBeWalkedBackIsNotTaken() {
		SyntheticGrid g = lavaLake(-20, -20, 40, 20);
		g.fill(0, -3, 0, 0, 0, 0, Cell.solid(15.0, true, true));
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(30, 0));

		assertWalkableBothWays(g, r.steps());
		assertNoDangerousEdge(g, r.steps());
		assertEquals(SearchResult.Status.NO_PATH, r.status(), r.toString());
		assertTrue(r.phase1StopReason().startsWith("blocked at 1,1,0") && !r.phase1StopReason().endsWith(" one_way=0"), r.phase1StopReason());
	}

	/**
	 * 在岩石裡照 45 度斜著往上挖台階(每一欄都要上一階)，第一階的一個轉角底下是一口深井：斜著上一階時，落腳處旁邊會出事的邊正好是那個轉角。
	 * 補上去之後從另一個轉角照樣走得回去，但台階只剩一邊的轉角，開回來時斜著下一階要再把它挖掉。開路不走這一步(單向)；
	 * 斜向排不出來，改走兩步正向經過一個轉角(兩個都比價：挖進岩石的那個，或在井口鋪一格的那個)，照樣開到。沒有一步把方塊補進自己的轉角。
	 */
	@Test
	void aDugDiagonalStairDoesNotFillItsOwnCornerOverAShaft() {
		SyntheticGrid g = new SyntheticGrid().ground(30, -20);
		g.fill(0, 1, 0, 0, 2, 0, Cell.AIR);
		g.fill(1, -12, 0, 1, 4, 0, Cell.AIR);
		SearchResult r = road(g, 0, 1, 0, new Goal.Block(8, 9, 8), ROAD.padsStart(true));

		assertEquals(SearchResult.Status.REACHED, r.status(), r.toString());
		PathStep first = r.steps().getFirst();
		assertTrue(first.toX() == 0 && first.toZ() == 1 || first.toX() == 1 && first.toZ() == 0, "第一欄改走兩步正向，先到一個轉角：" + first);
		assertTrue(r.steps().get(1).toX() == 1 && r.steps().get(1).toZ() == 1, "再走到下一欄：" + r.steps().get(1));
		for (PathStep st : r.steps()) {
			int dx = st.toX() - st.fromX(), dz = st.toZ() - st.fromZ();
			if (dx == 0 || dz == 0 || st.toY() == st.fromY()) continue;
			int low = Math.min(st.fromY(), st.toY());
			assertTrue(st.changes().stream().noneMatch(c -> c.kind() == PathStep.BlockChange.ChangeKind.PLACE && c.y() >= low && c.y() <= low + 3
				&& (c.x() == st.fromX() + dx && c.z() == st.fromZ() || c.x() == st.fromX() && c.z() == st.fromZ() + dz)), "補進自己的轉角：" + st);
		}
		assertWalkableBothWays(g, r.steps());
	}

	/**
	 * 從起點往西挖進一面岩壁，起點的落腳處要補：東南那一格斜角底下是 4 格深的坑(掉下去會出事)，但它東南西北與底下都是空的，
	 * 貼不上任何方塊。起點的落腳處是盡力而為：貼不上的那一格略過，第一步照樣挖進岩壁，不因此整步不走。
	 */
	@Test
	void aStartPadWithNothingToAttachToIsSkippedNotBlocking() {
		SyntheticGrid g = new SyntheticGrid().ground(-4, -20);
		g.fill(-1, -3, -3, -12, 4, 3, Cell.solid(15.0, true, true));
		g.fill(0, -3, 0, 0, 0, 0, Cell.solid(15.0, true, true));
		for (int x = 0; x <= 1; x++) {
			for (int z = -1; z <= 1; z++) {
				if (x == 1 && z == 1 || x == 0 && z == 0) continue;
				g.stone(x, -1, z);
			}
		}
		SearchResult r = road(g, 0, 1, 0, new Goal.Column(-10, 0), ROAD.padsStart(true));

		assertFalse(r.steps().isEmpty(), r.toString());
		PathStep first = r.steps().getFirst();
		assertEquals(-1, first.toX(), first.toString());
		assertTrue(first.changes().stream().noneMatch(c -> c.kind() == PathStep.BlockChange.ChangeKind.PLACE && c.x() == 1 && c.z() == 1),
			"貼不上的那一格不放：" + first);
	}

	/**
	 * 岩石裡斜著往前那一欄是 11 格深的坑，兩個轉角腳下都是岩漿塊：斜走時人寬 0.6 格擦過轉角，原版把轉角腳下的岩漿塊當成踩著的方塊，
	 * 斜向的每一種走法都不走(往下一階又沒有地板)，改走兩步正向：先把座標較小的那個轉角(0,1)挖開、腳下的岩漿塊換成路面，
	 * 再往前鋪過坑。回程沿同一條線開回來經過同一個轉角，不挖不放；人站在轉角上重排，算在線上，下一步正向走到下一欄。
	 */
	@Test
	void aDiagonalThatCannotBeBuiltGoesThroughTheLowerCornerBothWays() {
		Cell magma = new Cell(Cell.StateKind.KNOWN, 0.0, 1.0, List.of(Box3.FULL), false, false, false, Cell.FluidKind.NONE,
			Cell.ClimbKind.NONE, Cell.DoorKind.NONE, null, false, false, false, Cell.HazardKind.CONTACT_DAMAGE, false, true, true, 10.0);
		SyntheticGrid g = new SyntheticGrid().fill(-4, -20, -4, 10, 12, 10, Cell.solid(15.0, true, true)).fill(0, 1, 0, 0, 2, 0, Cell.AIR);
		g.fill(1, -10, 1, 1, 2, 1, Cell.AIR).set(1, 0, 0, magma).set(0, 0, 1, magma);
		SearchResult there = road(g, 0, 1, 0, new Goal.Block(6, 1, 6));

		assertEquals(SearchResult.Status.REACHED, there.status(), there.toString());
		PathStep first = there.steps().getFirst();
		assertTrue(first.toX() == 0 && first.toZ() == 1, "先走到座標較小的轉角：" + first);
		assertEquals(1, there.steps().get(1).toX(), there.steps().get(1).toString());
		assertEquals(1, there.steps().get(1).toZ(), there.steps().get(1).toString());
		assertWalkableBothWays(g, there.steps());
		assertNoDangerousEdge(g, there.steps());

		OverlayGrid built = new OverlayGrid(g);
		for (PathStep st : there.steps()) built.apply(st);
		SearchResult back = RouteSearch.find(built, 6, 1, 6, new Goal.Road(6, 1, 6, 0, 1, 0), ROAD, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, back.status(), back.toString());
		assertTrue(back.steps().stream().allMatch(st -> st.changes().isEmpty()), "回程不挖不放：" + back.steps());
		assertTrue(back.steps().stream().anyMatch(st -> st.toX() == 0 && st.toZ() == 1), "回程經過同一個轉角：" + back.steps());

		SearchResult fromCorner = RouteSearch.find(built, 0, 1, 1, new Goal.Road(0, 1, 0, 6, 1, 6), ROAD, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, fromCorner.status(), fromCorner.toString());
		PathStep resumed = fromCorner.steps().getFirst();
		assertTrue(resumed.toX() == 1 && resumed.toZ() == 1 && resumed.changes().isEmpty(), "站在轉角上接著排，正向走到下一欄：" + resumed);
	}

	/**
	 * 斜著往上的一步(1,1)y=1 到 (2,2)y=2 排不出來：座標較小的轉角(1,2)在 y=2 是不准挖的方塊。去程從低處出發，那個轉角上下一格內
	 * 都站不了，改走另一個轉角(2,1)，不挖不放。回程從高處出發，可以踩上那塊不准挖的方塊(y=3)，再往下一階、在去程的路面上
	 * 墊一格落到 (1,1)y=2：反方向經過第一個轉角也「走得通」，但要放方塊；去程開好、不挖不放的第二個轉角也要比價，回程不動工。
	 */
	@Test
	void theWayBackComparesBothCornersInsteadOfBuildingThroughTheFirst() {
		SyntheticGrid g = new SyntheticGrid().ground(0, -10).fill(2, 1, 2, 8, 1, 8, Cell.solid(15.0, true, true));
		g.fill(1, 2, 2, 1, 2, 2, Cell.solid(15.0, true, true)).protectBox(1, 2, 2, 1, 2, 2).protectBox(1, 0, 1, 1, 0, 1);
		SearchResult there = road(g, 0, 1, 0, new Goal.Block(6, 2, 6));

		assertEquals(SearchResult.Status.REACHED, there.status(), there.toString());
		assertTrue(there.steps().stream().anyMatch(st -> st.toX() == 2 && st.toZ() == 1), "去程經過轉角(2,1)：" + there.steps());
		assertTrue(there.steps().stream().allMatch(st -> st.changes().isEmpty()), "去程不挖不放：" + there.steps());

		OverlayGrid built = new OverlayGrid(g);
		for (PathStep st : there.steps()) built.apply(st);
		SearchResult back = RouteSearch.find(built, 6, 2, 6, new Goal.Road(6, 2, 6, 0, 1, 0), ROAD, 0, SearchConfig.defaults());
		assertEquals(SearchResult.Status.REACHED, back.status(), back.toString());
		assertTrue(back.steps().stream().allMatch(st -> st.changes().isEmpty()), "回程不挖不放：" + back.steps());
		assertTrue(back.steps().stream().anyMatch(st -> st.toX() == 2 && st.toZ() == 1), "回程經過同一個轉角：" + back.steps());
	}
}
