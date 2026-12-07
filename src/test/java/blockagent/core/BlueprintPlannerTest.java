package blockagent.core;

import blockagent.core.BlueprintPlanner.Coord;
import blockagent.core.BlueprintPlanner.PillarWorld;
import blockagent.core.BlueprintPlanner.ScaffoldGoal;
import blockagent.core.BlueprintPlanner.TargetCandidate;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 驗證藍圖精準施工、高處鷹架規劃與拆除清理的純決策邏輯。 */
class BlueprintPlannerTest {
	@Test
	void withinReachMatchesInteractionAabbAndBodyOverlap() {
		// 站在 (0,64,0) 眼高 1.62 -> (0, 69, 0) 的底部在 69，距離 69 - 65.62 = 3.38 < 4.5
		assertTrue(BlueprintPlanner.withinReach(0, 64, 0, 0, 69, 0,
			BlueprintPlanner.EYE_HEIGHT_STANDING, BlueprintPlanner.DEFAULT_BLOCK_REACH));
		// 到 (0, 71, 0)：71 - 65.62 = 5.38 > 4.5，搆不到
		assertFalse(BlueprintPlanner.withinReach(0, 64, 0, 0, 71, 0,
			BlueprintPlanner.EYE_HEIGHT_STANDING, BlueprintPlanner.DEFAULT_BLOCK_REACH));

		assertTrue(BlueprintPlanner.overlapsStandingBody(2, 64, 3, 2, 64, 3));
		assertTrue(BlueprintPlanner.overlapsStandingBody(2, 64, 3, 2, 65, 3));
		assertFalse(BlueprintPlanner.overlapsStandingBody(2, 64, 3, 2, 66, 3));
		assertFalse(BlueprintPlanner.overlapsStandingBody(2, 64, 3, 3, 64, 3));
	}

	@Test
	void baritoneCeilingAndHandoffDecisions() {
		List<TargetCandidate> cells = List.of(
			new TargetCandidate(new Coord(0, 64, 0), false, true, true, true),
			new TargetCandidate(new Coord(0, 66, 0), true, true, true, false),
			new TargetCandidate(new Coord(0, 67, 0), true, false, true, false)
		);
		assertEquals(66, BlueprintPlanner.exactCeilingY(cells));
		assertTrue(BlueprintPlanner.shouldUseBaritone(64, 66, Integer.MAX_VALUE));
		assertFalse(BlueprintPlanner.shouldUseBaritone(66, 66, Integer.MAX_VALUE));
		assertFalse(BlueprintPlanner.shouldUseBaritone(64, 66, 64));

		assertFalse(BlueprintPlanner.shouldHandoffToDirect(BlueprintPlanner.BARITONE_HANDOFF_TICKS - 1, true, 0));
		assertTrue(BlueprintPlanner.shouldHandoffToDirect(BlueprintPlanner.BARITONE_HANDOFF_TICKS, true, 0));
		assertTrue(BlueprintPlanner.shouldHandoffToDirect(5, false, BlueprintPlanner.BARITONE_HANDOFF_TICKS / 2));
	}

	@Test
	void pickNextCellRespectsSupportBeforeOverhangsAndReachableSweep() {
		Coord player = new Coord(0, 64, 0);
		// y=67 既有靠牆樓梯(有支撐，較遠) 與 懸挑屋簷(尚無支撐，較近)
		TargetCandidate roofBaseFar = new TargetCandidate(new Coord(3, 67, 0), true, true, true, false);
		TargetCandidate roofBaseReachable = new TargetCandidate(new Coord(1, 67, 1), true, true, true, true);
		TargetCandidate overhangNear = new TargetCandidate(new Coord(0, 67, 0), true, false, true, true);
		TargetCandidate gablePlain = new TargetCandidate(new Coord(2, 67, 0), false, true, true, false);
		TargetCandidate higherStair = new TargetCandidate(new Coord(1, 68, 0), true, true, true, false);

		TargetCandidate first = BlueprintPlanner.pickNextCell(
			List.of(overhangNear, roofBaseFar, roofBaseReachable, gablePlain, higherStair),
			player, Set.of());
		// 先放目前伸手可及且有支撐的 roofBaseReachable，不會跳上 68 也不會挑無支撐的懸挑
		assertEquals(roofBaseReachable.pos(), first.pos());

		// 若同一層皆無法立即搆到，優先挑距離最近的 gablePlain，而不是遠處的 roofBaseFar
		TargetCandidate second = BlueprintPlanner.pickNextCell(
			List.of(overhangNear, roofBaseFar, gablePlain, higherStair),
			player, Set.of());
		assertEquals(gablePlain.pos(), second.pos());

		// 若 y=67 只剩缺料或被封鎖格，仍可往前挑 y=68 有支撐的格子，不致卡死
		TargetCandidate noMat = new TargetCandidate(new Coord(0, 67, 0), true, true, false, true);
		TargetCandidate third = BlueprintPlanner.pickNextCell(
			List.of(noMat, higherStair), player, Set.of(gablePlain.pos()));
		assertEquals(higherStair.pos(), third.pos());
		assertNull(BlueprintPlanner.pickNextCell(List.of(noMat), player, Set.of()));
	}

	@Test
	void rankStandSpotsRejectsOverlapAndOutOfReachAgainst() {
		Coord target = new Coord(5, 68, 5);
		Coord against = new Coord(5, 68, 6);
		Coord player = new Coord(5, 64, 1);

		List<Coord> candidates = List.of(
			new Coord(5, 68, 5), // 身體重疊
			new Coord(5, 67, 5), // 頭部(68)重疊目標
			new Coord(5, 64, 1), // 對 target 距離太遠(z=1..5)
			new Coord(5, 67, 3), // 可同時搆到 (5,68,5) 與 (5,68,6)
			new Coord(5, 69, 4)  // 比目標高，次優
		);
		List<Coord> ranked = BlueprintPlanner.rankStandSpots(candidates, target, against, player,
			BlueprintPlanner.EYE_HEIGHT_STANDING, BlueprintPlanner.DEFAULT_BLOCK_REACH);
		assertEquals(List.of(new Coord(5, 67, 3), new Coord(5, 69, 4)), ranked);
	}

	@Test
	void rankScaffoldColumnsAvoidsForbiddenCellsAndReusesShorterPillars() {
		Coord target = new Coord(10, 72, 10);
		Coord against = new Coord(10, 72, 11);
		Coord player = new Coord(8, 64, 9);

		Set<Coord> forbidden = Set.of(new Coord(9, 68, 10), new Coord(9, 69, 10));
		PillarWorld world = new PillarWorld() {
			@Override
			public boolean isForbiddenOrTarget(int x, int y, int z) {
				return forbidden.contains(new Coord(x, y, z));
			}

			@Override
			public boolean canPlaceScaffoldInto(int x, int y, int z) {
				return y >= 64;
			}

			@Override
			public boolean isHeadroomClear(int x, int y, int z) {
				// 假設 (8, 68, 10) 是已墊了一半的柱子頂面，因此 (8, 69, 10) 踩穩且頭頂清空
				if (x == 8 && z == 10 && y <= 68) return false;
				return y >= 64;
			}

			@Override
			public boolean isSturdyBase(int x, int y, int z) {
				// (11, 63, 10) 不是完整可疊柱面(模擬下半磚)
				if (x == 11 && z == 10 && y == 63) return false;
				if (x == 8 && z == 10) return y == 68;
				return y == 63;
			}
		};

		List<ScaffoldGoal> goals = BlueprintPlanner.rankScaffoldColumns(target, against, player, world,
			BlueprintPlanner.EYE_HEIGHT_STANDING, BlueprintPlanner.DEFAULT_BLOCK_REACH);
		assertFalse(goals.isEmpty());
		// (8, 10) 已經站在 y=69 上，只需再墊 1 格到 70 就能搆到 72，優先度應最高
		assertEquals(new Coord(8, 70, 10), goals.getFirst().topFoot());
		assertEquals(1, goals.getFirst().pillarHeight());
		// 禁墊柱 (9, 10) 與不穩底部 (11, 10) 均不得入選
		assertTrue(goals.stream().noneMatch(g -> g.topFoot().x() == 9 && g.topFoot().z() == 10));
		assertTrue(goals.stream().noneMatch(g -> g.topFoot().x() == 11 && g.topFoot().z() == 10));
	}

	@Test
	void scaffoldRetentionAndCleanupOrder() {
		// 尚未確認前即使暫時看到空氣也不得踢出清理名單
		assertTrue(BlueprintPlanner.shouldRetainScaffold(true, false, false, true));
		assertFalse(BlueprintPlanner.shouldRetainScaffold(true, false, false, false));
		assertTrue(BlueprintPlanner.shouldRetainScaffold(false, true, true, false));
		assertFalse(BlueprintPlanner.shouldRetainScaffold(false, false, true, false));

		Coord aLow = new Coord(0, 65, 0);
		Coord aHigh = new Coord(0, 66, 0);
		Coord bTop = new Coord(8, 70, 8);
		List<Coord> scaffolds = List.of(aLow, aHigh, bTop);
		Set<Coord> reachable = new HashSet<>(List.of(aLow, aHigh));

		// 先拆目前已伸手可及且正上方無方塊的 aHigh，不會在底下先拆掉 aLow
		assertEquals(aHigh, BlueprintPlanner.pickNextCleanupTarget(scaffolds, new Coord(0, 64, 0), reachable::contains, Set.of()));
		// 無任何伸手可及時，選未曾略過的最高處 bTop
		assertEquals(bTop, BlueprintPlanner.pickNextCleanupTarget(scaffolds, new Coord(0, 64, 0), _ -> false, Set.of()));
		// bTop 被略過時改選下一個最高的
		assertEquals(aHigh, BlueprintPlanner.pickNextCleanupTarget(scaffolds, new Coord(0, 64, 0), _ -> false, Set.of(bTop)));
	}
}
