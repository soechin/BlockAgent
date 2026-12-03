package blockagent.core;

/**
 * 副手的不死圖騰剛被用掉(上一 tick 還拿著，這一 tick 副手空了)，背包還有就要馬上補一顆上去。
 * 原版觸發時從拿著圖騰的那隻手扣 1 個(javap 26.3 {@code LivingEntity.checkTotemDeathProtection})，副手一顆就變空。
 * 中間有沒看到的 tick(工作階段暫停時使用者自己玩)不算用掉，免得把使用者自己拿下來的圖騰又換回去。
 */
public final class TotemWatch {
	/** {@code justUsed}：這一 tick 才發現圖騰被用掉；{@code refill}：現在要從背包換一顆到副手。 */
	public record Step(boolean justUsed, boolean refill) {}

	private boolean hadTotem;
	private boolean pending;
	private long lastTick = Long.MIN_VALUE;

	public Step tick(long tick, boolean offhandTotem, boolean offhandEmpty, boolean spareInInventory) {
		boolean contiguous = lastTick != Long.MIN_VALUE && tick == lastTick + 1;
		lastTick = tick;
		boolean justUsed = contiguous && hadTotem && offhandEmpty;
		if (justUsed) pending = true;
		if (!contiguous || !offhandEmpty || !spareInInventory) pending = false;
		hadTotem = offhandTotem;
		return new Step(justUsed, pending);
	}
}
