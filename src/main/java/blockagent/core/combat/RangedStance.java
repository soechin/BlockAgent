package blockagent.core.combat;

import java.util.List;

/** 遠程怪怎麼打；{@link #of} 照勝算、距離與走不走得近決定。 */
public enum RangedStance {
	/** 用弓對射。 */
	SHOOT,
	/** 牠拉弓或箭飛來時舉盾擋，兩輪射擊之間往前衝。 */
	GUARD_ADVANCE,
	/** 沒有盾，直接衝過去。 */
	CHARGE,
	/**
	 * 打得贏但一直走不近(牠邊退邊射)：躲到掩體後埋伏，牠看不到人會繞過來找，走進攻擊距離就砍。
	 * 跟 COVER 不同，這不是脫身：預估不會掉血、只是走不近時不該跑掉。
	 */
	AMBUSH,
	/** 打不贏：躲到看不到牠的地方(箭飛來照樣舉盾)。 */
	COVER;

	/** 這個距離外先用弓(走過去要一秒半以上)；走不近時近一點也用弓；武器傷害在這以下(空手)也用弓。 */
	private static final double PREFER_BOW_RANGE = 8, STALLED_BOW_RANGE = 5, BARE_HAND_DAMAGE = 1;

	/**
	 * 遠程怪怎麼打。
	 *
	 * @param stalled 一直走不近(3 秒沒有更接近，砍中或擋箭時重算)
	 */
	public static RangedStance of(Fighter me, double distance, boolean los, boolean stalled, double targetHp, int meleeNear,
		int rangedExposed) {
		return of(me, distance, los, stalled, targetHp, meleeNear, rangedExposed, Math.max(1, rangedExposed));
	}

	public static RangedStance of(Fighter me, double distance, boolean clearShot, boolean stalled, double targetHp,
		int meleeNear, double rangedExposed, double rangedShooters) {
		return of(me, distance, clearShot, stalled, targetHp, Odds.meleeList(meleeNear), rangedExposed, rangedShooters);
	}

	public static RangedStance of(Fighter me, double distance, boolean clearShot, boolean stalled, double targetHp,
		List<Odds.MeleeThreat> meleeThreats, double rangedExposed, double rangedShooters) {
		return of(me, distance, clearShot, stalled, targetHp, meleeThreats, rangedExposed, rangedShooters, 0, 0);
	}

	public static RangedStance of(Fighter me, double distance, boolean clearShot, boolean stalled, double targetHp,
		List<Odds.MeleeThreat> meleeThreats, double rangedExposed, double rangedShooters, int targetArmor, double targetToughness) {
		boolean preferRange = distance > PREFER_BOW_RANGE || (distance > STALLED_BOW_RANGE && (stalled || me.weaponDamage() <= BARE_HAND_DAMAGE));
		if (clearShot && preferRange && Odds.worthShooting(me, targetHp, meleeThreats, rangedShooters, targetArmor, targetToughness)) {
			return SHOOT;
		}
		if (Odds.worthFighting(me, targetHp, distance, meleeThreats, rangedExposed, true, targetArmor, targetToughness)) {
			if (stalled) return AMBUSH;
			return me.shield() ? GUARD_ADVANCE : CHARGE;
		}
		return COVER;
	}
}
