package blockagent.fake;

import blockagent.game.tasks.TaskHarness;
import net.minecraft.SharedConstants;
import blockagent.game.tasks.station.WriteBookTask;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InteractionContactTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
		assertEquals("26.3", SharedConstants.getCurrentVersion().name(), "升版請重跑實機校準");
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private FakeClient field() {
		FakeClient c = new FakeClient(new TaskHarness());
		c.floor(-2, -2, 2, 4, 63, Blocks.STONE);
		c.standAt(0.5, 64, 0.5);
		c.player.setYRot(0);
		return c;
	}

	/** lead_contact，只對照綁定與耗材。 */
	@Test
	void attachLead() {
		FakeClient c = field();
		c.give(0, Items.LEAD, 1);
		var sheep = c.spawn(EntityTypes.SHEEP, 0.5, 64, 2.5);
		var hit = new EntityHitResult(sheep, sheep.getBoundingBox().getCenter());
		assertTrue(c.mc.gameMode.interact(c.player, sheep, hit, InteractionHand.MAIN_HAND).consumesAction());
		c.harness.ticks(c.serverDelay);
		assertTrue(sheep.getLeashHolder() == c.player);
		assertEquals(0, c.count(Items.LEAD), "leads");
	}

	/** rod_contact，空中收竿，沒有指定咬鉤。 */
	@Test
	void reelBeforeBite() {
		FakeClient c = field();
		c.player.setXRot(-45);
		c.give(0, Items.FISHING_ROD, 1);
		for (boolean out : new boolean[]{true, false}) {
			assertTrue(c.mc.gameMode.useItem(c.player, InteractionHand.MAIN_HAND).consumesAction());
			c.harness.ticks(c.serverDelay);
			assertEquals(out, c.player.fishing != null, "bobber");
		}
	}

	/** write_sign_and_book 的草稿、續寫與署名。 */
	@Test
	void signDiary() {
		FakeClient c = field();
		TaskHarness h = c.harness;
		c.give(0, Items.WRITABLE_BOOK, 1);
		for (boolean append : new boolean[]{false, true}) {
			String text = append ? "Day 3" : "Day 1\nFound iron.\n---\nDay 2";
			assertTrue(WriteBookTask.start(h.kit, h.runner, c.mc, text, append ? "Diary" : null, append, false).isOk());
			for (int i = 0; i < 100 && h.runner.hasActiveTask(); i++) h.tick();
			assertTrue(h.drain().stream().anyMatch(e -> e.type().equals("task_done")));
		}
		var book = c.inventory.getItem(0).get(DataComponents.WRITTEN_BOOK_CONTENT);
		assertEquals("Diary", book.title().raw());
		assertEquals(c.player.getPlainTextName(), book.author());
		assertEquals(3, book.pages().size());
		assertEquals("Day 2", book.pages().get(1).raw().getString());
	}
}
