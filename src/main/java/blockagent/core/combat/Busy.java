package blockagent.core.combat;

/**
 * 各個動作會佔用幾 tick：這段時間內盾擋不了東西。「現在做這件事來不來得及」都拿這裡的數字去比下一次挨打的時間
 * ({@link Incoming#clearFor}，或站位、揮手觀察算出來的 tick 數)；安全餘裕只寫在這裡，各處不另外加減。
 */
public final class Busy {
	/** 原版盾牌舉起後 5 tick 才擋得住(BlocksAttacks.blockDelaySeconds = 0.25 秒)。 */
	public static final int SHIELD_WARMUP = 5;
	/** 放一箭再把盾舉回來：放箭那一 tick 加上盾的預熱。 */
	public static final int SHOT_THEN_GUARD = SHIELD_WARMUP + 1;
	/** 現在舉盾到擋得住：盾的預熱，再留 1 tick 給伺服器同步。攻擊在這之內就到，算已經迫近。 */
	public static final int RAISE_SHIELD = SHIELD_WARMUP + 1;
	/** 砍一下(或吃一口、滅個火)本身：動手那一 tick，再留 1 tick 給伺服器同步。 */
	public static final int STRIKE = 2;
	/** 砍一下(或吃一口、滅個火)再把盾舉回來：{@link #STRIKE} 加上盾的預熱。 */
	public static final int STRIKE_THEN_GUARD = SHIELD_WARMUP + STRIKE;
	/** 先按住前進開衝刺、下一 tick 才砍(衝刺擊退)，再把盾舉回來：比直接砍多 1 tick。 */
	public static final int SPRINT_STRIKE_THEN_GUARD = STRIKE_THEN_GUARD + 1;
	/**
	 * 對著會揮手的近戰怪放盾砍一下再舉回來：比對著箭多留 2 tick。箭何時到是照彈道算的；
	 * 怪何時揮手是從牠上一次揮手推的，會差一兩 tick(只留 {@link #STRIKE_THEN_GUARD} 實測還會被打到)。
	 */
	public static final int STRIKE_THEN_GUARD_VS_SWING = STRIKE_THEN_GUARD + 2;
	/** 走位退不開、要原地舉盾等近戰怪：{@link #RAISE_SHIELD} 再多留 2 tick，怪貼上來的時間是照牠現在的速度估的。 */
	public static final int SHIELD_WHEN_CORNERED = RAISE_SHIELD + 2;
	/**
	 * 兩次舉盾的時間：盾要放下一陣子(走去掩體、交給尋路繞路、轉身對付別隻)時，近戰怪至少要這麼久以後才到，
	 * 放下之後才還有一次舉盾的時間可以用、又來得及再舉起來。
	 */
	public static final int GUARD_TWICE = 2 * RAISE_SHIELD;
	/** 盾舉起後至少舉這麼久才因為站位放下：預熱 5 tick 才生效，生效後至少再擋一下(原版骷髏最短 20 tick 一箭，留一半多一點)。 */
	public static final int SHIELD_MIN_HOLD = 12;
	/** 跳劈滯空：原版起跳(vy=0.42、重力 0.08、阻力 0.98)到過頂點開始落下(fallDistance > 0，暴擊成立)要 7 tick。 */
	public static final int CRIT_AIR = 7;
	/** 跳劈整個動作：滯空再留 3 tick(起跳前轉向、落下後出手與同步)；最快的近戰怪要這麼久以後才打得到自己才跳。 */
	public static final int JUMP_CRIT = CRIT_AIR + 3;

	private Busy() {
	}
}
