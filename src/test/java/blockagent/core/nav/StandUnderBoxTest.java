package blockagent.core.nav;

import blockagent.core.world.DoorwayPolicy.Dir;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 人被擠進關著的柵欄門格時，尋路的起點與到了沒用碰撞箱踩著的鄰格({@link ActionRules#standUnderBox})：
 * 圍欄是一列柵欄，中間 (0, 1, 0) 是門，地板鋪在 y = 0。人站在地板上，y = 1。
 */
class StandUnderBoxTest {
	/** 碰撞箱寬 0.6：中心離門格西緣 0.05 時，碰撞箱伸進西邊那格、離門板(x 0.375 起)還有 0.025。 */
	private static final double NEAR_LOW_EDGE = 0.05;
	private static final double NEAR_HIGH_EDGE = 0.95;

	/** 南北走向的圍欄(柵欄列在 x = 0)，門朝西：門板沿 z，從 x 方向穿過。 */
	private static SyntheticGrid fenceAlongZ(boolean open) {
		SyntheticGrid g = new SyntheticGrid().floor(-2, -2, 2, 2, 0);
		for (int z = -2; z <= 2; z++) {
			if (z != 0) g.fence(0, 1, z);
		}
		return g.fenceGate(0, 1, 0, Dir.WEST, open);
	}

	/** 東西走向的圍欄(柵欄列在 z = 0)，門朝北：門板沿 x，從 z 方向穿過。 */
	private static SyntheticGrid fenceAlongX() {
		SyntheticGrid g = new SyntheticGrid().floor(-2, -2, 2, 2, 0);
		for (int x = -2; x <= 2; x++) {
			if (x != 0) g.fence(x, 1, 0);
		}
		return g.fenceGate(0, 1, 0, Dir.NORTH, false);
	}

	@Test
	void picksTheCellOnThePlayersSideOfTheShutPanel() {
		SyntheticGrid alongZ = fenceAlongZ(false);
		assertTrue(alongZ.cell(0, 1, 0).closedGate());
		assertEquals(new ActionRules.Stand(-1, 1, 0), ActionRules.standUnderBox(alongZ, NEAR_LOW_EDGE, 1.0, 0.5, 1), "貼在門板西側");
		assertEquals(new ActionRules.Stand(1, 1, 0), ActionRules.standUnderBox(alongZ, NEAR_HIGH_EDGE, 1.0, 0.5, 1), "貼在門板東側");
		assertEquals(new ActionRules.Stand(-1, 1, 0), ActionRules.standUnderBox(alongZ, NEAR_LOW_EDGE, 1.0, NEAR_HIGH_EDGE, 1),
			"靠在門格角落：碰撞箱也碰到旁邊的柵欄格，仍取門板同一側");

		SyntheticGrid alongX = fenceAlongX();
		assertEquals(new ActionRules.Stand(0, 1, -1), ActionRules.standUnderBox(alongX, 0.5, 1.0, NEAR_LOW_EDGE, 1), "貼在門板北側");
		assertEquals(new ActionRules.Stand(0, 1, 1), ActionRules.standUnderBox(alongX, 0.5, 1.0, NEAR_HIGH_EDGE, 1), "貼在門板南側");
	}

	@Test
	void anOpenGateIsWhereThePlayerStands() {
		assertEquals(new ActionRules.Stand(0, 1, 0), ActionRules.standUnderBox(fenceAlongZ(true), 0.5, 1.0, 0.5, 1),
			"開著的門走得過，站在門格中間就從門格出發");
	}

	@Test
	void nothingWhenNoNeighbourCanBeStoodOn() {
		SyntheticGrid g = new SyntheticGrid().floor(0, 0, 0, 0, 0).fenceGate(0, 1, 0, Dir.WEST, false);
		assertNull(ActionRules.standUnderBox(g, NEAR_LOW_EDGE, 1.0, 0.5, 1), "門西邊沒有地板：交給呼叫端照舊從門格出發");
	}

	@Test
	void startingBesideTheGateOpensItOnlyToCrossToTheOtherSide() {
		SyntheticGrid g = fenceAlongZ(false);
		ActionRules.Stand s = ActionRules.standUnderBox(g, NEAR_LOW_EDGE, 1.0, 0.5, 1);

		SearchResult same = search(g, s, new Goal.Block(-1, 1, 0));
		assertEquals(SearchResult.Status.REACHED, same.status());
		assertTrue(same.steps().isEmpty(), "目標就是同一側的那格：已經到了，不必開門");

		SearchResult across = search(g, s, new Goal.Block(1, 1, 0));
		assertEquals(SearchResult.Status.REACHED, across.status());
		assertTrue(across.steps().stream().anyMatch(st -> st.kind() == MoveKind.PASS_DOOR), "目標在門板另一側：照常開門穿過，" + across.steps());
	}

	private static SearchResult search(NavGrid g, ActionRules.Stand s, Goal goal) {
		RouteSearch search = RouteSearch.start(g, s.x(), s.y(), s.z(), goal, PathRules.FREE, 0, SearchConfig.defaults());
		while (!search.isDone()) {
			search.step(SearchConfig.DEFAULT_PER_TICK_QUOTA);
		}
		return search.result();
	}
}
