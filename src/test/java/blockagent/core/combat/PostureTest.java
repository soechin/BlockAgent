package blockagent.core.combat;

import blockagent.core.combat.Posture.Stance;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 態勢的情境表：每一列是一個局面與該有的態勢。「底線」是絕對不能錯的，其餘是偏好。 */
class PostureTest {
	/** 一個局面；預設是滿血、吃飽、四下無人。 */
	private record Case(double hp, double stopHp, boolean threatened, boolean cannotOutrun, boolean retreatUnavailable, boolean hostileClose,
		int food, boolean poisoned, boolean hasFood, boolean taskEatsByItself, boolean usingItem) implements Posture.Facts {
		static Case calm() {
			return new Case(20, 8, false, false, false, false, 20, false, true, false, false);
		}

		Case withHp(double v) {
			return new Case(v, stopHp, threatened, cannotOutrun, retreatUnavailable, hostileClose, food, poisoned, hasFood, taskEatsByItself, usingItem);
		}

		Case withThreatened() {
			return new Case(hp, stopHp, true, cannotOutrun, retreatUnavailable, hostileClose, food, poisoned, hasFood, taskEatsByItself, usingItem);
		}

		Case withCannotOutrun() {
			return new Case(hp, stopHp, threatened, true, retreatUnavailable, hostileClose, food, poisoned, hasFood, taskEatsByItself, usingItem);
		}

		Case withRetreatUnavailable() {
			return new Case(hp, stopHp, threatened, cannotOutrun, true, hostileClose, food, poisoned, hasFood, taskEatsByItself, usingItem);
		}

		Case withHostileClose() {
			return new Case(hp, stopHp, threatened, cannotOutrun, retreatUnavailable, true, food, poisoned, hasFood, taskEatsByItself, usingItem);
		}

		Case withFood(int v) {
			return new Case(hp, stopHp, threatened, cannotOutrun, retreatUnavailable, hostileClose, v, poisoned, hasFood, taskEatsByItself, usingItem);
		}

		Case withPoisoned() {
			return new Case(hp, stopHp, threatened, cannotOutrun, retreatUnavailable, hostileClose, food, true, hasFood, taskEatsByItself, usingItem);
		}

		Case withoutFood() {
			return new Case(hp, stopHp, threatened, cannotOutrun, retreatUnavailable, hostileClose, food, poisoned, false, taskEatsByItself, usingItem);
		}

		Case withTaskEatsByItself() {
			return new Case(hp, stopHp, threatened, cannotOutrun, retreatUnavailable, hostileClose, food, poisoned, hasFood, true, usingItem);
		}

		Case withUsingItem() {
			return new Case(hp, stopHp, threatened, cannotOutrun, retreatUnavailable, hostileClose, food, poisoned, hasFood, taskEatsByItself, true);
		}
	}

	private static void expect(Stance stance, Case c, String what) {
		assertEquals(stance, Posture.of(c), what);
	}

	@Test
	void retreatIsForLowHealthUnderThreatWhenEscapeIsPossible() {
		expect(Stance.RETREAT, Case.calm().withHp(8).withThreatened(), "底線：血到停手線、有威脅、跑得掉 → 退");
		expect(Stance.RETREAT, Case.calm().withHp(3).withThreatened().withHostileClose().withFood(6), "底線：又餓又殘、怪在旁邊 → 先退，不在怪旁邊吃");
		expect(Stance.FIGHT, Case.calm().withHp(9).withThreatened(), "血還在停手線以上 → 不退");
		expect(Stance.FIGHT, Case.calm().withHp(8).withThreatened().withHostileClose().withCannotOutrun(), "底線：跑不掉 → 不背對牠逃，留下來打");
		expect(Stance.FIGHT, Case.calm().withHp(8).withThreatened().withHostileClose().withRetreatUnavailable(), "剛因為回不了血放棄撤退 → 不馬上再撤");
	}

	@Test
	void recoverNeedsAQuietMomentAndAReason() {
		expect(Stance.RECOVER, Case.calm().withFood(14), "餓了、附近沒怪 → 吃");
		expect(Stance.FIGHT, Case.calm().withFood(15), "還不餓 → 不吃");
		expect(Stance.RECOVER, Case.calm().withHp(8), "血到停手線、四下無人 → 吃回來");
		expect(Stance.RECOVER, Case.calm().withPoisoned(), "中毒 → 吃(蜂蜜瓶)");
		expect(Stance.FIGHT, Case.calm().withFood(6).withHostileClose(), "底線：怪在進食距離內 → 不吃");
		expect(Stance.FIGHT, Case.calm().withFood(6).withoutFood(), "沒有適合的食物 → 沒得吃");
		expect(Stance.FIGHT, Case.calm().withFood(6).withUsingItem(), "手上正在用別的東西 → 不打斷");
		expect(Stance.FIGHT, Case.calm().withHp(8).withTaskEatsByItself(), "戰鬥任務會自己找空檔吃 → 血少時不插進來搶著吃");
		expect(Stance.RECOVER, Case.calm().withHp(8).withFood(10).withTaskEatsByItself(), "任務自己會吃，但真的餓了 → 還是吃");
	}

	@Test
	void retreatComesBeforeRecover() {
		expect(Stance.RETREAT, Case.calm().withHp(8).withThreatened().withFood(6), "射手在遠處看著、附近沒怪、又餓 → 先退到牠看不到的地方");
		expect(Stance.RECOVER, Case.calm().withHp(8).withThreatened().withCannotOutrun().withFood(6), "跑不掉但怪還沒到進食距離 → 趁現在吃");
		expect(Stance.RECOVER, Case.calm().withHp(8).withThreatened().withRetreatUnavailable(), "撤退被關掉、射手在遠處、附近沒怪 → 照樣吃回來");
	}
}
