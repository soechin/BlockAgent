package blockagent.core.combat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 現在該對付誰：威脅排序、換目標的四種理由。 */
class TargetingTest {
	@Test
	void pursueRangedUntilMeleePressureClosesTheAttackWindow() {
		int window = Targeting.pursuitWindow(4, 12, 6);
		assertEquals(18, window);
		assertFalse(Targeting.shouldFightPursuer(4, 9, window, 1, 0.14, 0.28, 6, true));
		assertTrue(Targeting.shouldFightPursuer(4, 9, window, 1, 0.30, 0.28, 6, true));
		assertTrue(Targeting.shouldFightPursuer(8, 10, window, 14, 0.14, 0.28, 6, true));
		assertFalse(Targeting.shouldFightPursuer(4, 20, window, 14, 0.30, 0.28, 6, true));
		assertFalse(Targeting.shouldFightPursuer(4, 9, window, 1, 0.35, 0.28, 6, false));
		assertTrue(Targeting.shouldFightPursuer(4, 9, window, 14, 0.35, 0.28, 6, false));
	}

	@Test
	void combatPriorityAndDistanceDecideWhichThreatToHandleFirst() {
		var incoming = new Targeting.ThreatSignals(5, true, false, false, false, true, false, false);
		var aiming = new Targeting.ThreatSignals(9, true, false, true, false, false, false, false);
		int creeper = Targeting.targetPriority(CombatPolicy.ThreatKind.EXPLODER, incoming, 8);
		int archer = Targeting.targetPriority(CombatPolicy.ThreatKind.RANGED, aiming, 8);
		assertFalse(Targeting.ranksBefore(creeper, 5, archer, 9), "單純已膨脹但不接近、也沒有敵意的遠處苦力怕會跳過");
		var pushing = new Targeting.ThreatSignals(5, true, false, false, true, true, false, false);
		assertTrue(Targeting.ranksBefore(Targeting.targetPriority(CombatPolicy.ThreatKind.EXPLODER, pushing, 8), 5, archer, 9));
		assertTrue(Targeting.ranksBefore(archer, 8, archer, 9));
		var hidden = new Targeting.ThreatSignals(2, false, false, true, false, false, false, false);
		assertEquals(Targeting.THREAT_IGNORED, Targeting.targetPriority(CombatPolicy.ThreatKind.RANGED, hidden, 8));
		// 跑不掉的快怪(例如 4 格內的豬布林蠻兵)優先度為 2，不應被 6 格外的遠程怪(優先度 3)搶走目標
		var brute = new Targeting.ThreatSignals(4.2, true, false, true, true, false, false, false, true);
		int brutePri = Targeting.targetPriority(CombatPolicy.ThreatKind.MELEE, brute, 8);
		assertEquals(2, brutePri);
		assertTrue(Targeting.ranksBefore(brutePri, 4.2, 50, archer, 6.0, 20, 6));
		// 同為貼身優先度時，優先集火明顯較低血的目標(例如 20 HP 凋零骷髏優先於 50 HP 豬布林蠻兵)
		assertTrue(Targeting.ranksBefore(2, 2.8, 20, 2, 2.0, 50, 6));
		assertFalse(Targeting.ranksBefore(2, 2.0, 50, 2, 2.8, 20, 6));
	}

	@Test
	void meleeFrontSwitchFocusesKillableTargetsInsteadOfPingPonging() {
		// 原目標殘血兩刀內可收頭且在貼身範圍內：不轉火
		assertFalse(Targeting.shouldSwitchMeleeFront(3.0, true, 10, 20, 5, 3, 10));
		// 原目標 15 HP 與新怪 20 HP 血量相近且仍在 4.5 格內：維持集火不輪流砍
		assertFalse(Targeting.shouldSwitchMeleeFront(3.2, true, 15, 20, 5, 3, 10));
		// 原目標 38 HP(豬布林蠻兵)，新貼近怪 20 HP(凋零骷髏)：明顯較低血，改先收頭減員
		assertTrue(Targeting.shouldSwitchMeleeFront(3.2, true, 38, 20, 6, 3, 10));
		// 原目標已被打飛超過 MELEE_STICKY_RANGE(6 格)或失去視線：照常切向先貼近的怪
		assertFalse(Targeting.shouldSwitchMeleeFront(5.0, true, 10, 20, 5, 3, 10));
		assertTrue(Targeting.shouldSwitchMeleeFront(6.5, true, 10, 20, 5, 3, 10));
		assertTrue(Targeting.shouldSwitchMeleeFront(2.5, false, 10, 20, 5, 3, 10));
		// 新怪還不會在安全窗內打到自己：不切
		assertFalse(Targeting.shouldSwitchMeleeFront(6.5, true, 38, 20, 6, 12, 10));
	}

	@Test
	void pursuerIsHandledBeforeItLandsAHit() {
		// 追兵在 margin(6)內即使遠程目標可揮擊也不延後處理；著火追兵在 swingSafe 內即提前處理
		assertTrue(Targeting.shouldCheckPursuer(6, 6, 9, true, false));
		assertTrue(Targeting.shouldCheckPursuer(8, 6, 9, true, true));
		assertTrue(Targeting.shouldCheckPursuer(8, 6, 9, false, false));
		assertFalse(Targeting.shouldCheckPursuer(8, 6, 9, true, false));
	}

	@Test
	void moreUrgentThreatTakesOverTheCurrentTarget() {
		// 更急的(數字較小)才換；同級或較不急的不換
		assertTrue(Targeting.takesOver(1, 4, false, false, false, false));
		assertFalse(Targeting.takesOver(4, 4, false, false, false, false));
		assertFalse(Targeting.takesOver(4, 2, false, false, false, false));
		// 現在的目標沒了：挑到誰就換誰
		assertTrue(Targeting.takesOver(4, 2, false, true, false, false));
		// 挑到的就是現在的目標：不必換
		assertFalse(Targeting.takesOver(0, 4, true, false, false, false));
		// 正擋著快打到自己的近戰怪：只有快爆的苦力怕、要躲的(0、1)才值得轉身
		assertFalse(Targeting.takesOver(2, 4, false, false, true, false));
		assertFalse(Targeting.takesOver(3, 4, false, true, true, false));
		assertTrue(Targeting.takesOver(0, 4, false, false, true, false));
		assertTrue(Targeting.takesOver(1, 4, false, false, true, false));
		// 戰鬥自己會當追兵處理的近戰怪：不換，免得丟掉正在追的遠程怪
		assertFalse(Targeting.takesOver(2, 3, false, false, false, true));
	}
}
