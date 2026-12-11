package blockagent.game.step;

/** 一個條件連續成立了幾個 tick：每個 tick 說一次成不成立，中斷就從頭算。 */
public final class Streak {
	private int length;

	/** 這個 tick 成不成立；回傳到這個 tick 為止連續成立了幾次。 */
	public int count(boolean holds) {
		length = holds ? length + 1 : 0;
		return length;
	}

	public void reset() {
		length = 0;
	}

	public int length() {
		return length;
	}
}
