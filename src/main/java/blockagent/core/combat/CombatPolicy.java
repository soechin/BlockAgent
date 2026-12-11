package blockagent.core.combat;

import blockagent.core.Survival;
import java.util.ArrayList;
import java.util.List;

/**
 * 戰鬥與反射的純邏輯決策(無 Minecraft 依賴，可直接由 JUnit 測試)。
 */
public final class CombatPolicy {
	private CombatPolicy() {
	}

	// ---- 可調常數(docs/SPEC.md S9.1b；試玩的 fight_summary 指出問題時只改這裡) ----

	/** 普通難度的基準：殭屍一擊 3 點(26.3 Zombie 攻擊屬性 3)；骷髏一箭近距離平均 4 點(推導見 {@link Survival#ARROW_HIT})。 */
	private static final double BASE_MELEE_HIT = 3;
	private static final double BASE_RANGED_HIT = Survival.ARROW_HIT;
	/** 跳劈暴擊的傷害倍數。 */
	public static final double CRIT_MULTIPLIER = 1.5;
	/** 攻擊間隔短於這個(秒)時不跳劈：跳一次的時間比冷卻還長(空手 0.25 秒)，反而打得慢。 */
	public static final double CRIT_MIN_INTERVAL = 0.5;
	/** 衝向遠程怪的速度(格/秒，扣掉牠邊退邊射)。 */
	public static final double APPROACH_SPEED = 4.0;
	/**
	 * 打遠程怪時每一下至少要隔這麼久(秒)：每一下都把牠擊退出攻擊距離，牠又邊退邊射，得重新貼上去
	 * (2026-11-26 遊戲測試：空手打骷髏實際 1.1–1.3 秒才一拳，不是 0.25 秒)。
	 */
	public static final double RANGED_REENGAGE_SECS = 1.0;
	/** 盾牌只擋正面：跟面對的方向差超過這個角度(cos 值)的射手擋不到。 */
	public static final double SHIELD_FRONT_COS = 0.0;
	/** 埋伏等遠程怪繞過來時，看不到目標最多等幾 tick(比一般戰鬥的 60 tick 長，免得牠還沒繞過來就收手)。 */
	public static final int AMBUSH_LOST_SIGHT_TICKS = 200;
	/** 尋路時要繞開遠程怪多遠(射程外)、近戰怪多遠。 */
	public static final int AVOID_RANGED_RADIUS = 16;
	public static final int AVOID_MELEE_RADIUS = 8;
	/** 尋路經過怪物附近的成本倍數：繞半圈(約 1.6 倍路程)也比穿過去便宜。 */
	public static final double AVOID_COEFFICIENT = 4.0;
	/** 脫身時記住的怪物位置要避開多久(tick)。 */
	public static final int DANGER_MEMORY_TICKS = 60 * 20;
	/** 劍的攻擊距離約 3 格：衝到這裡就打得到。 */
	public static final double MELEE_REACH = 3.0;
	/** 箭的速度大約 1.6 格/tick。 */
	public static final double ARROW_SPEED = 1.6;

	public enum ThreatKind {
		/** 苦力怕：打一下就退，膨脹就跑。 */
		EXPLODER("exploder"),
		/** 會從遠處攻擊：衝過去近戰、拉弓時舉盾，走不近就對射或躲起來。 */
		RANGED("ranged"),
		/** 走過來咬人的：走近、冷卻滿才打。 */
		MELEE("melee"),
		/** 不惹牠就不會攻擊：牠沒生氣、也沒打過自己就不動手。 */
		NEUTRAL("neutral"),
		/** 打不過、打不死或不該打：往遠處跑。 */
		AVOID("avoid");

		public final String label;

		ThreatKind(String label) {
			this.label = label;
		}
	}

	/** 多等一刀的窗口越短，讓怪先貼身接受的代價就越高。 */
	public static double meleeArrivalCost(int arrival, int need) {
		double early = Math.max(0.0, (double) need - arrival);
		return early * early;
	}

	/** 夾擊的代價(站位實測調校值)：超出安全扇面每 10 度 6 分；兩隻怪到達的間隔短於一刀時，每重疊一 tick 2 分。 */
	private static final double FLANK_DEGREES_PER_STEP = 10, FLANK_STEP_COST = 6, FLANK_OVERLAP_COST = 2;

	/** 第二隻怪還要這麼久以上才到，就等下一輪站位再算。 */
	private static final int FLANK_LOOKAHEAD = 40;

	/** 角度超出安全扇面或兩隻怪到達太接近時，兩側夾擊更危險。 */
	public static double flankingCost(double arc, double safeArc, int first, int second, int attackTicks) {
		double cost = Math.max(0, arc - safeArc) / FLANK_DEGREES_PER_STEP * FLANK_STEP_COST;
		if (second < FLANK_LOOKAHEAD && second - first < attackTicks) cost += (attackTicks - (second - first)) * FLANK_OVERLAP_COST;
		return cost;
	}

	public enum Difficulty {
		PEACEFUL, EASY, NORMAL, HARD;

		public double scaledHit(double damage) {
			return switch (this) {
				case PEACEFUL -> 0;
				case EASY -> Math.min(damage / 2 + 1, damage);
				case NORMAL -> damage;
				case HARD -> damage * 1.5;
			};
		}

		/** 相對於普通模式每 40 tick 射一箭的頻率。 */
		public double skeletonRate() {
			return this == HARD ? 2 : 1;
		}
	}

	/**
	 * 自己的戰力：血量、最佳近戰武器的傷害和攻擊間隔(秒)、護甲值、有沒有盾牌、弓箭、可吃的食物，
	 * 以及這一場能不能跳劈(不在水裡、不在梯子上)、保護附魔。
	 * stopHp 是現在的停手線({@link Survival#stopHp}，呼叫端照周圍的怪算好)：勝算以「打完還在這條線以上」為準。
	 */
	public record Fighter(float hp, double weaponDamage, double attackInterval, int armor, boolean shield, boolean bow,
		boolean food, boolean canCrit, Difficulty difficulty, double armorToughness, double stopHp, Survival.Protection protection) {
		public Fighter(float hp, double weaponDamage, double attackInterval, int armor, boolean shield, boolean bow,
			boolean food, boolean canCrit) {
			this(hp, weaponDamage, attackInterval, armor, shield, bow, food, canCrit, Difficulty.NORMAL, 0, Survival.BASE_STOP_HP, Survival.Protection.NONE);
		}

		/** 停手線用沒有怪時的底線 6。 */
		public Fighter(float hp, double weaponDamage, double attackInterval, int armor, boolean shield, boolean bow,
			boolean food, boolean canCrit, Difficulty difficulty, double armorToughness) {
			this(hp, weaponDamage, attackInterval, armor, shield, bow, food, canCrit, difficulty, armorToughness, Survival.BASE_STOP_HP, Survival.Protection.NONE);
		}

		public Fighter(float hp, double weaponDamage, double attackInterval, int armor, boolean shield, boolean bow,
			boolean food, boolean canCrit, Difficulty difficulty, double armorToughness, double stopHp) {
			this(hp, weaponDamage, attackInterval, armor, shield, bow, food, canCrit, difficulty, armorToughness, stopHp, Survival.Protection.NONE);
		}

		public Fighter withBow(boolean bow) {
			return new Fighter(hp, weaponDamage, attackInterval, armor, shield, bow, food, canCrit, difficulty, armorToughness, stopHp, protection);
		}

		public boolean hard() {
			return difficulty == Difficulty.HARD;
		}

		/** 跳劈划不划算：攻擊間隔夠長(劍、斧)才划算。 */
		public boolean critWorthIt() {
			return canCrit && attackInterval >= CRIT_MIN_INTERVAL;
		}
	}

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

	private static List<MeleeThreat> meleeList(int count) {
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

	/** 攻擊冷卻回到這個比例才出手：原版冷卻比例超過 0.9 才算蓄滿，能暴擊與橫掃(javap 26.3 {@code Player.attack} 的 0.9F)。 */
	public static final float READY_SWING = 0.9f;

	/** 冷卻回到這個比例就起跳：跳劈滯空 {@link Busy#CRIT_AIR} tick，劍(冷卻 12.5 tick)剩下的四成是 5 tick，落下時已經回滿。 */
	public static final float JUMP_SWING = 0.6f;

	/** 弓拉到這麼多 tick 的箭值得放完、不取消重拉：滿弓 20 tick 的七成，箭速約滿弓的六成。 */
	public static final int WORTH_RELEASING_DRAW = 14;

	/** 追喚魔者直接衝過去的最遠距離與高低差(實測調校值)：直線衝刺不看地形，再遠或不同高就照一般尋路走。 */
	private static final double EVOKER_RUSH_RANGE = 14.0, EVOKER_RUSH_MAX_DY = 1.0;

	/** 骷髏放箭後盾牌至少舉這麼久，以及箭的飛行時間外再留的餘裕(放箭到箭出現在客戶端的延遲)。 */
	private static final int ARROW_HOLD_MIN = 8, ARROW_HOLD_SLACK = 4;

	/** 裝備門檻(對應常見的裝備階段)：木劍傷害 4、石劍 5；護甲值 5 約半套皮甲，15 是全套鐵甲。 */
	private static final double WEAK_WEAPON = 4, DECENT_WEAPON = 5;
	private static final int WEAK_ARMOR = 5, STRONG_ARMOR = 15;

	/** 附近的威脅到這個數量算被圍(實測調校值)：兩隻還能擋一隻、打一隻，三隻就顧不過來。 */
	private static final int CROWD = 3;

	/** 估自己一下打多少時的下限(免得除以零，也不把打不痛的對手算成永遠打不死)。 */
	private static final double MIN_HIT = 0.5;

	/** 自己滿弓一箭的傷害(基礎傷害 2 × 箭速 3 格/tick)，以及平均幾秒射一箭(拉滿 1 秒，加上瞄準與放箭的空檔)。 */
	private static final double OWN_ARROW_HIT = 6.0, SECS_PER_ARROW = 1.25;

	/** 這個距離外先用弓(走過去要一秒半以上)；走不近時近一點也用弓；武器傷害在這以下(空手)也用弓。 */
	private static final double PREFER_BOW_RANGE = 8, STALLED_BOW_RANGE = 5, BARE_HAND_DAMAGE = 1;

	/** 拉弓中途目標貼近時，仍允許把已拉一段的箭放完的最低距離(近戰攻擊距離外再留半格緩衝)。 */
	public static final double BOW_CONTINUE_MIN_DIST = MELEE_REACH + 0.5;

	/** 跨過開始拉弓的門檻後，保留一段緩衝距離，或在安全時放出已經拉了一段的箭。 */
	public static boolean canContinueDraw(double distance, double preferredMinimum, int drawTicks) {
		return distance > preferredMinimum || (distance > BOW_CONTINUE_MIN_DIST && drawTicks >= WORTH_RELEASING_DRAW);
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

	public enum RangedStance {
		/** 用弓對射。 */
		SHOOT,
		/** 牠拉弓或箭飛來時舉盾擋，兩輪射擊之間往前衝。 */
		GUARD_ADVANCE,
		/** 沒有盾，直接衝過去。 */
		CHARGE,
		/**
		 * 打得贏但一直走不近(牠邊退邊射)：躲到掩體後埋伏，牠看不到人會繞過來找，走進攻擊距離就砍。
		 * 跟 COVER 不同，這不是脫身(2026-11-26 遊戲測試：預估掉血 0 卻因為走不近就跑掉)。
		 */
		AMBUSH,
		/** 打不贏：躲到看不到牠的地方(箭飛來照樣舉盾)。 */
		COVER
	}

	/**
	 * 遠程怪怎麼打。
	 *
	 * @param stalled 一直走不近(3 秒沒有更接近，砍中或擋箭時重算)
	 */
	public static RangedStance rangedStance(Fighter me, double distance, boolean los, boolean stalled, double targetHp, int meleeNear,
		int rangedExposed) {
		return rangedStance(me, distance, los, stalled, targetHp, meleeNear, rangedExposed, Math.max(1, rangedExposed));
	}

	public static RangedStance rangedStance(Fighter me, double distance, boolean clearShot, boolean stalled, double targetHp,
		int meleeNear, double rangedExposed, double rangedShooters) {
		return rangedStance(me, distance, clearShot, stalled, targetHp, meleeList(meleeNear), rangedExposed, rangedShooters);
	}

	public static RangedStance rangedStance(Fighter me, double distance, boolean clearShot, boolean stalled, double targetHp,
		List<MeleeThreat> meleeThreats, double rangedExposed, double rangedShooters) {
		return rangedStance(me, distance, clearShot, stalled, targetHp, meleeThreats, rangedExposed, rangedShooters, 0, 0);
	}

	public static RangedStance rangedStance(Fighter me, double distance, boolean clearShot, boolean stalled, double targetHp,
		List<MeleeThreat> meleeThreats, double rangedExposed, double rangedShooters, int targetArmor, double targetToughness) {
		boolean preferRange = distance > PREFER_BOW_RANGE || (distance > STALLED_BOW_RANGE && (stalled || me.weaponDamage() <= BARE_HAND_DAMAGE));
		if (clearShot && preferRange && worthShooting(me, targetHp, meleeThreats, rangedShooters, targetArmor, targetToughness)) {
			return RangedStance.SHOOT;
		}
		if (worthFighting(me, targetHp, distance, meleeThreats, rangedExposed, true, targetArmor, targetToughness)) {
			if (stalled) return RangedStance.AMBUSH;
			return me.shield() ? RangedStance.GUARD_ADVANCE : RangedStance.CHARGE;
		}
		return RangedStance.COVER;
	}

	/**
	 * 判斷近戰威脅當下是否會主動近身攻擊：原版 26.3 {@code Vex$VexChargeAttackGoal} 僅在衝鋒中({@code isCharging})
	 * 觸發傷害，剛召出懸停在外的惱鬼尚未主動攻擊，不應重複計為即時近戰 DPS(仍保留於停手線安全底線)。
	 */
	public static boolean isActiveMeleeThreat(boolean isVex, boolean vexCharging, boolean inMobReach) {
		return !isVex || vexCharging || inMobReach;
	}

	/**
	 * 追擊喚魔者且視線暢通、同高平地時直接朝目標衝刺逼近，略過 Baritone 非同步尋路起跑與重算延遲，
	 * 爭取在 {@code EvokerSummonSpellGoal} 20 tick 召出惱鬼前後即切入近戰距離。
	 */
	public static boolean shouldDirectSprintPursuit(boolean isEvoker, boolean los, boolean inWater, boolean inLava,
		boolean onGround, double dy, double distance) {
		return isEvoker && los && !inWater && !inLava && onGround && Math.abs(dy) <= EVOKER_RUSH_MAX_DY
			&& distance > MELEE_REACH && distance <= EVOKER_RUSH_RANGE;
	}

	/** 骷髏放箭後盾牌還要舉幾 tick：箭飛過來的時間再留一點餘裕，最少 8 tick。 */
	public static int shieldHoldTicks(double distance) {
		return Math.max(ARROW_HOLD_MIN, (int) Math.ceil(distance / ARROW_SPEED) + ARROW_HOLD_SLACK);
	}

	/**
	 * 烈焰使者高出腳底此高度(格)以上時，在正下方已揮不到(眼高 1.62 + 近戰伸手 3.0，再扣碰撞箱餘裕)，
	 * 且火球幾乎垂直落下。26.3 javap {@code LivingEntity.applyItemBlocking} 以投射物命中座標與玩家腳部的
	 * 水平向量夾角 ≤ 90° 判盾，站在正下方時火球散射極易打中頭頂後半側而穿透盾牌。
	 */
	public static final double BLAZE_OVERHEAD_DY = 3.5;
	/** 高處烈焰使者的最小安全水平拉開距離(格)：避免落入正下方垂直火球與多隻 360° 夾擊。 */
	public static final double BLAZE_SAFE_MIN_DIST = 4.5;
	/** 高處烈焰使者的安全水平/垂直比：水平 ≥ dy × 0.85(入射仰角 ≤ ~50°)確保火球從正面碰撞箱入射並收斂多隻威脅方向。 */
	public static final double BLAZE_SAFE_SLOPE = 0.85;

	/** 烈焰使者是否高懸在近戰揮不到、正下方舉盾不可靠的高處。 */
	public static boolean isBlazeOverhead(double dy) {
		return dy >= BLAZE_OVERHEAD_DY;
	}

	/** 面對高出腳底 {@code dy} 格的烈焰使者，可穩定舉盾格擋的最小水平距離(格)；低於高處門檻回傳 0。 */
	public static double blazeSafeHorizontalDist(double dy) {
		return dy < BLAZE_OVERHEAD_DY ? 0.0 : Math.max(BLAZE_SAFE_MIN_DIST, dy * BLAZE_SAFE_SLOPE);
	}

	/** 玩家是否正處於高處烈焰使者下方「舉盾不可靠」的陡峭錐內。 */
	public static boolean isBlazeSteep(double horizDist, double dy) {
		return isBlazeOverhead(dy) && horizDist < blazeSafeHorizontalDist(dy);
	}

	/**
	 * 近戰走位({@code Footwork})遇到高差、水邊或障礙交給 Baritone 接近後，是否維持由 Baritone 繼續走：
	 * 還沒進攻擊距離、近戰安全餘裕夠，且走位沒有更緊急的防禦需求(只有 {@code hold_ground} 或單步 {@code close_in})時，
	 * 不得立刻中斷剛起步的 Baritone，避免岸邊/門檻反覆 {@code melee -> close_in -> hold_ground} 僵持。
	 */
	public static boolean shouldKeepBaritoneApproach(boolean approaching, boolean bariBusy, boolean inReach,
		int safeNow, int minSafe, boolean hasStep, String why) {
		return approaching && bariBusy && !inReach && safeNow >= minSafe
			&& (!hasStep || "close_in".equals(why));
	}

	/**
	 * 脫身或撤退時，停下舉盾面向 {@code (faceDx, faceDz)} 安不安全：
	 * 如果有其他看得到自己的遠程怪在側面/背後(跟舉盾方向夾角超過 90 度)，停下來只會背對牠們挨射，應該繼續跑。
	 *
	 * @param archerOffsets 各個看得到自己的遠程怪相對於自己的水平向量 {@code {dx, dz}}
	 */
	public static boolean canSafelyStopToShield(double faceDx, double faceDz, List<double[]> archerOffsets) {
		double fLen = Math.hypot(faceDx, faceDz);
		if (fLen < 1e-4) return true;
		double fx = faceDx / fLen, fz = faceDz / fLen;
		for (double[] a : archerOffsets) {
			double aLen = Math.hypot(a[0], a[1]);
			if (aLen < 1e-4) continue;
			if ((a[0] * fx + a[1] * fz) / aLen < SHIELD_FRONT_COS) return false;
		}
		return true;
	}

	/** 脫身時只有身邊沒有近戰威脅，且掩體格離最近威脅大於脫離門檻(12 格)才改躲掩體，避免繞樹震盪或衝進近戰怪堆。 */
	public static boolean shouldUseEscapeCover(double nearestMelee, double coverNearestThreat, double meleeClearRange, double coverMinDist) {
		return nearestMelee > meleeClearRange && coverNearestThreat > coverMinDist;
	}

	/** 原版空中水平阻力 0.91 累計 {@link Busy#CRIT_AIR} tick 的水平位移倍率：(1 - 0.91^7) / (1 - 0.91)。 */
	public static final double CRIT_AIR_DRIFT = (1.0 - Math.pow(0.91, Busy.CRIT_AIR)) / (1.0 - 0.91);

	/**
	 * 現在要不要起跳準備跳劈：站在地上、不在水裡或梯子上、頭上有空間、武器值得跳(劍、斧)、
	 * 冷卻回到 0.6 以上(落下時剛好滿)，而且沒有在擋箭。冷卻已經滿了也跳：每一下都把怪擊退，重新貼上時冷卻總是滿的，
	 * 滿了就不跳的話幾乎打不出暴擊，多等半秒換 1.5 倍傷害划算。跳起來這段時間會不會挨打另看 {@link Strike}。
	 */
	public static boolean shouldJumpForCrit(boolean onGround, boolean inFluid, boolean climbing, boolean headroom,
		double attackInterval, float cooldown, boolean guarding) {
		return onGround && !inFluid && !climbing && headroom && attackInterval >= CRIT_MIN_INTERVAL && cooldown >= JUMP_SWING
			&& !guarding;
	}

	/**
	 * 跳起來之後什麼時候砍：已經往下掉了一段而且冷卻滿了。原版暴擊要 {@code fallDistance > 0}
	 * (javap 26.3 {@code Player.canCriticalAttack})；剛轉成往下的那一 tick 速度已是負的但還沒往下移，那時砍不會暴擊(gametest 實測)。
	 */
	public static boolean critReady(boolean onGround, double fallDistance, float cooldown) {
		return !onGround && fallDistance > 0 && cooldown >= READY_SWING;
	}

	// ---- 戰前評估(S9.1c) ----

	public enum Gear {WEAK, OK, STRONG}

	/** 備戰程度和缺什麼(依序 sword、shield、armor、bow、food)。 */
	public record Readiness(Gear gear, List<String> missing) {
		public String label() {
			return gear.name().toLowerCase(java.util.Locale.ROOT);
		}
	}

	/** 沒有傷害 ≥ 4 的武器，或護甲 < 5 又沒盾：weak；石劍以上 + 盾 + 護甲 ≥ 15：strong；其他 ok。 */
	public static Readiness readiness(Fighter me) {
		Gear g;
		if (me.weaponDamage() < WEAK_WEAPON || (me.armor() < WEAK_ARMOR && !me.shield())) g = Gear.WEAK;
		else if (me.weaponDamage() >= DECENT_WEAPON && me.shield() && me.armor() >= STRONG_ARMOR) g = Gear.STRONG;
		else g = Gear.OK;
		List<String> missing = new ArrayList<>();
		if (me.weaponDamage() < DECENT_WEAPON) missing.add("sword");
		if (!me.shield()) missing.add("shield");
		if (me.armor() < STRONG_ARMOR) missing.add("armor");
		if (!me.bow()) missing.add("bow");
		if (!me.food()) missing.add("food");
		return new Readiness(g, List.copyOf(missing));
	}

	public enum DangerLevel {LOW, MEDIUM, HIGH}

	public record Danger(DangerLevel level, List<String> reasons) {
		public String label() {
			return level.name().toLowerCase(java.util.Locale.ROOT);
		}
	}

	/**
	 * 危險程度(給 AI 看，讓牠決定要不要收工)。
	 *
	 * @param dark     目前位置缺少照明
	 * @param outdoors 頭上看得到天空
	 * @param hostiles 24 格內的威脅數量
	 * @param hpLow    血還沒回到回來線({@link Survival#recoverHp})
	 */
	public static Danger danger(boolean dark, boolean outdoors, int hostiles, boolean hpLow, Gear gear) {
		List<String> reasons = new ArrayList<>();
		if (dark) reasons.add("dark");
		if (outdoors) reasons.add("outdoors");
		if (hostiles > 0) reasons.add("hostiles:" + hostiles);
		if (gear == Gear.WEAK) reasons.add("gear_weak");
		if (hpLow) reasons.add("hp_low");
		DangerLevel level;
		if (hostiles >= CROWD || (hpLow && hostiles >= 1)) level = DangerLevel.HIGH;
		else if (dark || hostiles >= 1) level = DangerLevel.MEDIUM;
		else level = DangerLevel.LOW;
		return new Danger(level, List.copyOf(reasons));
	}

	/**
	 * 近戰/苦力怕/遠程戰術中，是否該停在攻擊距離內等冷卻/舉盾，而不是呼叫 {@code approach()} 繞路。
	 * 隔著方塊看不到目標({@code !hasLineOfSight})時必須回傳 {@code false}，否則會在牆前卡死(P3-H4)。
	 */
	public static boolean shouldWaitInReach(boolean inReach, boolean hasLineOfSight) {
		return inReach && hasLineOfSight;
	}

	/**
	 * 尚未拉弓時，是否具備放箭前提(視線/彈道沒被屋頂或牆擋住、身上有弓)。
	 * 必須在放下盾牌之前先檢查，避免屋頂下每 tick 收盾又舉盾(P3-H5)。
	 */
	public static boolean canPrepareShot(boolean hasClearShot, boolean hasBow) {
		return hasClearShot && hasBow;
	}

	// ---- 水裡的目標 ----

	/**
	 * 目標在深水裡時，是否應當成不可近戰的深水目標擋下。
	 * <ul>
	 *   <li>敵對怪在深水，或目標已潛在水下(頭上也是水)：維持擋下(除非人沒潛水且已在攻擊距離內)。</li>
	 *   <li>主動狩獵浮在開放水面的被動動物({@code hunting && !hostile && !waterAbove && targetSurfaceOpen})：
	 *       允許在岸邊或邊按空白鍵浮在水面邊攻擊。</li>
	 * </ul>
	 */
	public static boolean isBlockedDeepWaterTarget(boolean avoidKind, boolean targetInWater, boolean waterBelow,
		boolean waterAbove, boolean playerEyeInWater, boolean inReachWithLos, boolean hunting, boolean hostile,
		boolean targetSurfaceOpen) {
		if (avoidKind || !targetInWater || (!waterBelow && !waterAbove)) return false;
		if (!playerEyeInWater && inReachWithLos) return false;
		if (hunting && !hostile && !waterAbove && targetSurfaceOpen) return false;
		return true;
	}

	/**
	 * 近戰在開放水域中是否直接由戰鬥邏輯按住空白鍵浮在水面(需要接近時同時按前進)，而不叫 Baritone 尋路。
	 */
	public static boolean shouldDirectWaterChase(boolean playerInOpenWater, boolean hasLineOfSight,
		boolean targetOnWaterSurface) {
		return playerInOpenWater && hasLineOfSight && targetOnWaterSurface;
	}

}
