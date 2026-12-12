package blockagent.game.tasks.gather;

import blockagent.game.scan.Crops;
import blockagent.game.scan.Crops.Status;
import blockagent.game.tasks.gather.HarvestTask.Way;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarvestTaskTest {
	private static final int BERRY_PICKED_AGE = blockagent.core.world.CropTable.ofBlock("sweet_berry_bush").pickedAge();
	private static BlockState AIR;
	private static List<Block> COLUMN_CROPS;
	private static BlockState SAND;

	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		AIR = Blocks.AIR.defaultBlockState();
		COLUMN_CROPS = List.of(Blocks.SUGAR_CANE, Blocks.BAMBOO, Blocks.CACTUS);
		SAND = Blocks.SAND.defaultBlockState();
	}

	private static BlockState wheat(int age) {
		return ((CropBlock) Blocks.WHEAT).getStateForAge(age);
	}

	private static BlockState berries(int age) {
		return Blocks.SWEET_BERRY_BUSH.defaultBlockState().setValue(SweetBerryBushBlock.AGE, age);
	}

	private static BlockState wart(int age) {
		return Blocks.NETHER_WART.defaultBlockState().setValue(NetherWartBlock.AGE, age);
	}

	@Test
	void restoreOnlyBareDirtAfterAFieldDries() {
		var dirt = Blocks.DIRT.defaultBlockState();
		assertTrue(new Crops.Plot(dirt, AIR).bareDirt());
		assertFalse(new Crops.Plot(dirt, Blocks.WHEAT.defaultBlockState()).bareDirt());
		assertFalse(new Crops.Plot(Blocks.FARMLAND.defaultBlockState(), AIR).bareDirt());
		assertFalse(new Crops.Plot(SAND, AIR).bareDirt());
	}

	@Test
	void farmlandCropsRipenAtMaxAge() {
		CropBlock crop = (CropBlock) Blocks.WHEAT;
		assertEquals(Status.RIPE, Crops.classify(wheat(crop.getMaxAge()), AIR, AIR, true));
		assertEquals(Status.UNRIPE, Crops.classify(wheat(crop.getMaxAge() - 1), AIR, AIR, true));
		assertEquals(Status.OTHERS, Crops.classify(wheat(crop.getMaxAge()), AIR, AIR, false));
		assertEquals(Way.BREAK, HarvestTask.way(wheat(crop.getMaxAge())));
	}

	@Test
	void netherWartRipensAtMaxAge() {
		assertEquals(Status.RIPE, Crops.classify(wart(NetherWartBlock.MAX_AGE), AIR, AIR, true));
		assertEquals(Status.UNRIPE, Crops.classify(wart(NetherWartBlock.MAX_AGE - 1), AIR, AIR, true));
		assertEquals(Status.OTHERS, Crops.classify(wart(NetherWartBlock.MAX_AGE), AIR, AIR, false), "堡壘裡天然的不收");
		assertEquals(Way.BREAK, HarvestTask.way(wart(NetherWartBlock.MAX_AGE)));
	}

	@Test
	void sweetBerriesPickAboveTheResetAge() {
		assertEquals(Status.UNRIPE, Crops.classify(berries(BERRY_PICKED_AGE), AIR, AIR, true));
		assertEquals(Status.RIPE, Crops.classify(berries(BERRY_PICKED_AGE + 1), AIR, AIR, true));
		assertEquals(Status.RIPE, Crops.classify(berries(SweetBerryBushBlock.MAX_AGE), AIR, AIR, true));
		assertEquals(Status.OTHERS, Crops.classify(berries(SweetBerryBushBlock.MAX_AGE), AIR, AIR, false));
		assertEquals(Way.PICK, HarvestTask.way(berries(SweetBerryBushBlock.MAX_AGE)));
	}

	@Test
	void columnCropsHarvestAboveTheirOwnBase() {
		for (Block b : COLUMN_CROPS) {
			BlockState s = b.defaultBlockState();
			String id = b.toString();
			assertEquals(Status.RIPE, Crops.classify(s, s, AIR, true), id + "：底格上面那格，底格是自己的就收");
			assertEquals(Status.NONE, Crops.classify(s, s, AIR, false), id + "：別人的底格已經在底格算過");
			assertEquals(Status.NONE, Crops.classify(s, SAND, s, true), id + "：自己長高的底格由上面那格算");
			assertEquals(Status.OTHERS, Crops.classify(s, SAND, s, false), id + "：別人的整株在底格算一次");
			assertEquals(Status.UNRIPE, Crops.classify(s, SAND, AIR, true), id + "：只有底格還不能收");
			assertEquals(Status.OTHERS, Crops.classify(s, SAND, AIR, false), id);
			assertTrue(Crops.onColumn(s, s));
			assertFalse(Crops.onColumn(s, SAND));
			assertEquals(Way.COLUMN, HarvestTask.way(s));
		}
		assertEquals(Status.UNRIPE, Crops.classify(Blocks.BAMBOO_SAPLING.defaultBlockState(), Blocks.DIRT.defaultBlockState(), AIR, true));
	}

	@Test
	void otherBlocksAreIgnored() {
		assertEquals(Status.NONE, Crops.classify(SAND, AIR, AIR, true));
		assertEquals(Status.NONE, Crops.classify(Blocks.MELON_STEM.defaultBlockState(), AIR, AIR, true), "藤蔓本身不收也不回報");
	}

	@Test
	void replantSeeds() {
		assertEquals(Items.WHEAT_SEEDS, HarvestTask.seedOf(Blocks.WHEAT));
		assertEquals(Items.NETHER_WART, HarvestTask.seedOf(Blocks.NETHER_WART));
		assertNull(HarvestTask.seedOf(Blocks.MELON), "果實採了藤蔓還在");
		assertNull(HarvestTask.seedOf(Blocks.SUGAR_CANE), "直立作物留了底格");
		assertNull(HarvestTask.seedOf(Blocks.SWEET_BERRY_BUSH), "甜莓叢植株還在");
	}

	@Test
	void breakTimeoutCoversBareHandedColumnCrops() {
		// 不需工具的方塊空手挖 hardness×30 tick(原版挖掘公式)；時限要留 3 倍給跳著或泡水挖
		for (Block b : COLUMN_CROPS) {
			float hardness = b.defaultBlockState().getDestroySpeed(null, BlockPos.ZERO);
			assertTrue(hardness * 30 * 3 <= HarvestTask.BREAK_GIVE_UP_TICKS, b + " hardness=" + hardness);
		}
	}

	@Test
	void pickupLimitOutlastsThePickupDelay() {
		assertTrue(HarvestTask.ITEM_PICKUP_DELAY_TICKS < HarvestTask.BREAK_PICKUP_TICKS, "整株挖掉的撿拾時限要長過撿拾延遲");
		assertTrue(HarvestTask.BREAK_PICKUP_TICKS < HarvestTask.SIDE_PICKUP_MAX_TICKS, "站在旁邊撿的要等上面整段斷完，時限較長");
	}
}
