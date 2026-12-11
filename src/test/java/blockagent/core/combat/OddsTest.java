package blockagent.core.combat;

import blockagent.core.Survival;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OddsTest {
	private static Fighter fist(float hp, int armor) {
		return new Fighter(hp, 1, 0.25, armor, false, false, true, true);
	}

	private static Fighter stoneSword(float hp, int armor, boolean shield) {
		return new Fighter(hp, 5, 0.625, armor, shield, false, true, true);
	}

	@Test
	void unarmedFightOddsAgainstZombies() {
		assertEquals(7.5, Odds.expectedLoss(fist(20, 0), 20, 2, 1, 0, false), 1e-9, "空手 20 拳 × 0.25 秒 × 1.5 HP/秒");
		assertTrue(Odds.worthFighting(fist(20, 0), 20, 2, 1, 0, false), "滿血空手對 1 隻殭屍打得贏");
		assertFalse(Odds.worthFighting(fist(12, 0), 20, 2, 1, 0, false), "12 HP 空手打完會掉到撤退線以下");
		assertFalse(Odds.worthFighting(fist(20, 0), 20, 2, 2, 0, false), "空手對 2 隻殭屍不打");
		assertTrue(Odds.worthFighting(fist(12, 15), 20, 2, 1, 0, false), "鐵甲能留足撤退血量");
	}

	@Test
	void hardDifficultyAccountsForHitSizeAndSkeletonCadence() {
		// 打完要留停手線(Survival.stopHp)：困難沒穿甲、一隻殭屍貼身 6 + 4.5 = 10.5
		double stop = Survival.stopHp(Fighter.Difficulty.HARD, 0, 0, java.util.List.of(Survival.Foe.melee("zombie", 2)), false, java.util.List.of());
		assertEquals(10.5, stop, 1e-9);
		var hardUnarmed = new Fighter(20, 1, 0.25, 0, false, false, true, true, Fighter.Difficulty.HARD, 0, stop);
		assertEquals(11.25, Odds.expectedLoss(hardUnarmed, 20, 2, 1, 0, false), 1e-9);
		assertFalse(Odds.worthFighting(hardUnarmed, 20, 2, 1, 0, false), "20 − 11.25 = 8.75 低於停手線 10.5");
		double otherShooter = Odds.expectedBowLoss(hardUnarmed, 20, 0, 1);
		assertEquals(otherShooter * 2, Odds.expectedBowLoss(hardUnarmed, 20, 0, Fighter.Difficulty.HARD.skeletonRate()), 1e-9);
	}

	@Test
	void normalDifficultyUsesPerHitArmorAndToughness() {
		var normal = new Fighter(20, 1, 0.25, 15, false, false, true, true, Fighter.Difficulty.NORMAL, 0);
		var tough = new Fighter(20, 1, 0.25, 15, false, false, true, true, Fighter.Difficulty.NORMAL, 8);
		assertEquals(3.45, Odds.expectedLoss(normal, 20, 2, 1, 0, false), 1e-9);
		assertEquals(3.225, Odds.expectedLoss(tough, 20, 2, 1, 0, false), 1e-9);
		assertEquals(4.8, Odds.expectedBowLoss(normal, 20, 0, Fighter.Difficulty.NORMAL.skeletonRate()), 1e-9);
	}

	@Test
	void easierDifficultiesUseTheirOwnHitSizes() {
		var easy = new Fighter(20, 1, 0.25, 0, false, false, true, true, Fighter.Difficulty.EASY, 0);
		var peaceful = new Fighter(20, 1, 0.25, 0, false, false, true, true, Fighter.Difficulty.PEACEFUL, 0);
		assertEquals(6.25, Odds.expectedLoss(easy, 20, 2, 1, 0, false), 1e-9);
		assertEquals(7.5, Odds.expectedBowLoss(easy, 20, 0, Fighter.Difficulty.EASY.skeletonRate()), 1e-9);
		assertEquals(0, Odds.expectedLoss(peaceful, 20, 2, 1, 1, false), 1e-9);
	}

	@Test
	void swordAndCritFightOdds() {
		var noCrit = new Fighter(10, 5, 0.625, 0, false, false, true, false);
		assertEquals(3.75, Odds.expectedLoss(noCrit, 20, 2, 1, 0, false), 1e-9);
		assertTrue(Odds.worthFighting(noCrit, 20, 2, 1, 0, false));
		assertTrue(Odds.expectedLoss(stoneSword(10, 0, false), 20, 2, 1, 0, false) < 3.75, "跳劈少一刀");
		assertFalse(fist(20, 0).critWorthIt(), "空手冷卻太短，跳劈反而慢");
	}

	@Test
	void groupsChangeTheOdds() {
		var geared = stoneSword(20, 15, true);
		assertEquals(RangedStance.GUARD_ADVANCE, RangedStance.of(geared, 12, true, false, 20, 0, 0),
			"射手都在正面：盾牌擋得住");
		assertEquals(RangedStance.COVER, RangedStance.of(stoneSword(14, 0, true), 12, true, false, 20, 2, 2),
			"沒甲、2 隻殭屍貼身、另外 2 隻骷髏從側面射：盾牌擋不住，躲");
		assertTrue(Odds.expectedLoss(fist(20, 0), 20, 2, 1, 2, false) > Odds.expectedLoss(fist(20, 0), 20, 2, 1, 0, false),
			"打殭屍時旁邊有骷髏在射：掉更多血");
		assertFalse(Odds.worthFighting(fist(20, 0), 20, 2, 1, 1, false), "空手打殭屍時還有一隻骷髏在射：不打");
	}

	@Test
	void netherHighDamageMobsRaiseExpectedLossAndNormalRetreatLine() {
		Fighter ironGeared = new Fighter(12, 6, 0.625, 15, true, false, true, true);
		Fighter fullIron = new Fighter(20, 6, 0.625, 15, true, false, true, true);

		double zombieLoss = Odds.expectedLoss(ironGeared, 20, 2, java.util.List.of(Odds.meleeThreatOf("zombie")), 0, false);
		double witherLoss = Odds.expectedLoss(ironGeared, 20, 2, java.util.List.of(Odds.meleeThreatOf("wither_skeleton")), 0, false);
		double bruteLoss = Odds.expectedLoss(fullIron, 50, 2, java.util.List.of(Odds.meleeThreatOf("piglin_brute")), 0, false);
		assertTrue(witherLoss > zombieLoss * 4, "凋零骷髏含凋零穿甲傷應遠高於殭屍：" + witherLoss + " vs " + zombieLoss);
		// 12 HP 穿鐵甲對殭屍打得贏，對凋零骷髏應判定不划算而先脫身
		assertTrue(Odds.worthFighting(ironGeared, 20, 2, java.util.List.of(Odds.meleeThreatOf("zombie")), 0, false));
		assertFalse(Odds.worthFighting(ironGeared, 20, 2, java.util.List.of(Odds.meleeThreatOf("wither_skeleton")), 0, false));
		// 滿血鐵甲單挑凋零骷髏仍打得贏；但對豬布林蠻兵不划算
		assertTrue(Odds.worthFighting(fullIron, 20, 2, java.util.List.of(Odds.meleeThreatOf("wither_skeleton")), 0, false));
		assertFalse(Odds.worthFighting(fullIron, 50, 2, java.util.List.of(Odds.meleeThreatOf("piglin_brute")), 0, false),
			"鐵甲滿血對豬布林蠻兵預估損血過高：" + bruteLoss);
		// 撤退線(停手線)改由 Survival.stopHp 算，見 SurvivalTest；拿鐵劍的殭屍照實際的一下算(3 + 5)
		assertEquals(8, Odds.meleeThreatOf("zombie", 8).baseHit(), 1e-9);
		assertEquals(3, Odds.meleeThreatOf("zombie", Double.NaN).baseHit(), 1e-9);
	}

	@Test
	void mobArmorAndPlayerProtectionChangeFightOdds() {
		var plainDiamond = new Fighter(20, 7, 0.625, 20, true, false, true, true,
			Fighter.Difficulty.NORMAL, 8, Survival.BASE_STOP_HP, Survival.Protection.NONE);
		var protDiamond = new Fighter(20, 7, 0.625, 20, true, false, true, true,
			Fighter.Difficulty.NORMAL, 8, Survival.BASE_STOP_HP, new Survival.Protection(16, 0, 0, 0, 0));
		var threats = java.util.List.of(Odds.meleeThreatOf("zombie", 11)); // 拿鋒利附魔武器
		// 玩家穿保護附魔顯著降低預估損血
		double plainLoss = Odds.expectedLoss(plainDiamond, 20, 2, threats, 0, false, 0, 0);
		double protLoss = Odds.expectedLoss(protDiamond, 20, 2, threats, 0, false, 0, 0);
		assertTrue(protLoss < plainLoss * 0.5, "保護 IV×4 應減少 64% 損血：" + protLoss + " vs " + plainLoss);

		// 穿全鑽盔甲的怪需要砍更多刀，預期損血大幅上升
		double unarmoredTargetLoss = Odds.expectedLoss(stoneSword(14, 0, false), 20, 2,
			java.util.List.of(Odds.meleeThreatOf("zombie")), 0, false, 0, 0);
		double armoredTargetLoss = Odds.expectedLoss(stoneSword(14, 0, false), 20, 2,
			java.util.List.of(Odds.meleeThreatOf("zombie")), 0, false, 20, 8);
		assertTrue(armoredTargetLoss > unarmoredTargetLoss * 2.5,
			"全鑽甲目標 TTK 拉長，預估損血應大幅上升：" + armoredTargetLoss + " vs " + unarmoredTargetLoss);
		assertTrue(Odds.worthFighting(stoneSword(14, 0, false), 20, 2,
			java.util.List.of(Odds.meleeThreatOf("zombie")), 0, false, 0, 0));
		assertFalse(Odds.worthFighting(stoneSword(14, 0, false), 20, 2,
			java.util.List.of(Odds.meleeThreatOf("zombie")), 0, false, 20, 8));

		// 對穿甲骷髏拉弓對射：每箭扣甲後需要更多箭，預期掉血上升
		var archer = new Fighter(20, 5, 0.625, 0, false, true, true, true);
		double bowUnarmored = Odds.expectedBowLoss(archer, 20, java.util.List.of(), 1, 0, 0);
		double bowArmored = Odds.expectedBowLoss(archer, 20, java.util.List.of(), 1, 15, 0);
		assertTrue(bowArmored > bowUnarmored * 1.5, "穿鐵甲目標弓箭對射損血應上升：" + bowArmored + " vs " + bowUnarmored);
	}

	@Test
	void ironGolemIsJudgedByOddsLikeRavager() {
		// 鐵傀儡普通難度平均 14.5，跟劫毀獸(12)同級；勝算不算盾牌，滿血鑽石甲自衛時也判定不划算
		Odds.MeleeThreat golem = Odds.meleeThreatOf("iron_golem");
		assertTrue(golem.baseHit() > Odds.meleeThreatOf("ravager").baseHit());
		Fighter diamond = new Fighter(20, 7, 0.625, 20, true, false, true, true);
		assertFalse(Odds.worthFighting(diamond, 100, 2, java.util.List.of(golem), 0, false));
		// 打殘的鐵傀儡就划算了
		assertTrue(Odds.worthFighting(diamond, 7, 2, java.util.List.of(golem), 0, false));
	}
}
