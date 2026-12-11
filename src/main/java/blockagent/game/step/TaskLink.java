package blockagent.game.step;

import blockagent.core.body.Channel;
import blockagent.core.result.ErrorCode;
import blockagent.game.world.TaskPolicy;
import blockagent.game.world.TaskPulse;
import blockagent.game.world.WorldEvents;

import java.util.Set;

/** 反射仲裁要問、要叫任務排程做的事；由任務排程實作。 */
public interface TaskLink {
	/**
	 * 目前任務的摘要。
	 *
	 * @param summary 名稱加進度，寫進反射的紀錄
	 * @param uses    這一 tick 用到身體的哪些通道
	 */
	record Brief(long id, String summary, Set<Channel> uses) {}

	/** 目前任務(被反射暫停時也算)；沒有任務是 null。 */
	Brief brief();

	/** 是否有正在執行(未被反射暫停)的任務。 */
	boolean hasRunningTask();

	/** 正在執行的任務這一 tick 用到身體的哪些通道；沒有任務或已暫停就是都沒用。 */
	Set<Channel> uses();

	/** 被反射打斷而結束(保命、撤退類)。 */
	void interrupt(String reflex);

	/** 反射已確定無法繼續時，回報具體原因及下一步。 */
	void interrupt(ErrorCode code, String reason, String hint);

	/** 反射暫時接手(自衛、進食)，結束後 {@link #resume}。 */
	boolean suspend();

	/** 反射結束：任務下一個 tick 從第一步照當下狀態接著做。 */
	void resume();

	/** 目前任務(被反射暫停時也算)的政策宣告；沒有任務時什麼都不限制。 */
	TaskPolicy policy();

	/** 正在執行(沒被反射暫停)的任務的政策宣告。 */
	TaskPolicy runningPolicy();

	/** 目前任務這一刻的脈搏；沒有任務回傳 null。 */
	TaskPulse pulse();

	/** 目前任務訂閱的世界事件；沒有任務時通知了也沒人聽。 */
	WorldEvents events();
}
