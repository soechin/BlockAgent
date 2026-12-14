package blockagent.core.body;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * 身體的通道現在讓給誰：反射接手時拿走它宣告的通道，結束時還回來；沒被拿走的任務照常用。
 * 出口({@code Hands}、{@code Body}、導航的目標、視角)在動作前問 {@link #need}：任務在自己那一輪要用被拿走的通道就中斷那一輪。
 * 只在 client thread 使用。
 */
public final class Claims {
	private Set<Channel> taken = Channel.NONE;
	private boolean taskTurn;

	/** 反射接手這些通道。 */
	public void take(Set<Channel> channels) {
		taken = channels;
	}

	/** 反射結束或被停下：通道全部還回來。 */
	public void giveBack() {
		taken = Channel.NONE;
	}

	/** 反射拿著的通道。 */
	public Set<Channel> taken() {
		return taken;
	}

	/** 反射沒拿走的通道。 */
	public Set<Channel> free() {
		if (taken.isEmpty()) return Channel.ALL;
		Set<Channel> rest = EnumSet.allOf(Channel.class);
		rest.removeAll(taken);
		return Collections.unmodifiableSet(rest);
	}

	/** 任務的那一輪開始({@code true})與結束({@code false})；其餘時間說話的是反射與進入點，不受限制。 */
	public void taskTurn(boolean on) {
		taskTurn = on;
	}

	/** 現在是不是任務的那一輪(供 {@code Walks.go} 記錄該趟導航的身分)。 */
	public boolean isTaskTurn() {
		return taskTurn;
	}

	/** 出口在動作前呼叫：任務這一輪要用反射拿著的通道時丟出 {@link Preempted}。 */
	public void need(Channel channel) {
		if (taskTurn && taken.contains(channel)) throw new Preempted(channel);
	}
}
