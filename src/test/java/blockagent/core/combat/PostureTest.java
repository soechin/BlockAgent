package blockagent.core.combat;

import blockagent.core.combat.Posture.Stance;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 態勢的情境表：每一列是一個局面與該有的態勢。「底線」是絕對不能錯的，其餘是偏好。 */
class PostureTest {
	/** 一個局面；預設是滿血、吃飽、四下無人。 */
	private static final class Case implements Posture.Facts {
		private double hp = 20;
		private boolean threatened;
		private boolean cannotOutrun;
		private boolean retreatUnavailable;
		private boolean busy;
		private boolean threatToFight;
		private boolean hostileClose;
		private int food = 20;
		private boolean poisoned;
		private boolean hasFood = true;
		private boolean taskEatsByItself;
		private boolean usingItem;

		static Case calm() {
			return new Case();
		}

		Case withHp(double v) {
			hp = v;
			return this;
		}

		/** 附近有會打過來的東西。 */
		Case withThreatened() {
			threatened = true;
			return this;
		}

		Case withCannotOutrun() {
			cannotOutrun = true;
			return this;
		}

		Case withRetreatUnavailable() {
			retreatUnavailable = true;
			return this;
		}

		Case withBusy() {
			busy = true;
			return this;
		}

		/** 自衛挑得出要處理的對象。 */
		Case withThreatToFight() {
			threatToFight = true;
			return this;
		}

		Case withHostileClose() {
			hostileClose = true;
			return this;
		}

		Case withFood(int v) {
			food = v;
			return this;
		}

		Case withPoisoned() {
			poisoned = true;
			return this;
		}

		Case withoutFood() {
			hasFood = false;
			return this;
		}

		Case withTaskEatsByItself() {
			taskEatsByItself = true;
			return this;
		}

		Case withUsingItem() {
			usingItem = true;
			return this;
		}

		@Override
		public double hp() {
			return hp;
		}

		@Override
		public double stopHp() {
			return 8;
		}

		@Override
		public boolean threatened() {
			return threatened;
		}

		@Override
		public boolean cannotOutrun() {
			return cannotOutrun;
		}

		@Override
		public boolean retreatUnavailable() {
			return retreatUnavailable;
		}

		@Override
		public boolean busy() {
			return busy;
		}

		@Override
		public boolean threatToFight() {
			return threatToFight;
		}

		@Override
		public boolean hostileClose() {
			return hostileClose;
		}

		@Override
		public int food() {
			return food;
		}

		@Override
		public boolean poisoned() {
			return poisoned;
		}

		@Override
		public boolean hasFood() {
			return hasFood;
		}

		@Override
		public boolean taskEatsByItself() {
			return taskEatsByItself;
		}

		@Override
		public boolean usingItem() {
			return usingItem;
		}
	}

	private static void expect(Stance stance, Case c, String what) {
		assertEquals(stance, Posture.of(c), what);
	}

	@Test
	void retreatIsForLowHealthUnderThreatWhenEscapeIsPossible() {
		expect(Stance.RETREAT, Case.calm().withHp(8).withThreatened(), "底線：血到停手線、有威脅、跑得掉 → 退");
		expect(Stance.RETREAT, Case.calm().withHp(8).withThreatened().withThreatToFight(), "底線：有得打也一樣，血到停手線就先退");
		expect(Stance.RETREAT, Case.calm().withHp(3).withThreatened().withHostileClose().withFood(6), "底線：又餓又殘、怪在旁邊 → 先退，不在怪旁邊吃");
		expect(Stance.CALM, Case.calm().withHp(9).withThreatened(), "血還在停手線以上、沒有該處理的對象 → 不退");
		expect(Stance.FIGHT, Case.calm().withHp(8).withThreatened().withThreatToFight().withHostileClose().withCannotOutrun(),
			"底線：跑不掉 → 不背對牠逃，留下來打");
		expect(Stance.FIGHT, Case.calm().withHp(8).withThreatened().withThreatToFight().withHostileClose().withRetreatUnavailable(),
			"剛因為回不了血放棄撤退 → 不馬上再撤");
	}

	@Test
	void fightIsForAThreatWorthHandling() {
		expect(Stance.FIGHT, Case.calm().withThreatened().withThreatToFight(), "滿血、有該處理的對象 → 打");
		expect(Stance.FIGHT, Case.calm().withThreatToFight().withFood(6), "又餓又有對象 → 先打，打完再吃");
		expect(Stance.CALM, Case.calm().withThreatened(), "附近有怪但沒有一隻該處理(隔牆、冷卻中、任務說不理) → 繼續做事");
	}

	@Test
	void unfinishedActionIsFinishedBeforeRetreating() {
		expect(Stance.FIGHT, Case.calm().withHp(8).withThreatened().withThreatToFight().withBusy().withUsingItem(),
			"底線：舉著盾擋快爆的苦力怕 → 擋完才退，這段時間照打");
		expect(Stance.CALM, Case.calm().withHp(8).withThreatened().withBusy().withUsingItem(), "一口食物吃到一半、沒有該處理的對象 → 吃完才退");
		expect(Stance.CALM, Case.calm().withHp(8).withThreatened().withBusy().withFood(6), "等手上的動作做完的這段時間 → 不另外開吃");
	}

	@Test
	void recoverNeedsAQuietMomentAndAReason() {
		expect(Stance.RECOVER, Case.calm().withFood(14), "餓了、附近沒怪 → 吃");
		expect(Stance.CALM, Case.calm().withFood(15), "還不餓 → 不吃");
		expect(Stance.RECOVER, Case.calm().withHp(8), "血到停手線、四下無人 → 吃回來");
		expect(Stance.RECOVER, Case.calm().withPoisoned(), "中毒 → 吃(蜂蜜瓶)");
		expect(Stance.CALM, Case.calm().withFood(6).withHostileClose(), "底線：怪在進食距離內 → 不吃");
		expect(Stance.CALM, Case.calm().withFood(6).withoutFood(), "沒有適合的食物 → 沒得吃");
		expect(Stance.CALM, Case.calm().withFood(6).withUsingItem(), "手上正在用別的東西 → 不打斷");
		expect(Stance.CALM, Case.calm().withHp(8).withTaskEatsByItself(), "戰鬥任務會自己找空檔吃 → 血少時不插進來搶著吃");
		expect(Stance.RECOVER, Case.calm().withHp(8).withFood(10).withTaskEatsByItself(), "任務自己會吃，但真的餓了 → 還是吃");
	}

	@Test
	void retreatComesBeforeRecover() {
		expect(Stance.RETREAT, Case.calm().withHp(8).withThreatened().withFood(6), "射手在遠處看著、附近沒怪、又餓 → 先退到牠看不到的地方");
		expect(Stance.RECOVER, Case.calm().withHp(8).withThreatened().withCannotOutrun().withFood(6), "跑不掉但怪還沒到進食距離 → 趁現在吃");
		expect(Stance.RECOVER, Case.calm().withHp(8).withThreatened().withRetreatUnavailable(), "撤退被關掉、射手在遠處、附近沒怪 → 照樣吃回來");
	}
}
