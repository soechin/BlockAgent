package blockagent.game.reflex;

import net.minecraft.client.Minecraft;

/**
 * 一種反射：何時接手、每 tick 做什麼、何時結束、結束時任務怎麼辦。
 * 優先序、時限、任務的暫停與恢復、事件與行動記錄都在 {@link Reflexes}。
 */
interface Reflex {
	/**
	 * 這個 tick 要不要接手；回傳 null 表示不用，否則是原因。{@code active} 是正在執行的反射，沒有就是 null。
	 * 撤退、自衛、進食何時接手由 {@link ThreatResponse} 依態勢決定，不覆寫這個方法。
	 */
	default String trigger(Minecraft mc, Reflexes.Kind active) {
		return null;
	}

	/** 接手。{@code taskId} 是受影響的任務(這時已經暫停或取消)，沒有任務是 0。 */
	default void begin(Minecraft mc, long taskId) {
	}

	/** 結束了沒；回傳結束原因，還沒結束回傳 null。{@code ticks} 是接手後第幾個 tick(接手那個 tick 之後從 1 起算)。 */
	String finished(Minecraft mc, int ticks);

	/** 這個 tick 的動作；回傳非 null 表示就以那個原因結束。 */
	default String act(Minecraft mc, int ticks) {
		return null;
	}

	/** 結束：放開自己按著的東西、清掉這一次的狀態，回報做了什麼與任務怎麼辦。 */
	Ending end(Minecraft mc, String how);

	/** 使用者暫停：丟掉進行中的狀態，不回報。 */
	default void stop(Minecraft mc) {
	}

	/** 新的工作階段：跨次的記憶(冷卻、安靜期、累計次數)也清掉。 */
	default void reset() {
	}
}
