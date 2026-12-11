package blockagent.core.combat;

import blockagent.core.Survival;

/**
 * 自己的戰力：血量、最佳近戰武器的傷害和攻擊間隔(秒)、護甲值、有沒有盾牌、弓箭、可吃的食物，
 * 以及這一場能不能跳劈(不在水裡、不在梯子上)、保護附魔。
 * stopHp 是現在的停手線({@link Survival#stopHp}，呼叫端照周圍的怪算好)：勝算以「打完還在這條線以上」為準。
 */
public record Fighter(float hp, double weaponDamage, double attackInterval, int armor, boolean shield, boolean bow,
	boolean food, boolean canCrit, Difficulty difficulty, double armorToughness, double stopHp, Survival.Protection protection) {
	/** 攻擊間隔短於這個(秒)時不跳劈：跳一次的時間比冷卻還長(空手 0.25 秒)，反而打得慢。 */
	public static final double CRIT_MIN_INTERVAL = 0.5;

	/** 遊戲難度對怪物傷害與射速的影響。 */
	public enum Difficulty {
		PEACEFUL, EASY, NORMAL, HARD;

		public double scaledHit(double damage) {
			return switch (this) {
				case PEACEFUL -> 0;
				case EASY -> Math.min(damage / 2 + 1, damage);
				case NORMAL -> damage;
				case HARD -> damage * 1.5;
			};
		}

		/** 相對於普通模式每 40 tick 射一箭的頻率。 */
		public double skeletonRate() {
			return this == HARD ? 2 : 1;
		}
	}

	public Fighter(float hp, double weaponDamage, double attackInterval, int armor, boolean shield, boolean bow,
		boolean food, boolean canCrit) {
		this(hp, weaponDamage, attackInterval, armor, shield, bow, food, canCrit, Difficulty.NORMAL, 0, Survival.BASE_STOP_HP, Survival.Protection.NONE);
	}

	/** 停手線用沒有怪時的底線 6。 */
	public Fighter(float hp, double weaponDamage, double attackInterval, int armor, boolean shield, boolean bow,
		boolean food, boolean canCrit, Difficulty difficulty, double armorToughness) {
		this(hp, weaponDamage, attackInterval, armor, shield, bow, food, canCrit, difficulty, armorToughness, Survival.BASE_STOP_HP, Survival.Protection.NONE);
	}

	public Fighter(float hp, double weaponDamage, double attackInterval, int armor, boolean shield, boolean bow,
		boolean food, boolean canCrit, Difficulty difficulty, double armorToughness, double stopHp) {
		this(hp, weaponDamage, attackInterval, armor, shield, bow, food, canCrit, difficulty, armorToughness, stopHp, Survival.Protection.NONE);
	}

	public Fighter withBow(boolean bow) {
		return new Fighter(hp, weaponDamage, attackInterval, armor, shield, bow, food, canCrit, difficulty, armorToughness, stopHp, protection);
	}

	public boolean hard() {
		return difficulty == Difficulty.HARD;
	}

	/** 跳劈划不划算：攻擊間隔夠長(劍、斧)才划算。 */
	public boolean critWorthIt() {
		return canCrit && attackInterval >= CRIT_MIN_INTERVAL;
	}
}
