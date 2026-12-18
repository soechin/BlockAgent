package blockagent.core.nav;

import blockagent.fake.FakeClient;
import blockagent.game.nav.CellClassifier;
import blockagent.game.nav.NavWindow;
import blockagent.game.nav.PathPolicy;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 「這一格能不能放方塊」在三種格子來源一致：遊戲端的 {@link NavWindow}、離線的合成地形 {@link SyntheticGrid}、
 * 照遊戲端記下來的 {@link SearchDump.RecordedGrid}(擷取地形與搜尋傾印用的)。{@link NavGrid#canPlace} 只回答規則，
 * 格子本身放不放得上去由 {@link ActionRules#placeable} 看格子；疊上「已挖掉」({@link OverlayGrid})之後，挖掉的那一格就放得上去
 * (開路把岩漿塊換成路面：先挖再放。曾經遊戲端回不能放、合成地形回能放，開路在遊戲裡整段 PATH_BLOCKED)。禁墊腳格挖不挖都不能放。
 */
class PlaceSemanticsTest {
	private static final BlockPos MAGMA = new BlockPos(0, 63, 0);
	private static final BlockPos STONE = new BlockPos(1, 63, 0);
	private static final BlockPos LAVA = new BlockPos(2, 63, 0);
	private static final BlockPos AIR = new BlockPos(3, 63, 0);
	private static final BlockPos NO_SCAFFOLD = new BlockPos(4, 63, 0);
	private static final List<BlockPos> CELLS = List.of(MAGMA, STONE, LAVA, AIR, NO_SCAFFOLD);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void theThreeGridSourcesAgreeBeforeAndAfterTheCellIsDug() {
		FakeClient fc = new FakeClient(new TaskHarness());
		Map<BlockPos, Block> blocks = Map.of(MAGMA, Blocks.MAGMA_BLOCK, STONE, Blocks.STONE, LAVA, Blocks.LAVA, NO_SCAFFOLD, Blocks.MAGMA_BLOCK);
		blocks.forEach(fc::block);
		Goal.Region noScaffold = (x, y, z) -> x == NO_SCAFFOLD.getX() && y == NO_SCAFFOLD.getY() && z == NO_SCAFFOLD.getZ();
		PathPolicy policy = new PathPolicy(PathRules.FREE.builds(true), noScaffold, (_, _, _, _) -> true, List.of(), Map.of(), List.of(), false);
		NavWindow window = new NavWindow(fc.level, policy, null, CellClassifier.snapshotTools(fc.player), Map.of());

		SyntheticGrid synthetic = new SyntheticGrid();
		SearchDump.RecordedGrid recorded = new SearchDump.RecordedGrid();
		for (BlockPos p : CELLS) {
			Cell c = window.cell(p.getX(), p.getY(), p.getZ());
			synthetic.set(p.getX(), p.getY(), p.getZ(), c);
			recorded.put(p.getX(), p.getY(), p.getZ(), c, window.canBreak(p.getX(), p.getY(), p.getZ()),
				window.canPlace(p.getX(), p.getY(), p.getZ()), 1.0, 0.0);
		}
		synthetic.noScaffold(NO_SCAFFOLD.getX(), NO_SCAFFOLD.getY(), NO_SCAFFOLD.getZ());

		Map<BlockPos, boolean[]> expected = Map.of(
			MAGMA, new boolean[] {false, true},
			STONE, new boolean[] {false, true},
			LAVA, new boolean[] {true, true},
			AIR, new boolean[] {true, true},
			NO_SCAFFOLD, new boolean[] {false, false});
		for (NavGrid grid : List.of(window, synthetic, recorded)) {
			String name = grid.getClass().getSimpleName();
			for (BlockPos p : CELLS) {
				OverlayGrid dug = new OverlayGrid(grid);
				dug.apply(new PathStep(MoveKind.DIG_HORIZONTAL, -1, 64, 0, -1, 64, 0,
					List.of(PathStep.BlockChange.breakBlock(p.getX(), p.getY(), p.getZ())), 0, 1.0, 20, true, false));
				assertEquals(expected.get(p)[0], ActionRules.placeable(grid, p.getX(), p.getY(), p.getZ()), name + " 挖之前 " + p);
				assertEquals(expected.get(p)[1], ActionRules.placeable(dug, p.getX(), p.getY(), p.getZ()), name + " 挖掉之後 " + p);
			}
		}
	}
}
