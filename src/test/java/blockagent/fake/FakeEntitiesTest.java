package blockagent.fake;

import blockagent.game.tasks.TaskHarness;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FakeEntities} 在正式程式不會刻意觸發的地方照原版的數字反應，讓碰到那些情況的流程測試可信。
 */
class FakeEntitiesTest {
	/** 被食物吸引的羊每 tick 走的格數(速度屬性 0.23 × 1.1)。 */
	private static final double LURED_STEP = 0.253 * 0.253 * 0.98 / 0.454;

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void aSheepWhoseLureIsPutAwayIgnoresItForAHundredTicks() {
		FakeClient c = new FakeClient(new TaskHarness());
		c.floor(-20, -20, 20, 20, 63, Blocks.STONE);
		c.give(0, Items.WHEAT, 4);
		Sheep sheep = c.spawn(EntityTypes.SHEEP, 8.5, 64, 0.5);
		c.tempted(sheep, s -> s.is(Items.WHEAT), LURED_STEP);
		c.harness.ticks(5);
		assertTrue(sheep.getX() < 8.5, "x=" + sheep.getX());

		// 收起小麥再馬上拿出來：跟著的途中斷了，之後 100 tick 不理
		c.give(0, Items.AIR, 0);
		c.harness.ticks(1);
		c.give(0, Items.WHEAT, 4);
		double stopped = sheep.getX();
		c.harness.ticks(FakeEntities.CALM_DOWN_TICKS);
		assertEquals(stopped, sheep.getX(), 1e-9);

		c.harness.ticks(5);
		assertTrue(sheep.getX() < stopped, "x=" + sheep.getX());
	}

	@Test
	void aLureInTheOffhandWorksToo() {
		FakeClient c = new FakeClient(new TaskHarness());
		c.floor(-20, -20, 20, 20, 63, Blocks.STONE);
		c.player.setItemInHand(net.minecraft.world.InteractionHand.OFF_HAND, new ItemStack(Items.WHEAT, 4));
		Sheep sheep = c.spawn(EntityTypes.SHEEP, 8.5, 64, 0.5);
		c.tempted(sheep, s -> s.is(Items.WHEAT), LURED_STEP);

		c.harness.ticks(5);

		assertTrue(sheep.getX() < 8.5, "x=" + sheep.getX());
	}

	@Test
	void aFullStrengthSwordHitOnTheGroundSweepsTheSheepBesideTheTarget() {
		FakeClient c = new FakeClient(new TaskHarness());
		c.floor(-8, -8, 8, 8, 63, Blocks.GRASS_BLOCK);
		c.give(0, Items.STONE_SWORD, 1);
		Sheep target = c.spawn(EntityTypes.SHEEP, 2.5, 64, 0.5);
		Sheep beside = c.spawn(EntityTypes.SHEEP, 2.5, 64, 1.5);
		c.standAt(0.5, 64, 0.5);
		Blank.set(net.minecraft.world.entity.Entity.class, c.player, "onGround", true);
		c.harness.ticks(20);

		// 蓄力滿、站在地上、不動、拿劍：原版這一下是橫掃，旁邊那隻受 1 點
		c.mc.gameMode.attack(c.player, target);
		c.harness.ticks(c.serverDelay);

		assertEquals(List.of("t23 sheep"), c.swept);
		assertEquals(beside.getMaxHealth() - 1, beside.getHealth());
	}

	@Test
	void aHitWhileFallingIsACriticalAndDoesNotSweep() {
		FakeClient c = new FakeClient(new TaskHarness());
		c.floor(-8, -8, 8, 8, 63, Blocks.GRASS_BLOCK);
		c.give(0, Items.STONE_SWORD, 1);
		Sheep target = c.spawn(EntityTypes.SHEEP, 2.5, 64, 0.5);
		Sheep beside = c.spawn(EntityTypes.SHEEP, 2.5, 64, 1.5);
		c.standAt(0.5, 64.5, 0.5);
		c.harness.ticks(20);
		// 跳起來往下掉的時候打：暴擊不橫掃
		c.standAt(0.5, 64.5, 0.5);
		Blank.set(net.minecraft.world.entity.Entity.class, c.player, "onGround", false);
		c.player.fallDistance = 0.5;

		c.mc.gameMode.attack(c.player, target);
		c.harness.ticks(c.serverDelay);

		assertTrue(c.swept.isEmpty(), c.swept.toString());
		assertEquals(beside.getMaxHealth(), beside.getHealth());
	}
}
