package blockagent.core.combat;


import blockagent.core.Event;
import blockagent.core.Survival;
import blockagent.core.world.Hazards;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 戰鬥與反射純邏輯決策測試(P3-H4、P3-H5、P3-M2、P3-M13)。 */
class CombatPolicyTest {
	@Test
	void pursueRangedUntilMeleePressureClosesTheAttackWindow() {
		int window = CombatPolicy.pursuitWindow(4, 12, 6);
		assertEquals(18, window);
		assertFalse(CombatPolicy.shouldFightPursuer(4, 9, window, 1, 0.14, 0.28, 6, true));
		assertTrue(CombatPolicy.shouldFightPursuer(4, 9, window, 1, 0.30, 0.28, 6, true));
		assertTrue(CombatPolicy.shouldFightPursuer(8, 10, window, 14, 0.14, 0.28, 6, true));
		assertFalse(CombatPolicy.shouldFightPursuer(4, 20, window, 14, 0.30, 0.28, 6, true));
		assertFalse(CombatPolicy.shouldFightPursuer(4, 9, window, 1, 0.35, 0.28, 6, false));
		assertTrue(CombatPolicy.shouldFightPursuer(4, 9, window, 14, 0.35, 0.28, 6, false));
	}

	@Test
	void doesNotWaitInReachWithoutLineOfSight() {
		assertTrue(CombatPolicy.shouldWaitInReach(true, true));
		assertFalse(CombatPolicy.shouldWaitInReach(true, false), "隔牆看不到時不可停在 inReach，必須走過去");
		assertFalse(CombatPolicy.shouldWaitInReach(false, true));
		assertFalse(CombatPolicy.shouldWaitInReach(false, false));
	}

	@Test
	void preparesShotOnlyWhenClearAndHasBow() {
		assertTrue(CombatPolicy.canPrepareShot(true, true));
		assertFalse(CombatPolicy.canPrepareShot(false, true), "屋頂或牆擋住彈道時不可先放盾準備拉弓");
		assertFalse(CombatPolicy.canPrepareShot(true, false));
	}

	@Test
	void defenseCooldownIgnoresOldHitAndRespectsNewHit() {
		var cd = new CombatPolicy.DefenseCooldown();
		cd.put(42, 1000, 200, false);

		// 收手前 5 tick 剛被打過(995 <= 1000)：不可立刻繞過冷卻
		assertTrue(cd.isCoolingDown(42, 1001, 42, 995));
		// 剛好在收手同一 tick(1000)的傷害也不算新攻擊
		assertTrue(cd.isCoolingDown(42, 1005, 42, 1000));
		// 冷卻開始後的新攻擊(1005 > 1000)：立即解除冷卻
		assertFalse(cd.isCoolingDown(42, 1005, 42, 1005));
		// 另一隻怪物攻擊不影響 42 號的冷卻
		assertTrue(cd.isCoolingDown(42, 1050, 99, 1049));
		// 到期(1200)後解除
		assertFalse(cd.isCoolingDown(42, 1200, -1, -1000));
	}

	@Test
	void defenseCooldownSkippedWhenPreempted() {
		var cd = new CombatPolicy.DefenseCooldown();
		cd.put(7, 500, 200, true);
		assertTrue(cd.isEmpty(), "被更高優先級反射搶佔時不應上冷卻");
		assertFalse(cd.isCoolingDown(7, 501, -1, -1000));
	}

	@Test
	void unstuckFailureReportedAfterThreeStalledAttemptsUnlessReplacedOrCancelled() {
		assertTrue(CombatPolicy.shouldReportUnstuckFailure("still_stuck", 3));
		assertTrue(CombatPolicy.shouldReportUnstuckFailure("done", 3), "即使當次後退移動成功，任務無進展累計 3 次仍須中斷");
		assertFalse(CombatPolicy.shouldReportUnstuckFailure("still_stuck", 2));
		assertFalse(CombatPolicy.shouldReportUnstuckFailure("task_replaced", 3));
		assertFalse(CombatPolicy.shouldReportUnstuckFailure("task_cancelled", 3));
		assertFalse(CombatPolicy.shouldReportUnstuckFailure("turned_off", 3));
	}
	// ---- 勝算(docs/REVIEW.md R7) ----

	private static CombatPolicy.Fighter fist(float hp, int armor) {
		return new CombatPolicy.Fighter(hp, 1, 0.25, armor, false, false, true, true);
	}

	private static CombatPolicy.Fighter stoneSword(float hp, int armor, boolean shield) {
		return new CombatPolicy.Fighter(hp, 5, 0.625, armor, shield, false, true, true);
	}

	@Test
	void unarmedFightOddsAgainstZombies() {
		assertEquals(7.5, CombatPolicy.expectedLoss(fist(20, 0), 20, 2, 1, 0, false), 1e-9, "空手 20 拳 × 0.25 秒 × 1.5 HP/秒");
		assertTrue(CombatPolicy.worthFighting(fist(20, 0), 20, 2, 1, 0, false), "滿血空手對 1 隻殭屍打得贏");
		assertFalse(CombatPolicy.worthFighting(fist(12, 0), 20, 2, 1, 0, false), "12 HP 空手打完會掉到撤退線以下");
		assertFalse(CombatPolicy.worthFighting(fist(20, 0), 20, 2, 2, 0, false), "空手對 2 隻殭屍不打");
		assertTrue(CombatPolicy.worthFighting(fist(12, 15), 20, 2, 1, 0, false), "鐵甲能留足撤退血量");
	}

	@Test
	void hardDifficultyAccountsForHitSizeAndSkeletonCadence() {
		// 打完要留停手線(Survival.stopHp)：困難沒穿甲、一隻殭屍貼身 6 + 4.5 = 10.5
		double stop = Survival.stopHp(CombatPolicy.Difficulty.HARD, 0, 0, java.util.List.of(Survival.Foe.melee("zombie", 2)), false, java.util.List.of());
		assertEquals(10.5, stop, 1e-9);
		var hardUnarmed = new CombatPolicy.Fighter(20, 1, 0.25, 0, false, false, true, true, CombatPolicy.Difficulty.HARD, 0, stop);
		assertEquals(11.25, CombatPolicy.expectedLoss(hardUnarmed, 20, 2, 1, 0, false), 1e-9);
		assertFalse(CombatPolicy.worthFighting(hardUnarmed, 20, 2, 1, 0, false), "20 − 11.25 = 8.75 低於停手線 10.5");
		double otherShooter = CombatPolicy.expectedBowLoss(hardUnarmed, 20, 0, 1);
		assertEquals(otherShooter * 2, CombatPolicy.expectedBowLoss(hardUnarmed, 20, 0, CombatPolicy.Difficulty.HARD.skeletonRate()), 1e-9);
	}

	@Test
	void normalDifficultyUsesPerHitArmorAndToughness() {
		var normal = new CombatPolicy.Fighter(20, 1, 0.25, 15, false, false, true, true, CombatPolicy.Difficulty.NORMAL, 0);
		var tough = new CombatPolicy.Fighter(20, 1, 0.25, 15, false, false, true, true, CombatPolicy.Difficulty.NORMAL, 8);
		assertEquals(3.45, CombatPolicy.expectedLoss(normal, 20, 2, 1, 0, false), 1e-9);
		assertEquals(3.225, CombatPolicy.expectedLoss(tough, 20, 2, 1, 0, false), 1e-9);
		assertEquals(4.8, CombatPolicy.expectedBowLoss(normal, 20, 0, CombatPolicy.Difficulty.NORMAL.skeletonRate()), 1e-9);
	}

	@Test
	void easierDifficultiesUseTheirOwnHitSizes() {
		var easy = new CombatPolicy.Fighter(20, 1, 0.25, 0, false, false, true, true, CombatPolicy.Difficulty.EASY, 0);
		var peaceful = new CombatPolicy.Fighter(20, 1, 0.25, 0, false, false, true, true, CombatPolicy.Difficulty.PEACEFUL, 0);
		assertEquals(6.25, CombatPolicy.expectedLoss(easy, 20, 2, 1, 0, false), 1e-9);
		assertEquals(7.5, CombatPolicy.expectedBowLoss(easy, 20, 0, CombatPolicy.Difficulty.EASY.skeletonRate()), 1e-9);
		assertEquals(0, CombatPolicy.expectedLoss(peaceful, 20, 2, 1, 1, false), 1e-9);
	}

	@Test
	void hardRecoveryRequiresConsecutiveSafeTicks() {
		int clear = 0;
		for (int i = 0; i < 39; i++) clear = CombatPolicy.hardRecoveryClearTicks(clear, false);
		assertFalse(CombatPolicy.canRecoverOnHard(clear));
		assertEquals(0, CombatPolicy.hardRecoveryClearTicks(clear, true));
		assertTrue(CombatPolicy.canRecoverOnHard(CombatPolicy.hardRecoveryClearTicks(clear, false)));
	}

	@Test
	void swordAndCritFightOdds() {
		var noCrit = new CombatPolicy.Fighter(10, 5, 0.625, 0, false, false, true, false);
		assertEquals(3.75, CombatPolicy.expectedLoss(noCrit, 20, 2, 1, 0, false), 1e-9);
		assertTrue(CombatPolicy.worthFighting(noCrit, 20, 2, 1, 0, false));
		assertTrue(CombatPolicy.expectedLoss(stoneSword(10, 0, false), 20, 2, 1, 0, false) < 3.75, "跳劈少一刀");
		assertFalse(fist(20, 0).critWorthIt(), "空手冷卻太短，跳劈反而慢");
	}

	@Test
	void rangedStanceDependsOnGear() {
		assertEquals(CombatPolicy.RangedStance.COVER, CombatPolicy.rangedStance(fist(20, 0), 12, true, false, 20, 0, 1), "空手無盾不衝骷髏");
		assertEquals(CombatPolicy.RangedStance.COVER, CombatPolicy.rangedStance(fist(20, 0), 10, true, false, 20, 0, 1),
			"空手 10 格也不衝(遊戲測試：每一拳都把骷髏擊退，實際 1 秒多才打得到下一拳)");
		assertEquals(CombatPolicy.RangedStance.GUARD_ADVANCE, CombatPolicy.rangedStance(stoneSword(20, 15, true), 12, true, false, 20, 0, 0));
		assertEquals(CombatPolicy.RangedStance.CHARGE, CombatPolicy.rangedStance(stoneSword(20, 0, false), 12, true, false, 20, 0, 1));
		assertEquals(CombatPolicy.RangedStance.COVER, CombatPolicy.rangedStance(stoneSword(12, 0, false), 12, true, false, 20, 0, 1));
		var archer = new CombatPolicy.Fighter(20, 5, 0.625, 0, false, true, true, true);
		assertEquals(CombatPolicy.RangedStance.SHOOT, CombatPolicy.rangedStance(archer, 10, true, false, 20, 0, 1));
		assertEquals(CombatPolicy.RangedStance.CHARGE, CombatPolicy.rangedStance(archer, 6, true, false, 20, 0, 1));
		assertEquals(CombatPolicy.RangedStance.SHOOT, CombatPolicy.rangedStance(archer, 6, true, true, 20, 0, 1), "走不近就對射");
		assertEquals(CombatPolicy.RangedStance.AMBUSH, CombatPolicy.rangedStance(stoneSword(20, 15, true), 12, true, true, 20, 0, 0),
			"打得贏但走不近、沒弓：躲起來埋伏，不是脫身");
		assertEquals(CombatPolicy.RangedStance.COVER, CombatPolicy.rangedStance(fist(20, 0), 12, true, true, 20, 0, 1), "打不贏又走不近：脫身");
	}

	@Test
	void considersBowDamageAndChecksThreatsBeforeShooting() {
		var bowOnly = new CombatPolicy.Fighter(20, 1, 0.25, 0, false, true, true, true);
		var injured = new CombatPolicy.Fighter(11, 1, 0.25, 0, false, true, true, true);
		assertEquals(CombatPolicy.RangedStance.SHOOT, CombatPolicy.rangedStance(bowOnly, 12, true, false, 20, 0, 1));
		assertEquals(CombatPolicy.RangedStance.SHOOT, CombatPolicy.rangedStance(bowOnly, 6, true, false, 20, 0, 1));
		assertEquals(CombatPolicy.RangedStance.COVER, CombatPolicy.rangedStance(bowOnly, 12, true, false, 20, 1, 1));
		assertEquals(CombatPolicy.RangedStance.COVER, CombatPolicy.rangedStance(injured, 12, true, false, 20, 0, 2));
		assertEquals(CombatPolicy.RangedStance.COVER, CombatPolicy.rangedStance(bowOnly, 12, false, false, 20, 0, 1));
		assertTrue(CombatPolicy.canContinueDraw(5.5, 5, 8));
		assertTrue(CombatPolicy.canContinueDraw(4, 5, 14));
		assertFalse(CombatPolicy.canContinueDraw(4, 5, 13));
		assertFalse(CombatPolicy.canContinueDraw(3.5, 5, 20));
	}

	@Test
	void groupsChangeTheOdds() {
		var geared = stoneSword(20, 15, true);
		assertEquals(CombatPolicy.RangedStance.GUARD_ADVANCE, CombatPolicy.rangedStance(geared, 12, true, false, 20, 0, 0),
			"射手都在正面：盾牌擋得住");
		assertEquals(CombatPolicy.RangedStance.COVER, CombatPolicy.rangedStance(stoneSword(14, 0, true), 12, true, false, 20, 2, 2),
			"沒甲、2 隻殭屍貼身、另外 2 隻骷髏從側面射：盾牌擋不住，躲");
		assertTrue(CombatPolicy.expectedLoss(fist(20, 0), 20, 2, 1, 2, false) > CombatPolicy.expectedLoss(fist(20, 0), 20, 2, 1, 0, false),
			"打殭屍時旁邊有骷髏在射：掉更多血");
		assertFalse(CombatPolicy.worthFighting(fist(20, 0), 20, 2, 1, 1, false), "空手打殭屍時還有一隻骷髏在射：不打");
	}

	@Test
	void shieldHeldThroughArrowFlight() {
		assertTrue(CombatPolicy.shieldHoldTicks(10) >= 10, "10 格箭要飛 7 tick，盾要舉到箭到");
		assertEquals(8, CombatPolicy.shieldHoldTicks(1));
	}

	@Test
	void jumpCritOnlyWhenWorthIt() {
		assertTrue(CombatPolicy.shouldJumpForCrit(true, false, false, true, 0.625, 0.7f, false));
		assertFalse(CombatPolicy.shouldJumpForCrit(true, false, false, false, 0.625, 0.7f, false), "頭上沒空間");
		assertFalse(CombatPolicy.shouldJumpForCrit(true, true, false, true, 0.625, 0.7f, false), "在水裡");
		assertFalse(CombatPolicy.shouldJumpForCrit(true, false, false, true, 0.25, 0.7f, false), "空手");
		assertFalse(CombatPolicy.shouldJumpForCrit(true, false, false, true, 0.625, 0.7f, true), "正在擋箭");
		assertTrue(CombatPolicy.shouldJumpForCrit(true, false, false, true, 0.625, 1f, false), "冷卻已滿也跳(擊退後重新貼上時冷卻總是滿的)");
		assertTrue(CombatPolicy.critReady(false, 0.07, 0.95f));
		assertFalse(CombatPolicy.critReady(false, 0, 0.95f), "還在往上跳或剛到最高點");
	}

	// ---- 戰前評估 ----

	@Test
	void readinessAndMissingGear() {
		var bare = CombatPolicy.readiness(fist(20, 0));
		assertEquals(CombatPolicy.Gear.WEAK, bare.gear());
		assertEquals(java.util.List.of("sword", "shield", "armor", "bow"), bare.missing());
		assertEquals(CombatPolicy.Gear.STRONG, CombatPolicy.readiness(stoneSword(20, 15, true)).gear());
		assertEquals(CombatPolicy.Gear.OK, CombatPolicy.readiness(stoneSword(20, 0, true)).gear());
		assertEquals(CombatPolicy.Gear.WEAK, CombatPolicy.readiness(stoneSword(20, 0, false)).gear(), "沒甲沒盾");
	}

	@Test
	void dangerLevels() {
		assertEquals(CombatPolicy.DangerLevel.MEDIUM, CombatPolicy.danger(true, true, 0, false, CombatPolicy.Gear.WEAK).level());
		assertEquals(CombatPolicy.DangerLevel.MEDIUM, CombatPolicy.danger(true, true, 0, false, CombatPolicy.Gear.STRONG).level());
		assertEquals(CombatPolicy.DangerLevel.MEDIUM, CombatPolicy.danger(true, false, 0, false, CombatPolicy.Gear.WEAK).level());
		assertEquals(CombatPolicy.DangerLevel.LOW, CombatPolicy.danger(false, true, 0, false, CombatPolicy.Gear.WEAK).level());
		assertEquals(CombatPolicy.DangerLevel.HIGH, CombatPolicy.danger(false, true, 1, true, CombatPolicy.Gear.STRONG).level());
		assertEquals(CombatPolicy.DangerLevel.HIGH, CombatPolicy.danger(false, false, 3, false, CombatPolicy.Gear.STRONG).level());
		assertEquals(java.util.List.of("dark", "outdoors", "gear_weak"), CombatPolicy.danger(true, true, 0, false, CombatPolicy.Gear.WEAK).reasons());
	}

	// ---- 撤退(R3) ----

	@Test
	void retreatOutcomes() {
		assertEquals(CombatPolicy.RetreatOutcome.RESUME, CombatPolicy.retreatOutcome("recovered", 1));
		assertEquals(CombatPolicy.RetreatOutcome.CANCEL_REPEAT, CombatPolicy.retreatOutcome("recovered", 2));
		assertEquals(CombatPolicy.RetreatOutcome.CANCEL_CANNOT_HEAL, CombatPolicy.retreatOutcome("cannot_heal", 1));
		assertEquals(CombatPolicy.RetreatOutcome.CANCEL_CANNOT_HEAL, CombatPolicy.retreatOutcome("gave_up_after_60s", 1));
		assertEquals(CombatPolicy.RetreatOutcome.RESUME, CombatPolicy.retreatOutcome("turned_off", 2), "AI 關掉撤退時照 S9.4 恢復任務");
	}

	@Test
	void reflexEndWakesAiWhenControlReturns() {
		// 保命與撤退一律立刻送
		assertEquals(Event.Level.URGENT, CombatPolicy.reflexEndLevel(true, true));
		assertEquals(Event.Level.URGENT, CombatPolicy.reflexEndLevel(true, false));
		// 自衛/進食結束後沒有任務：AI 正等這則事件才能動，不可合併等 15 秒
		assertEquals(Event.Level.URGENT, CombatPolicy.reflexEndLevel(false, false));
		// 任務接著做：AI 不必動手，照常合併
		assertEquals(Event.Level.BATCH, CombatPolicy.reflexEndLevel(false, true));
	}

	@Test
	void retreatRecoverPhaseHasHysteresisBehindWall() {
		// 隔牆 4 格內有怪(visible16 == 0, near6 == 1)：不可進 RECOVER，避免與 RECOVER 的 near4 > 0 每 2 tick 震盪
		assertFalse(CombatPolicy.shouldEnterRetreatRecover(0, 1));
		assertFalse(CombatPolicy.shouldEnterRetreatRecover(1, 0));
		assertTrue(CombatPolicy.shouldEnterRetreatRecover(0, 0));
		// 18 格內有可見遠程怪時先不進 RECOVER，與 RECOVER 離開門檻(15 格)留 3 格遲滯避免在射程邊界震盪
		assertFalse(CombatPolicy.shouldEnterRetreatRecover(0, 1, 0));
		assertTrue(CombatPolicy.shouldEnterRetreatRecover(0, 0, 0));

		assertFalse(CombatPolicy.shouldLeaveRetreatRecover(0, 0));
		assertTrue(CombatPolicy.shouldLeaveRetreatRecover(1, 0));
		assertTrue(CombatPolicy.shouldLeaveRetreatRecover(0, 1));
		// 13–15 格(骷髏射程)內的遠程怪看得到自己時應離開回血，避免站著吃麵包被射死
		assertTrue(CombatPolicy.shouldLeaveRetreatRecover(0, 1, 0));
		assertFalse(CombatPolicy.shouldLeaveRetreatRecover(0, 0, 0));
	}

	@Test
	void escapeCoverRequiresMeleeClearAndExitDistance() {
		assertTrue(CombatPolicy.shouldUseEscapeCover(8.0, 13.0, Survival.MELEE_RANGE, 12.0));
		assertFalse(CombatPolicy.shouldUseEscapeCover(4.0, 14.0, Survival.MELEE_RANGE, 12.0), "6 格內有近戰怪時不可改躲掩體");
		assertFalse(CombatPolicy.shouldUseEscapeCover(10.0, 10.0, Survival.MELEE_RANGE, 12.0), "12 格內的掩體無法結算脫身，改直接逃跑");
	}

	@Test
	void stopToShieldWhileEscapingOnlyWhenNoFlankingArchers() {
		// 單方向射手(正面)與兩隻都在正面扇形：可以停步舉盾
		assertTrue(CombatPolicy.canSafelyStopToShield(10, 0, java.util.List.of(new double[]{10, 0})));
		assertTrue(CombatPolicy.canSafelyStopToShield(10, 0, java.util.List.of(new double[]{10, 3}, new double[]{8, -4})));
		// 背後或超過 90 度側翼有另一隻射手(例如三隻相隔 120 度包圍)：不可停步舉盾，優先跑出射程
		assertFalse(CombatPolicy.canSafelyStopToShield(0, -12, java.util.List.of(
			new double[]{0, -12}, new double[]{10, 6}, new double[]{-10, 6})));
		assertFalse(CombatPolicy.canSafelyStopToShield(10, 0, java.util.List.of(
			new double[]{10, 0}, new double[]{-10, 0})));
	}

	@Test
	void unstuckAllowsSlowBreakingBeforeInterrupting() {
		// 沒在破塊時 200 tick(10 秒)觸發
		assertNull(CombatPolicy.unstuckTriggerReason(199, 200, 0.1, 0.1, false));
		assertEquals("stuck_10s", CombatPolicy.unstuckTriggerReason(200, 200, 0.1, 0.1, false));
		// 直線往前走開不算卡住；但同範圍內來回走動(活動直徑 / 路徑長 < 0.38)會觸發
		assertNull(CombatPolicy.unstuckTriggerReason(200, 200, 20.0, 20.0, false));
		assertEquals("stuck_10s", CombatPolicy.unstuckTriggerReason(200, 200, 4.0, 30.0, false));
		// 正在破塊(例如水中浮空徒手砍橡木需約 300 tick)不應在第 10 秒打斷，滿 400 tick(20 秒)才介入
		assertNull(CombatPolicy.unstuckTriggerReason(200, 200, 0.1, 0.1, true));
		assertNull(CombatPolicy.unstuckTriggerReason(350, 200, 0.1, 0.1, true));
		assertEquals("stuck_breaking_20s", CombatPolicy.unstuckTriggerReason(400, 200, 0.1, 0.1, true));
		// 脫困後退視窗：從開始後退起算滿 UNSTUCK_ESCAPE_TICKS(60 tick)才判逾時
		assertFalse(CombatPolicy.unstuckEscapeTimedOut(70, -1));
		assertFalse(CombatPolicy.unstuckEscapeTimedOut(110, 50));
		assertTrue(CombatPolicy.unstuckEscapeTimedOut(111, 50));
	}

	// ---- 水中漂浮、溺水與水面目標 ----

	@Test
	void keepAfloatFloatsInOpenWaterOnlyWhenIdleOrSubmerged() {
		// 浮在深水裡且無移動任務：保持按住空白鍵漂浮
		assertTrue(CombatPolicy.shouldKeepAfloat(true, false, false, false, false, true, false));
		// 踩在 2 格深水底(頭已浸水)：即使 onGround=true 也要浮起來
		assertTrue(CombatPolicy.shouldKeepAfloat(true, true, true, false, false, true, false));
		// 站在 1 格淺水裡且頭在水上：不要原地亂跳
		assertFalse(CombatPolicy.shouldKeepAfloat(true, true, false, false, false, true, false));
		// 不在水裡、乘載具、創造飛行、頭頂有冰/洞頂、或有任務/反射控制移動時皆不插手
		assertFalse(CombatPolicy.shouldKeepAfloat(false, false, false, false, false, true, false));
		assertFalse(CombatPolicy.shouldKeepAfloat(true, false, false, true, false, true, false));
		assertFalse(CombatPolicy.shouldKeepAfloat(true, false, false, false, true, true, false));
		assertFalse(CombatPolicy.shouldKeepAfloat(true, false, false, false, false, false, false));
		assertFalse(CombatPolicy.shouldKeepAfloat(true, false, false, false, false, true, true));
	}

	@Test
	void drowningSwimsStraightUpInOpenWaterAndPathsUnderCeiling() {
		assertEquals(CombatPolicy.DrowningAction.SWIM_UP, CombatPolicy.drowningAction(true));
		assertEquals(CombatPolicy.DrowningAction.PATH_TO_AIR, CombatPolicy.drowningAction(false));
	}

	@Test
	void deepWaterAllowsHuntingFloatingPassiveMobsButBlocksHostilesAndSubmerged() {
		// 主動狩獵浮在開放深水面的羊(waterBelow=true, waterAbove=false, targetSurfaceOpen=true)：允許
		assertFalse(CombatPolicy.isBlockedDeepWaterTarget(false, true, true, false, false, false, true, false, true));
		// 即使玩家短暫浸水，狩獵浮水面被動動物仍不立即中止(改由漂浮鍵上浮)
		assertFalse(CombatPolicy.isBlockedDeepWaterTarget(false, true, true, false, true, false, true, false, true));
		// 冰面下的羊(targetSurfaceOpen=false)：擋下
		assertTrue(CombatPolicy.isBlockedDeepWaterTarget(false, true, true, false, false, false, true, false, false));
		// 潛在水底的魚(waterAbove=true)不在射程內：擋下；在岸邊射程內且人未潛水：允許
		assertTrue(CombatPolicy.isBlockedDeepWaterTarget(false, true, true, true, false, false, true, false, true));
		assertFalse(CombatPolicy.isBlockedDeepWaterTarget(false, true, true, true, false, true, true, false, true));
		// 敵對怪在深水(不論狩獵或自衛)：維持擋下(不在射程內時)
		assertTrue(CombatPolicy.isBlockedDeepWaterTarget(false, true, true, false, false, false, true, true, true));
		assertTrue(CombatPolicy.isBlockedDeepWaterTarget(false, true, true, false, false, false, false, true, true));
		// 淺灘(1 格水)：不擋
		assertFalse(CombatPolicy.isBlockedDeepWaterTarget(false, true, false, false, false, false, false, true, true));
	}

	@Test
	void directWaterChaseOnlyWhenBothInOpenWaterWithSight() {
		assertTrue(CombatPolicy.shouldDirectWaterChase(true, true, true));
		assertFalse(CombatPolicy.shouldDirectWaterChase(false, true, true));
		assertFalse(CombatPolicy.shouldDirectWaterChase(true, false, true));
		assertFalse(CombatPolicy.shouldDirectWaterChase(true, true, false));
	}

	@Test
	void defenseLootWaitsForSpawnCollectsNearbyAndTimesOutCleanly() {
		// 有可撿掉落物時即使空格為 0(可疊加)仍應啟動；沒有掉落物但剛在近處擊殺且有空格時也應短暫等待生成
		assertTrue(CombatPolicy.shouldStartDefenseLoot(true, false, 0));
		assertTrue(CombatPolicy.shouldStartDefenseLoot(false, true, 1));
		assertFalse(CombatPolicy.shouldStartDefenseLoot(false, true, 0));
		assertFalse(CombatPolicy.shouldStartDefenseLoot(false, false, 10));

		// 擊殺後尚未見掉落物且在生成時間窗內：等待生成
		assertEquals(CombatPolicy.DefenseLootAction.WAIT_SPAWN,
			CombatPolicy.defenseLootAction(5, 10, false, true, false));
		// 出現符合條件的掉落物：立刻前往撿取
		assertEquals(CombatPolicy.DefenseLootAction.COLLECT,
			CombatPolicy.defenseLootAction(22, 22, true, true, true));
		// 撿完且已看過掉落物：立刻結束，不必苦等時間窗
		assertEquals(CombatPolicy.DefenseLootAction.DONE,
			CombatPolicy.defenseLootAction(24, 24, false, true, true));
		// 無掉落物超過生成時間窗：立刻結束
		assertEquals(CombatPolicy.DefenseLootAction.DONE,
			CombatPolicy.defenseLootAction(CombatPolicy.DEFENSE_LOOT_SPAWN_TICKS, CombatPolicy.DEFENSE_LOOT_SPAWN_TICKS, false, true, false));
		// 超過總拾取上限(3 秒)：強制結束，避免卡住原任務
		assertEquals(CombatPolicy.DefenseLootAction.DONE,
			CombatPolicy.defenseLootAction(CombatPolicy.DEFENSE_LOOT_TIMEOUT_TICKS, 10, true, true, true));
	}

	@Test
	void lavaAvoidReplansAndExitsCleanlyInsteadOfFreezing() {
		// 找不到落腳點時的逃離半徑(Hazards.BURN_FOOTHOLD)須大於 3×3 切比雪夫對角線(√18 ≈ 4.24)，GoalRunAway 才不會停在 3 格內
		assertTrue(Hazards.BURN_FOOTHOLD * Hazards.BURN_FOOTHOLD > Hazards.BURN_CLEAR * Hazards.BURN_CLEAR * 2);

		// Baritone 正常移動中、未停滯：繼續等待
		assertEquals(CombatPolicy.LavaAvoidAction.WAIT,
			CombatPolicy.lavaAvoidAction(false, true, true, 0, 10, 0));
		// Baritone 剛停止未滿 6 tick：先等待
		assertEquals(CombatPolicy.LavaAvoidAction.WAIT,
			CombatPolicy.lavaAvoidAction(false, false, false, CombatPolicy.LAVA_IDLE_TICKS - 1, 0, 0));
		// Baritone 停止滿 6 tick 且尚未重規劃：以目前周圍岩漿重規劃一次
		assertEquals(CombatPolicy.LavaAvoidAction.REPLAN,
			CombatPolicy.lavaAvoidAction(false, false, false, CombatPolicy.LAVA_IDLE_TICKS, 0, 0));
		// 已重規劃過且 Baritone 再次停止：若已離開相鄰格(dist 2–3)應回 MOVED_CLEAR，不發呆到 30 秒
		assertEquals(CombatPolicy.LavaAvoidAction.MOVED_CLEAR,
			CombatPolicy.lavaAvoidAction(false, false, false, CombatPolicy.LAVA_IDLE_TICKS, 0, CombatPolicy.LAVA_MAX_REPLANS));
		// 已重規劃過但仍在岩漿旁無路可退：回 NO_PATH 交還控制權
		assertEquals(CombatPolicy.LavaAvoidAction.NO_PATH,
			CombatPolicy.lavaAvoidAction(false, true, false, CombatPolicy.LAVA_IDLE_TICKS, 0, CombatPolicy.LAVA_MAX_REPLANS));
		// Baritone 雖標示忙碌但原地停滯 3 秒：先重算一次，仍停滯就收手
		assertEquals(CombatPolicy.LavaAvoidAction.REPLAN,
			CombatPolicy.lavaAvoidAction(false, true, true, 0, CombatPolicy.LAVA_STALL_TICKS, 0));
		assertEquals(CombatPolicy.LavaAvoidAction.NO_PATH,
			CombatPolicy.lavaAvoidAction(false, true, true, 0, CombatPolicy.LAVA_STALL_TICKS, CombatPolicy.LAVA_MAX_REPLANS));
		// 真的在岩漿裡：不因重規劃次數達上限就提前放棄，每 20 tick 持續重規劃
		assertEquals(CombatPolicy.LavaAvoidAction.WAIT,
			CombatPolicy.lavaAvoidAction(true, true, false, CombatPolicy.LAVA_IDLE_TICKS, 0, 5));
		assertEquals(CombatPolicy.LavaAvoidAction.REPLAN,
			CombatPolicy.lavaAvoidAction(true, true, false, CombatPolicy.LAVA_IN_LAVA_REPLAN_TICKS, 0, 5));
	}

	@Test
	void netherHighDamageMobsRaiseExpectedLossAndNormalRetreatLine() {
		CombatPolicy.Fighter ironGeared = new CombatPolicy.Fighter(12, 6, 0.625, 15, true, false, true, true);
		CombatPolicy.Fighter fullIron = new CombatPolicy.Fighter(20, 6, 0.625, 15, true, false, true, true);

		double zombieLoss = CombatPolicy.expectedLoss(ironGeared, 20, 2, java.util.List.of(CombatPolicy.meleeThreatOf("zombie")), 0, false);
		double witherLoss = CombatPolicy.expectedLoss(ironGeared, 20, 2, java.util.List.of(CombatPolicy.meleeThreatOf("wither_skeleton")), 0, false);
		double bruteLoss = CombatPolicy.expectedLoss(fullIron, 50, 2, java.util.List.of(CombatPolicy.meleeThreatOf("piglin_brute")), 0, false);
		assertTrue(witherLoss > zombieLoss * 4, "凋零骷髏含凋零穿甲傷應遠高於殭屍：" + witherLoss + " vs " + zombieLoss);
		// 12 HP 穿鐵甲對殭屍打得贏，對凋零骷髏應判定不划算而先脫身
		assertTrue(CombatPolicy.worthFighting(ironGeared, 20, 2, java.util.List.of(CombatPolicy.meleeThreatOf("zombie")), 0, false));
		assertFalse(CombatPolicy.worthFighting(ironGeared, 20, 2, java.util.List.of(CombatPolicy.meleeThreatOf("wither_skeleton")), 0, false));
		// 滿血鐵甲單挑凋零骷髏仍打得贏；但對豬布林蠻兵不划算
		assertTrue(CombatPolicy.worthFighting(fullIron, 20, 2, java.util.List.of(CombatPolicy.meleeThreatOf("wither_skeleton")), 0, false));
		assertFalse(CombatPolicy.worthFighting(fullIron, 50, 2, java.util.List.of(CombatPolicy.meleeThreatOf("piglin_brute")), 0, false),
			"鐵甲滿血對豬布林蠻兵預估損血過高：" + bruteLoss);
		// 撤退線(停手線)改由 Survival.stopHp 算，見 SurvivalTest；拿鐵劍的殭屍照實際的一下算(3 + 5)
		assertEquals(8, CombatPolicy.meleeThreatOf("zombie", 8).baseHit(), 1e-9);
		assertEquals(3, CombatPolicy.meleeThreatOf("zombie", Double.NaN).baseHit(), 1e-9);
	}

	@Test
	void mobArmorAndPlayerProtectionChangeFightOdds() {
		var plainDiamond = new CombatPolicy.Fighter(20, 7, 0.625, 20, true, false, true, true,
			CombatPolicy.Difficulty.NORMAL, 8, Survival.BASE_STOP_HP, Survival.Protection.NONE);
		var protDiamond = new CombatPolicy.Fighter(20, 7, 0.625, 20, true, false, true, true,
			CombatPolicy.Difficulty.NORMAL, 8, Survival.BASE_STOP_HP, new Survival.Protection(16, 0, 0, 0, 0));
		var threats = java.util.List.of(CombatPolicy.meleeThreatOf("zombie", 11)); // 拿鋒利附魔武器
		// 玩家穿保護附魔顯著降低預估損血
		double plainLoss = CombatPolicy.expectedLoss(plainDiamond, 20, 2, threats, 0, false, 0, 0);
		double protLoss = CombatPolicy.expectedLoss(protDiamond, 20, 2, threats, 0, false, 0, 0);
		assertTrue(protLoss < plainLoss * 0.5, "保護 IV×4 應減少 64% 損血：" + protLoss + " vs " + plainLoss);

		// 穿全鑽盔甲的怪需要砍更多刀，預期損血大幅上升
		double unarmoredTargetLoss = CombatPolicy.expectedLoss(stoneSword(14, 0, false), 20, 2,
			java.util.List.of(CombatPolicy.meleeThreatOf("zombie")), 0, false, 0, 0);
		double armoredTargetLoss = CombatPolicy.expectedLoss(stoneSword(14, 0, false), 20, 2,
			java.util.List.of(CombatPolicy.meleeThreatOf("zombie")), 0, false, 20, 8);
		assertTrue(armoredTargetLoss > unarmoredTargetLoss * 2.5,
			"全鑽甲目標 TTK 拉長，預估損血應大幅上升：" + armoredTargetLoss + " vs " + unarmoredTargetLoss);
		assertTrue(CombatPolicy.worthFighting(stoneSword(14, 0, false), 20, 2,
			java.util.List.of(CombatPolicy.meleeThreatOf("zombie")), 0, false, 0, 0));
		assertFalse(CombatPolicy.worthFighting(stoneSword(14, 0, false), 20, 2,
			java.util.List.of(CombatPolicy.meleeThreatOf("zombie")), 0, false, 20, 8));

		// 對穿甲骷髏拉弓對射：每箭扣甲後需要更多箭，預期掉血上升
		var archer = new CombatPolicy.Fighter(20, 5, 0.625, 0, false, true, true, true);
		double bowUnarmored = CombatPolicy.expectedBowLoss(archer, 20, java.util.List.of(), 1, 0, 0);
		double bowArmored = CombatPolicy.expectedBowLoss(archer, 20, java.util.List.of(), 1, 15, 0);
		assertTrue(bowArmored > bowUnarmored * 1.5, "穿鐵甲目標弓箭對射損血應上升：" + bowArmored + " vs " + bowUnarmored);
	}

	@Test
	void ironGolemIsJudgedByOddsLikeRavager() {
		// 鐵傀儡普通難度平均 14.5，跟劫毀獸(12)同級；勝算不算盾牌，滿血鑽石甲自衛時也判定不划算
		CombatPolicy.MeleeThreat golem = CombatPolicy.meleeThreatOf("iron_golem");
		assertTrue(golem.baseHit() > CombatPolicy.meleeThreatOf("ravager").baseHit());
		CombatPolicy.Fighter diamond = new CombatPolicy.Fighter(20, 7, 0.625, 20, true, false, true, true);
		assertFalse(CombatPolicy.worthFighting(diamond, 100, 2, java.util.List.of(golem), 0, false));
		// 打殘的鐵傀儡就划算了
		assertTrue(CombatPolicy.worthFighting(diamond, 7, 2, java.util.List.of(golem), 0, false));
	}

	@Test
	void combatPriorityAndDistanceDecideWhichThreatToHandleFirst() {
		var incoming = new CombatPolicy.ThreatSignals(5, true, false, false, false, true, false, false);
		var aiming = new CombatPolicy.ThreatSignals(9, true, false, true, false, false, false, false);
		int creeper = CombatPolicy.targetPriority(CombatPolicy.ThreatKind.EXPLODER, incoming, 8);
		int archer = CombatPolicy.targetPriority(CombatPolicy.ThreatKind.RANGED, aiming, 8);
		assertFalse(CombatPolicy.ranksBefore(creeper, 5, archer, 9), "單純已膨脹但不接近、也沒有敵意的遠處苦力怕會跳過");
		var pushing = new CombatPolicy.ThreatSignals(5, true, false, false, true, true, false, false);
		assertTrue(CombatPolicy.ranksBefore(CombatPolicy.targetPriority(CombatPolicy.ThreatKind.EXPLODER, pushing, 8), 5, archer, 9));
		assertTrue(CombatPolicy.ranksBefore(archer, 8, archer, 9));
		var hidden = new CombatPolicy.ThreatSignals(2, false, false, true, false, false, false, false);
		assertEquals(CombatPolicy.THREAT_IGNORED, CombatPolicy.targetPriority(CombatPolicy.ThreatKind.RANGED, hidden, 8));
		// 跑不掉的快怪(例如 4 格內的豬布林蠻兵)優先度為 2，不應被 6 格外的遠程怪(優先度 3)搶走目標
		var brute = new CombatPolicy.ThreatSignals(4.2, true, false, true, true, false, false, false, true);
		int brutePri = CombatPolicy.targetPriority(CombatPolicy.ThreatKind.MELEE, brute, 8);
		assertEquals(2, brutePri);
		assertTrue(CombatPolicy.ranksBefore(brutePri, 4.2, 50, archer, 6.0, 20, 6));
		// 同為貼身優先度時，優先集火明顯較低血的目標(例如 20 HP 凋零骷髏優先於 50 HP 豬布林蠻兵)
		assertTrue(CombatPolicy.ranksBefore(2, 2.8, 20, 2, 2.0, 50, 6));
		assertFalse(CombatPolicy.ranksBefore(2, 2.0, 50, 2, 2.8, 20, 6));
	}

	@Test
	void meleeFrontSwitchFocusesKillableTargetsInsteadOfPingPonging() {
		// 原目標殘血兩刀內可收頭且在貼身範圍內：不轉火
		assertFalse(CombatPolicy.shouldSwitchMeleeFront(3.0, true, 10, 20, 5, 3, 10));
		// 原目標 15 HP 與新怪 20 HP 血量相近且仍在 4.5 格內：維持集火不輪流砍
		assertFalse(CombatPolicy.shouldSwitchMeleeFront(3.2, true, 15, 20, 5, 3, 10));
		// 原目標 38 HP(豬布林蠻兵)，新貼近怪 20 HP(凋零骷髏)：明顯較低血，改先收頭減員
		assertTrue(CombatPolicy.shouldSwitchMeleeFront(3.2, true, 38, 20, 6, 3, 10));
		// 原目標已被打飛超過 MELEE_STICKY_RANGE(6 格)或失去視線：照常切向先貼近的怪
		assertFalse(CombatPolicy.shouldSwitchMeleeFront(5.0, true, 10, 20, 5, 3, 10));
		assertTrue(CombatPolicy.shouldSwitchMeleeFront(6.5, true, 10, 20, 5, 3, 10));
		assertTrue(CombatPolicy.shouldSwitchMeleeFront(2.5, false, 10, 20, 5, 3, 10));
		// 新怪還不會在安全窗內打到自己：不切
		assertFalse(CombatPolicy.shouldSwitchMeleeFront(6.5, true, 38, 20, 6, 12, 10));
	}

	@Test
	void finishSafeBowDrawWithoutStartingAnotherInMeleeRange() {
		assertTrue(CombatPolicy.preferBowAgainstMelee(7, 6, false));
		assertTrue(CombatPolicy.preferBowAgainstMelee(5, 6, true));
		assertFalse(CombatPolicy.preferBowAgainstMelee(6, 6, false));
	}

	@Test
	void closeArrivalsAndCrossfireIncreaseFootworkCost() {
		assertEquals(16.0, CombatPolicy.meleeArrivalCost(5, 9));
		assertEquals(0.0, CombatPolicy.meleeArrivalCost(9, 9));
		assertEquals(0.0, CombatPolicy.flankingCost(90, 100, 1, 20, 10));
		assertTrue(CombatPolicy.flankingCost(120, 100, 1, 4, 10) > CombatPolicy.flankingCost(90, 100, 1, 4, 10));
		assertTrue(CombatPolicy.flankingCost(90, 100, 1, 4, 10) > CombatPolicy.flankingCost(90, 100, 1, 20, 10));
	}

	@Test
	void highBlazeOverheadRequiresSafeHorizontalStandoff() {
		// 低於高處門檻(例如高 3 格、很快落地可砍)：不視為頭頂陡峭區
		assertFalse(CombatPolicy.isBlazeOverhead(3.0));
		assertEquals(0.0, CombatPolicy.blazeSafeHorizontalDist(3.0), 1e-9);
		assertFalse(CombatPolicy.isBlazeSteep(1.5, 3.0));
		// 高 4 格以上：至少拉開 BLAZE_SAFE_MIN_DIST(4.5 格)
		assertTrue(CombatPolicy.isBlazeOverhead(4.0));
		assertEquals(CombatPolicy.BLAZE_SAFE_MIN_DIST, CombatPolicy.blazeSafeHorizontalDist(4.0), 1e-9);
		assertTrue(CombatPolicy.isBlazeSteep(2.0, 4.0));
		assertFalse(CombatPolicy.isBlazeSteep(5.0, 4.0));
		// 高 9 格(生怪磚高懸)：安全水平距離隨高度放大至 9 × 0.85 = 7.65 格
		assertEquals(9.0 * CombatPolicy.BLAZE_SAFE_SLOPE, CombatPolicy.blazeSafeHorizontalDist(9.0), 1e-9);
		assertTrue(CombatPolicy.isBlazeSteep(2.0, 9.0));
		assertTrue(CombatPolicy.isBlazeSteep(6.0, 9.0));
		assertFalse(CombatPolicy.isBlazeSteep(8.0, 9.0));
	}

	@Test
	void keepBaritoneApproachUntilInReachOrDefensiveFootworkNeeded() {
		// 還沒進攻擊距離、安全且走位只有 close_in 或 hold_ground：不中斷正在走的 Baritone
		assertTrue(CombatPolicy.shouldKeepBaritoneApproach(true, true, false, 20, 12, true, "close_in"));
		assertTrue(CombatPolicy.shouldKeepBaritoneApproach(true, true, false, 20, 12, false, "hold_ground"));
		// 已有防禦性走位需求(閃箭、退離危險、拉開距離)、進攻擊距離或安全餘裕不足：立刻交回走位
		assertFalse(CombatPolicy.shouldKeepBaritoneApproach(true, true, false, 20, 12, true, "keep_distance"));
		assertFalse(CombatPolicy.shouldKeepBaritoneApproach(true, true, false, 20, 12, true, "step_off_hazard"));
		assertFalse(CombatPolicy.shouldKeepBaritoneApproach(true, true, true, 20, 12, true, "close_in"));
		assertFalse(CombatPolicy.shouldKeepBaritoneApproach(true, true, false, 10, 12, true, "close_in"));
		assertFalse(CombatPolicy.shouldKeepBaritoneApproach(true, false, false, 20, 12, true, "close_in"));
	}

	@Test
	void jumpCritAndEarlyShieldRespectWarmupWindow() {
		// 持盾且目標已在近戰範圍：剩 14 tick(< 9 + 7)起跳落地來不及重舉盾，不應起跳；剛揮完剩 16+ tick 才跳
		assertFalse(CombatPolicy.canStartJumpCrit(14, Integer.MAX_VALUE, 14, 10, 9, true));
		assertTrue(CombatPolicy.canStartJumpCrit(16, Integer.MAX_VALUE, 16, 10, 9, true));
		// 跳劈遠程目標時若側面近戰追兵 12 tick 內到達，跳劈無法擊退追兵，落地來不及預熱舉盾
		assertFalse(CombatPolicy.canStartJumpCrit(12, 12, -1, 10, 9, true));
		assertTrue(CombatPolicy.canStartJumpCrit(16, 16, -1, 10, 9, true));
		// 沒拿盾或無近戰追兵且目標不在揮擊監視內照常依 CRIT_SAFE 判斷
		assertTrue(CombatPolicy.canStartJumpCrit(12, 12, 12, 10, 9, false));
		assertTrue(CombatPolicy.canStartJumpCrit(12, Integer.MAX_VALUE, -1, 10, 9, true));
		// 滯空中剩 7 tick(< 9)：一刀打不死就放棄暴擊改立刻舉盾；一刀能直接收頭才出手
		assertTrue(CombatPolicy.shouldAbortCritToBlock(7, 9, true, 14.0, 10.5));
		assertFalse(CombatPolicy.shouldAbortCritToBlock(7, 9, true, 9.0, 10.5));
		assertTrue(CombatPolicy.shouldAbortCritToBlock(7, 9, false, 5.0, 10.5));
		assertFalse(CombatPolicy.shouldAbortCritToBlock(9, 9, false, 20.0, 10.5));
		// 尚未進 0.5 格警戒圈但武器冷卻中、怪 8 tick 內就會打到：提前舉盾以完成 5 tick 預熱
		assertTrue(CombatPolicy.shouldRaiseEarlyMeleeShield(true, false, -1, 8, 10, 9, 6, false));
		// 武器剩 2 tick 就好且怪還要 8 tick 才到：等冷卻好直接平砍擊退，不必提早舉盾
		assertFalse(CombatPolicy.shouldRaiseEarlyMeleeShield(true, false, -1, 8, 2, 9, 6, false));
		// 當下就能揮擊且尚未進怪警戒圈：直接出手擊退而非舉盾
		assertFalse(CombatPolicy.shouldRaiseEarlyMeleeShield(true, false, -1, 6, 0, 9, 6, true));
		// 追兵在 margin(6)內即使遠程目標可揮擊也不延後處理；著火追兵在 swingSafe 內即提前處理
		assertTrue(CombatPolicy.shouldCheckPursuer(6, 6, 9, true, false));
		assertTrue(CombatPolicy.shouldCheckPursuer(8, 6, 9, true, true));
		assertTrue(CombatPolicy.shouldCheckPursuer(8, 6, 9, false, false));
		assertFalse(CombatPolicy.shouldCheckPursuer(8, 6, 9, true, false));
	}

	@Test
	void gearedPlayerClearsNearbyMeleeBeforeDisengagingFromRanged() {
		// 對應 group_geared：普通難度全鐵甲+石劍+盾，面對 2 骷髏(12 格 90°)與 2 殭屍(5 格)，
		// 硬衝 12 格骷髏會超過停手線，但先清 5 格殭屍完全打得贏
		var geared = new CombatPolicy.Fighter(20, 5, 0.625, 15, true, false, false, true,
			CombatPolicy.Difficulty.NORMAL, 0, 8.5);
		var twoZombies = List.of(CombatPolicy.meleeThreatOf("zombie"), CombatPolicy.meleeThreatOf("zombie"));
		assertEquals(CombatPolicy.RangedStance.COVER,
			CombatPolicy.rangedStance(geared, 12, false, false, 20, twoZombies, 1.0, 2.0));
		assertTrue(CombatPolicy.shouldClearMeleeBeforeRanged(geared, 20, 5, twoZombies, 1.0, 0, 0));
		assertTrue(CombatPolicy.shouldClearMeleeBeforeRanged(geared, 20, 5, twoZombies, 2.0, 0, 0));
		// 空手(group_cover / ring_unarmed)連近戰也打不贏，仍直接脫身
		var unarmed = new CombatPolicy.Fighter(20, 1, 0.25, 0, false, false, false, false,
			CombatPolicy.Difficulty.NORMAL, 0, 14.0);
		assertFalse(CombatPolicy.shouldClearMeleeBeforeRanged(unarmed, 20, 5, twoZombies, 2.0, 0, 0));
	}

	@Test
	void evokerPursuitIgnoresPassiveHoveringVexAndSprintsOnClearGround() {
		assertFalse(CombatPolicy.isActiveMeleeThreat(true, false, false));
		assertTrue(CombatPolicy.isActiveMeleeThreat(true, true, false));
		assertTrue(CombatPolicy.isActiveMeleeThreat(true, false, true));
		assertTrue(CombatPolicy.isActiveMeleeThreat(false, false, false));
		assertTrue(CombatPolicy.shouldDirectSprintPursuit(true, true, false, false, true, 0.0, 8.0));
		assertFalse(CombatPolicy.shouldDirectSprintPursuit(true, true, false, false, true, 0.0, 2.8));
		assertFalse(CombatPolicy.shouldDirectSprintPursuit(true, false, false, false, true, 0.0, 8.0));
		assertFalse(CombatPolicy.shouldDirectSprintPursuit(false, true, false, false, true, 0.0, 8.0));
		assertFalse(CombatPolicy.shouldDirectSprintPursuit(true, true, true, false, true, 0.0, 8.0));
		// 滿血鑽石裝追喚魔者遇到 2 隻衝鋒惱鬼時，硬追喚魔者算 COVER，但先清 14 血惱鬼打得贏；殘血則脫身
		var diamond = new CombatPolicy.Fighter(20, 7, 0.625, 20, true, false, false, true,
			CombatPolicy.Difficulty.NORMAL, 8, 14.0);
		var twoVex = List.of(CombatPolicy.meleeThreatOf("vex"), CombatPolicy.meleeThreatOf("vex"));
		assertEquals(CombatPolicy.RangedStance.COVER,
			CombatPolicy.rangedStance(diamond, 5, false, false, 24, twoVex, 1.0, 1.0));
		assertTrue(CombatPolicy.shouldClearMeleeBeforeRanged(diamond, 14, 3, twoVex, 1.0, 0, 0));
		var hurtDiamond = new CombatPolicy.Fighter(15, 7, 0.625, 20, true, false, false, true,
			CombatPolicy.Difficulty.NORMAL, 8, 14.0);
		assertFalse(CombatPolicy.shouldClearMeleeBeforeRanged(hurtDiamond, 14, 3, twoVex, 1.0, 0, 0));
	}
}
