package blockagent.core.combat;

/** 怎麼靠近或離開目標：直接衝、交給導航、在水裡自己游、躲到掩體後，各自的條件。 */
public final class Approach {
	private Approach() {
	}

	/** 追喚魔者直接衝過去的最遠距離與高低差(實測調校值)：直線衝刺不看地形，再遠或不同高就照一般尋路走。 */
	private static final double EVOKER_RUSH_RANGE = 14.0, EVOKER_RUSH_MAX_DY = 1.0;

	/**
	 * 追擊喚魔者且視線暢通、同高平地時直接朝目標衝刺逼近，略過 Baritone 非同步尋路起跑與重算延遲，
	 * 爭取在 {@code EvokerSummonSpellGoal} 20 tick 召出惱鬼前後即切入近戰距離。
	 */
	public static boolean shouldDirectSprintPursuit(boolean isEvoker, boolean los, boolean inWater, boolean inLava,
		boolean onGround, double dy, double distance) {
		return isEvoker && los && !inWater && !inLava && onGround && Math.abs(dy) <= EVOKER_RUSH_MAX_DY
			&& distance > Odds.MELEE_REACH && distance <= EVOKER_RUSH_RANGE;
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

	/** 脫身時只有身邊沒有近戰威脅，且掩體格離最近威脅大於脫離門檻(12 格)才改躲掩體，避免繞樹震盪或衝進近戰怪堆。 */
	public static boolean shouldUseEscapeCover(double nearestMelee, double coverNearestThreat, double meleeClearRange, double coverMinDist) {
		return nearestMelee > meleeClearRange && coverNearestThreat > coverMinDist;
	}

	/**
	 * 近戰/苦力怕/遠程戰術中，是否該停在攻擊距離內等冷卻/舉盾，而不是呼叫 {@code approach()} 繞路。
	 * 隔著方塊看不到目標({@code !hasLineOfSight})時必須回傳 {@code false}，否則會在牆前卡死。
	 */
	public static boolean shouldWaitInReach(boolean inReach, boolean hasLineOfSight) {
		return inReach && hasLineOfSight;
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
}
