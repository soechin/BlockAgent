package blockagent.game.step;

import blockagent.core.body.Channel;
import blockagent.core.result.Outcome;
import java.util.Set;
import net.minecraft.client.Minecraft;

/**
 * 任務的一步。每 tick 呼叫一次 {@link #tick}：還沒做完回傳 {@link Outcome#PENDING}，做完回傳成功或失敗。
 *
 * <p>步驟自己數 tick，任務被反射暫停時不會被呼叫，所以計時自然停住，不需要平移時間戳。
 * 做到哪裡(還剩幾批、輪到第幾個目標)記在任務上；步驟本身隨時可以丟掉重來，見 {@link #release}。
 */
@FunctionalInterface
public interface Step {
	Outcome tick(Minecraft mc);

	/**
	 * 放棄這一次並放開手上的東西(停下尋路…)。反射接手或任務結束時呼叫。
	 * 之後再被 {@link #tick} 就從頭開始，所以每一步要嘛先看「要的結果是不是已經成立」，要嘛放在會重新產生的 {@link Steps#defer}、{@link Steps#loop} 裡。
	 */
	default void release(Minecraft mc) {
	}

	/** 這一步現在是不是在走路(脫困反射只看會走路的任務)。 */
	default boolean moving() {
		return false;
	}

	/**
	 * 這一步現在用到身體的哪些通道。沒有宣告就是全部：反射要用任何一個通道，這一步都會被放棄。
	 * 確定只用一部分的步驟(例如空著手走路)用 {@link Steps#using} 宣告，反射拿走其餘的通道時它照常進行。
	 */
	default Set<Channel> uses() {
		return Channel.ALL;
	}
}
