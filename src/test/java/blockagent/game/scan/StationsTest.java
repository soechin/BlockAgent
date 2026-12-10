package blockagent.game.scan;

import blockagent.core.items.Recipes.FurnaceKind;
import blockagent.core.world.Station;

import com.google.gson.JsonParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StationsTest {
	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	private static List<String> tagValues(String tag) throws Exception {
		try (var in = Block.class.getResourceAsStream("/data/minecraft/tags/block/" + tag + ".json")) {
			assertNotNull(in, "26.3 jar 應有 " + tag + " 方塊標籤");
			List<String> out = new ArrayList<>();
			for (var v : JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject().getAsJsonArray("values")) {
				out.add(v.getAsString().replace("minecraft:", ""));
			}
			return out;
		}
	}

	private static Block block(String id) {
		return BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(id));
	}

	/** 遊戲改版多了新的鐵砧或界伏盒時在這裡失敗：照標籤補進那一列。 */
	@Test
	void multiBlockRowsFollowVanillaTags() throws Exception {
		assertEquals(tagValues("anvil"), Station.ANVIL.blocks());
		assertEquals(tagValues("shulker_boxes"), Station.SHULKER_BOX.blocks());
	}

	@Test
	void everyBlockIsRegisteredAndItsItemPlacesIt() {
		for (Station station : Station.values()) {
			for (String id : station.blocks()) assertTrue(BuiltInRegistries.BLOCK.containsKey(Identifier.withDefaultNamespace(id)), id);
			BlockItem item = (BlockItem) Stations.item(station);
			assertSame(Stations.blocks(station).getFirst(), item.getBlock(), station + " 的物品放下來應是這種方塊");
		}
	}

	@Test
	void blocksMapBackToTheirStation() {
		assertSame(Station.CRAFTING_TABLE, Stations.of(Blocks.CRAFTING_TABLE.defaultBlockState()));
		assertSame(Station.ANVIL, Stations.of(Blocks.DAMAGED_ANVIL.defaultBlockState()));
		assertSame(Station.SHULKER_BOX, Stations.of(block("red_shulker_box").defaultBlockState()));
		assertNull(Stations.of(Blocks.STONE.defaultBlockState()));
		assertTrue(Stations.is(Blocks.STONECUTTER.defaultBlockState(), Station.STONECUTTER));
		assertFalse(Stations.is(Blocks.FURNACE.defaultBlockState(), Station.BLAST_FURNACE));
		assertFalse(Stations.is(Blocks.AIR.defaultBlockState(), Station.CRAFTING_TABLE));
	}

	@Test
	void furnaces() {
		assertEquals(List.of(Blocks.FURNACE, Blocks.BLAST_FURNACE, Blocks.SMOKER), Stations.blocks(Station.furnaces()));
		assertEquals(FurnaceKind.SMOKER, Stations.furnaceKind(Blocks.SMOKER.defaultBlockState()));
		assertEquals(FurnaceKind.FURNACE, Stations.furnaceKind(Blocks.FURNACE.defaultBlockState()));
		assertNull(Stations.furnaceKind(Blocks.CRAFTING_TABLE.defaultBlockState()));
		for (FurnaceKind kind : FurnaceKind.values()) assertEquals(kind, Station.ofFurnace(kind).furnace());
	}

	@Test
	void storage() {
		assertEquals(List.of(Blocks.CHEST, Blocks.TRAPPED_CHEST, Blocks.BARREL), Stations.blocks(Station.sortedStorage()));
		assertTrue(Stations.sortedStorage(Blocks.BARREL.defaultBlockState()));
		assertFalse(Stations.sortedStorage(Blocks.ENDER_CHEST.defaultBlockState()), "終界箱只有指名才用");
		assertFalse(Stations.sortedStorage(Blocks.SHULKER_BOX.defaultBlockState()));
		assertTrue(Stations.storage(Blocks.ENDER_CHEST.defaultBlockState()));
		assertTrue(Stations.storage(block("blue_shulker_box").defaultBlockState()));
		assertTrue(Stations.storage(Blocks.CHEST.defaultBlockState()));
		assertFalse(Stations.storage(Blocks.FURNACE.defaultBlockState()));
		assertFalse(Stations.storage(Blocks.HOPPER.defaultBlockState()));
	}
}
