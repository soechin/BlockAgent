package blockagent.game.tasks;

import blockagent.fake.FakeClient;
import blockagent.core.result.Outcome;
import blockagent.game.nav.Goals;
import blockagent.game.step.Step;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link Pickup} 不進遊戲：走不到撿的格子時只算一次沒撿到，也不在別的格子裡對正中央。 */
class PickupTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** 整個流程就是撿一個掉落物；沒撿到時記一次、回 OK(像畜牧任務接著撿別的)。 */
	private static final class Fetch extends Task {
		private final ItemEntity drop;
		int misses;

		Fetch(TaskHarness h, ItemEntity drop) {
			super(h.kit, "fetch");
			this.drop = drop;
		}

		@Override
		public String describe() {
			return "fetch";
		}

		@Override
		public String progress() {
			return "misses=" + misses;
		}

		@Override
		protected Step flow(Minecraft mc) {
			return Pickup.walk(this, Goals.pickup(mc.level, drop), drop, _ -> {
				misses++;
				return Outcome.OK;
			});
		}

		@Override
		protected String result(Minecraft mc) {
			return "misses=" + misses;
		}
	}

	@Test
	void aDropTheWalkCannotReachIsMissedOnceAndThePlayerStaysPut() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 8, 4, 63, Blocks.GRASS_BLOCK);
		// 人站在格子的西緣：在這格裡對正中央的話 x 會變
		c.standAt(0.05, 64, 0.5);
		c.dropAt(new ItemStack(Items.COBBLESTONE), new BlockPos(5, 64, 0));
		ItemEntity drop = (ItemEntity) c.world.entities.stream().filter(e -> e instanceof ItemEntity).findFirst().orElseThrow();
		c.noPath = true;
		Fetch task = new Fetch(h, drop);
		assertTrue(h.start(task).isOk());

		for (int i = 0; i < 100 && h.runner.hasActiveTask(); i++) h.tick();

		assertFalse(h.runner.hasActiveTask(), "走不到就該做完：" + task.progress());
		assertEquals(1, task.misses);
		assertEquals(0.05, c.player.getX(), 1e-9);
	}
}
