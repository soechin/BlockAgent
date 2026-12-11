package blockagent.core.combat;

/** 近戰站位的代價：怪太早貼上來、被兩側夾擊各扣多少分。 */
public final class FootworkCost {
	private FootworkCost() {
	}

	/** 多等一刀的窗口越短，讓怪先貼身接受的代價就越高。 */
	public static double meleeArrivalCost(int arrival, int need) {
		double early = Math.max(0.0, (double) need - arrival);
		return early * early;
	}

	/** 夾擊的代價(站位實測調校值)：超出安全扇面每 10 度 6 分；兩隻怪到達的間隔短於一刀時，每重疊一 tick 2 分。 */
	private static final double FLANK_DEGREES_PER_STEP = 10, FLANK_STEP_COST = 6, FLANK_OVERLAP_COST = 2;

	/** 第二隻怪還要這麼久以上才到，就等下一輪站位再算。 */
	private static final int FLANK_LOOKAHEAD = 40;

	/** 角度超出安全扇面或兩隻怪到達太接近時，兩側夾擊更危險。 */
	public static double flankingCost(double arc, double safeArc, int first, int second, int attackTicks) {
		double cost = Math.max(0, arc - safeArc) / FLANK_DEGREES_PER_STEP * FLANK_STEP_COST;
		if (second < FLANK_LOOKAHEAD && second - first < attackTicks) cost += (attackTicks - (second - first)) * FLANK_OVERLAP_COST;
		return cost;
	}
}
