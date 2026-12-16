package blockagent.game.world;


import blockagent.core.nav.NavCosts;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 尋路破塊防護與放置懲罰配置測試(R89)。 */
class RuleGuardTest {
	@Test
	void pathBreakProtectsFormalNaturalBuildsButAllowsScaffoldsAndClearing() {
		// 正式放置的自有天然材質建材(如紫水晶、凝灰岩、原木)：尋路一律禁拆，連 mine 同種方塊也不拆
		assertFalse(RuleGuard.allowPathBreak(false, true, false, false, false, true));
		assertFalse(RuleGuard.allowPathBreak(false, true, false, false, true, true));

		// 剛送出正式放置、等待伺服器確認中：在確認前也先保護
		assertFalse(RuleGuard.allowPathBreak(false, false, false, true, false, true));

		// 尋路自己墊腳放下的方塊(泥土或圓石)：允許尋路拆掉清路
		assertTrue(RuleGuard.allowPathBreak(false, true, true, false, false, true));
		assertTrue(RuleGuard.allowPathBreak(false, true, true, false, false, false));

		// 進行中 BuildTask 正要清除的格子：即使為自有方塊也允許拆
		assertTrue(RuleGuard.allowPathBreak(true, true, false, false, false, true));

		// 未入帳的天然方塊正常允許尋路開路
		assertTrue(RuleGuard.allowPathBreak(false, false, false, false, false, true));
	}

	@Test
	void diggingCostsMoreThanPlacingAndMoreNearProtectedBlocks() {
		assertTrue(NavCosts.PLACE_PENALTY_TICKS >= 60.0d && NavCosts.PLACE_PENALTY_TICKS <= 80.0d,
			"PLACE_PENALTY_TICKS 應落在 60–80 區間：" + NavCosts.PLACE_PENALTY_TICKS);
		assertTrue(NavCosts.BREAK_PENALTY_TICKS > NavCosts.PLACE_PENALTY_TICKS, "挖要比放貴：放下的墊腳拆得掉，挖掉的回不來");
		assertTrue(NavCosts.OWN_SCAFFOLD_BREAK_PENALTY_TICKS < NavCosts.BREAK_PENALTY_TICKS, "拆自己墊的方塊比挖天然方塊便宜");
		assertTrue(NavCosts.BREAK_PENALTY_TICKS < NavCosts.BESIDE_PROTECTED_BREAK_PENALTY_TICKS
			&& NavCosts.BESIDE_PROTECTED_BREAK_PENALTY_TICKS < NavCosts.TOUCHING_PROTECTED_BREAK_PENALTY_TICKS,
			"離受保護的方塊愈近挖起來愈貴");
	}
}
