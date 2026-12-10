package blockagent.core.entity;

/** 掉落物歸屬的共用數值：打倒、宰殺、剪下之後，哪些新出現的物品算這一下掉的。 */
public final class Loot {
	/** 打倒(或剪下)後多久內在旁邊生成的物品算這一下的掉落物(1 秒；經驗值，涵蓋伺服器同步延遲)。 */
	public static final int SPAWN_TICKS = 20;
	/** 離目標多遠內生成的物品算牠的掉落物(格的平方；經驗值，原版掉落物生成時帶的初速飛不出這個範圍)。 */
	public static final double RADIUS_SQUARED = 2.5 * 2.5;

	private Loot() {
	}
}
