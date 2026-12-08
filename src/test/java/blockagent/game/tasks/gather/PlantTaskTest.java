package blockagent.game.tasks.gather;

import com.google.gson.JsonParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlantTaskTest {
	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	@Test
	void everyVanillaSaplingIsSupported() throws Exception {
		try (var in = Item.class.getResourceAsStream("/data/minecraft/tags/item/saplings.json")) {
			assertNotNull(in, "26.3 jar 應有 saplings 物品標籤");
			for (var v : JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject().getAsJsonArray("values")) {
				Item sapling = BuiltInRegistries.ITEM.getValue(Identifier.parse(v.getAsString()));
				assertTrue(PlantTask.SUPPORTED.contains(sapling), v.getAsString() + " 應該能種");
			}
		}
	}

	@Test
	void everySupportedItemPlacesABlock() {
		for (Item item : PlantTask.SUPPORTED) assertInstanceOf(BlockItem.class, item, BuiltInRegistries.ITEM.getKey(item) + " 應是方塊物品");
		assertEquals(PlantTask.SUPPORTED.size(), PlantTask.itemIds().size());
		assertTrue(PlantTask.itemIds().contains("sweet_berries"));
	}

	@Test
	void plantedBlocks() {
		assertEquals(Blocks.BAMBOO_SAPLING, PlantTask.plantedBlock(Items.BAMBOO));
		assertEquals(Blocks.SWEET_BERRY_BUSH, PlantTask.plantedBlock(Items.SWEET_BERRIES));
		assertEquals(Blocks.NETHER_WART, PlantTask.plantedBlock(Items.NETHER_WART));
		assertEquals(Blocks.SUGAR_CANE, PlantTask.plantedBlock(Items.SUGAR_CANE));
		assertEquals(Blocks.DARK_OAK_SAPLING, PlantTask.plantedBlock(Items.DARK_OAK_SAPLING));
	}

	@Test
	void twoByTwoTrees() {
		assertEquals(PlantTask.TwoByTwo.REQUIRED, PlantTask.twoByTwo(Items.DARK_OAK_SAPLING));
		assertEquals(PlantTask.TwoByTwo.REQUIRED, PlantTask.twoByTwo(Items.PALE_OAK_SAPLING));
		assertEquals(PlantTask.TwoByTwo.OPTIONAL, PlantTask.twoByTwo(Items.SPRUCE_SAPLING));
		assertEquals(PlantTask.TwoByTwo.OPTIONAL, PlantTask.twoByTwo(Items.JUNGLE_SAPLING));
		assertEquals(PlantTask.TwoByTwo.NO, PlantTask.twoByTwo(Items.OAK_SAPLING));
		assertEquals(PlantTask.TwoByTwo.NO, PlantTask.twoByTwo(Items.SUGAR_CANE));
	}

	@Test
	void minimumSpacing() {
		assertEquals(2, PlantTask.minSpacing(Items.CACTUS, false));
		assertEquals(2, PlantTask.minSpacing(Items.SPRUCE_SAPLING, true));
		assertEquals(1, PlantTask.minSpacing(Items.SUGAR_CANE, false));
	}

	@Test
	void roomForPlants() {
		assertTrue(PlantTask.roomFor(Blocks.AIR.defaultBlockState()));
		assertTrue(PlantTask.roomFor(Blocks.SHORT_GRASS.defaultBlockState()));
		assertFalse(PlantTask.roomFor(Blocks.WATER.defaultBlockState()));
		assertFalse(PlantTask.roomFor(Blocks.STONE.defaultBlockState()));
		assertFalse(PlantTask.roomFor(Blocks.OAK_SAPLING.defaultBlockState()));
	}

	@Test
	void alreadyPlantedCountsBambooStalk() {
		assertTrue(PlantTask.alreadyPlanted(Items.BAMBOO, Blocks.BAMBOO.defaultBlockState()));
		assertTrue(PlantTask.alreadyPlanted(Items.BAMBOO, Blocks.BAMBOO_SAPLING.defaultBlockState()));
		assertTrue(PlantTask.alreadyPlanted(Items.SUGAR_CANE, Blocks.SUGAR_CANE.defaultBlockState()));
		assertFalse(PlantTask.alreadyPlanted(Items.OAK_SAPLING, Blocks.BIRCH_SAPLING.defaultBlockState()));
	}

	@Test
	void unsurvivableReasonOnStackedPlants() {
		// 標籤要進世界才綁定，這裡只驗不靠標籤的那一支：甘蔗疊在甘蔗上卻不活 → 缺水；仙人掌疊仙人掌 → 旁邊有東西
		assertEquals(PlantTask.NO_WATER, PlantTask.unsurvivableReason(Items.SUGAR_CANE, Blocks.SUGAR_CANE.defaultBlockState()));
		assertEquals(PlantTask.BLOCKED_SIDES, PlantTask.unsurvivableReason(Items.CACTUS, Blocks.CACTUS.defaultBlockState()));
		assertEquals(PlantTask.WRONG_GROUND, PlantTask.unsurvivableReason(Items.NETHER_WART, Blocks.STONE.defaultBlockState()));
	}
}
