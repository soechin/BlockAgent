package blockagent.core.entity;

/** 掉落物歸屬的共用數值：打倒、宰殺、剪下之後，哪些新出現的物品算這一下掉的。 */
public final class Loot {
	/**
	 * 打倒(或剪下)後多久內在旁邊生成的物品算這一下的掉落物(1 秒)。伺服器在死亡的同一次處理裡就生成掉落物
	 * (javap 26.3 {@code LivingEntity.die} 呼叫 {@code dropAllDeathLoot})，客戶端晚一兩個 tick 看到；設計取捨：留到 1 秒涵蓋延遲高的連線，放寬可能誤收別人剛丟的東西。
	 */
	public static final int SPAWN_TICKS = 20;
	/**
	 * 離目標多遠內生成的物品算牠的掉落物(格的平方)。掉落物生成在實體的位置，水平初速每 tick 最多 0.1 格、往上 0.2
	 * (javap 26.3 {@code ItemEntity} 建構式：{@code random * 0.2 - 0.1})，落地前飄不到 2 格。
	 * 設計取捨：取 2.5 格，另含半格的中心偏差與客戶端位置落後；放寬可能誤收附近其他掉落物。
	 */
	public static final double RADIUS_SQUARED = 2.5 * 2.5;

	private Loot() {
	}
}
