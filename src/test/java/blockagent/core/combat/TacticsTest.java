package blockagent.core.combat;

import blockagent.core.combat.CombatPolicy.RangedStance;
import blockagent.core.combat.Tactics.Move;
import blockagent.core.combat.Tactics.Style;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 戰鬥動作的情境表：每一列是一個局面與該做的動作。「底線」是絕對不能錯的，其餘是偏好。
 * 前半只看先後(哪些動作可以、先做哪一個)，後半從局面的事實問起({@link Tactics#allows})。
 */
class TacticsTest {
	private static void expect(Move first, String what, Move... possible) {
		Set<Move> can = possible.length == 0 ? EnumSet.noneOf(Move.class) : EnumSet.copyOf(List.of(possible));
		assertEquals(first, Tactics.next(can::contains, null), what);
	}

	@Test
	void survivalComesBeforeAttacking() {
		expect(Move.AVOID_BLAST, "底線：苦力怕快爆了，有箭要擋、目標就在面前 → 先處理爆炸", Move.SHIELD, Move.STRIKE, Move.AVOID_BLAST);
		expect(Move.AVOID_BLAST, "底線：苦力怕快爆了，手上正要吃 → 先處理爆炸", Move.EAT, Move.AVOID_BLAST);
		expect(Move.DEFLECT, "底線：火球飛到面前、又能舉盾 → 打回去(盾擋火球會被炸開)", Move.SHIELD, Move.DEFLECT, Move.STRIKE);
		expect(Move.DODGE_UNBLOCKABLE, "底線：尖牙與箭同時來 → 先躲盾擋不住的", Move.SHIELD, Move.DODGE_UNBLOCKABLE);
		expect(Move.SHIELD, "底線：有箭要擋、目標在攻擊距離內 → 先擋", Move.STRIKE, Move.SHIELD);
		expect(Move.DISENGAGE, "底線：打不贏 → 脫身，不再出手", Move.STRIKE, Move.DISENGAGE);
	}

	@Test
	void preferencesAmongDefences() {
		expect(Move.HANDLE_HAZARD, "站在火裡又到了停手線 → 先離開火再吃", Move.EAT, Move.HANDLE_HAZARD);
		expect(Move.EAT, "到了停手線、有空檔，火球還沒進攻擊距離 → 吃", Move.EAT, Move.SHIELD);
		expect(Move.DODGE_SHOT, "箭閃得開 → 側移，不停下來舉盾", Move.SHIELD, Move.DODGE_SHOT);
		expect(Move.SHIELD_BOTH, "箭和近戰怪前後腳到 → 挑兩邊都擋得住的朝向，不只對著射手", Move.SHIELD, Move.SHIELD_BOTH);
		expect(Move.LEAVE_STEEP_FIRE, "烈焰使者在頭頂 → 先離開正下方，不原地舉盾", Move.SHIELD, Move.LEAVE_STEEP_FIRE);
		expect(Move.TAKE_COVER, "射手從兩邊夾擊、掩體來得及 → 躲進去，不只擋一邊", Move.SHIELD, Move.TAKE_COVER);
		expect(Move.SWITCH_FRONT, "別的近戰怪先貼上來、沒有箭迫近 → 改打牠", Move.SWITCH_FRONT, Move.SHIELD, Move.STRIKE);
		expect(Move.TURN_AND_FIGHT, "脫身途中被跑不掉的怪追近 → 回頭打，不繼續背對牠跑", Move.DISENGAGE, Move.TURN_AND_FIGHT);
		expect(Move.SHOOT_SUBMERGED, "目標在深水裡、有弓 → 從岸上射", Move.SHOOT_SUBMERGED, Move.STRIKE);
	}

	@Test
	void preferencesWhenEngaging() {
		expect(Move.SHOOT, "射得到又值得射 → 先射再說，不急著走過去", Move.SHOOT, Move.CLOSE_IN);
		expect(Move.GIVE_UP, "底線：算下來打不贏 → 收手，不出手", Move.GIVE_UP, Move.STRIKE, Move.CLOSE_IN);
		expect(Move.STRIKE, "目標在攻擊距離內 → 出手，不再往前擠", Move.STRIKE, Move.CLOSE_IN, Move.FOOTWORK);
		expect(Move.HOLD, "守門員不准打 → 停著，不走過去", Move.HOLD, Move.CLOSE_IN);
		expect(Move.CLOSE_IN, "目標還遠 → 走過去，不做貼身站位", Move.CLOSE_IN, Move.FOOTWORK);
	}

	@Test
	void asksOnlyDownwardsAndOncePerMove() {
		List<Move> asked = new ArrayList<>();
		Tactics.Facts facts = move -> {
			asked.add(move);
			return move == Move.DEFLECT || move == Move.SHIELD;
		};
		assertEquals(Move.DEFLECT, Tactics.next(facts, null));
		assertEquals(List.of(Move.AVOID_BLAST, Move.HANDLE_HAZARD, Move.EAT, Move.DEFLECT), asked, "只問到第一個可以的為止");
		asked.clear();
		assertEquals(Move.SHIELD, Tactics.next(facts, Move.DEFLECT), "做了沒有結果就從下一個接著問");
		assertEquals(Move.DODGE_UNBLOCKABLE, asked.getFirst());
		assertNull(Tactics.next(move -> false, null), "都不行就沒有動作");
		assertNull(Tactics.next(move -> true, Move.FOOTWORK));
	}

	// ---- 從局面的事實問起 ----

	/**
	 * 一個局面。預設：自衛、近戰目標在 10 格外看得到、沒有東西要擋、沒有別的怪、打得贏。
	 * 要搜尋世界才知道做不做得成的動作(滅火、進食、打回投射物、躲盾擋不住的、拉開距離)預設做不成，用 {@link #works} 指定做得成。
	 */
	private static final class Scene implements Tactics.Situation {
		boolean blastImminent;
		boolean targetSubmerged;
		boolean canShootSubmerged;
		boolean hunting;
		boolean outmatched;
		boolean leavingDeepWater;
		boolean cannotOutrun;
		boolean guarding;
		boolean meleeOnTop;
		boolean safeToStop = true;
		boolean shotDodgeable = true;
		boolean dodgeClearsShot;
		boolean hasDodgeStep;
		boolean shotArrivingNow;
		boolean cornered;
		boolean shieldUp;
		long shieldHeldTicks = 100;
		boolean strikeGap = true;
		boolean canStrike;
		boolean hasFront;
		int nextMelee = Incoming.NEVER;
		int nextRanged = Incoming.NEVER;
		boolean facingFound;
		boolean facingCoversAll;
		boolean frontIsOther;
		boolean rangedPursuit;
		long ticksSinceFrontSwitch = 100;
		boolean frontDeservesSwitch;
		boolean steepOverhead;
		boolean crossfire;
		boolean coverReachable;
		Style style = Style.MELEE;
		double distance = 10;
		boolean sees = true;
		boolean inReach;
		boolean bowReady;
		boolean drawCanFinish;
		boolean worthShooting = true;
		boolean backingOff;
		CombatPolicy.RangedStance stance = CombatPolicy.RangedStance.CHARGE;
		boolean winnableMeleeNearby;
		boolean hardDifficulty;
		boolean belowRecoverHp;
		boolean worthFighting = true;
		boolean waterFight;
		boolean windingUp;
		boolean ableToSprintOff = true;
		boolean windUpGap = true;
		boolean heldByRules;
		boolean blockingSwing;
		boolean targetStunned;
		boolean hasFootworkPlan = true;
		final Set<Move> fizzles = EnumSet.of(Move.HANDLE_HAZARD, Move.EAT, Move.DEFLECT, Move.DODGE_UNBLOCKABLE, Move.KITE);

		Scene with(Consumer<Scene> change) {
			change.accept(this);
			return this;
		}

		/** 這個動作試了做得成。 */
		Scene works(Move move) {
			fizzles.remove(move);
			return this;
		}

		/** 這個動作試了沒有結果(例如冷卻還沒好)。 */
		Scene fizzles(Move move) {
			fizzles.add(move);
			return this;
		}

		@Override
		public boolean blastImminent() {
			return blastImminent;
		}

		@Override
		public boolean targetSubmerged() {
			return targetSubmerged;
		}

		@Override
		public boolean canShootSubmerged() {
			return canShootSubmerged;
		}

		@Override
		public boolean hunting() {
			return hunting;
		}

		@Override
		public boolean outmatched() {
			return outmatched;
		}

		@Override
		public boolean leavingDeepWater() {
			return leavingDeepWater;
		}

		@Override
		public boolean cannotOutrun() {
			return cannotOutrun;
		}

		@Override
		public boolean guarding() {
			return guarding;
		}

		@Override
		public boolean meleeOnTop() {
			return meleeOnTop;
		}

		@Override
		public boolean safeToStop() {
			return safeToStop;
		}

		@Override
		public boolean shotDodgeable() {
			return shotDodgeable;
		}

		@Override
		public boolean dodgeClearsShot() {
			return dodgeClearsShot;
		}

		@Override
		public boolean hasDodgeStep() {
			return hasDodgeStep;
		}

		@Override
		public boolean shotArrivingNow() {
			return shotArrivingNow;
		}

		@Override
		public boolean cornered() {
			return cornered;
		}

		@Override
		public boolean shieldUp() {
			return shieldUp;
		}

		@Override
		public long shieldHeldTicks() {
			return shieldHeldTicks;
		}

		@Override
		public boolean strikeGap() {
			return strikeGap;
		}

		@Override
		public boolean canStrike() {
			return canStrike;
		}

		@Override
		public boolean hasFront() {
			return hasFront;
		}

		@Override
		public int nextMelee() {
			return nextMelee;
		}

		@Override
		public int nextRanged() {
			return nextRanged;
		}

		@Override
		public boolean facingFound() {
			return facingFound;
		}

		@Override
		public boolean facingCoversAll() {
			return facingCoversAll;
		}

		@Override
		public boolean frontIsOther() {
			return frontIsOther;
		}

		@Override
		public boolean rangedPursuit() {
			return rangedPursuit;
		}

		@Override
		public long ticksSinceFrontSwitch() {
			return ticksSinceFrontSwitch;
		}

		@Override
		public boolean frontDeservesSwitch() {
			return frontDeservesSwitch;
		}

		@Override
		public boolean steepOverhead() {
			return steepOverhead;
		}

		@Override
		public boolean crossfire() {
			return crossfire;
		}

		@Override
		public boolean coverReachable() {
			return coverReachable;
		}

		@Override
		public Style style() {
			return style;
		}

		@Override
		public double distance() {
			return distance;
		}

		@Override
		public boolean sees() {
			return sees;
		}

		@Override
		public boolean inReach() {
			return inReach;
		}

		@Override
		public boolean bowReady() {
			return bowReady;
		}

		@Override
		public boolean drawCanFinish(double minimum) {
			return drawCanFinish;
		}

		@Override
		public boolean worthShooting() {
			return worthShooting;
		}

		@Override
		public boolean backingOff() {
			return backingOff;
		}

		@Override
		public CombatPolicy.RangedStance stance() {
			return stance;
		}

		@Override
		public boolean winnableMeleeNearby() {
			return winnableMeleeNearby;
		}

		@Override
		public boolean hardDifficulty() {
			return hardDifficulty;
		}

		@Override
		public boolean belowRecoverHp() {
			return belowRecoverHp;
		}

		@Override
		public boolean worthFighting() {
			return worthFighting;
		}

		@Override
		public boolean waterFight() {
			return waterFight;
		}

		@Override
		public boolean windingUp() {
			return windingUp;
		}

		@Override
		public boolean ableToSprintOff() {
			return ableToSprintOff;
		}

		@Override
		public boolean windUpGap() {
			return windUpGap;
		}

		@Override
		public boolean heldByRules() {
			return heldByRules;
		}

		@Override
		public boolean blockingSwing() {
			return blockingSwing;
		}

		@Override
		public boolean targetStunned() {
			return targetStunned;
		}

		@Override
		public boolean hasFootworkPlan() {
			return hasFootworkPlan;
		}
	}

	/** 照戰鬥每 tick 的走法：由上往下問，問到每個動作之前先更新「還擋不擋」，試了沒有結果就接著問。 */
	private static Move first(Scene s) {
		Move move = null;
		while (true) {
			move = Tactics.next(m -> {
				s.guarding = Tactics.stillGuards(m, s);
				return Tactics.allows(m, s);
			}, move);
			if (move == null || !s.fizzles.contains(move)) return move;
		}
	}

	private static void expect(Move move, String what, Scene scene) {
		assertEquals(move, first(scene), what);
	}

	private static Scene scene() {
		return new Scene();
	}

	/** 有箭要擋、盾還沒舉、箭已經在飛。 */
	private static Scene arrow() {
		return scene().with(s -> {
			s.guarding = true;
			s.shotArrivingNow = true;
			s.strikeGap = false;
			s.nextRanged = 4;
		});
	}

	/** 目標就在面前、冷卻好了。 */
	private static Consumer<Scene> targetInFront() {
		return s -> {
			s.distance = 2;
			s.inReach = true;
			s.canStrike = true;
		};
	}

	@Test
	void bottomLinesFromFacts() {
		expect(Move.AVOID_BLAST, "底線：苦力怕快爆了，有箭要擋、目標就在面前 → 先處理爆炸",
			arrow().with(targetInFront()).with(s -> s.blastImminent = true));
		expect(Move.DEFLECT, "底線：火球飛進攻擊距離、打得回去 → 打回去，不舉盾", arrow().works(Move.DEFLECT));
		expect(Move.DODGE_UNBLOCKABLE, "底線：盾擋不住的攻擊與箭同時來 → 先躲擋不住的", arrow().works(Move.DODGE_UNBLOCKABLE));
		expect(Move.SHIELD, "底線：箭 4 tick 後到、目標就在面前 → 先擋，不貪這一刀", arrow().with(targetInFront()));
		expect(Move.STRIKE, "箭還遠(放盾砍一下來得及)、目標就在面前 → 砍",
			arrow().with(targetInFront()).with(s -> s.strikeGap = true));
		expect(Move.DISENGAGE, "底線：判定打不贏 → 脫身，目標在面前也不出手", scene().with(targetInFront()).with(s -> s.outmatched = true));
		expect(Move.DISENGAGE, "底線：脫身中近戰怪貼上來、又有箭 → 不停下來擋，繼續跑", arrow().with(s -> {
			s.outmatched = true;
			s.meleeOnTop = true;
		}));
		expect(Move.DISENGAGE, "底線：脫身中停下來擋會挨背後的箭 → 不擋，繼續跑", arrow().with(s -> {
			s.outmatched = true;
			s.safeToStop = false;
		}));
		expect(Move.SHIELD, "脫身中有箭、停下來擋不會露背 → 擋", arrow().with(s -> s.outmatched = true));
		expect(Move.TURN_AND_FIGHT, "底線：脫身途中被跑不掉的怪追上 → 回頭打", scene().with(s -> {
			s.outmatched = true;
			s.cannotOutrun = true;
		}));
		expect(Move.DISENGAGE, "主動狩獵時脫身 → 不回頭", scene().with(s -> {
			s.outmatched = true;
			s.cannotOutrun = true;
			s.hunting = true;
		}));
		expect(Move.DISENGAGE, "只是放棄深水裡的目標 → 沒有東西在追，不回頭", scene().with(s -> {
			s.outmatched = true;
			s.cannotOutrun = true;
			s.leavingDeepWater = true;
		}));
	}

	@Test
	void dodgeOrShield() {
		expect(Move.DODGE_SHOT, "箭閃得開 → 側移", arrow().with(s -> s.dodgeClearsShot = true));
		expect(Move.SHIELD, "箭已經在飛、閃不開 → 舉盾", arrow());
		expect(Move.DODGE_SHOT, "射手還在拉弓(箭還沒射出)、盾還沒舉 → 先動起來", arrow().with(s -> s.shotArrivingNow = false));
		expect(Move.SHIELD, "底線：火球閃不開 → 舉盾", arrow().with(s -> {
			s.shotDodgeable = false;
			s.dodgeClearsShot = true;
		}));
		expect(Move.SHIELD, "被逼到角落 → 舉盾", arrow().with(s -> {
			s.cornered = true;
			s.dodgeClearsShot = true;
		}));
		expect(Move.SHIELD, "底線：盾舉著、箭迫近 → 不放下(重舉要再預熱 5 tick)", arrow().with(s -> {
			s.shieldUp = true;
			s.dodgeClearsShot = true;
		}));
		expect(Move.SHIELD, "盾剛舉 4 tick → 不因為站位放下", arrow().with(s -> {
			s.shieldUp = true;
			s.shieldHeldTicks = 4;
			s.strikeGap = true;
			s.dodgeClearsShot = true;
		}));
		expect(Move.DODGE_SHOT, "盾舉了 20 tick、箭不迫近、閃得開 → 放下側移", arrow().with(s -> {
			s.shieldUp = true;
			s.shieldHeldTicks = 20;
			s.strikeGap = true;
			s.dodgeClearsShot = true;
		}));
		expect(Move.SHIELD, "盾舉著、閃不開全部 → 繼續舉", arrow().with(s -> {
			s.shieldUp = true;
			s.shieldHeldTicks = 20;
			s.strikeGap = true;
			s.shotArrivingNow = false;
		}));
		expect(Move.SHIELD, "脫身中閃得開但沒有明確的一步可走 → 舉盾", arrow().with(s -> {
			s.outmatched = true;
			s.dodgeClearsShot = true;
		}));
		expect(Move.DODGE_SHOT, "脫身中有一步走得開 → 側移", arrow().with(s -> {
			s.outmatched = true;
			s.dodgeClearsShot = true;
			s.hasDodgeStep = true;
		}));
	}

	/** 箭 10 tick 後到、近戰怪 {@code meleeIn} tick 後貼上來。 */
	private static Scene pincer(int meleeIn) {
		return arrow().with(s -> {
			s.hasFront = true;
			s.nextRanged = 10;
			s.nextMelee = meleeIn;
			s.strikeGap = true;
			s.facingFound = true;
			s.distance = 3;
		});
	}

	@Test
	void arrowAndMeleeTogether() {
		expect(Move.SHIELD_BOTH, "箭與近戰怪前後腳到、一面盾擋得住 → 朝兩邊都顧得到的方向舉", pincer(8).with(s -> s.facingCoversAll = true));
		expect(Move.FOOTWORK, "擋不住兩邊、都還不迫近 → 這個 tick 不舉盾，靠站位把怪收進前方", pincer(12));
		expect(Move.SHIELD_BOTH, "擋不住兩邊、近戰怪 5 tick 內就到 → 舉著擋要緊的那邊", pincer(5));
		expect(Move.SHIELD_BOTH, "擋不住兩邊、箭迫近 → 舉著擋要緊的那邊", pincer(12).with(s -> s.strikeGap = false));
		expect(Move.SHIELD, "近戰怪還遠(箭到了以後才來)→ 只擋箭", pincer(20).with(s -> s.strikeGap = false));
		expect(Move.STRIKE, "兩邊都快到但這一刀來得及 → 砍", pincer(8).with(targetInFront()).with(s -> s.facingCoversAll = true));
	}

	@Test
	void switchingToTheFrontRunner() {
		Consumer<Scene> other = s -> {
			s.hasFront = true;
			s.frontIsOther = true;
			s.frontDeservesSwitch = true;
		};
		expect(Move.SWITCH_FRONT, "別的近戰怪先貼上來、值得改打 → 改打牠", scene().with(other));
		expect(Move.CLOSE_IN, "主動狩獵 → 不換目標", scene().with(other).with(s -> s.hunting = true));
		expect(Move.CLOSE_IN, "剛換過(10 tick 前)→ 不再換", scene().with(other).with(s -> s.ticksSinceFrontSwitch = 10));
		expect(Move.CLOSE_IN, "原目標快死了、不值得換 → 不換", scene().with(other).with(s -> s.frontDeservesSwitch = false));
		expect(Move.HANDLE_PURSUER, "正在追遠程怪 → 交給追兵的處理，不直接換", scene().with(other).with(s -> {
			s.rangedPursuit = true;
			s.style = Style.RANGED;
		}));
	}

	@Test
	void steepFireCrossfireAndDeepWater() {
		expect(Move.LEAVE_STEEP_FIRE, "烈焰使者在頭頂 → 離開正下方", arrow().with(s -> s.steepOverhead = true));
		expect(Move.TAKE_COVER, "射手夾擊、掩體來得及 → 躲進去", arrow().with(s -> {
			s.crossfire = true;
			s.coverReachable = true;
		}));
		expect(Move.SHIELD, "射手夾擊、掩體來不及 → 舉盾擋一邊", arrow().with(s -> s.crossfire = true));
		expect(Move.LEAVE_SUBMERGED, "目標潛在深水裡、射不到 → 不追了", scene().with(s -> s.targetSubmerged = true));
		expect(Move.SHOOT_SUBMERGED, "目標在深水裡、從岸上射得到 → 射", scene().with(s -> {
			s.targetSubmerged = true;
			s.canShootSubmerged = true;
		}));
	}

	private static Scene style(Style style) {
		return scene().with(s -> s.style = style);
	}

	private static Consumer<Scene> bowAt(double distance) {
		return s -> {
			s.bowReady = true;
			s.distance = distance;
		};
	}

	@Test
	void avoidedShelledAndFlyingTargets() {
		expect(Move.KEEP_AWAY, "底線：打不得的目標 → 躲著，不靠近", style(Style.AVOID).with(targetInFront()));
		expect(Move.WAIT_OPENING, "界伏蚌縮在殼裡 → 舉盾等牠開", style(Style.SHELLED).with(targetInFront()));
		expect(Move.SHOOT, "會飛的在 6 格外、有弓 → 射", style(Style.FLYER).with(bowAt(6)));
		expect(Move.HOLD, "會飛的在 3 格、弓還沒拉 → 不拉了，等牠飛進來", style(Style.FLYER).with(bowAt(3)));
		expect(Move.SHOOT, "弓已經拉到一半、牠還沒貼上來 → 拉完", style(Style.FLYER).with(bowAt(3.8)).with(s -> s.drawCanFinish = true));
		expect(Move.HOLD, "會飛的、沒有弓 → 站著等，不追", style(Style.FLYER));
		expect(Move.STRIKE, "牠飛進攻擊距離 → 砍", style(Style.FLYER).with(targetInFront()));
		expect(Move.HOLD, "不值得射(太硬、箭太少)→ 等牠飛進來", style(Style.FLYER).with(bowAt(8)).with(s -> s.worthShooting = false));
	}

	@Test
	void creeper() {
		expect(Move.BACK_OFF, "底線：剛砍了苦力怕一下 → 退開，不連砍", style(Style.CREEPER).with(targetInFront()).with(s -> s.backingOff = true));
		expect(Move.SHOOT, "苦力怕在 8 格外、有弓 → 射", style(Style.CREEPER).with(bowAt(8)));
		expect(Move.CLOSE_IN, "苦力怕在 4 格、弓還沒拉 → 不拉了，上前", style(Style.CREEPER).with(bowAt(4)));
		expect(Move.WIND_UP, "苦力怕在攻擊距離內 → 先開衝刺", style(Style.CREEPER).with(targetInFront()));
		expect(Move.STRIKE, "起手做過了 → 砍(衝刺擊退)", style(Style.CREEPER).with(targetInFront()).with(s -> s.windingUp = true));
		expect(Move.STRIKE, "箭快到了，多花一個 tick 起手來不及 → 直接砍",
			style(Style.CREEPER).with(targetInFront()).with(s -> s.windUpGap = false));
		expect(Move.STRIKE, "人在空中、沒辦法開衝刺 → 直接砍",
			style(Style.CREEPER).with(targetInFront()).with(s -> s.ableToSprintOff = false));
		expect(Move.HOLD, "在攻擊距離內、冷卻沒好 → 原地等，不往前擠",
			style(Style.CREEPER).with(targetInFront()).with(s -> s.windingUp = true).fizzles(Move.STRIKE));
		expect(Move.CLOSE_IN, "隔著牆看不到 → 繞過去，不在牆前空等", style(Style.CREEPER).with(targetInFront()).with(s -> s.sees = false));
	}

	private static Scene ranged(RangedStance stance) {
		return style(Style.RANGED).with(s -> s.stance = stance);
	}

	@Test
	void rangedTargetFollowsItsStance() {
		expect(Move.SHOOT, "對射 → 射", ranged(RangedStance.SHOOT));
		expect(Move.AMBUSH, "追不近 → 埋伏", ranged(RangedStance.AMBUSH));
		expect(Move.GIVE_UP, "底線：打不贏 → 收手找掩體", ranged(RangedStance.COVER).with(targetInFront()));
		expect(Move.FACE_CHASER, "該躲但被跑不掉的怪追著 → 回頭打牠", ranged(RangedStance.COVER).with(s -> s.cannotOutrun = true));
		expect(Move.CLEAR_MELEE, "該躲、拖住自己的近戰怪打得贏 → 先清牠", ranged(RangedStance.COVER).with(s -> s.winnableMeleeNearby = true));
		expect(Move.GIVE_UP, "主動狩獵時不改打別的 → 收手", ranged(RangedStance.COVER).with(s -> {
			s.hunting = true;
			s.winnableMeleeNearby = true;
			s.cannotOutrun = true;
		}));
		expect(Move.CLOSE_IN, "推進 → 走過去", ranged(RangedStance.GUARD_ADVANCE));
		expect(Move.STRIKE, "推進到攻擊距離內 → 砍", ranged(RangedStance.CHARGE).with(targetInFront()));
		expect(Move.HOLD, "在攻擊距離內等冷卻 → 原地等", ranged(RangedStance.CHARGE).with(targetInFront()).fizzles(Move.STRIKE));
		expect(Move.CLOSE_IN, "彈道被擋、射不出去 → 重新決定後推進", ranged(RangedStance.SHOOT).fizzles(Move.SHOOT));
	}

	@Test
	void meleeTarget() {
		expect(Move.KITE, "拿弓、牠靠太近、退得開 → 先拉開", scene().with(bowAt(4)).works(Move.KITE));
		expect(Move.SHOOT, "近戰怪在 8 格外、有弓 → 先射", scene().with(bowAt(8)));
		expect(Move.FOOTWORK, "近戰怪在 6 格、弓還沒拉 → 不拉了(拉滿要 1 秒，來不及)，走位迎上去", scene().with(bowAt(6)));
		expect(Move.SHOOT, "弓拉到一半、牠在 5 格 → 拉完這一箭", scene().with(bowAt(5)).with(s -> s.drawCanFinish = true));
		expect(Move.GIVE_UP, "底線：自衛時算下來不值得打、跑得掉 → 收手", scene().with(targetInFront()).with(s -> s.worthFighting = false));
		expect(Move.STRIKE, "底線：不值得打但跑不掉 → 打", scene().with(targetInFront()).with(s -> {
			s.worthFighting = false;
			s.cannotOutrun = true;
		}));
		expect(Move.STRIKE, "主動狩獵、血還夠 → 不看勝算照打", scene().with(targetInFront()).with(s -> {
			s.worthFighting = false;
			s.hunting = true;
		}));
		expect(Move.GIVE_UP, "主動狩獵但血掉到回來線以下、不值得打 → 收手", scene().with(targetInFront()).with(s -> {
			s.worthFighting = false;
			s.hunting = true;
			s.belowRecoverHp = true;
		}));
		expect(Move.GIVE_UP, "困難難度主動狩獵、不值得打 → 收手", scene().with(s -> {
			s.worthFighting = false;
			s.hunting = true;
			s.hardDifficulty = true;
		}));
		expect(Move.WATER_FIGHT, "人在開放水域 → 浮著追、浮著打", scene().with(s -> s.waterFight = true));
		expect(Move.STRIKE, "目標在攻擊距離內 → 出手", scene().with(targetInFront()));
		expect(Move.HOLD, "正舉盾擋牠的揮擊 → 停著擋，不走位", scene().with(targetInFront()).with(s -> s.blockingSwing = true).fizzles(Move.STRIKE));
		expect(Move.HOLD, "底線：守門員不准打 → 停手", scene().with(targetInFront()).with(s -> s.heldByRules = true).fizzles(Move.STRIKE));
		expect(Move.SPACE_OUT, "劫毀獸暈眩中、冷卻沒好 → 站著等，不後退", scene().with(targetInFront()).with(s -> s.targetStunned = true).fizzles(Move.STRIKE));
		expect(Move.FOOTWORK, "貼身、冷卻沒好 → 走位", scene().with(targetInFront()).fizzles(Move.STRIKE));
		expect(Move.CLOSE_IN, "目標在 10 格外 → 走過去", scene());
		expect(Move.FOOTWORK, "目標在 5 格、附近有怪要顧 → 走位接近", scene().with(s -> s.distance = 5));
		expect(Move.CLOSE_IN, "附近沒有要顧的怪 → 直接走過去", scene().with(s -> {
			s.distance = 5;
			s.hasFootworkPlan = false;
		}));
		expect(Move.CLOSE_IN, "隔著牆看不到 → 繞過去", scene().with(s -> {
			s.distance = 5;
			s.sees = false;
		}));
	}

	private static RangedStance settle(RangedStance base, Consumer<boolean[]> flags) {
		// 0 finishShot、1 hunting、2 hard、3 shield、4 summoning、5 cornered
		boolean[] f = new boolean[6];
		flags.accept(f);
		return Tactics.settle(base, f[0], f[1], f[2], f[3], f[4], f[5]);
	}

	@Test
	void rangedStanceIsAdjustedToTheSituation() {
		assertEquals(RangedStance.COVER, settle(RangedStance.COVER, f -> {
		}), "自衛時打不贏 → 照樣找掩體");
		assertEquals(RangedStance.SHOOT, settle(RangedStance.COVER, f -> f[0] = true), "弓拉到一半又值得射 → 射完");
		assertEquals(RangedStance.CHARGE, settle(RangedStance.COVER, f -> f[1] = true), "主動狩獵、沒有盾 → 不躲，衝");
		assertEquals(RangedStance.GUARD_ADVANCE, settle(RangedStance.COVER, f -> {
			f[1] = true;
			f[3] = true;
		}), "主動狩獵、有盾 → 舉著盾推進");
		assertEquals(RangedStance.COVER, settle(RangedStance.COVER, f -> {
			f[1] = true;
			f[2] = true;
		}), "底線：困難難度主動狩獵打不贏 → 還是找掩體");
		assertEquals(RangedStance.CHARGE, settle(RangedStance.GUARD_ADVANCE, f -> f[4] = true), "喚魔者在召喚 → 趁機衝上去");
		assertEquals(RangedStance.CHARGE, settle(RangedStance.AMBUSH, f -> f[4] = true), "埋伏中牠開始召喚 → 衝上去");
		assertEquals(RangedStance.COVER, settle(RangedStance.COVER, f -> f[4] = true), "底線：打不贏時牠在召喚 → 不衝");
		assertEquals(RangedStance.SHOOT, settle(RangedStance.SHOOT, f -> f[4] = true), "正在對射 → 不改");
		assertEquals(RangedStance.GUARD_ADVANCE, settle(RangedStance.COVER, f -> {
			f[3] = true;
			f[5] = true;
		}), "該躲但被追著、找不到追兵 → 躲不了，舉盾推進");
		assertEquals(RangedStance.AMBUSH, settle(RangedStance.AMBUSH, f -> f[5] = true), "不是要找掩體時不受影響");
	}
}
