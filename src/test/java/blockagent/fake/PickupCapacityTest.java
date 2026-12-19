package blockagent.fake;

import blockagent.game.tasks.TaskHarness;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PickupCapacityTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
		assertEquals("26.3", SharedConstants.getCurrentVersion().name(), "升版請重跑實機校準");
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** 26.3 pickup_capacity，地面兩件，依容量驗背包增量與剩餘物分別守恆。 */
	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(ints = {2, 1, 0})
	void partialPickup(int space) {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		BlockPos feet = new BlockPos(0, 64, 0);
		c.block(feet.below(), Blocks.STONE);
		c.standAt(0.5, 64, 0.5);
		c.give(0, Items.STONE, 64 - space);
		for (int i = 1; i < Inventory.INVENTORY_SIZE; i++) c.give(i, Items.DIRT, 64);
		c.dropAt(new ItemStack(Items.STONE, 2), feet);
		h.ticks(20);
		assertEquals(space, c.count(Items.STONE) - (64 - space), "gained");
		int left = c.world.entities.stream().filter(ItemEntity.class::isInstance)
			.mapToInt(e -> ((ItemEntity) e).getItem().getCount()).sum();
		assertEquals(2 - space, left, "left");
	}
}
