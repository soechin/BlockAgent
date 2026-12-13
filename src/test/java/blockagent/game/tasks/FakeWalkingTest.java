package blockagent.game.tasks;

import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Items;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FakeWalking} 在正式程式不會自己按鍵的地方(梯子由導航爬)與流程測試少見的組合(舉著盾走)照原版的數字移動，讓走到那裡的流程測試可信；
 * 導航與生物找路({@link FakeRoutes})不走懸空的格子、鐵門當成牆，地板被挖掉時照重力掉下去。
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

	/** 地面在 63(底下實心到 60)，x = 2 那一排從 z = -1 到 1 挖成三格深的坑(兩側還有地面)，玩家在西邊。 */
	private static FakeClient trench() {
		FakeClient c = new FakeClient(new TaskHarness());
		for (int y = 60; y <= 63; y++) c.floor(-6, -6, 10, 6, y, Blocks.STONE);
		for (int z = -1; z <= 1; z++) {
			for (int y = 61; y <= 63; y++) c.block(new BlockPos(2, y, z), Blocks.AIR);
		}
		c.ticksPerBlock = 5;
		c.standAt(-1.5, 64, 0.5);
		return c;
	}

	@Test
	void theNavigationGoesAroundAPitInsteadOfFloatingAcrossIt() {
		FakeClient c = trench();
		c.harness.nav.go(new blockagent.core.nav.Goal.Near(5, 64, 0, 0));
		double lowest = c.player.getY(), widest = 0;

		for (int i = 0; i < 80 && c.harness.nav.busy; i++) {
			c.harness.tick();
			lowest = Math.min(lowest, c.player.getY());
			widest = Math.max(widest, Math.abs(c.player.getZ() - 0.5));
		}

		// 直線會經過坑的上方，腳下沒東西踩：繞到 z = 2 或 -2 那一排過去，一路都在地面上
		assertFalse(c.harness.nav.busy);
		assertEquals(new Vec3(5.5, 64, 0.5), c.player.position());
		assertEquals(64, lowest, 1e-9);
		assertTrue(widest >= 2 - 1e-9, "widest=" + widest);
	}

	@Test
	void aSheepDoesNotWalkAcrossAPit() {
		FakeClient c = trench();
		for (int z = -6; z <= 6; z++) c.block(new BlockPos(2, 63, z), Blocks.AIR);
		var sheep = c.spawn(EntityTypes.SHEEP, -1.5, 64, 0.5);

		for (int i = 0; i < 60; i++) c.entities.walkToward(sheep, new Vec3(5.5, 64, 0.5), 0.15);

		// 整排都是坑，生物只在同一層走：找不到路就停在原地，不會飄過去
		assertEquals(-1.5, sheep.getX(), 1e-9);
		assertEquals(64, sheep.getY(), 1e-9);
	}

	@Test
	void whenTheFloorIsDugOutFromUnderTheWalkItFallsAndFindsANewWay() {
		FakeClient c = trench();
		c.harness.nav.go(new blockagent.core.nav.Goal.Near(-1, 64, 6, 0));
		c.harness.ticks(3);
		// 走了一小段，腳下那一格與周圍挖成一格深的坑
		for (int x = -3; x <= 0; x++) {
			for (int z = -1; z <= 2; z++) c.block(new BlockPos(x, 63, z), Blocks.AIR);
		}
		double lowest = c.player.getY();

		for (int i = 0; i < 100 && c.harness.nav.busy; i++) {
			c.harness.tick();
			lowest = Math.min(lowest, c.player.getY());
		}

		// 沒有地板就照重力掉進坑底(腳底 63)，落地後從坑底重新找路，上一格台階出去
		assertFalse(c.harness.nav.busy);
		assertEquals(63, lowest, 1e-9);
		assertEquals(new Vec3(-0.5, 64, 6.5), c.player.position());
	}

	/** 南北向一道兩格高的石牆(x = 2)，中間 z = 0 那一格裝一扇關著、門板擋住東西向的門。 */
	private static FakeClient doorway(net.minecraft.world.level.block.Block door) {
		FakeClient c = new FakeClient(new TaskHarness());
		c.floor(-6, -6, 10, 6, 63, Blocks.STONE);
		for (int z = -6; z <= 6; z++) {
			c.block(new BlockPos(2, 64, z), Blocks.STONE);
			c.block(new BlockPos(2, 65, z), Blocks.STONE);
		}
		var closed = door.defaultBlockState().setValue(DoorBlock.FACING, Direction.EAST);
		c.block(new BlockPos(2, 64, 0), closed.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER));
		c.block(new BlockPos(2, 65, 0), closed.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER));
		c.ticksPerBlock = 5;
		c.standAt(-1.5, 64, 0.5);
		c.harness.nav.go(new blockagent.core.nav.Goal.Near(5, 64, 0, 0));
		c.harness.ticks(60);
		return c;
	}

	@Test
	void theNavigationOpensAWoodenDoorAndWalksThrough() {
		FakeClient c = doorway(Blocks.OAK_DOOR);

		// 走到門前按右鍵(上下兩半一起開，原版 DoorBlock.useWithoutItem)，看到門開了再走過去
		assertTrue(c.sent.stream().anyMatch(m -> m.contains("use air on 2, 64, 0")), c.sent.toString());
		assertTrue(c.clientBlock(new BlockPos(2, 64, 0)).getValue(DoorBlock.OPEN) && c.clientBlock(new BlockPos(2, 65, 0)).getValue(DoorBlock.OPEN));
		assertEquals(new Vec3(5.5, 64, 0.5), c.player.position());
	}

	@Test
	void anIronDoorIsAWallToTheNavigation() {
		FakeClient c = doorway(Blocks.IRON_DOOR);

		// 鐵門手開不了(BlockSetType.canOpenByHand 是 false)：當成牆，不去按它；沒有任務時導航照預設准挖路，
		// 改成挖開門旁邊的石牆(徒手挖石頭很慢，60 tick 內還沒挖穿)，人還在牆的西邊
		assertEquals(List.of("t26 start_break 2, 65, -1"), c.sent);
		assertFalse(c.clientBlock(new BlockPos(2, 64, 0)).getValue(DoorBlock.OPEN));
		assertTrue(c.player.getX() < 2, "x=" + c.player.getX());
	}
}
