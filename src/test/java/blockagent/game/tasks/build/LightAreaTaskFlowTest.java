package blockagent.game.tasks.build;

import blockagent.Vanilla;
import blockagent.core.Event;
import blockagent.core.result.ToolResult;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code light_area} 的結案回報：每個欄位只出現一次(進度已經有的光源與放了幾盞，結果不再寫一遍)。 */
class LightAreaTaskFlowTest {
	private static final int FEET = 64;

	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static int occurrences(String text, String key) {
		Matcher m = Pattern.compile("(^| )" + Pattern.quote(key) + "=").matcher(text);
		int n = 0;
		while (m.find()) n++;
		return n;
	}

	/** 範圍內沒有能生怪的地方(玻璃地板)：一盞都不用放就結案，回報裡每個欄位各一次。 */
	@Test
	void theDoneReportNamesEachFieldOnce() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-4, -4, 4, 4, FEET - 1, Blocks.GLASS);
		c.standAt(0.5, FEET, 0.5);
		c.give(0, Items.TORCH, 8);

		ToolResult started = h.start(new LightAreaTask(h.kit, c.level, new BlockPos(-2, FEET, -2), new BlockPos(2, FEET, 2), Items.TORCH, 0));
		assertTrue(started.isOk(), started.text());
		for (int i = 0; i < 100 && h.runner.hasActiveTask(); i++) h.tick();
		List<Event> ended = h.drain().stream().filter(e -> e.type().equals("task_done") || e.type().equals("task_failed")).toList();
		assertEquals(1, ended.size(), ended.toString());
		String text = ended.getFirst().text();

		assertEquals("task_done", ended.getFirst().type(), text);
		for (String key : List.of("task", "item", "placed", "spawnable", "lightable", "lights_est")) {
			assertEquals(1, occurrences(text, key), key + " 應只出現一次：" + text);
		}
		assertTrue(text.contains("item=torch") && text.contains("placed=0"), text);
	}
}
