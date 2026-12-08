package blockagent.game.tasks.gather;

import blockagent.game.tasks.gather.HarvestTask.Status;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarvestTaskTest {
	private static BlockState AIR;
	private static BlockState SAND;

	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		AIR = Blocks.AIR.defaultBlockState();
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
	void samePlantAfterGrowth() {
		assertTrue(HarvestTask.samePlant("minecraft:melon_stem", "minecraft:attached_melon_stem"));
		assertTrue(HarvestTask.samePlant("minecraft:attached_pumpkin_stem", "minecraft:pumpkin_stem"));
		assertTrue(HarvestTask.samePlant("minecraft:bamboo_sapling", "minecraft:bamboo"));
		assertFalse(HarvestTask.samePlant("minecraft:bamboo", "minecraft:bamboo_sapling"), "竹子不會變回竹筍");
		assertFalse(HarvestTask.samePlant("minecraft:melon_stem", "minecraft:attached_pumpkin_stem"));
		assertFalse(HarvestTask.samePlant(null, "minecraft:bamboo"));
	}

	@Test
	void farmlandCropsRipenAtMaxAge() {
		CropBlock crop = (CropBlock) Blocks.WHEAT;
		assertEquals(Status.RIPE, HarvestTask.classify(wheat(crop.getMaxAge()), AIR, AIR, true));
		assertEquals(Status.UNRIPE, HarvestTask.classify(wheat(crop.getMaxAge() - 1), AIR, AIR, true));
		assertEquals(Status.OTHERS, HarvestTask.classify(wheat(crop.getMaxAge()), AIR, AIR, false));
		assertEquals(Way.BREAK, HarvestTask.way(wheat(crop.getMaxAge())));
	}

	@Test
	void netherWartRipensAtMaxAge() {
		assertEquals(Status.RIPE, HarvestTask.classify(wart(NetherWartBlock.MAX_AGE), AIR, AIR, true));
		assertEquals(Status.UNRIPE, HarvestTask.classify(wart(NetherWartBlock.MAX_AGE - 1), AIR, AIR, true));
		assertEquals(Status.OTHERS, HarvestTask.classify(wart(NetherWartBlock.MAX_AGE), AIR, AIR, false), "堡壘裡天然的不收");
		assertEquals(Way.BREAK, HarvestTask.way(wart(NetherWartBlock.MAX_AGE)));
	}

	@Test
	void sweetBerriesPickAboveTheResetAge() {
		assertEquals(Status.UNRIPE, HarvestTask.classify(berries(HarvestTask.BERRY_PICKED_AGE), AIR, AIR, true));
		assertEquals(Status.RIPE, HarvestTask.classify(berries(HarvestTask.BERRY_PICKED_AGE + 1), AIR, AIR, true));
		assertEquals(Status.RIPE, HarvestTask.classify(berries(SweetBerryBushBlock.MAX_AGE), AIR, AIR, true));
		assertEquals(Status.OTHERS, HarvestTask.classify(berries(SweetBerryBushBlock.MAX_AGE), AIR, AIR, false));
		assertEquals(Way.PICK, HarvestTask.way(berries(SweetBerryBushBlock.MAX_AGE)));
	}

	@Test
	void columnCropsHarvestAboveTheirOwnBase() {
		for (Block b : HarvestTask.COLUMN_CROPS) {
			BlockState s = b.defaultBlockState();
			String id = b.toString();
			assertEquals(Status.RIPE, HarvestTask.classify(s, s, AIR, true), id + "：底格上面那格，底格是自己的就收");
			assertEquals(Status.NONE, HarvestTask.classify(s, s, AIR, false), id + "：別人的底格已經在底格算過");
			assertEquals(Status.NONE, HarvestTask.classify(s, SAND, s, true), id + "：自己長高的底格由上面那格算");
			assertEquals(Status.OTHERS, HarvestTask.classify(s, SAND, s, false), id + "：別人的整株在底格算一次");
			assertEquals(Status.UNRIPE, HarvestTask.classify(s, SAND, AIR, true), id + "：只有底格還不能收");
			assertEquals(Status.OTHERS, HarvestTask.classify(s, SAND, AIR, false), id);
			assertTrue(HarvestTask.onColumn(s, s));
			assertFalse(HarvestTask.onColumn(s, SAND));
			assertEquals(Way.COLUMN, HarvestTask.way(s));
		}
		assertEquals(Status.UNRIPE, HarvestTask.classify(Blocks.BAMBOO_SAPLING.defaultBlockState(), Blocks.DIRT.defaultBlockState(), AIR, true));
	}

	@Test
	void otherBlocksAreIgnored() {
		assertEquals(Status.NONE, HarvestTask.classify(SAND, AIR, AIR, true));
		assertEquals(Status.NONE, HarvestTask.classify(Blocks.MELON_STEM.defaultBlockState(), AIR, AIR, true), "藤蔓本身不收也不回報");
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
		for (Block b : HarvestTask.COLUMN_CROPS) {
			float hardness = b.defaultBlockState().getDestroySpeed(null, BlockPos.ZERO);
			assertTrue(hardness * 30 * 3 <= HarvestTask.BREAK_GIVE_UP_TICKS, b + " hardness=" + hardness);
		}
	}

	@Test
	void pickupWaitsForDelayColumnAndItems() {
		int delay = HarvestTask.ITEM_PICKUP_DELAY_TICKS, max = HarvestTask.SIDE_PICKUP_MAX_TICKS;
		assertFalse(HarvestTask.pickupDone(delay, max, true, false), "撿拾延遲內看不到掉落物不算撿完");
		assertTrue(HarvestTask.pickupDone(delay + 1, max, true, false));
		assertFalse(HarvestTask.pickupDone(delay + 1, max, false, false), "上面還沒斷完");
		assertFalse(HarvestTask.pickupDone(delay + 1, max, true, true), "附近還有掉落物");
		assertTrue(HarvestTask.pickupDone(max, max, false, true), "時限到就走");
		assertTrue(delay < HarvestTask.BREAK_PICKUP_TICKS, "整株挖掉的撿拾時限要長過撿拾延遲");
	}
}
