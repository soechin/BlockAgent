package blockagent.game.step;

import blockagent.core.nav.Goal;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

/** 步驟需要任務代辦的事：尋路的目標要掛在任務名下，進度與畫面的歸屬也記在任務上。 */
public interface StepHost {
	/** 開始往 {@code goal} 走。 */
	void walk(Goal goal);

	void haltWalk();

	/** 尋路是否還在進行。 */
	boolean walkActive();

	/** 換了新的走路目標，重新開始記錄最近距離。 */
	void resetApproach();

	/** 離目標更近時記一次進展。 */
	void trackApproach(Minecraft mc, BlockPos target);

	/** 目前開著的容器畫面是不是這個任務開的(使用者自己開的畫面不歸任務管)。 */
	void markOpenedContainer(boolean opened);
}
