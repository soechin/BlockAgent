package blockagent.game.tasks.move;

import blockagent.Vanilla;
import blockagent.core.result.ToolResult;
import blockagent.core.world.Hazards;
import blockagent.game.nav.Goals;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 目的地是隔著一道虛空的一小塊落腳處、一次搜尋算不完的 {@code goto}：身上沒有方塊搭不過去，平地又大到額度展開不完，
 * 用正式導航先安全靠近，停點是平地上離目的地最近的那一格。
 * 走到一半重算(路上出現會燒到的格子)又選回同一個還沒走到的停點，不是繞圈，照樣走到那裡再說算不完。
 */
class GotoPartialLoopFlowTest {
	private static final int FEET = 64;
	/** 平地 x=0..EDGE、z=-64..65：一萬六千多格，搜尋額度({@code SearchConfig.DEFAULT_TOTAL_BUDGET})展開不完。 */
	private static final int EDGE = 129;
	/** 目的地在平地東邊再隔 20 格虛空的一塊石頭上。 */
	private static final BlockPos TARGET = new BlockPos(EDGE + 21, FEET, 0);

	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	private static void plainAcrossTheVoid(GotoRig r) {
		r.fc.floor(0, -64, EDGE, 65, FEET - 1, Blocks.STONE);
		r.fc.block(TARGET.below(), Blocks.STONE);
		r.fc.standAt(2.5, FEET, 0.5);
	}

	@Test
	void replanningMidwayBackToTheSameStopIsNotALoop() {
		try (GotoRig r = new GotoRig()) {
			plainAcrossTheVoid(r);
			ToolResult started = r.h.start(new GotoTask(r.h.kit, "goto", Goals.near(TARGET, 0), "150,64,0", TARGET));
			assertTrue(started.isOk(), started.text());
			// 走出幾步之後，前方出現會燒到的格子：導航重算，停點還是平地邊上那一格
			for (int i = 0; i < 1200 && r.fc.player.getX() < 6 && r.h.runner.current() != null; i++) r.h.tick();
			assertTrue(r.fc.player.getX() >= 6, "佈置：應該先往東走了幾步 x=" + r.fc.player.getX());
			r.burns = Map.of(new BlockPos(10, FEET, 0), Hazards.BURN_COST);
			String end = r.runToEnd(2400);

			assertTrue(end.startsWith("task_failed"), end);
			assertFalse(end.contains("partial_segment_loop"), "重算選回還沒走到的停點不是繞圈：" + end);
			assertTrue(end.contains("search budget exhausted"), end);
			assertEquals(EDGE, r.fc.player.blockPosition().getX(), "走到平地邊上才停：" + end);
		}
	}
}
