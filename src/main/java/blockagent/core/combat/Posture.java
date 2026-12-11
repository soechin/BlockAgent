package blockagent.core.combat;

/**
 * 受威脅時的態勢：退、打、恢復、沒事。撤退、自衛與進食三個反射何時接手都由這裡決定，「血少了該跑、該吃還是該留下來打」只寫這一處。
 * <p>
 * 先後順序就是優先序：血到停手線、附近有威脅、跑得掉 → 退；有該處理的對象 → 打；附近沒有怪、需要吃而且有得吃 → 恢復；其餘沒事。
 */
public final class Posture {
	/** 飢餓度到這裡就吃(SPEC §8 反射表的進食條件)：趁還能自然回血(≥ 18)與衝刺(> 6)之前補上。 */
	public static final int HUNGRY_FOOD = 14;

	public enum Stance {
		/** 沒事：繼續做原本的事。 */
		CALM,
		/** 留在原地打：有要處理的對象(自衛)。 */
		FIGHT,
		/** 撤退：離開威脅、回血後再回來。 */
		RETREAT,
		/** 恢復：趁附近沒有怪吃東西。 */
		RECOVER
	}

	/** 判斷要看的事實。比較貴的(掃威脅、找食物)輪到才問，前面的條件不成立就不會問到。 */
	public interface Facts {
		double hp();

		/** 停手線：血到這裡就不再硬打。 */
		double stopHp();

		/** 附近有會打過來的東西：近處的怪、看得到自己的射手。 */
		boolean threatened();

		/** 跑不掉：附近有跟自己差不多快的近戰怪，或會瞬移的。 */
		boolean cannotOutrun();

		/** 現在不撤：撤退反射被關掉，或剛因為回不了血放棄撤退、之後還沒再被打。 */
		boolean retreatUnavailable();

		/** 手上有做到一半不能打斷的動作(一口食物、舉盾擋爆)。 */
		boolean busy();

		/** 有該處理的對象：自衛開著，而且挑得出一隻。 */
		boolean threatToFight();

		/** 進食距離內有怪。 */
		boolean hostileClose();

		int food();

		boolean poisoned();

		/** 身上有現在適合吃的東西。 */
		boolean hasFood();

		/** 進行中的任務會自己依停手線找空檔吃(戰鬥任務)。 */
		boolean taskEatsByItself();

		boolean usingItem();
	}

	private Posture() {
	}

	public static Stance of(Facts f) {
		boolean low = f.hp() <= f.stopHp();
		// 跑不掉時不背對牠逃，留下來正面打、邊打邊找空檔吃；剛放棄過撤退也不馬上再撤
		boolean shouldRetreat = low && !f.retreatUnavailable() && f.threatened() && !f.cannotOutrun();
		// 該退但手上的動作做到一半：先做完(放下再舉盾要重新預熱、吃到一半的那一口會白吃)，這段時間有對象照打，不另外開吃
		if (shouldRetreat && !f.busy()) return Stance.RETREAT;
		if (f.threatToFight()) return Stance.FIGHT;
		if (!shouldRetreat && !f.usingItem() && !f.hostileClose() && needsFood(f, low) && f.hasFood()) return Stance.RECOVER;
		return Stance.CALM;
	}

	/** 餓了、中毒(吃蜂蜜瓶解)，或血到停手線而任務不會自己吃。 */
	private static boolean needsFood(Facts f, boolean low) {
		return f.food() <= HUNGRY_FOOD || low && !f.taskEatsByItself() || f.poisoned();
	}
}
