package blockagent.game.nav;

import blockagent.Vanilla;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.state.properties.StairsShape;
import net.minecraft.world.level.block.state.properties.WallSide;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 確認原版結構檔(.nbt)在 {@link Vanilla#boot()} 下可完整保存並讀回各種複雜方塊狀態，且裁切外維持未知。 */
class StructureSnapshotTest {
	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	@Test
	void roundTripsComplexBlockStatesAndKeepsUnloadedUnknown(@TempDir Path dir) throws Exception {
		FakeClient fc = new FakeClient(new TaskHarness());
		try {
			BlockPos origin = new BlockPos(10, 64, 20);
			Map<BlockPos, BlockState> expected = new LinkedHashMap<>();
			expected.put(origin.offset(0, 0, 0), Blocks.OAK_STAIRS.defaultBlockState()
				.setValue(StairBlock.FACING, Direction.EAST)
				.setValue(StairBlock.HALF, Half.TOP)
				.setValue(StairBlock.SHAPE, StairsShape.INNER_LEFT)
				.setValue(StairBlock.WATERLOGGED, true));
			expected.put(origin.offset(1, 0, 0), Blocks.STONE_SLAB.defaultBlockState()
				.setValue(SlabBlock.TYPE, SlabType.TOP)
				.setValue(SlabBlock.WATERLOGGED, true));
			expected.put(origin.offset(2, 0, 0), Blocks.OAK_DOOR.defaultBlockState()
				.setValue(DoorBlock.FACING, Direction.SOUTH)
				.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER)
				.setValue(DoorBlock.HINGE, DoorHingeSide.RIGHT)
				.setValue(DoorBlock.OPEN, true)
				.setValue(DoorBlock.POWERED, true));
			expected.put(origin.offset(2, 1, 0), Blocks.OAK_DOOR.defaultBlockState()
				.setValue(DoorBlock.FACING, Direction.SOUTH)
				.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER)
				.setValue(DoorBlock.HINGE, DoorHingeSide.RIGHT)
				.setValue(DoorBlock.OPEN, true)
				.setValue(DoorBlock.POWERED, true));
			expected.put(origin.offset(3, 0, 0), Blocks.IRON_DOOR.defaultBlockState()
				.setValue(DoorBlock.FACING, Direction.WEST)
				.setValue(DoorBlock.OPEN, false));
			expected.put(origin.offset(0, 0, 1), Blocks.OAK_FENCE_GATE.defaultBlockState()
				.setValue(FenceGateBlock.FACING, Direction.NORTH)
				.setValue(FenceGateBlock.OPEN, true)
				.setValue(FenceGateBlock.IN_WALL, true));
			expected.put(origin.offset(1, 0, 1), Blocks.OAK_TRAPDOOR.defaultBlockState()
				.setValue(TrapDoorBlock.FACING, Direction.EAST)
				.setValue(TrapDoorBlock.HALF, Half.TOP)
				.setValue(TrapDoorBlock.OPEN, true)
				.setValue(TrapDoorBlock.WATERLOGGED, true));
			expected.put(origin.offset(2, 0, 1), Blocks.OAK_FENCE.defaultBlockState()
				.setValue(FenceBlock.NORTH, true)
				.setValue(FenceBlock.EAST, true)
				.setValue(FenceBlock.WATERLOGGED, false));
			expected.put(origin.offset(3, 0, 1), Blocks.COBBLESTONE_WALL.defaultBlockState()
				.setValue(WallBlock.NORTH, WallSide.TALL)
				.setValue(WallBlock.EAST, WallSide.LOW)
				.setValue(WallBlock.UP, false));
			expected.put(origin.offset(0, 0, 2), Blocks.CHEST.defaultBlockState()
				.setValue(ChestBlock.FACING, Direction.SOUTH)
				.setValue(ChestBlock.TYPE, ChestType.LEFT)
				.setValue(ChestBlock.WATERLOGGED, true));
			expected.put(origin.offset(1, 0, 2), Blocks.LADDER.defaultBlockState()
				.setValue(LadderBlock.FACING, Direction.WEST));
			expected.put(origin.offset(2, 0, 2), Blocks.VINE.defaultBlockState()
				.setValue(VineBlock.NORTH, true)
				.setValue(VineBlock.UP, true));
			expected.put(origin.offset(3, 0, 2), Blocks.SNOW.defaultBlockState()
				.setValue(SnowLayerBlock.LAYERS, 5));
			expected.put(origin.offset(0, 1, 1), Blocks.STONE_BUTTON.defaultBlockState()
				.setValue(ButtonBlock.FACE, AttachFace.WALL)
				.setValue(ButtonBlock.FACING, Direction.NORTH)
				.setValue(ButtonBlock.POWERED, true));
			expected.put(origin.offset(1, 1, 1), Blocks.LEVER.defaultBlockState()
				.setValue(LeverBlock.FACE, AttachFace.CEILING)
				.setValue(LeverBlock.FACING, Direction.EAST)
				.setValue(LeverBlock.POWERED, true));
			expected.put(origin.offset(2, 1, 2), Blocks.CAMPFIRE.defaultBlockState()
				.setValue(CampfireBlock.LIT, false)
				.setValue(CampfireBlock.FACING, Direction.NORTH));
			expected.put(origin.offset(3, 1, 2), Blocks.WATER.defaultBlockState());

			for (var e : expected.entrySet()) fc.block(e.getKey(), e.getValue());
			// 相鄰區塊(x=16..31)標成未載入，確認 capture 不把未載入補成空氣
			fc.unload(origin.offset(6, 0, 0));

			Vec3i size = new Vec3i(8, 2, 3);
			CompoundTag saved = StructureMap.capture(fc.mc.level, origin, size);
			Path file = dir.resolve("sample.nbt");
			StructureMap.write(saved, file);

			var lookup = Vanilla.registries().lookupOrThrow(Registries.BLOCK);
			StructureMap loaded = StructureMap.read(file, origin, lookup);
			assertEquals(size, loaded.size());

			for (var e : expected.entrySet()) {
				assertEquals(e.getValue(), loaded.get(e.getKey()), "方塊狀態應完整還原：" + e.getKey());
			}
			// 裁切範圍內已載入的空氣格應存在且為 AIR
			assertEquals(Blocks.AIR.defaultBlockState(), loaded.get(origin.offset(0, 1, 0)));
			// 未載入區塊(x=16, z=20 屬於 chunk (1,1))應為未知(null)，不是空氣
			BlockPos unloadedPos = origin.offset(6, 0, 0);
			assertFalse(loaded.contains(unloadedPos), "未載入區塊不應被補成空氣");
			assertNull(loaded.get(unloadedPos));
			// 裁切範圍外應為未知(null)
			assertNull(loaded.get(origin.offset(-1, 0, 0)));
			assertNull(loaded.get(origin.offset(0, 2, 0)));
		} finally {
			fc.release();
		}
	}

	@Test
	void loadsAllCapturedProjectMapsUnderVanillaBoot() throws Exception {
		Path mapsDir = Path.of("src/test/resources/blockagent/nav/maps");
		var lookup = Vanilla.registries().lookupOrThrow(Registries.BLOCK);
		int count = 0;
		try (var files = Files.list(mapsDir)) {
			for (Path file : files.filter(p -> p.toString().endsWith(".nbt")).sorted().toList()) {
				StructureMap map = StructureMap.read(file, BlockPos.ZERO, lookup);
				assertTrue(map.size().getX() > 0 && map.size().getY() > 0 && map.size().getZ() > 0, file.getFileName().toString());
				assertFalse(map.blocks().isEmpty(), file.getFileName().toString());
				count++;
			}
		}
		assertTrue(count >= 10, "應至少包含 10 份專案測試地圖，實際=" + count);
	}
}
