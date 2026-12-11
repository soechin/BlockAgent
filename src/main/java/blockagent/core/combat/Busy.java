package blockagent.core.combat;

/**
 * 各個動作會佔用幾 tick：這段時間內盾擋不了東西。當成 {@link Incoming#clearFor} 的准入條件，
 * 「現在做這件事來不來得及」都拿這裡的數字去問來襲時間表。
 */
public final class Busy {
	/** 原版盾牌舉起後 5 tick 才擋得住(BlocksAttacks.blockDelaySeconds = 0.25 秒)。 */
	public static final int SHIELD_WARMUP = 5;
	/** 放一箭再把盾舉回來：放箭那一 tick 加上盾的預熱。 */
	public static final int SHOT_THEN_GUARD = SHIELD_WARMUP + 1;
	/** 砍一下(或吃一口、滅個火)再把盾舉回來：動手那一 tick、盾的預熱，再留 1 tick 給伺服器同步。 */
	public static final int STRIKE_THEN_GUARD = SHIELD_WARMUP + 2;

	private Busy() {
	}
}
