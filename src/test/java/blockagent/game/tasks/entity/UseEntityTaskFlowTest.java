package blockagent.game.tasks.entity;

import blockagent.core.Event;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link UseEntityTask} 不進遊戲從開工跑到結案：草地上一隻羊，玩家拿著剪刀站在幾格外。
 * 世界、玩家、羊、掉落物與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 */
class UseEntityTaskFlowTest {
	/** 白羊毛；要等原版註冊完才能問，不能放在靜態欄位。 */
	private static Item wool() {
		return Items.WOOL.white();
	}

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static final class Meadow {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		final Sheep sheep;
		UseEntityTask task;

		Meadow() {
			c.floor(-8, -8, 12, 8, 63, Blocks.GRASS_BLOCK);
			c.give(0, Items.SHEARS, 1);
			c.ticksPerBlock = 5;
			sheep = c.spawn(EntityTypes.SHEEP, 6.5, 64, 0.5);
		}

		/** 伺服器照原版剪羊毛：還有毛就剪掉，在羊那一格掉 {@code wool} 塊羊毛。 */
		void shearable(int wool) {
			c.whenUsed(sheep, held -> {
				if (!held.is(Items.SHEARS) || sheep.isSheared()) return;
				sheep.setSheared(true);
				c.dropAt(new ItemStack(wool(), wool), sheep.blockPosition());
			});
		}

		void start() {
			task = new UseEntityTask(h.kit, sheep, Items.SHEARS);
			assertTrue(h.start(task).isOk());
		}

		Event finish(int limit) {
			for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), "任務應在 " + limit + " tick 內結案：" + task.progress() + " sent=" + c.sent);
			List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
			assertEquals(1, ended.size(), "結案只回報一次");
			return ended.get(0);
		}
	}

	@Test
	void walksUpShearsTheSheepAndCollectsTheWool() {
		Meadow m = new Meadow();
		m.shearable(2);
		m.start();

		Event done = m.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=use_on_entity target=sheep id=2 state=collecting inv_change=white_wool:+2 "), done.text());
		assertEquals(List.of("t27 interact sheep with shears"), m.c.sent);
		assertTrue(m.sheep.isSheared());
		assertTrue(m.c.dropsOnGround().isEmpty());
	}

	@Test
	void aReflexRightAfterTheClickDoesNotMakeItClickAgain() {
		Meadow m = new Meadow();
		m.shearable(2);
		m.start();
		m.h.ticks(28);
		assertEquals(1, m.c.sent.size(), "已經按下去：" + m.c.sent);

		m.h.reflexBegins(blockagent.core.body.Channel.ALL);
		m.h.ticks(40);
		m.h.reflexEnds();
		Event done = m.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" inv_change=white_wool:+2 "), done.text());
		assertEquals(1, m.c.sent.size(), "恢復後只接著撿：" + m.c.sent);
	}

	@Test
	void aSheepThatDisappearsOnTheWayIsReportedAsGone() {
		Meadow m = new Meadow();
		m.shearable(2);
		m.start();
		m.h.ticks(10);
		m.c.remove(m.sheep);

		Event failed = m.finish(20);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=use_on_entity code=NOT_FOUND target=sheep id=2 "), failed.text());
		assertTrue(m.c.sent.isEmpty());
	}

	@Test
	void withoutShearsItSaysWhatIsMissing() {
		Meadow m = new Meadow();
		m.c.give(0, Items.AIR, 0);
		m.shearable(2);
		m.start();

		Event failed = m.finish(100);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=use_on_entity code=MISSING_MATERIALS target=sheep id=2 "), failed.text());
		assertTrue(m.c.sent.isEmpty());
	}

	@Test
	void aSheepAlreadyShearedIsReportedAsNoEffectWithoutClicking() {
		Meadow m = new Meadow();
		m.sheep.setSheared(true);
		m.shearable(2);
		m.start();

		Event failed = m.finish(100);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=use_on_entity code=INVALID_ARGUMENT target=sheep id=2 "), failed.text());
		assertTrue(failed.text().contains("had no effect (already sheared, or a baby)"), failed.text());
		assertTrue(m.c.sent.isEmpty(), "不必按下去：" + m.c.sent);
	}
}
