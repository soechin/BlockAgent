package blockagent.game.nav;

import blockagent.core.nav.NavCosts;
import blockagent.core.nav.PathRules;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 遊戲端的格子({@link NavWindow})挖一格的加價：旁邊有尋路不准拆的方塊就加價，但開路自己走過的路面(同樣不准拆)不算。
 * 整片石頭裡，(0,63,0) 是開路的路面，(6,63,0) 是別人的工作台。
 */
class NavWindowDigPenaltyTest {
	private static final BlockPos ROAD_FLOOR = new BlockPos(0, 63, 0);
	private static final BlockPos FURNITURE = new BlockPos(6, 63, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void theRoadFloorDoesNotRaiseItsNeighboursButFurnitureStillDoes() {
		FakeClient fc = new FakeClient(new TaskHarness());
		for (int y = 60; y <= 66; y++) fc.floor(-3, -3, 10, 3, y, Blocks.STONE);
		fc.block(FURNITURE, Blocks.CRAFTING_TABLE);
		fc.give(0, Items.STONE_PICKAXE, 1);
		PathPolicy.BreakRule breaks = new PathPolicy.BreakRule() {
			@Override
			public boolean allows(int x, int y, int z, BlockState state) {
				BlockPos at = new BlockPos(x, y, z);
				return !at.equals(ROAD_FLOOR) && !at.equals(FURNITURE);
			}

			@Override
			public boolean ownRoad(int x, int y, int z) {
				return ROAD_FLOOR.equals(new BlockPos(x, y, z));
			}
		};
		PathPolicy policy = new PathPolicy(PathRules.FREE, (_, _, _) -> false, breaks, List.of(), Map.of(), List.of(), false);
		NavWindow window = new NavWindow(fc.level, policy, null, CellClassifier.snapshotTools(fc.player), Map.of());

		assertFalse(window.canBreak(ROAD_FLOOR.getX(), ROAD_FLOOR.getY(), ROAD_FLOOR.getZ()), "路面本身照樣不准拆");
		assertEquals(NavCosts.BREAK_PENALTY_TICKS, window.breakPenaltyTicks(1, 63, 0), "貼著路面");
		assertEquals(NavCosts.BREAK_PENALTY_TICKS, window.breakPenaltyTicks(1, 64, 0), "斜角碰到路面");
		assertEquals(NavCosts.BREAK_PENALTY_TICKS, window.breakPenaltyTicks(0, 64, 0), "路面正上方");
		assertEquals(NavCosts.TOUCHING_PROTECTED_BREAK_PENALTY_TICKS, window.breakPenaltyTicks(7, 63, 0), "貼著工作台");
		assertEquals(NavCosts.BESIDE_PROTECTED_BREAK_PENALTY_TICKS, window.breakPenaltyTicks(7, 64, 0), "斜角碰到工作台");
		assertEquals(NavCosts.BREAK_PENALTY_TICKS, window.breakPenaltyTicks(3, 63, 0), "兩邊都碰不到");
	}
}
