package blockagent.core.reflex;

import blockagent.core.StuckPolicy;

/** 避岩漿反射還沒走到夠遠時，每 tick 該等、重算路線還是收手。 */
public final class LavaAvoidPolicy {
	private LavaAvoidPolicy() {
	}

	/** 沒掉進岩漿時，Baritone 閒置這麼多 tick 視為已停止(抵達或無路，6 tick = 0.3 秒)。 */
	public static final int IDLE_TICKS = 6;
	/** 真的掉進岩漿裡時，Baritone 閒置重算間隔(20 tick = 1 秒)。 */
	public static final int IN_LAVA_REPLAN_TICKS = 20;
	/** Baritone 忙著卻原地不動超過這麼久視為停滯(戰鬥/保命門檻，3 秒 = 60 tick)。 */
	public static final int STALL_TICKS = StuckPolicy.Category.COMBAT.ticks();
	/** 不在岩漿裡時最多重規劃幾次，避免卡在岩漿海邊緣反覆無效尋路。 */
	public static final int MAX_REPLANS = 1;
	/** 因無路可退提前收手後，相鄰岩漿觸發的冷卻時間(100 tick = 5 秒；真的掉進岩漿不在此限)。 */
	public static final int QUIET_TICKS = 100;

	public enum Action {
		/** 繼續讓目前的尋路移動。 */
		WAIT,
		/** 以目前周圍的岩漿重新規劃逃離路線。 */
		REPLAN,
		/** 已離開相鄰岩漿(不在岩漿裡且 1 格內無岩漿)，無法再拉開到 3 格外時結束反射交還控制權。 */
		MOVED_CLEAR,
		/** 不在岩漿裡但無路可退，結束反射並暫時靜默相鄰觸發，把決定權交給 AI。 */
		NO_PATH
	}

	/**
	 * 避岩漿反射尚未滿足「3 格內無岩漿」時每 tick 的狀態決策：
	 * 真的在岩漿裡永不提前放棄(持續重算)；不在岩漿裡卻尋路停止或停滯時，先重算一次，仍無解就依是否仍在岩漿旁回傳
	 * {@link Action#NO_PATH} 或 {@link Action#MOVED_CLEAR}，避免原地發呆 30 秒。
	 */
	public static Action action(boolean inLava, boolean lavaAdjacent, boolean pathBusy,
		int idleTicks, int stallTicks, int replans) {
		int idleLimit = inLava ? IN_LAVA_REPLAN_TICKS : IDLE_TICKS;
		boolean stopped = (!pathBusy && idleTicks >= idleLimit) || stallTicks >= STALL_TICKS;
		if (!stopped) return Action.WAIT;
		if (inLava) return Action.REPLAN;
		if (replans < MAX_REPLANS) return Action.REPLAN;
		return lavaAdjacent ? Action.NO_PATH : Action.MOVED_CLEAR;
	}
}
