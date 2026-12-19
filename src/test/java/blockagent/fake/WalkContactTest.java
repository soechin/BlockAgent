package blockagent.fake;

import blockagent.game.tasks.TaskHarness;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WalkContactTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
		assertEquals("26.3", SharedConstants.getCurrentVersion().name(), "升版請重跑實機校準");
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** walk_contact 的四條同向石地直道，尾牆在第六格。 */
	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.CsvSource({"flat,5,0", "slab,5,0.5", "wall,0,0", "jump,5,1"})
	void stopAtContact(String mode, int end, double rise) {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		BlockPos start = new BlockPos(0, 64, 0);
		c.floor(-1, -1, 1, 6, 63, Blocks.STONE);
		c.standAt(0.5, 64, 0.5);
		c.player.setYRot(0);
		for (int i = 1; i <= 5; i++) {
			if (!mode.equals("flat")) c.block(start.south(i), mode.equals("slab") ? Blocks.STONE_SLAB : Blocks.STONE);
		}
		for (int y = 0; y <= 3; y++) c.block(start.south(6).above(y), Blocks.STONE);
		h.ticks(5);
		c.mc.options.keyJump.setDown(mode.equals("jump"));
		c.mc.options.keyUp.setDown(true);
		h.ticks(40);
		c.mc.options.keyUp.setDown(false);
		c.mc.options.keyJump.setDown(false);
		h.ticks(20);
		assertEquals(end, c.player.blockPosition().getZ(), mode);
		assertEquals(64 + rise, c.player.getY(), mode);
		assertTrue(c.player.onGround(), mode);
	}
}
