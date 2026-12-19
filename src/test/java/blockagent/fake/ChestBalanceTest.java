package blockagent.fake;

import blockagent.game.tasks.TaskHarness;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import blockagent.game.Inv;
import blockagent.game.act.Moves;
import net.minecraft.core.Direction;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChestBalanceTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
		assertEquals("26.3", SharedConstants.getCurrentVersion().name(), "升版請重跑實機校準");
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** chest_balance。關閉後查箱子本體與玩家背包，獨立的伺服器背包由實機核對。 */
	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.CsvSource({"false,2,0", "true,64,1"})
	void closeAfterClick(boolean quick, int kept, int left) {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		BlockPos at = new BlockPos(0, 64, 2);
		c.floor(-1, -1, 1, 3, 63, Blocks.STONE);
		c.standAt(0.5, 64, 0.5);
		var chest = c.chest(at);
		chest.setItem(0, new ItemStack(Items.STONE, 2));
		if (quick) {
			c.give(0, Items.STONE, 63);
			for (int i = 1; i < Inv.MAIN_SIZE; i++) c.give(i, Items.DIRT, 64);
		}
		Moves.useOn(c.mc, at, Direction.NORTH);
		h.ticks(c.serverDelay);
		var menu = c.player.containerMenu;
		assertTrue(menu instanceof net.minecraft.world.inventory.ChestMenu);
		assertEquals(2, menu.getSlot(0).getItem().getCount());
		Inv.click(c.mc, menu, 0, 0, quick ? ContainerInput.QUICK_MOVE : ContainerInput.PICKUP);
		assertEquals(left, menu.getSlot(0).getItem().getCount(), "predicted slot");
		assertEquals(quick ? 0 : 2, menu.getCarried().getCount(), "cursor");
		c.player.closeContainer();
		h.ticks(c.serverDelay);
		assertTrue(c.player.containerMenu == c.player.inventoryMenu && c.player.inventoryMenu.getCarried().isEmpty());
		assertEquals(left, chest.countItem(Items.STONE), "chest");
		assertEquals(kept, c.count(Items.STONE), "kept");
	}
}
