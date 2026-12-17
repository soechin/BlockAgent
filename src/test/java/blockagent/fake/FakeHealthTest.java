package blockagent.fake;

import blockagent.game.tasks.TaskHarness;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link FakeHealth} 照原版扣血與回血：流程測試結案時的血量與挨打的紀錄靠它，正式程式不會刻意去碰的組合在這裡驗。
 */
class FakeHealthTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static FakeClient field() {
		FakeClient c = new FakeClient(new TaskHarness());
		c.floor(-8, -8, 8, 8, 63, Blocks.STONE);
		return c;
	}

	@Test
	void aSecondHitDuringTheCooldownOnlyCountsWhatIsHeavierThanTheFirst() {
		FakeClient c = field();
		Zombie zombie = c.spawn(EntityTypes.ZOMBIE, 1.5, 64, 0.5);

		c.entities.hurt(zombie, 4);
		c.harness.ticks(5);
		c.entities.hurt(zombie, 3);
		c.entities.hurt(zombie, 6);
		c.harness.ticks(5);
		// 冷卻剩 10 tick 以下：下一下照常整下扣
		c.entities.hurt(zombie, 1);

		assertEquals(List.of("t0 zombie hits 4.0", "t5 zombie hits 2.0", "t10 zombie hits 1.0"), c.hits);
	}

	@Test
	void mobDamageScalesWithDifficultyButAFallDoesNot() {
		FakeClient c = field();
		Zombie zombie = c.spawn(EntityTypes.ZOMBIE, 1.5, 64, 0.5);
		((ClientLevel.ClientLevelData) c.level.getLevelData()).setDifficulty(Difficulty.HARD);

		c.entities.hurt(zombie, 3);
		c.harness.ticks(20);
		c.standAt(0.5, 69, 0.5);
		c.harness.ticks(20);

		// 困難 × 1.5；從 5 格高掉下來(落地要 12 tick)扣 5 − 3 = 2 點，不隨難度變
		assertEquals(List.of("t0 zombie hits 4.5", "t32 fall hits 2.0"), c.hits);
	}

	@Test
	void aShieldHeldLongEnoughOnTheServerBlocksAHitFromTheFront() {
		FakeClient c = field();
		Zombie zombie = c.spawn(EntityTypes.ZOMBIE, 0.5, 64, 2.5);
		c.give(40, Items.SHIELD, 1);
		c.mc.options.keyUse.setDown(true);
		c.mc.gameMode.useItem(c.player, InteractionHand.OFF_HAND);

		// 舉盾在 serverDelay(3)後到伺服器，再過 5 tick 才擋得住
		c.harness.ticks(7);
		c.entities.hurt(zombie, 3);
		c.harness.ticks(20);
		c.entities.hurt(zombie, 3);

		assertEquals(List.of("t7 zombie hits 3.0", "t27 zombie blocked"), c.hits);
	}

	@Test
	void aFullHungerBarHealsFromSaturationEveryTenTicks() {
		FakeClient c = field();
		c.player.setHealth(10);

		c.harness.ticks(10);

		// 飽和度 5：回 5 / 6 點，消耗 5 之後扣掉 1 格飽和度
		assertEquals(10 + 5 / 6f, c.player.getHealth(), 1e-5);
		c.harness.ticks(1);
		assertEquals(4, c.player.getFoodData().getSaturationLevel(), 1e-5);
	}
}
