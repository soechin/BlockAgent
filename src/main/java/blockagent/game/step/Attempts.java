package blockagent.game.step;

/** 有限的嘗試次數。 */
public final class Attempts {
	private final int limit;
	private int used;

	public Attempts(int limit) {
		this.limit = limit;
	}

	/** 次數已經用完。 */
	public boolean spent() {
		return used >= limit;
	}

	/** 還有次數就用掉一次並回傳 true。 */
	public boolean take() {
		if (used >= limit) return false;
		used++;
		return true;
	}
}
