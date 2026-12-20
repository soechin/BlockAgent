package blockagent.game.nav;

import blockagent.core.nav.PathRules;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 遊戲端的格子({@link NavWindow})給停下原因用的文字：擋下那一格是什麼方塊({@link NavWindow#describe}、{@link NavWindow#blockText})，
 * 不准挖的是哪一種保護({@link NavWindow#breakDenial})。整片石頭頂在 y=63。
 */
class NavWindowStopTextTest {
	private static final BlockPos OTHERS = new BlockPos(2, 63, 0);
	private static final BlockPos UNDER_TORCH = new BlockPos(4, 63, 0);
	private static final BlockPos TORCH = UNDER_TORCH.above();
	private static final String DENIAL = "test denial";

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static NavWindow window(FakeClient fc) {
		PathPolicy.BreakRule breaks = new PathPolicy.BreakRule() {
			@Override
			public boolean allows(int x, int y, int z, BlockState state) {
				BlockPos at = new BlockPos(x, y, z);
				return !at.equals(OTHERS) && !at.equals(TORCH);
			}

			@Override
			public String denial(int x, int y, int z, BlockState state) {
				return DENIAL + " " + x + "," + y + "," + z;
			}
		};
		PathPolicy policy = new PathPolicy(PathRules.FREE, (_, _, _) -> false, breaks, List.of(), Map.of(), List.of(), false);
		return new NavWindow(fc.level, policy, null, CellClassifier.snapshotTools(fc.player), Map.of());
	}

	/** 方塊名稱照註冊名稱；液體說是源頭、往下流還是平流(與高度)；含水的方塊加 waterlogged。 */
	@Test
	void blocksAndFluidsAreNamedWithTheirState() {
		FakeClient fc = new FakeClient(new TaskHarness());
		fc.floor(-3, -3, 10, 3, 63, Blocks.STONE);
		fc.block(new BlockPos(0, 64, 0), Blocks.NETHER_BRICKS);
		fc.block(new BlockPos(0, 65, 0), Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, 8));
		fc.block(new BlockPos(0, 66, 0), Blocks.LAVA.defaultBlockState());
		fc.block(new BlockPos(0, 67, 0), Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 3));
		fc.block(new BlockPos(0, 68, 0), Blocks.OAK_SLAB.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true));
		NavWindow w = window(fc);

		assertEquals("nether_bricks", w.describe(0, 64, 0));
		assertEquals("lava (falling)", w.describe(0, 65, 0), "LEVEL 8 是往下流的岩漿");
		assertEquals("lava (source)", w.describe(0, 66, 0));
		assertEquals("water (flowing, level 5)", w.describe(0, 67, 0), "LEVEL 3 是高度 5 的平流");
		assertEquals("oak_slab (waterlogged)", w.describe(0, 68, 0));
		assertEquals("air", w.describe(0, 70, 0));
	}

	/**
	 * 守門員不准拆的照它說的哪一種；守門員准、但挖了會讓上面受保護的方塊(火把)掉下來的，說是哪一格、什麼方塊；
	 * 准挖的、挖不動的(基岩，另有規則說)答不出原因。
	 */
	@Test
	void aRefusedBreakSaysWhichKindOfProtection() {
		FakeClient fc = new FakeClient(new TaskHarness());
		for (int y = 60; y <= 63; y++) fc.floor(-3, -3, 10, 3, y, Blocks.STONE);
		fc.block(OTHERS, Blocks.BRICKS);
		fc.block(TORCH, Blocks.TORCH);
		fc.block(new BlockPos(6, 63, 0), Blocks.BEDROCK);
		fc.give(0, Items.STONE_PICKAXE, 1);
		NavWindow w = window(fc);

		assertFalse(w.canBreak(OTHERS.getX(), OTHERS.getY(), OTHERS.getZ()));
		assertEquals(DENIAL + " 2,63,0", w.breakDenial(OTHERS.getX(), OTHERS.getY(), OTHERS.getZ()));
		assertFalse(w.canBreak(UNDER_TORCH.getX(), UNDER_TORCH.getY(), UNDER_TORCH.getZ()), "火把靠它撐著");
		assertEquals("breaking it would drop the protected torch resting on it, on 4,64,0",
			w.breakDenial(UNDER_TORCH.getX(), UNDER_TORCH.getY(), UNDER_TORCH.getZ()));
		assertNull(w.breakDenial(0, 63, 0), "准挖");
		assertNull(w.breakDenial(6, 63, 0), "挖不動另有規則");
	}
}
