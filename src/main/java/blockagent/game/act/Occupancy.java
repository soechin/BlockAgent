package blockagent.game.act;

/**
 * 不可打斷的動作宣告的佔用：做到一半被搶走等於白做(一口食物、舉好的盾)。開始做的地方說「佔用到何時」，
 * 反射的仲裁看這裡決定要不要等，不在各自的觸發條件裡寫例外。
 */
public final class Occupancy {
	/** 一口食物：從開始吃到吃完。 */
	public static final String BITE = "bite";
	/** 舉著盾擋快爆的苦力怕：放下再舉要重新預熱。 */
	public static final String BLAST_BLOCK = "blast_block";
	/** 盾剛舉起來還在預熱：這幾 tick 還擋不住，放下就白舉了。 */
	public static final String SHIELD_WARMUP = "shield_warmup";
	/** 容器點到一半，游標上還拿著東西。 */
	public static final String MENU_CLICKS = "menu_clicks";

	/** 佔用有多硬。 */
	public enum Grip {
		/** 近戰怪貼到身邊時讓出。 */
		UNLESS_CORNERED,
		/** 一律不讓。 */
		FIRM
	}

	private String what;
	private Grip grip;
	private long until = Long.MIN_VALUE;

	/** 佔用到 {@code untilTick} 這個 tick 為止(含)；同一件事再說一次是延長。 */
	public void claim(String what, Grip grip, long untilTick) {
		this.what = what;
		this.grip = grip;
		this.until = untilTick;
	}

	/** 這件事做完或不做了。 */
	public void release(String what) {
		if (what.equals(this.what)) until = Long.MIN_VALUE;
	}

	/** 現在還佔用著的有多硬；沒有佔用回傳 null。 */
	public Grip held(long now) {
		return now <= until ? grip : null;
	}

	public void clear() {
		until = Long.MIN_VALUE;
	}
}
