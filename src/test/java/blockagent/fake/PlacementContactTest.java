package blockagent.fake;

import blockagent.game.tasks.TaskHarness;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import blockagent.game.act.Moves;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlacementContactTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
		assertEquals("26.3", SharedConstants.getCurrentVersion().name(), "升版請重跑實機校準");
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** placement_contact。耗材只查客戶端，伺服器背包由實機獨立核對。 */
	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.CsvSource({"dirt,1", "stairs,1", "occupied,2", "reverse,0"})
	void placeOrOpen(String mode, int kept) {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		BlockPos at = new BlockPos(0, 64, 2);
		c.floor(-1, -1, 1, 3, 63, Blocks.STONE);
		c.standAt(0.5, 64, 0.5);
		c.player.setYRot(0);
		boolean gate = mode.equals("reverse");
		boolean occupied = mode.equals("occupied");
		var item = mode.equals("stairs") ? Items.OAK_STAIRS : Items.DIRT;
		if (!gate) c.give(0, item, 2);
		if (gate) c.block(at, Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.FACING, Direction.NORTH));
		if (occupied) c.block(at, Blocks.STONE);
		var expected = switch (mode) {
			case "reverse" -> Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.OPEN, true)
				.setValue(FenceGateBlock.FACING, Direction.SOUTH);
			case "occupied" -> Blocks.STONE.defaultBlockState();
			case "stairs" -> Blocks.OAK_STAIRS.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.SOUTH);
			default -> Blocks.DIRT.defaultBlockState();
		};
		var result = Moves.useOn(c.mc, gate ? at : at.below(), gate ? Direction.NORTH : Direction.UP);
		assertTrue(result.consumesAction() != occupied, mode);
		assertEquals(expected, c.clientBlock(at), "prediction " + mode);
		var reply = occupied ? null : h.kit.tracker.observeUse(c.level, at);
		h.ticks(20);
		assertEquals(expected, c.serverBlock(at), "server " + mode);
		if (!occupied) {
			assertTrue(reply.isDone());
			assertEquals(expected, reply.join().state(), "reply " + mode);
		}
		assertEquals(expected, c.clientBlock(at), "settled " + mode);
		assertEquals(kept, c.count(item), "kept " + mode);
	}
}
