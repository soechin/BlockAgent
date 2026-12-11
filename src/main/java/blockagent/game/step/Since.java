package blockagent.game.step;

import java.util.function.LongSupplier;

/** 某件事是什麼時候發生的：記下那個 tick，之後問過了多久。還沒記的時候 {@link #marked} 是 false。 */
public final class Since {
	private static final long UNSET = Long.MIN_VALUE;
	private final LongSupplier now;
	private long from = UNSET;

	/** @param now 現在是第幾 tick */
	public Since(LongSupplier now) {
		this.now = now;
	}

	/** 記下現在。 */
	public void mark() {
		from = now.getAsLong();
	}

	/** 還沒記過才記下現在：持續中的狀況只記它開始的那一刻。 */
	public void markOnce() {
		if (from == UNSET) mark();
	}

	public void clear() {
		from = UNSET;
	}

	public boolean marked() {
		return from != UNSET;
	}

	/** 記下的那個 tick；只在 {@link #marked} 時呼叫。 */
	public long at() {
		if (from == UNSET) throw new IllegalStateException("not marked");
		return from;
	}

	/** 從記下到現在過了幾 tick；還沒記是 0。 */
	public long ticks() {
		return from == UNSET ? 0 : now.getAsLong() - from;
	}

	/** 記過，而且已經超過這麼多 tick。 */
	public boolean past(long ticks) {
		return from != UNSET && now.getAsLong() - from > ticks;
	}
}
