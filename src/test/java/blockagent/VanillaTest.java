package blockagent;

import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.material.Fluids;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link Vanilla#boot} 之後，不進遊戲也讀得到原版資料包的標籤與物品元件。 */
class VanillaTest {
	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	@Test
	void blockTagsComeFromTheVanillaDataPack() {
		assertTrue(Blocks.DIRT.defaultBlockState().is(BlockTags.TURNS_INTO_FARMLAND));
		assertTrue(Blocks.GRASS_BLOCK.defaultBlockState().is(BlockTags.TURNS_INTO_FARMLAND));
		assertFalse(Blocks.STONE.defaultBlockState().is(BlockTags.TURNS_INTO_FARMLAND));
		assertTrue(Blocks.WHEAT.defaultBlockState().is(BlockTags.CROPS));
		assertTrue(Blocks.SHORT_GRASS.defaultBlockState().is(BlockTags.WASHED_AWAY_BY_FLUIDS));
		assertTrue(Blocks.SAND.defaultBlockState().is(BlockTags.SUPPORTS_CACTUS));
	}

	@Test
	void fluidTagsAndStatesWork() {
		assertTrue(Fluids.WATER.defaultFluidState().is(FluidTags.WATER));
		assertTrue(Blocks.WATER.defaultBlockState().getFluidState().isSource());
		assertFalse(Fluids.LAVA.defaultFluidState().is(FluidTags.WATER));
	}

	@Test
	void itemStacksCarryTheirVanillaComponentsAndTags() {
		assertTrue(new ItemStack(Items.IRON_HOE).is(ItemTags.HOES));
		assertFalse(new ItemStack(Items.IRON_SHOVEL).is(ItemTags.HOES));
		assertEquals(64, new ItemStack(Items.WHEAT_SEEDS).getMaxStackSize());
		assertEquals(16, new ItemStack(Items.BUCKET).getMaxStackSize());
		assertEquals(1, new ItemStack(Items.WATER_BUCKET).getMaxStackSize());
		assertTrue(new ItemStack(Items.IRON_HOE).isDamageableItem());
	}
}
