package blockagent.core.nav;

/**
 * 以 tick 計的可容許(admissible)啟發式下界：對所有 {@link Goal} 型別回傳不大於實際最小成本的估計值，
 * 達標格(含 {@link ActionRules#reaches} 認定的低地板站位)一律為 0；證明不了下界時回傳 0。往下移動用 {@link NavCosts#descentLowerBoundTicks}(逐階走下與自由落體取小)。
 */
public final class Heuristic {
	private Heuristic() {
	}

	/** 針對 {@code goal} 預處理常數(例如 {@link Goal.Landing} 的包圍盒)，讓每個節點的估計都是 O(1)。 */
	public static Prepared prepare(Goal goal, boolean canSprint) {
		double hRate = NavCosts.flatOneBlockTicks(canSprint);
		return switch (goal) {
			case Goal.Block b -> new BlockH(b.x(), b.y(), b.z(), hRate);
			case Goal.Near n -> new NearH(n.x(), n.y(), n.z(), n.range(), hRate);
			case Goal.Beside b -> new BesideH(b.x(), b.y(), b.z(), hRate);
			case Goal.Column c -> new ColumnH(c.x(), c.z(), hRate);
			case Goal.NearColumn nc -> new NearColumnH(nc.x(), nc.z(), nc.range(), hRate);
			case Goal.Away a -> new AwayH(a, hRate);
			case Goal.Landing l -> new LandingH(l, hRate);
			case Goal.Ahead a -> new AheadH(a, hRate);
			case Goal.AnyOf any -> new AnyOfH(any.goals().stream().map(g -> prepare(g, canSprint)).toArray(Prepared[]::new));
			case Goal.Within w -> prepare(w.goal(), canSprint);
		};
	}

	/** 直接估計單點(一次性呼叫用)。 */
	public static double estimate(Goal goal, int x, int y, int z, boolean canSprint) {
		return prepare(goal, canSprint).estimate(x, y, z);
	}

	public sealed interface Prepared {
		double estimate(int x, int y, int z);
	}

	/** 八方向(平走+斜走)水平距離乘最小單格時間。 */
	private static double octileTicks(int dx, int dz, double hRate) {
		int ax = Math.abs(dx);
		int az = Math.abs(dz);
		int min = Math.min(ax, az);
		int max = Math.max(ax, az);
		return (max + (NavCosts.DIAGONAL_FACTOR - 1.0) * min) * hRate;
	}

	/** 從 y 到 gy 的垂直移動時間下界(往上用最小額外上坡下界，往下用逐階走下與自由落體取小)。 */
	private static double verticalTicks(int y, int gy) {
		if (gy > y) return NavCosts.ascentLowerBoundTicks(gy - y);
		if (y > gy) return NavCosts.descentLowerBoundTicks(y - gy);
		return 0.0;
	}

	private record BlockH(int gx, int gy, int gz, double hRate) implements Prepared {
		@Override
		public double estimate(int x, int y, int z) {
			if (x == gx && y == gy && z == gz) return 0.0;
			return octileTicks(x - gx, z - gz, hRate) + verticalTicks(y, gy);
		}
	}

	private record NearH(int gx, int gy, int gz, int range, double hRate) implements Prepared {
		@Override
		public double estimate(int x, int y, int z) {
			long dx = (long) x - gx, dy = (long) y - gy, dz = (long) z - gz;
			if (dx * dx + dy * dy + dz * dz <= (long) range * range) return 0.0;
			double horiz = Math.max(0.0, Math.hypot(dx, dz) - range);
			double vert = 0.0;
			if (y < gy - range) vert = NavCosts.ascentLowerBoundTicks((gy - range) - y);
			else if (y > gy + range) vert = NavCosts.descentLowerBoundTicks(y - (gy + range));
			return horiz * hRate + vert;
		}
	}

	private static final class BesideH implements Prepared {
		private final int gx, gy, gz;
		private final double hRate;
		// Goal.Beside 定義的所有合法達標格(12 個)
		private final int[][] targets;

		BesideH(int gx, int gy, int gz, double hRate) {
			this.gx = gx;
			this.gy = gy;
			this.gz = gz;
			this.hRate = hRate;
			this.targets = new int[][]{
				{gx, gy, gz}, {gx, gy - 1, gz},
				{gx, gy + 1, gz}, {gx, gy - 2, gz},
				{gx + 1, gy, gz}, {gx - 1, gy, gz}, {gx, gy, gz + 1}, {gx, gy, gz - 1},
				{gx + 1, gy - 1, gz}, {gx - 1, gy - 1, gz}, {gx, gy - 1, gz + 1}, {gx, gy - 1, gz - 1}
			};
		}

		@Override
		public double estimate(int x, int y, int z) {
			int dy = y - gy;
			if (Math.abs(x - gx) + Math.abs(dy < 0 ? dy + 1 : dy) + Math.abs(z - gz) <= 1) return 0.0;
			double best = Double.POSITIVE_INFINITY;
			for (int[] t : targets) {
				double e = octileTicks(x - t[0], z - t[2], hRate) + verticalTicks(y, t[1]);
				if (e < best) best = e;
			}
			return best;
		}
	}

	private record ColumnH(int gx, int gz, double hRate) implements Prepared {
		@Override
		public double estimate(int x, int y, int z) {
			return (x == gx && z == gz) ? 0.0 : octileTicks(x - gx, z - gz, hRate);
		}
	}

	/** 往前推進一格至少要水平走一格(斜走一步推進最多 1.41 格，花的也是 1.41 格的時間)。 */
	private record AheadH(Goal.Ahead goal, double hRate) implements Prepared {
		@Override
		public double estimate(int x, int y, int z) {
			return goal.distance(x, y, z) * hRate;
		}
	}

	private record NearColumnH(int gx, int gz, int range, double hRate) implements Prepared {
		@Override
		public double estimate(int x, int y, int z) {
			long dx = (long) x - gx, dz = (long) z - gz;
			if (dx * dx + dz * dz <= (long) range * range) return 0.0;
			return Math.max(0.0, Math.hypot(dx, dz) - range) * hRate;
		}
	}

	private static final class AwayH implements Prepared {
		private final Goal.Away goal;
		private final double reqDist;
		private final double hRate;

		AwayH(Goal.Away goal, double hRate) {
			this.goal = goal;
			// Goal.Away.reached 以 (int)(distance*distance) 為平方門檻
			int minSq = (int) (goal.distance() * goal.distance());
			this.reqDist = minSq <= 0 ? 0.0 : Math.sqrt(minSq);
			this.hRate = hRate;
		}

		@Override
		public double estimate(int x, int y, int z) {
			if (goal.reached(x, y, z)) return 0.0;
			double missing = 0.0;
			for (Goal.Spot s : goal.from()) {
				double d = reqDist - Math.hypot(x - s.x(), z - s.z());
				if (d > missing) missing = d;
			}
			return missing * hRate;
		}
	}

	private static final class LandingH implements Prepared {
		private final Goal.Landing goal;
		private final double hRate;
		private final int minX, maxX, minY, maxY, minZ, maxZ;

		LandingH(Goal.Landing goal, double hRate) {
			this.goal = goal;
			this.hRate = hRate;
			int x0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE;
			int y0 = Integer.MAX_VALUE, y1 = Integer.MIN_VALUE;
			int z0 = Integer.MAX_VALUE, z1 = Integer.MIN_VALUE;
			for (long k : goal.cells()) {
				int x = unpackX(k);
				int y = unpackY(k);
				int z = unpackZ(k);
				if (x < x0) x0 = x;
				if (x > x1) x1 = x;
				if (y < y0) y0 = y;
				if (y > y1) y1 = y;
				if (z < z0) z0 = z;
				if (z > z1) z1 = z;
			}
			this.minX = x0;
			this.maxX = x1;
			this.minY = y0;
			this.maxY = y1;
			this.minZ = z0;
			this.maxZ = z1;
		}

		@Override
		public double estimate(int x, int y, int z) {
			if (goal.isEmpty()) return Double.POSITIVE_INFINITY;
			if (goal.reached(x, y, z)) return 0.0;
			int dx = x < minX ? minX - x : (x > maxX ? x - maxX : 0);
			int dz = z < minZ ? minZ - z : (z > maxZ ? z - maxZ : 0);
			double vert = 0.0;
			if (y < minY) vert = NavCosts.ascentLowerBoundTicks(minY - y);
			else if (y > maxY) vert = NavCosts.descentLowerBoundTicks(y - maxY);
			return octileTicks(dx, dz, hRate) + vert;
		}

		private static int unpackX(long k) {
			return (int) (k >> 38);
		}

		private static int unpackY(long k) {
			return (int) (k << 52 >> 52);
		}

		private static int unpackZ(long k) {
			return (int) (k << 26 >> 38);
		}
	}

	private record AnyOfH(Prepared[] parts) implements Prepared {
		@Override
		public double estimate(int x, int y, int z) {
			double best = Double.POSITIVE_INFINITY;
			for (Prepared p : parts) {
				double v = p.estimate(x, y, z);
				if (v < best) best = v;
			}
			return best;
		}
	}
}
