package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link LecternReadTask} 不進遊戲從開工跑到結案：石地上一座書台，擺著一本成書。
 * <p>
 * 這裡驗讀出的書名、作者、頁數與內文格式，讀完就關，以及書不在了(空書台打不開)時重按三次就放棄。
 * 任務不經 {@code use_block} 的分流({@code ActionTools} 看 {@code has_book} 才分到這裡)，分流由遊戲情境 {@code read_lectern_and_book} 守。
 */
class LecternReadTaskFlowTest {
	private static final BlockPos LECTERN = new BlockPos(3, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void readsTheBookOnTheLecternAndClosesIt() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
		ItemStack book = new ItemStack(Items.WRITTEN_BOOK);
		book.set(DataComponents.WRITTEN_BOOK_CONTENT, new WrittenBookContent(Filterable.passThrough("Notes"), "Alex", 0,
			List.of(Filterable.passThrough(Component.literal("Iron at y=16")), Filterable.passThrough(Component.literal("Base at 100,64,-20"))), true));
		c.lectern(LECTERN, book);
		c.ticksPerBlock = 5;
		LecternReadTask task = new LecternReadTask(h.kit, LECTERN);
		assertTrue(h.start(task).isOk());
		for (int i = 0; i < 200 && h.runner.hasActiveTask(); i++) h.tick();

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		Event done = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=use_block block=lectern pos=3,64,0 item=written_book title=\"Notes\" author=Alex pages=2 "
			+ "text=\"[p1] Iron at y=16\\n[p2] Base at 100,64,-20\" "), done.text());
		// 空手右鍵開書台，讀完就關，書留在書台上
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t8 close"), c.sent);
	}

	@Test
	void aLecternWhoseBookIsGoneDoesNotOpen() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
		c.lectern(LECTERN, ItemStack.EMPTY);
		c.ticksPerBlock = 5;
		LecternReadTask task = new LecternReadTask(h.kit, LECTERN);
		assertTrue(h.start(task).isOk());
		for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		Event done = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		// use_block 看到 has_book 才分到這個任務；開工後書被拿走，原版 LecternBlock.useWithoutItem 不開畫面：隔 20 tick 再按，按三次就放棄
		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().startsWith("task=use_block code=NO_STATION block=lectern pos=3,64,0 "), done.text());
		assertTrue(done.text().endsWith("| could not open the lectern at 3,64,0"), done.text());
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t21 use air on 3, 64, 0 west", "t41 use air on 3, 64, 0 west"), c.sent);
	}
}
