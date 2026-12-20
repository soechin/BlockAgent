package blockagent.game.reflex;

import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 進食反射的結果：真的吞下去才是 {@code done}；被打斷、沒得吃都照實說。
 * 開始吃照原版({@link FakeClient} 的使用鍵)；一口吃完由伺服器決定(扣一個、停止使用)，替身沒有，由案例在那一刻自己做。
 */
class EatReflexTest {
	private static final int FEET = 64;

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private final TaskHarness h = new TaskHarness();
	private final FakeClient c = new FakeClient(h);
	private final EatReflex eat = new EatReflex(h.kit.hands, () -> false);

	private void hungryWithBread(int count) {
		c.floor(-2, -2, 2, 2, FEET - 1, Blocks.STONE);
		c.standAt(0.5, FEET, 0.5);
		if (count > 0) c.give(0, Items.BREAD, count);
		c.player.getFoodData().setFoodLevel(10);
	}

	/** 照 {@code Reflexes} 的順序每 tick 問一次結束了沒、沒結束就做一步；{@code server} 在每 tick 開頭代替伺服器做事。回傳結果。 */
	private String run(IntConsumer server) {
		eat.begin(c.mc, 0);
		h.kit.hands.commit(c.mc);
		for (int ticks = 1; ticks <= 200; ticks++) {
			h.tick();
			server.accept(ticks);
			String how = eat.finished(c.mc, ticks);
			if (how != null) {
				eat.end(c.mc, how);
				return how;
			}
			eat.act(c.mc, ticks);
			h.kit.hands.commit(c.mc);
		}
		return null;
	}

	/** 伺服器吃完這一口：麵包少一個、停止使用。 */
	private void swallow() {
		c.player.getItemInHand(InteractionHand.MAIN_HAND).shrink(1);
		c.player.stopUsingItem();
	}

	@Test
	void aBiteSwallowedIsDone() {
		hungryWithBread(3);
		String how = run(t -> {
			if (c.player.isUsingItem() && c.player.getUseItemRemainingTicks() <= 0) swallow();
		});
		assertEquals("done", how);
		assertEquals(2, c.count(Items.BREAD));
	}

	/** 伺服器先說不用了、下一個 tick 才同步背包：照樣算吞下去。 */
	@Test
	void theCountArrivingATickAfterTheUseStopsIsStillDone() {
		hungryWithBread(3);
		int[] stoppedAt = {-1};
		String how = run(t -> {
			if (stoppedAt[0] < 0 && c.player.isUsingItem() && c.player.getUseItemRemainingTicks() <= 0) {
				c.player.stopUsingItem();
				stoppedAt[0] = t;
			} else if (stoppedAt[0] > 0 && t == stoppedAt[0] + 1) {
				c.player.getInventory().getItem(0).shrink(1);
			}
		});
		assertEquals("done", how);
	}

	/** 2026-12-19 09:42:13.918 那一口：吃了 0.29 秒就停了，食物沒少。 */
	@Test
	void aBiteCutShortIsNotDone() {
		hungryWithBread(3);
		String how = run(t -> {
			if (t == 6) c.player.stopUsingItem();
		});
		assertEquals("not_swallowed", how);
		assertEquals(3, c.count(Items.BREAD));
	}

	@Test
	void nothingToEatIsSaid() {
		hungryWithBread(0);
		String how = run(t -> { });
		assertEquals("no_food", how);
	}

	@Test
	void breadIsActuallyBeingEaten() {
		hungryWithBread(3);
		eat.begin(c.mc, 0);
		assertTrue(c.player.isUsingItem() && c.player.getUseItem().is(Items.BREAD), "佈置：替身要照原版開始吃");
	}
}
