package blockagent.core.combat;

import blockagent.core.Survival;

/**
 * 受威脅時的態勢：退、打、恢復、沒事。「血少了該跑、該吃還是該留下來打」只寫這一處，分三段：
 * <ul>
 *   <li>{@link #of}：平時由誰接手(撤退、自衛、進食三個反射)。先後順序就是優先序：血到停手線、附近有威脅、跑得掉 → 退；
 *       有該處理的對象 → 打；附近沒有怪、需要吃而且有得吃 → 恢復；其餘沒事。</li>
 *   <li>{@link #fighting}：打起來之後(自衛或主動狩獵，差在 {@link Terms})留下來打、脫身，還是已經甩掉。</li>
 *   <li>{@link #retreating}：撤退接手之後繼續跑、停下來回血、交回任務，還是跑不掉改成打。</li>
 * </ul>
 * 三段共用同一組門檻：血到停手線就不硬打、回到回來線才算恢復({@link Survival#resting}，戰鬥中找空檔吃也是這一條)；
 * 跑不掉就不背對牠跑；進與出的門檻不同(遲滯)，免得在邊界來回切換。
 */
public final class Posture {
	/** 飢餓度到這裡就吃(SPEC §8 反射表的進食條件)：趁還能自然回血(≥ 18)與衝刺(> 6)之前補上。 */
	public static final int HUNGRY_FOOD = 14;

	/** 脫身算甩掉了：最近的威脅超過這麼遠(威脅觸發半徑 16 格再多 2 格，免得一收手又馬上觸發自衛)。 */
	public static final double CLEAR_RANGE = 18;
	/** 困難難度要拉得更遠(同撤退時要跑出的 {@link #HARD_REST_RANGE})，而且這 1 秒內沒有一隻看得到自己。 */
	public static final double HARD_CLEAR_RANGE = 20;
	public static final int HARD_CLEAR_UNSEEN_TICKS = 20;
	/** 躲起來也算甩掉：最近的威脅超過 12 格(殭屍 0.23 格/tick 要走 2 秒以上)，而且 3 秒都沒有一隻看得到自己。 */
	public static final double HIDDEN_RANGE = 12;
	public static final int HIDDEN_TICKS = 60;

	/** 撤退途中停下來回血(普通難度)：16 格(威脅觸發半徑)內沒有怪看得到自己、18 格內沒有射手看得到自己、6 格(近戰威脅半徑)內沒有怪。 */
	public static final double REST_SEEN_RANGE = 16;
	public static final double REST_SHOOTER_RANGE = 18;
	public static final double REST_NEAR_RANGE = 6;
	/**
	 * 回血中重新開跑的門檻比停下來的小 2–4 格(遲滯，免得在邊界來回切換)：12 格內有怪看得到自己、
	 * 15 格(骷髏射程)內有射手看得到自己，或 4 格內有怪逼近。
	 */
	public static final double RUN_SEEN_RANGE = 12;
	public static final double RUN_SHOOTER_RANGE = 15;
	public static final double RUN_NEAR_RANGE = 4;
	/** 困難難度要先跑出 20 格(追兵剛跨出去就跟進會一直打斷進食)，並連續 2 秒沒有暴露才停下來。 */
	public static final double HARD_REST_RANGE = 20;
	public static final int HARD_REST_CLEAR_TICKS = 40;
	/** 困難難度回血中：18 格內有怪看得到自己，或 10 格內有怪，就重新開跑。 */
	public static final double HARD_RUN_SEEN_RANGE = 18;
	public static final double HARD_RUN_NEAR_RANGE = 10;
	/**
	 * 普通難度以下，射手這麼久(3 秒)沒看到自己、也沒有東西飛過來，才停下來回血或交回任務。依據是原版骷髏的
	 * {@code RangedBowAttackGoal.tick}(javap 26.3，位元碼 417 與 507 的 {@code bipush -60})：失去視線後 {@code seeTime} 從 0 往下數，
	 * 60 tick 內弓照樣拉著、沒拉的也會開始拉，同時往玩家走({@code seeTime < 20} 時 {@code moveTo})，一重新看到、拉滿 20 tick 就放；
	 * 超過 60 tick 才收弓，再看到時要重新拉 20 tick，回血中的人來得及在那之前開跑。
	 */
	public static final int SHOOTER_CLEAR_TICKS = 60;
	/** 停下來這麼久(10 秒)還回不了血就放棄撤退。 */
	public static final int CANNOT_HEAL_TICKS = 10 * 20;
	/** 飢餓度到這裡才會自然回血(原版 {@code FoodData.tick}：{@code foodLevel >= 18})。 */
	public static final int REGEN_FOOD = 18;

	/** 打與不打的門檻。自衛與主動狩獵是同一套判斷的兩組參數。 */
	public enum Terms {
		/** 自衛：對象跟著威脅換；一律照勝算決定打不打，該躲射手就躲。 */
		DEFENCE(false, false),
		/** 主動狩獵：只打指定的目標；滿血時不看勝算照打、不躲射手，困難難度或血掉到回來線以下才照勝算收手。 */
		HUNT(true, true);

		private final boolean keepsTarget;
		private final boolean presses;

		Terms(boolean keepsTarget, boolean presses) {
			this.keepsTarget = keepsTarget;
			this.presses = presses;
		}

		/** 只打指定的目標：不因為別的威脅、先到的近戰怪或追兵換目標，脫身時也不回頭。 */
		public boolean keepsTarget() {
			return keepsTarget;
		}

		/** 血還夠、不是困難難度時不看勝算照打(免得滿血也不敢打指定的目標)。 */
		public boolean presses() {
			return presses;
		}
	}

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

	/** 打起來之後看的事實(自衛或主動狩獵)。 */
	public interface Brawl {
		boolean hardDifficulty();

		/** 血還沒回到回來線。 */
		boolean belowRecoverHp();

		/** 跑不掉：附近有跟自己差不多快的近戰怪，或會瞬移的。 */
		boolean cannotOutrun();

		/** 算過勝算，打下去划得來。 */
		boolean worthFighting();

		/** 脫身只是因為放棄深水裡的目標(沒有東西在追)。 */
		boolean leavingDeepWater();

		/** 最近的威脅離幾格。 */
		double nearestThreat();

		/** 已經連續幾 tick 沒有任何一隻看得到自己。 */
		int unseenTicks();
	}

	/** 撤退接手之後看的事實。 */
	public interface Withdrawal {
		double hp();

		double stopHp();

		boolean cannotOutrun();

		boolean hardDifficulty();

		/** 這麼多格內看得到自己的怪有幾隻；射程比這更遠、正在打自己的射手也算。 */
		int seenBy(double range);

		/** 這麼多格內看得到自己的遠程怪有幾隻。 */
		int shootersSeeing(double range);

		/** 這麼多格內的怪有幾隻(不論看不看得到)。 */
		int within(double range);

		/** 剛挨打，或有東西正飛過來。 */
		boolean underFire();

		/**
		 * 已經連續幾 tick 沒有射手({@link #REST_SHOOTER_RANGE} 內的遠程怪)看得到自己、也沒有東西飛過來({@link #shotAt})。
		 * 撤退開始時附近沒有射手就算已經滿了。
		 */
		int shooterClearTicks();

		/** 有東西正飛過來。 */
		boolean projectileIncoming();

		/** 困難難度：已經連續幾 tick 沒有暴露({@link #exposed})。 */
		int clearTicks();

		/** 停下來回血已經幾 tick。 */
		int restingTicks();

		boolean usingItem();

		int food();

		/** 身上有現在適合吃的東西。 */
		boolean hasFood();
	}

	/** 撤退這個 tick 的結論：態勢，以及(要結束時)結束的原因。 */
	public record Next(Stance stance, String ended) {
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
		// 手上的動作做到一半(舉盾預熱、容器點到一半游標上還拿著東西)也不開吃
		if (!shouldRetreat && !f.usingItem() && !f.busy() && !f.hostileClose() && needsFood(f, low) && f.hasFood()) return Stance.RECOVER;
		return Stance.CALM;
	}

	/**
	 * 打起來之後這個 tick 的態勢：{@code FIGHT} 留下來打、{@code RETREAT} 脫身、{@code CALM} 已經甩掉(可以收手)。
	 * <ul>
	 *   <li>正在打：跑得掉、算下來不值得打 → 脫身。{@link Terms#presses} 的一方滿血照打，困難難度或血掉到回來線以下才看勝算。</li>
	 *   <li>正在脫身：甩掉了({@link #shakenOff}) → 收手；被跑不掉的怪追上 → 回頭打
	 *       ({@link Terms#keepsTarget} 的一方不回頭；只是放棄深水裡的目標時沒有東西在追，也不回頭)。</li>
	 * </ul>
	 */
	public static Stance fighting(Stance was, Terms terms, Brawl f) {
		if (was == Stance.RETREAT) {
			if (shakenOff(f.hardDifficulty(), f.nearestThreat(), f.unseenTicks())) return Stance.CALM;
			return !terms.keepsTarget() && !f.leavingDeepWater() && f.cannotOutrun() ? Stance.FIGHT : Stance.RETREAT;
		}
		boolean weighsOdds = !terms.presses() || f.hardDifficulty() || f.belowRecoverHp();
		return weighsOdds && !f.cannotOutrun() && !f.worthFighting() ? Stance.RETREAT : Stance.FIGHT;
	}

	/** 脫身要甩掉整群：最近的威脅夠遠，或有一段距離而且好一陣子沒有一隻看得到自己。 */
	public static boolean shakenOff(boolean hard, double nearest, int unseenTicks) {
		if (nearest > HIDDEN_RANGE && unseenTicks > HIDDEN_TICKS) return true;
		return hard ? nearest > HARD_CLEAR_RANGE && unseenTicks >= HARD_CLEAR_UNSEEN_TICKS : nearest > CLEAR_RANGE;
	}

	/**
	 * 撤退接手之後這個 tick 的態勢：{@code RETREAT} 繼續跑、{@code RECOVER} 停下來回血、{@code CALM} 交回任務、
	 * {@code FIGHT} 跑不掉改成留下來打。{@code was} 是上一個 tick 的(只會是 {@code RETREAT} 或 {@code RECOVER})。
	 * <ul>
	 *   <li>血回到回來線 → 交回任務({@code recovered})。</li>
	 *   <li>停下來 {@link #CANNOT_HEAL_TICKS} 還回不了血(沒在吃、飢餓度不夠自然回血、也沒東西吃)→ 放棄({@code cannot_heal})。</li>
	 *   <li>跑到一半才發現跑不掉 → 不再背對牠跑，交給自衛({@code cannot_outrun})。</li>
	 *   <li>其餘看安不安全：安全就停下來回血，不安全就跑({@link #rests})。</li>
	 * </ul>
	 * 前兩條要先停穩才算數：困難難度要已經停下來、而且沒有暴露({@link #exposed})，邊跑邊回到回來線不交回，免得一回頭又被追上；
	 * 其他難度要射手 {@link #SHOOTER_CLEAR_TICKS} 沒看到自己，免得射手只是暫時被擋住(看不到自己時不算進停手線，回來線跟著變低)就交回。
	 */
	public static Next retreating(Stance was, Withdrawal f) {
		boolean resting = was == Stance.RECOVER;
		boolean settled = f.hardDifficulty() ? resting && !exposed(true, f) : f.shooterClearTicks() >= SHOOTER_CLEAR_TICKS;
		if (settled && !Survival.resting(true, f.hp(), f.stopHp())) return new Next(Stance.CALM, "recovered");
		boolean canHeal = f.usingItem() || f.food() >= REGEN_FOOD || f.hasFood();
		if (settled && resting && f.restingTicks() > CANNOT_HEAL_TICKS && !canHeal) return new Next(Stance.CALM, "cannot_heal");
		if (f.cannotOutrun()) return new Next(Stance.FIGHT, "cannot_outrun");
		return new Next(rests(resting, f) ? Stance.RECOVER : Stance.RETREAT, null);
	}

	/** 現在安全到可以停下來(或繼續停著)回血；普通難度以下開始停之前，射手要已經 {@link #SHOOTER_CLEAR_TICKS} 沒看到自己。 */
	private static boolean rests(boolean resting, Withdrawal f) {
		if (f.hardDifficulty()) return resting ? !exposed(true, f) : f.clearTicks() >= HARD_REST_CLEAR_TICKS;
		return resting
			? f.seenBy(RUN_SEEN_RANGE) == 0 && f.shootersSeeing(RUN_SHOOTER_RANGE) == 0 && f.within(RUN_NEAR_RANGE) == 0
			: f.seenBy(REST_SEEN_RANGE) == 0 && f.shootersSeeing(REST_SHOOTER_RANGE) == 0 && f.within(REST_NEAR_RANGE) == 0
				&& f.shooterClearTicks() >= SHOOTER_CLEAR_TICKS;
	}

	/** 射手的威脅還在：{@link #REST_SHOOTER_RANGE} 內有遠程怪看得到自己，或有東西正飛過來({@link Withdrawal#shooterClearTicks} 歸零)。 */
	public static boolean shotAt(Withdrawal f) {
		return f.shootersSeeing(REST_SHOOTER_RANGE) > 0 || f.projectileIncoming();
	}

	/**
	 * 困難難度的暴露：剛挨打、有東西飛來，或附近有怪。還在跑時要整個 {@link #HARD_REST_RANGE} 內都沒有怪、遠處也沒有射手瞄著；
	 * 停下來之後只看 {@link #HARD_RUN_SEEN_RANGE} 內看得到自己的與 {@link #HARD_RUN_NEAR_RANGE} 內的(遲滯)。
	 */
	public static boolean exposed(boolean resting, Withdrawal f) {
		if (f.underFire()) return true;
		return resting ? f.seenBy(HARD_RUN_SEEN_RANGE) > 0 || f.within(HARD_RUN_NEAR_RANGE) > 0
			: f.seenBy(HARD_REST_RANGE) > 0 || f.within(HARD_REST_RANGE) > 0;
	}

	/** 餓了、中毒(吃蜂蜜瓶解)，或血到停手線而任務不會自己吃。 */
	private static boolean needsFood(Facts f, boolean low) {
		return f.food() <= HUNGRY_FOOD || low && !f.taskEatsByItself() || f.poisoned();
	}
}
