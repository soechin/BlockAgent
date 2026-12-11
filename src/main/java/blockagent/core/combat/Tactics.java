package blockagent.core.combat;

/**
 * 戰鬥每個 tick 的動作優先序：由上往下，第一個「現在可以」的就去做；做了卻沒有結果(例如只是改了狀態)就接著往下問。
 * 主動狩獵、自衛、撤退與龍戰都照這一張表，各自回答自己會的動作「可不可以」；先後順序只寫在這裡。
 */
public final class Tactics {
	/** 候選動作，宣告的順序就是優先序：保命的在前，進攻的在後。 */
	public enum Move {
		/** 苦力怕快爆了：來得及就跑出爆炸範圍，來不及就面向牠舉盾。比什麼都急。 */
		AVOID_BLAST,
		/** 站的地方有危險(火、龍息、龍的身體)：打滅或走出去。 */
		HANDLE_HAZARD,
		/** 血到停手線又跑不掉：找空檔吃；龍戰是退到一旁吃到回來線。 */
		EAT,
		/** 打得回去的投射物飛進攻擊距離：打回去。 */
		DEFLECT,
		/** 盾擋不住的攻擊(深海守衛的雷射、尖牙、龍的衝撞與火球)：躲開。 */
		DODGE_UNBLOCKABLE,
		/** 目標潛在深水裡，砍不到也射不到：不追了。 */
		LEAVE_SUBMERGED,
		/** 箭閃得開：側移閃開，不停下來舉盾。 */
		DODGE_SHOT,
		/** 遠程攻擊與近戰怪前後腳到：挑一個兩邊都擋得住的朝向舉盾。 */
		SHIELD_BOTH,
		/** 別的近戰怪先貼上來：改打牠。 */
		SWITCH_FRONT,
		/** 烈焰使者在頭頂，盾擋不到：找掩體或水平拉開。 */
		LEAVE_STEEP_FIRE,
		/** 射手從兩邊夾擊，盾只擋得住一邊：來得及就躲進掩體。 */
		TAKE_COVER,
		/** 有遠程攻擊要擋：舉盾。 */
		SHIELD,
		/** 追遠程怪途中被近戰怪貼上：回頭處理牠。 */
		HANDLE_PURSUER,
		/** 脫身途中被跑不掉的怪追近：不再背對牠，回頭正面打。 */
		TURN_AND_FIGHT,
		/** 打不贏：脫身。 */
		DISENGAGE,
		/** 目標在深水裡：從岸上射。 */
		SHOOT_SUBMERGED,
		/** 目標打不得(沒弓的地獄幽靈、設定成只躲的)：躲著或跑開。 */
		KEEP_AWAY,
		/** 目標縮在殼裡(界伏蚌)：舉盾等牠開殼。 */
		WAIT_OPENING,
		/** 剛砍了苦力怕一下：退開，等牠的引信歸零。 */
		BACK_OFF,
		/** 拿弓對近戰怪：牠靠得太近就先拉開距離。 */
		KITE,
		/** 開弓：值得射、距離夠就射(龍在飛的時候也是)。 */
		SHOOT,
		/** 打得贏但追不近的遠程怪：躲到掩體後面等牠繞過來。 */
		AMBUSH,
		/** 該找掩體卻被跑不掉的怪追著：回頭先打牠。 */
		FACE_CHASER,
		/** 追遠程怪被近戰怪拖住，而那隻近戰怪打得贏：先清掉牠。 */
		CLEAR_MELEE,
		/** 算下來打不贏：開始脫身。 */
		GIVE_UP,
		/** 人在開放水域：浮在水面上追、在水面上打。 */
		WATER_FIGHT,
		/** 苦力怕在攻擊距離內：先按住前進開衝刺，下一 tick 砍下去把牠擊退。 */
		WIND_UP,
		/** 目標在攻擊距離內：出手({@link Strike} 決定先擋、等、起跳還是砍)。 */
		STRIKE,
		/** 停在原地：守門員不准打、正在擋目標的揮擊，或已經在攻擊距離內等冷卻。 */
		HOLD,
		/** 目標暫時不會動(暈眩的劫毀獸)：站著等冷卻，不後退。 */
		SPACE_OUT,
		/** 往目標走。 */
		CLOSE_IN,
		/** 貼身近戰的站位：進退之間挑最不會被圍的一步。 */
		FOOTWORK
	}

	/** 目標要怎麼打：決定開弓、接近、等待那幾個動作各自的條件。 */
	public enum Style {
		/** 打不得，只躲。 */
		AVOID,
		/** 縮在殼裡，等牠開。 */
		SHELLED,
		/** 苦力怕：砍一下就退。 */
		CREEPER,
		/** 會飛的：站著射，飛近再砍。 */
		FLYER,
		/** 遠程怪：照 {@link CombatPolicy#rangedStance} 的打法推進、對射、埋伏或找掩體。 */
		RANGED,
		/** 走過來打的。 */
		MELEE
	}

	/** 對會飛的怪開弓的最短距離(格)：再近就等牠飛進來砍。 */
	public static final double FLYER_BOW_MIN_DIST = 4;
	/** 對苦力怕開弓的最短距離(格)：比牠開始膨脹的 3 格多 2 格，拉滿一箭(1 秒)牠走不到。 */
	public static final double CREEPER_BOW_MIN_DIST = 5;
	/** 對近戰怪開弓的最短距離(格)：拉滿一箭要 1 秒，殭屍 1 秒走 4.6 格，再近就來不及。 */
	public static final double MELEE_BOW_MIN_DIST = 6;
	/** 貼身站位只在這個距離(格)內做；更遠就直接走過去。 */
	public static final double FOOTWORK_RANGE = 6;

	/** 當下的局面：每個動作現在可不可以。只會照優先序由上往下各問一次，問到才算。 */
	public interface Facts {
		boolean can(Move move);
	}

	/**
	 * 主動狩獵與自衛的局面：{@link #allows} 判斷每個動作時看的事實。每個都是問到才算；
	 * 會隨著前面的動作改變的(脫身中、還擋不擋)讀當下的值。
	 */
	public interface Situation {
		/** 附近有正在膨脹的苦力怕。 */
		boolean blastImminent();

		/** 目標潛在深水裡，走不過去也砍不到。 */
		boolean targetSubmerged();

		/** 有弓、看得到、自己不在水裡、值得射而且彈道沒被擋：可以從岸上射水裡的目標。 */
		boolean canShootSubmerged();

		/** 主動狩獵(不是自衛)。 */
		boolean hunting();

		/** 正在脫身：判定打不贏，或目標在深水裡而放棄。 */
		boolean outmatched();

		/** 脫身的原因是目標在深水裡(不是打不贏)。 */
		boolean leavingDeepWater();

		/** 跑不掉：附近有跟自己差不多快的近戰怪，或會瞬移的。 */
		boolean cannotOutrun();

		/** 這個 tick 還擋遠程攻擊：有要擋的東西，而且沒有因為前面的判斷放棄({@link #stillGuards})。 */
		boolean guarding();

		/** 近戰怪貼到 4 格內。 */
		boolean meleeOnTop();

		/** 停下來面向要擋的方向時，沒有別的射手打得到背後。 */
		boolean safeToStop();

		/** 要擋的是閃得開的東西(箭、三叉戟這類直線飛的)。 */
		boolean shotDodgeable();

		/** 站位找得到一步，走過去就離開所有投射物的路線。 */
		boolean dodgeClearsShot();

		/** 站位有挑出要走的方向(不是原地)。 */
		boolean hasDodgeStep();

		/** 投射物已經在飛(不只是射手在拉弓)。 */
		boolean shotArrivingNow();

		/** 被逼到角落：每個方向都會被近戰怪打到或走不過去。 */
		boolean cornered();

		/** 盾正舉著。 */
		boolean shieldUp();

		/** 盾舉起多久了(tick)。 */
		long shieldHeldTicks();

		/** 放下盾砍一下再舉回來的時間({@link Busy#STRIKE_THEN_GUARD})內沒有遠程攻擊會到。 */
		boolean strikeGap();

		/** 目標在攻擊距離內、看得到，而且出手冷卻好了。 */
		boolean canStrike();

		/** 有一隻近戰怪會最先貼上來。 */
		boolean hasFront();

		/** 走過來的近戰怪最快幾 tick 後打得到；沒有是 {@link Incoming#NEVER}。 */
		int nextMelee();

		/** 遠程攻擊最快幾 tick 後到；沒有、或算不出時間是 {@link Incoming#NEVER}。 */
		int nextRanged();

		/** 找得到一個舉盾朝向，至少擋住最要緊的那一邊。 */
		boolean facingFound();

		/** 那個朝向同時擋得住遠程攻擊與最先到的近戰怪。 */
		boolean facingCoversAll();

		/** 最先貼上來的近戰怪不是現在的目標。 */
		boolean frontIsOther();

		/** 正在追遠程怪(目標是遠程怪，或為了處理追兵暫時放下的遠程怪還在)。 */
		boolean rangedPursuit();

		/** 上次改打先到的近戰怪之後過了幾 tick。 */
		long ticksSinceFrontSwitch();

		/** 先到的那隻值得改打({@link Targeting#shouldSwitchMeleeFront})。 */
		boolean frontDeservesSwitch();

		/** 烈焰使者在頭頂的陡峭區內，盾擋不到。 */
		boolean steepOverhead();

		/** 要擋的攻擊從相差太大的方向來，盾只擋得住一邊。 */
		boolean crossfire();

		/** 在下一發到之前走得到一個擋住所有射手的位置。 */
		boolean coverReachable();

		// ---- 以下是照目標種類打的那幾個動作看的 ----

		/** 目標要怎麼打。 */
		Style style();

		/** 離目標幾格。 */
		double distance();

		/** 看得到目標。 */
		boolean sees();

		/** 目標在自己的攻擊距離內。 */
		boolean inReach();

		/** 有弓有箭，而且這種目標射得到。 */
		boolean bowReady();

		/** 弓已經拉到一半，而且照目標現在的距離(不小於 {@code minimum} 格)拉得完。 */
		boolean drawCanFinish(double minimum);

		/** 算過勝算，這個目標值得用弓打。 */
		boolean worthShooting();

		/** 剛砍了苦力怕一下，還在退開的那段時間裡。 */
		boolean backingOff();

		/** 對遠程怪現在的打法(已照處境修正，見 {@link #settle})。 */
		CombatPolicy.RangedStance stance();

		/** 附近有一隻拖住自己、而且打得贏的近戰怪。 */
		boolean winnableMeleeNearby();

		/** 困難難度。 */
		boolean hardDifficulty();

		/** 血還沒回到回來線。 */
		boolean belowRecoverHp();

		/** 算過勝算，這場近戰值得打。 */
		boolean worthFighting();

		/** 人在開放水域，而且目標浮在水面上看得到、或已經在攻擊距離內。 */
		boolean waterFight();

		/** 衝刺擊退的起手已經做了(上一個 tick 按住前進開衝刺)。 */
		boolean windingUp();

		/** 站在地上、還沒在衝刺、飽食度夠衝刺。 */
		boolean ableToSprintOff();

		/** 先衝刺再砍、砍完把盾舉回來({@link Busy#SPRINT_STRIKE_THEN_GUARD})之前沒有遠程攻擊會到。 */
		boolean windUpGap();

		/** 守門員不准打這個目標。 */
		boolean heldByRules();

		/** 這個 tick 正舉盾擋目標的揮擊。 */
		boolean blockingSwing();

		/** 目標暈眩中，暫時不會動。 */
		boolean targetStunned();

		/** 站位有算出結果(附近有近戰怪要顧)。 */
		boolean hasFootworkPlan();
	}

	private static final Move[] ORDER = Move.values();

	private Tactics() {
	}

	/**
	 * 這個局面下，這個動作現在可不可以。{@code true} 不代表一定做得成：有些動作要試了才知道
	 * (腳下沒有火、沒有打得到的投射物)，做不成就接著問下一個。
	 */
	public static boolean allows(Move move, Situation s) {
		return switch (move) {
			case AVOID_BLAST -> s.blastImminent();
			// 這幾個的條件要搜尋世界才知道(火在哪、有沒有空檔、打不打得到)，交給做的人判斷
			case HANDLE_HAZARD, EAT, DEFLECT, DODGE_UNBLOCKABLE -> true;
			// 射得到就留在岸上射(SHOOT_SUBMERGED)，射不到才放棄
			case LEAVE_SUBMERGED -> s.targetSubmerged() && !s.outmatched() && !s.canShootSubmerged();
			case DODGE_SHOT -> dodgesInsteadOfShielding(s) && !strikesNow(s);
			case SHIELD_BOTH -> shieldsBothWays(s);
			case SWITCH_FRONT -> !s.hunting() && !s.outmatched() && !s.rangedPursuit() && s.frontIsOther()
				&& s.ticksSinceFrontSwitch() >= Targeting.FRONT_COOLDOWN && s.frontDeservesSwitch();
			case LEAVE_STEEP_FIRE -> s.guarding() && !s.outmatched() && s.steepOverhead();
			case TAKE_COVER -> s.guarding() && !s.outmatched() && s.crossfire() && s.coverReachable();
			case SHIELD -> s.guarding() && !strikesNow(s);
			case HANDLE_PURSUER -> !s.hunting() && !s.outmatched() && s.rangedPursuit();
			// 為了深水裡的目標而離開時不必回頭：沒有東西在追
			case TURN_AND_FIGHT -> s.outmatched() && !s.hunting() && !s.leavingDeepWater() && s.cannotOutrun();
			case DISENGAGE -> s.outmatched();
			case SHOOT_SUBMERGED -> s.targetSubmerged();
			case KEEP_AWAY -> s.style() == Style.AVOID;
			case WAIT_OPENING -> s.style() == Style.SHELLED;
			case BACK_OFF -> s.style() == Style.CREEPER && s.backingOff();
			// 退不退得開要找位置，交給做的人
			case KITE -> s.style() == Style.MELEE;
			case SHOOT -> shoots(s);
			case AMBUSH -> s.style() == Style.RANGED && s.stance() == CombatPolicy.RangedStance.AMBUSH;
			case FACE_CHASER -> covers(s) && !s.hunting() && s.cannotOutrun();
			case CLEAR_MELEE -> covers(s) && !s.hunting() && s.winnableMeleeNearby();
			case GIVE_UP -> covers(s) || s.style() == Style.MELEE && oddsAgainst(s);
			case WATER_FIGHT -> s.style() == Style.MELEE && s.waterFight();
			case WIND_UP -> s.style() == Style.CREEPER && !s.windingUp() && s.sees() && s.inReach() && s.ableToSprintOff() && s.windUpGap();
			case STRIKE -> s.inReach() && s.sees();
			case HOLD -> s.heldByRules() || switch (s.style()) {
				case MELEE -> s.blockingSwing();
				case CREEPER, RANGED -> s.inReach() && s.sees();
				default -> true;
			};
			case SPACE_OUT -> s.style() == Style.MELEE && s.targetStunned();
			case CLOSE_IN -> s.style() != Style.MELEE || !s.hasFootworkPlan() || s.distance() > FOOTWORK_RANGE || !s.sees();
			case FOOTWORK -> true;
		};
	}

	/** 現在開弓：各種目標的最短距離不同；弓已經拉到一半時，目標還沒貼到 {@link CombatPolicy#BOW_CONTINUE_MIN_DIST} 就拉完。 */
	private static boolean shoots(Situation s) {
		return switch (s.style()) {
			case RANGED -> s.stance() == CombatPolicy.RangedStance.SHOOT;
			case FLYER -> bowAt(s, s.distance() > FLYER_BOW_MIN_DIST || s.drawCanFinish(CombatPolicy.BOW_CONTINUE_MIN_DIST));
			case CREEPER -> bowAt(s, s.distance() >= CREEPER_BOW_MIN_DIST || s.drawCanFinish(CombatPolicy.BOW_CONTINUE_MIN_DIST));
			case MELEE -> bowAt(s, s.distance() > MELEE_BOW_MIN_DIST || s.drawCanFinish(CombatPolicy.BOW_CONTINUE_MIN_DIST));
			default -> false;
		};
	}

	private static boolean bowAt(Situation s, boolean farEnough) {
		return s.bowReady() && s.sees() && farEnough && s.worthShooting();
	}

	private static boolean covers(Situation s) {
		return s.style() == Style.RANGED && s.stance() == CombatPolicy.RangedStance.COVER;
	}

	/**
	 * 這場近戰該放棄：跑得掉、算下來不值得打。主動狩獵時滿血照常開打，
	 * 只有困難難度、或血已經掉到回來線以下才照勝算收手(免得硬追高傷害的怪)。
	 */
	private static boolean oddsAgainst(Situation s) {
		return (!s.hunting() || s.hardDifficulty() || s.belowRecoverHp()) && !s.cannotOutrun() && !s.worthFighting();
	}

	/**
	 * 對遠程怪的打法照處境修正({@code base} 是 {@link CombatPolicy#rangedStance} 照勝算算出來的)：
	 * <ul>
	 *   <li>{@code finishShot}：射得到，而且弓已經拉到一半(或烈焰使者在頭頂、砍不到)又值得射 → 射。</li>
	 *   <li>該找掩體，但主動狩獵而且不是困難難度 → 不躲，推進。</li>
	 *   <li>{@code summoning}：喚魔者正在召喚惱鬼、血還夠 → 趁機衝上去(已經決定射或躲的不改)。</li>
	 *   <li>{@code cornered}：該找掩體，但被跑不掉的怪追著、又找不到那隻怪來打 → 躲不了，推進。</li>
	 * </ul>
	 * 推進時有盾就舉著走。
	 */
	public static CombatPolicy.RangedStance settle(CombatPolicy.RangedStance base, boolean finishShot, boolean hunting, boolean hard,
		boolean shield, boolean summoning, boolean cornered) {
		CombatPolicy.RangedStance advance = shield ? CombatPolicy.RangedStance.GUARD_ADVANCE : CombatPolicy.RangedStance.CHARGE;
		CombatPolicy.RangedStance st = finishShot ? CombatPolicy.RangedStance.SHOOT : base;
		if (st == CombatPolicy.RangedStance.COVER && hunting && !hard) st = advance;
		if (summoning && st != CombatPolicy.RangedStance.SHOOT && st != CombatPolicy.RangedStance.COVER) st = CombatPolicy.RangedStance.CHARGE;
		if (st == CombatPolicy.RangedStance.COVER && cornered) st = advance;
		return st;
	}

	/**
	 * 這一下砍得下去而且來得及：目標在攻擊距離內、冷卻好了，放盾砍一下再舉回來之前沒有遠程攻擊會到。
	 * 這時先出手，不閃也不舉盾(砍中會把怪擊退，比多擋一下划算)。
	 */
	public static boolean strikesNow(Situation s) {
		return s.canStrike() && s.strikeGap();
	}

	/**
	 * 走到 {@code reached} 這個動作時，原本要擋的遠程攻擊還擋不擋。只有三處會放棄：
	 * <ul>
	 *   <li>問閃箭之前：脫身中近戰怪已經貼上來({@link #tooCloseToGuard})。</li>
	 *   <li>問兩邊一起擋之前：脫身中只有停下來不會挨背後的箭才擋。</li>
	 *   <li>兩邊一起擋沒有成立之後：遠程與近戰前後腳到、這個 tick 又不舉盾，有出手的空檔就先出手。</li>
	 * </ul>
	 */
	public static boolean stillGuards(Move reached, Situation s) {
		if (!s.guarding()) return false;
		return switch (reached) {
			case DODGE_SHOT -> !tooCloseToGuard(s);
			case SHIELD_BOTH -> !s.outmatched() || s.safeToStop();
			case SWITCH_FRONT -> !(bothWaysDue(s) && s.strikeGap());
			default -> true;
		};
	}

	/** 脫身中近戰怪已經貼上來：停下來擋會被追上，不擋了，繼續跑。 */
	public static boolean tooCloseToGuard(Situation s) {
		return s.outmatched() && s.meleeOnTop();
	}

	/**
	 * 側移閃開而不舉盾。盾已經舉著時不輕易放下(放下再舉要重新預熱)：攻擊迫近、舉起還不滿 {@link Busy#SHIELD_MIN_HOLD}、
	 * 或閃不開全部的投射物就繼續舉著。脫身中要有明確的一步可走才閃。
	 */
	private static boolean dodgesInsteadOfShielding(Situation s) {
		if (!s.guarding() || !s.shotDodgeable() || s.cornered()) return false;
		boolean clear = s.outmatched() ? s.dodgeClearsShot() && s.hasDodgeStep() : s.dodgeClearsShot();
		if (s.shieldUp()) return s.strikeGap() && s.shieldHeldTicks() >= Busy.SHIELD_MIN_HOLD && clear;
		// 還沒舉盾而且箭還沒射出來(射手在拉弓)：不必閃得乾淨，先動起來
		return clear || !s.outmatched() && !s.shotArrivingNow();
	}

	/** 有算得出時間的遠程攻擊，而且最先到的近戰怪會在它之前或前後腳({@link Busy#RAISE_SHIELD})到：兩邊要一起考慮。 */
	private static boolean bothWaysDue(Situation s) {
		return s.guarding() && s.hasFront() && s.nextRanged() != Incoming.NEVER && s.nextMelee() <= s.nextRanged() + Busy.RAISE_SHIELD;
	}

	/**
	 * 朝兩邊都顧得到的方向舉盾。擋得住全部就舉；擋不住全部時只有已經迫近(沒有出手的空檔，或近戰怪來不及等)才舉著擋要緊的那邊，
	 * 否則這個 tick 不舉盾，交給掩體或站位把怪收進前方。
	 */
	private static boolean shieldsBothWays(Situation s) {
		if (!bothWaysDue(s) || !s.facingFound() || strikesNow(s)) return false;
		return s.facingCoversAll() || !s.strikeGap() || s.nextMelee() <= Busy.RAISE_SHIELD;
	}

	/** 排在 {@code after} 之後、第一個現在可以的動作；{@code after} 是 null 從頭問起，都不行回傳 null。 */
	public static Move next(Facts facts, Move after) {
		for (int i = after == null ? 0 : after.ordinal() + 1; i < ORDER.length; i++) {
			if (facts.can(ORDER[i])) return ORDER[i];
		}
		return null;
	}
}
