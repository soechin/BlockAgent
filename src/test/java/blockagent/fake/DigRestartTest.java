package blockagent.fake;

import blockagent.game.tasks.TaskHarness;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import blockagent.game.act.Confirm;
import blockagent.game.tasks.build.BreakTask;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DigRestartTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
		assertEquals("26.3", SharedConstants.getCurrentVersion().name(), "升版請重跑實機校準");
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** dig_restart。替身指定石頭的掉落表，驗工具門檻與取消。耐久由實機守。 */
	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
	void restart(boolean pick) {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-1, -1, 1, 4, 63, Blocks.STONE);
		c.standAt(0.5, 64, 0.5);
		BlockPos at = new BlockPos(0, 64, 3);
		c.block(at, Blocks.STONE);
		c.drops(Blocks.STONE, Items.COBBLESTONE, 1);
		if (pick) c.give(0, Items.STONE_PICKAXE, 1);
		assertTrue(c.mc.gameMode.startDestroyBlock(at, Direction.NORTH));
		assertTrue(c.mc.gameMode.continueDestroyBlock(at, Direction.NORTH));
		c.mc.gameMode.stopDestroyBlock();
		int sent = c.sent.size();
		h.ticks(20);
		assertEquals(sent, c.sent.size(), "cancel");
		assertTrue(c.serverBlock(at).is(Blocks.STONE));
		assertTrue(c.clientBlock(at).is(Blocks.STONE));
		assertTrue(h.start(new BreakTask(h.kit, at)).isOk());
		for (int i = 0; i < Confirm.BLOCK_BROKEN.ticks() && h.runner.hasActiveTask(); i++) h.tick();
		assertTrue(h.drain().stream().anyMatch(e -> e.type().equals("task_done") && e.text().contains("state=broken")));
		assertTrue(c.serverBlock(at).isAir() && c.clientBlock(at).isAir());
		int loot = c.world.entities.stream().filter(ItemEntity.class::isInstance).map(e -> ((ItemEntity) e).getItem())
			.filter(stack -> stack.is(Items.COBBLESTONE)).mapToInt(stack -> stack.getCount()).sum();
		assertEquals(pick ? 1 : 0, loot + c.count(Items.COBBLESTONE), "cobble");
	}
}
