package blockagent.game.world;


import blockagent.Vanilla;
import blockagent.core.nav.NavCosts;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BeehiveBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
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

	/** 右鍵會改變方塊的工具與物品都要認得(SPEC §2.3)；呼叫端 {@code MultiPlayerGameModeMixin} 靠它擋下對別人方塊的改動。 */
	@Test
	void toolsThatChangeTheClickedBlockAreRecognized() {
		Vanilla.boot();
		BlockState stone = Blocks.STONE.defaultBlockState();
		BlockState unlitCampfire = Blocks.CAMPFIRE.defaultBlockState().setValue(CampfireBlock.LIT, false);
		BlockState fullHive = Blocks.BEEHIVE.defaultBlockState().setValue(BeehiveBlock.HONEY_LEVEL, BeehiveBlock.MAX_HONEY_LEVELS);
		BlockState cauldron = Blocks.CAULDRON.defaultBlockState();

		// 斧頭、鏟子、鋤頭：不看那一格，一律當成會改
		assertChanges(Items.STONE_AXE, Blocks.COPPER_BLOCK.waxed().unaffected().defaultBlockState());
		assertChanges(Items.STONE_SHOVEL, Blocks.CAMPFIRE.defaultBlockState());
		assertChanges(Items.STONE_HOE, Blocks.DIRT_PATH.defaultBlockState());
		// 點火、催熟、上蠟、塗告示牌、採蜂箱、刻南瓜、煉藥鍋裝倒
		assertChanges(Items.FLINT_AND_STEEL, unlitCampfire);
		assertChanges(Items.FIRE_CHARGE, Blocks.TNT.defaultBlockState());
		assertChanges(Items.BONE_MEAL, Blocks.WHEAT.defaultBlockState());
		assertChanges(Items.HONEYCOMB, Blocks.COPPER_BLOCK.weathering().unaffected().defaultBlockState());
		assertChanges(Items.GLOW_INK_SAC, Blocks.OAK_SIGN.defaultBlockState());
		assertChanges(Items.SHEARS, fullHive);
		assertChanges(Items.GLASS_BOTTLE, fullHive);
		assertChanges(Items.SHEARS, Blocks.PUMPKIN.defaultBlockState());
		assertChanges(Items.POWDER_SNOW_BUCKET, cauldron);
		assertChanges(Items.WATER_BUCKET, cauldron);

		// 改不了那一格的組合不擋：一般物品、點不著或催不熟的方塊、還沒滿的蜂箱
		assertLeaves(Items.STICK, cauldron);
		assertLeaves(Items.FLINT_AND_STEEL, stone);
		assertLeaves(Items.BONE_MEAL, stone);
		assertLeaves(Items.HONEYCOMB, stone);
		assertLeaves(Items.SHEARS, Blocks.BEEHIVE.defaultBlockState());
		assertLeaves(Items.GLASS_BOTTLE, stone);
	}

	private static void assertChanges(Item tool, BlockState state) {
		assertTrue(RuleGuard.toolWouldChange(new ItemStack(tool), state), tool + " 對 " + state + " 應算會改變方塊");
	}

	private static void assertLeaves(Item tool, BlockState state) {
		assertFalse(RuleGuard.toolWouldChange(new ItemStack(tool), state), tool + " 對 " + state + " 不算會改變方塊");
	}
}
