package blockagent.game.reflex;

import net.minecraft.client.Minecraft;

/** 每 tick 固定執行的監看：不搶佔任務，也不算一種反射。 */
interface Watch {
	/** {@code active} 是正在執行的反射，沒有就是 null。 */
	void tick(Minecraft mc, Reflexes.Kind active);

	/** 使用者暫停：丟掉進行中的狀態。 */
	default void stop() {
	}
}
