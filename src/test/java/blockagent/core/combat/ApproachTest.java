package blockagent.core.combat;

import blockagent.core.Survival;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ApproachTest {
	@Test
	void doesNotWaitInReachWithoutLineOfSight() {
		assertTrue(Approach.shouldWaitInReach(true, true));
		assertFalse(Approach.shouldWaitInReach(true, false), "隔牆看不到時不可停在 inReach，必須走過去");
		assertFalse(Approach.shouldWaitInReach(false, true));
		assertFalse(Approach.shouldWaitInReach(false, false));
	}

	@Test
	void escapeCoverRequiresMeleeClearAndExitDistance() {
		assertTrue(Approach.shouldUseEscapeCover(8.0, 13.0, Survival.MELEE_RANGE, 12.0));
		assertFalse(Approach.shouldUseEscapeCover(4.0, 14.0, Survival.MELEE_RANGE, 12.0), "6 格內有近戰怪時不可改躲掩體");
		assertFalse(Approach.shouldUseEscapeCover(10.0, 10.0, Survival.MELEE_RANGE, 12.0), "12 格內的掩體無法結算脫身，改直接逃跑");
	}

	@Test
	void deepWaterAllowsHuntingFloatingPassiveMobsButBlocksHostilesAndSubmerged() {
		// 主動狩獵浮在開放深水面的羊(waterBelow=true, waterAbove=false, targetSurfaceOpen=true)：允許
		assertFalse(Approach.isBlockedDeepWaterTarget(false, true, true, false, false, false, true, false, true));
		// 即使玩家短暫浸水，狩獵浮水面被動動物仍不立即中止(改由漂浮鍵上浮)
		assertFalse(Approach.isBlockedDeepWaterTarget(false, true, true, false, true, false, true, false, true));
		// 冰面下的羊(targetSurfaceOpen=false)：擋下
		assertTrue(Approach.isBlockedDeepWaterTarget(false, true, true, false, false, false, true, false, false));
		// 潛在水底的魚(waterAbove=true)不在射程內：擋下；在岸邊射程內且人未潛水：允許
		assertTrue(Approach.isBlockedDeepWaterTarget(false, true, true, true, false, false, true, false, true));
		assertFalse(Approach.isBlockedDeepWaterTarget(false, true, true, true, false, true, true, false, true));
		// 敵對怪在深水(不論狩獵或自衛)：維持擋下(不在射程內時)
		assertTrue(Approach.isBlockedDeepWaterTarget(false, true, true, false, false, false, true, true, true));
		assertTrue(Approach.isBlockedDeepWaterTarget(false, true, true, false, false, false, false, true, true));
		// 淺灘(1 格水)：不擋
		assertFalse(Approach.isBlockedDeepWaterTarget(false, true, false, false, false, false, false, true, true));
	}

	@Test
	void directWaterChaseOnlyWhenBothInOpenWaterWithSight() {
		assertTrue(Approach.shouldDirectWaterChase(true, true, true));
		assertFalse(Approach.shouldDirectWaterChase(false, true, true));
		assertFalse(Approach.shouldDirectWaterChase(true, false, true));
		assertFalse(Approach.shouldDirectWaterChase(true, true, false));
	}

	@Test
	void keepBaritoneApproachUntilInReachOrDefensiveFootworkNeeded() {
		// 還沒進攻擊距離、安全且走位只有 close_in 或 hold_ground：不中斷正在走的 Baritone
		assertTrue(Approach.shouldKeepBaritoneApproach(true, true, false, 20, 12, true, "close_in"));
		assertTrue(Approach.shouldKeepBaritoneApproach(true, true, false, 20, 12, false, "hold_ground"));
		// 已有防禦性走位需求(閃箭、退離危險、拉開距離)、進攻擊距離或安全餘裕不足：立刻交回走位
		assertFalse(Approach.shouldKeepBaritoneApproach(true, true, false, 20, 12, true, "keep_distance"));
		assertFalse(Approach.shouldKeepBaritoneApproach(true, true, false, 20, 12, true, "step_off_hazard"));
		assertFalse(Approach.shouldKeepBaritoneApproach(true, true, true, 20, 12, true, "close_in"));
		assertFalse(Approach.shouldKeepBaritoneApproach(true, true, false, 10, 12, true, "close_in"));
		assertFalse(Approach.shouldKeepBaritoneApproach(true, false, false, 20, 12, true, "close_in"));
	}

	@Test
	void evokerPursuitIgnoresPassiveHoveringVexAndSprintsOnClearGround() {
		assertFalse(Odds.isActiveMeleeThreat(true, false, false));
		assertTrue(Odds.isActiveMeleeThreat(true, true, false));
		assertTrue(Odds.isActiveMeleeThreat(true, false, true));
		assertTrue(Odds.isActiveMeleeThreat(false, false, false));
		assertTrue(Approach.shouldDirectSprintPursuit(true, true, false, false, true, 0.0, 8.0));
		assertFalse(Approach.shouldDirectSprintPursuit(true, true, false, false, true, 0.0, 2.8));
		assertFalse(Approach.shouldDirectSprintPursuit(true, false, false, false, true, 0.0, 8.0));
		assertFalse(Approach.shouldDirectSprintPursuit(false, true, false, false, true, 0.0, 8.0));
		assertFalse(Approach.shouldDirectSprintPursuit(true, true, true, false, true, 0.0, 8.0));
		// 滿血鑽石裝追喚魔者遇到 2 隻衝鋒惱鬼時，硬追喚魔者算 COVER，但先清 14 血惱鬼打得贏；殘血則脫身
		var diamond = new Fighter(20, 7, 0.625, 20, true, false, false, true,
			Fighter.Difficulty.NORMAL, 8, 14.0);
		var twoVex = List.of(Odds.meleeThreatOf("vex"), Odds.meleeThreatOf("vex"));
		assertEquals(RangedStance.COVER,
			RangedStance.of(diamond, 5, false, false, 24, twoVex, 1.0, 1.0));
		assertTrue(Targeting.shouldClearMeleeBeforeRanged(diamond, 14, 3, twoVex, 1.0, 0, 0));
		var hurtDiamond = new Fighter(15, 7, 0.625, 20, true, false, false, true,
			Fighter.Difficulty.NORMAL, 8, 14.0);
		assertFalse(Targeting.shouldClearMeleeBeforeRanged(hurtDiamond, 14, 3, twoVex, 1.0, 0, 0));
	}
}
