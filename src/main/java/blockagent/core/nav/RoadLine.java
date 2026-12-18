package blockagent.core.nav;

/**
 * 開路的直線：起點到目的地依序經過的欄，每一欄和前一欄相鄰(直或斜，8 連通的 Bresenham)，不偏移、不後退。
 * 另外給每一欄一個基準高度：起點到目的地高度連成的斜線(目的地沒有高度時照起點的高度)。
 */
public final class RoadLine {
	private final int[] xs;
	private final int[] zs;
	private final double fromY;
	private final double toY;

	/**
	 * 從 {@code road} 的起點排到目的地。兩端對調排出來的是同一串欄(倒過來)：一律從座標較小的一端畫，回程走的就是去程開的那一條。
	 */
	public RoadLine(Goal.Road road) {
		int ax = road.fromX(), az = road.fromZ(), bx = road.toX(), bz = road.toZ();
		boolean flip = bx < ax || bx == ax && bz < az;
		if (flip) {
			ax = road.toX();
			az = road.toZ();
			bx = road.fromX();
			bz = road.fromZ();
		}
		int dx = Math.abs(bx - ax), dz = Math.abs(bz - az);
		int n = Math.max(dx, dz) + 1;
		xs = new int[n];
		zs = new int[n];
		int sx = Integer.signum(bx - ax), sz = Integer.signum(bz - az);
		int x = ax, z = az, err = dx - dz;
		for (int i = 0; i < n; i++) {
			int at = flip ? n - 1 - i : i;
			xs[at] = x;
			zs[at] = z;
			int e2 = 2 * err;
			// 8 連通：兩個方向該前進的同一步一起前進(斜一格)
			if (e2 > -dz) {
				err -= dz;
				x += sx;
			}
			if (e2 < dx) {
				err += dx;
				z += sz;
			}
		}
		fromY = road.fromY();
		toY = road.toY() == null ? road.fromY() : road.toY();
	}

	/** 欄數(含起點與目的地)。 */
	public int size() {
		return xs.length;
	}

	public int x(int i) {
		return xs[i];
	}

	public int z(int i) {
		return zs[i];
	}

	/** 第 {@code i} 欄的基準高度。 */
	public double baseY(int i) {
		return xs.length == 1 ? toY : fromY + (toY - fromY) * i / (xs.length - 1);
	}

	/**
	 * (x, z) 是斜向兩欄(第 i 欄到第 i+1 欄)之間的轉角欄(開路斜向走不了、改走兩步正向時站的那一格，見 {@code RoadPlanner})：
	 * 回 i，讓下一步正向走到第 i+1 欄；不是轉角回 -1。
	 */
	public int cornerBefore(int x, int z) {
		for (int i = 0; i + 1 < xs.length; i++) {
			if (xs[i] == xs[i + 1] || zs[i] == zs[i + 1]) continue;
			if (x == xs[i + 1] && z == zs[i] || x == xs[i] && z == zs[i + 1]) return i;
		}
		return -1;
	}

	/** (x, z) 是第幾欄；不在線上回 -1。 */
	public int indexOf(int x, int z) {
		for (int i = 0; i < xs.length; i++) {
			if (xs[i] == x && zs[i] == z) return i;
		}
		return -1;
	}
}
