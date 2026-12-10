package blockagent.game.tasks.gather;

import blockagent.game.scan.Crops;

import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlantTaskTest {
	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	@Test
	void itemIdsFollowTheCropTable() {
		assertEquals(Crops.groundPlantItems().size(), PlantTask.itemIds().size());
		assertEquals("oak_sapling", PlantTask.itemIds().getFirst());
		assertTrue(PlantTask.itemIds().contains("sweet_berries"));
		assertFalse(PlantTask.itemIds().contains("wheat_seeds"), "耕地作物由 till_and_plant 種");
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
	void unsurvivableReasonOnStackedPlants() {
		// 標籤要進世界才綁定，這裡只驗不靠標籤的那一支：甘蔗疊在甘蔗上卻不活 → 缺水；仙人掌疊仙人掌 → 旁邊有東西
		assertEquals(PlantTask.NO_WATER, PlantTask.unsurvivableReason(Crops.ofPlantItem(Items.SUGAR_CANE), Blocks.SUGAR_CANE.defaultBlockState()));
		assertEquals(PlantTask.BLOCKED_SIDES, PlantTask.unsurvivableReason(Crops.ofPlantItem(Items.CACTUS), Blocks.CACTUS.defaultBlockState()));
		assertEquals(PlantTask.WRONG_GROUND, PlantTask.unsurvivableReason(Crops.ofPlantItem(Items.NETHER_WART), Blocks.STONE.defaultBlockState()));
	}
}
