package blockagent.testkit.gather;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.Inv;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FarmlandBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.untilDone;
import static blockagent.testkit.Fixtures.fivePen;
import static blockagent.testkit.Fixtures.held;
import static blockagent.testkit.Fixtures.inFivePen;

/**
 * 種田類工作：翻土引水、種植、收成，以及穿過柵欄門進田。
 */
@SuppressWarnings("UnstableApiUsage")
public class FarmGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "FarmGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 18);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 18))) {
			arena.test("farm_melon", this::farmMelon);
			arena.test("till_clears_grass_and_waters", this::tillClearsGrassAndWaters);
			arena.test("till_skips_leaking_well", this::tillSkipsLeakingWell);
			arena.test("till_restores_well_after_rejected_water", this::tillRestoresWellAfterRejectedWater);
			arena.test("till_reports_refused_tilling", this::tillReportsRefusedTilling);
			arena.test("till_stops_after_refused_tilling_in_a_row", this::tillStopsAfterRefusedTillingInARow);
			arena.test("till_preserves_flowing_water_supply", this::tillPreservesFlowingWaterSupply);
			arena.test("till_skips_refill_when_inventory_full", this::tillSkipsRefillWhenInventoryFull);
			arena.test("till_resumes_after_takeover", this::tillResumesAfterTakeover);
			arena.test("plant_sugar_cane_water", this::plantSugarCaneNeedsWater);
			arena.test("plant_dark_oak_2x2", this::plantDarkOakTwoByTwo);
			arena.test("plant_repairs_2x2", this::plantRepairsTwoByTwo);
			arena.test("plant_nether_wart_soil", this::plantNetherWartSoil);
			arena.test("plant_cactus_walks_and_steps_aside", this::plantCactusWalksAndStepsAside);
			arena.test("harvest_columns_keep_base", this::harvestColumnsKeepBase);
			arena.test("harvest_berries_and_wart", this::harvestBerriesAndWart);
			arena.test("harvest_cactus_keeps_base", this::harvestCactusKeepsBase);
			arena.test("harvest_resumes_after_takeover", this::harvestResumesAfterTakeover);
			arena.test("farm_fenced_field_through_gate", this::farmFencedFieldThroughGate);
		}
		suite.finish();
	}

	/**
	 * 種西瓜(記成自己的)，藤蔓結果後收成：收果實、留藤蔓。
	 * 簡化：水源只有一格；西瓜和結了果的藤蔓用指令直接放，不等它長。
	 */
	private void farmMelon(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos ground = c.north(2).below(), stem = ground.above(), fruit = stem.west();
		k.setBlock(ground, Blocks.DIRT.defaultBlockState());
		k.setBlock(fruit.below(), Blocks.DIRT.defaultBlockState());
		k.setBlock(c.offset(-3, -1, -2), Blocks.WATER.defaultBlockState());
		k.give("minecraft:stone_hoe", 1);
		k.give("minecraft:melon_seeds", 1);
		String soil = blockagent.game.Fmt.pos(ground);
		var farm = k.ai.call(k.ctx, "till_and_plant", args("from", soil, "to", soil, "seed", "melon_seeds"));
		check(farm.ok() && k.waitUntil(30, mc -> mc.level.getBlockState(stem).is(Blocks.MELON_STEM) && k.agent().guard.isOwned(stem)),
			"西瓜種子應種下並記入所有權：" + farm.text());
		k.ctx.waitTicks(45);
		k.setBlock(fruit, Blocks.MELON.defaultBlockState());
		k.setBlock(stem, Blocks.ATTACHED_MELON_STEM.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.WEST));
		String at = blockagent.game.Fmt.pos(fruit);
		var harvest = k.ai.call(k.ctx, "harvest", args("from", at, "to", at));
		check(harvest.ok() && k.waitUntil(100, mc -> mc.level.getBlockState(fruit).isAir() && mc.level.getBlockState(stem).is(Blocks.MELON_STEM)),
			"應收果實並保留藤蔓：" + harvest.text());
		System.out.println("[ok] 種西瓜、收果實");
	}

	/**
	 * till_and_plant 在長滿草與花的草地上開田：打掉擋路的草花、在缺水的田中央挖洞倒水，整片照常鋤好種下，
	 * 種下的耕地都被水保濕；指令放的(別人的)木板與它底下那格土不動。
	 * 簡化：草地是指令鋪的 7x7 草方塊，底下墊石頭讓水留在洞裡；附近沒有別的水，身上只帶一桶水。
	 * 用加快隨機刻確認耕地變濕(原版耕地在隨機刻才更新濕度)，確認完改回原版預設值。
	 */
	private void tillClearsGrassAndWaters(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos from = c.offset(-3, -1, 2), to = c.offset(3, -1, 8), others = to.above();
		k.cmd("fill " + TestKit.pos(from.below()) + " " + TestKit.pos(to.below()) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(to) + " minecraft:grass_block");
		List<BlockState> plants = List.of(Blocks.SHORT_GRASS.defaultBlockState(), Blocks.POPPY.defaultBlockState(),
			Blocks.TALL_GRASS.defaultBlockState());
		for (BlockPos p : BlockPos.betweenClosed(from, to)) {
			BlockState plant = plants.get(Math.floorMod(p.getX() + p.getZ(), plants.size()));
			k.setBlock(p.above(), plant);
			if (plant.is(Blocks.TALL_GRASS)) {
				k.setBlock(p.above(2), plant.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER));
			}
		}
		k.setBlock(others, Blocks.OAK_PLANKS.defaultBlockState());
		k.give("minecraft:stone_hoe", 1);
		k.give("minecraft:wheat_seeds", 64);
		k.give("minecraft:water_bucket", 1);
		String text = untilDone(k, k.ai.call(k.ctx, "till_and_plant",
			args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to), "seed", "wheat_seeds")), 180);
		check(text.contains("plant=47") && text.contains("water=1") && text.contains("blocked=" + blockagent.game.Fmt.pos(to)),
			"開工應排 47 格種、1 格水，木板底下那格回報 blocked：" + text);
		check(text.contains("task_done: task=till_and_plant") && text.contains("water_placed=1") && text.contains("cleared=")
			&& !text.contains("dry="), "應打掉草花、放 1 格水且沒有缺水的格子：" + text);
		BlockPos well = c.offset(0, -1, 5);
		int farmland = k.server.computeOnServer(s -> {
			var level = s.overworld();
			int n = 0;
			for (BlockPos p : BlockPos.betweenClosed(from, to)) {
				if (level.getBlockState(p).is(Blocks.FARMLAND) && level.getBlockState(p.above()).is(Blocks.WHEAT)) n++;
			}
			return n;
		});
		check(farmland == 47, "草地應整片鋤好種下小麥(除了水與木板底下)，實際 " + farmland + " 格：" + text);
		check(k.server.computeOnServer(s -> s.overworld().getFluidState(well).isSource()), "田中央應是水源：" + text);
		// 草方塊被木板蓋住時原版會自己變回泥土，只要沒被鋤成耕地就算沒動
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(others).is(Blocks.OAK_PLANKS)
			&& !s.overworld().getBlockState(to).is(Blocks.FARMLAND)), "別人的木板與底下那格不動：" + text);
		try {
			k.cmd("gamerule random_tick_speed 4096");
			check(k.waitUntil(TestKit.ticks(5), mc -> {
				for (BlockPos p : BlockPos.betweenClosed(from, to)) {
					BlockState st = mc.level.getBlockState(p);
					if (st.is(Blocks.FARMLAND) && st.getValue(FarmlandBlock.MOISTURE) < FarmlandBlock.MAX_MOISTURE) return false;
				}
				return true;
			}), "種下的耕地都應被水保濕");
		} finally {
			k.cmd("gamerule random_tick_speed 3");
		}
		System.out.println("[ok] till_and_plant 打掉草花、挖洞倒水，整片種下且耕地保濕");
	}

	/**
	 * 開工後拆掉水洞底部：伺服器改的方塊傳到客戶端，任務據此不挖洞、不放水，原本那格照常種。
	 * 這條決策由離線的 {@code aWellThatLosesItsFloorIsNotDugAndTheCellIsPlanted} 驗；這裡守伺服器改世界與真的鋤地播種。
	 * 簡化：3x3 的泥土田(最小會排水洞的田)，身上一桶水。
	 */
	private void tillSkipsLeakingWell(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos from = c.offset(-1, -1, 10), to = c.offset(1, -1, 12), well = c.offset(0, -1, 11);
		k.cmd("fill " + TestKit.pos(from.below()) + " " + TestKit.pos(to.below()) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(to) + " minecraft:dirt");
		k.give("minecraft:stone_hoe", 1);
		k.give("minecraft:wheat_seeds", 9);
		k.give("minecraft:water_bucket", 1);
		var result = k.ai.call(k.ctx, "till_and_plant", args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to),
			"seed", "wheat_seeds", "wait_sec", 0));
		check(result.ok() && result.text().contains("water=1"), "開工時應排一個有底的水洞：" + result.text());
		k.setBlock(well.below(), Blocks.AIR.defaultBlockState());
		String text = TestKit.untilEnds(k, result.text(), 45);
		check(text.contains("water_missed=1") && !text.contains("water_placed="), "洞底移除後應跳過灌溉：" + text);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(well.above()).is(Blocks.WHEAT)),
			"原本要挖的田格應保留並播種：" + text);
	}

	/** 用伺服器端事件拒絕水桶，保留原版客戶端預測。平地田多帶一塊泥土，驗證已挖的水洞可以恢復。 */
	private void tillRestoresWellAfterRejectedWater(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos from = c.offset(-2, -1, 2), to = c.offset(2, -1, 6), well = c.offset(0, -1, 4);
		k.cmd("fill " + TestKit.pos(from.below()) + " " + TestKit.pos(to.below()) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(to) + " minecraft:dirt");
		k.give("minecraft:stone_hoe", 1);
		k.give("minecraft:wheat_seeds", 25);
		k.give("minecraft:water_bucket", 1);
		k.give("minecraft:dirt", 1);
		AtomicBoolean reject = new AtomicBoolean(true);
		AtomicBoolean attempted = new AtomicBoolean();
		UseItemCallback.EVENT.register((player, world, hand) -> {
			if (reject.get() && world instanceof ServerLevel && player.getItemInHand(hand).is(Items.WATER_BUCKET)) {
				attempted.set(true);
				return InteractionResult.FAIL;
			}
			return InteractionResult.PASS;
		});
		try {
			String text = untilDone(k, k.ai.call(k.ctx, "till_and_plant",
				args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to), "seed", "wheat_seeds")), 45);
			check(attempted.get() && text.contains("water_missed=1") && !text.contains("water_placed="),
				"伺服器拒絕倒水時應回報灌溉未完成：" + text);
			check(k.server.computeOnServer(s -> s.overworld().getBlockState(well.above()).is(Blocks.WHEAT)),
				"失敗後應用泥土補回水洞並改種：" + text);
		} finally {
			reject.set(false);
		}
	}

	/** 伺服器端拒絕鋤地的手段(同出生點保護或領地外掛在伺服器擋下點擊)：客戶端照原版預測，伺服器不改世界，照常回送與 ack。 */
	private static final class RefuseTilling implements AutoCloseable {
		final AtomicBoolean on = new AtomicBoolean(true);
		final AtomicInteger hoes = new AtomicInteger();
		final AtomicInteger seeds = new AtomicInteger();

		RefuseTilling() {
			// Fabric 的事件註冊後拿不掉：收尾時關掉開關，之後的情境照常
			UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
				if (!on.get() || !(world instanceof ServerLevel)) return InteractionResult.PASS;
				ItemStack held = player.getItemInHand(hand);
				if (held.is(Items.WHEAT_SEEDS)) seeds.incrementAndGet();
				if (!held.is(net.minecraft.tags.ItemTags.HOES)) return InteractionResult.PASS;
				hoes.incrementAndGet();
				return InteractionResult.FAIL;
			});
		}

		@Override
		public void close() {
			on.set(false);
		}
	}

	/**
	 * 伺服器拒絕鋤一格：等客戶端預測的耕地被 ack 結算回泥土，重鋤一次仍被拒絕，以 untillable 略過、不播種、種子不少。
	 * 簡化：一格泥土田，旁邊沒水(照常回報缺水)。
	 */
	private void tillReportsRefusedTilling(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos cell = c.offset(0, -1, 2);
		k.setBlock(cell.below(), Blocks.STONE.defaultBlockState());
		k.setBlock(cell, Blocks.DIRT.defaultBlockState());
		k.setBlock(cell.above(), Blocks.AIR.defaultBlockState());
		k.give("minecraft:stone_hoe", 1);
		k.give("minecraft:wheat_seeds", 4);
		try (RefuseTilling refuse = new RefuseTilling()) {
			String text = untilDone(k, k.ai.call(k.ctx, "till_and_plant",
				args("from", blockagent.game.Fmt.pos(cell), "to", blockagent.game.Fmt.pos(cell), "seed", "wheat_seeds")), 30);
			check(text.contains("task_done:") && text.contains("planted=0/1") && text.contains("untillable=" + blockagent.game.Fmt.pos(cell))
				&& !text.contains("not_planted"), "伺服器拒絕鋤地應以 untillable 略過：" + text);
			check(refuse.hoes.get() == 2 && refuse.seeds.get() == 0, "重鋤一次、不播種：hoes=" + refuse.hoes + " seeds=" + refuse.seeds + " " + text);
			check(k.server.computeOnServer(s -> s.overworld().getBlockState(cell).is(Blocks.DIRT)
				&& Inv.count(k.me(s), Items.WHEAT_SEEDS) == 4), "地面仍是泥土、種子不少：" + text);
			check(k.waitUntil(TestKit.ticks(2), mc -> mc.level.getBlockState(cell).is(Blocks.DIRT)), "客戶端的預測應結算回泥土");
		}
		// 不換地點、不補物資，解除拒絕後只允許一次播種。
		String accepted = untilDone(k, k.ai.call(k.ctx, "till_and_plant",
			args("from", blockagent.game.Fmt.pos(cell), "to", blockagent.game.Fmt.pos(cell), "seed", "wheat_seeds")), 30);
		check(accepted.contains("task_done: task=till_and_plant") && accepted.contains("planted=1/1"), "同格重試應種成 " + accepted);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(cell).is(Blocks.FARMLAND)
			&& s.overworld().getBlockState(cell.above()).is(Blocks.WHEAT) && Inv.count(k.me(s), Items.WHEAT_SEEDS) == 3),
			"解除拒絕後只應扣一顆種子");
		check(k.waitUntil(TestKit.ticks(2), mc -> mc.level.getBlockState(cell.above()).is(Blocks.WHEAT)
			&& Inv.count(mc.player, Items.WHEAT_SEEDS) == 3), "同格重試後客戶端應同步");
		System.out.println("[ok] till_and_plant 伺服器拒絕鋤地時以 untillable 略過");
	}

	/** 整排都被伺服器拒絕鋤地(每格重鋤一次)：連續到門檻就當成這裡不准鋤地結案，不再去鋤其餘的格子。簡化：一排五格泥土田，旁邊沒水。 */
	private void tillStopsAfterRefusedTillingInARow(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos from = c.offset(-2, -1, 2), to = c.offset(2, -1, 2);
		k.cmd("fill " + TestKit.pos(from.below()) + " " + TestKit.pos(to.below()) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(to) + " minecraft:dirt");
		k.cmd("fill " + TestKit.pos(from.above()) + " " + TestKit.pos(to.above()) + " minecraft:air");
		k.give("minecraft:stone_hoe", 1);
		k.give("minecraft:wheat_seeds", 5);
		try (RefuseTilling refuse = new RefuseTilling()) {
			String text = untilDone(k, k.ai.call(k.ctx, "till_and_plant",
				args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to), "seed", "wheat_seeds")), 45);
			check(text.contains("task_failed:") && text.contains("code=INVALID_ARGUMENT") && text.contains("planted=0/5"),
				"連續被拒絕鋤地應以 INVALID_ARGUMENT 結案：" + text);
			check(refuse.hoes.get() == 2 * blockagent.game.tasks.gather.FarmTask.UNTILLABLE_IN_ROW && refuse.seeds.get() == 0,
				"鋤地次數應等於門檻的兩倍(每格重鋤一次)、不播種：hoes=" + refuse.hoes + " seeds=" + refuse.seeds + " " + text);
		}
		System.out.println("[ok] till_and_plant 連續被拒絕鋤地時提早結案");
	}

	/**
	 * 身上只有空桶：去附近的水源裝一桶，回田裡挖洞倒水，整片種下且沒有缺水的格子。較近的水源在保濕範圍外，
	 * 但它流出的水保濕著田，所以不拿它，改去裝不供應水道的那一格。只有遊戲驗得到原版的水流與真的水桶；
	 * 裝水、挖洞、倒水的順序與確認另由離線的 {@code fetchesWaterDigsAWellPoursItAndPlantsTheRest} 驗。
	 * 簡化：指令準備平地、水道與獨立水源。
	 */
	private void tillPreservesFlowingWaterSupply(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos from = c.offset(-2, -1, 3), to = c.offset(2, -1, 7);
		BlockPos supply = from.west(blockagent.core.world.FarmWater.REACH + 1), end = from.west();
		BlockPos spare = c.offset(9, -1, 5);
		k.cmd("fill " + TestKit.pos(from.below()) + " " + TestKit.pos(to.below()) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(to) + " minecraft:dirt");
		k.cmd("fill " + TestKit.pos(supply.below()) + " " + TestKit.pos(end.below()) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(supply) + " " + TestKit.pos(end) + " minecraft:air");
		k.setBlock(supply, Blocks.WATER.defaultBlockState());
		k.setBlock(spare, Blocks.WATER.defaultBlockState());
		check(k.waitUntil(TestKit.ticks(3), mc -> mc.level.getFluidState(end).is(FluidTags.WATER)
			&& !mc.level.getFluidState(end).isSource()), "水道應有來源以外的流動水");
		k.give("minecraft:stone_hoe", 1);
		k.give("minecraft:wheat_seeds", 25);
		k.give("minecraft:bucket", 1);
		String text = untilDone(k, k.ai.call(k.ctx, "till_and_plant",
			args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to), "seed", "wheat_seeds")), 60);
		check(text.contains("refill_from=" + blockagent.game.Fmt.pos(spare)) && text.contains("water_placed=1"),
			"應從不供應水道的水源補水：" + text);
		check(text.contains("task_done: task=till_and_plant") && text.contains("planted=24/24") && !text.contains("dry="),
			"裝水回來倒在田裡，整片種下且沒有缺水的格子：" + text);
		check(k.server.computeOnServer(s -> s.overworld().getFluidState(supply).isSource()),
			"原本供應水道的水源應保留");
	}

	/** 平地小田和獨立水源，伺服器直接填滿主背包，驗證成疊空桶不會把水桶裝好後丟掉。 */
	private void tillSkipsRefillWhenInventoryFull(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos from = c.offset(-1, -1, 3), to = c.offset(1, -1, 3), source = c.offset(8, -1, 2);
		k.cmd("fill " + TestKit.pos(from.below()) + " " + TestKit.pos(to.below()) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(to) + " minecraft:dirt");
		k.setBlock(source, Blocks.WATER.defaultBlockState());
		k.onServer(s -> {
			var inv = k.me(s).getInventory();
			for (int i = 0; i < Inv.MAIN_SIZE; i++) inv.setItem(i, new ItemStack(Items.COBBLESTONE));
			inv.setItem(0, new ItemStack(Items.STONE_HOE));
			inv.setItem(1, new ItemStack(Items.WHEAT_SEEDS, 3));
			inv.setItem(2, new ItemStack(Items.BUCKET, 2));
		});
		check(k.waitUntil(TestKit.ticks(2), mc -> Inv.freeSlots(mc.player) == 0 && Inv.count(mc.player, Items.BUCKET) == 2),
			"應先同步滿背包與成疊空桶");
		String text = untilDone(k, k.ai.call(k.ctx, "till_and_plant",
			args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to), "seed", "wheat_seeds")), 30);
		check(text.contains("dry_why=no_bucket_space") && text.contains("planted=3/3"), "滿背包仍應照常種田：" + text);
		check(k.server.computeOnServer(s -> s.overworld().getFluidState(source).isSource()
			&& Inv.count(k.me(s), Items.BUCKET) == 2), "水源和成疊空桶都應保留：" + text);
	}

	/**
	 * plant 甘蔗：旁邊有水的沙子種得下去並記成自己的，沒水的沙子和石頭地板各自回報原因、不會種。
	 * 簡化：水源只有一格，嵌在石頭地板裡。
	 */
	private void plantSugarCaneNeedsWater(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos wet = c.offset(-1, -1, -3), dry = c.offset(2, -1, -3);
		k.setBlock(wet, Blocks.SAND.defaultBlockState());
		k.setBlock(wet.west(), Blocks.WATER.defaultBlockState());
		k.setBlock(dry, Blocks.SAND.defaultBlockState());
		k.give("minecraft:sugar_cane", 4);
		String text = untilDone(k, k.ai.call(k.ctx, "plant",
			args("from", blockagent.game.Fmt.pos(wet), "to", blockagent.game.Fmt.pos(dry), "item", "sugar_cane")), 30);
		check(text.contains("plant=1") && text.contains("no_water=" + blockagent.game.Fmt.pos(dry.above()))
			&& text.contains("wrong_ground=") && text.contains("planted=1/1"), "只有靠水的沙子種甘蔗，其他回報原因：" + text);
		check(k.waitUntil(20, mc -> mc.level.getBlockState(wet.above()).is(Blocks.SUGAR_CANE) && k.agent().guard.isOwned(wet.above())),
			"甘蔗應種下並記成自己的：" + text);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(dry.above()).isAir()), "沒水的沙子上不該有甘蔗");
		System.out.println("[ok] plant 甘蔗只種在靠水的沙子上，其他格子回報原因");
	}

	/**
	 * plant 深色橡木：整組 2x2 種下；另一組有一格是石頭，整組不種並回報原因。
	 */
	private void plantDarkOakTwoByTwo(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos from = c.offset(-1, -1, 2), to = c.offset(0, -1, 5);
		for (BlockPos p : BlockPos.betweenClosed(from, to)) k.setBlock(p.immutable(), Blocks.DIRT.defaultBlockState());
		k.setBlock(to, Blocks.STONE.defaultBlockState());
		k.give("minecraft:dark_oak_sapling", 8);
		String text = untilDone(k, k.ai.call(k.ctx, "plant",
			args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to), "item", "dark_oak_sapling")), 60);
		check(text.contains("plant=4") && text.contains("incomplete_2x2=") && text.contains("wrong_ground=" + blockagent.game.Fmt.pos(to.above()))
			&& text.contains("planted=4/4"), "應種滿第一組 2x2、略過缺一格的第二組：" + text);
		check(k.server.computeOnServer(s -> {
			for (BlockPos p : BlockPos.betweenClosed(from.above(), from.offset(1, 1, 1))) {
				if (!s.overworld().getBlockState(p).is(Blocks.DARK_OAK_SAPLING)) return false;
			}
			for (BlockPos p : BlockPos.betweenClosed(from.offset(0, 1, 2), to.above())) {
				if (!s.overworld().getBlockState(p).isAir()) return false;
			}
			return true;
		}), "第一組 4 格都是深色橡木樹苗、第二組全空：" + text);
		System.out.println("[ok] plant 深色橡木整組 2x2，缺格的組整組略過");
	}

	/** 四格內已有三株同種樹苗，重試只用背包最後一株補齊缺格。 */
	private void plantRepairsTwoByTwo(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos from = c.offset(-1, -1, 2), to = from.offset(1, 0, 1);
		for (BlockPos p : BlockPos.betweenClosed(from, to)) {
			k.setBlock(p.immutable(), Blocks.DIRT.defaultBlockState());
			k.setBlock(p.above(), (p.equals(to) ? Blocks.AIR : Blocks.DARK_OAK_SAPLING).defaultBlockState());
		}
		k.give("minecraft:dark_oak_sapling", 1);
		String result = untilDone(k, k.ai.call(k.ctx, "plant",
			args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to), "item", "dark_oak_sapling")), 30);
		check(result.contains("plant=1") && result.contains("planted=1/1"), "重試時應只補一格：" + result);
		check(k.server.computeOnServer(s -> {
			for (BlockPos p : BlockPos.betweenClosed(from.above(), to.above())) {
				if (!s.overworld().getBlockState(p).is(Blocks.DARK_OAK_SAPLING)) return false;
			}
			return true;
		}), "伺服器端四格應全為同種樹苗");
	}

	/**
	 * plant 地獄疙瘩：靈魂沙種得下去，泥土回報 wrong_ground；身上不夠時開工前就回缺料。
	 */
	private void plantNetherWartSoil(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos soul = c.offset(2, -1, 1), dirt = c.offset(3, -1, 1);
		k.setBlock(soul, Blocks.SOUL_SAND.defaultBlockState());
		k.setBlock(dirt, Blocks.DIRT.defaultBlockState());
		String area = blockagent.game.Fmt.pos(soul);
		var none = k.ai.call(k.ctx, "plant", args("from", area, "to", blockagent.game.Fmt.pos(dirt), "item", "nether_wart"));
		check(!none.ok() && none.text().contains("MISSING_MATERIALS"), "沒有地獄疙瘩應回缺料：" + none.text());
		k.give("minecraft:nether_wart", 2);
		String text = untilDone(k, k.ai.call(k.ctx, "plant", args("from", area, "to", blockagent.game.Fmt.pos(dirt), "item", "nether_wart")), 30);
		check(text.contains("plant=1") && text.contains("wrong_ground=" + blockagent.game.Fmt.pos(dirt.above())), "只有靈魂沙能種地獄疙瘩：" + text);
		check(k.waitUntil(20, mc -> mc.level.getBlockState(soul.above()).is(Blocks.NETHER_WART)), "地獄疙瘩應種在靈魂沙上：" + text);
		System.out.println("[ok] plant 地獄疙瘩只種在靈魂沙上");
	}

	/**
	 * plant 仙人掌：自己站在要種的沙子上時先讓開再種；搆不到的那塊沙子走過去種。
	 * 簡化：兩塊沙子是指令放的，相隔 10 格，中間的格子不是沙子(開工前就略過)；用 tp 站到第一塊沙子上。
	 */
	private void plantCactusWalksAndStepsAside(TestKit k, BlockPos c) {
		BlockPos here = c.offset(-5, -1, -5), far = here.offset(10, 0, 0);
		k.setBlock(here, Blocks.SAND.defaultBlockState());
		k.setBlock(far, Blocks.SAND.defaultBlockState());
		k.cmd("tp @p " + TestKit.pos(here.above()));
		k.give("minecraft:cactus", 2);
		check(k.waitUntil(40, mc -> mc.player.blockPosition().equals(here.above()) && Inv.count(mc.player, Items.CACTUS) == 2), "要先站到沙子上");
		String text = TestKit.untilDone(k, k.ai.call(k.ctx, "plant",
			args("from", blockagent.game.Fmt.pos(here), "to", blockagent.game.Fmt.pos(far), "item", "cactus")), 40);
		boolean both = k.waitUntil(20, mc -> mc.level.getBlockState(here.above()).is(Blocks.CACTUS) && mc.level.getBlockState(far.above()).is(Blocks.CACTUS));
		k.setBlock(here.above(), Blocks.AIR.defaultBlockState());
		k.setBlock(far.above(), Blocks.AIR.defaultBlockState());
		check(text.contains("task_done:") && both, "腳下和 10 格外的沙子都應種上仙人掌：" + text);
		System.out.println("[ok] plant 仙人掌先讓開腳下那格再種，搆不到的走過去種");
	}

	/**
	 * harvest 甘蔗與竹子：只挖自己種的底格上面那段、留底格再長，掉落物撿回來；指令放的(別人的)甘蔗整株不動。
	 * 簡化：用 plant 種下記成自己的，再用指令直接疊高，不等它長；竹筍上面放竹子時伺服器把竹筍換成竹子，順便驗帳本仍算自己的。
	 */
	private void harvestColumnsKeepBase(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos cane = c.offset(-1, -1, -3), wild = c.offset(-3, -1, -3), bamboo = c.offset(1, -1, -3);
		k.setBlock(cane, Blocks.SAND.defaultBlockState());
		k.setBlock(wild, Blocks.SAND.defaultBlockState());
		k.setBlock(cane.west(), Blocks.WATER.defaultBlockState()); // 兩邊的沙子共用這格水
		k.setBlock(bamboo, Blocks.DIRT.defaultBlockState());
		k.give("minecraft:sugar_cane", 1);
		k.give("minecraft:bamboo", 1);
		String at = blockagent.game.Fmt.pos(cane);
		untilDone(k, k.ai.call(k.ctx, "plant", args("from", at, "to", at, "item", "sugar_cane")), 30);
		at = blockagent.game.Fmt.pos(bamboo);
		untilDone(k, k.ai.call(k.ctx, "plant", args("from", at, "to", at, "item", "bamboo")), 30);
		for (int dy = 1; dy <= 3; dy++) {
			k.setBlock(wild.above(dy), Blocks.SUGAR_CANE.defaultBlockState());
			if (dy > 1) {
				k.setBlock(cane.above(dy), Blocks.SUGAR_CANE.defaultBlockState());
				k.setBlock(bamboo.above(dy), Blocks.BAMBOO.defaultBlockState());
			}
		}
		check(k.waitUntil(40, mc -> mc.level.getBlockState(bamboo.above()).is(Blocks.BAMBOO) && k.agent().guard.isOwned(bamboo.above())
			&& k.agent().guard.isOwned(cane.above())), "自己種的甘蔗與長成竹子的竹筍都應該記成自己的");
		int canes = held(k, Items.SUGAR_CANE), stalks = held(k, Items.BAMBOO);
		String text = untilDone(k, k.ai.call(k.ctx, "harvest",
			args("from", blockagent.game.Fmt.pos(wild.above()), "to", blockagent.game.Fmt.pos(bamboo.above()))), 60);
		check(text.contains("ripe=2") && text.contains("others=1") && text.contains("crops=bamboo:1,sugar_cane:1"),
			"應收自己的甘蔗與竹子、回報別人的甘蔗：" + text);
		check(k.server.computeOnServer(s -> {
			var w = s.overworld();
			for (int dy = 2; dy <= 3; dy++) {
				if (!w.getBlockState(cane.above(dy)).isAir() || !w.getBlockState(bamboo.above(dy)).isAir()) return false;
			}
			for (int dy = 1; dy <= 3; dy++) if (!w.getBlockState(wild.above(dy)).is(Blocks.SUGAR_CANE)) return false;
			return w.getBlockState(cane.above()).is(Blocks.SUGAR_CANE) && w.getBlockState(bamboo.above()).is(Blocks.BAMBOO);
		}), "自己的只剩底格、別人的整株不動：" + text);
		check(k.waitUntil(1, _ -> k.agent().guard.isOwned(cane.above()) && k.agent().guard.isOwned(bamboo.above())), "留下的底格仍是自己的");
		check(held(k, Items.SUGAR_CANE) > canes && held(k, Items.BAMBOO) > stalks, "掉落的甘蔗與竹子應撿回來：" + text);
		System.out.println("[ok] harvest 甘蔗與竹子留底格，別人的不動");
	}

	/**
	 * harvest 甜莓叢與地獄疙瘩：甜莓右鍵採收留植株，地獄疙瘩成熟才挖並用撿回來的疙瘩補種。
	 * 簡化：用 plant 種下記成自己的，再用指令直接設成熟，不等它長。
	 */
	private void harvestBerriesAndWart(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos grass = c.offset(-1, -1, 3), soul = c.offset(1, -1, 3), bush = grass.above(), wart = soul.above();
		k.setBlock(grass, Blocks.GRASS_BLOCK.defaultBlockState());
		k.setBlock(soul, Blocks.SOUL_SAND.defaultBlockState());
		k.give("minecraft:sweet_berries", 1);
		k.give("minecraft:nether_wart", 1);
		String at = blockagent.game.Fmt.pos(grass);
		untilDone(k, k.ai.call(k.ctx, "plant", args("from", at, "to", at, "item", "sweet_berries")), 30);
		at = blockagent.game.Fmt.pos(soul);
		untilDone(k, k.ai.call(k.ctx, "plant", args("from", at, "to", at, "item", "nether_wart")), 30);
		check(k.waitUntil(20, mc -> k.agent().guard.isOwned(bush) && k.agent().guard.isOwned(wart)), "甜莓叢與地獄疙瘩應記成自己的");
		k.setBlock(bush, Blocks.SWEET_BERRY_BUSH.defaultBlockState().setValue(net.minecraft.world.level.block.SweetBerryBushBlock.AGE,
			net.minecraft.world.level.block.SweetBerryBushBlock.MAX_AGE));
		k.setBlock(wart, Blocks.NETHER_WART.defaultBlockState().setValue(net.minecraft.world.level.block.NetherWartBlock.AGE,
			net.minecraft.world.level.block.NetherWartBlock.MAX_AGE));
		k.ctx.waitTicks(5);
		String text = untilDone(k, k.ai.call(k.ctx, "harvest",
			args("from", blockagent.game.Fmt.pos(bush), "to", blockagent.game.Fmt.pos(wart))), 60);
		check(text.contains("crops=nether_wart:1,sweet_berry_bush:1") && text.contains("replanted=1"), "應採甜莓、收並補種地獄疙瘩：" + text);
		check(k.server.computeOnServer(s -> {
			BlockState b = s.overworld().getBlockState(bush), w = s.overworld().getBlockState(wart);
			return b.is(Blocks.SWEET_BERRY_BUSH) && b.getValue(net.minecraft.world.level.block.SweetBerryBushBlock.AGE) == blockagent.core.world.CropTable.ofBlock("sweet_berry_bush").pickedAge()
				&& w.is(Blocks.NETHER_WART) && w.getValue(net.minecraft.world.level.block.NetherWartBlock.AGE) == 0;
		}), "甜莓叢應留著、地獄疙瘩應補種回去：" + text);
		check(k.waitUntil(20, mc -> k.agent().guard.isOwned(bush) && k.agent().guard.isOwned(wart)), "甜莓叢與補種的地獄疙瘩仍是自己的");
		check(held(k, Items.SWEET_BERRIES) > 0, "採下的甜莓應撿回來：" + text);
		System.out.println("[ok] harvest 甜莓留植株、地獄疙瘩補種");
	}

	/**
	 * till_and_plant 做到一半被接手、人被帶走：交還後走回來，鋤好的不重鋤、種下的不重種，其餘照常做完。
	 * 簡化：三格泥土、沒有水(整片回報缺水)；第一格上面放一叢草；接手用暫停任務、傳送到 5 格外來模擬。
	 */
	private void tillResumesAfterTakeover(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos first = c.offset(-1, -1, 3), last = c.offset(1, -1, 3);
		k.cmd("fill " + TestKit.pos(first) + " " + TestKit.pos(last) + " minecraft:dirt");
		k.cmd("setblock " + TestKit.pos(first.above()) + " minecraft:short_grass");
		k.give("minecraft:stone_hoe", 1);
		k.give("minecraft:wheat_seeds", 3);
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();

		var till = k.ai.call(k.ctx, "till_and_plant",
			args("from", blockagent.game.Fmt.pos(first), "to", blockagent.game.Fmt.pos(last), "seed", "wheat_seeds", "wait_sec", 0));
		check(till.ok(), "till_and_plant 沒能開始：" + till.text());
		// 等伺服器真的鋤了第一格才接手(只看客戶端的預測就把人傳走，伺服器會因為太遠而退回那一下)
		boolean tilled = false;
		for (int i = 0; i < 200 && !tilled; i++) {
			tilled = k.server.computeOnServer(sv -> {
				for (BlockPos p : BlockPos.betweenClosed(first, last)) {
					if (sv.overworld().getBlockState(p).is(Blocks.FARMLAND)) return true;
				}
				return false;
			});
			if (!tilled) k.ctx.waitTick();
		}
		check(tilled && k.ctx.computeOnClient(mc -> k.agent().tasks.suspend()), "應該在第一格鋤好之後被接手");
		k.cmd("tp @p " + TestKit.pos(c.offset(0, 0, -5)));
		k.ctx.waitTicks(10);
		k.ctx.runOnClient(mc -> k.agent().tasks.resume());
		String result = TestKit.untilEnds(k, till.text(), 40);
		k.cmd("tp @p " + TestKit.pos(c));
		check(result.contains("task_done: task=till_and_plant") && result.contains("planted=3/3") && result.contains("cleared=1")
			&& !result.contains("skipped="), "交還後應該三格都鋤好種好：" + result);
		check(k.server.computeOnServer(sv -> {
			for (BlockPos p : BlockPos.betweenClosed(first, last)) {
				if (!sv.overworld().getBlockState(p).is(Blocks.FARMLAND) || !sv.overworld().getBlockState(p.above()).is(Blocks.WHEAT)) return false;
			}
			return true;
		}), "三格都應該是耕地、上面種著小麥：" + result);
		k.cmd("fill " + TestKit.pos(first.above()) + " " + TestKit.pos(last.above()) + " minecraft:air");
		System.out.println("[ok] till_and_plant 做到一半被接手帶走，交還後走回來做完");
	}

	/**
	 * harvest 收到一半被接手、人被帶走：交還後走回來，已經收下去的那株接著撿和補種，其餘的照常收，數量不重複也不漏。
	 * 簡化：地獄疙瘩用 plant 種下記成自己的，再用指令直接設成熟；接手用暫停任務、傳送到 8 格外來模擬。
	 */
	private void harvestResumesAfterTakeover(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos first = c.offset(-1, 0, 3), last = c.offset(1, 0, 3);
		k.cmd("fill " + TestKit.pos(first.below()) + " " + TestKit.pos(last.below()) + " minecraft:soul_sand");
		k.give("minecraft:nether_wart", 3);
		untilDone(k, k.ai.call(k.ctx, "plant",
			args("from", blockagent.game.Fmt.pos(first.below()), "to", blockagent.game.Fmt.pos(last.below()), "item", "nether_wart")), 30);
		check(k.waitUntil(20, mc -> k.agent().guard.isOwned(first) && k.agent().guard.isOwned(last)), "地獄疙瘩應記成自己的");
		k.cmd("fill " + TestKit.pos(first) + " " + TestKit.pos(last) + " minecraft:nether_wart[age=3]");
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();

		var harvest = k.ai.call(k.ctx, "harvest", args("from", blockagent.game.Fmt.pos(first), "to", blockagent.game.Fmt.pos(last), "wait_sec", 0));
		check(harvest.ok(), "harvest 沒能開始：" + harvest.text());
		// 等伺服器真的收下第一株才接手(只看客戶端的預測就把人傳走，伺服器會因為太遠而退回那一下)
		boolean taken = false;
		for (int i = 0; i < 200 && !taken; i++) {
			taken = k.server.computeOnServer(sv -> {
				for (BlockPos p : BlockPos.betweenClosed(first, last)) {
					if (sv.overworld().getBlockState(p).isAir()) return true;
				}
				return false;
			});
			if (!taken) k.ctx.waitTick();
		}
		check(taken && k.ctx.computeOnClient(mc -> k.agent().tasks.suspend()), "應該在第一株收下去之後被接手");
		k.cmd("tp @p " + TestKit.pos(c.offset(0, 0, -5)));
		k.ctx.waitTicks(10);
		k.ctx.runOnClient(mc -> k.agent().tasks.resume());
		String result = TestKit.untilEnds(k, harvest.text(), 40);
		k.cmd("tp @p " + TestKit.pos(c));
		check(result.contains("task_done: task=harvest") && result.contains("crops=nether_wart:3") && result.contains("replanted=3")
			&& !result.contains("skipped="), "交還後應該收完 3 株並全部補種：" + result);
		String cells = k.server.computeOnServer(s -> {
			StringBuilder sb = new StringBuilder();
			for (BlockPos p : BlockPos.betweenClosed(first, last)) sb.append(' ').append(p.toShortString()).append('=').append(s.overworld().getBlockState(p));
			return sb.toString();
		});
		check(k.server.computeOnServer(s -> {
			for (BlockPos p : BlockPos.betweenClosed(first, last)) {
				BlockState st = s.overworld().getBlockState(p);
				// 補種的是 age 0，但原版隨機刻在檢查前可能已經讓它長了一級；還沒長到成熟就是補種過的
				if (!st.is(Blocks.NETHER_WART)
					|| st.getValue(net.minecraft.world.level.block.NetherWartBlock.AGE) >= net.minecraft.world.level.block.NetherWartBlock.MAX_AGE) return false;
			}
			return true;
		}), "三格都應該補種回去：" + cells + "\n" + result);
		check(held(k, Items.NETHER_WART) > 0, "收下的地獄疙瘩應該撿回來：" + result);
		// 原版 26.3 loot_table/blocks/nether_wart，成熟未附魔每株 2–4 個，各補種 1 個。
		int stored = k.server.computeOnServer(s -> Inv.count(k.me(s), Items.NETHER_WART));
		check(stored >= 3 && stored <= 9 && held(k, Items.NETHER_WART) == stored,
			"收三株再補種後應兩端都留下 3–9 個，伺服器=" + stored);
		System.out.println("[data] replanted=3 stored=" + stored);
		k.cmd("fill " + TestKit.pos(first.below()) + " " + TestKit.pos(last) + " minecraft:air");
		System.out.println("[ok] harvest 收到一半被接手帶走，交還後走回來收完並補種");
	}

	/**
	 * harvest 仙人掌：只挖底格上面那段、留底格，站在旁邊撿東西不會被刺傷。
	 * 簡化：用 plant 種下記成自己的，再用指令疊高；掉落物落在底格上可能被原版刺毀，所以不驗撿回幾個。
	 */
	private void harvestCactusKeepsBase(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos sand = c.offset(0, -1, -3), base = sand.above();
		k.setBlock(sand, Blocks.SAND.defaultBlockState());
		k.give("minecraft:cactus", 1);
		String at = blockagent.game.Fmt.pos(sand);
		untilDone(k, k.ai.call(k.ctx, "plant", args("from", at, "to", at, "item", "cactus")), 30);
		for (int dy = 1; dy <= 2; dy++) k.setBlock(base.above(dy), Blocks.CACTUS.defaultBlockState());
		check(k.waitUntil(20, _ -> k.agent().guard.isOwned(base)), "仙人掌應記成自己的");
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		String text = untilDone(k, k.ai.call(k.ctx, "harvest", args("from", blockagent.game.Fmt.pos(base), "to", blockagent.game.Fmt.pos(base))), 60);
		check(text.contains("crops=cactus:1"), "應收自己的仙人掌：" + text);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(base).is(Blocks.CACTUS)
			&& s.overworld().getBlockState(base.above()).isAir() && s.overworld().getBlockState(base.above(2)).isAir()), "仙人掌只剩底格：" + text);
		check(k.ctx.computeOnClient(mc -> mc.player.getHealth()) >= hp, "撿仙人掌時不該被刺傷：" + text);
		System.out.println("[ok] harvest 仙人掌留底格、沒被刺傷");
	}

	/**
	 * 柵欄圍起來的 5x5 田：從門外斜對角開工，till_and_plant 與 harvest 都從柵欄門進去、做完出來，整片種好、收完，
	 * 門都關上、自己在田外。簡化：柵欄與門是指令放的；沒帶水桶(田照常種、回報缺水)；小麥用指令直接催熟，不等它長。
	 */
	private void farmFencedFieldThroughGate(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		BlockPos gate = c.offset(4, 0, 0), from = c.offset(5, 0, -2), to = c.offset(9, 0, 2);
		k.cmd("fill " + TestKit.pos(from.below()) + " " + TestKit.pos(to.below()) + " minecraft:dirt");
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, -4)));
		k.give("minecraft:stone_hoe", 1);
		k.give("minecraft:wheat_seeds", 32);
		k.ctx.waitTicks(10);
		java.util.function.Supplier<Boolean> gateShut = () -> k.server.computeOnServer(s ->
			!s.overworld().getBlockState(gate).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN));
		String text = untilDone(k, k.ai.call(k.ctx, "till_and_plant", args("from", blockagent.game.Fmt.pos(from.below()),
			"to", blockagent.game.Fmt.pos(to.below()), "seed", "wheat_seeds")), 150);
		// 沒鋤成的格子在伺服器上的地面與上方(鋤地要泥土、上方是空氣)：對照動作紀錄的 till_rejected 與 log 的 [server-skip] 看兩端哪裡不同
		String unTilled = k.server.computeOnServer(s -> {
			StringBuilder out = new StringBuilder();
			for (BlockPos p : BlockPos.betweenClosed(from.below(), to.below())) {
				var lvl = s.overworld();
				if (lvl.getBlockState(p).is(Blocks.FARMLAND)) continue;
				out.append(blockagent.game.Fmt.pos(p)).append(' ').append(lvl.getBlockState(p).getBlock().getDescriptionId())
					.append('/').append(lvl.getBlockState(p.above()).getBlock().getDescriptionId()).append("; ");
			}
			return out.toString();
		});
		check(text.contains("gate=" + blockagent.game.Fmt.pos(gate)) && text.contains("task_done: task=till_and_plant") && !text.contains("skipped="),
			"應從柵欄門進出並整片種完(伺服器上沒鋤成的格子：" + (unTilled.isEmpty() ? "none" : unTilled) + ")：" + text);
		int wheat = k.server.computeOnServer(s -> {
			int n = 0;
			for (BlockPos p : BlockPos.betweenClosed(from, to)) if (s.overworld().getBlockState(p).is(Blocks.WHEAT)) n++;
			return n;
		});
		check(wheat == 25, "田裡 25 格都應種下小麥，實際 " + wheat + " 格：" + text);
		check(gateShut.get() && !text.contains("gate_open"), "種完柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> !inFivePen(mc.player, c)), "種完自己應在田外：" + text);
		k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(to) + " minecraft:wheat[age=7] replace minecraft:wheat");
		k.ctx.waitTicks(10);
		int before = held(k, Items.WHEAT);
		text = untilDone(k, k.ai.call(k.ctx, "harvest", args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to))), 150);
		// 沒種回去的格子在伺服器上的地面與上方：對照動作紀錄的 replant_failed 與 log 的 [server-skip]
		String unReplanted = k.server.computeOnServer(s -> {
			StringBuilder out = new StringBuilder();
			for (BlockPos p : BlockPos.betweenClosed(from, to)) {
				var lvl = s.overworld();
				if (lvl.getBlockState(p).is(Blocks.WHEAT)) continue;
				out.append(blockagent.game.Fmt.pos(p)).append(' ').append(lvl.getBlockState(p.below()).getBlock().getDescriptionId())
					.append('/').append(lvl.getBlockState(p).getBlock().getDescriptionId()).append("; ");
			}
			return out.toString();
		});
		check(text.contains("crops=wheat:25") && text.contains("replanted=25") && !text.contains("gate_open"),
			"應收完並補種 25 株小麥(伺服器上沒種回去的格子：" + (unReplanted.isEmpty() ? "none" : unReplanted) + ")：" + text);
		check(held(k, Items.WHEAT) >= before + 25, "每株至少掉 1 個小麥，應都撿到：" + text);
		check(gateShut.get(), "收完柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> !inFivePen(mc.player, c)), "收完自己應在田外：" + text);
		System.out.println("[ok] 柵欄圍起來的田從柵欄門進出種田與收成");
	}
}
