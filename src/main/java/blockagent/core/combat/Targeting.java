package blockagent.core.combat;

import blockagent.core.Survival;
import java.util.List;

/**
 * 現在該對付誰。換目標的理由只有下面這幾種，由上往下越來越不急；每一種的條件都寫在這個類別：
 * <ol>
 *   <li>更急的威脅：每隻看得到的怪照 {@link #targetPriority} 排優先度(數字越小越急)，同級再照 {@link #ranksBefore} 排；
 *       自衛每半秒重看一次，照 {@link #takesOver} 決定要不要換過去。</li>
 *   <li>先到的近戰怪：混戰中別的近戰怪會比自己下一刀更早打到({@link #shouldSwitchMeleeFront})。</li>
 *   <li>追兵：追遠程怪途中被近戰怪貼上({@link #shouldFightPursuer}、{@link #shouldCheckPursuer})，處理完再回頭追。</li>
 *   <li>先清近戰怪：遠程怪身邊近戰怪太多時，打得贏就先清掉貼身的({@link #shouldClearMeleeBeforeRanged})。</li>
 * </ol>
 */
public final class Targeting {
	/** 改打先到的近戰怪之後，這麼久(1 秒，約兩次出手)內不再換，免得兩隻輪流貼上來時每一下換一次、誰也打不死。 */
	public static final int FRONT_COOLDOWN = 20;

	private Targeting() {
	}

	/**
	 * 自衛重看威脅時，挑到的那一隻要不要取代現在的目標。
	 * 現在的目標沒了就換；否則要比當初挑中現在目標時更急才換。兩種情況不換：
	 * 現在的目標是快打到自己的近戰怪({@code holdingFront})，只有快爆的苦力怕或要躲的(優先度 0、1)才值得轉身；
	 * 候選是戰鬥自己會當追兵處理的近戰怪({@code handledAsPursuer})。
	 */
	public static boolean takesOver(int candidatePriority, int engagedPriority, boolean sameAsTarget, boolean targetGone,
		boolean holdingFront, boolean handledAsPursuer) {
		if (sameAsTarget || handledAsPursuer) return false;
		if (holdingFront && candidatePriority > 1) return false;
		return targetGone || candidatePriority < engagedPriority;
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
	public static int targetPriority(CombatPolicy.ThreatKind kind, ThreatSignals s, double meleeRange) {
		if (!s.sees() && (kind != CombatPolicy.ThreatKind.AVOID || s.ghast())) return THREAT_IGNORED;
		double d = s.distance();
		boolean hostile = s.attacked() || s.angry();
		boolean close = d <= CombatPolicy.MELEE_REACH || (s.fastChaser() && d <= Survival.MELEE_RANGE);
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

	/** 同一隻怪持續封住進攻方向這麼久(約 0.7 秒，一次揮擊的間隔多一點)就正面處理。 */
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
	 * 追擊遠程怪因周圍近戰怪過多而算出 {@link CombatPolicy.RangedStance#COVER} 時，是否可改先清除貼身近戰怪(而非整群脫身)：
	 * 面向該近戰怪、計入全部 6 格內近戰怪與側後方未擋住射手後仍符合 {@link CombatPolicy#worthFighting} 才切過去先打。
	 */
	public static boolean shouldClearMeleeBeforeRanged(CombatPolicy.Fighter me, double meleeHp, double meleeDist,
		List<CombatPolicy.MeleeThreat> allMelee, double exposedFacingMelee, int meleeArmor, double meleeToughness) {
		return !allMelee.isEmpty()
			&& CombatPolicy.worthFighting(me, meleeHp, meleeDist, allMelee, exposedFacingMelee, false, meleeArmor, meleeToughness);
	}
}
