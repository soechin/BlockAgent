package blockagent.core.combat;

import java.util.function.Predicate;
import blockagent.core.Survival;
import java.util.List;

/**
 * 現在該對付誰。每個 tick 把附近每一隻怪(包含現在的目標)整理成同一份評分資料({@link Rival})，由 {@link #choose} 一次決定
 * 要不要換目標、為什麼換({@link Why})；還沒開打時挑第一個對象({@link #mostUrgent})用的也是同一份資料。
 * 追遠程怪途中被近戰怪貼上時何時回頭打牠另看 {@link #shouldFightPursuer}、{@link #shouldCheckPursuer}(處理完再回頭追)。
 */
public final class Targeting {
	/** 改打先到的近戰怪之後，這麼久(1 秒，約兩次出手)內不再換，免得兩隻輪流貼上來時每一下換一次、誰也打不死。 */
	public static final int FRONT_COOLDOWN = 20;

	private Targeting() {
	}

	/**
	 * 附近的一隻怪這個 tick 的評分資料。每一隻(包含現在的目標)都是同一份，換不換目標只看這些。
	 *
	 * @param priority   有多急({@link #targetPriority}，數字越小越急)；不必處理是 {@link #THREAT_IGNORED}
	 * @param distance   離自己幾格
	 * @param walks      走過來打的(近戰怪、被惹毛的中立生物)
	 * @param arrivesIn  幾 tick 後打得到自己(來襲時間表)；不在表上是 {@link Incoming#NEVER}
	 * @param front      站位算出來最先貼上來的那一隻
	 * @param pursues    追遠程怪時算追兵的：6 格內、看得到、同一層、正在貼近的近戰怪
	 * @param unshakable 跑不掉、而且看得到的追兵
	 * @param winnable   拖住自己的近戰怪，算過勝算打得贏
	 */
	public record Rival(int id, int priority, double distance, double hp, boolean walks, int arrivesIn, boolean front, boolean pursues,
		boolean unshakable, boolean winnable) {
		/** 只有威脅評分、沒有戰鬥中的站位資訊(還沒開打時挑第一個對象用)。 */
		public Rival(int id, int priority, double distance, double hp, boolean walks) {
			this(id, priority, distance, hp, walks, Incoming.NEVER, false, false, false, false);
		}
	}

	/** 換目標的理由。 */
	public enum Why {
		/** 有比當初挑中現在目標時更急的威脅。 */
		MORE_URGENT,
		/** 混戰中別的近戰怪會比自己下一刀更早打到。 */
		FRONT_RUNNER,
		/** 想拉開距離(脫身、找掩體)卻被跑不掉的怪追著：回頭先打牠。 */
		CHASER,
		/** 遠程怪身邊的近戰怪拖住自己，而那隻打得贏：先清掉牠。 */
		CLEAR_FIRST
	}

	/** 改打誰、為什麼。 */
	public record Pick(Rival rival, Why why) {
	}

	/** 目前這場戰鬥的狀態：{@link #choose} 看的事實，問到才算。 */
	public interface Fight {
		/** 現在目標的實體編號。 */
		int target();

		/** 現在的目標已經死了或不見了。 */
		boolean targetGone();

		/** 現在的目標當初被挑中時有多急；要比這更急才值得換。 */
		int engagedPriority();

		/** 現在的目標是會在自己下一刀前後打到自己的近戰怪：這時轉身會被牠從背後打。 */
		boolean holdingFront();

		/** 打與不打的門檻；只打指定目標的一方({@link Posture.Terms#keepsTarget}，主動狩獵)不換。 */
		Posture.Terms terms();

		/** 正在脫身。 */
		boolean outmatched();

		/** 脫身只是因為放棄深水裡的目標。 */
		boolean leavingDeepWater();

		/** 附近有跑不掉的怪。 */
		boolean cannotOutrun();

		/** 正在追遠程怪(目標是遠程怪，或為了處理追兵暫時放下的遠程怪還在)。 */
		boolean rangedPursuit();

		/** 對遠程怪算下來該找掩體。 */
		boolean wantsCover();

		/** 上次改打先到的近戰怪之後過了幾 tick。 */
		long ticksSinceFrontSwitch();

		/** 離現在的目標幾格。 */
		double distance();

		/** 看得到現在的目標。 */
		boolean sees();

		double targetHp();

		/** 手上最好的武器一下的傷害。 */
		double weaponDamage();

		/** 走過來的近戰怪最快幾 tick 後打得到自己。 */
		int nextMelee();

		/** 自己下一刀出得了手的時間(冷卻加上舉盾的餘裕)：近戰怪比這更早到才算「先到」。 */
		int strikeWindow();
	}

	/** 最該處理的那一隻(還沒開打時就是第一個對象)；沒有該處理的回傳 null。 */
	public static Rival mostUrgent(List<Rival> rivals, double weaponDamage) {
		Rival best = null;
		for (Rival r : rivals) {
			if (r.priority() == THREAT_IGNORED) continue;
			if (best == null || ranksBefore(r.priority(), r.distance(), r.hp(), best.priority(), best.distance(), best.hp(), weaponDamage)) best = r;
		}
		return best;
	}

	/**
	 * 這個 tick 要不要改打別隻；不換回傳 null。只打指定目標的一方不換。其餘照下面的順序，第一個成立的算數：
	 * <ol>
	 *   <li>更急的威脅({@link #takesOver})：脫身中也會換。</li>
	 *   <li>脫身中：被跑不掉的怪追著就回頭打牠(只是放棄深水目標時沒有東西在追，不回頭)。</li>
	 *   <li>追遠程怪：算下來該找掩體時，被跑不掉的怪追著就回頭打牠，否則拖住自己的近戰怪打得贏就先清牠。
	 *       其餘的近戰壓力當追兵處理({@link #shouldFightPursuer})。</li>
	 *   <li>近戰混戰：別的近戰怪先到、值得換({@link #shouldSwitchMeleeFront})，而且離上次這樣換已經過了 {@link #FRONT_COOLDOWN}。</li>
	 * </ol>
	 */
	public static Pick choose(Fight f, List<Rival> rivals) {
		if (f.terms().keepsTarget()) return null;
		Rival urgent = mostUrgent(rivals, f.weaponDamage());
		// 追遠程怪時的近戰怪由追兵那一套處理，不因為牠靠近就整個換過去
		if (urgent != null && takesOver(urgent.priority(), f.engagedPriority(), urgent.id() == f.target(), f.targetGone(), f.holdingFront(),
			f.rangedPursuit() && !f.outmatched() && urgent.walks())) {
			return new Pick(urgent, Why.MORE_URGENT);
		}
		if (f.outmatched()) return !f.leavingDeepWater() && f.cannotOutrun() ? first(f, rivals, Rival::unshakable, Why.CHASER) : null;
		if (f.rangedPursuit()) {
			if (!f.wantsCover()) return null;
			return f.cannotOutrun() ? first(f, rivals, Rival::unshakable, Why.CHASER) : first(f, rivals, Rival::winnable, Why.CLEAR_FIRST);
		}
		Pick front = first(f, rivals, Rival::front, Why.FRONT_RUNNER);
		if (front == null || f.ticksSinceFrontSwitch() < FRONT_COOLDOWN) return null;
		return shouldSwitchMeleeFront(f.distance(), f.sees(), f.targetHp(), front.rival().hp(), f.weaponDamage(), f.nextMelee(), f.strikeWindow())
			? front : null;
	}

	private static Pick first(Fight f, List<Rival> rivals, Predicate<Rival> which, Why why) {
		for (Rival r : rivals) if (r.id() != f.target() && which.test(r)) return new Pick(r, why);
		return null;
	}

	/**
	 * 最該處理的那一隻要不要取代現在的目標。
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
