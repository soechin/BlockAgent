package blockagent.core.combat;

import blockagent.core.combat.Incoming.Hit;
import blockagent.core.combat.Incoming.Kind;
import blockagent.core.combat.Strike.Call;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 出手的情境表：目標在攻擊距離內時，先擋、等、起跳還是砍。目標的實體編號一律是 1。 */
class StrikeTest {
	/** 一個情境：預設是有盾、站在地上、冷卻好了、能跳、附近沒有別的怪。 */
	private static final class Scene implements Strike.Facts {
		boolean shield = true;
		final List<Hit> hits = new ArrayList<>();
		boolean targetInItsReach;
		int weaponCooldown;
		boolean weaponReady = true;
		boolean midJump;
		boolean critReady;
		boolean critKills;
		boolean ableToJump = true;
		int frontAtLanding = Incoming.NEVER;
		boolean frontIsTarget = true;

		/** 目標 {@code eta} tick 後揮得到自己。 */
		Scene swing(int eta) {
			hits.add(new Hit(1, Kind.MELEE, eta, false));
			return this;
		}

		/** 別的近戰怪 {@code eta} tick 後貼上來。 */
		Scene other(int eta) {
			hits.add(new Hit(2, Kind.MELEE, eta, false));
			return this;
		}

		Scene inItsReach() {
			targetInItsReach = true;
			return this;
		}

		Scene cooling(int ticks) {
			weaponCooldown = ticks;
			weaponReady = false;
			ableToJump = false;
			return this;
		}

		Scene jumped(boolean ready) {
			midJump = true;
			critReady = ready;
			ableToJump = false;
			return this;
		}

		Scene noShield() {
			shield = false;
			return this;
		}

		Scene grounded() {
			ableToJump = false;
			return this;
		}

		@Override
		public boolean hasShield() {
			return shield;
		}

		@Override
		public Incoming incoming() {
			return Incoming.of(hits);
		}

		@Override
		public int target() {
			return 1;
		}

		@Override
		public boolean targetInItsReach() {
			return targetInItsReach;
		}

		@Override
		public int weaponCooldown() {
			return weaponCooldown;
		}

		@Override
		public boolean weaponReady() {
			return weaponReady;
		}

		@Override
		public boolean midJump() {
			return midJump;
		}

		@Override
		public boolean critReady() {
			return critReady;
		}

		@Override
		public boolean critKills() {
			return critKills;
		}

		@Override
		public boolean ableToJump() {
			return ableToJump;
		}

		@Override
		public int frontAtLanding() {
			return frontAtLanding;
		}

		@Override
		public boolean frontIsTarget() {
			return frontIsTarget;
		}
	}

	private static Scene scene() {
		return new Scene();
	}

	private static void expect(Call call, String what, Scene scene) {
		assertEquals(call, Strike.decide(scene), what);
	}

	@Test
	void blocksASwingThatWouldLandBeforeTheShieldIsBackUp() {
		expect(Call.BLOCK, "底線：目標貼著、5 tick 後揮手，砍一下再舉盾要 9 tick → 先擋", scene().inItsReach().swing(5).grounded());
		expect(Call.BLOCK, "底線：目標貼著、8 tick 後揮手 → 先擋", scene().inItsReach().swing(8).grounded());
		expect(Call.HIT, "目標剛揮完(還要 9 tick)→ 砍", scene().inItsReach().swing(9).grounded());
		expect(Call.HIT, "底線：沒有盾就沒得擋 → 砍", scene().noShield().inItsReach().swing(2).grounded());
		Scene silent = scene().inItsReach().grounded();
		silent.hits.add(new Hit(1, Kind.MELEE, 0, false).blockable(false));
		expect(Call.HIT, "貼著很久都不揮手的怪(用身體撞)：不等牠 → 砍", silent);
		Scene diver = scene().inItsReach().grounded();
		diver.hits.add(new Hit(1, Kind.DIVE, 0, false));
		expect(Call.HIT, "飛撲的怪看不出時機：不等 → 砍", diver);
	}

	@Test
	void strikesFirstWhileTheTargetIsStillOnItsWay() {
		expect(Call.HIT, "目標還沒貼上來、自己現在就能出手 → 先砍(擊退牠)", scene().swing(4).grounded());
		expect(Call.BLOCK, "冷卻沒好、目標 6 tick 內就到 → 先舉盾", scene().swing(6).cooling(1));
		expect(Call.BLOCK, "冷卻還要 10 tick、目標 8 tick 就到 → 先舉盾", scene().swing(8).cooling(10));
		expect(Call.WAIT, "冷卻剩 2 tick、目標 8 tick 才到 → 等冷卻好直接砍", scene().swing(8).cooling(2));
		expect(Call.WAIT, "目標 9 tick 後才到 → 不必擋，等冷卻", scene().swing(9).cooling(10));
	}

	@Test
	void midJumpEitherFinishesTheCritOrGivesItUp() {
		expect(Call.WAIT, "跳起來還沒往下掉 → 等", scene().jumped(false));
		expect(Call.CRIT, "往下掉了、冷卻好了 → 暴擊", scene().jumped(true));
		expect(Call.BLOCK, "滯空中目標貼上來、7 tick 後揮手，這一下打不死 → 放棄暴擊改擋", scene().jumped(true).inItsReach().swing(7));
		Scene kill = scene().jumped(true).inItsReach().swing(7);
		kill.critKills = true;
		expect(Call.CRIT, "同上但這一下打得死 → 砍", kill);
		expect(Call.BLOCK, "滯空中還不能暴擊、目標 5 tick 後揮手 → 先擋", scene().jumped(false).inItsReach().swing(5));
		expect(Call.CRIT, "暴擊成立、目標還在路上 → 砍完再說", scene().jumped(true).swing(4));
		expect(Call.BLOCK, "還不能暴擊、目標 6 tick 內就到 → 先擋", scene().jumped(false).swing(6));
	}

	@Test
	void jumpsOnlyWhenNothingArrivesBeforeTheShieldIsBackUp() {
		expect(Call.JUMP, "附近沒有別的怪、目標不會還手 → 跳", scene());
		expect(Call.JUMP, "目標貼著、剛揮完(16 tick 後才再揮)→ 跳", scene().inItsReach().swing(16));
		expect(Call.HIT, "目標貼著、14 tick 後揮手：落地砍完盾舉不回來 → 不跳，直接砍", scene().inItsReach().swing(14));
		expect(Call.HIT, "底線：別的近戰怪 9 tick 後到，滯空要 10 tick → 不跳", scene().other(9));
		expect(Call.HIT, "別的近戰怪 12 tick 後到：跳劈擊退不了牠，落地來不及舉盾 → 不跳", scene().other(12));
		expect(Call.JUMP, "別的近戰怪 16 tick 後才到 → 跳", scene().other(16));
		expect(Call.JUMP, "沒有盾：只看滯空那一段，12 tick 後才到 → 跳", scene().noShield().other(12));
		expect(Call.HIT, "沒有盾：9 tick 後到 → 不跳", scene().noShield().other(9));
		Scene drift = scene();
		drift.frontAtLanding = 8;
		expect(Call.HIT, "照現在的速度漂過去會落在最先到的怪面前 → 不跳", drift);
		Scene driftOther = scene();
		driftOther.frontAtLanding = 12;
		driftOther.frontIsTarget = false;
		expect(Call.HIT, "落點離別的近戰怪 12 tick → 不跳", driftOther);
		expect(Call.WAIT, "冷卻沒好、也不能跳 → 等", scene().cooling(5));
	}

	@Test
	void jumpCritOnlyWhenWorthIt() {
		assertTrue(Strike.shouldJumpForCrit(true, false, false, true, 0.625, 0.7f, false));
		assertFalse(Strike.shouldJumpForCrit(true, false, false, false, 0.625, 0.7f, false), "頭上沒空間");
		assertFalse(Strike.shouldJumpForCrit(true, true, false, true, 0.625, 0.7f, false), "在水裡");
		assertFalse(Strike.shouldJumpForCrit(true, false, false, true, 0.25, 0.7f, false), "空手");
		assertFalse(Strike.shouldJumpForCrit(true, false, false, true, 0.625, 0.7f, true), "正在擋箭");
		assertTrue(Strike.shouldJumpForCrit(true, false, false, true, 0.625, 1f, false), "冷卻已滿也跳(擊退後重新貼上時冷卻總是滿的)");
		assertTrue(Strike.critReady(false, 0.07, 0.95f));
		assertFalse(Strike.critReady(false, 0, 0.95f), "還在往上跳或剛到最高點");
	}
}
