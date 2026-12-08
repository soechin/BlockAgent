package blockagent.core.portal;

/**
 * 終界之眼的飛向計算(docs/SPEC.md S4.2m)。純座標計算，不碰遊戲物件。
 * 原版的眼睛初速為 0、水平速度一直指向目標，所以從生成點到最後位置的水平方向就是要塞的方向；
 * 兩次從不同地點丟出的方向線交叉，就是要塞的估計位置。
 * 方位角 bearing：0 = 北(-z)、90 = 東(+x)，順時針，跟 {@code Fmt.compass} 一致。
 */
public final class EyeTrack {
	/** 還沒有估計位置時，第二次丟擲建議走到的垂直偏移距離。 */
	public static final int SIDE_DIST = 150;
	/** 兩次丟擲的起點至少要相隔這麼遠才拿來交叉。 */
	public static final double MIN_BASELINE = 64;
	/** 兩條方向線至少須有這個交角(度)。 */
	public static final double MIN_ANGLE_DEG = 1;
	/** 水平移動不到這麼遠時方向不可靠(眼睛幾乎直直往下鑽)。 */
	public static final double MIN_TRAVEL = 0.5;

	/** 一次丟擲：起點水平座標與方位角(度)。 */
	public record Throw(double x, double z, double bearing) {}

	public enum Rejection {SHORT_BASELINE, SMALL_ANGLE, BEHIND_START}

	public record Crossing(int x, int z, Rejection rejection) {
		private static Crossing reject(Rejection reason) {
			return new Crossing(0, 0, reason);
		}
	}

	private EyeTrack() {
	}

	/** 從 (fx,fz) 往 (tx,tz) 的方位角(0–360)；水平移動不到 {@link #MIN_TRAVEL} 回傳 NaN。 */
	public static double bearing(double fx, double fz, double tx, double tz) {
		double dx = tx - fx, dz = tz - fz;
		if (dx * dx + dz * dz < MIN_TRAVEL * MIN_TRAVEL) return Double.NaN;
		double ang = Math.toDegrees(Math.atan2(dx, -dz));
		return ang < 0 ? ang + 360 : ang;
	}

	/** 方位角換成八方位。 */
	public static String compass(double bearing) {
		String[] dirs = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
		return dirs[(int) Math.round(bearing / 45) % 8];
	}

	/** 眼睛最後比起點低：離要塞不到 12 格時原版會直接飛向要塞(往下鑽)，遠的時候會往上飄 8 格。 */
	public static boolean dove(double fromY, double endY) {
		return endY < fromY - 0.5;
	}

	/** 從起點往方向線的右手邊(方位角 +90°)偏 dist 格的點，給第二次丟擲用。@return {x, z} */
	public static int[] side(Throw t, double dist) {
		double rad = Math.toRadians(t.bearing() + 90);
		return new int[]{(int) Math.round(t.x() + Math.sin(rad) * dist), (int) Math.round(t.z() - Math.cos(rad) * dist)};
	}

	/** 回報前方交點或拒絕原因。 */
	public static Crossing intersect(Throw a, Throw b) {
		double bx = b.x() - a.x(), bz = b.z() - a.z();
		if (bx * bx + bz * bz < MIN_BASELINE * MIN_BASELINE) return Crossing.reject(Rejection.SHORT_BASELINE);
		double ra = Math.toRadians(a.bearing()), rb = Math.toRadians(b.bearing());
		double ax = Math.sin(ra), az = -Math.cos(ra);
		double cx = Math.sin(rb), cz = -Math.cos(rb);
		double cross = ax * cz - az * cx;
		if (Math.abs(cross) < Math.sin(Math.toRadians(MIN_ANGLE_DEG))) return Crossing.reject(Rejection.SMALL_ANGLE);
		double s = (bx * cz - bz * cx) / cross;
		double t = (bx * az - bz * ax) / cross;
		if (s <= 0 || t <= 0) return Crossing.reject(Rejection.BEHIND_START);
		return new Crossing((int) Math.round(a.x() + ax * s), (int) Math.round(a.z() + az * s), null);
	}

	public static int[] longerSide(Throw previous, Throw latest) {
		double direction = Math.toRadians(latest.bearing());
		double lateral = Math.abs((latest.x() - previous.x()) * Math.cos(direction)
			+ (latest.z() - previous.z()) * Math.sin(direction));
		return side(latest, 2 * Math.max(SIDE_DIST, lateral));
	}
}
