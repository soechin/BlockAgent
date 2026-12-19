package blockagent.game.nav;

import blockagent.Vanilla;
import blockagent.core.nav.Cell;
import blockagent.core.nav.PathRules;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全部原版方塊的 {@link CellClassifier} 分類快照比對(升版時看差異，做法同 {@code ToolsSnapshotTest})，
 * 以及 {@link NavWindow} 的區段凍結、未載入與未確認方塊測試。
 */
class CellSnapshotTest {
	private static final Path SNAPSHOT = Path.of("src/test/resources/blockagent/nav/cell-classification-snapshot.json");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	@Test
	void classificationSnapshotMatchesAllVanillaBlocks() throws Exception {
		FakeClient fc = new FakeClient(new TaskHarness());
		try {
			BlockPos pos = new BlockPos(0, 64, 0);
			Map<String, String> current = new TreeMap<>();
			for (Block block : BuiltInRegistries.BLOCK) {
				String id = BuiltInRegistries.BLOCK.getKey(block).toString();
				BlockState def = block.defaultBlockState();
				fc.block(pos, def);
				Cell cell = CellClassifier.classify(fc.level, pos, def, true, CellClassifier::handBreakTicks);
				current.put(id, summarize(cell));
			}

			// 補充關鍵非預設狀態(開門、上/下半磚、上下樓梯、雪層 1..8、熄滅營火、開柵欄門、開活板門)
			Map<String, BlockState> variants = new LinkedHashMap<>();
			variants.put("variant:oak_door[open=true]", Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, true).setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER));
			variants.put("variant:iron_door[open=false]", Blocks.IRON_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, false));
			variants.put("variant:iron_door[open=true]", Blocks.IRON_DOOR.defaultBlockState().setValue(DoorBlock.OPEN, true));
			variants.put("variant:oak_fence_gate[open=true]", Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.OPEN, true));
			variants.put("variant:stone_slab[bottom]", Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM));
			variants.put("variant:stone_slab[top]", Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP));
			variants.put("variant:stone_slab[double]", Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.DOUBLE));
			variants.put("variant:oak_stairs[bottom,east]", Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.HALF, Half.BOTTOM).setValue(StairBlock.FACING, Direction.EAST));
			variants.put("variant:oak_stairs[top,east]", Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.HALF, Half.TOP).setValue(StairBlock.FACING, Direction.EAST));
			variants.put("variant:campfire[lit=false]", Blocks.CAMPFIRE.defaultBlockState().setValue(CampfireBlock.LIT, false));
			variants.put("variant:oak_trapdoor[open=true]", Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, true));
			for (int layers = 1; layers <= 8; layers++) {
				variants.put("variant:snow[layers=" + layers + "]", Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, layers));
			}
			for (var e : variants.entrySet()) {
				fc.block(pos, e.getValue());
				Cell cell = CellClassifier.classify(fc.level, pos, e.getValue(), true, CellClassifier::handBreakTicks);
				current.put(e.getKey(), summarize(cell));
			}

			String rendered = GSON.toJson(current) + "\n";
			if (Boolean.getBoolean("blockagent.updateCellSnapshot")) {
				Files.createDirectories(SNAPSHOT.getParent());
				Files.writeString(SNAPSHOT, rendered, StandardCharsets.UTF_8);
			}
			assertTrue(Files.isRegularFile(SNAPSHOT), "缺少方塊分類基準：" + SNAPSHOT);
			String expected = Files.readString(SNAPSHOT, StandardCharsets.UTF_8);
			assertEquals(expected, rendered, "方塊分類快照與版控不一致(升版調整分類後可加 -Dblockagent.updateCellSnapshot=true 更新)");
		} finally {
			FakeClient.release();
		}
	}

	@Test
	void navWindowFreezesSectionAndDistinguishesUnloadedAndUnconfirmed() {
		TaskHarness h = new TaskHarness();
		FakeClient fc = new FakeClient(h);
		try {
			BlockPos p = new BlockPos(2, 64, 2);
			BlockPos unloadedPos = new BlockPos(34, 64, 2);
			fc.block(p, Blocks.STONE);
			fc.unload(unloadedPos);

			PathPolicy policy = new PathPolicy(PathRules.FREE, (x, y, z) -> false, (x, y, z, st) -> true,
				java.util.List.of(), Map.of(), java.util.List.of(), false);
			NavWindow win = new NavWindow(fc.level, policy, h.kit.tracker, CellClassifier::handBreakTicks, Map.of());

			Cell first = win.cell(2, 64, 2);
			assertTrue(first.solidSupport());
			assertFalse(first.passable());

			// 搜尋途中世界把 (2,64,2) 換成空氣 -> 同一個視窗應凍結不變
			fc.block(p, Blocks.AIR);
			assertEquals(first, win.cell(2, 64, 2), "同一視窗內的已分類區段在搜尋中不得變動");

			// 未載入區塊應回傳 UNLOADED(不得當成空氣)
			Cell unl = win.cell(34, 64, 2);
			assertEquals(Cell.StateKind.UNLOADED, unl.state());
			assertFalse(unl.passable());

			// 尚未確認的放置格應回傳 UNCONFIRMED(不得當成空氣或實心)
			BlockPos pendingPos = new BlockPos(5, 64, 5);
			fc.give(0, net.minecraft.world.item.Items.COBBLESTONE, 4);
			fc.block(pendingPos.below(), Blocks.STONE);
			fc.standAt(4.5, 64.0, 5.5);
			fc.serverDelay = 20;
			var place = new blockagent.game.act.PlaceBlock(h.kit.guard, h.kit.tracker, h.kit.hands, pendingPos,
				s -> s.is(net.minecraft.world.item.Items.COBBLESTONE));
			place.tick(fc.mc);
			NavWindow winPending = new NavWindow(fc.level, policy, h.kit.tracker, CellClassifier::handBreakTicks, Map.of());
			assertEquals(Cell.StateKind.UNCONFIRMED, winPending.cell(5, 64, 5).state(),
				"伺服器尚未確認的放置格在視窗中應標為 UNCONFIRMED");
			assertTrue(win.cachedSectionCount() >= 1);
		} finally {
			FakeClient.release();
		}
	}

	private static String summarize(Cell c) {
		return String.format("y=[%.3f..%.3f] b=%d sup=%s pass=%s repl=%s fl=%s cl=%s door=%s haz=%s brk=%s",
			c.minY(), c.maxY(), c.boxes().size(),
			c.solidSupport() ? "1" : "0",
			c.passable() ? "1" : "0",
			c.replaceable() ? "1" : "0",
			c.fluid().name(),
			c.climb().name(),
			c.door().name(),
			c.hazard().name(),
			c.breakable() ? "1" : "0");
	}
}
