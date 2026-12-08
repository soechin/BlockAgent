package blockagent.core.items;

import java.util.List;

/**
 * 站哪裡撿得到地上的掉落物。原版 {@code Player.aiStep} 每 tick 撿起與「玩家碰撞箱水平各放大 {@link #REACH_XZ}、
 * 上下各放大 {@link #REACH_Y}」相交的物品(javap 26.3：不在載具上時 {@code AABB.inflate(1.0, 0.5, 1.0)})，
 * 所以不必站上掉落物那一格，站在旁邊一格就撿得到。
 */
public final class PickupReach {
	/** 撿取範圍水平放大量(原版，見類別說明)。 */
	public static final double REACH_XZ = 1.0;
	/** 撿取範圍上下放大量(原版，見類別說明)。 */
	public static final double REACH_Y = 0.5;
	/** 玩家站立碰撞箱寬、高(javap 26.3 {@code Avatar.STANDING_DIMENSIONS = scalable(0.6f, 1.8f)})。 */
	public static final double PLAYER_WIDTH = 0.6, PLAYER_HEIGHT = 1.8;
	/** 掉落物碰撞箱邊長(javap 26.3 {@code EntityTypes.ITEM sized(0.25f, 0.25f)})。 */
	public static final double ITEM_SIZE = 0.25;
	/**
	 * 估算時假設站在格子正中央，實際停的位置會偏一點：Baritone 一進目標格就停，最多偏到碰撞箱貼著格邊
	 * (半格減半個碰撞箱 = 0.2 格；幾何推導)。
	 */
	public static final double MARGIN = 0.5 - PLAYER_WIDTH / 2;

	private PickupReach() {
	}

	/** 一格座標(腳下站的那一格)。 */
	public record Cell(int x, int y, int z) {
	}

	/** 站在 {@code feet} 這格(任何位置)都撿得到底部中心在 (ix, iy, iz) 的掉落物。 */
	public static boolean reaches(Cell feet, double ix, double iy, double iz) {
		double half = PLAYER_WIDTH / 2 + REACH_XZ + ITEM_SIZE / 2 - MARGIN;
		double cx = feet.x() + 0.5, cz = feet.z() + 0.5;
		if (Math.abs(ix - cx) >= half || Math.abs(iz - cz) >= half) return false;
		// 掉落物碰撞箱 [iy, iy + ITEM_SIZE] 與放大後的玩家碰撞箱 [y - REACH_Y, y + PLAYER_HEIGHT + REACH_Y] 相交
		return iy + ITEM_SIZE > feet.y() - REACH_Y && iy < feet.y() + PLAYER_HEIGHT + REACH_Y;
	}

	/** 站得住的格子裡撿得到這個掉落物的那些(順序不變)。 */
	public static List<Cell> spots(List<Cell> standable, double ix, double iy, double iz) {
		return standable.stream().filter(c -> reaches(c, ix, iy, iz)).toList();
	}
}
