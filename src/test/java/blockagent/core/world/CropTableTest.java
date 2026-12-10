package blockagent.core.world;

import blockagent.core.world.CropFacts.Harvest;
import blockagent.core.world.CropFacts.TwoByTwo;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CropTableTest {
	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	@Test
	void everyIdIsRegistered() {
		List<String> unknown = new ArrayList<>();
		for (CropFacts row : CropTable.rows()) {
			for (String block : new String[] {row.block(), row.sprout(), row.fruit(), row.attachedStem()}) {
				if (block != null && !BuiltInRegistries.BLOCK.containsKey(Identifier.withDefaultNamespace(block))) unknown.add("block " + block);
			}
			if (!BuiltInRegistries.ITEM.containsKey(Identifier.withDefaultNamespace(row.plantItem()))) unknown.add("item " + row.plantItem());
		}
		assertTrue(unknown.isEmpty(), "表裡有原版沒有的方塊或物品：" + unknown);
	}

	@Test
	void lookupsFindTheRowFromEachSide() {
		assertEquals("wheat_seeds", CropTable.ofBlock("wheat").plantItem());
		assertEquals("carrots", CropTable.ofPlantItem("carrot").block());
		assertEquals("bamboo", CropTable.ofSprout("bamboo_sapling").block());
		assertEquals("melon_stem", CropTable.ofFruit("melon").block());
		assertEquals("attached_pumpkin_stem", CropTable.ofFruit("pumpkin").attachedStem());
		assertNull(CropTable.ofBlock("melon"), "果實不是長成的植株");
		assertNull(CropTable.ofBlock("stone"));
		assertNull(CropTable.ofPlantItem("stick"));
	}

	@Test
	void harvestWaysAndReplanting() {
		assertEquals(Harvest.BREAK, CropTable.ofBlock("potatoes").harvest());
		assertTrue(CropTable.ofBlock("potatoes").replant());
		assertTrue(CropTable.ofBlock("nether_wart").replant());
		assertEquals(Harvest.PICK, CropTable.ofBlock("sweet_berry_bush").harvest());
		assertEquals(1, CropTable.ofBlock("sweet_berry_bush").pickedAge());
		assertFalse(CropTable.ofBlock("sweet_berry_bush").replant());
		for (String column : List.of("sugar_cane", "bamboo", "cactus")) assertEquals(Harvest.COLUMN, CropTable.ofBlock(column).harvest(), column);
		assertEquals(Harvest.FRUIT, CropTable.ofBlock("pumpkin_stem").harvest());
		assertEquals(Harvest.NONE, CropTable.ofBlock("oak_sapling").harvest());
	}

	@Test
	void spacingAndTwoByTwo() {
		assertEquals(TwoByTwo.REQUIRED, CropTable.ofPlantItem("dark_oak_sapling").twoByTwo());
		assertEquals(TwoByTwo.REQUIRED, CropTable.ofPlantItem("pale_oak_sapling").twoByTwo());
		assertEquals(TwoByTwo.OPTIONAL, CropTable.ofPlantItem("spruce_sapling").twoByTwo());
		assertEquals(TwoByTwo.OPTIONAL, CropTable.ofPlantItem("jungle_sapling").twoByTwo());
		assertEquals(TwoByTwo.NO, CropTable.ofPlantItem("oak_sapling").twoByTwo());
		assertEquals(1, CropTable.ofPlantItem("oak_sapling").minSpacing(false));
		assertEquals(2, CropTable.ofPlantItem("spruce_sapling").minSpacing(true));
		assertEquals(2, CropTable.ofPlantItem("cactus").minSpacing(false), "仙人掌相鄰會互相弄壞");
		assertEquals(1, CropTable.ofPlantItem("sugar_cane").minSpacing(false));
	}

	@Test
	void samePlantAfterGrowth() {
		assertTrue(CropTable.samePlant("minecraft:melon_stem", "minecraft:attached_melon_stem"));
		assertTrue(CropTable.samePlant("minecraft:attached_pumpkin_stem", "minecraft:pumpkin_stem"));
		assertTrue(CropTable.samePlant("minecraft:bamboo_sapling", "minecraft:bamboo"));
		assertFalse(CropTable.samePlant("minecraft:bamboo", "minecraft:bamboo_sapling"), "竹子不會變回竹筍");
		assertFalse(CropTable.samePlant("minecraft:melon_stem", "minecraft:attached_pumpkin_stem"));
		assertFalse(CropTable.samePlant(null, "minecraft:bamboo"));
		assertFalse(CropTable.samePlant("minecraft:wheat", "minecraft:wheat"), "同一種方塊不是「長成別的」");
	}
}
