package blockagent.core;


import blockagent.core.combat.CombatPolicy;
import blockagent.core.combat.CombatPolicy.Difficulty;
import blockagent.core.Survival.Bleed;
import blockagent.core.Survival.Chaser;
import blockagent.core.Survival.Dot;
import blockagent.core.Survival.Foe;
import blockagent.core.Survival.Food;
import blockagent.core.Survival.Status;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 生存決策(docs/ARCHITECTURE.md §5)。數值推導見 {@link Survival} 的註解。 */
class SurvivalTest {
	/** 全套鐵甲：護甲 15、韌性 0；全套鑽石甲：護甲 20、韌性 8。 */
	private static final int IRON = 15, DIAMOND = 20;
	private static final double IRON_T = 0, DIAMOND_T = 8;
	private static final Difficulty NORMAL = Difficulty.NORMAL, HARD = Difficulty.HARD;

	private static double stop(Difficulty d, int armor, double toughness, List<Foe> foes) {
		return Survival.stopHp(d, armor, toughness, foes, false, List.of());
	}

	private static List<Foe> times(int n, Foe f) {
		return new ArrayList<>(Collections.nCopies(n, f));
	}

	private static List<Foe> join(List<Foe> a, List<Foe> b) {
		List<Foe> out = new ArrayList<>(a);
		out.addAll(b);
		return out;
	}

	private static final Foe ZOMBIE = Foe.melee("zombie", 2);
	private static final Foe SKELETON = Foe.shooter("skeleton", 12);

	/** 照 §5.1 表格的一列：全鐵普通、全鐵困難、全鑽普通、全鑽困難。 */
	private static void row(List<Foe> foes, boolean dragon, double... expected) {
		double[] got = {
			Survival.stopHp(NORMAL, IRON, IRON_T, foes, dragon, List.of()),
			Survival.stopHp(HARD, IRON, IRON_T, foes, dragon, List.of()),
			Survival.stopHp(NORMAL, DIAMOND, DIAMOND_T, foes, dragon, List.of()),
			Survival.stopHp(HARD, DIAMOND, DIAMOND_T, foes, dragon, List.of()),
		};
		for (int i = 0; i < 4; i++) assertEquals(expected[i], got[i], 0.05, "第 " + (i + 1) + " 欄");
	}

	@Test
	void stopHpMatchesTable() {
		row(List.of(ZOMBIE), false, 7.4, 8.2, 6.7, 7.1);
		row(List.of(ZOMBIE, ZOMBIE), false, 8.8, 10.4, 7.4, 8.2);
		row(List.of(ZOMBIE, ZOMBIE, SKELETON), false, 10.7, 13.5, 8.3, 9.8);
		row(List.of(Foe.melee("enderman", 2)), false, 9.8, 12.4, 7.9, 9.2);
		row(List.of(Foe.melee("vindicator", 2)), false, 14, 14, 10.3, 13.7);
		// 打龍：全鐵普通咬 6 = 龍息 6 → 12；全鐵困難咬 10.5 → 上限 14；全鑽普通咬 3 < 龍息 6 → 12；全鑽困難咬 5.25 < 龍息 9 → 上限 14
		row(List.of(), true, 12, 14, 12, 14);
	}

	// ---- 實際遊玩的情況 ----

	@Test
	void nightSurroundedByZombiesAndSkeletons() {
		// 夜裡 3 隻殭屍貼身 + 1 隻骷髏看得到自己，全鐵普通：6 + 1.38 × 2(第三隻殭屍不算)+ 1.92 = 10.68
		List<Foe> three = join(times(3, ZOMBIE), List.of(SKELETON));
		assertEquals(10.68, stop(NORMAL, IRON, IRON_T, three), 0.01);
		// 血 10 時已經該停手吃東西；回來線 16.68
		assertTrue(Survival.resting(false, 10, stop(NORMAL, IRON, IRON_T, three)));
		assertEquals(16.68, Survival.recoverHp(stop(NORMAL, IRON, IRON_T, three)), 0.01);
		// 4 隻殭屍 + 2 隻骷髏：全鐵普通 6 + 1.38 × 2 + 1.92 × 2 = 12.6；全鑽普通 6 + 0.69 × 2 + 0.96 × 2 = 9.3
		List<Foe> four = join(times(4, ZOMBIE), List.of(SKELETON, SKELETON));
		assertEquals(12.6, stop(NORMAL, IRON, IRON_T, four), 0.01);
		assertEquals(9.3, stop(NORMAL, DIAMOND, DIAMOND_T, four), 0.01);
		// 全鐵困難：6 + 2.205 × 2 + 3.12 × 2 = 16.65 → 上限 14；沒穿甲普通：6 + 3 × 2 + 4 × 2 = 20 → 14
		assertEquals(14, stop(HARD, IRON, IRON_T, four), 1e-9);
		assertEquals(14, stop(NORMAL, 0, 0, four), 1e-9);
		// 6.5 格外的殭屍、看不到自己的骷髏不算
		List<Foe> far = List.of(Foe.melee("zombie", 6.5), new Foe("skeleton", 12, true, false));
		assertEquals(6, stop(NORMAL, IRON, IRON_T, far), 1e-9);
	}

	@Test
	void caveSpiderPoison() {
		// 洞穴蜘蛛貼身咬一下 2 點，中毒 I 每 25 tick 扣 1：吃一口 32 tick 最多扣 2
		Dot poison = new Dot(Bleed.POISON, 0);
		assertEquals(2, poison.duringEat(), 1e-9);
		// 全鐵普通：6 + 2 × (1 − 14/25) + 2 = 8.88；全鑽普通：6 + 2 × (1 − 19.5/25) + 2 = 8.44
		assertEquals(8.88, Survival.stopHp(NORMAL, IRON, IRON_T, List.of(Foe.melee("cave_spider", 1.5)), false, List.of(poison)), 0.01);
		assertEquals(8.44, Survival.stopHp(NORMAL, DIAMOND, DIAMOND_T, List.of(Foe.melee("cave_spider", 1.5)), false, List.of(poison)), 0.01);
		// 中毒時先喝蜂蜜瓶解毒，飽著也能喝
		List<Food> inv = List.of(STEAK, HONEY);
		assertEquals(HONEY, Survival.pickFood(inv, 15, 8.88, 20, Set.of(Status.POISONED)));
		// 沒中毒：蜂蜜瓶就是營養 6 的一般食物，牛排 8 比較高
		assertEquals(STEAK, Survival.pickFood(inv, 15, 8.88, 15, Set.of()));
	}

	@Test
	void dotsDuringOneBite() {
		// 吃一口 32 tick：凋零 I 每 40 tick → 1；凋零 II 每 20 → 2；中毒 II 每 12 → 3
		assertEquals(1, new Dot(Bleed.WITHER, 0).duringEat(), 1e-9);
		assertEquals(2, new Dot(Bleed.WITHER, 1).duringEat(), 1e-9);
		assertEquals(3, new Dot(Bleed.POISON, 1).duringEat(), 1e-9);
		// 著火每 20 tick 扣 1 → 2；溺水每 20 tick 扣 2 → 4；凍傷每 40 → 1；餓每 80 → 1
		assertEquals(2, new Dot(Bleed.ON_FIRE, 0).duringEat(), 1e-9);
		assertEquals(4, new Dot(Bleed.DROWNING, 0).duringEat(), 1e-9);
		assertEquals(1, new Dot(Bleed.FREEZING, 0).duringEat(), 1e-9);
		assertEquals(1, new Dot(Bleed.STARVING, 0).duringEat(), 1e-9);
		// 著火 + 凋零骷髏貼身(全鐵普通 8 × (1 − 11/25) = 4.48)+ 身上凋零 1：6 + 4.48 + 2 + 1 = 13.48
		double s = Survival.stopHp(NORMAL, IRON, IRON_T, List.of(Foe.melee("wither_skeleton", 2)), false,
			List.of(new Dot(Bleed.ON_FIRE, 0), new Dot(Bleed.WITHER, 0)));
		assertEquals(13.48, s, 0.01);
	}

	@Test
	void creeperIsNotCountedInStopLine() {
		// 苦力怕照 Hazards 的爆炸範圍躲，不算進停手線
		assertEquals(6, stop(NORMAL, IRON, IRON_T, List.of(Foe.melee("creeper", 1))), 1e-9);
	}

	// ---- 怪物傷害表 ----

	@Test
	void meleeTable() {
		assertEquals(2, Survival.melee("spider").armored(), 1e-9);
		assertEquals(1, Survival.melee("silverfish").armored(), 1e-9);
		assertEquals(4, Survival.melee("slime").armored(), 1e-9);
		assertEquals(6, Survival.melee("magma_cube").armored(), 1e-9);
		assertEquals(9, Survival.melee("vex").armored(), 1e-9);
		assertEquals(5.5, Survival.melee("hoglin").armored(), 1e-9);
		assertEquals(14.5, Survival.melee("iron_golem").armored(), 1e-9);
		assertEquals(3, Survival.melee("unknown_mob").armored(), 1e-9);
		// 全鐵普通：史萊姆 6 + 4 × (1 − 13/25) = 7.92；岩漿怪 6 + 6 × (1 − 12/25) = 9.12；全鑽普通惱鬼 6 + 9 × (1 − 17.75/25) = 8.61
		assertEquals(7.92, stop(NORMAL, IRON, IRON_T, List.of(Foe.melee("slime", 2))), 0.01);
		assertEquals(9.12, stop(NORMAL, IRON, IRON_T, List.of(Foe.melee("magma_cube", 2))), 0.01);
		assertEquals(8.61, stop(NORMAL, DIAMOND, DIAMOND_T, List.of(Foe.melee("vex", 2))), 0.01);
		// 伏守者一下 30 → 上限 14
		assertEquals(14, stop(NORMAL, DIAMOND, DIAMOND_T, List.of(Foe.melee("warden", 3))), 1e-9);
		// CombatPolicy 用同一份表
		assertEquals(2, CombatPolicy.meleeThreatOf("spider").baseHit(), 1e-9);
		assertEquals(5, CombatPolicy.meleeThreatOf("wither_skeleton").armorPiercing(), 1e-9);
	}

	@Test
	void rangedTable() {
		// 女巫傷害藥水、喚魔者尖牙 6 點不扣護甲：全鑽普通也是 6 + 6 = 12
		assertEquals(12, stop(NORMAL, DIAMOND, DIAMOND_T, List.of(Foe.shooter("witch", 5))), 1e-9);
		assertEquals(14, stop(NORMAL, DIAMOND, DIAMOND_T, List.of(Foe.shooter("witch", 5), Foe.shooter("evoker", 8))), 1e-9);
		// 守衛者：全鐵普通魔法 1 + 攻擊 6 扣甲 3.12 → 10.12；全鑽困難魔法 (1 + 2) × 1.5 = 4.5 + 攻擊 9 扣甲 2.61 → 13.11
		assertEquals(10.12, stop(NORMAL, IRON, IRON_T, List.of(Foe.shooter("guardian", 8))), 0.01);
		assertEquals(13.11, stop(HARD, DIAMOND, DIAMOND_T, List.of(Foe.shooter("guardian", 8))), 0.01);
		// 溺屍丟三叉戟 8、地獄幽靈火球 6 + 爆炸 15 = 21
		assertEquals(8, Survival.ranged("drowned", NORMAL).armored(), 1e-9);
		assertEquals(21, Survival.ranged("ghast", NORMAL).armored(), 1e-9);
		assertEquals(4, Survival.ranged("pillager", NORMAL).armored(), 1e-9);
		// 射手最多算最痛的兩發：女巫 6 + 骷髏 1.92 + 骷髏(不算)；全鐵普通 6 + 6 + 1.92 = 13.92
		assertEquals(13.92, stop(NORMAL, IRON, IRON_T, List.of(SKELETON, Foe.shooter("witch", 5), SKELETON)), 0.01);
	}

	@Test
	void actualWeaponAndCubeSize() {
		// 殭屍拿鐵劍(+5)：3 + 5 = 8；全鐵普通 6 + 8 × (1 − 11/25) = 10.48
		Foe swordZombie = new Foe("zombie", 2, false, true, Survival.armedBase("zombie") + 5);
		assertEquals(10.48, stop(NORMAL, IRON, IRON_T, List.of(swordZombie)), 0.01);
		// 衛道士沒拿斧頭：5；豬布林拿弩近身時沒有劍：5
		assertEquals(5, Survival.armedBase("vindicator"), 1e-9);
		assertEquals(5, Survival.armedBase("piglin"), 1e-9);
		assertEquals(4, Survival.armedBase("wither_skeleton"), 1e-9);
		assertEquals(2, Survival.armedBase("skeleton"), 1e-9);
		assertTrue(Double.isNaN(Survival.armedBase("enderman")));
		// 史萊姆大小 4 / 2 / 1：4、2、0；岩漿怪 6、4、3
		assertEquals(4, Survival.cubeHit("slime", 4), 1e-9);
		assertEquals(2, Survival.cubeHit("slime", 2), 1e-9);
		assertEquals(0, Survival.cubeHit("slime", 1), 1e-9);
		assertEquals(6, Survival.cubeHit("magma_cube", 4), 1e-9);
		assertEquals(3, Survival.cubeHit("magma_cube", 1), 1e-9);
		// 小史萊姆不傷人：停手線維持 6
		assertEquals(6, stop(NORMAL, IRON, IRON_T, List.of(new Foe("slime", 1, false, true, 0))), 1e-9);
		// 沒讀到實際值(NaN)照表
		assertEquals(Survival.melee("zombie"), Foe.melee("zombie", 2).hit());
	}

	@Test
	void meleeCountsWithinSixBlocks() {
		assertEquals(6.69, stop(NORMAL, DIAMOND, DIAMOND_T, List.of(Foe.melee("zombie", 6.0))), 0.01);
		assertEquals(6, stop(NORMAL, DIAMOND, DIAMOND_T, List.of(Foe.melee("zombie", 6.1))), 1e-9);
	}

	@Test
	void dragonIsOneMeleeThreat() {
		// 全鑽普通：龍(龍息 6)+ 衛道士 4.29，殭屍擠掉 → 16.29，上限 14
		assertEquals(14, Survival.stopHp(NORMAL, DIAMOND, DIAMOND_T, List.of(ZOMBIE, Foe.melee("vindicator", 2)), true, List.of()), 1e-9);
		// 全鑽普通：龍 6 + 終界使者 1.89 = 13.89
		assertEquals(13.89, Survival.stopHp(NORMAL, DIAMOND, DIAMOND_T, List.of(Foe.melee("enderman", 2), ZOMBIE), true, List.of()), 0.01);
		// 簡單難度沒穿甲：咬 min(10 ÷ 2 + 1, 10) = 6，龍息 min(6 ÷ 2 + 1, 6) = 4 → 取咬 6
		assertEquals(12, Survival.stopHp(Difficulty.EASY, 0, 0, List.of(), true, List.of()), 1e-9);
		// 和平：都是 0
		assertEquals(6, Survival.stopHp(Difficulty.PEACEFUL, 0, 0, List.of(), true, List.of()), 1e-9);
	}

	@Test
	void r45DiamondNormalOneEnderman() {
		double stop = stop(NORMAL, DIAMOND, DIAMOND_T, List.of(Foe.melee("enderman", 2)));
		assertEquals(7.9, stop, 0.05);
		assertEquals(13.9, Survival.recoverHp(stop), 0.05);
		assertTrue(Survival.resting(false, 7, stop));
	}

	@Test
	void restingHysteresis() {
		double stop = 7.9;
		assertTrue(Survival.resting(false, 7.9, stop));
		assertFalse(Survival.resting(false, 8, stop));
		assertTrue(Survival.resting(true, 13.8, stop));
		assertFalse(Survival.resting(true, 13.9, stop));
		assertEquals(20, Survival.recoverHp(14), 1e-9);
	}

	// ---- 逃或打 ----

	@Test
	void cannotOutrun() {
		// 衝刺每 tick 0.2806，90% = 0.2525
		assertEquals(0.2806, Survival.SPRINT_SPEED, 1e-4);
		assertEquals(0.2159, Survival.WALK_SPEED, 1e-4);
		assertTrue(Survival.cannotOutrun(List.of(new Chaser(8.0, 0.2526, false)), true));
		assertFalse(Survival.cannotOutrun(List.of(new Chaser(8.0, 0.25, false)), true));
		// 8.1 格外不看
		assertFalse(Survival.cannotOutrun(List.of(new Chaser(8.1, 0.3, false)), true));
		// 終界使者會瞬移：跑不掉
		assertTrue(Survival.cannotOutrun(List.of(new Chaser(5, 0.2, true)), true));
		assertFalse(Survival.cannotOutrun(List.of(new Chaser(8.1, 0, true)), true));
		assertFalse(Survival.cannotOutrun(List.of(), true));
	}

	@Test
	void hungryCannotSprint() {
		// 飢餓 ≤ 6 不能衝刺，門檻降到走路的 90% = 0.1943：0.2 格/tick 的怪本來跑得掉，餓了就跑不掉
		assertFalse(Survival.canSprint(6));
		assertTrue(Survival.canSprint(7));
		assertFalse(Survival.cannotOutrun(List.of(new Chaser(4, 0.2, false)), Survival.canSprint(7)));
		assertTrue(Survival.cannotOutrun(List.of(new Chaser(4, 0.2, false)), Survival.canSprint(6)));
		assertFalse(Survival.cannotOutrun(List.of(new Chaser(4, 0.19, false)), false));
	}

	// ---- 吃什麼 ----

	private static final Food STEAK = new Food("cooked_beef", 8);
	private static final Food BREAD = new Food("bread", 5);
	private static final Food APPLE = new Food("golden_apple", 4);
	private static final Food ENCHANTED = new Food("enchanted_golden_apple", 4);
	private static final Food FLESH = new Food("rotten_flesh", 4);
	private static final Food SPIDER_EYE = new Food("spider_eye", 2);
	private static final Food CHORUS = new Food("chorus_fruit", 4);
	private static final Food HONEY = new Food("honey_bottle", 6);
	private static final Food MILK = new Food("milk_bucket", 0);
	private static final Set<Status> NONE = Set.of(), REGEN = Set.of(Status.REGENERATING);

	@Test
	void goldenAppleWhenAtStopLineAndNotRegenerating() {
		List<Food> inv = List.of(STEAK, APPLE, ENCHANTED);
		assertEquals(ENCHANTED, Survival.pickFood(inv, 7, 7.9, 20, NONE));
		assertEquals(APPLE, Survival.pickFood(List.of(STEAK, APPLE), 7.9, 7.9, 20, NONE));
		assertEquals(STEAK, Survival.pickFood(inv, 7, 7.9, 15, REGEN));
		assertEquals(STEAK, Survival.pickFood(inv, 8, 7.9, 15, NONE));
		assertEquals(STEAK, Survival.pickFood(List.of(BREAD, STEAK), 5, 7.9, 15, NONE));
	}

	@Test
	void milkForWitherAtStopLine() {
		List<Food> inv = List.of(STEAK, MILK);
		Set<Status> withered = Set.of(Status.WITHERED);
		// 凋零中、血到停手線、沒金蘋果：喝牛奶(飽著也能喝)
		assertEquals(MILK, Survival.pickFood(inv, 7, 9, 20, withered));
		// 有金蘋果先吃金蘋果
		assertEquals(APPLE, Survival.pickFood(List.of(MILK, APPLE), 7, 9, 20, withered));
		// 在回血就不喝(會把回血清掉)；血還在停手線上也不喝
		assertEquals(STEAK, Survival.pickFood(inv, 7, 9, 15, Set.of(Status.WITHERED, Status.REGENERATING)));
		assertEquals(STEAK, Survival.pickFood(inv, 12, 9, 15, withered));
		// 牛奶不算一般食物
		assertNull(Survival.pickFood(List.of(MILK), 20, 6, 10, NONE));
	}

	@Test
	void normalFoodNeedsHungerBelowTwenty() {
		assertNull(Survival.pickFood(List.of(STEAK), 20, 6, 20, NONE));
		assertEquals(STEAK, Survival.pickFood(List.of(BREAD, STEAK), 20, 6, 19, NONE));
		Food porkchop = new Food("cooked_porkchop", 8);
		assertEquals(porkchop, Survival.pickFood(List.of(porkchop, STEAK), 20, 6, 10, NONE));
		assertNull(Survival.pickFood(List.of(APPLE), 5, 6, 20, REGEN));
		// 金蘋果不算一般食物
		assertNull(Survival.pickFood(List.of(APPLE, ENCHANTED), 20, 6, 10, NONE));
		assertEquals(BREAD, Survival.pickFood(List.of(APPLE, BREAD), 20, 6, 10, NONE));
		assertNull(Survival.pickFood(List.of(APPLE), 5, 6, 10, REGEN));
	}

	@Test
	void badFoodOnlyRottenFleshWhenStarving() {
		List<Food> bad = List.of(FLESH, SPIDER_EYE, CHORUS);
		assertNull(Survival.pickFood(bad, 20, 6, 7, NONE));
		assertEquals(FLESH, Survival.pickFood(bad, 20, 6, 6, NONE));
		assertNull(Survival.pickFood(List.of(SPIDER_EYE, CHORUS), 20, 6, 0, NONE));
		assertEquals(BREAD, Survival.pickFood(List.of(FLESH, BREAD), 20, 6, 3, NONE));
		for (String id : List.of("rotten_flesh", "spider_eye", "poisonous_potato", "pufferfish", "chorus_fruit", "suspicious_stew")) {
			assertTrue(Survival.BAD_FOOD.contains(id), id);
		}
		// 生雞肉只扣飢餓度，照一般食物
		Food chicken = new Food("chicken", 2);
		assertEquals(chicken, Survival.pickFood(List.of(chicken), 20, 6, 10, NONE));
	}

	// ---- R49：保護附魔、怪的鋒利與附魔弓、盾牌/圖騰 A 方案、緩速與窒息 ----

	@Test
	void protectionEpfAndCapsAndSonicBypass() {
		var prot4All = new Survival.Protection(16, 0, 0, 0, 0);
		assertEquals(16, prot4All.epf(Survival.DamageKind.MELEE));
		assertEquals(0, prot4All.epf(Survival.DamageKind.SONIC), "音爆繞過保護附魔");
		// 保護 IV × 4 + 摔落保護 IV：16 + 12 = 28 → 上限 20(減傷 80%)
		var protWithFall = new Survival.Protection(16, 4, 4, 4, 4);
		assertEquals(20, protWithFall.epf(Survival.DamageKind.FALL));
		assertEquals(20, protWithFall.epf(Survival.DamageKind.FIRE));
		assertEquals(20, protWithFall.epf(Survival.DamageKind.EXPLOSION));
		assertEquals(20, protWithFall.epf(Survival.DamageKind.PROJECTILE));
		assertEquals(2.0, Survival.damageAfterProtection(10.0, 20), 1e-9);
		// 烈焰火球同時吃抗火與防彈射物
		var fireAndProj = new Survival.Protection(0, 2, 0, 2, 0);
		assertEquals(8, fireAndProj.epf(Survival.DamageKind.FIREBALL));
		// 伏守者音爆：穿滿保護依然 10 點不減傷 → 停手線直接到 14
		assertEquals(10.0, Survival.taken(NORMAL, Survival.ranged("warden", NORMAL), DIAMOND, DIAMOND_T, prot4All, Survival.DamageKind.SONIC), 1e-9);
		assertEquals(14.0, Survival.stopHp(NORMAL, DIAMOND, DIAMOND_T, prot4All, List.of(Foe.shooter("warden", 10)), false, List.of(), false, 0), 1e-9);
		// 全保護 IV 讓一般殭屍停手線明顯下降
		double plain = Survival.stopHp(NORMAL, DIAMOND, DIAMOND_T, Survival.Protection.NONE, List.of(ZOMBIE, ZOMBIE), false, List.of(), false, 0);
		double protectedStop = Survival.stopHp(NORMAL, DIAMOND, DIAMOND_T, prot4All, List.of(ZOMBIE, ZOMBIE), false, List.of(), false, 0);
		assertTrue(protectedStop < plain, "保護附魔應降低停手線：" + protectedStop + " vs " + plain);
	}

	@Test
	void mobSharpnessAndEnchantedBowAndFlame() {
		assertEquals(0.0, Survival.sharpnessBonus(0), 1e-9);
		assertEquals(1.0, Survival.sharpnessBonus(1), 1e-9);
		assertEquals(3.0, Survival.sharpnessBonus(5), 1e-9);
		// 附魔弓力量 I–V：6, 6, 7, 8, 9
		assertEquals(4.0, Survival.bowHit(0), 1e-9);
		assertEquals(6.0, Survival.bowHit(1), 1e-9);
		assertEquals(6.0, Survival.bowHit(2), 1e-9);
		assertEquals(7.0, Survival.bowHit(3), 1e-9);
		assertEquals(8.0, Survival.bowHit(4), 1e-9);
		assertEquals(9.0, Survival.bowHit(5), 1e-9);
		// 力量 V + 火焰弓骷髏推高停手線
		double plainSkel = stop(NORMAL, IRON, IRON_T, List.of(SKELETON));
		double powerFlameSkel = Survival.stopHp(NORMAL, IRON, IRON_T, Survival.Protection.NONE,
			List.of(Foe.shooter("skeleton", 12, true, 5, true, true)), false, List.of(), false, 0);
		assertTrue(powerFlameSkel > plainSkel + 3.0, "力量 V + 火焰應大幅提高停手線：" + powerFlameSkel + " vs " + plainSkel);
	}

	@Test
	void shieldOptionAOnlyDiscountsBlockableRangedAndTotemDoesNotLowerStopHp() {
		Foe skel = Foe.shooter("skeleton", 12, true, 0, false, true);
		Foe witch = Foe.shooter("witch", 8, true, 0, false, false);
		// 單一骷髏：盾牌可安全格擋 → 遠程傷害打五折
		double noShield = Survival.stopHp(NORMAL, IRON, IRON_T, Survival.Protection.NONE, List.of(skel), false, List.of(), false, 0);
		double withShield = Survival.stopHp(NORMAL, IRON, IRON_T, Survival.Protection.NONE, List.of(skel), false, List.of(), true, 0);
		assertEquals(6.0 + (noShield - 6.0) * Survival.SHIELD_DISCOUNT, withShield, 1e-9);
		// 女巫藥水不可盾擋：盾牌不折減
		double witchNoShield = Survival.stopHp(NORMAL, IRON, IRON_T, Survival.Protection.NONE, List.of(witch), false, List.of(), false, 0);
		double witchWithShield = Survival.stopHp(NORMAL, IRON, IRON_T, Survival.Protection.NONE, List.of(witch), false, List.of(), true, 0);
		assertEquals(witchNoShield, witchWithShield, 1e-9);
		// 近戰殭屍：盾牌不折減
		double meleeNoShield = Survival.stopHp(NORMAL, IRON, IRON_T, Survival.Protection.NONE, List.of(ZOMBIE), false, List.of(), false, 0);
		double meleeWithShield = Survival.stopHp(NORMAL, IRON, IRON_T, Survival.Protection.NONE, List.of(ZOMBIE), false, List.of(), true, 0);
		assertEquals(meleeNoShield, meleeWithShield, 1e-9);
	}

	@Test
	void suffocationSlownessAndLevitationFall() {
		// 窒息：每 10 tick 扣 1，吃一口 32 tick 扣 ceil(32/10) = 4
		assertEquals(4.0, new Dot(Bleed.SUFFOCATING, 0).duringEat(), 1e-9);
		assertEquals(10.0, Survival.stopHp(NORMAL, DIAMOND, DIAMOND_T, List.of(), false, List.of(new Dot(Bleed.SUFFOCATING, 0))), 1e-9);
		// 緩速 I (−15%)、II (−30%)、IV (−60%)：原本跑得掉的殭屍(0.117)在緩速 IV 下跑不掉
		assertEquals(0.85, Survival.slownessFactor(0), 1e-9);
		assertEquals(0.40, Survival.slownessFactor(3), 1e-9);
		assertEquals(0.0, Survival.slownessFactor(6), 1e-9);
		Chaser zombie = new Chaser(4, 0.117, false);
		assertFalse(Survival.cannotOutrun(List.of(zombie), true, Survival.slownessFactor(0)));
		assertTrue(Survival.cannotOutrun(List.of(zombie), true, Survival.slownessFactor(3)));
		// 飄浮摔落預期傷害直接計入停手線(並受上限 14 限制)
		assertEquals(12.0, Survival.stopHp(NORMAL, DIAMOND, DIAMOND_T, Survival.Protection.NONE, List.of(), false, List.of(), false, 6.0), 1e-9);
		assertEquals(14.0, Survival.stopHp(NORMAL, DIAMOND, DIAMOND_T, Survival.Protection.NONE, List.of(), false, List.of(), false, 15.0), 1e-9);
	}

	@Test
	void cannotOutrunIndexPicksClosestUnoutrunnableChaser() {
		Chaser slow = new Chaser(2, 0.117, false);
		Chaser farFast = new Chaser(7, 0.27, false);
		Chaser closeFast = new Chaser(3.5, 0.27, false);
		assertEquals(-1, Survival.cannotOutrunIndex(List.of(slow), true, 1.0));
		assertEquals(2, Survival.cannotOutrunIndex(List.of(slow, farFast, closeFast), true, 1.0));
		assertEquals(1, Survival.cannotOutrunIndex(List.of(slow, new Chaser(6, 0.198, true)), true, 1.0));
	}
}
