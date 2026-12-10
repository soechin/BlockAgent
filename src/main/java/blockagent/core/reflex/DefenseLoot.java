package blockagent.core.reflex;

/** 自衛打完順手撿戰利品：要不要撿、等掉落物出現多久、何時收手。 */
public final class DefenseLoot {
	private DefenseLoot() {
	}

	/** 自衛擊殺後等候原版死亡動畫產生掉落物的時間窗(25 tick = 1.25 秒)。 */
	public static final int SPAWN_TICKS = 25;
	/** 自衛擊殺後順手撿取戰利品的總時間上限(60 tick = 3 秒)，避免拖延原本任務。 */
	public static final int TIMEOUT_TICKS = 60;
	/** 自衛擊殺後只順手撿取此距離內的掉落物(格)。 */
	public static final double MAX_RANGE = 6.0;
	/** 自衛擊殺後只撿取垂直落差在此範圍內的掉落物，避免為了撿骨頭跳下深坑。 */
	public static final double MAX_DY = 2.5;

	public enum Action {
		WAIT_SPAWN, COLLECT, DONE
	}

	/** 自衛擊殺且周圍已無立即威脅時，是否值得進入短時間的戰利品拾取階段。 */
	public static boolean shouldStart(boolean hasEligibleDrop, boolean hasNearbyRecentKill, int freeSlots) {
		return hasEligibleDrop || (hasNearbyRecentKill && freeSlots > 0);
	}

	/** 自衛拾取階段每 tick 的狀態決策。 */
	public static Action action(long elapsedTicks, long ticksSinceLastNearbyKill,
		boolean hasEligibleDrop, boolean hasNearbyKill, boolean dropsSeen) {
		if (elapsedTicks >= TIMEOUT_TICKS) return Action.DONE;
		if (hasEligibleDrop) return Action.COLLECT;
		if (!dropsSeen && hasNearbyKill && ticksSinceLastNearbyKill < SPAWN_TICKS) {
			return Action.WAIT_SPAWN;
		}
		return Action.DONE;
	}
}
