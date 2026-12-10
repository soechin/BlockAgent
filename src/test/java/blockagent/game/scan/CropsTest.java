package blockagent.game.scan;

import blockagent.core.world.CropFacts.Harvest;
import blockagent.core.world.CropTable;

import com.google.gson.JsonParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CropsTest {
	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	/** 遊戲改版多了新樹苗時在這裡失敗：查牠能不能 2x2 種再補一列。 */
	@Test
	void everyVanillaSaplingCanBePlanted() throws Exception {
		try (var in = Item.class.getResourceAsStream("/data/minecraft/tags/item/saplings.json")) {
			assertNotNull(in, "26.3 jar 應有 saplings 物品標籤");
			for (var v : JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject().getAsJsonArray("values")) {
				Item sapling = BuiltInRegistries.ITEM.getValue(Identifier.parse(v.getAsString()));
				assertTrue(Crops.groundPlantItems().contains(sapling), v.getAsString() + " 應該能種");
			}
		}
	}

	/** 遊戲改版多了新的耕地作物時在這裡提醒：沒列在表裡的只會收、不會補種。 */
	@Test
	void unlistedTilledCropsAreOnlyTheKnownOnes() {
		List<String> unlisted = BuiltInRegistries.BLOCK.stream()
			.filter(b -> b instanceof CropBlock && Crops.plant(b.defaultBlockState()) == CropTable.OTHER_TILLED)
			.map(b -> BuiltInRegistries.BLOCK.getKey(b).getPath()).sorted().toList();
		assertEquals(List.of("torchflower_crop"), unlisted);
	}

	@Test
	void toolItemListsFollowTheTable() {
		for (Item item : Crops.groundPlantItems()) assertInstanceOf(BlockItem.class, item, BuiltInRegistries.ITEM.getKey(item) + " 應是方塊物品");
		assertEquals(List.of(Items.WHEAT_SEEDS, Items.CARROT, Items.POTATO, Items.BEETROOT_SEEDS, Items.MELON_SEEDS, Items.PUMPKIN_SEEDS),
			Crops.tilledPlantItems());
	}

	@Test
	void plantsFruitsAndSaplings() {
		assertEquals(Harvest.BREAK, Crops.plant(Blocks.WHEAT.defaultBlockState()).harvest());
		assertEquals("bamboo", Crops.plant(Blocks.BAMBOO_SAPLING.defaultBlockState()).block(), "竹筍是竹子的芽");
		assertNull(Crops.plant(Blocks.OAK_SAPLING.defaultBlockState()), "樹苗不收");
		assertNull(Crops.plant(Blocks.MELON_STEM.defaultBlockState()), "藤蔓本身不收");
		assertNull(Crops.plant(Blocks.MELON.defaultBlockState()));
		assertNull(Crops.plant(Blocks.STONE.defaultBlockState()));
		assertSame(Blocks.ATTACHED_MELON_STEM, Crops.attachedStem(Crops.ofFruit(Blocks.MELON.defaultBlockState())));
		assertNull(Crops.ofFruit(Blocks.WHEAT.defaultBlockState()));
		assertNull(Crops.ofPlantItem(Items.STICK));
	}

	@Test
	void columnsAreTheGrownStalkOnly() {
		assertTrue(Crops.column(Blocks.SUGAR_CANE.defaultBlockState()));
		assertTrue(Crops.column(Blocks.BAMBOO.defaultBlockState()));
		assertTrue(Crops.column(Blocks.CACTUS.defaultBlockState()));
		assertFalse(Crops.column(Blocks.BAMBOO_SAPLING.defaultBlockState()));
		assertFalse(Crops.column(Blocks.WHEAT.defaultBlockState()));
	}

	@Test
	void ripeness() {
		assertFalse(Crops.ripe(((CropBlock) Blocks.WHEAT).getStateForAge(6)));
		assertTrue(Crops.ripe(((CropBlock) Blocks.WHEAT).getStateForAge(7)));
		assertTrue(Crops.ripe(((CropBlock) Blocks.BEETROOTS).getStateForAge(3)));
		assertFalse(Crops.ripe(Blocks.NETHER_WART.defaultBlockState().setValue(NetherWartBlock.AGE, 2)));
		assertTrue(Crops.ripe(Blocks.NETHER_WART.defaultBlockState().setValue(NetherWartBlock.AGE, NetherWartBlock.MAX_AGE)));
		assertFalse(Crops.ripe(Blocks.SWEET_BERRY_BUSH.defaultBlockState().setValue(SweetBerryBushBlock.AGE, 1)));
		assertTrue(Crops.ripe(Blocks.SWEET_BERRY_BUSH.defaultBlockState().setValue(SweetBerryBushBlock.AGE, 2)));
		assertTrue(Crops.justPicked(Blocks.SWEET_BERRY_BUSH.defaultBlockState().setValue(SweetBerryBushBlock.AGE, 1)));
		assertFalse(Crops.justPicked(Blocks.SWEET_BERRY_BUSH.defaultBlockState().setValue(SweetBerryBushBlock.AGE, 3)));
		assertFalse(Crops.ripe(Blocks.SUGAR_CANE.defaultBlockState()), "直立作物看長多高");
		assertFalse(Crops.justPicked(Blocks.WHEAT.defaultBlockState()));
	}

	@Test
	void plantedBlocks() {
		assertSame(Blocks.BAMBOO_SAPLING, Crops.sprout(Crops.ofPlantItem(Items.BAMBOO)));
		assertSame(Blocks.SWEET_BERRY_BUSH, Crops.sprout(Crops.ofPlantItem(Items.SWEET_BERRIES)));
		assertSame(Blocks.NETHER_WART, Crops.sprout(Crops.ofPlantItem(Items.NETHER_WART)));
		assertSame(Blocks.DARK_OAK_SAPLING, Crops.sprout(Crops.ofPlantItem(Items.DARK_OAK_SAPLING)));
		assertSame(Blocks.MELON_STEM, Crops.block(Crops.ofPlantItem(Items.MELON_SEEDS)));
	}

	@Test
	void alreadyPlantedCountsBambooStalk() {
		assertTrue(Crops.alreadyPlanted(Crops.ofPlantItem(Items.BAMBOO), Blocks.BAMBOO.defaultBlockState()));
		assertTrue(Crops.alreadyPlanted(Crops.ofPlantItem(Items.BAMBOO), Blocks.BAMBOO_SAPLING.defaultBlockState()));
		assertTrue(Crops.alreadyPlanted(Crops.ofPlantItem(Items.SUGAR_CANE), Blocks.SUGAR_CANE.defaultBlockState()));
		assertFalse(Crops.alreadyPlanted(Crops.ofPlantItem(Items.OAK_SAPLING), Blocks.BIRCH_SAPLING.defaultBlockState()));
	}
}
