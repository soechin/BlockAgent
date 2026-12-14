package blockagent.core.nav;

/**
 * 方塊本地座標([0, 1]^3，柵欄等超過 1 格高者 maxY 可大於 1)的軸對齊碰撞箱。
 * 供 {@link Cell} 與 {@code core/nav} 做純邏輯碰撞與淨空判斷，不引用 Minecraft 的 {@code AABB}。
 */
public record Box3(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
	public static final Box3 FULL = new Box3(0.0, 0.0, 0.0, 1.0, 1.0, 1.0);

	/** 此箱子平移 (ox, oy, oz) 後是否與世界座標箱子 (ax0..ax1, ay0..ay1, az0..az1) 嚴格重疊。 */
	public boolean intersectsShifted(int ox, int oy, int oz,
									 double ax0, double ay0, double az0,
									 double ax1, double ay1, double az1) {
		return ox + minX < ax1 && ox + maxX > ax0
			&& oy + minY < ay1 && oy + maxY > ay0
			&& oz + minZ < az1 && oz + maxZ > az0;
	}
}
