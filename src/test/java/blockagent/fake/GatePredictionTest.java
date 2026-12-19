package blockagent.fake;

import blockagent.game.act.Confirm;
import blockagent.game.act.Moves;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 重播 BuildGameTest.gatePrediction 的 [data]。升版或修改替身時重跑實機，先查差異再更新基準。 */
class GatePredictionTest {
	// 實機的 ticks 只供診斷。替身以 serverDelay 排程，僅比較確認順序。
	private static final String LIVE = "26.3 south=2 closed=true predicted=true pending=true server=true reply=true settled=true stationaryEmpty=true";

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void openGateMatchesServer() {
		var expected = java.util.List.of(LIVE.split(" ")).iterator();
		assertEquals(expected.next(), SharedConstants.getCurrentVersion().name(), "請先重測 gate_prediction");
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		BlockPos start = new BlockPos(0, 64, 0);
		String offset = expected.next();
		assertTrue(offset.startsWith("south="), offset);
		int south = Integer.parseInt(offset.substring("south=".length()));
		BlockPos gate = start.south(south);
		Vec3 feet = Vec3.atBottomCenterOf(start);
		var closed = Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.FACING, Direction.SOUTH);
		var open = closed.setValue(FenceGateBlock.OPEN, true);
		c.floor(-1, -1, 1, south + 1, start.getY() - 1, Blocks.STONE);
		c.standAt(feet.x, feet.y, feet.z);
		c.player.setYRot(0);
		c.block(gate, closed);
		assertTrue(c.player.getInventory().isEmpty() && c.player.getDirection() == Direction.SOUTH, "initial player");
		assertEquals(expected.next(), "closed=" + (c.level.getBlockState(gate).equals(closed) && c.serverBlock(gate).equals(closed)));

		assertTrue(Moves.useOn(c.mc, gate, Direction.NORTH).consumesAction(), "use");
		var reply = h.kit.tracker.observeUse(c.level, gate);
		assertEquals(expected.next(), "predicted=" + c.level.getBlockState(gate).equals(open));
		assertEquals(expected.next(), "pending=" + !reply.isDone());
		for (int i = 0; i < Confirm.BLOCK_USED.ticks() && !reply.isDone(); i++) h.tick();
		assertEquals(expected.next(), "server=" + c.serverBlock(gate).equals(open));
		assertTrue(reply.isDone(), "reply timeout");
		assertEquals(expected.next(), "reply=" + open.equals(reply.join().state()));
		assertEquals(expected.next(), "settled=" + c.level.getBlockState(gate).equals(open));
		assertEquals(expected.next(), "stationaryEmpty=" + (c.player.position().equals(feet) && c.player.getInventory().isEmpty()));
		assertFalse(expected.hasNext(), "基準有未比對的欄位");
	}
}
