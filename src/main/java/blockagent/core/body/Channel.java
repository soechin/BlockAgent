package blockagent.core.body;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/** 身體可以分開讓給不同決策者的三個部分。反射宣告自己要哪些，步驟宣告自己用哪些，兩邊沒有重疊就能同時進行。 */
public enum Channel {
	/** 腳：移動鍵與導航的目標。 */
	MOVE,
	/** 視角。 */
	LOOK,
	/** 手：主手、副手、快捷列與使用鍵。 */
	HANDS;

	public static final Set<Channel> ALL = Collections.unmodifiableSet(EnumSet.allOf(Channel.class));
	public static final Set<Channel> NONE = Set.of();
	/** 走路：腳與視角(導航會轉頭)。 */
	public static final Set<Channel> WALKING = Collections.unmodifiableSet(EnumSet.of(MOVE, LOOK));

	public static boolean overlap(Set<Channel> a, Set<Channel> b) {
		return !Collections.disjoint(a, b);
	}
}
