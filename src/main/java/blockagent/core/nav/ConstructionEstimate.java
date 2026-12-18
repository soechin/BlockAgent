package blockagent.core.nav;

/**
 * 准許開闢新通道的搜尋用的估計值：垂直距離照施工算，不照走路算。
 * <p>
 * 往上每一層算一次原地墊高。往下照目標那一柱各層的材質累計挖掘時間：地層大致是水平的，那一柱可以代表附近；
 * 那一層本來就是空的只算走下一階。那一柱裡有空腔、鑿開頂板後的落差(空腔高度加一)超過摔落上限時，
 * 不能直接掉下去，超出上限的每一層按挖階梯要挖的兩格加計。
 * <p>
 * 它只決定先展開哪裡，不是下界，不能拿來證明無路。只給水平位置的目標({@link Goal.NearColumn})拿中心那一欄
 * 離起點高度最近的落腳格當終點高度(同 goto 走近後挑落腳層的規則)；那一欄還沒載入或沒有落腳格就不用它。
 */
final class ConstructionEstimate {
	/**
	 * 起點上方再多算幾層(設計取捨：山坡上的站位會比起點高，多算 8 層；更高的站位照最高那一層算，代價是估計偏低)。
	 */
	private static final int LEVELS_ABOVE_START = 8;
	/** 只給水平位置的目標往上下各找幾層落腳格(設計取捨：主世界地表到建築高度上限約 256 層，找不到就不用施工估計)。 */
	private static final int COLUMN_SCAN_LEVELS = 256;

	private final int targetX, targetY, targetZ;
	/** 離目標多近就算到了(格)；估計時水平與垂直距離都先扣掉它。 */
	private final int slack;
	private final double flatTicks;
	private final double upTicks;
	/** {@code downTo[i]}：從比終點高 i 層的站位往下挖到終點高度的成本。 */
	private final double[] downTo;

	private ConstructionEstimate(int targetX, int targetY, int targetZ, int slack, double flatTicks, double upTicks, double[] downTo) {
		this.targetX = targetX;
		this.targetY = targetY;
		this.targetZ = targetZ;
		this.slack = slack;
		this.flatTicks = flatTicks;
		this.upTicks = upTicks;
		this.downTo = downTo;
	}

	/** 目標有確定的終點高度時建立估計；沒有(只有 XZ、多個目標擇一、要遠離某處)時回 null。 */
	static ConstructionEstimate prepare(NavGrid grid, Goal goal, PathRules rules, int startY) {
		int x, y, z, slack;
		switch (goal) {
			case Goal.Block b -> {
				x = b.x();
				y = b.y();
				z = b.z();
				slack = 0;
			}
			case Goal.Near n -> {
				x = n.x();
				y = n.y();
				z = n.z();
				slack = n.range();
			}
			case Goal.Landing l -> {
				x = l.x();
				y = l.layerY();
				z = l.z();
				slack = l.range();
			}
			case Goal.NearColumn c -> {
				Integer layer = nearestStandableLayer(grid, c.x(), c.z(), startY);
				if (layer == null) return null;
				x = c.x();
				y = layer;
				z = c.z();
				slack = c.range();
			}
			default -> {
				return null;
			}
		}
		int maxFall = rules.maxFall() > 0 ? rules.maxFall() : NavCosts.DEFAULT_MAX_FALL;
		int levels = Math.max(1, Math.max(startY, y) + LEVELS_ABOVE_START - y + 1);
		double[] step = new double[levels];
		int airRun = 0;
		for (int i = 1; i < levels; i++) {
			// 第 i 層：從比終點高 i 層的站位下一層，要處理的是腳下那一格
			Cell under = grid.cell(x, y + i - 1, z);
			boolean solid = under.isKnown() && !under.passable();
			step[i] = NavCosts.STEP_DOWN_EXTRA_TICKS;
			if (!solid) {
				airRun++;
				continue;
			}
			double dig = NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(x, y + i - 1, z)) + under.breakTicks();
			step[i] += dig;
			// 這一格是空腔的頂板：鑿開後的落差是空腔高度加一
			int over = airRun + 1 - maxFall;
			for (int k = 1; k <= over && i - k >= 1; k++) step[i - k] += 2.0 * dig;
			airRun = 0;
		}
		double[] downTo = new double[levels];
		for (int i = 1; i < levels; i++) downTo[i] = downTo[i - 1] + step[i];
		double up = NavCosts.JUMP_UP_EXTRA_TICKS + NavCosts.placeTicks(rules);
		return new ConstructionEstimate(x, y, z, slack, NavCosts.flatOneBlockTicks(rules.sprints()), up, downTo);
	}

	/** (x, z) 這一欄離 {@code startY} 最近的落腳格高度(腳下是實心、腳與頭兩格可通行)；同樣近取高的，找不到回 null。 */
	private static Integer nearestStandableLayer(NavGrid grid, int x, int z, int startY) {
		for (int d = 0; d <= COLUMN_SCAN_LEVELS; d++) {
			if (standable(grid, x, startY + d, z)) return startY + d;
			if (d > 0 && standable(grid, x, startY - d, z)) return startY - d;
		}
		return null;
	}

	private static boolean standable(NavGrid grid, int x, int y, int z) {
		Cell under = grid.cell(x, y - 1, z);
		Cell feet = grid.cell(x, y, z);
		Cell head = grid.cell(x, y + 1, z);
		return under.isKnown() && !under.passable() && feet.isKnown() && feet.passable() && head.isKnown() && head.passable();
	}

	/** 終點比 {@code startY} 高：這一趟是往上蓋。 */
	boolean buildsUpFrom(int startY) {
		return targetY - slack > startY;
	}

	/** (x, y, z) 到目標的施工估計(tick)；{@code base} 是走路的下界，已經到了(0)就照它。 */
	double estimate(int x, int y, int z, double base) {
		if (base <= 0.0) return 0.0;
		int ax = Math.abs(targetX - x), az = Math.abs(targetZ - z);
		double horizontal = Math.max(0.0, Math.max(ax, az) + (NavCosts.DIAGONAL_FACTOR - 1.0) * Math.min(ax, az) - slack) * flatTicks;
		int rise = targetY - y;
		if (rise > slack) return horizontal + (rise - slack) * upTicks;
		if (-rise > slack) return horizontal + downTo[Math.min(-rise - slack, downTo.length - 1)];
		return horizontal;
	}
}
