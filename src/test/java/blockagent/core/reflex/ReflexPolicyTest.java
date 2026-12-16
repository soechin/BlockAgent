package blockagent.core.reflex;

import blockagent.core.world.Hazards;
import blockagent.core.Event;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReflexPolicyTest {
	@Test
	void defenseCooldownIgnoresOldHitAndRespectsNewHit() {
		var cd = new DefenseCooldown();
		cd.put(42, 1000, 200);

		// 收手前 5 tick 剛被打過(995 <= 1000)：不可立刻繞過冷卻
		assertTrue(cd.isCoolingDown(42, 1001, 42, 995));
		// 剛好在收手同一 tick(1000)的傷害也不算新攻擊
		assertTrue(cd.isCoolingDown(42, 1005, 42, 1000));
		// 冷卻開始後的新攻擊(1005 > 1000)：立即解除冷卻
		assertFalse(cd.isCoolingDown(42, 1005, 42, 1005));
		// 另一隻怪物攻擊不影響 42 號的冷卻
		assertTrue(cd.isCoolingDown(42, 1050, 99, 1049));
		// 到期(1200)後解除
		assertFalse(cd.isCoolingDown(42, 1200, -1, -1000));
	}

	@Test
	void defenseCooldownOnlyWhenTheFightWasGivenUp() {
		assertEquals(DefenseCooldown.Scope.NONE, DefenseCooldown.scope(false, false, false), "飄出射程、看不到、走遠：威脅只是暫時消失，不冷卻");
		assertEquals(DefenseCooldown.Scope.TARGET, DefenseCooldown.scope(false, false, true), "打到時限放棄：這一隻冷卻");
		assertEquals(DefenseCooldown.Scope.GROUP, DefenseCooldown.scope(false, true, false), "打不贏脫身：整群冷卻");
		assertEquals(DefenseCooldown.Scope.GROUP, DefenseCooldown.scope(false, true, true), "脫身拖到時限：一起追來的也冷卻");
		assertEquals(DefenseCooldown.Scope.NONE, DefenseCooldown.scope(true, true, false), "被更高優先級反射搶佔：不冷卻");
	}

	@Test
	void retreatOutcomes() {
		assertEquals(ReflexPolicy.RetreatOutcome.RESUME, ReflexPolicy.retreatOutcome("recovered", 1));
		assertEquals(ReflexPolicy.RetreatOutcome.CANCEL_REPEAT, ReflexPolicy.retreatOutcome("recovered", 2));
		assertEquals(ReflexPolicy.RetreatOutcome.CANCEL_CANNOT_HEAL, ReflexPolicy.retreatOutcome("cannot_heal", 1));
		assertEquals(ReflexPolicy.RetreatOutcome.CANCEL_CANNOT_HEAL, ReflexPolicy.retreatOutcome("gave_up_after_60s", 1));
		assertEquals(ReflexPolicy.RetreatOutcome.RESUME, ReflexPolicy.retreatOutcome("turned_off", 2), "AI 關掉撤退時照 S9.4 恢復任務");
	}

	@Test
	void reflexEndWakesAiWhenControlReturns() {
		// 保命與撤退一律立刻送
		assertEquals(Event.Level.URGENT, ReflexPolicy.reflexEndLevel(true, true));
		assertEquals(Event.Level.URGENT, ReflexPolicy.reflexEndLevel(true, false));
		// 自衛/進食結束後沒有任務：AI 正等這則事件才能動，不可合併等 15 秒
		assertEquals(Event.Level.URGENT, ReflexPolicy.reflexEndLevel(false, false));
		// 任務接著做：AI 不必動手，照常合併
		assertEquals(Event.Level.BATCH, ReflexPolicy.reflexEndLevel(false, true));
	}

	@Test
	void keepAfloatFloatsInOpenWaterOnlyWhenIdleOrSubmerged() {
		// 浮在深水裡且無移動任務：保持按住空白鍵漂浮
		assertTrue(DrowningPolicy.shouldKeepAfloat(true, false, false, false, false, true, false));
		// 踩在 2 格深水底(頭已浸水)：即使 onGround=true 也要浮起來
		assertTrue(DrowningPolicy.shouldKeepAfloat(true, true, true, false, false, true, false));
		// 站在 1 格淺水裡且頭在水上：不要原地亂跳
		assertFalse(DrowningPolicy.shouldKeepAfloat(true, true, false, false, false, true, false));
		// 不在水裡、乘載具、創造飛行、頭頂有冰/洞頂、或有任務/反射控制移動時皆不插手
		assertFalse(DrowningPolicy.shouldKeepAfloat(false, false, false, false, false, true, false));
		assertFalse(DrowningPolicy.shouldKeepAfloat(true, false, false, true, false, true, false));
		assertFalse(DrowningPolicy.shouldKeepAfloat(true, false, false, false, true, true, false));
		assertFalse(DrowningPolicy.shouldKeepAfloat(true, false, false, false, false, false, false));
		assertFalse(DrowningPolicy.shouldKeepAfloat(true, false, false, false, false, true, true));
	}

	@Test
	void drowningSwimsStraightUpInOpenWaterAndPathsUnderCeiling() {
		assertEquals(DrowningPolicy.Action.SWIM_UP, DrowningPolicy.action(true));
		assertEquals(DrowningPolicy.Action.PATH_TO_AIR, DrowningPolicy.action(false));
	}

	@Test
	void defenseLootWaitsForSpawnCollectsNearbyAndTimesOutCleanly() {
		// 有可撿掉落物時即使空格為 0(可疊加)仍應啟動；沒有掉落物但剛在近處擊殺且有空格時也應短暫等待生成
		assertTrue(DefenseLoot.shouldStart(true, false, 0));
		assertTrue(DefenseLoot.shouldStart(false, true, 1));
		assertFalse(DefenseLoot.shouldStart(false, true, 0));
		assertFalse(DefenseLoot.shouldStart(false, false, 10));

		// 擊殺後尚未見掉落物且在生成時間窗內：等待生成
		assertEquals(DefenseLoot.Action.WAIT_SPAWN,
			DefenseLoot.action(5, 10, false, true, false));
		// 出現符合條件的掉落物：立刻前往撿取
		assertEquals(DefenseLoot.Action.COLLECT,
			DefenseLoot.action(22, 22, true, true, true));
		// 撿完且已看過掉落物：立刻結束，不必苦等時間窗
		assertEquals(DefenseLoot.Action.DONE,
			DefenseLoot.action(24, 24, false, true, true));
		// 無掉落物超過生成時間窗：立刻結束
		assertEquals(DefenseLoot.Action.DONE,
			DefenseLoot.action(DefenseLoot.SPAWN_TICKS, DefenseLoot.SPAWN_TICKS, false, true, false));
		// 超過總拾取上限(3 秒)：強制結束，避免卡住原任務
		assertEquals(DefenseLoot.Action.DONE,
			DefenseLoot.action(DefenseLoot.TIMEOUT_TICKS, 10, true, true, true));
	}

	@Test
	void lavaAvoidReplansAndExitsCleanlyInsteadOfFreezing() {
		// 找不到落腳點時的逃離半徑(Hazards.BURN_FOOTHOLD)須大於 3×3 切比雪夫對角線(√18 ≈ 4.24)，GoalRunAway 才不會停在 3 格內
		assertTrue(Hazards.BURN_FOOTHOLD * Hazards.BURN_FOOTHOLD > Hazards.BURN_CLEAR * Hazards.BURN_CLEAR * 2);

		// Baritone 正常移動中、未停滯：繼續等待
		assertEquals(LavaAvoidPolicy.Action.WAIT,
			LavaAvoidPolicy.action(false, true, true, 0, 10, 0));
		// Baritone 剛停止未滿 6 tick：先等待
		assertEquals(LavaAvoidPolicy.Action.WAIT,
			LavaAvoidPolicy.action(false, false, false, LavaAvoidPolicy.IDLE_TICKS - 1, 0, 0));
		// Baritone 停止滿 6 tick 且尚未重規劃：以目前周圍岩漿重規劃一次
		assertEquals(LavaAvoidPolicy.Action.REPLAN,
			LavaAvoidPolicy.action(false, false, false, LavaAvoidPolicy.IDLE_TICKS, 0, 0));
		// 已重規劃過且 Baritone 再次停止：若已離開相鄰格(dist 2–3)應回 MOVED_CLEAR，不發呆到 30 秒
		assertEquals(LavaAvoidPolicy.Action.MOVED_CLEAR,
			LavaAvoidPolicy.action(false, false, false, LavaAvoidPolicy.IDLE_TICKS, 0, LavaAvoidPolicy.MAX_REPLANS));
		// 已重規劃過但仍在岩漿旁無路可退：回 NO_PATH 交還控制權
		assertEquals(LavaAvoidPolicy.Action.NO_PATH,
			LavaAvoidPolicy.action(false, true, false, LavaAvoidPolicy.IDLE_TICKS, 0, LavaAvoidPolicy.MAX_REPLANS));
		// Baritone 雖標示忙碌但原地停滯 3 秒：先重算一次，仍停滯就收手
		assertEquals(LavaAvoidPolicy.Action.REPLAN,
			LavaAvoidPolicy.action(false, true, true, 0, LavaAvoidPolicy.STALL_TICKS, 0));
		assertEquals(LavaAvoidPolicy.Action.NO_PATH,
			LavaAvoidPolicy.action(false, true, true, 0, LavaAvoidPolicy.STALL_TICKS, LavaAvoidPolicy.MAX_REPLANS));
		// 真的在岩漿裡：不因重規劃次數達上限就提前放棄，每 20 tick 持續重規劃
		assertEquals(LavaAvoidPolicy.Action.WAIT,
			LavaAvoidPolicy.action(true, true, false, LavaAvoidPolicy.IDLE_TICKS, 0, 5));
		assertEquals(LavaAvoidPolicy.Action.REPLAN,
			LavaAvoidPolicy.action(true, true, false, LavaAvoidPolicy.IN_LAVA_REPLAN_TICKS, 0, 5));
	}
}
