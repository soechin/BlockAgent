package blockagent.game.tools;

import blockagent.core.items.ItemMatcher;
import blockagent.core.result.ToolResult;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code use_item} 拿空桶指著一格水源：射線瞄中央被擋住時，換別的瞄點(跟 {@code farm} 舀水共用的瞄法)。
 * 2026-12-19 實玩 call 925 的情形：水源正上方前一格是石頭，瞄中央、瞄水面都打到那塊石頭，從水源靠自己這側的下半部才看得到水。
 */
class UseBucketAimTest {
	private static final BlockPos WATER = new BlockPos(2, 63, 0);

	@TempDir
	Path worlds;

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void anEmptyBucketTriesAnotherAimPointWhenTheCentreIsCovered() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-3, -3, 5, 3, 63, Blocks.STONE);
		// 腳前一格挖到 y=62 的坑，坑另一邊是水源，水源上面壓著一塊石頭
		c.block(new BlockPos(1, 63, 0), Blocks.AIR);
		c.block(new BlockPos(1, 62, 0), Blocks.STONE);
		c.block(WATER, Blocks.WATER);
		c.block(WATER.above(), Blocks.STONE);
		c.standAt(0.5, 64, 0.5);
		c.give(0, Items.BUCKET, 1);
		ToolHost host = new ToolHost(h.kit, h.runner, null, null, null, null, null, null, null, () -> { }, () -> "", worlds, () -> "sp-test", _ -> { }, null);

		ToolResult r = EntityTools.useItem(host, c.mc, Items.BUCKET, WATER, ItemMatcher.ANY, 0).join();

		assertTrue(r.isOk(), r.text());
		h.ticks(c.serverDelay);
		assertEquals(1, c.count(Items.WATER_BUCKET), r.text());
	}
}
