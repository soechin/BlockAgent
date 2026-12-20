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
		expect(Stance.CALM, Case.calm().withFood(6).withBusy(), "容器點到一半、游標上還拿著東西 → 點完才吃");
		expect(Stance.CALM, Case.calm().withHp(8).withTaskEatsByItself(), "戰鬥任務會自己找空檔吃 → 血少時不插進來搶著吃");
		expect(Stance.RECOVER, Case.calm().withHp(8).withFood(10).withTaskEatsByItself(), "任務自己會吃，但真的餓了 → 還是吃");
	}

	@Test
	void retreatComesBeforeRecover() {
		expect(Stance.RETREAT, Case.calm().withHp(8).withThreatened().withFood(6), "射手在遠處看著、附近沒怪、又餓 → 先退到牠看不到的地方");
		expect(Stance.RECOVER, Case.calm().withHp(8).withThreatened().withCannotOutrun().withFood(6), "跑不掉但怪還沒到進食距離 → 趁現在吃");
		expect(Stance.RECOVER, Case.calm().withHp(8).withThreatened().withRetreatUnavailable(), "撤退被關掉、射手在遠處、附近沒怪 → 照樣吃回來");
	}

	// ---- 打起來之後(fighting) ----

	/** 一場戰鬥；預設是普通難度、血夠、跑得掉、算下來打得贏，最近的怪 5 格、看得到自己。 */
	private static final class Brawl implements Posture.Brawl {
		private boolean hard;
		private boolean belowRecoverHp;
		private boolean cannotOutrun;
		private boolean worthFighting = true;
		private boolean leavingDeepWater;
		private double nearest = 5;
		private int unseen;

		Brawl with(java.util.function.Consumer<Brawl> change) {
			change.accept(this);
			return this;
		}

		@Override
		public boolean hardDifficulty() {
			return hard;
		}

		@Override
		public boolean belowRecoverHp() {
			return belowRecoverHp;
		}

		@Override
		public boolean cannotOutrun() {
			return cannotOutrun;
		}

		@Override
		public boolean worthFighting() {
			return worthFighting;
		}

		@Override
		public boolean leavingDeepWater() {
			return leavingDeepWater;
		}

		@Override
		public double nearestThreat() {
			return nearest;
		}

		@Override
		public int unseenTicks() {
			return unseen;
		}
	}

	private static Brawl brawl() {
		return new Brawl();
	}

	private static void expect(Stance stance, Stance was, Posture.Terms terms, Brawl b, String what) {
		assertEquals(stance, Posture.fighting(was, terms, b), what);
	}

	@Test
	void givingUpAFightFollowsTheOdds() {
		Posture.Terms defence = Posture.Terms.DEFENCE;
		Posture.Terms hunt = Posture.Terms.HUNT;
		expect(Stance.FIGHT, Stance.FIGHT, defence, brawl(), "打得贏 → 打");
		expect(Stance.RETREAT, Stance.FIGHT, defence, brawl().with(b -> b.worthFighting = false), "底線：自衛算下來不值得打、跑得掉 → 脫身");
		expect(Stance.FIGHT, Stance.FIGHT, defence, brawl().with(b -> {
			b.worthFighting = false;
			b.cannotOutrun = true;
		}), "底線：打不贏但跑不掉 → 不背對牠跑，留下來打");
		expect(Stance.FIGHT, Stance.FIGHT, hunt, brawl().with(b -> b.worthFighting = false), "主動狩獵、血還夠 → 不看勝算照打");
		expect(Stance.RETREAT, Stance.FIGHT, hunt, brawl().with(b -> {
			b.worthFighting = false;
			b.belowRecoverHp = true;
		}), "主動狩獵但血已經掉到回來線以下 → 照勝算收手");
		expect(Stance.RETREAT, Stance.FIGHT, hunt, brawl().with(b -> {
			b.worthFighting = false;
			b.hard = true;
		}), "主動狩獵、困難難度 → 照勝算收手");
	}

	@Test
	void disengagingEndsWhenShakenOffOrCaught() {
		Posture.Terms defence = Posture.Terms.DEFENCE;
		expect(Stance.RETREAT, Stance.RETREAT, defence, brawl(), "還沒甩掉 → 繼續跑");
		expect(Stance.FIGHT, Stance.RETREAT, defence, brawl().with(b -> b.cannotOutrun = true), "底線：被跑不掉的怪追上 → 回頭打");
		expect(Stance.RETREAT, Stance.RETREAT, Posture.Terms.HUNT, brawl().with(b -> b.cannotOutrun = true), "主動狩獵脫身 → 不回頭");
		expect(Stance.RETREAT, Stance.RETREAT, defence, brawl().with(b -> {
			b.cannotOutrun = true;
			b.leavingDeepWater = true;
		}), "只是放棄深水裡的目標 → 沒有東西在追，不回頭");
		expect(Stance.CALM, Stance.RETREAT, defence, brawl().with(b -> b.nearest = 18.5), "最近的怪超過 18 格 → 甩掉了");
		expect(Stance.RETREAT, Stance.RETREAT, defence, brawl().with(b -> b.nearest = 18), "剛好 18 格 → 還沒");
		expect(Stance.CALM, Stance.RETREAT, defence, brawl().with(b -> {
			b.nearest = 13;
			b.unseen = 61;
		}), "躲在 12 格外、3 秒沒被看到 → 甩掉了");
		expect(Stance.RETREAT, Stance.RETREAT, defence, brawl().with(b -> {
			b.nearest = 13;
			b.unseen = 60;
		}), "躲著但還不到 3 秒 → 還沒");
		expect(Stance.RETREAT, Stance.RETREAT, defence, brawl().with(b -> {
			b.hard = true;
			b.nearest = 19;
		}), "困難難度 19 格 → 不夠遠");
		expect(Stance.RETREAT, Stance.RETREAT, defence, brawl().with(b -> {
			b.hard = true;
			b.nearest = 21;
			b.unseen = 5;
		}), "困難難度夠遠但還被盯著 → 還沒");
		expect(Stance.CALM, Stance.RETREAT, defence, brawl().with(b -> {
			b.hard = true;
			b.nearest = 21;
			b.unseen = 20;
		}), "困難難度 20 格外、1 秒沒被看到 → 甩掉了");
	}

	// ---- 撤退接手之後(retreating) ----

	/** 撤退中的局面；預設是普通難度、血 5(停手線 8、回來線 14)、四下無人(射手早就沒看到自己)、吃得飽。 */
	private static final class Flight implements Posture.Withdrawal {
		private double hp = 5;
		private boolean cannotOutrun;
		private boolean hard;
		/** 看得到自己的怪離幾格(沒有是無限遠)。 */
		private double seenAt = Double.MAX_VALUE;
		private double shooterAt = Double.MAX_VALUE;
		/** 最近的怪離幾格(不論看不看得到)。 */
		private double nearestAt = Double.MAX_VALUE;
		private boolean underFire;
		private boolean projectileIncoming;
		private int shooterClearTicks = Posture.SHOOTER_CLEAR_TICKS;
		private int clearTicks;
		private int restingTicks;
		private boolean usingItem;
		private int food = 20;
		private boolean hasFood = true;

		Flight with(java.util.function.Consumer<Flight> change) {
			change.accept(this);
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
		public boolean cannotOutrun() {
			return cannotOutrun;
		}

		@Override
		public boolean hardDifficulty() {
			return hard;
		}

		@Override
		public int seenBy(double range) {
			return seenAt <= range ? 1 : 0;
		}

		@Override
		public int shootersSeeing(double range) {
			return shooterAt <= range ? 1 : 0;
		}

		@Override
		public int within(double range) {
			return Math.min(nearestAt, seenAt) <= range ? 1 : 0;
		}

		@Override
		public boolean underFire() {
			return underFire;
		}

		@Override
		public int shooterClearTicks() {
			return shooterClearTicks;
		}

		@Override
		public boolean projectileIncoming() {
			return projectileIncoming;
		}

		@Override
		public int clearTicks() {
			return clearTicks;
		}

		@Override
		public int restingTicks() {
			return restingTicks;
		}

		@Override
		public boolean usingItem() {
			return usingItem;
		}

		@Override
		public int food() {
			return food;
		}

		@Override
		public boolean hasFood() {
			return hasFood;
		}
	}

	private static Flight flight() {
		return new Flight();
	}

	private static void expect(Stance stance, String ended, Stance was, Flight f, String what) {
		Posture.Next next = Posture.retreating(was, f);
		assertEquals(stance, next.stance(), what);
		assertEquals(ended, next.ended(), what);
	}

	@Test
	void retreatEndsWhenRecoveredOrHopeless() {
		expect(Stance.CALM, "recovered", Stance.RETREAT, flight().with(f -> f.hp = 14), "底線：血回到回來線(停手線 + 6)→ 交回任務");
		expect(Stance.RECOVER, null, Stance.RECOVER, flight().with(f -> f.hp = 13.5), "還差一點 → 繼續回血(遲滯，不在停手線上來回)");
		expect(Stance.FIGHT, "cannot_outrun", Stance.RETREAT, flight().with(f -> f.cannotOutrun = true), "底線：跑到一半才發現跑不掉 → 交給自衛");
		expect(Stance.CALM, "recovered", Stance.RETREAT, flight().with(f -> {
			f.hp = 14;
			f.cannotOutrun = true;
		}), "已經回到回來線 → 交回任務(之後由平時的態勢決定打不打)");
		java.util.function.Consumer<Flight> starving = f -> {
			f.restingTicks = 201;
			f.food = 17;
			f.hasFood = false;
		};
		expect(Stance.CALM, "cannot_heal", Stance.RECOVER, flight().with(starving), "停了 10 秒：飢餓度不夠自然回血、也沒東西吃 → 放棄");
		expect(Stance.RECOVER, null, Stance.RECOVER, flight().with(starving).with(f -> f.restingTicks = 200), "還不到 10 秒 → 再等");
		expect(Stance.RECOVER, null, Stance.RECOVER, flight().with(starving).with(f -> f.food = 18), "飢餓度夠自然回血 → 等它回");
		expect(Stance.RECOVER, null, Stance.RECOVER, flight().with(starving).with(f -> f.hasFood = true), "有東西吃 → 不放棄");
		expect(Stance.RECOVER, null, Stance.RECOVER, flight().with(starving).with(f -> f.usingItem = true), "正在吃 → 不放棄");
		expect(Stance.RETREAT, null, Stance.RETREAT, flight().with(starving).with(f -> f.seenAt = 10), "還在跑 → 不算回不了血");
	}

	@Test
	void restingWhileRetreatingHasHysteresis() {
		expect(Stance.RECOVER, null, Stance.RETREAT, flight(), "四下無人 → 停下來回血");
		expect(Stance.RETREAT, null, Stance.RETREAT, flight().with(f -> f.seenAt = 16), "16 格內有怪看得到自己 → 繼續跑");
		expect(Stance.RECOVER, null, Stance.RECOVER, flight().with(f -> f.seenAt = 16), "已經停下來：12 格外的不理(遲滯)");
		expect(Stance.RETREAT, null, Stance.RECOVER, flight().with(f -> f.seenAt = 12), "底線：回血中 12 格內有怪看得到自己 → 重新開跑");
		expect(Stance.RETREAT, null, Stance.RETREAT, flight().with(f -> f.nearestAt = 6), "隔牆 6 格內有怪 → 不停(免得停下又馬上被逼走)");
		expect(Stance.RECOVER, null, Stance.RECOVER, flight().with(f -> f.nearestAt = 5), "已經停下來：隔牆 4 格外的不理");
		expect(Stance.RETREAT, null, Stance.RECOVER, flight().with(f -> f.nearestAt = 4), "回血中 4 格內有怪逼近 → 重新開跑");
		expect(Stance.RETREAT, null, Stance.RETREAT, flight().with(f -> f.shooterAt = 18), "18 格內有射手看得到自己 → 不停");
		expect(Stance.RECOVER, null, Stance.RECOVER, flight().with(f -> f.shooterAt = 16), "已經停下來：骷髏射程(15 格)外的不理");
		expect(Stance.RETREAT, null, Stance.RECOVER, flight().with(f -> f.shooterAt = 15), "底線：回血中射手進到射程內 → 重新開跑，不站著吃挨箭");
	}

	@Test
	void hardDifficultyRestsOnlyAfterStayingClear() {
		java.util.function.Consumer<Flight> hard = f -> f.hard = true;
		expect(Stance.RETREAT, null, Stance.RETREAT, flight().with(hard).with(f -> f.clearTicks = 39), "還沒連續 2 秒沒有暴露 → 繼續跑");
		expect(Stance.RECOVER, null, Stance.RETREAT, flight().with(hard).with(f -> f.clearTicks = 40), "連續 2 秒沒有暴露 → 停下來回血");
		expect(Stance.RETREAT, null, Stance.RECOVER, flight().with(hard).with(f -> f.underFire = true), "底線：回血中挨打或有東西飛來 → 重新開跑");
		expect(Stance.RETREAT, null, Stance.RECOVER, flight().with(hard).with(f -> f.nearestAt = 10), "回血中 10 格內有怪 → 重新開跑");
		expect(Stance.RECOVER, null, Stance.RECOVER, flight().with(hard).with(f -> f.nearestAt = 11), "回血中隔牆 10 格外的不理");
		expect(Stance.RETREAT, null, Stance.RECOVER, flight().with(hard).with(f -> f.seenAt = 18), "回血中 18 格內有怪看得到自己 → 重新開跑");
		expect(Stance.RETREAT, null, Stance.RETREAT, flight().with(hard).with(f -> {
			f.hp = 14;
			f.clearTicks = 10;
		}), "底線：邊跑邊回到回來線 → 還沒停穩，不交回");
		expect(Stance.CALM, "recovered", Stance.RECOVER, flight().with(hard).with(f -> f.hp = 14), "停穩了、血回來了 → 交回任務");
		expect(Stance.RETREAT, null, Stance.RECOVER, flight().with(hard).with(f -> {
			f.hp = 14;
			f.seenAt = 15;
		}), "血回來了但又被看到 → 先跑開，不在怪面前交回");
		assertEquals(true, Posture.exposed(false, flight().with(hard).with(f -> f.nearestAt = 20)), "還在跑：20 格內有怪就算暴露");
		assertEquals(false, Posture.exposed(false, flight().with(hard).with(f -> f.nearestAt = 21)), "20 格外沒有怪 → 不算");
		assertEquals(false, Posture.exposed(true, flight().with(hard).with(f -> f.nearestAt = 20)), "停下來之後：隔牆 10 格外的不算(遲滯)");
	}

	@Test
	void normalDifficultyWaitsForShootersToLoseTrack() {
		expect(Stance.RETREAT, null, Stance.RETREAT, flight().with(f -> f.shooterClearTicks = 59),
			"底線：射手剛被擋住(還拉著弓、往自己走)→ 繼續跑，不停下來吃");
		expect(Stance.RECOVER, null, Stance.RETREAT, flight().with(f -> f.shooterClearTicks = 60), "射手 3 秒沒看到自己(原版骷髏收弓)→ 停下來回血");
		expect(Stance.RETREAT, null, Stance.RETREAT, flight().with(f -> {
			f.hp = 14;
			f.shooterClearTicks = 59;
		}), "底線：射手剛被擋住、回來線跟著變低 → 邊跑邊回到回來線也不交回");
		expect(Stance.RECOVER, null, Stance.RECOVER, flight().with(f -> {
			f.hp = 14;
			f.shooterClearTicks = 0;
			f.shooterAt = 16;
		}), "回血中射程外的射手看到自己 → 繼續回血，但還不交回");
		expect(Stance.RECOVER, null, Stance.RECOVER, flight().with(f -> {
			f.restingTicks = 201;
			f.food = 17;
			f.hasFood = false;
			f.shooterClearTicks = 0;
		}), "射手還盯著 → 不因回不了血就交回");
		assertEquals(true, Posture.shotAt(flight().with(f -> f.shooterAt = 18)), "18 格內有射手看得到自己 → 射手的威脅還在");
		assertEquals(false, Posture.shotAt(flight().with(f -> f.shooterAt = 19)), "18 格外的射手不算");
		assertEquals(true, Posture.shotAt(flight().with(f -> f.projectileIncoming = true)), "看不到射手、但有箭飛過來 → 還在");
		assertEquals(false, Posture.shotAt(flight().with(f -> f.seenAt = 5)), "近戰怪看得到自己不算射手的威脅");
	}
}
