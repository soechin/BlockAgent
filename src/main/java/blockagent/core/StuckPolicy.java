package blockagent.core;

/**
 * 卡住與無進展偵測的唯一出處(docs/ARCHITECTURE.md §4、§5)。
 * <p>
 * 區分三類門檻：<b>戰鬥</b>(3 秒)、<b>走路</b>(10 秒)、<b>施工挖掘</b>(20 秒)；
 * 同一任務在無進展下脫困或重試累計達 {@link #MAX_ATTEMPTS} 次即取消回報 {@code PATH_BLOCKED}。
 */
public final class StuckPolicy {
	private StuckPolicy() {
	}

	/** 同一任務無進展下，脫困或重試累計達此次數即取消回報 PATH_BLOCKED。 */
	public static final int MAX_ATTEMPTS = 3;
	/** 判定原地未移動的距離門檻(格)。 */
	public static final double STILL_DISTANCE = 0.5;
	/** Baritone 流程停止(非忙碌)後的確認緩衝(tick = 1 秒)，避免切換路徑瞬間誤判無路。 */
	public static final int IDLE_CONFIRM_TICKS = 20;
	/** 陸地脫困挖頭前方塊的上限(70 tick = 3.5 秒，足以徒手砍斷原木)。 */
	public static final int UNSTUCK_DIG_LIMIT_TICKS = 70;
	/** 脫困開始跑離起點後，給尋路的移動時間窗(60 tick = 3 秒)。 */
	public static final int UNSTUCK_ESCAPE_TICKS = 60;

	/** 三類卡住門檻。 */
	public enum Category {
		/** 戰鬥與即時保命(3 秒 = 60 tick)：追不近切換戰術、換掩體、避岩漿停滯。 */
		COMBAT(60),
		/** 走路與跟隨(10 秒 = 200 tick)：一般移動無進展、脫困觸發。 */
		WALK(200),
		/** 施工與挖掘(20 秒 = 400 tick)：破塊中或建築/採礦無新進展。 */
		WORK(400);

		private final int ticks;

		Category(int ticks) {
			this.ticks = ticks;
		}

		public int ticks() {
			return ticks;
		}
	}

	/** 無進展持續時間是否已達該類別門檻。 */
	public static boolean isStalled(Category category, long ticksWithoutProgress) {
		return ticksWithoutProgress >= category.ticks();
	}

	/** 累計失敗或脫困次數是否已達取消上限({@link #MAX_ATTEMPTS})。 */
	public static boolean isExhausted(int attempts) {
		return attempts >= MAX_ATTEMPTS;
	}

	/**
	 * 判斷移動任務是否應觸發脫困反射；未達門檻回傳 null，否則回傳原因字串。
	 * 正在破塊或施工挖掘類任務套用 {@link Category#WORK}(20 秒)，一般走路套用 {@link Category#WALK}(10 秒)。
	 */
	public static String unstuckTriggerReason(long ticksSinceProgress, int historySize, double movedDistance,
		Category category, boolean destroying) {
		if (historySize < Category.WALK.ticks() || movedDistance >= STILL_DISTANCE) return null;
		Category effective = destroying ? Category.WORK : category;
		if (!isStalled(effective, ticksSinceProgress)) return null;
		if (destroying) return "stuck_breaking_20s";
		return effective == Category.WORK ? "stuck_work_20s" : "stuck_10s";
	}

	/** 脫困後退階段是否已逾時仍未脫離起點。 */
	public static boolean unstuckEscapeTimedOut(int activeTicks, int runAwayAt) {
		return runAwayAt >= 0 && activeTicks - runAwayAt > UNSTUCK_ESCAPE_TICKS;
	}

	/**
	 * 脫困反射結束時，是否應算作在任務無進展下累計達 {@link #MAX_ATTEMPTS} 次而中斷原任務。
	 * 被新任務替換({@code task_replaced})、取消({@code task_cancelled})或關閉({@code turned_off})時不算失敗。
	 */
	public static boolean shouldCancelAfterUnstuck(String how, int stalledAttempts) {
		if (!isExhausted(stalledAttempts)) return false;
		return !"task_replaced".equals(how) && !"task_cancelled".equals(how) && !"turned_off".equals(how);
	}
}
