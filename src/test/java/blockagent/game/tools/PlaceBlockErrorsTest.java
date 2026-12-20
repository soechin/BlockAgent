package blockagent.game.tools;

import blockagent.core.result.Kv;
import blockagent.core.result.ToolResult;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** place_block 放不下雙格方塊時，錯誤要說出是另一半那格被佔住，而不是只說旁邊沒有可貼的面。 */
class PlaceBlockErrorsTest {
	private static final BlockPos FOOT = new BlockPos(-46, 70, 43);
	private static BlockState redBed;

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
		redBed = Blocks.BED.red().defaultBlockState();
	}

	private static ToolResult otherHalf(BlockState def, Direction facing, Map<BlockPos, BlockState> world) {
		return ActionTools.otherHalfBlocked(Kv.of().put("pos", "-46,70,43"), def, facing, FOOT, p -> world.getOrDefault(p, Blocks.AIR.defaultBlockState()), "east,north");
	}

	@Test
	void bedHeadOnATorchIsNamed() {
		// 朝西放床，床頭在西邊一格；那格有一支火把
		BlockPos head = FOOT.west();
		ToolResult r = otherHalf(redBed, Direction.WEST, Map.of(head, Blocks.TORCH.defaultBlockState()));
		assertNotNull(r, "床頭那格被佔住要回錯誤");
		assertFalse(r.isOk());
		String text = r.text();
		assertTrue(text.contains("other_half=-47,70,43"), text);
		assertTrue(text.contains("occupied_by=torch"), text);
		assertTrue(text.contains("possible=east,north"), text);
	}

	@Test
	void doorTopOnStoneIsNamed() {
		ToolResult r = otherHalf(Blocks.OAK_DOOR.defaultBlockState(), Direction.NORTH, Map.of(FOOT.above(), Blocks.STONE.defaultBlockState()));
		assertNotNull(r);
		assertTrue(r.text().contains("other_half=-46,71,43"), r.text());
	}

	@Test
	void freeOtherHalfOrSingleBlockIsNotThisError() {
		// 床頭那格是草(可替換)：不是這個原因，交回一般的錯誤
		assertNull(otherHalf(redBed, Direction.WEST, Map.of(FOOT.west(), Blocks.SHORT_GRASS.defaultBlockState())));
		// 佔住的是床尾那一邊(朝東放時床頭在東)：與這次的朝向無關
		assertNull(otherHalf(redBed, Direction.EAST, Map.of(FOOT.west(), Blocks.TORCH.defaultBlockState())));
		// 單格方塊沒有另一半
		assertNull(otherHalf(Blocks.FURNACE.defaultBlockState(), Direction.WEST, Map.of(FOOT.west(), Blocks.STONE.defaultBlockState())));
	}
}
