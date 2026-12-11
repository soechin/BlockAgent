package blockagent.core.combat;

/**
 * 目標在攻擊距離內時這一下怎麼出：先擋、等一下、起跳準備暴擊，還是現在砍。
 * 「來不來得及」一律拿 {@link Busy} 的佔用時間去問來襲時間表({@link Incoming})：目標自己下一次揮手、別的近戰怪何時貼上來。
 */
public final class Strike {
	public enum Call {
		/** 目標快揮手了，放盾砍一下來不及舉回來：先舉盾擋這一下。 */
		BLOCK,
		/** 還不能出手(冷卻沒好，或跳起來還沒開始往下掉)。 */
		WAIT,
		/** 起跳，落下時暴擊。 */
		JUMP,
		/** 現在砍。 */
		HIT,
		/** 正在往下掉、冷卻好了：現在砍，會暴擊。 */
		CRIT
	}

	/** 出手前看的事實。 */
	public interface Facts {
		/** 副手有盾可用。 */
		boolean hasShield();

		/** 這個 tick 的來襲時間表。 */
		Incoming incoming();

		/** 目標的實體編號。 */
		int target();

		/** 目標已經貼到打得到自己的距離。 */
		boolean targetInItsReach();

		/** 武器冷卻還要幾 tick 才滿。 */
		int weaponCooldown();

		/** 冷卻好了(0.9 以上)，砍下去是全額傷害。 */
		boolean weaponReady();

		/** 為了暴擊跳起來，人還在空中。 */
		boolean midJump();

		/** 已經在往下掉而且冷卻好了：現在砍會暴擊。 */
		boolean critReady();

		/** 這一下暴擊打得死目標。 */
		boolean critKills();

		/** 身體狀況可以起跳暴擊(站在地上、頭上有空間、武器值得、冷卻快好了、沒有在擋箭、目標不是苦力怕)。 */
		boolean ableToJump();

		/** 最先貼上來的近戰怪，算到跳起來漂移後的落點，最快幾 tick 打得到；沒有是 {@link Incoming#NEVER}。 */
		int frontAtLanding();

		/** 那隻最先貼上來的就是目標。 */
		boolean frontIsTarget();
	}

	private Strike() {
	}

	public static Call decide(Facts f) {
		Incoming.Hit swing = f.hasShield() ? swingOf(f) : null;
		if (swing != null && blocksFirst(f, swing.eta())) return Call.BLOCK;
		if (f.midJump()) return f.critReady() ? Call.CRIT : Call.WAIT;
		if (f.ableToJump() && jumpIsClear(f, swing)) return Call.JUMP;
		return f.weaponReady() ? Call.HIT : Call.WAIT;
	}

	/** 目標下一次揮手：牠在時間表上、而且是看得出時機的近戰攻擊才有。 */
	private static Incoming.Hit swingOf(Facts f) {
		for (Incoming.Hit h : f.incoming().hits()) {
			if (h.source() == f.target() && h.blockable() && h.kind() == Incoming.Kind.MELEE) return h;
		}
		return null;
	}

	/**
	 * 要不要先舉盾擋目標這一下。牠在 {@link Busy#STRIKE_THEN_GUARD_VS_SWING} 內會打到才需要考慮：
	 * <ul>
	 *   <li>牠已經貼上來：擋。</li>
	 *   <li>牠還在路上、自己現在就能出手：先砍(擊退牠)。不能立刻出手時，牠在盾舉得起來的時間內就到、
	 *       或冷卻好了再出手({@link Busy#STRIKE})之前就到：先擋。</li>
	 *   <li>已經跳起來：暴擊快成立了而且牠還沒貼上來、或這一下打得死，就砍完再說；否則放棄暴擊改擋。</li>
	 * </ul>
	 */
	private static boolean blocksFirst(Facts f, int swingIn) {
		if (swingIn >= Busy.STRIKE_THEN_GUARD_VS_SWING) return false;
		if (!f.targetInItsReach()) {
			if (!f.midJump() && f.weaponReady()) return false;
			boolean beforeMyStrike = f.weaponCooldown() > 0 && swingIn <= f.weaponCooldown() + Busy.STRIKE;
			if (swingIn > Busy.RAISE_SHIELD && !beforeMyStrike) return false;
		}
		return !(f.midJump() && f.critReady() && (!f.targetInItsReach() || f.critKills()));
	}

	/**
	 * 起跳暴擊的准入：跳起來到落下({@link Busy#JUMP_CRIT})之間沒有近戰怪打得到；有盾時，別的近戰怪要等落地砍完、
	 * 盾舉回來({@link Busy#CRIT_AIR} + {@link Busy#STRIKE_THEN_GUARD_VS_SWING})之後才到，已經貼上來的目標下一次揮手也要在那之後。
	 * 沒有盾就沒有「舉回來」這件事，只看滯空那一段。
	 */
	private static boolean jumpIsClear(Facts f, Incoming.Hit swing) {
		Incoming incoming = f.incoming();
		if (!incoming.meleeClearFor(Busy.JUMP_CRIT) || f.frontAtLanding() < Busy.JUMP_CRIT) return false;
		if (!f.hasShield()) return true;
		int land = Busy.CRIT_AIR + Busy.STRIKE_THEN_GUARD_VS_SWING;
		if (!incoming.clearFor(land, h -> h.kind().walks() && h.source() != f.target())) return false;
		if (!f.frontIsTarget() && f.frontAtLanding() < land) return false;
		return !(swing != null && f.targetInItsReach() && swing.eta() < land);
	}

	/** 攻擊冷卻回到這個比例才出手：原版冷卻比例超過 0.9 才算蓄滿，能暴擊與橫掃(javap 26.3 {@code Player.attack} 的 0.9F)。 */
	public static final float READY_SWING = 0.9f;

	/** 冷卻回到這個比例就起跳：跳劈滯空 {@link Busy#CRIT_AIR} tick，劍(冷卻 12.5 tick)剩下的四成是 5 tick，落下時已經回滿。 */
	public static final float JUMP_SWING = 0.6f;

	/** 原版空中水平阻力 0.91 累計 {@link Busy#CRIT_AIR} tick 的水平位移倍率：(1 - 0.91^7) / (1 - 0.91)。 */
	public static final double CRIT_AIR_DRIFT = (1.0 - Math.pow(0.91, Busy.CRIT_AIR)) / (1.0 - 0.91);

	/**
	 * 現在要不要起跳準備跳劈：站在地上、不在水裡或梯子上、頭上有空間、武器值得跳(劍、斧)、
	 * 冷卻回到 0.6 以上(落下時剛好滿)，而且沒有在擋箭。冷卻已經滿了也跳：每一下都把怪擊退，重新貼上時冷卻總是滿的，
	 * 滿了就不跳的話幾乎打不出暴擊，多等半秒換 1.5 倍傷害划算。跳起來這段時間會不會挨打另看 {@link Strike}。
	 */
	public static boolean shouldJumpForCrit(boolean onGround, boolean inFluid, boolean climbing, boolean headroom,
		double attackInterval, float cooldown, boolean guarding) {
		return onGround && !inFluid && !climbing && headroom && attackInterval >= Fighter.CRIT_MIN_INTERVAL && cooldown >= JUMP_SWING
			&& !guarding;
	}

	/**
	 * 跳起來之後什麼時候砍：已經往下掉了一段而且冷卻滿了。原版暴擊要 {@code fallDistance > 0}
	 * (javap 26.3 {@code Player.canCriticalAttack})；剛轉成往下的那一 tick 速度已是負的但還沒往下移，那時砍不會暴擊(gametest 實測)。
	 */
	public static boolean critReady(boolean onGround, double fallDistance, float cooldown) {
		return !onGround && fallDistance > 0 && cooldown >= READY_SWING;
	}
}
