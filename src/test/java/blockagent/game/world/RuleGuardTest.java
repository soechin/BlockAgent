package blockagent.game.world;


import blockagent.game.nav.baritone.BaritoneNav;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 尋路破塊防護與 Baritone 放置懲罰配置測試(R89)。 */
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
	void placementPenaltyExceedsBreakPenaltyWithinConfiguredRange() {
		assertTrue(BaritoneNav.BLOCK_PLACEMENT_PENALTY >= 60.0d && BaritoneNav.BLOCK_PLACEMENT_PENALTY <= 80.0d,
			"blockPlacementPenalty 應落在 60–80 區間：" + BaritoneNav.BLOCK_PLACEMENT_PENALTY);
		assertTrue(BaritoneNav.BLOCK_PLACEMENT_PENALTY > BaritoneNav.BLOCK_BREAK_ADDITIONAL_PENALTY,
			"放置代價應高於破塊額外懲罰");
	}
}
