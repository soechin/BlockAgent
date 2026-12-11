package blockagent.core.combat;

import blockagent.core.Survival;
import blockagent.core.combat.Fighter.Difficulty;

import java.util.List;

/** 勝算：打死這個目標要多久、這段時間會掉多少血、打完還在不在停手線以上。純邏輯。 */
public final class Odds {
	private Odds() {
	}

	/** 普通難度的基準：殭屍一擊 3 點(26.3 Zombie 攻擊屬性 3)；骷髏一箭近距離平均 4 點(推導見 {@link Survival#ARROW_HIT})。 */
	private static final double BASE_MELEE_HIT = 3;
	private static final double BASE_RANGED_HIT = Survival.ARROW_HIT;
	/** 跳劈暴擊的傷害倍數。 */
	public static final double CRIT_MULTIPLIER = 1.5;

	/** 衝向遠程怪的速度(格/秒，扣掉牠邊退邊射)。 */
	public static final double APPROACH_SPEED = 4.0;
	/**
	 * 打遠程怪時每一下至少要隔這麼久(秒)：每一下都把牠擊退出攻擊距離，牠又邊退邊射，得重新貼上去
	 * (實測：空手打骷髏 1.1–1.3 秒才打得到一拳)。
	 */
	public static final double RANGED_REENGAGE_SECS = 1.0;

	/** 劍的攻擊距離約 3 格：衝到這裡就打得到。 */
	public static final double MELEE_REACH = 3.0;

	/** 估自己一下打多少時的下限(免得除以零，也不把打不痛的對手算成永遠打不死)。 */
	private static final double MIN_HIT = 0.5;

	/** 自己滿弓一箭的傷害(基礎傷害 2 × 箭速 3 格/tick)，以及平均幾秒射一箭(拉滿 1 秒，加上瞄準與放箭的空檔)。 */
	private static final double OWN_ARROW_HIT = 6.0, SECS_PER_ARROW = 1.25;

	/** 單隻近戰怪在普通難度的基礎單擊傷害，以及額外穿甲傷害(例如凋零骷髏的凋零效果)。 */
	public record MeleeThreat(double baseHit, double armorPiercing) {
	}

	private static final MeleeThreat DEFAULT_MELEE = new MeleeThreat(BASE_MELEE_HIT, 0);

	/**
	 * 依生物短 ID 估算普通難度的近戰威脅。單擊傷害只寫在 {@link Survival#melee}(推導在那裡)，這裡不另抄一份；
	 * 凋零骷髏另加凋零 {@link Survival#WITHER_SKELETON_WITHER}。
	 */
	public static MeleeThreat meleeThreatOf(String entityId) {
		return meleeThreatOf(entityId, Double.NaN);
	}

	/** 同上，但用讀到的實際一下({@link Survival.Foe#meleeHit}：手上的武器、史萊姆大小)；NaN 照表。 */
	public static MeleeThreat meleeThreatOf(String entityId, double meleeHit) {
		double piercing = "wither_skeleton".equals(entityId) ? Survival.WITHER_SKELETON_WITHER : 0;
		return new MeleeThreat(new Survival.Foe(entityId, 0, false, true, meleeHit).hit().armored(), piercing);
	}

	static List<MeleeThreat> meleeList(int count) {
		return count <= 0 ? List.of() : java.util.Collections.nCopies(count, DEFAULT_MELEE);
	}

	/**
	 * 預估打死這個目標會掉多少血：打死要幾秒 × 每秒會被打掉多少(扣掉護甲)。
	 * 打死要幾秒 = ceil(目標血量 / 每下傷害) × 攻擊間隔，遠程怪每下至少隔 {@link #RANGED_REENGAGE_SECS}、再加上衝過去的時間。
	 *
	 * @param meleeNear     6 格內的近戰怪數量(包含目標本身，如果牠是近戰怪)
	 * @param rangedExposed 遠程威脅，以每 2 秒一發的射手為單位，依射速與盾牌角度調整
	 * @param rangedTarget  目標是遠程怪
	 */
	public static double expectedLoss(Fighter me, double targetHp, double distance, int meleeNear, double rangedExposed, boolean rangedTarget) {
		return expectedLoss(me, targetHp, distance, meleeList(meleeNear), rangedExposed, rangedTarget);
	}

	public static double expectedLoss(Fighter me, double targetHp, double distance, List<MeleeThreat> meleeThreats,
		double rangedExposed, boolean rangedTarget) {
		return expectedLoss(me, targetHp, distance, meleeThreats, rangedExposed, rangedTarget, 0, 0);
	}

	/** 同上，另計目標盔甲與韌性對我方單擊傷害的減免。 */
	public static double expectedLoss(Fighter me, double targetHp, double distance, List<MeleeThreat> meleeThreats,
		double rangedExposed, boolean rangedTarget, int targetArmor, double targetToughness) {
		double rawHit = Math.max(MIN_HIT, me.weaponDamage() * (me.critWorthIt() ? CRIT_MULTIPLIER : 1));
		double perHit = Math.max(MIN_HIT, damageAfterArmor(rawHit, Math.max(0, targetArmor), Math.max(0, targetToughness)));
		double interval = rangedTarget ? Math.max(me.attackInterval(), RANGED_REENGAGE_SECS) : me.attackInterval();
		double secs = Math.ceil(Math.max(1, targetHp) / perHit) * interval;
		if (rangedTarget) secs += Math.max(0, distance - MELEE_REACH) / APPROACH_SPEED;
		double flatPiercing = 0;
		if (me.difficulty() != Difficulty.PEACEFUL) {
			for (MeleeThreat m : meleeThreats) flatPiercing = Math.max(flatPiercing, m.armorPiercing());
		}
		return secs * incomingDps(me, meleeThreats, rangedExposed) + flatPiercing;
	}

	/** 滿弓算每箭 6 點，並留一點瞄準、箭飛行及換手的時間。拉弓期間無法用盾。 */
	public static double expectedBowLoss(Fighter me, double targetHp, int meleeNear, double rangedShooters) {
		return expectedBowLoss(me, targetHp, meleeList(meleeNear), rangedShooters);
	}

	public static double expectedBowLoss(Fighter me, double targetHp, List<MeleeThreat> meleeThreats, double rangedShooters) {
		return expectedBowLoss(me, targetHp, meleeThreats, rangedShooters, 0, 0);
	}

	/** 同上，另計目標盔甲與韌性對箭矢傷害的減免。 */
	public static double expectedBowLoss(Fighter me, double targetHp, List<MeleeThreat> meleeThreats, double rangedShooters,
		int targetArmor, double targetToughness) {
		double perArrow = Math.max(MIN_HIT, damageAfterArmor(OWN_ARROW_HIT, Math.max(0, targetArmor), Math.max(0, targetToughness)));
		double secs = Math.ceil(Math.max(1, targetHp) / perArrow) * SECS_PER_ARROW;
		double flatPiercing = 0;
		if (me.difficulty() != Difficulty.PEACEFUL) {
			for (MeleeThreat m : meleeThreats) flatPiercing = Math.max(flatPiercing, m.armorPiercing());
		}
		return secs * incomingDps(me, meleeThreats, rangedShooters) + flatPiercing;
	}

	private static double incomingDps(Fighter me, List<MeleeThreat> meleeThreats, double rangedExposed) {
		// 近戰考慮擊退空檔，每 2 秒算一擊。遠程已按射速、力量附魔和暴露程度換算成相同單位。
		Survival.Protection prot = me.protection() == null ? Survival.Protection.NONE : me.protection();
		double meleeSum = 0;
		for (MeleeThreat m : meleeThreats) {
			double hit = me.difficulty().scaledHit(m.baseHit());
			double afterArmor = damageAfterArmor(hit, me.armor(), me.armorToughness());
			meleeSum += Survival.damageAfterProtection(afterArmor, prot.epf(Survival.DamageKind.MELEE));
		}
		double rangedHit = me.difficulty().scaledHit(BASE_RANGED_HIT);
		double rangedAfterArmor = damageAfterArmor(rangedHit, me.armor(), me.armorToughness());
		double rangedAfterProt = Survival.damageAfterProtection(rangedAfterArmor, prot.epf(Survival.DamageKind.PROJECTILE));
		return (meleeSum + rangedExposed * rangedAfterProt) / 2;
	}

	/**
	 * 扣掉護甲後的傷害；{@link Survival} 也用這一份。26.3 javap CombatRules.getDamageAfterAbsorb：
	 * clamp(護甲 − 傷害 / (2 + 韌性 / 4), 護甲 × 0.2, 20) / 25 的比例被擋掉(武器的破甲附魔另計，怪物武器沒有)。
	 */
	public static double damageAfterArmor(double damage, int armor, double toughness) {
		double effectiveArmor = Math.clamp(armor - damage / (2 + toughness / 4), Math.min(20, armor * 0.2), 20);
		return damage * (1 - effectiveArmor / 25);
	}

	/** 打完要留的血：停手線(ARCHITECTURE §5.1，不分難度；難度只改每一下的傷害)。 */
	private static double fightReserve(Fighter me) {
		return me.stopHp();
	}

	public static boolean worthShooting(Fighter me, double targetHp, int meleeNear, double rangedShooters) {
		return worthShooting(me, targetHp, meleeList(meleeNear), rangedShooters);
	}

	public static boolean worthShooting(Fighter me, double targetHp, List<MeleeThreat> meleeThreats, double rangedShooters) {
		return worthShooting(me, targetHp, meleeThreats, rangedShooters, 0, 0);
	}

	public static boolean worthShooting(Fighter me, double targetHp, List<MeleeThreat> meleeThreats, double rangedShooters,
		int targetArmor, double targetToughness) {
		return me.bow() && meleeThreats.isEmpty()
			&& me.hp() - expectedBowLoss(me, targetHp, meleeThreats, rangedShooters, targetArmor, targetToughness) > fightReserve(me);
	}

	/** 勝算：打完血量還在停手線以上才打。 */
	public static boolean worthFighting(Fighter me, double targetHp, double distance, int meleeNear, double rangedExposed, boolean rangedTarget) {
		return worthFighting(me, targetHp, distance, meleeList(meleeNear), rangedExposed, rangedTarget);
	}

	public static boolean worthFighting(Fighter me, double targetHp, double distance, List<MeleeThreat> meleeThreats,
		double rangedExposed, boolean rangedTarget) {
		return worthFighting(me, targetHp, distance, meleeThreats, rangedExposed, rangedTarget, 0, 0);
	}

	public static boolean worthFighting(Fighter me, double targetHp, double distance, List<MeleeThreat> meleeThreats,
		double rangedExposed, boolean rangedTarget, int targetArmor, double targetToughness) {
		return me.hp() - expectedLoss(me, targetHp, distance, meleeThreats, rangedExposed, rangedTarget, targetArmor, targetToughness)
			> fightReserve(me);
	}

	/**
	 * 判斷近戰威脅當下是否會主動近身攻擊：原版 26.3 {@code Vex$VexChargeAttackGoal} 僅在衝鋒中({@code isCharging})
	 * 觸發傷害，剛召出懸停在外的惱鬼尚未主動攻擊，不應重複計為即時近戰 DPS(仍保留於停手線安全底線)。
	 */
	public static boolean isActiveMeleeThreat(boolean isVex, boolean vexCharging, boolean inMobReach) {
		return !isVex || vexCharging || inMobReach;
	}
}
