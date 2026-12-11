package blockagent.core.combat;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 現在該對付誰：威脅排序、換目標的四種理由。 */
class TargetingTest {
	@Test
	void pursueRangedUntilMeleePressureClosesTheAttackWindow() {
		int window = Targeting.pursuitWindow(4, 12, 6);
		assertEquals(18, window);
		assertFalse(Targeting.shouldFightPursuer(4, 9, window, 1, 0.14, 0.28, 6, true));
		assertTrue(Targeting.shouldFightPursuer(4, 9, window, 1, 0.30, 0.28, 6, true));
		assertTrue(Targeting.shouldFightPursuer(8, 10, window, 14, 0.14, 0.28, 6, true));
		assertFalse(Targeting.shouldFightPursuer(4, 20, window, 14, 0.30, 0.28, 6, true));
		assertFalse(Targeting.shouldFightPursuer(4, 9, window, 1, 0.35, 0.28, 6, false));
		assertTrue(Targeting.shouldFightPursuer(4, 9, window, 14, 0.35, 0.28, 6, false));
	}

	@Test
	void combatPriorityAndDistanceDecideWhichThreatToHandleFirst() {
		var incoming = new Targeting.ThreatSignals(5, true, false, false, false, true, false, false);
		var aiming = new Targeting.ThreatSignals(9, true, false, true, false, false, false, false);
		int creeper = Targeting.targetPriority(ThreatKind.EXPLODER, incoming, 8);
		int archer = Targeting.targetPriority(ThreatKind.RANGED, aiming, 8);
		assertFalse(Targeting.ranksBefore(creeper, 5, archer, 9), "單純已膨脹但不接近、也沒有敵意的遠處苦力怕會跳過");
		var pushing = new Targeting.ThreatSignals(5, true, false, false, true, true, false, false);
		assertTrue(Targeting.ranksBefore(Targeting.targetPriority(ThreatKind.EXPLODER, pushing, 8), 5, archer, 9));
		assertTrue(Targeting.ranksBefore(archer, 8, archer, 9));
		var hidden = new Targeting.ThreatSignals(2, false, false, true, false, false, false, false);
		assertEquals(Targeting.THREAT_IGNORED, Targeting.targetPriority(ThreatKind.RANGED, hidden, 8));
		// 跑不掉的快怪(例如 4 格內的豬布林蠻兵)優先度為 2，不應被 6 格外的遠程怪(優先度 3)搶走目標
		var brute = new Targeting.ThreatSignals(4.2, true, false, true, true, false, false, false, true);
		int brutePri = Targeting.targetPriority(ThreatKind.MELEE, brute, 8);
		assertEquals(2, brutePri);
		assertTrue(Targeting.ranksBefore(brutePri, 4.2, 50, archer, 6.0, 20, 6));
		// 同為貼身優先度時，優先集火明顯較低血的目標(例如 20 HP 凋零骷髏優先於 50 HP 豬布林蠻兵)
		assertTrue(Targeting.ranksBefore(2, 2.8, 20, 2, 2.0, 50, 6));
		assertFalse(Targeting.ranksBefore(2, 2.0, 50, 2, 2.8, 20, 6));
	}

	@Test
	void meleeFrontSwitchFocusesKillableTargetsInsteadOfPingPonging() {
		// 原目標殘血兩刀內可收頭且在貼身範圍內：不轉火
		assertFalse(Targeting.shouldSwitchMeleeFront(3.0, true, 10, 20, 5, 3, 10));
		// 原目標 15 HP 與新怪 20 HP 血量相近且仍在 4.5 格內：維持集火不輪流砍
		assertFalse(Targeting.shouldSwitchMeleeFront(3.2, true, 15, 20, 5, 3, 10));
		// 原目標 38 HP(豬布林蠻兵)，新貼近怪 20 HP(凋零骷髏)：明顯較低血，改先收頭減員
		assertTrue(Targeting.shouldSwitchMeleeFront(3.2, true, 38, 20, 6, 3, 10));
		// 原目標已被打飛超過 MELEE_STICKY_RANGE(6 格)或失去視線：照常切向先貼近的怪
		assertFalse(Targeting.shouldSwitchMeleeFront(5.0, true, 10, 20, 5, 3, 10));
		assertTrue(Targeting.shouldSwitchMeleeFront(6.5, true, 10, 20, 5, 3, 10));
		assertTrue(Targeting.shouldSwitchMeleeFront(2.5, false, 10, 20, 5, 3, 10));
		// 新怪還不會在安全窗內打到自己：不切
		assertFalse(Targeting.shouldSwitchMeleeFront(6.5, true, 38, 20, 6, 12, 10));
	}

	@Test
	void pursuerIsHandledBeforeItLandsAHit() {
		// 追兵在 margin(6)內即使遠程目標可揮擊也不延後處理；著火追兵在 swingSafe 內即提前處理
		assertTrue(Targeting.shouldCheckPursuer(6, 6, 9, true, false));
		assertTrue(Targeting.shouldCheckPursuer(8, 6, 9, true, true));
		assertTrue(Targeting.shouldCheckPursuer(8, 6, 9, false, false));
		assertFalse(Targeting.shouldCheckPursuer(8, 6, 9, true, false));
	}

	@Test
	void moreUrgentThreatTakesOverTheCurrentTarget() {
		// 更急的(數字較小)才換；同級或較不急的不換
		assertTrue(Targeting.takesOver(1, 4, false, false, false, false));
		assertFalse(Targeting.takesOver(4, 4, false, false, false, false));
		assertFalse(Targeting.takesOver(4, 2, false, false, false, false));
		// 現在的目標沒了：挑到誰就換誰
		assertTrue(Targeting.takesOver(4, 2, false, true, false, false));
		// 挑到的就是現在的目標：不必換
		assertFalse(Targeting.takesOver(0, 4, true, false, false, false));
		// 正擋著快打到自己的近戰怪：只有快爆的苦力怕、要躲的(0、1)才值得轉身
		assertFalse(Targeting.takesOver(2, 4, false, false, true, false));
		assertFalse(Targeting.takesOver(3, 4, false, true, true, false));
		assertTrue(Targeting.takesOver(0, 4, false, false, true, false));
		assertTrue(Targeting.takesOver(1, 4, false, false, true, false));
		// 戰鬥自己會當追兵處理的近戰怪：不換，免得丟掉正在追的遠程怪
		assertFalse(Targeting.takesOver(2, 3, false, false, false, true));
	}

	// ---- 一次評分後挑一隻(choose) ----

	/** 一場自衛中的近戰：目標 3 格外看得到、滿血，自己的武器一下 6，下一刀 10 tick 後出得了手。 */
	private static final class Scene implements Targeting.Fight {
		int engagedPriority = 4;
		boolean holdingFront;
		boolean hunting;
		boolean outmatched;
		boolean leavingDeepWater;
		boolean cannotOutrun;
		boolean rangedPursuit;
		boolean wantsCover;
		boolean detoured;
		int attackWindow = 18;
		int pressedFor;
		long ticksSinceFrontSwitch = 100;
		double distance = 3;
		boolean sees = true;
		double targetHp = 20;
		int nextMelee = 3;

		@Override
		public int target() {
			return 1;
		}

		@Override
		public boolean targetGone() {
			return false;
		}

		@Override
		public int engagedPriority() {
			return engagedPriority;
		}

		@Override
		public boolean holdingFront() {
			return holdingFront;
		}

		@Override
		public Posture.Terms terms() {
			return hunting ? Posture.Terms.HUNT : Posture.Terms.DEFENCE;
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
		public boolean rangedPursuit() {
			return rangedPursuit;
		}

		@Override
		public boolean wantsCover() {
			return wantsCover;
		}

		@Override
		public boolean detoured() {
			return detoured;
		}

		@Override
		public int attackWindow() {
			return attackWindow;
		}

		@Override
		public int pressedFor(int rival) {
			return pressedFor;
		}

		@Override
		public double travelSpeed() {
			return 0.28;
		}

		@Override
		public long ticksSinceFrontSwitch() {
			return ticksSinceFrontSwitch;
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
		public double targetHp() {
			return targetHp;
		}

		@Override
		public double weaponDamage() {
			return 6;
		}

		@Override
		public int nextMelee() {
			return nextMelee;
		}

		@Override
		public int strikeWindow() {
			return 10;
		}

		Scene with(java.util.function.Consumer<Scene> change) {
			change.accept(this);
			return this;
		}
	}

	private static final Targeting.Rival TARGET = new Targeting.Rival(1, 4, 3, 20, true);

	private static Targeting.Rival rival(int id, int priority, double hp) {
		return new Targeting.Rival(id, priority, 4, hp, true);
	}

	/** 站位算出來最先貼上來的近戰怪(不必另外處理的威脅：優先度與目標同級)。 */
	private static Targeting.Rival front(int id, double hp) {
		return new Targeting.Rival(id, 4, 2, hp, true, 3, true, null, false, false);
	}

	private static Targeting.Rival chaser(int id) {
		return new Targeting.Rival(id, Targeting.THREAT_IGNORED, 5, 20, true, 12, false, null, true, false);
	}

	private static Targeting.Rival winnable(int id) {
		return new Targeting.Rival(id, Targeting.THREAT_IGNORED, 3, 20, true, 8, false, null, false, true);
	}

	private static void expect(Targeting.Why why, int id, String scenario, Scene scene, Targeting.Rival... others) {
		java.util.List<Targeting.Rival> rivals = new java.util.ArrayList<>(java.util.List.of(TARGET));
		rivals.addAll(java.util.List.of(others));
		Targeting.Pick pick = Targeting.choose(scene, rivals);
		if (why == null) {
			assertNull(pick, scenario);
			return;
		}
		assertNotNull(pick, scenario);
		assertEquals(why, pick.why(), scenario);
		assertEquals(id, pick.rival().id(), scenario);
	}

	private static Scene fight() {
		return new Scene();
	}

	@Test
	void theMostUrgentRivalIsPickedFirst() {
		var creeper = rival(2, 0, 20);
		var zombie = rival(3, 4, 20);
		var ignored = rival(4, Targeting.THREAT_IGNORED, 20);
		assertEquals(creeper, Targeting.mostUrgent(java.util.List.of(zombie, creeper, ignored), 6));
		assertNull(Targeting.mostUrgent(java.util.List.of(ignored), 6), "沒有該處理的 → 不挑");
		// 同級：近的先；差不多近就先打一刀收得掉的
		var near = new Targeting.Rival(5, 4, 2, 20, true);
		var far = new Targeting.Rival(6, 4, 9, 20, true);
		assertEquals(near, Targeting.mostUrgent(java.util.List.of(far, near), 6));
	}

	@Test
	void aMoreUrgentThreatTakesOver() {
		expect(Targeting.Why.MORE_URGENT, 2, "底線：快爆的苦力怕摸過來 → 改處理牠", fight(), rival(2, 0, 20));
		expect(null, 0, "同樣急 → 不換", fight(), rival(2, 4, 20));
		expect(null, 0, "主動狩獵只打指定的目標 → 不換", fight().with(s -> s.hunting = true), rival(2, 0, 20));
		expect(null, 0, "底線：正擋著快打到自己的近戰怪，轉身會被打背 → 一般威脅不換", fight().with(s -> s.holdingFront = true),
			rival(2, 2, 20));
		expect(Targeting.Why.MORE_URGENT, 2, "正擋著近戰怪，但來的是快爆的苦力怕 → 換", fight().with(s -> s.holdingFront = true),
			rival(2, 0, 20));
		expect(Targeting.Why.MORE_URGENT, 2, "脫身中有更急的 → 照樣換", fight().with(s -> s.outmatched = true), rival(2, 1, 20));
		expect(null, 0, "追遠程怪時靠過來的近戰怪 → 交給追兵那一套，不整個換過去",
			fight().with(s -> s.rangedPursuit = true), rival(2, 2, 20));
		expect(Targeting.Why.MORE_URGENT, 2, "追遠程怪時來的是苦力怕(不是走過來打的)→ 換", fight().with(s -> s.rangedPursuit = true),
			new Targeting.Rival(2, 0, 4, 20, false));
	}

	@Test
	void theFrontRunnerInAMelee() {
		Scene knockedAway = fight().with(s -> s.distance = 6.5);
		expect(Targeting.Why.FRONT_RUNNER, 2, "原目標被打飛、別的近戰怪先到 → 改打牠", knockedAway, front(2, 20));
		expect(Targeting.Why.FRONT_RUNNER, 2, "先到的那隻血明顯較少 → 先收掉牠", fight().with(s -> s.targetHp = 38), front(2, 20));
		expect(null, 0, "原目標還在身邊、血量相近 → 集火，不輪流砍", fight(), front(2, 20));
		expect(null, 0, "剛換過(10 tick 前)→ 不再換", fight().with(s -> {
			s.distance = 6.5;
			s.ticksSinceFrontSwitch = 10;
		}), front(2, 20));
		expect(null, 0, "先到的那隻還要很久才打得到 → 不換", fight().with(s -> {
			s.distance = 6.5;
			s.nextMelee = 12;
		}), front(2, 20));
		expect(null, 0, "主動狩獵 → 不換", fight().with(s -> {
			s.distance = 6.5;
			s.hunting = true;
		}), front(2, 20));
		expect(null, 0, "正在追遠程怪 → 近戰壓力當追兵處理，不直接換", fight().with(s -> {
			s.distance = 6.5;
			s.rangedPursuit = true;
		}), front(2, 20));
	}

	@Test
	void turningOnAChaserOrClearingMeleeFirst() {
		Scene fleeing = fight().with(s -> {
			s.outmatched = true;
			s.cannotOutrun = true;
		});
		expect(Targeting.Why.CHASER, 2, "底線：脫身途中被跑不掉的怪追上 → 回頭打牠", fleeing, chaser(2));
		expect(null, 0, "跑不掉的那隻看不到 → 沒有對象可換", fleeing, rival(2, Targeting.THREAT_IGNORED, 20));
		expect(null, 0, "只是放棄深水裡的目標 → 沒有東西在追，不回頭", fight().with(s -> {
			s.outmatched = true;
			s.cannotOutrun = true;
			s.leavingDeepWater = true;
		}), chaser(2));
		Scene hiding = fight().with(s -> {
			s.rangedPursuit = true;
			s.wantsCover = true;
		});
		expect(Targeting.Why.CLEAR_FIRST, 2, "該躲射手、拖住自己的近戰怪打得贏 → 先清牠", hiding, winnable(2));
		expect(null, 0, "該躲射手、沒有打得贏的近戰怪 → 不換(照打法收手)", hiding, rival(2, Targeting.THREAT_IGNORED, 20));
		expect(Targeting.Why.CHASER, 3, "該躲射手卻被跑不掉的怪追著 → 回頭打牠，不先清別的", fight().with(s -> {
			s.rangedPursuit = true;
			s.wantsCover = true;
			s.cannotOutrun = true;
		}), winnable(2), chaser(3));
		expect(null, 0, "對射或推進中 → 不為近戰怪換目標", fight().with(s -> s.rangedPursuit = true), winnable(2), chaser(3));
	}

	/** 追遠程怪時貼過來的近戰追兵：幾 tick 後打得到、走一步之後幾 tick 後打得到、追來的速度。 */
	private static Targeting.Rival pursuer(int id, int arrivesIn, int afterStep, double speed) {
		return new Targeting.Rival(id, Targeting.THREAT_IGNORED, 4, 20, true, arrivesIn, false, new Targeting.Pursuit(speed, true, afterStep),
			false, false);
	}

	@Test
	void aPursuerIsFacedWhenItCannotBeShaken() {
		java.util.function.Consumer<Scene> chasingArcher = s -> s.rangedPursuit = true;
		expect(Targeting.Why.PURSUER, 2, "底線：跟自己一樣快的追兵 4 tick 後就打得到、走一步也甩不開 → 先回頭打牠",
			fight().with(chasingArcher), pursuer(2, 4, 9, 0.30));
		expect(null, 0, "追兵比自己慢、才剛貼上來 → 繼續追遠程怪", fight().with(chasingArcher), pursuer(2, 4, 9, 0.14));
		expect(Targeting.Why.PURSUER, 2, "慢的追兵一直封著進攻的方向(14 tick)→ 正面處理", fight().with(chasingArcher).with(s -> s.pressedFor = 14),
			pursuer(2, 8, 10, 0.14));
		expect(null, 0, "走一步就拉得開(走完牠還要 20 tick 才到)→ 不必回頭", fight().with(chasingArcher).with(s -> s.pressedFor = 14),
			pursuer(2, 4, 20, 0.30));
		expect(null, 0, "追兵還遠(超過出手要的空檔)→ 不理", fight().with(chasingArcher), pursuer(2, 18, 18, 0.30));
		expect(Targeting.Why.PURSUER, 3, "兩隻追兵 → 處理先到的那一隻", fight().with(chasingArcher), pursuer(2, 6, 9, 0.30), pursuer(3, 4, 9, 0.30));
		expect(null, 0, "已經回頭在打追兵 → 不再換到別隻追兵", fight().with(chasingArcher).with(s -> s.detoured = true), pursuer(2, 4, 9, 0.30));
		expect(null, 0, "不是在追遠程怪 → 沒有追兵這回事", fight(), pursuer(2, 4, 9, 0.30));
		expect(Targeting.Why.PURSUER, 2, "該躲射手、又有甩不開的追兵 → 先打追兵", fight().with(chasingArcher).with(s -> s.wantsCover = true),
			pursuer(2, 4, 9, 0.30), winnable(3));
		assertNull(Targeting.nearestPursuer(java.util.List.of(TARGET)), "沒有追兵");
		assertEquals(3, Targeting.nearestPursuer(java.util.List.of(pursuer(2, 6, 6, 0.14), pursuer(3, 6, 6, 0.30))).id(), "同時到 → 取跑得快的");
	}

	@Test
	void gearedPlayerClearsNearbyMeleeBeforeDisengagingFromRanged() {
		// 對應 group_geared：普通難度全鐵甲+石劍+盾，面對 2 骷髏(12 格 90°)與 2 殭屍(5 格)，
		// 硬衝 12 格骷髏會超過停手線，但先清 5 格殭屍完全打得贏
		var geared = new Fighter(20, 5, 0.625, 15, true, false, false, true,
			Fighter.Difficulty.NORMAL, 0, 8.5);
		var twoZombies = List.of(Odds.meleeThreatOf("zombie"), Odds.meleeThreatOf("zombie"));
		assertEquals(RangedStance.COVER,
			RangedStance.of(geared, 12, false, false, 20, twoZombies, 1.0, 2.0));
		assertTrue(Targeting.shouldClearMeleeBeforeRanged(geared, 20, 5, twoZombies, 1.0, 0, 0));
		assertTrue(Targeting.shouldClearMeleeBeforeRanged(geared, 20, 5, twoZombies, 2.0, 0, 0));
		// 空手(group_cover / ring_unarmed)連近戰也打不贏，仍直接脫身
		var unarmed = new Fighter(20, 1, 0.25, 0, false, false, false, false,
			Fighter.Difficulty.NORMAL, 0, 14.0);
		assertFalse(Targeting.shouldClearMeleeBeforeRanged(unarmed, 20, 5, twoZombies, 2.0, 0, 0));
	}
}
