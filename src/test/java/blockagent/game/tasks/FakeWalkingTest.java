package blockagent.game.tasks;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LadderBlock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FakeWalking} 在正式程式不會自己按鍵的地方(梯子由導航爬)與流程測試少見的組合(舉著盾走)照原版的數字移動，讓走到那裡的流程測試可信。
 */
class FakeWalkingTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** 北邊一面石牆，貼著牆從地面掛一排五格高的梯子，玩家站在梯子那一格、面向北。 */
	private static FakeClient ladder() {
		FakeClient c = new FakeClient(new TaskHarness());
		c.floor(-4, -4, 4, 4, 63, Blocks.STONE);
		for (int y = 64; y <= 68; y++) {
			c.block(new BlockPos(0, y, -1), Blocks.STONE);
			c.block(new BlockPos(0, y, 0), Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.SOUTH));
		}
		c.standAt(0.5, 64, 0.5);
		c.player.setYRot(180);
		return c;
	}

	@Test
	void pushingIntoALadderClimbsItAtTheVanillaPace() {
		FakeClient c = ladder();
		c.mc.options.keyUp.setDown(true);

		c.harness.ticks(20);

		// 撞到梯子的板子時垂直速度變成 0.2，減重力 0.08 再乘 0.98 是 0.1176：每 tick 爬 0.1176 格(第一 tick 先貼上去)
		assertEquals(0.1176, c.player.getDeltaMovement().y, 1e-6);
		assertTrue(c.player.getY() > 64 + 0.1176 * 17 && c.player.getY() < 64 + 0.1176 * 20, "y=" + c.player.getY());
		assertTrue(c.player.getZ() < 0.5, "z=" + c.player.getZ());
	}

	@Test
	void sneakingOnALadderHoldsOnAndLettingGoSlidesDownAtMostAtTheClampedSpeed() {
		FakeClient c = ladder();
		c.mc.options.keyUp.setDown(true);
		c.harness.ticks(20);
		double top = c.player.getY();
		c.mc.options.keyUp.setDown(false);
		c.mc.options.keyShift.setDown(true);

		// 放開前進鍵時還帶著往上的速度，先滑上去一點；之後潛行抓著不往下滑
		c.harness.ticks(10);
		double held = c.player.getY();
		c.harness.ticks(10);

		assertTrue(held >= top, "top=" + top + " held=" + held);
		assertEquals(held, c.player.getY(), 1e-9);
		c.mc.options.keyShift.setDown(false);

		c.harness.ticks(5);

		// 放開之後往下滑，每 tick 最多 0.15 格
		assertTrue(c.player.getY() < held && c.player.getY() >= held - 0.15 * 5 - 1e-9, "from " + held + " to " + c.player.getY());
	}

	@Test
	void walkingBehindARaisedShieldGoesAtAFifthOfTheSpeedAndCannotStartASprint() {
		FakeClient c = new FakeClient(new TaskHarness());
		c.floor(-4, -40, 4, 40, 63, Blocks.STONE);
		c.give(40, Items.SHIELD, 1);
		c.mc.options.keyUse.setDown(true);
		c.mc.gameMode.useItem(c.player, InteractionHand.OFF_HAND);
		c.mc.options.keyUp.setDown(true);
		c.mc.options.keySprint.setDown(true);

		c.harness.ticks(30);

		// 輸入 0.98 × 0.2，地面加速度 0.1：穩定後每 tick 0.0196 × 0.546 ÷ 0.454 格(不用盾時是 0.1179)
		assertTrue(c.player.isUsingItem());
		assertFalse(c.player.isSprinting());
		assertEquals(0.0196 * 0.546 / 0.454, c.player.getDeltaMovement().z, 1e-4);
	}
}
