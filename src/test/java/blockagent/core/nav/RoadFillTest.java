package blockagent.core.nav;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 開路採用路線前的填料核對({@link RoadFill})。 */
class RoadFillTest {
	/** 一串步驟，每一步放 {@code places[i]} 格。 */
	private static List<PathStep> steps(int... places) {
		List<PathStep> out = new ArrayList<>();
		for (int i = 0; i < places.length; i++) {
			out.add(new PathStep(MoveKind.WALK, i, 1, 0, i + 1, 1, 0, List.of(), places[i], 1.0, 20, places[i] > 0, places[i] == 0));
		}
		return out;
	}

	@Test
	void previousRunIsSpentAndLaterRunsStillCount() {
		// 第一串已花兩格。第二串需要六格，缺一格就得整串留在岸上，回報也含末段一格。
		var route = steps(2, 0, 3, 3, 0, 1);
		assertEquals(new RoadFill(2, 7, 5), RoadFill.check(route, 7));
		assertEquals(new RoadFill(5, 1, 0), RoadFill.check(route, 8));
		assertEquals(new RoadFill(route.size(), 0, 0), RoadFill.check(route, 9));
	}

	@Test
	void notEnoughStopsBeforeTheRunOfPlacements() {
		RoadFill fill = RoadFill.check(steps(0, 0, 3, 3, 3, 0), 7);
		assertFalse(fill.enough());
		assertEquals(2, fill.cut(), "停在要放方塊的那一串之前");
		assertEquals(9, fill.need());
		assertEquals(7, fill.haveLeft());
	}

	/**
	 * 後面還有路要開、最後一串放到路線結束：只算看得到的這些，夠就走(堡壘驗收第 1 條曾因同一串算兩次，身上 49 個、
	 * 每次都說要 51 個，補了差額走一兩格又不夠，呼叫 60 次差 4 格沒到)。
	 */
	@Test
	void aRunOpenAtTheEndOfALegCountsOnlyWhatIsInSight() {
		assertTrue(RoadFill.check(steps(0, 0, 3, 3, 3), 9).enough());
		RoadFill tight = RoadFill.check(steps(0, 0, 3, 3, 3), 8);
		assertFalse(tight.enough());
		assertEquals(2, tight.cut());
		assertEquals(9, tight.need());
	}
}
