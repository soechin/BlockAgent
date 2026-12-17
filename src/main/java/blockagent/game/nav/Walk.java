package blockagent.game.nav;

import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import net.minecraft.core.BlockPos;

/**
 * 一個決策者(一個反射、一場戰鬥、一個任務)手上的走路：叫導航往哪走、自己設的目標還在不在走、放掉它。
 * 別人設的目標這裡問不到也停不掉；目標歸誰由 {@link Walks} 記。只在 client thread 呼叫。
 */
public final class Walk {
	/**
	 * 目的地會變時，距上次算路至少隔這麼久(1/4 秒)才重算：尋路是非同步的，
	 * 逐 tick 重算只會一直從頭算、走不出去。
	 */
	public static final int REPATH_TICKS = 5;
	private static final long LONG_AGO = Long.MIN_VALUE / 2;

	private final Walks walks;
	private BlockPos key;
	private long plannedAt = LONG_AGO;
	private long activeVersion;

	Walk(Walks walks) {
		this.walks = walks;
	}

	/** 往 {@code goal} 走；已經有目標就換成這個。 */
	public void to(Goal goal) {
		activeVersion = walks.go(this, goal);
	}

	/** 往 {@code goal} 走並記下這次的目的地是 {@code key}，不等節流。 */
	public void to(Goal goal, BlockPos key) {
		this.key = key;
		plannedAt = walks.now();
		to(goal);
	}

	/**
	 * 往不會動的目的地走(例如掉落物那一格)：距上次算路不到 {@link #REPATH_TICKS} 不重算，
	 * 目的地沒變而且還在走也不重算。回傳這次有沒有算路。
	 */
	public boolean toward(Goal goal, BlockPos key) {
		if (walks.now() - plannedAt < REPATH_TICKS || (key.equals(this.key) && active())) return false;
		to(goal, key);
		return true;
	}

	/**
	 * 往會動的對象走：距上次算路不到 {@link #REPATH_TICKS} 不重算；目的地還是同一格時，
	 * 每 {@code refresh} tick 仍重算一次(對象與威脅在動，同一格的走法會變)。回傳這次有沒有算路。
	 */
	public boolean toward(Goal goal, BlockPos key, int refresh) {
		long since = walks.now() - plannedAt;
		if (since < REPATH_TICKS || (key.equals(this.key) && since < refresh)) return false;
		to(goal, key);
		return true;
	}

	/** 下一次 {@link #toward} 不等節流。 */
	public void hurry() {
		plannedAt = LONG_AGO;
	}

	/** 上次記下的目的地還沒用 {@link #halt} 放掉(導航可能已經走到或被別人接手)。 */
	public boolean heading() {
		return key != null;
	}

	/** 自己設的目標還沒放掉，或正在照它的路徑走。 */
	public boolean active() {
		return walks.walking(this);
	}

	/** 最近這一趟目標的結案結果與原因；還在走、已換目標或引擎不提供明確原因時回 null。 */
	public NavOutcome outcome() {
		return walks.outcome(this, activeVersion);
	}

	/**
	 * 自己判定到了：導航還有到達時的收尾(關剛穿過的門)就交給它做完自己結案，回 true，之後看 {@link #active}；
	 * 沒有收尾、或目標是別人設的回 false，什麼都不動，照常 {@link #halt}。
	 */
	public boolean arrive() {
		return walks.arrive(this);
	}

	/**
	 * 放掉自己設的目標並停下來，先前放掉卻還沒停住的殘路也再停一次(見 {@link Walks#release})；
	 * 目標是別人設的就只忘掉記下的目的地。
	 */
	public void halt() {
		key = null;
		activeVersion = 0;
		walks.halt(this);
	}
}
