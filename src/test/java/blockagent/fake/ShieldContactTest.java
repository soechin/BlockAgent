package blockagent.fake;

import blockagent.game.tasks.TaskHarness;
import net.minecraft.SharedConstants;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShieldContactTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
		assertEquals("26.3", SharedConstants.getCurrentVersion().name(), "升版請重跑實機校準");
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** shield_contact，普通難度下，同一 tick 內的 4、3、6 點攻擊。 */
	@org.junit.jupiter.api.Test
	void frontThenBack() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-2, -3, 2, 3, 63, Blocks.STONE);
		c.standAt(0.5, 64, 0.5);
		c.player.setYRot(0);
		c.player.getFoodData().setFoodLevel(16);
		c.give(40, Items.SHIELD, 1);
		c.mc.options.keyUse.setDown(true);
		assertTrue(c.mc.gameMode.useItem(c.player, InteractionHand.OFF_HAND).consumesAction());
		for (int side : new int[]{1, -1}) {
			h.ticks(20);
			var zombie = c.spawn(EntityTypes.ZOMBIE, 0.5, 64, 0.5 + side * 2);
			c.entities.hurt(zombie, 4);
			assertEquals(side == 1 ? 20f : 16f, c.player.getHealth(), "first");
			c.entities.hurt(zombie, 3);
			assertEquals(side == 1 ? 20f : 16f, c.player.getHealth(), "weaker");
			c.entities.hurt(zombie, 6);
			assertEquals(side == 1 ? 20f : 14f, c.player.getHealth(), "stronger");
		}
	}
}
