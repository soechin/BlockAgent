package blockagent.core.combat;


import blockagent.core.Event;
import blockagent.core.StuckPolicy;
import blockagent.core.Survival;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 戰鬥與反射的純邏輯決策(無 Minecraft 依賴，可直接由 JUnit 測試)。
 */
public final class CombatPolicy {
	private CombatPolicy() {
	}

	// ---- 可調常數(docs/SPEC.md S9.1b；試玩的 fight_summary 指出問題時只改這裡) ----

	private static final int PURSUER_PRESSURE_TICKS = 14;

	/** 半秒左右的安全空檔足以出手或推進一段路；過遠的目標按路段重新評估。 */
	public static int pursuitWindow(int cooldown, int approachTicks, int margin) {
		return Math.min(24, Math.max(cooldown, approachTicks) + margin);
	}

	/** 快怪已貼近，或同一隻怪持續封住進攻方向，就正面處理。 */
	public static boolean shouldFightPursuer(int reachIn, int safeStepIn, int attackWindow, int pressureTicks,
		double pursuerSpeed, double travelSpeed, int margin, boolean sustainedSpeed) {
		return reachIn < attackWindow && safeStepIn < attackWindow
			&& ((sustainedSpeed && reachIn <= margin && pursuerSpeed >= travelSpeed * 0.9) || pressureTicks >= PURSUER_PRESSURE_TICKS);
	}
	/** 普通難度的基準：殭屍一擊 3 點(26.3 Zombie 攻擊屬性 3)；骷髏一箭近距離平均 4 點(推導見 {@link Survival#ARROW_HIT})。 */
	private static final double BASE_MELEE_HIT = 3;
	private static final double BASE_RANGED_HIT = Survival.ARROW_HIT;
	/** 困難模式撤退進入回血前，必須連續保持安全的 tick 數(2 秒)。 */
	public static final int HARD_RECOVERY_CLEAR_TICKS = 40;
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

	public static final int THREAT_IGNORED = Integer.MAX_VALUE;
	/** 近戰集火黏著距離(格)：對齊近戰威脅半徑 {@link Survival#MELEE_RANGE}(6 格)，原目標被擊退後仍在 6 格內維持集火收頭。 */
	public static final double MELEE_STICKY_RANGE = Survival.MELEE_RANGE;

	public record ThreatSignals(double distance, boolean sees, boolean attacked, boolean angry,
		boolean approaching, boolean swelling, boolean ghast, boolean bowCanRetaliate, boolean fastChaser) {
		public ThreatSignals(double distance, boolean sees, boolean attacked, boolean angry,
			boolean approaching, boolean swelling, boolean ghast, boolean bowCanRetaliate) {
			this(distance, sees, attacked, angry, approaching, swelling, ghast, bowCanRetaliate, false);
		}
	}

	/** 先處理要引爆、正在貼身或已攻擊的怪；沒有射線時只有避險類的怪值得處理。 */
	public static int targetPriority(ThreatKind kind, ThreatSignals s, double meleeRange) {
		if (!s.sees() && (kind != ThreatKind.AVOID || s.ghast())) return THREAT_IGNORED;
		double d = s.distance();
		boolean hostile = s.attacked() || s.angry();
		boolean close = d <= MELEE_REACH || (s.fastChaser() && d <= Survival.MELEE_RANGE);
		return switch (kind) {
			case EXPLODER -> d <= 3.5 || d <= 6 && (hostile || s.approaching())
				? (s.swelling() ? 0 : 1) : THREAT_IGNORED;
			case AVOID -> s.ghast() && !hostile ? THREAT_IGNORED : 1;
			case RANGED -> hostile ? (close ? 2 : 3) : THREAT_IGNORED;
			case NEUTRAL -> hostile && d <= 6 ? (close ? 2 : 4) : THREAT_IGNORED;
			case MELEE -> s.attacked() && (d <= meleeRange || s.bowCanRetaliate()) || d <= 6 && s.angry() || d <= 3.5 && s.approaching()
				? (close ? 2 : 4) : THREAT_IGNORED;
		};
	}

	public static boolean ranksBefore(int priority, double distance, int currentPriority, double currentDistance) {
		return priority < currentPriority || priority == currentPriority && distance < currentDistance;
	}

	/**
	 * 同屬貼身優先度(priority == 2)的目標間排序：若候選怪剩餘血量明顯較低(至少少一刀且不超過原目標 75%)，
	 * 優先收頭減員；否則依距離由近到遠排序。
	 */
	public static boolean ranksBefore(int priority, double distance, double hp, int currentPriority, double currentDistance,
		double currentHp, double weaponDamage) {
		if (priority != currentPriority) return priority < currentPriority;
		if (priority == 2 && hp > 0 && currentHp > 0) {
			boolean candidateMuchLower = hp + weaponDamage <= currentHp && hp <= currentHp * 0.75;
			boolean currentMuchLower = currentHp + weaponDamage <= hp && currentHp <= hp * 0.75;
			if (candidateMuchLower != currentMuchLower) return candidateMuchLower;
		}
		return distance < currentDistance;
	}

	/**
	 * 近戰混戰中是否從目前目標改打最先貼近的 {@code front}：
	 * 原目標已拉遠(&gt; {@link #MELEE_STICKY_RANGE})或失去視線時照常切換；原目標仍在貼身範圍內時，
	 * 兩刀內可收頭一律先打死，僅在 {@code front} 血量明顯更低(至少少一刀且 ≤ 原目標 75%)時才轉火快速減員。
	 */
	public static boolean shouldSwitchMeleeFront(double targetDist, boolean targetLos, double targetHp,
		double frontHp, double weaponDamage, int frontArriveTicks, int safeWindowTicks) {
		if (frontArriveTicks >= safeWindowTicks) return false;
		if (!targetLos || targetDist > MELEE_STICKY_RANGE) return true;
		if (targetHp <= weaponDamage * 2.0) return false;
		return frontHp + weaponDamage <= targetHp && frontHp <= targetHp * 0.75;
	}

	/** 近戰怪還在起手距離之外，或目前的拉弓可以安全完成。 */
	public static boolean preferBowAgainstMelee(double distance, double startDistance, boolean canFinishDraw) {
		return distance > startDistance || canFinishDraw;
	}

	/** 多等一刀的窗口越短，讓怪先貼身接受的代價就越高。 */
	public static double meleeArrivalCost(int arrival, int need) {
		double early = Math.max(0.0, (double) need - arrival);
		return early * early;
	}

	/** 角度超出安全扇面或兩隻怪到達太接近時，兩側夾擊更危險。 */
	public static double flankingCost(double arc, double safeArc, int first, int second, int attackTicks) {
		// Footwork 實玩：40 tick 外的第二隻等下一輪重估；每 10 度 6 分、每重疊一 tick 2 分。
		double cost = Math.max(0, arc - safeArc) / 10 * 6;
		if (second < 40 && second - first < attackTicks) cost += (attackTicks - (second - first)) * 2;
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
		double rawHit = Math.max(0.5, me.weaponDamage() * (me.critWorthIt() ? CRIT_MULTIPLIER : 1));
		double perHit = Math.max(0.5, damageAfterArmor(rawHit, Math.max(0, targetArmor), Math.max(0, targetToughness)));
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
		double perArrow = Math.max(0.5, damageAfterArmor(6.0, Math.max(0, targetArmor), Math.max(0, targetToughness)));
		double secs = Math.ceil(Math.max(1, targetHp) / perArrow) * 1.25;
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

	/** 拉弓中途目標貼近時，仍允許把已拉一段的箭放完的最低距離(近戰攻擊距離外再留半格緩衝)。 */
	public static final double BOW_CONTINUE_MIN_DIST = MELEE_REACH + 0.5;

	/** 跨過開始拉弓的門檻後，保留一段緩衝距離，或在安全時放出已經拉了一段的箭。 */
	public static boolean canContinueDraw(double distance, double preferredMinimum, int drawTicks) {
		return distance > preferredMinimum || (distance > BOW_CONTINUE_MIN_DIST && drawTicks >= 14);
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
		boolean preferRange = distance > 8 || (distance > 5 && (stalled || me.weaponDamage() <= 1));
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
	 * 追擊遠程怪因周圍近戰怪過多而算出 {@link RangedStance#COVER} 時，是否可改先清除貼身近戰怪(而非整群脫身)：
	 * 面向該近戰怪、計入全部 6 格內近戰怪與側後方未擋住射手後仍符合 {@link #worthFighting} 才切過去先打。
	 */
	public static boolean shouldClearMeleeBeforeRanged(Fighter me, double meleeHp, double meleeDist,
		List<MeleeThreat> allMelee, double exposedFacingMelee, int meleeArmor, double meleeToughness) {
		return !allMelee.isEmpty()
			&& worthFighting(me, meleeHp, meleeDist, allMelee, exposedFacingMelee, false, meleeArmor, meleeToughness);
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
		return isEvoker && los && !inWater && !inLava && onGround && Math.abs(dy) <= 1.0
			&& distance > MELEE_REACH && distance <= 14.0;
	}

	/** 骷髏放箭後盾牌還要舉幾 tick：箭飛過來的時間再留一點餘裕，最少 8 tick。 */
	public static int shieldHoldTicks(double distance) {
		return Math.max(8, (int) Math.ceil(distance / ARROW_SPEED) + 4);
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

	/** 撤退 RUN → RECOVER：16 格內無可見威脅、18 格內無可見遠程怪，且 6 格內無威脅(與 RECOVER 門檻留 2–4 格遲滯避免震盪)。 */
	public static boolean shouldEnterRetreatRecover(int visible16, int near6) {
		return shouldEnterRetreatRecover(visible16, 0, near6);
	}

	public static boolean shouldEnterRetreatRecover(int visible16, int visibleRanged18, int near6) {
		return visible16 == 0 && visibleRanged18 == 0 && near6 == 0;
	}

	/** 撤退 RECOVER → RUN：12 格內有可見威脅、15 格內(骷髏射程)有可見遠程怪，或 4 格內有威脅逼近。 */
	public static boolean shouldLeaveRetreatRecover(int visible12, int near4) {
		return shouldLeaveRetreatRecover(visible12, 0, near4);
	}

	public static boolean shouldLeaveRetreatRecover(int visible12, int visibleRanged15, int near4) {
		return visible12 > 0 || visibleRanged15 > 0 || near4 > 0;
	}

	/** 脫身時只有身邊沒有近戰威脅，且掩體格離最近威脅大於脫離門檻(12 格)才改躲掩體，避免繞樹震盪或衝進近戰怪堆。 */
	public static boolean shouldUseEscapeCover(double nearestMelee, double coverNearestThreat, double meleeClearRange, double coverMinDist) {
		return nearestMelee > meleeClearRange && coverNearestThreat > coverMinDist;
	}

	/** 困難模式保留兩秒連續安全時間，重新暴露時從頭計算。 */
	public static int hardRecoveryClearTicks(int clearTicks, boolean unsafe) {
		return unsafe ? 0 : Math.min(HARD_RECOVERY_CLEAR_TICKS, clearTicks + 1);
	}

	public static boolean canRecoverOnHard(int clearTicks) {
		return clearTicks >= HARD_RECOVERY_CLEAR_TICKS;
	}

	/** 原版起跳(vy=0.42、重力 0.08、阻力 0.98)至過頂點開始落下(fallDistance > 0)所需 tick。 */
	public static final int CRIT_AIR_TICKS = 7;
	/** 原版空中水平阻力 0.91 累計 {@link #CRIT_AIR_TICKS} tick 的水平位移倍率：(1 - 0.91^7) / (1 - 0.91)。 */
	public static final double CRIT_AIR_DRIFT = (1.0 - Math.pow(0.91, CRIT_AIR_TICKS)) / (1.0 - 0.91);

	/**
	 * 持盾近戰時起跳暴擊是否安全：
	 * <ul>
	 *   <li>任何近戰威脅的到達時間須達 {@code critSafe}；</li>
	 *   <li>若有非目標的近戰追兵({@code otherMeleeIn})，跳劈目標無法擊退該追兵，落地後仍需 {@code swingSafe} 預熱舉盾；</li>
	 *   <li>若目標已在近戰揮擊監視範圍內({@code swingIn >= 0})，起跳加上落地後重舉盾共需 {@code swingSafe + CRIT_AIR_TICKS}。</li>
	 * </ul>
	 */
	public static boolean canStartJumpCrit(int safeNow, int otherMeleeIn, int swingIn,
		int critSafe, int swingSafe, boolean hasShield) {
		if (Math.min(safeNow, otherMeleeIn) < critSafe) return false;
		if (hasShield && otherMeleeIn < swingSafe + CRIT_AIR_TICKS) return false;
		return !(hasShield && swingIn >= 0 && swingIn < swingSafe + CRIT_AIR_TICKS);
	}

	/**
	 * 持盾近戰時是否須提早舉盾以完成原版 5 tick 舉盾預熱：
	 * 已進怪的近戰警戒圈({@code inMobReach})時照 {@code swingIn < swingSafe} 舉盾；
	 * 尚未進圈但無法立刻揮擊({@code !canInstantStrike})、且怪將在 {@code swingSafe} 內追上且來不及先出刀
	 * (在 {@code margin} 內，或將在武器冷卻完成後 2 tick 內命中)時，提前舉盾避免進圈才舉盾來不及預熱。
	 */
	public static boolean shouldRaiseEarlyMeleeShield(boolean hasShield, boolean inMobReach, int swingIn,
		int targetArriveIn, int weaponCooldown, int swingSafe, int margin, boolean canInstantStrike) {
		if (!hasShield) return false;
		if (inMobReach) return swingIn >= 0 && swingIn < swingSafe;
		if (canInstantStrike || targetArriveIn < 0 || targetArriveIn >= swingSafe) return false;
		return targetArriveIn <= margin || (weaponCooldown > 0 && targetArriveIn <= weaponCooldown + 2);
	}

	/**
	 * 追擊遠程怪途中近戰追兵迫近時，是否應立刻轉身擊退或提早舉盾：
	 * 追兵將在 {@code margin} 內命中時不再被「目標可揮擊」延後，否則 5 tick 舉盾預熱來不及；
	 * 在 {@code swingSafe} 內且當下無法出手(或追兵著火)時亦提前處置。
	 */
	public static boolean shouldCheckPursuer(int reachIn, int margin, int swingSafe,
		boolean canStrikeTargetNow, boolean pursuerOnFire) {
		if (reachIn <= margin) return true;
		return reachIn < swingSafe && (!canStrikeTargetNow || pursuerOnFire);
	}

	/**
	 * 跳劈滯空中目標揮擊迫近({@code swingIn < swingSafe})時，是否應放棄跳劈改立刻舉盾：
	 * 只有當下這一刀暴擊能直接擊殺目標才搶先出手，否則提前舉盾避免 5 tick 預熱來不及擋下。
	 */
	public static boolean shouldAbortCritToBlock(int swingIn, int swingSafe, boolean critReady,
		double targetHp, double critDamage) {
		if (swingIn < 0 || swingIn >= swingSafe) return false;
		return !(critReady && targetHp <= critDamage);
	}

	/**
	 * 現在要不要起跳準備跳劈：站在地上、不在水裡或梯子上、頭上有空間、武器值得跳(劍、斧)、
	 * 冷卻回到 0.6 以上(落下時剛好滿)，而且沒有在擋箭。冷卻已經滿了也跳：每一下都把怪擊退，重新貼上時冷卻總是滿的，
	 * 滿了就不跳的話幾乎打不出暴擊，多等半秒換 1.5 倍傷害划算。持盾時能不能跳另看 {@link #canStartJumpCrit}。
	 */
	public static boolean shouldJumpForCrit(boolean onGround, boolean inFluid, boolean climbing, boolean headroom,
		double attackInterval, float cooldown, boolean guarding) {
		return onGround && !inFluid && !climbing && headroom && attackInterval >= CRIT_MIN_INTERVAL && cooldown >= 0.6f
			&& !guarding;
	}

	/**
	 * 跳起來之後什麼時候砍：已經往下掉了一段而且冷卻滿了。原版暴擊要 {@code fallDistance > 0}
	 * (javap 26.3 {@code Player.canCriticalAttack})；剛轉成往下的那一 tick 速度已是負的但還沒往下移，那時砍不會暴擊(gametest 實測)。
	 */
	public static boolean critReady(boolean onGround, double fallDistance, float cooldown) {
		return !onGround && fallDistance > 0 && cooldown >= 0.9f;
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
		if (me.weaponDamage() < 4 || (me.armor() < 5 && !me.shield())) g = Gear.WEAK;
		else if (me.weaponDamage() >= 5 && me.shield() && me.armor() >= 15) g = Gear.STRONG;
		else g = Gear.OK;
		List<String> missing = new ArrayList<>();
		if (me.weaponDamage() < 5) missing.add("sword");
		if (!me.shield()) missing.add("shield");
		if (me.armor() < 15) missing.add("armor");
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
		if (hostiles >= 3 || (hpLow && hostiles >= 1)) level = DangerLevel.HIGH;
		else if (dark || hostiles >= 1) level = DangerLevel.MEDIUM;
		else level = DangerLevel.LOW;
		return new Danger(level, List.copyOf(reasons));
	}

	// ---- 撤退(S9.1 retreat) ----

	public enum RetreatOutcome {
		/** 回血了：接著做原本的任務。 */
		RESUME,
		/** 同一個任務第二次撤退：這裡太危險，取消任務交給 AI。 */
		CANCEL_REPEAT,
		/** 回不了血(沒食物、一直被追)：取消任務交給 AI。 */
		CANCEL_CANNOT_HEAL
	}

	/**
	 * 撤退結束後原本的任務怎麼辦。
	 *
	 * @param how              撤退的結束原因(recovered、cannot_heal、gave_up_after_60s、turned_off、preempted_by_…)
	 * @param retreatsThisTask 這個任務(包含這次)撤退了幾次
	 */
	public static RetreatOutcome retreatOutcome(String how, int retreatsThisTask) {
		if ("cannot_heal".equals(how) || how.startsWith("gave_up")) return RetreatOutcome.CANCEL_CANNOT_HEAL;
		if (retreatsThisTask >= 2 && "recovered".equals(how)) return RetreatOutcome.CANCEL_REPEAT;
		return RetreatOutcome.RESUME;
	}

	/**
	 * 反射結束時 {@code reflex} 事件的等級(docs/SPEC.md §5)。保命與撤退一律立刻送；其他反射結束時沒有任務接著做，
	 * 等於把控制權交回 AI：AI 在反射期間被 {@code BUSY} 擋下、正等這則事件才能動，合併等 15 秒會原地發呆，
	 * 怪又靠近就再觸發反射，所以也立刻送。有任務接著做時 AI 不必動手，照常合併。
	 *
	 * @param survivalOrRetreat 保命或撤退類反射
	 * @param taskContinues     反射結束後有任務繼續執行
	 */
	public static Event.Level reflexEndLevel(boolean survivalOrRetreat, boolean taskContinues) {
		return survivalOrRetreat || !taskContinues ? Event.Level.URGENT : Event.Level.BATCH;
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

	/** 脫困與卡住門檻統一委派給 {@link StuckPolicy}。 */
	public static final int UNSTUCK_STILL_TICKS = StuckPolicy.Category.WALK.ticks();
	public static final int UNSTUCK_BREAKING_TICKS = StuckPolicy.Category.WORK.ticks();
	public static final int UNSTUCK_DIG_LIMIT_TICKS = StuckPolicy.UNSTUCK_DIG_LIMIT_TICKS;
	public static final int UNSTUCK_ESCAPE_TICKS = StuckPolicy.UNSTUCK_ESCAPE_TICKS;

	/** 是否應觸發脫困反射；未達門檻回傳 null，否則回傳原因字串。 */
	public static String unstuckTriggerReason(long ticksSinceProgress, int historySize, double span, double pathLength, boolean destroying) {
		var shortWindow = new StuckPolicy.MotionSummary(historySize, span, pathLength);
		return StuckPolicy.unstuckTriggerReason(ticksSinceProgress, shortWindow, null, StuckPolicy.Category.WALK, destroying);
	}

	/** 脫困後退階段是否已逾時仍未脫離起點。 */
	public static boolean unstuckEscapeTimedOut(int activeTicks, int runAwayAt) {
		return StuckPolicy.unstuckEscapeTimedOut(activeTicks, runAwayAt);
	}

	/**
	 * 脫困反射結束時，是否應算作在任務無進展下累計達 3 次而中斷原任務。
	 * 被新任務替換({@code task_replaced})、取消({@code task_cancelled})或關閉({@code turned_off})時不算失敗。
	 */
	public static boolean shouldReportUnstuckFailure(String how, int stalledAttempts) {
		return StuckPolicy.shouldCancelAfterUnstuck(how, stalledAttempts);
	}

	// ---- 水中漂浮、溺水與水面目標 ----

	/**
	 * 待機或沒有移動流程控制按鍵時，是否要在水中按住空白鍵保持浮在水面，避免思考空檔直接沉底溺水。
	 * 踩在一格淺水底部且頭露在水面上({@code onGround && !eyeInWater})時不跳，免得原地一直上下跳。
	 */
	public static boolean shouldKeepAfloat(boolean inWater, boolean onGround, boolean eyeInWater, boolean passenger,
		boolean flying, boolean openSurfaceAbove, boolean movementOwned) {
		return inWater && (!onGround || eyeInWater) && !passenger && !flying && openSurfaceAbove && !movementOwned;
	}

	public enum DrowningAction {
		/** 上方直通空氣水面：直接按住空白鍵垂直上浮換氣，不交給 Baritone 算懸空路徑。 */
		SWIM_UP,
		/** 上方被冰層或方塊擋住：用 Baritone 找最近可達的岸邊或水面破口。 */
		PATH_TO_AIR
	}

	public static DrowningAction drowningAction(boolean openSurfaceAbove) {
		return openSurfaceAbove ? DrowningAction.SWIM_UP : DrowningAction.PATH_TO_AIR;
	}

	// ---- 避岩漿(S9.1 lava_avoid) ----

	/** 沒掉進岩漿時，Baritone 閒置這麼多 tick 視為已停止(抵達或無路，6 tick = 0.3 秒)。 */
	public static final int LAVA_IDLE_TICKS = 6;
	/** 真的掉進岩漿裡時，Baritone 閒置重算間隔(20 tick = 1 秒)。 */
	public static final int LAVA_IN_LAVA_REPLAN_TICKS = 20;
	/** Baritone 忙著卻原地不動超過這麼久視為停滯(戰鬥/保命門檻，3 秒 = 60 tick)。 */
	public static final int LAVA_STALL_TICKS = StuckPolicy.Category.COMBAT.ticks();
	/** 不在岩漿裡時最多重規劃幾次，避免卡在岩漿海邊緣反覆無效尋路。 */
	public static final int LAVA_MAX_REPLANS = 1;
	/** 因無路可退提前收手後，相鄰岩漿觸發的冷卻時間(100 tick = 5 秒；真的掉進岩漿不在此限)。 */
	public static final int LAVA_QUIET_TICKS = 100;

	public enum LavaAvoidAction {
		/** 繼續讓目前的尋路移動。 */
		WAIT,
		/** 以目前周圍的岩漿重新規劃逃離路線。 */
		REPLAN,
		/** 已離開相鄰岩漿(不在岩漿裡且 1 格內無岩漿)，無法再拉開到 3 格外時結束反射交還控制權。 */
		MOVED_CLEAR,
		/** 不在岩漿裡但無路可退，結束反射並暫時靜默相鄰觸發，把決定權交給 AI。 */
		NO_PATH
	}

	/**
	 * 避岩漿反射尚未滿足「3 格內無岩漿」時每 tick 的狀態決策：
	 * 真的在岩漿裡永不提前放棄(持續重算)；不在岩漿裡卻尋路停止或停滯時，先重算一次，仍無解就依是否仍在岩漿旁回傳
	 * {@link LavaAvoidAction#NO_PATH} 或 {@link LavaAvoidAction#MOVED_CLEAR}，避免原地發呆 30 秒。
	 */
	public static LavaAvoidAction lavaAvoidAction(boolean inLava, boolean lavaAdjacent, boolean pathBusy,
		int idleTicks, int stallTicks, int replans) {
		int idleLimit = inLava ? LAVA_IN_LAVA_REPLAN_TICKS : LAVA_IDLE_TICKS;
		boolean stopped = (!pathBusy && idleTicks >= idleLimit) || stallTicks >= LAVA_STALL_TICKS;
		if (!stopped) return LavaAvoidAction.WAIT;
		if (inLava) return LavaAvoidAction.REPLAN;
		if (replans < LAVA_MAX_REPLANS) return LavaAvoidAction.REPLAN;
		return lavaAdjacent ? LavaAvoidAction.NO_PATH : LavaAvoidAction.MOVED_CLEAR;
	}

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

	/** 自衛擊殺後等候原版死亡動畫產生掉落物的時間窗(25 tick = 1.25 秒)。 */
	public static final int DEFENSE_LOOT_SPAWN_TICKS = 25;
	/** 自衛擊殺後順手撿取戰利品的總時間上限(60 tick = 3 秒)，避免拖延原本任務。 */
	public static final int DEFENSE_LOOT_TIMEOUT_TICKS = 60;
	/** 自衛擊殺後只順手撿取此距離內的掉落物(格)。 */
	public static final double DEFENSE_LOOT_MAX_RANGE = 6.0;
	/** 自衛擊殺後只撿取垂直落差在此範圍內的掉落物，避免為了撿骨頭跳下深坑。 */
	public static final double DEFENSE_LOOT_MAX_DY = 2.5;

	public enum DefenseLootAction {
		WAIT_SPAWN, COLLECT, DONE
	}

	/** 自衛擊殺且周圍已無立即威脅時，是否值得進入短時間的戰利品拾取階段(R40)。 */
	public static boolean shouldStartDefenseLoot(boolean hasEligibleDrop, boolean hasNearbyRecentKill, int freeSlots) {
		return hasEligibleDrop || (hasNearbyRecentKill && freeSlots > 0);
	}

	/** 自衛拾取階段每 tick 的狀態決策(R40)。 */
	public static DefenseLootAction defenseLootAction(long elapsedTicks, long ticksSinceLastNearbyKill,
		boolean hasEligibleDrop, boolean hasNearbyKill, boolean dropsSeen) {
		if (elapsedTicks >= DEFENSE_LOOT_TIMEOUT_TICKS) return DefenseLootAction.DONE;
		if (hasEligibleDrop) return DefenseLootAction.COLLECT;
		if (!dropsSeen && hasNearbyKill && ticksSinceLastNearbyKill < DEFENSE_LOOT_SPAWN_TICKS) {
			return DefenseLootAction.WAIT_SPAWN;
		}
		return DefenseLootAction.DONE;
	}

	/**
	 * 自衛反射收手後的單隻生物冷卻表(H8、P3-M2)：
	 * <ul>
	 *   <li>被更高優先級反射搶佔({@code preempted == true})時不加冷卻，免得保命完忽略身邊的苦力怕。</li>
	 *   <li>只有在「冷卻開始<strong>之後</strong>」該生物再次攻擊自己({@code lastAttackedTick > startTick})才提早解除冷卻，
	 *       避免收手前 20 tick 內的舊傷在下一 tick 立刻繞過冷卻。</li>
	 * </ul>
	 */
	public static final class DefenseCooldown {
		private record Entry(long startTick, long untilTick) {
		}

		private final Map<Integer, Entry> entries = new HashMap<>();

		public void put(int entityId, long startTick, long durationTicks, boolean preempted) {
			if (preempted || durationTicks <= 0) return;
			entries.put(entityId, new Entry(startTick, startTick + durationTicks));
		}

		public void prune(long nowTick) {
			entries.values().removeIf(e -> e.untilTick() <= nowTick);
		}

		public boolean isEmpty() {
			return entries.isEmpty();
		}

		public void clear() {
			entries.clear();
		}

		/**
		 * @param entityId         候選目標 entity id
		 * @param nowTick          目前遊戲 tick
		 * @param recentAttackerId 最近打自己的生物 id(無則 -1)
		 * @param lastAttackedTick 最近一次被打的 tick
		 */
		public boolean isCoolingDown(int entityId, long nowTick, int recentAttackerId, long lastAttackedTick) {
			Entry e = entries.get(entityId);
			if (e == null) return false;
			if (e.untilTick() <= nowTick) {
				entries.remove(entityId);
				return false;
			}
			// 只有冷卻開始之後的新攻擊才解除冷卻
			if (entityId == recentAttackerId && lastAttackedTick > e.startTick()) return false;
			return true;
		}
	}
}
