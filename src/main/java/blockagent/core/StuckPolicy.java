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
	/** 視窗內活動直徑(2 × 離包圍盒中點最大半徑)小於此值即視為困在原地或小範圍震盪(格)。 */
	public static final double CONFINED_SPAN = 2.5;
	/** 視窗內「活動直徑 / 累積路徑長」小於此比值即視為原地繞圈或折返來回(圓圈 1 圈約 0.318、單次 180° 折彎繞路約 0.50)。 */
	public static final double LOOP_SPAN_RATIO = 0.38;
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

	/** 一段滑動視窗內的位移摘要：樣本數、活動直徑(格)與累積路徑長(格)。 */
	public record MotionSummary(int samples, double span, double pathLength) {
	}

	/**
	 * 固定容量的 3D 位置滑動視窗，保留最近 {@link Category#WORK}(20 秒)的位置以辨識原地卡住、來回震盪與大小繞圈。
	 */
	public static final class PositionHistory {
		private static final int CAPACITY = Category.WORK.ticks();
		private final double[] xs = new double[CAPACITY];
		private final double[] ys = new double[CAPACITY];
		private final double[] zs = new double[CAPACITY];
		private int head;
		private int count;

		public void add(double x, double y, double z) {
			int idx = (head + count) % CAPACITY;
			if (count == CAPACITY) {
				head = (head + 1) % CAPACITY;
			} else {
				count++;
			}
			xs[idx] = x;
			ys[idx] = y;
			zs[idx] = z;
		}

		public void clear() {
			head = 0;
			count = 0;
		}

		public int size() {
			return count;
		}

		public boolean isEmpty() {
			return count == 0;
		}

		public double lastDistanceTo(double x, double y, double z) {
			if (count == 0) return 0;
			int idx = (head + count - 1) % CAPACITY;
			double dx = xs[idx] - x;
			double dy = ys[idx] - y;
			double dz = zs[idx] - z;
			return Math.sqrt(dx * dx + dy * dy + dz * dz);
		}

		/** 統計最近 {@code samples} 筆樣本的活動直徑(2 × 離包圍盒中點最大半徑)與累積路徑長。 */
		public MotionSummary summarize(int samples) {
			int n = Math.min(count, samples);
			if (n <= 1) return new MotionSummary(n, 0, 0);
			int start = count - n;
			double minX = Double.POSITIVE_INFINITY, maxX = Double.NEGATIVE_INFINITY;
			double minY = Double.POSITIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
			double minZ = Double.POSITIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
			double path = 0;
			double px = 0, py = 0, pz = 0;
			for (int i = 0; i < n; i++) {
				int idx = (head + start + i) % CAPACITY;
				double x = xs[idx], y = ys[idx], z = zs[idx];
				if (x < minX) minX = x;
				if (x > maxX) maxX = x;
				if (y < minY) minY = y;
				if (y > maxY) maxY = y;
				if (z < minZ) minZ = z;
				if (z > maxZ) maxZ = z;
				if (i > 0) {
					double dx = x - px, dy = y - py, dz = z - pz;
					path += Math.sqrt(dx * dx + dy * dy + dz * dz);
				}
				px = x;
				py = y;
				pz = z;
			}
			double cx = 0.5 * (minX + maxX);
			double cy = 0.5 * (minY + maxY);
			double cz = 0.5 * (minZ + maxZ);
			double maxR2 = 0;
			for (int i = 0; i < n; i++) {
				int idx = (head + start + i) % CAPACITY;
				double dx = xs[idx] - cx, dy = ys[idx] - cy, dz = zs[idx] - cz;
				double r2 = dx * dx + dy * dy + dz * dz;
				if (r2 > maxR2) maxR2 = r2;
			}
			return new MotionSummary(n, 2.0 * Math.sqrt(maxR2), path);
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

	/** 一段視窗的軌跡是否困在原地小範圍震盪，或在原地繞圈/來回折返。 */
	public static boolean isConfinedOrLooping(double span, double pathLength) {
		if (span < CONFINED_SPAN) return true;
		return pathLength > 0 && span / pathLength < LOOP_SPAN_RATIO;
	}

	/**
	 * 判斷移動任務是否應觸發脫困反射；未達門檻回傳 null，否則回傳原因字串。
	 * 任務必須先持續無進展達對應類別門檻(走路 10 秒、破塊或施工挖掘 20 秒)，且近 10 秒(或無進展滿 20 秒時的近 20 秒)
	 * 軌跡困在小範圍內或原地繞圈/來回折返才觸發；直線趕路或大弧度繞路不會誤判。
	 */
	public static String unstuckTriggerReason(long ticksSinceProgress, MotionSummary shortWindow, MotionSummary longWindow,
		Category category, boolean destroying) {
		Category effective = destroying ? Category.WORK : category;
		if (!isStalled(effective, ticksSinceProgress)) return null;
		boolean shortStuck = shortWindow != null && shortWindow.samples() >= Category.WALK.ticks()
			&& isConfinedOrLooping(shortWindow.span(), shortWindow.pathLength());
		boolean longStuck = ticksSinceProgress >= Category.WORK.ticks()
			&& longWindow != null && longWindow.samples() >= Category.WORK.ticks()
			&& isConfinedOrLooping(longWindow.span(), longWindow.pathLength());
		if (!shortStuck && !longStuck) return null;
		if (destroying) return "stuck_breaking_20s";
		return effective == Category.WORK ? "stuck_work_20s" : "stuck_10s";
	}

	/** 使用滑動位置歷史判斷移動任務是否應觸發脫困反射。 */
	public static String unstuckTriggerReason(long ticksSinceProgress, PositionHistory history, Category category, boolean destroying) {
		if (history == null || history.size() < Category.WALK.ticks()) return null;
		Category effective = destroying ? Category.WORK : category;
		if (!isStalled(effective, ticksSinceProgress)) return null;
		MotionSummary shortWindow = history.summarize(Category.WALK.ticks());
		MotionSummary longWindow = ticksSinceProgress >= Category.WORK.ticks() && history.size() >= Category.WORK.ticks()
			? history.summarize(Category.WORK.ticks()) : null;
		return unstuckTriggerReason(ticksSinceProgress, shortWindow, longWindow, category, destroying);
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
