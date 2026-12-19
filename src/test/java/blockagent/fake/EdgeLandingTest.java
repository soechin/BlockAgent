package blockagent.fake;

import blockagent.game.tasks.TaskHarness;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EdgeLandingTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
		assertEquals("26.3", SharedConstants.getCurrentVersion().name(), "升版請重跑實機校準");
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@org.junit.jupiter.api.Test
	void switchAtBoundary() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-2, -3, 1, 1, 63, Blocks.STONE);
		c.standAt(0.5, 64, -1.5);
		BlockPos lever = new BlockPos(0, 64, 0);
		BlockPos door = lever.west();
		c.block(lever, Blocks.LEVER.defaultBlockState().setValue(net.minecraft.world.level.block.LeverBlock.FACE,
			net.minecraft.world.level.block.state.properties.AttachFace.FLOOR));
		c.block(door, Blocks.IRON_DOOR);
		c.block(door.above(), Blocks.IRON_DOOR.defaultBlockState().setValue(net.minecraft.world.level.block.DoorBlock.HALF,
			net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER));
		for (boolean open : new boolean[]{true, false}) {
			assertTrue(blockagent.game.act.Moves.useOn(c.mc, lever, net.minecraft.core.Direction.UP).consumesAction());
			h.ticks(20);
			for (BlockPos pos : java.util.List.of(door, door.above())) {
				assertEquals(open, c.serverBlock(pos).getValue(net.minecraft.world.level.block.DoorBlock.OPEN));
				assertEquals(open, c.clientBlock(pos).getValue(net.minecraft.world.level.block.DoorBlock.OPEN));
			}
		}
	}

	/** edge_landing。固定一格深的落點，岩漿只驗接觸。 */
	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.CsvSource({"water,20", "air,19", "lava,0"})
	void contact(String kind, int health) {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		BlockPos edge = new BlockPos(0, 64, 0);
		BlockPos pit = edge.west();
		c.floor(-2, -1, 1, 1, 63, Blocks.STONE);
		for (var side : net.minecraft.core.Direction.Plane.HORIZONTAL) c.block(pit.relative(side), Blocks.STONE);
		Block fluid = switch (kind) {
			case "water" -> Blocks.WATER;
			case "lava" -> Blocks.LAVA;
			default -> Blocks.AIR;
		};
		c.block(pit, fluid);
		c.player.getFoodData().setFoodLevel(16);
		c.standAt(-0.5, fluid == Blocks.LAVA ? 64 : 68, 0.5);
		h.ticks(30);
		assertTrue(c.level.isLoaded(edge) && c.level.isLoaded(pit));
		assertTrue(c.level.getBlockState(edge).is(Blocks.STONE) && c.level.getBlockState(pit).is(fluid));
		assertEquals(fluid == Blocks.LAVA, c.player.isInLava());
		assertEquals(fluid == Blocks.WATER, c.player.isInWater());
		if (fluid != Blocks.LAVA) assertEquals((float) health, c.player.getHealth(), "landing hp");
		// 額外注入只卸載西側一柱，非實機載入時序。
		c.unload(pit);
		assertTrue(c.level.isLoaded(edge) && !c.level.isLoaded(pit));
		assertTrue(c.level.getBlockState(pit).is(Blocks.VOID_AIR) && c.serverBlock(pit).is(fluid));
	}
}
