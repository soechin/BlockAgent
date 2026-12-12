package blockagent.game.act;

import blockagent.core.result.Outcome;
import blockagent.game.world.OwnershipTracker.Confirmation;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceGateBlock;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class UseBlockTest {
	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	@Test
	void gateUsesServerStateEvenWhenPredictionSaysClosed() {
		var closed = Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.OPEN, false);
		var open = closed.setValue(FenceGateBlock.OPEN, true);
		assertTrue(UseBlock.serverResult(null, closed::equals).pending());
		assertTrue(UseBlock.serverResult(new Confirmation(closed, 0, 1, "updated"), closed::equals).ok());
		assertEquals(Outcome.Kind.REJECTED, UseBlock.serverResult(new Confirmation(open, 0, 1, "updated"), closed::equals).kind());
		assertEquals(Outcome.Kind.TIMEOUT, UseBlock.serverResult(new Confirmation(null, 0, Confirm.BLOCK_USED.ticks(), "timeout"), closed::equals).kind());
	}
}
