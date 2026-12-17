package blockagent.testkit;

import blockagent.core.StuckPolicy;
import blockagent.core.world.TunnelPlanner;
import blockagent.game.scan.BurnEdges;
import blockagent.game.Inv;
import blockagent.game.tasks.Task;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.FluidTags;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FarmlandBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.fmtD;
import static blockagent.testkit.TestKit.gotoArgs;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.since;
import static blockagent.testkit.TestKit.untilDone;

/**
 * 工作類工具：goto、mine、follow、clear_area、build_blueprint、build_wall、place_block、種田收成、dig_tunnel，以及挑工具；
 * 戰鬥場地裡 goto 繞開怪、目的地被怪圍住、繞開碰到才傷人的方塊、路上新出現的岩漿。
 */
@SuppressWarnings("UnstableApiUsage")
public class TaskGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		TestKit.Suite suite = new TestKit.Suite(ctx, "TaskGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 18);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 18))) {
			arena.test("clear_thin_snow", this::clearThinSnow);
			arena.test("blueprint_over_snow", this::blueprintOverSnow);
			arena.test("blueprint_places_door", this::blueprintPlacesDoor);
			arena.test("blueprint_pitched_roof_high_cleanup", this::blueprintPitchedRoofHighCleanup);
			arena.test("blueprint_high_fail_fast_and_resume_cleanup", this::blueprintHighFailFastAndResumeCleanup);
			arena.test("mine_brings_tool_to_hotbar", this::mineBringsToolToHotbar);
			arena.test("mine_resumes_after_takeover", this::mineResumesAfterTakeover);
			arena.test("place_facing", this::placeFacing);
			arena.test("place_half_sneak", this::testPlaceHalfSneakAndGuard);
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
			arena.test("light_area_skips_others_build", this::lightAreaSkipsOthersBuild);
			arena.test("herd_sheep_through_gate", this::herdSheepThroughGate);
			arena.test("herd_waits_for_stragglers", this::herdWaitsForStragglers);
			arena.test("herd_lead_into_pen", this::herdLeadIntoPen);
			arena.test("herd_lead_tie_skips_pet", this::herdLeadTieSkipsPet);
			arena.test("livestock_shear_5x5", this::livestockShearFiveByFive);
			arena.test("livestock_cull_keeps_breeders", this::livestockCullKeepsBreeders);
			arena.test("livestock_breed_5x5", this::livestockBreedFiveByFive);
			arena.test("livestock_enter_cow_in_lane", this::livestockEnterCowInLane);
			arena.test("livestock_breed_precheck", this::livestockBreedPrecheck);
			arena.test("livestock_no_gate", this::livestockNoGate);
			arena.test("livestock_l_shaped_pen", this::livestockLShapedPen);
			arena.test("redirect_penned_to_livestock", this::redirectPennedToLivestock);
			arena.test("shear_collects_wool", this::shearCollectsWool);
			arena.test("mount_and_dismount_boat", this::mountAndDismountBoat);
			arena.test("mine_log_without_axe", this::mineLogWithoutAxe);
			arena.test("build_wall_refill_hotbar", this::buildWallFromMainInventory);
			arena.test("build_wall_clears_natural_terrain", this::buildWallClearsNaturalTerrain);
			arena.test("tool_match_break", this::toolMatchBreak);
			arena.test("tool_match_mine", this::toolMatchMine);
			arena.test("precious_tool_protection", this::preciousToolProtection);
			arena.test("goto_breaks_wall_with_tool", this::gotoBreaksWallWithTool);
			arena.test("goto_brings_scaffold_to_hotbar", this::gotoBringsScaffoldToHotbar);
			arena.test("scaffold_keeps_inventory_input", (k, _) -> scaffoldKeepsInventoryInput(k));
			arena.test("goto_past_lava", this::gotoPastLava);
			arena.test("goto_around_lava_column", this::gotoAroundLavaColumn);
			arena.test("goto_keeps_fall_limit", this::gotoKeepsFallLimit);
			arena.test("goto_continues_after_takeover", this::gotoContinuesAfterTakeover);
			arena.test("goto_arrives_on_dirt_path", this::gotoArrivesOnDirtPath);
			arena.test("goto_from_floating_on_deep_water", this::gotoFromFloatingOnDeepWater);
			arena.test("follow_unreachable_floor", this::followUnreachableFloor);
			arena.test("dig_tunnel_guards", this::digTunnelGuards);
			arena.test("dig_tunnel_flat", this::digTunnelFlat);
			arena.test("fish_reachable_shore", this::fishReachableShore);
			arena.test("tunnel_missed_torch", this::tunnelMissedTorch);
			arena.test("dig_tunnel_stairs", this::digTunnelStairs);
			arena.test("dig_tunnel_refill_and_takeover", this::digTunnelRefillAndTakeover);
			arena.test("dig_tunnel_gravel_after_planning", this::digTunnelGravelAfterPlanning);
			arena.test("goto_out_of_water", this::outdoorWaterGoto);
			arena.test("goto_trapped_in_water", this::gotoTrappedInWater);
			arena.test("goto_water_flow_approach", this::gotoWaterFlowApproach);
			arena.test("unstuck_trapped_in_water", this::unstuckTrappedInWater);
			arena.test("goto_ladder_and_vine", this::gotoLadderAndVine);
			arena.test("goto_door_pressure_plate", this::gotoDoorWithPressurePlates);
			arena.test("goto_closes_gate_behind", this::gotoClosesGateBehind);
			arena.test("goto_closes_gate_at_short_goal", this::gotoClosesGateAtShortGoal);
			arena.test("goto_iron_door_switches", this::gotoIronDoorWithSwitches);
			arena.test("mine_tall_dense_tree", this::mineTallDenseTreeAndLeafDrops);
			arena.test("mine_search_explores_surface", this::mineSearchExploresSurface);
			arena.test("build_wall_large", this::buildWallLarge);
			arena.test("build_resumes_after_takeover", this::buildResumesAfterTakeover);
			arena.test("build_spares_blocks_where_scaffold_stood", this::buildSparesBlocksWhereScaffoldStood);
			arena.test("build_wall_missing_materials", this::buildWallMissingMaterials);
			arena.test("blueprint_update_and_demolish", this::blueprintUpdateAndDemolish);
			arena.test("build_house_small", this::buildHouseSmall);
			arena.test("herd_resumes_after_takeover", this::herdResumesAfterTakeover);
			arena.test("livestock_resumes_after_takeover", this::livestockResumesAfterTakeover);
		}
		// 戰鬥場地(耗時，-PtestOnly 列了這個類別、給了 -PtestCase 或 -PcombatTest=true 才跑)
		try (var arena = suite.optInFightArena()) {
			arena.test("route", (k, c) -> routeHomeAvoidsGroup(k, c));
			arena.test("surrounded", (k, c) -> surroundedDestinationIsReported(k, c));
			arena.test("contact_path", (k, c) -> pathAroundContactBlocks(k, c));
			arena.test("goto_new_fire_edge", (k, c) -> walkPastNewBurnEdge(k, c, false));
			arena.test("goto_fire_edge_outside_scan", (k, c) -> walkPastNewBurnEdge(k, c, true));
		}
		suite.finish();
	}

	/**
	 * clear_area 清一層薄雪(snow[layers=1])：射線要打得到。
	 * 簡化：只有兩格薄雪，鋪在指令放的石頭上，就在身邊。
	 */
	private void clearThinSnow(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(5);
		// 驗證一層薄雪(snow[layers=1])：clear_area 射線要打得到、build_blueprint 要能覆蓋成功
		var base = k.myPos();
		int bx = base.getX(), by = base.getY(), bz = base.getZ();
		k.cmd("fill " + (bx - 2) + " " + (by - 1) + " " + (bz + 2) + " " + (bx - 1) + " " + (by - 1) + " " + (bz + 3) + " minecraft:stone");
		k.cmd("fill " + (bx - 2) + " " + by + " " + (bz + 2) + " " + (bx - 1) + " " + (by + 1) + " " + (bz + 3) + " minecraft:air");
		k.cmd("setblock " + (bx - 2) + " " + by + " " + (bz + 2) + " minecraft:snow[layers=1]");
		k.cmd("setblock " + (bx - 1) + " " + by + " " + (bz + 2) + " minecraft:snow[layers=1]");
		k.ctx.waitTicks(5);
		var cleared = k.ai.call(k.ctx, "clear_area", McpTestClient.args(
			"block", "snow",
			"from", (bx - 2) + "," + by + "," + (bz + 2),
			"to", (bx - 1) + "," + by + "," + (bz + 2),
			"wait_sec", 30));
		check(cleared.ok() && cleared.text().contains("cleared=2") && cleared.text().contains("unreachable=0"),
			"clear_area 應該清掉兩格一層雪：" + cleared.text());

	}

	/**
	 * build_blueprint 蓋在一層薄雪上：先清掉雪再放。
	 * 簡化：藍圖只有兩格圓石，底下的雪也只有兩格。
	 */
	private void blueprintOverSnow(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(5);
		// 驗證一層薄雪(snow[layers=1])：clear_area 射線要打得到、build_blueprint 要能覆蓋成功
		var base = k.myPos();
		int bx = base.getX(), by = base.getY(), bz = base.getZ();
		k.cmd("fill " + (bx - 2) + " " + (by - 1) + " " + (bz + 2) + " " + (bx - 1) + " " + (by - 1) + " " + (bz + 3) + " minecraft:stone");
		k.cmd("fill " + (bx - 2) + " " + by + " " + (bz + 2) + " " + (bx - 1) + " " + (by + 1) + " " + (bz + 3) + " minecraft:air");
		k.cmd("setblock " + (bx - 2) + " " + by + " " + (bz + 3) + " minecraft:snow[layers=1]");
		k.cmd("setblock " + (bx - 1) + " " + by + " " + (bz + 3) + " minecraft:snow[layers=1]");
		k.cmd("give @p minecraft:cobblestone 8");
		k.ctx.waitTicks(5);
		var parts = new com.google.gson.JsonArray();
		var part = new com.google.gson.JsonObject();
		part.addProperty("from", "0,0,0");
		part.addProperty("to", "1,0,0");
		part.addProperty("block", "cobblestone");
		parts.add(part);
		var bpArgs = McpTestClient.args("action", "create", "name", "雪地矮牆",
			"origin", (bx - 2) + "," + by + "," + (bz + 3), "wait_sec", 30);
		bpArgs.add("parts", parts);
		var built = k.ai.call(k.ctx, "build_blueprint", bpArgs);
		check(built.ok() && built.text().contains("result=built"),
			"build_blueprint 應該清掉一層雪並完成放置：" + built.text());

	}

	/** 藍圖的門：兩邊的門柱蓋完之後走到門的內側、面向門口裝上，朝向要跟設計一樣。 */
	private void blueprintPlacesDoor(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(5);
		var base = k.myPos();
		int bx = base.getX(), by = base.getY(), bz = base.getZ();
		k.cmd("fill " + (bx - 2) + " " + (by - 1) + " " + (bz + 1) + " " + (bx + 2) + " " + (by - 1) + " " + (bz + 5) + " minecraft:stone");
		k.cmd("fill " + (bx - 2) + " " + by + " " + (bz + 1) + " " + (bx + 2) + " " + (by + 2) + " " + (bz + 5) + " minecraft:air");
		k.cmd("give @p minecraft:cobblestone 8");
		k.cmd("give @p minecraft:oak_door 1");
		k.ctx.waitTicks(5);
		var parts = new com.google.gson.JsonArray();
		parts.add(bpPart("0,0,0", "0,1,0", "cobblestone"));
		parts.add(bpPart("2,0,0", "2,1,0", "cobblestone"));
		parts.add(bpPart("1,0,0", "1,0,0", "oak_door[facing=south]"));
		var bpArgs = McpTestClient.args("action", "create", "name", "門框",
			"origin", (bx - 1) + "," + by + "," + (bz + 3), "wait_sec", 60);
		bpArgs.add("parts", parts);
		String built = untilDone(k, k.ai.call(k.ctx, "build_blueprint", bpArgs), 90);
		check(built.contains("result=built") && built.contains("doors=1") && !built.contains("doors_failed"),
			"build_blueprint 應該蓋好門柱並裝上門：" + built);
		BlockPos door = new BlockPos(bx, by, bz + 3);
		String lower = k.server.computeOnServer(sv -> sv.overworld().getBlockState(door).toString());
		String upper = k.server.computeOnServer(sv -> sv.overworld().getBlockState(door.above()).toString());
		check(lower.contains("oak_door") && lower.contains("facing=south") && lower.contains("half=lower"), "門的下半要朝南：" + lower);
		check(upper.contains("oak_door") && upper.contains("half=upper"), "門的上半要跟著長出來：" + upper);
	}

	private static com.google.gson.JsonObject bpPart(String from, String to, String block) {
		var part = new com.google.gson.JsonObject();
		part.addProperty("from", from);
		part.addProperty("to", to);
		part.addProperty("block", block);
		return part;
	}

	/**
	 * 生存模式蓋帶懸挑斜屋頂與倒置簷角樓梯的高處藍圖(R87 + R88)：
	 * 屋脊高於地面 5 格且東西北南均有懸挑屋簷，驗證樓梯 facing/half 與半磚 type 完全正確，並於完工後清光所有生存墊腳泥土；
	 * 施工期間門口與屋內(藍圖指定留空的格子)不得出現墊腳的泥土。
	 */
	private void blueprintPitchedRoofHighCleanup(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("clear @p");
		k.give("minecraft:oak_planks", 128);
		k.give("minecraft:oak_stairs", 64);
		k.give("minecraft:oak_slab", 16);
		k.give("minecraft:dirt", 64);
		k.give("minecraft:iron_shovel", 1);
		k.give("minecraft:iron_axe", 1);
		k.ctx.waitTicks(5);

		BlockPos origin = c.offset(-2, 0, 4);
		var parts = new com.google.gson.JsonArray();
		parts.add(bpPart("1,0,1", "3,2,3", "air"));
		parts.add(bpPart("0,0,0", "4,2,0", "oak_planks"));
		parts.add(bpPart("0,0,4", "4,2,4", "oak_planks"));
		parts.add(bpPart("0,0,1", "0,2,3", "oak_planks"));
		parts.add(bpPart("4,0,1", "4,2,3", "oak_planks"));
		parts.add(bpPart("2,0,0", "2,1,0", "air"));
		parts.add(bpPart("1,3,0", "3,3,0", "oak_planks"));
		parts.add(bpPart("2,4,0", "2,4,0", "oak_planks"));
		parts.add(bpPart("1,3,4", "3,3,4", "oak_planks"));
		parts.add(bpPart("2,4,4", "2,4,4", "oak_planks"));
		// 屋簷底部倒置裝飾樓梯 (half=top)
		parts.add(bpPart("1,2,-1", "1,2,-1", "oak_stairs[facing=south,half=top]"));
		parts.add(bpPart("3,2,-1", "3,2,-1", "oak_stairs[facing=south,half=top]"));
		parts.add(bpPart("1,2,5", "1,2,5", "oak_stairs[facing=north,half=top]"));
		parts.add(bpPart("3,2,5", "3,2,5", "oak_stairs[facing=north,half=top]"));
		// 東西兩側雙層斜坡屋頂與前後懸挑 (-1..5)
		parts.add(bpPart("-1,3,-1", "0,3,5", "oak_stairs[facing=east,half=bottom]"));
		parts.add(bpPart("4,3,-1", "5,3,5", "oak_stairs[facing=west,half=bottom]"));
		parts.add(bpPart("1,4,-1", "1,4,5", "oak_stairs[facing=east,half=bottom]"));
		parts.add(bpPart("3,4,-1", "3,4,5", "oak_stairs[facing=west,half=bottom]"));
		parts.add(bpPart("2,5,-1", "2,5,5", "oak_slab[type=bottom]"));

		var bpArgs = McpTestClient.args("action", "create", "name", "斜屋頂木屋",
			"origin", blockagent.game.Fmt.pos(origin).replace(" ", ""), "wait_sec", 0);
		bpArgs.add("parts", parts);
		var started = k.ai.call(k.ctx, "build_blueprint", bpArgs);
		check(started.ok(), "任務啟動失敗：" + started.text());
		// 屋內 3×3×3 與門口兩格是藍圖指定留空的格子
		List<BlockPos> keptEmpty = new java.util.ArrayList<>();
		for (BlockPos p : BlockPos.betweenClosed(origin.offset(1, 0, 1), origin.offset(3, 2, 3))) keptEmpty.add(p.immutable());
		keptEmpty.add(origin.offset(2, 0, 0));
		keptEmpty.add(origin.offset(2, 1, 0));
		BlockPos[] scaffoldIn = {null};
		k.waitUntil(20 * 180, mc -> {
			if (scaffoldIn[0] == null) {
				for (BlockPos p : keptEmpty) if (mc.level.getBlockState(p).is(Blocks.DIRT)) scaffoldIn[0] = p;
			}
			return !k.agent().tasks.hasActiveTask();
		});
		String res = TestKit.untilEnds(k, started.text(), 10);
		check(scaffoldIn[0] == null, "藍圖留空的格子不該拿來墊腳：" + scaffoldIn[0]);
		check(res.contains("task_done:") && res.contains("result=built") && !res.contains("scaffold_left"),
			"斜屋頂藍圖應全部蓋好且清光生存模式鷹架：" + res);

		String mismatch = k.server.computeOnServer(s -> {
			ServerLevel lvl = s.overworld();
			for (int z = -1; z <= 5; z++) {
				for (int x = -1; x <= 5; x++) {
					if (x <= 0) {
						BlockPos p = origin.offset(x, 3, z);
						BlockState st = lvl.getBlockState(p);
						if (!st.is(Blocks.OAK_STAIRS)
							|| st.getValue(BlockStateProperties.HORIZONTAL_FACING) != Direction.EAST
							|| st.getValue(BlockStateProperties.HALF) != Half.BOTTOM) {
							return "west eave mismatch at " + p + ": " + st;
						}
					}
					if (x >= 4) {
						BlockPos p = origin.offset(x, 3, z);
						BlockState st = lvl.getBlockState(p);
						if (!st.is(Blocks.OAK_STAIRS)
							|| st.getValue(BlockStateProperties.HORIZONTAL_FACING) != Direction.WEST
							|| st.getValue(BlockStateProperties.HALF) != Half.BOTTOM) {
							return "east eave mismatch at " + p + ": " + st;
						}
					}
				}
				BlockPos wUp = origin.offset(1, 4, z);
				BlockState wSt = lvl.getBlockState(wUp);
				if (!wSt.is(Blocks.OAK_STAIRS)
					|| wSt.getValue(BlockStateProperties.HORIZONTAL_FACING) != Direction.EAST
					|| wSt.getValue(BlockStateProperties.HALF) != Half.BOTTOM) {
					return "west upper mismatch at " + wUp + ": " + wSt;
				}
				BlockPos eUp = origin.offset(3, 4, z);
				BlockState eSt = lvl.getBlockState(eUp);
				if (!eSt.is(Blocks.OAK_STAIRS)
					|| eSt.getValue(BlockStateProperties.HORIZONTAL_FACING) != Direction.WEST
					|| eSt.getValue(BlockStateProperties.HALF) != Half.BOTTOM) {
					return "east upper mismatch at " + eUp + ": " + eSt;
				}
				BlockPos ridge = origin.offset(2, 5, z);
				BlockState rSt = lvl.getBlockState(ridge);
				if (!rSt.is(Blocks.OAK_SLAB) || rSt.getValue(SlabBlock.TYPE) != SlabType.BOTTOM) {
					return "ridge slab mismatch at " + ridge + ": " + rSt;
				}
			}
			for (int[] trim : new int[][]{{1, -1, 0}, {3, -1, 0}, {1, 5, 1}, {3, 5, 1}}) {
				BlockPos tp = origin.offset(trim[0], 2, trim[1]);
				BlockState ts = lvl.getBlockState(tp);
				Direction wantDir = trim[2] == 0 ? Direction.SOUTH : Direction.NORTH;
				if (!ts.is(Blocks.OAK_STAIRS)
					|| ts.getValue(BlockStateProperties.HORIZONTAL_FACING) != wantDir
					|| ts.getValue(BlockStateProperties.HALF) != Half.TOP) {
					return "inverted trim mismatch at " + tp + ": " + ts;
				}
			}
			for (BlockPos scan : BlockPos.betweenClosed(origin.offset(-5, 0, -5), origin.offset(9, 7, 9))) {
				if (lvl.getBlockState(scan).is(Blocks.DIRT)) {
					return "leftover scaffold dirt at " + scan;
				}
			}
			return "";
		});
		check(mismatch.isEmpty(), mismatch);
		k.cmd("fill " + TestKit.pos(origin.offset(-2, 0, -2)) + " " + TestKit.pos(origin.offset(6, 7, 6)) + " minecraft:air");
		System.out.println("[ok] 生存模式斜屋頂樓梯、倒置簷角、懸挑半磚與鷹架全清通過");
	}

	/**
	 * 高處無法觸及的藍圖目標(R88)：
	 * (1) 身上沒有墊腳方塊時立刻回報明確阻塞與缺鷹架，不在 0/N 空等 20 秒；
	 * (2) 補齊鷹架施工並在中途 stop 中斷後，續建 action=resume 會一併清光先前記錄的殘留墊腳方塊。
	 */
	private void blueprintHighFailFastAndResumeCleanup(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("clear @p");
		int bx = c.getX(), by = c.getY(), bz = c.getZ();
		k.cmd("fill " + (bx - 2) + " " + by + " " + (bz + 1) + " " + (bx + 6) + " " + (by + 9) + " " + (bz + 6) + " minecraft:air");
		k.cmd("fill " + (bx + 3) + " " + by + " " + (bz + 3) + " " + (bx + 3) + " " + (by + 7) + " " + (bz + 3) + " minecraft:stone");
		k.give("minecraft:oak_stairs", 8);
		k.ctx.waitTicks(5);

		BlockPos origin = new BlockPos(bx + 2, by, bz + 3);
		var parts = new com.google.gson.JsonArray();
		parts.add(bpPart("0,7,-1", "0,7,2", "oak_stairs[facing=south,half=bottom]"));
		var createArgs = McpTestClient.args("action", "create", "name", "高塔屋簷",
			"origin", blockagent.game.Fmt.pos(origin).replace(" ", ""), "wait_sec", 30);
		createArgs.add("parts", parts);

		long startTick = k.agent().tick();
		var startedFail = k.ai.call(k.ctx, "build_blueprint", createArgs);
		var idMatcher = java.util.regex.Pattern.compile("\\bid=([0-9a-f-]+)").matcher(startedFail.text());
		check(idMatcher.find(), "應回傳藍圖 id：" + startedFail.text());
		String blueprintId = idMatcher.group(1);

		String noScaffoldText = TestKit.untilDone(k, startedFail, 15);
		long elapsedTicks = k.agent().tick() - startTick;
		check(noScaffoldText.contains("task_failed:") && noScaffoldText.contains("scaffold"),
			"無墊腳方塊的高處屋簷應明確回報缺鷹架失敗：" + noScaffoldText);
		check(elapsedTicks < StuckPolicy.Category.WORK.ticks(),
			"無墊腳高處目標應快速回報失敗，不該乾等到 20 秒卡住：" + elapsedTicks + " ticks");

		// 補上生存墊腳泥土與鏟子再續建：等至少放下 1 塊墊腳後立即 stop 中斷，驗證 resume 能接手拆光舊鷹架並完工
		k.give("minecraft:dirt", 32);
		k.give("minecraft:iron_shovel", 1);
		k.ctx.waitTicks(5);
		var resumed1 = k.ai.call(k.ctx, "build_blueprint", args("action", "resume", "id", blueprintId, "wait_sec", 2));
		check(resumed1.ok(), "續建應能啟動：" + resumed1.text());
		boolean sawDirt = k.waitUntil(200, mc -> {
			for (BlockPos scan : BlockPos.betweenClosed(origin.offset(-4, 0, -4), origin.offset(4, 7, 4))) {
				if (mc.level.getBlockState(scan).is(Blocks.DIRT)) return true;
			}
			return false;
		});
		check(sawDirt, "續建高處屋簷期間應搭起墊腳泥土");
		k.ai.call(k.ctx, "stop");
		k.ctx.waitTicks(5);

		String finalRes = untilDone(k, k.ai.call(k.ctx, "build_blueprint",
			args("action", "resume", "id", blueprintId, "wait_sec", 30)), 180);
		check(finalRes.contains("task_done:") && finalRes.contains("result=built") && !finalRes.contains("scaffold_left"),
			"中斷後再次續建應蓋完高處樓梯並拆光包含先前遺留的全部鷹架：" + finalRes);

		String serverCheck = k.server.computeOnServer(s -> {
			ServerLevel lvl = s.overworld();
			for (int z = -1; z <= 2; z++) {
				BlockPos p = origin.offset(0, 7, z);
				BlockState st = lvl.getBlockState(p);
				if (!st.is(Blocks.OAK_STAIRS)
					|| st.getValue(BlockStateProperties.HORIZONTAL_FACING) != Direction.SOUTH
					|| st.getValue(BlockStateProperties.HALF) != Half.BOTTOM) {
					return "high stair mismatch at " + p + ": " + st;
				}
			}
			for (BlockPos scan : BlockPos.betweenClosed(origin.offset(-5, 0, -5), origin.offset(5, 8, 5))) {
				if (lvl.getBlockState(scan).is(Blocks.DIRT)) return "leftover dirt scaffold at " + scan;
			}
			return "";
		});
		check(serverCheck.isEmpty(), serverCheck);
		k.cmd("fill " + (bx - 2) + " " + by + " " + (bz + 1) + " " + (bx + 6) + " " + (by + 9) + " " + (bz + 6) + " minecraft:air");
		System.out.println("[ok] 高處屋簷無鷹架快失敗與中斷續建拆光殘留鷹架通過");
	}

	/**
	 * mine 開工時把主背包裡的鐵鎬換上快捷列，不拿快捷列的木鎬挖鐵礦。
	 * 簡化：鐵礦只有兩塊、就在 2 格外；快捷列用泥土塞滿。
	 */
	private void mineBringsToolToHotbar(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(5);
		var base = k.myPos();
		int bx = base.getX(), by = base.getY(), bz = base.getZ();
		// 驗證 mine 開工自動把主背包裡的鐵鎬換上快捷列，不拿快捷列的木鎬挖爆鐵礦
		k.cmd("clear @p");
		k.cmd("item replace entity @p hotbar.0 with minecraft:wooden_pickaxe");
		for (int slot = 1; slot < 9; slot++) {
			k.cmd("item replace entity @p hotbar." + slot + " with minecraft:dirt");
		}
		k.cmd("item replace entity @p inventory.6 with minecraft:iron_pickaxe");
		k.cmd("setblock " + (bx + 2) + " " + by + " " + bz + " minecraft:iron_ore");
		k.cmd("setblock " + (bx + 2) + " " + (by + 1) + " " + bz + " minecraft:iron_ore");
		k.ctx.waitTicks(5);
		var mined = k.ai.call(k.ctx, "mine", McpTestClient.args("block", "iron_ore", "count", 2, "radius", 8, "wait_sec", 30));
		check(mined.ok() && mined.text().contains("task_done: task=mine") && mined.text().contains("mined=2/2"),
			"mine 應該成功挖完 2 塊鐵礦：" + mined.text());
		int rawIron = k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, net.minecraft.world.item.Items.RAW_IRON));
		boolean ironInHotbar = k.ctx.computeOnClient(mc -> {
			for (int i = 0; i < 9; i++) {
				if (mc.player.getInventory().getItem(i).is(net.minecraft.world.item.Items.IRON_PICKAXE)) return true;
			}
			return false;
		});
		int woodDamage = k.ctx.computeOnClient(mc -> {
			for (int i = 0; i < blockagent.game.Inv.MAIN_SIZE; i++) {
				var s = mc.player.getInventory().getItem(i);
				if (s.is(net.minecraft.world.item.Items.WOODEN_PICKAXE)) return s.getDamageValue();
			}
			return -1;
		});
		check(ironInHotbar && rawIron >= 2 && woodDamage == 0,
			"鐵鎬應該已換進快捷列、取得 2 個粗鐵且木鎬無損(inHotbar=" + ironInHotbar + ", rawIron=" + rawIron + ", woodDamage=" + woodDamage + ")");

	}

	/**
	 * place_block 的 facing。樓梯朝視線方向、熔爐背對玩家、原木看點哪一面，規則各不相同，
	 * 以伺服器上的方塊狀態為準驗證；沒有朝向的方塊、放不出那個方向時回 INVALID_ARGUMENT。
	 * 簡化：平地，每個位置都在伸手可及的範圍；支撐用的石頭和工作台用指令放。
	 */
	private void placeFacing(TestKit k, BlockPos c) {
		k.give("minecraft:oak_stairs", 1);
		k.give("minecraft:furnace", 1);
		k.give("minecraft:oak_log", 1);
		k.give("minecraft:hopper", 1);
		BlockPos stairs = c.offset(2, 0, -2), furnace = c.offset(2, 0, 2), log = c.offset(-2, 0, 2), stone = log.west();
		// 漏斗朝西只能點西邊鄰格的東面；那格是工作台時不能點(會打開介面)，只剩地板給得出 down
		BlockPos hopper = c.offset(1, 0, -3), table = hopper.west();
		k.setBlock(table, Blocks.CRAFTING_TABLE.defaultBlockState());
		k.ctx.waitTicks(5);
		var h = k.ai.call(k.ctx, "place_block", args("item", "hopper", "x", hopper.getX(), "y", hopper.getY(), "z", hopper.getZ(), "facing", "west"));
		k.expectError(h, "INVALID_ARGUMENT", "只有工作台能給出的朝向");
		check(h.text().contains("possible=down"), "不該點工作台，應該只剩 down：" + h.text());
		check(k.ctx.computeOnClient(mc -> mc.gui.screen() == null), "不應該打開工作台介面");
		k.setBlock(table, Blocks.AIR.defaultBlockState());

		var r = k.ai.call(k.ctx, "place_block", args("item", "oak_stairs", "x", stairs.getX(), "y", stairs.getY(), "z", stairs.getZ(), "facing", "east"));
		check(r.ok() && r.text().contains("task_done: task=place_block"), "樓梯應該放好：" + r.text());
		r = k.ai.call(k.ctx, "place_block", args("item", "furnace", "x", furnace.getX(), "y", furnace.getY(), "z", furnace.getZ(), "facing", "north"));
		check(r.ok() && r.text().contains("task_done: task=place_block"), "熔爐應該放好：" + r.text());

		// 原木的朝向是軸：只有地板可以貼時放不出 east(x 軸)，要先在旁邊有方塊
		r = k.ai.call(k.ctx, "place_block", args("item", "oak_log", "x", log.getX(), "y", log.getY(), "z", log.getZ(), "facing", "east"));
		k.expectError(r, "INVALID_ARGUMENT", "沒有側面支撐時原木放不出 x 軸");
		check(r.text().contains("possible=axis_y"), "應該列出放得出的朝向：" + r.text());
		k.setBlock(stone, net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
		k.ctx.waitTicks(5);
		r = k.ai.call(k.ctx, "place_block", args("item", "oak_log", "x", log.getX(), "y", log.getY(), "z", log.getZ(), "facing", "east"));
		check(r.ok() && r.text().contains("task_done: task=place_block"), "原木應該放好：" + r.text());

		k.expectError(k.ai.call(k.ctx, "place_block", args("item", "stone", "x", c.getX() + 1, "y", c.getY(), "z", c.getZ() + 3, "facing", "north")),
			"INVALID_ARGUMENT", "沒有朝向的方塊");

		check(k.server.computeOnServer(s -> {
			var lvl = s.overworld();
			var st = lvl.getBlockState(stairs);
			var fu = lvl.getBlockState(furnace);
			var lg = lvl.getBlockState(log);
			return st.is(Blocks.OAK_STAIRS) && st.getValue(net.minecraft.world.level.block.StairBlock.FACING) == Direction.EAST
				&& fu.is(Blocks.FURNACE) && fu.getValue(net.minecraft.world.level.block.FurnaceBlock.FACING) == Direction.NORTH
				&& lg.is(Blocks.OAK_LOG) && lg.getValue(net.minecraft.world.level.block.RotatedPillarBlock.AXIS) == Direction.Axis.X;
		}), "伺服器上的朝向不對");
		System.out.println("[ok] place_block facing：樓梯朝東、熔爐朝北、原木 x 軸，沒有朝向的方塊回 INVALID_ARGUMENT");
		for (BlockPos p : new BlockPos[]{stairs, furnace, log, stone}) k.setBlock(p, Blocks.AIR.defaultBlockState());
	}

	/**
	 * place_block 的 half=top、sneak=true 貼放漏斗/火把、放完放開 keyShift。
	 * 簡化：支撐的石柱、箱子、工作台用指令放在身邊。
	 */
	private void testPlaceHalfSneakAndGuard(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();

		// 無 half 屬性應回 INVALID_ARGUMENT
		var badHalf = k.ai.call(k.ctx, "place_block", args("item", "stone", "x", c.getX() + 2, "y", c.getY(), "z", c.getZ(), "half", "top"));
		k.expectError(badHalf, "INVALID_ARGUMENT", "stone 沒有 half 屬性應回 INVALID_ARGUMENT");

		// 放上半磚與倒置樓梯(旁邊立一根石柱作為側面支撐)
		BlockPos pillar = c.east(2);
		BlockPos slabPos = pillar.north();
		BlockPos stairPos = pillar.south();
		k.setBlock(pillar, Blocks.STONE.defaultBlockState());
		k.give("minecraft:oak_slab", 1);
		k.give("minecraft:oak_stairs", 1);

		var topSlab = k.ai.call(k.ctx, "place_block", args("item", "oak_slab", "x", slabPos.getX(), "y", slabPos.getY(), "z", slabPos.getZ(), "half", "top"));
		check(topSlab.ok() && topSlab.text().contains("type=top"), "應放下上半磚：" + topSlab.text());
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(slabPos).getValue(SlabBlock.TYPE) == SlabType.TOP),
			"伺服器端應為上半磚");

		var invStair = k.ai.call(k.ctx, "place_block", args("item", "oak_stairs", "x", stairPos.getX(), "y", stairPos.getY(), "z", stairPos.getZ(), "facing", "east", "half", "top"));
		check(invStair.ok() && invStair.text().contains("half=top"), "應放下倒置樓梯：" + invStair.text());
		check(k.server.computeOnServer(s -> {
			BlockState st = s.overworld().getBlockState(stairPos);
			return st.getValue(BlockStateProperties.HALF) == Half.TOP && st.getValue(BlockStateProperties.HORIZONTAL_FACING) == Direction.EAST;
		}), "伺服器端應為朝東倒置樓梯");

		// sneak=true 貼著箱子放漏斗、貼著工作台插火把
		BlockPos chestPos = c.north(2);
		BlockPos hopperPos = chestPos.above();
		BlockPos tablePos = c.south(2);
		BlockPos torchPos = tablePos.north();
		k.setBlock(chestPos, Blocks.CHEST.defaultBlockState());
		k.setBlock(tablePos, Blocks.CRAFTING_TABLE.defaultBlockState());
		k.give("minecraft:hopper", 1);
		k.give("minecraft:torch", 1);

		var hopper = k.ai.call(k.ctx, "place_block", args("item", "hopper", "x", hopperPos.getX(), "y", hopperPos.getY(), "z", hopperPos.getZ(), "facing", "down", "sneak", true));
		check(hopper.ok() && hopper.text().contains("hopper"), "sneak=true 應可對箱子放漏斗：" + hopper.text());
		check(k.ctx.computeOnClient(mc -> !mc.options.keyShift.isDown() && mc.player.containerMenu == mc.player.inventoryMenu),
			"放完漏斗後應放開 keyShift 且不可打開箱子");
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(hopperPos).is(Blocks.HOPPER)),
			"伺服器端箱子上方應為漏斗");

		var torch = k.ai.call(k.ctx, "place_block", args("item", "torch", "x", torchPos.getX(), "y", torchPos.getY(), "z", torchPos.getZ(), "facing", "north", "sneak", true));
		check(torch.ok() && torch.text().contains("wall_torch"), "sneak=true 應可對工作台側邊插火把：" + torch.text());
		check(k.ctx.computeOnClient(mc -> !mc.options.keyShift.isDown() && mc.player.containerMenu == mc.player.inventoryMenu),
			"放完火把後應放開 keyShift 且不可打開工作台");

		k.setBlock(pillar, Blocks.AIR.defaultBlockState());
		k.setBlock(slabPos, Blocks.AIR.defaultBlockState());
		k.setBlock(stairPos, Blocks.AIR.defaultBlockState());
		k.setBlock(hopperPos, Blocks.AIR.defaultBlockState());
		k.setBlock(chestPos, Blocks.AIR.defaultBlockState());
		k.setBlock(torchPos, Blocks.AIR.defaultBlockState());
		k.setBlock(tablePos, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] half=top、sneak=true 貼放、放開 keyShift");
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

	private static int held(TestKit k, Item item) {
		return k.ctx.computeOnClient(mc -> Inv.count(mc.player, item));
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
	 * mine 挖到一半被接手、人被帶走：交還後重新挑最近的目標接著挖，已經挖掉的照算，數量挖夠後把掉落物撿齊。
	 * 簡化：一排 4 塊深板岩只挖 3 塊，用木鎬挖(每塊約 2 秒，來得及在中途接手)；接手用暫停任務、傳送到 5 格外來模擬
	 * (搆不到，但還在以人為中心的掃描半徑內)。
	 */
	private void mineResumesAfterTakeover(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.cmd("item replace entity @p hotbar.0 with minecraft:wooden_pickaxe");
		BlockPos first = c.offset(-1, 0, 3), last = c.offset(2, 0, 3);
		k.cmd("fill " + TestKit.pos(first) + " " + TestKit.pos(last) + " minecraft:deepslate");
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();

		var mine = k.ai.call(k.ctx, "mine", args("block", "deepslate", "count", 3, "radius", 8, "wait_sec", 0));
		check(mine.ok(), "mine 沒能開始：" + mine.text());
		// 等伺服器真的少了一塊才接手(只看客戶端的預測就把人傳走，伺服器會因為太遠而退回那一下)
		boolean broke = false;
		for (int i = 0; i < 200 && !broke; i++) {
			broke = k.server.computeOnServer(sv -> {
				for (BlockPos p : BlockPos.betweenClosed(first, last)) {
					if (sv.overworld().getBlockState(p).isAir()) return true;
				}
				return false;
			});
			if (!broke) k.ctx.waitTick();
		}
		boolean taken = k.ctx.computeOnClient(mc -> k.agent().tasks.suspend());
		check(broke && taken, "應該在第一塊挖掉之後被接手：broke=" + broke + " suspended=" + taken);
		k.cmd("tp @p " + TestKit.pos(c.offset(0, 0, -2)));
		k.ctx.waitTicks(10);
		k.ctx.runOnClient(mc -> k.agent().tasks.resume());
		String result = TestKit.untilEnds(k, mine.text(), 40);
		int cobble = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.COBBLED_DEEPSLATE));
		int left = k.server.computeOnServer(sv -> {
			int n = 0;
			for (BlockPos p : BlockPos.betweenClosed(first, last)) {
				if (sv.overworld().getBlockState(p).is(Blocks.DEEPSLATE)) n++;
			}
			return n;
		});
		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("fill " + TestKit.pos(first) + " " + TestKit.pos(last) + " minecraft:air");
		check(result.contains("task_done: task=mine") && result.contains("mined=3/3"), "交還後應該接著挖滿 3 塊：" + result);
		check(left == 1 && cobble == 3, "應該只挖掉 3 塊、掉落物都撿起來：left=" + left + " cobbled_deepslate=" + cobble + " " + result);
		System.out.println("[ok] mine 挖到一半被接手帶走，交還後接著挖滿並撿齊");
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
	 * light_area：dry_run 只列出生怪點不動世界；開工後把天然地板那一區照亮，別人鋪的木板地板一支火把都不放，
	 * 照不到的暗處以 others_floor 回報。
	 * 簡化：場地是露天平地且關掉生怪(暗處都是夜晚才生怪的 night)；別人的建物只是一片指令鋪的木板地板，
	 * 中間用玻璃(原版不生怪的地板)隔開 14 格，讓自家那區的火把照不到木板。實玩時暗處常在室內或貼著朋友的牆。
	 */
	private void lightAreaSkipsOthersBuild(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos from = c.offset(-3, 0, -1), to = c.offset(17, 0, 1);
		// 石頭 x=-3..1(天然)、玻璃 x=2..14、木板 x=15..17(不是自己放的)
		k.cmd("fill " + TestKit.pos(c.offset(2, -1, -1)) + " " + TestKit.pos(c.offset(14, -1, 1)) + " minecraft:glass");
		k.cmd("fill " + TestKit.pos(c.offset(15, -1, -1)) + " " + TestKit.pos(c.offset(17, -1, 1)) + " minecraft:oak_planks");
		k.ctx.waitTicks(5);
		var preview = k.ai.call(k.ctx, "light_area", args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to), "dry_run", true));
		check(preview.ok() && preview.text().contains("spawnable=24") && preview.text().contains("lightable=15")
			&& preview.text().contains("night=24") && preview.text().contains("others_floor=") && preview.text().contains("lights_est=1"),
			"dry_run 應列出 15 格可補、9 格在別人的地板上：" + preview.text());
		check(k.waitUntil(5, mc -> mc.level.getBlockState(c).isAir()), "dry_run 不該放任何東西");

		k.give("minecraft:torch", 4);
		String text = untilDone(k, k.ai.call(k.ctx, "light_area", args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to))), 60);
		check(text.contains("placed=1") && text.contains("spawnable=9") && text.contains("lightable=0") && text.contains("others_floor="),
			"應只在自家那區放 1 支火把，木板上的暗處回報 others_floor：" + text);
		check(k.server.computeOnServer(s -> {
			int torches = 0;
			for (BlockPos p : BlockPos.betweenClosed(from, to)) {
				boolean torch = s.overworld().getBlockState(p).is(Blocks.TORCH);
				if (torch && p.getX() >= c.getX() + 15) return false;
				if (torch) torches++;
			}
			return torches == 1;
		}), "別人的木板地板上不該有火把，自家那區應有 1 支：" + text);
		check(k.waitUntil(20, mc -> {
			for (BlockPos p : BlockPos.betweenClosed(from, c.offset(1, 0, 1))) {
				if (mc.level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, p) == 0) return false;
			}
			return true;
		}), "自家那區每格都應被照亮：" + text);
		System.out.println("[ok] light_area 照亮自家地板，不在別人的建物上插火把");
	}

	/**
	 * herd 用拴繩把 1 隻牛牽進有柵欄門的圍欄(不綁柱子)：進去後解開拴繩、撿回拴繩，走出門並關上。
	 * 簡化：平地上用指令圍的 4x5 圍欄，柵欄與門不是自己放的；附近沒有其他動物；只牽 1 隻。
	 */
	private void herdLeadIntoPen(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos from = c.offset(5, 0, -2), to = c.offset(8, 0, 2), gate = c.offset(4, 0, 0);
		int y = c.getY();
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 3) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() + 3) + " minecraft:oak_fence");
		k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(to) + " minecraft:air");
		k.cmd("setblock " + TestKit.pos(gate) + " minecraft:oak_fence_gate[facing=west]");
		int id = k.server.computeOnServer(s ->
			net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(-5, 0, 1), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId());
		k.give("minecraft:lead", 1);
		k.ctx.waitTicks(10);
		try {
			String text = TestKit.untilDone(k, k.ai.call(k.ctx, "herd", args("target", "cow", "count", 1, "method", "lead",
				"from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to))), 120);
			boolean inside = k.server.computeOnServer(s -> {
				var e = s.overworld().getEntity(id);
				if (e == null) return false;
				BlockPos b = e.blockPosition();
				return b.getX() >= from.getX() && b.getX() <= to.getX() && b.getZ() >= from.getZ() && b.getZ() <= to.getZ();
			});
			boolean leashed = k.server.computeOnServer(s -> s.overworld().getEntity(id) instanceof net.minecraft.world.entity.Leashable l && l.isLeashed());
			int leads = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.LEAD));
			check(text.contains("task_done: task=herd") && text.contains("brought=1") && inside, "應把牛牽進圍欄：inside=" + inside + " " + text);
			check(!leashed && leads == 1, "應解開拴繩並撿回：leashed=" + leashed + " leads=" + leads + " " + text);
			check(k.server.computeOnServer(s -> !s.overworld().getBlockState(gate).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
				"柵欄門應關上：" + text);
			check(k.ctx.computeOnClient(mc -> mc.player.getX() < gate.getX() + 1), "自己應在圍欄外：" + text);
			System.out.println("[ok] herd 用拴繩把牛牽進圍欄，解開並撿回拴繩後關門");
		} finally {
			k.server.runOnServer(s -> {
				var e = s.overworld().getEntity(id);
				if (e != null) e.discard();
			});
			k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 3) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() + 3) + " minecraft:air");
			k.cmd("kill @e[type=item,distance=..24]");
		}
	}

	/**
	 * herd 手持小麥把 2 隻羊從 10 格外帶進有柵欄門的圍欄：走出門並關上後，羊都在圍欄裡、自己在門外，過一會兒也沒跑出來。
	 * 簡化：平地上用指令圍的 4x5 圍欄，柵欄與門不是自己放的(柵欄門照一般門使用)；附近沒有其他動物。
	 */
	private void herdSheepThroughGate(TestKit k, BlockPos c) {
		herdSheepIntoPen(k, c, 0, -6, false);
	}

	/**
	 * herd 用小麥帶的羊翻過土丘時落後，人停下來等，等到牠們跟上再走，最後照樣帶進圍欄、關門、人在欄外。停下等過從行動記錄的 {@code herd_wait} 看。
	 * 簡化：場地與 {@code herd_sheep_through_gate} 相同，人與圍欄之間多一道 1、2、3、2、1 格高的土丘，羊從丘的另一邊 10 格外出發。
	 * 原版的羊一格一格跳上坡比人慢，在丘上落到 7 格外；同樣的距離拿掉土丘就不會停下等(原速 2 次都沒有)。
	 */
	private void herdWaitsForStragglers(TestKit k, BlockPos c) {
		int[] heights = {1, 2, 3, 2, 1};
		for (int i = 0; i < heights.length; i++) {
			k.cmd("fill " + TestKit.pos(c.offset(-6 + i, 0, -5)) + " " + TestKit.pos(c.offset(-6 + i, heights[i] - 1, 5)) + " minecraft:dirt");
		}
		try {
			herdSheepIntoPen(k, c, 0, -10, true);
		} finally {
			k.cmd("fill " + TestKit.pos(c.offset(-6, 0, -5)) + " " + TestKit.pos(c.offset(-2, 2, 5)) + " minecraft:air");
		}
	}

	/** 把 2 隻羊從 {@code sheepDx} 帶進 c 東邊的圍欄，人從 {@code playerDx} 出發；{@code mustWait} 時還要在行動記錄看到停下等過。 */
	private void herdSheepIntoPen(TestKit k, BlockPos c, int playerDx, int sheepDx, boolean mustWait) {
		k.cmd("tp @p " + TestKit.pos(c.offset(playerDx, 0, 0)));
		BlockPos from = c.offset(5, 0, -2), to = c.offset(8, 0, 2), gate = c.offset(4, 0, 0);
		int y = c.getY();
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 3) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() - 3) + " minecraft:oak_fence");
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() + 3) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() + 3) + " minecraft:oak_fence");
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 2) + " " + (c.getX() + 4) + " " + y + " " + (c.getZ() + 2) + " minecraft:oak_fence");
		k.cmd("fill " + (c.getX() + 9) + " " + y + " " + (c.getZ() - 2) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() + 2) + " minecraft:oak_fence");
		k.cmd("setblock " + TestKit.pos(gate) + " minecraft:oak_fence_gate[facing=west]");
		int[] ids = k.server.computeOnServer(s -> new int[]{
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(sheepDx, 0, -2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId(),
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(sheepDx, 0, 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId()});
		k.cmd("item replace entity @p weapon.offhand with minecraft:wheat 2");
		k.ctx.waitTicks(10);
		int mark = mark(k);
		String text = untilDone(k, k.ai.call(k.ctx, "herd", args("target", "sheep", "count", 2,
			"from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to))), 150);
		java.util.function.Predicate<net.minecraft.server.MinecraftServer> sheepInside = s -> {
			for (int id : ids) {
				var e = s.overworld().getEntity(id);
				if (e == null) return false;
				BlockPos b = e.blockPosition();
				if (b.getX() < from.getX() || b.getX() > to.getX() || b.getZ() < from.getZ() || b.getZ() > to.getZ()) return false;
			}
			return true;
		};
		boolean inside = k.server.computeOnServer(sheepInside::test);
		List<String> waits = since(k, mark).lines().filter(l -> l.contains("\"herd_wait\"")).toList();
		// 失敗時印出當次行動記錄
		if (!text.contains("brought=2") || !inside || mustWait && waits.isEmpty()) System.out.println(since(k, mark));
		check(text.contains("brought=2"), "應帶進 2 隻羊：" + text);
		check(inside, "兩隻羊都應在圍欄裡：" + text);
		check(!mustWait || !waits.isEmpty(), "羊落後時應該停下來等過：" + text);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(gate).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> mc.player.getX() < gate.getX() + 1), "自己應在圍欄外：" + text);
		k.ctx.waitTicks(TestKit.ticks(5));
		check(k.server.computeOnServer(sheepInside::test), "關門後羊不該跑出來");
		System.out.println("[ok] herd 用小麥把羊帶進圍欄並關門" + (mustWait ? "，途中停下等落後的羊 " + waits.size() + " 次" : ""));
	}

	/**
	 * herd(method=lead, tie=true)：附近有一匹馴服的馬和一匹野馬，只牽野馬、綁到柵欄柱上，馴服的馬碰都不碰。
	 * 簡化：沒有圍欄，只有一根柵欄柱當拴馬樁；馬沒有鞍，也沒有其他動物。
	 */
	private void herdLeadTieSkipsPet(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos post = c.offset(6, 0, 0);
		k.setBlock(post, Blocks.OAK_FENCE.defaultBlockState());
		int[] ids = k.server.computeOnServer(s -> {
			var lvl = s.overworld();
			var pet = net.minecraft.world.entity.EntityTypes.HORSE.spawn(lvl, c.offset(-2, 0, 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			pet.setTamed(true);
			var wild = net.minecraft.world.entity.EntityTypes.HORSE.spawn(lvl, c.offset(-7, 0, -2), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			return new int[]{pet.getId(), wild.getId()};
		});
		k.ctx.waitTicks(10);
		k.cmd("item replace entity @p weapon.offhand with minecraft:lead");
		String text = untilDone(k, k.ai.call(k.ctx, "herd", args("target", "horse", "count", 1, "method", "lead", "tie", true,
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -1)), "to", blockagent.game.Fmt.pos(c.offset(7, 0, 1)))), 120);
		check(text.contains("brought=1") && text.contains("tied=1"), "應確認野馬綁上柱子：" + text);
		check(k.server.computeOnServer(s -> s.overworld().getEntity(ids[1]) instanceof net.minecraft.world.entity.Leashable l
			&& l.getLeashHolder() instanceof net.minecraft.world.entity.decoration.LeashFenceKnotEntity knot && knot.getPos().equals(post)),
			"野馬應綁在柵欄柱上：" + text);
		check(k.server.computeOnServer(s -> s.overworld().getEntity(ids[0]) instanceof net.minecraft.world.entity.Leashable l && !l.isLeashed()),
			"馴服的馬不該被牽：" + text);
		System.out.println("[ok] herd 用拴繩把野馬綁上柵欄柱，不碰馴服的馬");
	}


	/** 內部 5x5 的圍欄(x=5..9、z=-2..2，相對 c)：柵欄圍在外圈，{@code gate} 為真時西邊正中(x=4、z=0)是柵欄門。 */
	private static void fivePen(TestKit k, BlockPos c, boolean gate) {
		int y = c.getY();
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 3) + " " + (c.getX() + 10) + " " + y + " " + (c.getZ() + 3) + " minecraft:oak_fence");
		k.cmd("fill " + (c.getX() + 5) + " " + y + " " + (c.getZ() - 2) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() + 2) + " minecraft:air");
		if (gate) k.cmd("setblock " + TestKit.pos(c.offset(4, 0, 0)) + " minecraft:oak_fence_gate[facing=west]");
	}

	/**
	 * 身體在 {@link #fivePen} 裡：整個碰撞箱在四邊柵欄的中線以內。柵欄柱與門板都跨在格子中線上，身體過不了中線；
	 * 貼著柵欄的小牛中心常落在柵欄格裡，身體其實在欄內。
	 */
	private static boolean inFivePen(net.minecraft.world.entity.Entity e, BlockPos c) {
		net.minecraft.world.phys.AABB b = e.getBoundingBox();
		return insideFivePen(new net.minecraft.world.phys.Vec3(b.minX, 0, b.minZ), c) && insideFivePen(new net.minecraft.world.phys.Vec3(b.maxX, 0, b.maxZ), c);
	}

	/** 點在 {@link #fivePen} 四邊柵欄的中線以內。 */
	private static boolean insideFivePen(net.minecraft.world.phys.Vec3 p, BlockPos c) {
		double mid = 0.5;
		return p.x >= c.getX() + 4 + mid && p.x <= c.getX() + 10 + mid && p.z >= c.getZ() - 3 + mid && p.z <= c.getZ() + 3 + mid;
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

	/** 有牲畜跑出去或漏撿時，印出這一趟穿門、擠門口、門開關與動物離欄的行動紀錄(查 R84)。 */
	private static void printPenLog(TestKit k, int mark, String text) {
		if (!text.contains("escaped=") && !text.contains("drops_left=")) return;
		for (String line : TestKit.since(k, mark).split("\n")) {
			if (line.matches(".*\"action\":\"(pen_door|pen_gate_opened|pen_shove|livestock_drop_left|pen_gate_changed|animal_left_pen|gate_blocked)\".*")) {
				System.out.println("[pen-log] " + line);
			}
		}
	}

	/**
	 * 牲畜跑出去時的回報(R84)：門開著的那幾 tick 動物自己走出去，底層擋不住，結案要回報 {@code escaped} 的數量、
	 * {@code escaped_animals} 與用 herd 帶回的提示；沒有跑出去就不該回報。回傳有沒有跑出去：有的話欄裡的動物變了，
	 * 呼叫端只再檢查門與自己的位置，不檢查跟動物有關的結果。
	 */
	private static boolean checkEscapes(TestKit k, String text, int[] ids, java.util.function.Predicate<net.minecraft.world.entity.Entity> inside) {
		long out = k.server.computeOnServer(s -> java.util.Arrays.stream(ids).filter(id -> s.overworld().getEntity(id) instanceof net.minecraft.world.entity.Entity e
			&& e.isAlive() && !inside.test(e)).count());
		if (out == 0) {
			check(!text.contains("escaped="), "沒有動物跑出去就不該回報 escaped：" + text);
			return false;
		}
		check(text.contains(" escaped=" + out + " ") && text.contains(" escaped_animals=") && text.contains("herd can bring them back"),
			out + " 隻跑出去，應回報 escaped、escaped_animals 與 herd 的提示：" + text);
		System.out.println("[escaped] " + out + " 隻跑出去，已回報：" + text);
		return true;
	}

	/**
	 * livestock(action=shear)：5x5 圍欄中央的 3 隻羊，從門外斜對角開工：繞到門正前方開門進去、關門，剪完並撿起羊毛，
	 * 出來後門關上，羊都還在裡面。簡化：柵欄與門不是自己放的(柵欄門照一般門使用)；附近沒有其他動物。
	 */
	private void livestockShearFiveByFive(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, -4)));
		int[] ids = k.server.computeOnServer(s -> new int[]{
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(7, 0, 0), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId(),
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(8, 0, -1), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId(),
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(7, 0, 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId()});
		k.give("minecraft:shears", 1);
		k.ctx.waitTicks(10);
		int mark = TestKit.mark(k);
		String text = untilDone(k, k.ai.call(k.ctx, "livestock", args("action", "shear",
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)), "to", blockagent.game.Fmt.pos(c.offset(9, 0, 2)))), 120);
		if (text.contains("task_failed")) System.out.println(TestKit.since(k, mark));
		printPenLog(k, mark, text);
		BlockPos shearGate = c.offset(4, 0, 0);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(shearGate).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> !inFivePen(mc.player, c)), "自己應在圍欄外：" + text);
		if (checkEscapes(k, text, ids, e -> inFivePen(e, c))) return;
		check(text.contains("sheared=3"), "應剪完 3 隻羊：" + text);
		int wool = k.ctx.computeOnClient(mc -> Inv.count(mc.player, st -> st.is(net.minecraft.tags.ItemTags.WOOL)));
		// 彈到柵欄中線外的羊毛照設計不追、回報 drops_left；中線內的從欄裡都撿得到，留下就是漏撿
		int[] woolLeft = k.server.computeOnServer(s -> {
			int[] n = new int[2];
			for (net.minecraft.world.entity.item.ItemEntity it : s.overworld().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
				new net.minecraft.world.phys.AABB(c).inflate(16), it -> it.getItem().is(net.minecraft.tags.ItemTags.WOOL))) {
				n[insideFivePen(it.position(), c) ? 0 : 1] += it.getItem().getCount();
			}
			return n;
		});
		check(woolLeft[0] == 0, "圍欄裡的羊毛都應撿到(留下 " + woolLeft[0] + " 塊)：" + text);
		check(wool + woolLeft[1] >= 3, "每隻羊至少掉 1 塊羊毛，欄裡的應都撿到(撿到 " + wool + "、彈出欄外 " + woolLeft[1] + ")：" + text);
		k.ctx.waitTicks(TestKit.ticks(5));
		check(k.server.computeOnServer(s -> java.util.Arrays.stream(ids).allMatch(id -> s.overworld().getEntity(id) instanceof net.minecraft.world.entity.animal.sheep.Sheep sh
			&& sh.isSheared() && inFivePen(sh, c))), "3 隻羊都應剪過毛、還在圍欄裡");
		System.out.println("[ok] livestock 進 5x5 圍欄剪羊毛並關門");
	}

	/**
	 * livestock(action=cull count=2 keep=2)：圍欄裡擠著 4 頭成年牛和 1 頭小牛，只帶鐵劍：殺 2 頭並撿起牛肉，
	 * 留下的 2 頭成年牛與小牛都沒被橫掃打傷、沒跑出去。簡化：柵欄與門不是自己放的；附近沒有其他動物。
	 */
	private void livestockCullKeepsBreeders(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, 0)));
		int[] ids = k.server.computeOnServer(s -> {
			var lvl = s.overworld();
			int[] out = new int[5];
			for (int i = 0; i < 4; i++) {
				out[i] = net.minecraft.world.entity.EntityTypes.COW.spawn(lvl, c.offset(6 + i % 2, 0, i / 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId();
			}
			var calf = net.minecraft.world.entity.EntityTypes.COW.spawn(lvl, c.offset(7, 0, 1), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			calf.setAge(net.minecraft.world.entity.AgeableMob.BABY_START_AGE);
			out[4] = calf.getId();
			return out;
		});
		k.give("minecraft:iron_sword", 1);
		k.ctx.waitTicks(10);
		String text = untilDone(k, k.ai.call(k.ctx, "livestock", args("action", "cull", "target", "cow", "count", 2, "keep", 2,
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)), "to", blockagent.game.Fmt.pos(c.offset(9, 0, 2)))), 120);
		check(text.contains("killed=2") && text.contains("adults_left=2") && text.contains("babies_left=1"), "應殺 2 頭、留 2 頭成年牛與小牛：" + text);
		int beef = held(k, Items.BEEF);
		check(beef >= 2, "每頭牛至少掉 1 塊生牛肉，應都撿到(現有 " + beef + ")：" + text);
		// 每頭活著的牛：位置與血量，看得出是被打傷還是跑出去
		String left = k.server.computeOnServer(s -> {
			StringBuilder out = new StringBuilder();
			for (int id : ids) {
				if (!(s.overworld().getEntity(id) instanceof net.minecraft.world.entity.animal.cow.Cow cow) || !cow.isAlive()) continue;
				out.append(cow.getHealth() < cow.getMaxHealth() || !inFivePen(cow, c) ? "BAD " : "").append(id).append(cow.isBaby() ? " calf " : " cow ")
					.append(blockagent.game.Fmt.exact(cow.position())).append(" hp=").append(cow.getHealth()).append('/').append(cow.getMaxHealth()).append("; ");
			}
			return out.toString();
		});
		check(left.split("; ").length == 3 && !left.contains("BAD "), "留下的 2 頭成年牛與小牛都應滿血、在圍欄裡(" + left + ")：" + text);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(c.offset(4, 0, 0)).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"柵欄門應關上：" + text);
		System.out.println("[ok] livestock 只殺 2 頭牛、不橫掃誤傷種畜與小牛");
	}

	/**
	 * livestock(action=breed)：5x5 圍欄裡有 4 頭成年牛(2 頭在 5 分鐘繁殖冷卻、2 頭可繁殖)，開工時手上拿著小麥：
	 * 進門前先收起小麥，開門進去關門、略過冷卻中的牛並成功餵到可繁殖的那對、收起小麥出來關門，之後圍欄裡生出小牛且沒逃脫。
	 * 簡化：柵欄與門不是自己放的；附近沒有其他動物。
	 */
	private void livestockBreedFiveByFive(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, -3)));
		int[] adults = k.server.computeOnServer(s -> {
			var lvl = s.overworld();
			var c0 = net.minecraft.world.entity.EntityTypes.COW.spawn(lvl, c.offset(6, 0, 0), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			c0.setAge(6000);
			var c1 = net.minecraft.world.entity.EntityTypes.COW.spawn(lvl, c.offset(7, 0, -1), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			var c2 = net.minecraft.world.entity.EntityTypes.COW.spawn(lvl, c.offset(7, 0, 1), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			c2.setAge(6000);
			var c3 = net.minecraft.world.entity.EntityTypes.COW.spawn(lvl, c.offset(8, 0, 0), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			return new int[]{c0.getId(), c1.getId(), c2.getId(), c3.getId()};
		});
		k.give("minecraft:wheat", 8);
		k.give("minecraft:stone_pickaxe", 1);
		k.ctx.runOnClient(mc -> k.agent().hands.hold(mc, st -> st.is(Items.WHEAT)));
		k.ctx.waitTicks(10);
		int mark = TestKit.mark(k);
		String text = untilDone(k, k.ai.call(k.ctx, "livestock", args("action", "breed", "target", "cow",
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)), "to", blockagent.game.Fmt.pos(c.offset(9, 0, 2)))), 120);
		printPenLog(k, mark, text);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(c.offset(4, 0, 0)).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> !inFivePen(mc.player, c)), "自己應在圍欄外：" + text);
		if (checkEscapes(k, text, adults, e -> inFivePen(e, c))) return;
		check(text.contains("pairs=1"), "應成功繁殖 1 對：" + text);
		check(text.contains("not_ready:"), "應略過冷卻中的牛：" + text);
		// 等剛配對的兩頭牛走近生出小牛
		boolean born = false;
		for (int i = 0; i < 16 && !born; i++) {
			k.ctx.waitTicks(10);
			born = k.server.computeOnServer(s -> !s.overworld().getEntitiesOfClass(net.minecraft.world.entity.animal.cow.Cow.class,
				new net.minecraft.world.phys.AABB(c.getX() + 5, c.getY() - 1, c.getZ() - 2, c.getX() + 10, c.getY() + 3, c.getZ() + 3),
				cow -> cow.isAlive() && cow.isBaby() && inFivePen(cow, c)).isEmpty());
		}
		check(born, "配對後圍欄裡應生出小牛：" + text);
		check(k.server.computeOnServer(s -> java.util.Arrays.stream(adults).allMatch(id ->
			s.overworld().getEntity(id) instanceof net.minecraft.world.entity.animal.cow.Cow cow && cow.isAlive() && inFivePen(cow, c))),
			"4 頭成年牛都應還在圍欄裡");
		System.out.println("[ok] livestock 進 5x5 圍欄略過冷卻牛、成功繁殖生出小牛並關門");
	}

	/**
	 * 一頭牛賴在門內那格、貼著門板不走時開工繁殖：人開門走進來不會把牠推出門。原版推擠的方向照兩邊中心的連線
	 * (javap 26.3 Entity.push)，人在牠後面時牠被往欄內推(R84；12-17 連跑 50 次沒有推出去，那次逃出的牛是自己往外走的)。
	 * 簡化：柵欄與門不是自己放的；那頭牛有緩慢 255(自己走不動，推擠照原版)，做完才解除；不要求配對成功。
	 */
	private void livestockEnterCowInLane(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, -2)));
		String stayer = k.server.computeOnServer(s -> {
			for (BlockPos at : List.of(c.offset(8, 0, -1), c.offset(8, 0, 1), c.offset(9, 0, 0))) {
				net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), at, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			}
			return net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(5, 0, 0), net.minecraft.world.entity.EntitySpawnReason.COMMAND)
				.getStringUUID();
		});
		k.cmd("effect give " + stayer + " minecraft:slowness infinite 255 true");
		// 門板內側 4.625，牛半寬 0.45：中心 5.08 是貼著門板
		k.cmd("tp " + stayer + " " + fmtD(c.getX() + 5.08) + " " + c.getY() + " " + fmtD(c.getZ() + 0.52));
		k.give("minecraft:wheat", 8);
		k.ctx.waitTicks(10);
		int mark = TestKit.mark(k);
		String text = untilDone(k, k.ai.call(k.ctx, "livestock", args("action", "breed", "target", "cow",
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)), "to", blockagent.game.Fmt.pos(c.offset(9, 0, 2)))), 120);
		k.cmd("effect clear " + stayer);
		printPenLog(k, mark, text);
		check(text.contains("task_done: task=livestock"), "繁殖應做完：" + text);
		check(!text.contains("escaped="), "牛賴在門內那格時進欄不該把牠推出去：" + text);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(c.offset(4, 0, 0)).getValue(
			net.minecraft.world.level.block.FenceGateBlock.OPEN)), "柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> !inFivePen(mc.player, c)), "自己應在圍欄外：" + text);
		System.out.println("[ok] 牛賴在門內那格時進欄沒有把牠推出去");
	}

	/**
	 * livestock(action=breed) 事前檢查：不支援的動物、成年不足 2 隻、食物不足 2 個都直接拒絕不開門。
	 * 這些是工具層的開工前檢查，離線流程測試直接建任務、不經工具層。
	 */
	private void livestockBreedPrecheck(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, 0)));
		String from = blockagent.game.Fmt.pos(c.offset(5, 0, -2)), to = blockagent.game.Fmt.pos(c.offset(9, 0, 2));
		var badType = k.ai.call(k.ctx, "livestock", args("action", "breed", "target", "horse", "from", from, "to", to));
		check(badType.text().contains("ERR INVALID_ARGUMENT"), "不支援的種類應回 INVALID_ARGUMENT：" + badType.text());
		k.server.runOnServer(s -> net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(7, 0, 0),
			net.minecraft.world.entity.EntitySpawnReason.COMMAND));
		k.ctx.waitTicks(10);
		var oneAdult = k.ai.call(k.ctx, "livestock", args("action", "breed", "target", "cow", "from", from, "to", to));
		check(oneAdult.text().contains("ERR NOT_FOUND"), "只有 1 頭成年牛應回 NOT_FOUND：" + oneAdult.text());
		k.server.runOnServer(s -> net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(8, 0, 0),
			net.minecraft.world.entity.EntitySpawnReason.COMMAND));
		k.give("minecraft:wheat", 1);
		k.ctx.waitTicks(10);
		var oneFood = k.ai.call(k.ctx, "livestock", args("action", "breed", "target", "cow", "from", from, "to", to));
		check(oneFood.text().contains("ERR MISSING_MATERIALS") && oneFood.text().contains("wheat"), "只有 1 個小麥應回 MISSING_MATERIALS：" + oneFood.text());
		System.out.println("[ok] livestock breed 事前檢查正確擋下不支援種類、缺牛與缺糧");
	}

	/**
	 * livestock：圍欄沒有柵欄門而自己在外面，直接回 PATH_BLOCKED，不墊方塊翻進去。
	 * 這是工具層的開工前檢查，離線流程測試直接建任務、不經工具層。
	 */
	private void livestockNoGate(TestKit k, BlockPos c) {
		fivePen(k, c, false);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, 0)));
		k.server.runOnServer(s -> net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(7, 0, 0),
			net.minecraft.world.entity.EntitySpawnReason.COMMAND));
		k.give("minecraft:iron_axe", 1);
		k.ctx.waitTicks(10);
		var r = k.ai.call(k.ctx, "livestock", args("action", "cull", "target", "cow", "keep", 0,
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)), "to", blockagent.game.Fmt.pos(c.offset(9, 0, 2))));
		check(r.text().contains("ERR PATH_BLOCKED") && r.text().contains("no fence gate"), "沒有柵欄門應回 PATH_BLOCKED：" + r.text());
		System.out.println("[ok] livestock 沒有柵欄門時不翻進圍欄");
	}

	/**
	 * livestock 認得 L 形畜欄：內部是 x=5..10、z=-2..-1 加上 x=5..7、z=0..2(相對 c)，西邊 (4,-1) 是對外的柵欄門；
	 * 右下那塊 x=9..11、z=1..3 是另一個畜欄，跟 L 之間有一扇隔間門 (8,2)。從東邊(離隔間門近)開工、from/to 只給一格：
	 * 要繞到西邊的門進去，剪完兩隻分在 L 兩臂的羊，出來關門。簡化：柵欄與門不是自己放的；附近沒有其他動物。
	 */
	private void livestockLShapedPen(TestKit k, BlockPos c) {
		int y = c.getY();
		java.util.function.BiFunction<Integer, Integer, String> at = (dx, dz) -> (c.getX() + dx) + " " + y + " " + (c.getZ() + dz);
		k.cmd("fill " + at.apply(4, -3) + " " + at.apply(12, 4) + " minecraft:oak_fence");
		k.cmd("fill " + at.apply(5, -2) + " " + at.apply(10, -1) + " minecraft:air");
		k.cmd("fill " + at.apply(5, 0) + " " + at.apply(7, 2) + " minecraft:air");
		k.cmd("fill " + at.apply(9, 1) + " " + at.apply(11, 3) + " minecraft:air");
		k.cmd("setblock " + TestKit.pos(c.offset(4, 0, -1)) + " minecraft:oak_fence_gate[facing=west]");
		k.cmd("setblock " + TestKit.pos(c.offset(8, 0, 2)) + " minecraft:oak_fence_gate[facing=east]");
		k.cmd("tp @p " + TestKit.pos(c.offset(14, 0, 2)));
		int[] ids = k.server.computeOnServer(s -> new int[]{
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(6, 0, 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId(),
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(10, 0, -2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId()});
		k.give("minecraft:shears", 1);
		k.ctx.waitTicks(10);
		String cell = blockagent.game.Fmt.pos(c.offset(6, 0, 1));
		int mark = TestKit.mark(k);
		String text = untilDone(k, k.ai.call(k.ctx, "livestock", args("action", "shear", "from", cell, "to", cell)), 150);
		printPenLog(k, mark, text);
		java.util.function.Predicate<net.minecraft.world.entity.Entity> inL = e -> {
			BlockPos b = e.blockPosition();
			int dx = b.getX() - c.getX(), dz = b.getZ() - c.getZ();
			return dx >= 5 && dx <= 10 && dz >= -2 && dz <= -1 || dx >= 5 && dx <= 7 && dz >= 0 && dz <= 2;
		};
		for (BlockPos g : List.of(c.offset(4, 0, -1), c.offset(8, 0, 2))) {
			check(k.server.computeOnServer(s -> !s.overworld().getBlockState(g).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
				"柵欄門 " + g + " 應關著：" + text);
		}
		check(k.ctx.computeOnClient(mc -> !inL.test(mc.player)), "自己應在畜欄外：" + text);
		if (checkEscapes(k, text, ids, inL)) return;
		check(text.contains("sheared=2"), "應剪完 L 兩臂的 2 隻羊：" + text);
		check(k.server.computeOnServer(s -> java.util.Arrays.stream(ids).allMatch(id -> s.overworld().getEntity(id) instanceof net.minecraft.world.entity.animal.sheep.Sheep sh
			&& sh.isSheared() && inL.test(sh))), "2 隻羊都應剪過毛、還在 L 形畜欄裡");
		System.out.println("[ok] livestock 認得 L 形畜欄，避開隔間門從對外的門進出");
	}

	/**
	 * 人在畜欄外時，對欄內動物用 hunt、拿剪刀剪羊、拿小麥餵成年牛都改指向 livestock；人進到畜欄裡就照常執行。
	 * 簡化：5x5 圍欄的柵欄與門不是自己放的；動物沒有 AI，站著不動。
	 */
	private void redirectPennedToLivestock(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, 0)));
		int[] ids = k.server.computeOnServer(s -> {
			var cow = net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(6, 0, 1), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			cow.setNoAi(true);
			var sheep = net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(7, 0, -1), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			sheep.setNoAi(true);
			return new int[]{cow.getId(), sheep.getId()};
		});
		k.give("minecraft:shears", 1);
		k.give("minecraft:wheat", 2);
		k.give("minecraft:iron_axe", 1);
		k.ctx.waitTicks(10);
		var hunt = k.ai.call(k.ctx, "hunt", args("target", ids[0]));
		check(hunt.text().contains("ERR PATH_BLOCKED") && hunt.text().contains("livestock action=cull target=cow"), "hunt 欄內的牛應改指向 livestock：" + hunt.text());
		var shear = k.ai.call(k.ctx, "use_on_entity", args("target", ids[1], "item", "shears"));
		check(shear.text().contains("livestock action=shear target=sheep"), "欄外剪羊應改指向 livestock：" + shear.text());
		var feed = k.ai.call(k.ctx, "use_on_entity", args("target", ids[0], "item", "wheat"));
		check(feed.text().contains("livestock action=breed target=cow"), "欄外餵成年牛應改指向 livestock：" + feed.text());
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(c.offset(4, 0, 0)).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"改指向時不該去開門");

		k.cmd("tp @p " + TestKit.pos(c.offset(8, 0, 1)));
		k.ctx.waitTicks(10);
		String inside = untilDone(k, k.ai.call(k.ctx, "use_on_entity", args("target", ids[1], "item", "shears")), 30);
		check(!inside.contains("livestock action="), "人在畜欄裡應照常剪：" + inside);
		check(k.server.computeOnServer(s -> s.overworld().getEntity(ids[1]) instanceof net.minecraft.world.entity.animal.sheep.Sheep sh && sh.isSheared()),
			"羊應剪過毛：" + inside);
		System.out.println("[ok] 欄外對欄內動物的 hunt、剪毛、餵食改指向 livestock，欄內照常");
	}

	/**
	 * 對幾格外的羊用剪刀：走過去剪，把掉在旁邊的羊毛撿起來才算完成。
	 * 簡化：羊沒有 AI，站著不動；平地、沒有圍欄。
	 * 走近、只按一下、撿回掉落物另由離線的 {@code UseEntityTaskFlowTest} 驗(那裡的羊毛落在羊那一格)；這裡守原版的剪毛與噴出去的羊毛。
	 */
	private void shearCollectsWool(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.give("minecraft:shears", 1);
		int id = k.server.computeOnServer(s -> {
			var sheep = net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(5, 0, 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			sheep.setNoAi(true);
			return sheep.getId();
		});
		k.ctx.waitTicks(10);
		try {
			String out = TestKit.untilDone(k, k.ai.call(k.ctx, "use_on_entity", args("target", id, "item", "shears")), 30);
			int wool = k.ctx.computeOnClient(mc -> Inv.count(mc.player, st -> st.is(net.minecraft.tags.ItemTags.WOOL)));
			boolean sheared = k.server.computeOnServer(s -> s.overworld().getEntity(id) instanceof net.minecraft.world.entity.animal.sheep.Sheep sh && sh.isSheared());
			check(out.contains("task_done: task=use_on_entity") && sheared, "應該走過去把羊剪了：" + out);
			check(wool >= 1 && out.contains("inv_change=") && out.contains("_wool"), "剪下的羊毛應該撿起來並回報：wool=" + wool + " " + out);
			System.out.println("[ok] use_on_entity 走過去剪羊並撿起羊毛");
		} finally {
			k.server.runOnServer(s -> {
				var e = s.overworld().getEntity(id);
				if (e != null) e.discard();
			});
			k.cmd("kill @e[type=item,distance=..16]");
		}
	}

	/**
	 * 坐上幾格外的船再下來。
	 * 簡化：船放在平地上，沒有水、沒有別的乘客。
	 */
	private void mountAndDismountBoat(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		int id = k.server.computeOnServer(s ->
			net.minecraft.world.entity.EntityTypes.OAK_BOAT.spawn(s.overworld(), c.offset(4, 0, 1), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId());
		k.ctx.waitTicks(10);
		try {
			String off = untilDone(k, k.ai.call(k.ctx, "dismount", args()), 10);
			check(off.contains("not_riding"), "沒在騎時 dismount 應該照實說：" + off);
			String on = TestKit.untilDone(k, k.ai.call(k.ctx, "mount", args("target", id)), 30);
			boolean riding = k.server.computeOnServer(s -> s.getPlayerList().getPlayers().get(0).getVehicle() != null
				&& s.getPlayerList().getPlayers().get(0).getVehicle().getId() == id);
			check(on.contains("task_done: task=mount") && riding, "應該走過去坐上船：riding=" + riding + " " + on);
			var again = k.ai.call(k.ctx, "mount", args("target", id));
			check(again.text().contains("already_riding"), "已經坐在上面再 mount 應該直接回報：" + again.text());
			off = TestKit.untilDone(k, k.ai.call(k.ctx, "dismount", args()), 10);
			boolean still = k.server.computeOnServer(s -> s.getPlayerList().getPlayers().get(0).getVehicle() != null);
			check(off.contains("dismounted=true") && !still, "dismount 應該下船：riding=" + still + " " + off);
			System.out.println("[ok] mount 走過去坐上船，dismount 下船");
		} finally {
			k.cmd("kill @e[type=oak_boat,distance=..16]");
		}
	}

	/**
	 * 沒有斧頭也能挖原木，但先提醒。
	 * 簡化：只有一塊原木，不是一棵樹(沒有樹葉、沒有其他原木)。
	 * 這是工具層的提醒，離線流程測試直接建任務、不經工具層。
	 */
	private void mineLogWithoutAxe(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos log = c.east(3);
		k.setBlock(log, Blocks.OAK_LOG.defaultBlockState());
		k.ctx.waitTicks(3);
		var mine = k.ai.call(k.ctx, "mine", args("block", "oak_log", "count", 1, "radius", 8, "wait_sec", 0));
		check(mine.ok() && mine.text().contains("no axe in inventory"), "無斧頭可挖原木，但先提醒：" + mine.text());
		k.ai.call(k.ctx, "stop");
		k.setBlock(log, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 徒手挖原木提示缺斧");
	}

	/**
	 * build_wall 的建材只在主背包(快捷列塞滿)：自動補到快捷列，蓋完整道牆。
	 * 簡化：平地上一道 4 格長的牆；快捷列用木棍塞滿。
	 */
	private void buildWallFromMainInventory(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		// 佔滿快捷列 0–8，將建材放在主背包 slot 9(inventory.0)，驗證 build_wall 會自動補料到快捷列
		for (int i = 0; i < 9; i++) k.cmd("item replace entity @p hotbar." + i + " with minecraft:stick 1");
		k.cmd("item replace entity @p inventory.0 with minecraft:oak_fence 5");
		k.ctx.waitTicks(5);
		BlockPos from = c.north(4), to = from.east(3);
		var wall = k.ai.call(k.ctx, "build_wall", args("from", blockagent.game.Fmt.pos(from),
			"to", blockagent.game.Fmt.pos(to), "height", 1, "material", "oak_fence", "wait_sec", 20));
		boolean built = k.ctx.computeOnClient(mc -> {
			for (int x = from.getX(); x <= to.getX(); x++) {
				if (!mc.level.getBlockState(new BlockPos(x, from.getY(), from.getZ())).is(Blocks.OAK_FENCE)) return false;
			}
			return true;
		});
		check(wall.ok() && wall.text().contains("task_done: task=build_wall") && built,
			"建材在主背包時 build_wall 應自動換上快捷列並蓋完：" + wall.text());
		for (int x = from.getX(); x <= to.getX(); x++) {
			k.setBlock(new BlockPos(x, from.getY(), from.getZ()), Blocks.AIR.defaultBlockState());
		}
		System.out.println("[ok] build_wall 建材在主背包可自動補料並完成");
	}

	/**
	 * build_wall 預設清掉擋路的天然方塊(泥土、草方塊、石頭、草)再砌牆，同時保護朋友與自己的人造/天然材質方塊；
	 * 明確傳 clear_natural=false 時只填空格。
	 * 簡化：平地手動放泥土土丘模擬地形起伏，朋友木板由假玩家直接放置。
	 */
	private void buildWallClearsNaturalTerrain(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.give("minecraft:stone_bricks", 16);
		k.give("minecraft:oak_log", 1);
		k.give("minecraft:iron_shovel", 1);
		k.give("minecraft:iron_pickaxe", 1);
		k.ctx.waitTicks(5);

		BlockPos from = c.north(4).west(2), to = from.east(4);
		// col 0: 泥土 + 短草；col 1: 兩格高草方塊+泥土土丘；col 2: 朋友木板(受保護)；col 3: 自有原木(受保護)；col 4: 石頭
		k.setBlock(from, Blocks.DIRT.defaultBlockState());
		k.setBlock(from.above(), Blocks.SHORT_GRASS.defaultBlockState());
		k.setBlock(from.east(1), Blocks.GRASS_BLOCK.defaultBlockState());
		k.setBlock(from.east(1).above(), Blocks.DIRT.defaultBlockState());
		k.spawnFriend("Ming", c.east(2)).place(from.east(2), Blocks.OAK_PLANKS.defaultBlockState());
		BlockPos ownLog = from.east(3);
		var placedLog = k.ai.call(k.ctx, "place_block", args("item", "oak_log",
			"x", ownLog.getX(), "y", ownLog.getY(), "z", ownLog.getZ()));
		check(placedLog.ok(), "放置自有原木失敗：" + placedLog.text());
		k.setBlock(from.east(4), Blocks.STONE.defaultBlockState());
		k.ctx.waitTicks(5);

		var preview = k.ai.call(k.ctx, "build_wall", args("from", blockagent.game.Fmt.pos(from),
			"to", blockagent.game.Fmt.pos(to), "height", 2, "material", "stone_bricks", "dry_run", true));
		check(preview.ok() && preview.text().contains("dig=4") && preview.text().contains("blocked=2"),
			"build_wall 預覽應計入 4 格天然方塊清理與 2 格受保護方塊：" + preview.text());

		String wallRes = untilDone(k, k.ai.call(k.ctx, "build_wall", args("from", blockagent.game.Fmt.pos(from),
			"to", blockagent.game.Fmt.pos(to), "height", 2, "material", "stone_bricks", "wait_sec", 30)), 40);
		check(wallRes.contains("task_done: task=build_wall"), "build_wall 清理天然地形後應完工：" + wallRes);
		// BuilderProcess 依 client 預測放完最後一格就立刻送出 task_done，等幾個 tick 確保伺服端已落地封包
		k.ctx.waitTicks(3);
		String wallMismatch = k.server.computeOnServer(s -> {
			var lvl = s.overworld();
			for (int dx = 0; dx <= 4; dx++) {
				for (int dy = 0; dy < 2; dy++) {
					BlockPos p = from.offset(dx, dy, 0);
					var st = lvl.getBlockState(p);
					if (dx == 2 && dy == 0) {
						if (!st.is(Blocks.OAK_PLANKS)) return blockagent.game.Fmt.pos(p) + "=" + st;
					} else if (dx == 3 && dy == 0) {
						if (!st.is(Blocks.OAK_LOG)) return blockagent.game.Fmt.pos(p) + "=" + st;
					} else if (!st.is(Blocks.STONE_BRICKS)) {
						return blockagent.game.Fmt.pos(p) + "=" + st;
					}
				}
			}
			return "";
		});
		check(wallMismatch.isEmpty(), "城牆應清掉天然泥土/草/石頭並替換為石磚，且保留朋友木板與自有原木：" + wallMismatch + "；回傳=" + wallRes);

		// clear_natural=false：只填空格，保留天然泥土
		BlockPos keepFrom = c.south(4), keepTo = keepFrom.east(2);
		k.setBlock(keepFrom.east(1), Blocks.DIRT.defaultBlockState());
		k.ctx.waitTicks(4);
		String fillOnly = untilDone(k, k.ai.call(k.ctx, "build_wall", args("from", blockagent.game.Fmt.pos(keepFrom),
			"to", blockagent.game.Fmt.pos(keepTo), "height", 1, "material", "stone_bricks", "clear_natural", false, "wait_sec", 20)), 30);
		check(fillOnly.contains("task_done: task=build_wall") && fillOnly.contains("skipped=1"),
			"clear_natural=false 應跳過天然泥土並完成空格：" + fillOnly);
		k.ctx.waitTicks(3);
		String keepStates = k.server.computeOnServer(s -> {
			var lvl = s.overworld();
			var a = lvl.getBlockState(keepFrom);
			var b = lvl.getBlockState(keepFrom.east(1));
			var d = lvl.getBlockState(keepFrom.east(2));
			return a.is(Blocks.STONE_BRICKS) && b.is(Blocks.DIRT) && d.is(Blocks.STONE_BRICKS)
				? "" : a + " | " + b + " | " + d;
		});
		check(keepStates.isEmpty(), "clear_natural=false 應保留泥土只填兩端空格：" + keepStates + "；回傳=" + fillOnly);

		System.out.println("[ok] build_wall 預設清理天然方塊並支援 clear_natural=false");
	}

	/**
	 * break_block 的 tool_match：缺指定附魔回 MISSING_TOOL，指定 silk_touch 時用絲綢鎬。
	 * 簡化：附魔工具由伺服器直接給；冰磚用指令放在 2 格外。
	 */
	private void toolMatchBreak(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos icePos = c.east(2);
		k.setBlock(icePos, Blocks.PACKED_ICE.defaultBlockState());
		k.onServer(s -> {
			var p = k.me(s);
			var enchReg = s.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
			ItemStack plain = new ItemStack(Items.DIAMOND_PICKAXE);
			ItemStack silk = new ItemStack(Items.DIAMOND_PICKAXE);
			silk.enchant(enchReg.getOrThrow(Enchantments.SILK_TOUCH), 1);
			p.getInventory().add(plain);
			p.getInventory().add(silk);
		});
		k.ctx.waitTicks(4);

		var noMending = k.ai.call(k.ctx, "break_block",
			args("x", icePos.getX(), "y", icePos.getY(), "z", icePos.getZ(), "tool_match", "mending"));
		k.expectError(noMending, "MISSING_TOOL", "沒有修補工具應回 MISSING_TOOL");

		String brk = untilDone(k, k.ai.call(k.ctx, "break_block",
			args("x", icePos.getX(), "y", icePos.getY(), "z", icePos.getZ(), "tool_match", "silk_touch")), 25);
		check(brk.contains("broken"), "silk_touch break_block 應成功：" + brk);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(Items.DIAMOND_PICKAXE)
					&& st.getEnchantments().entrySet().stream().anyMatch(e -> e.getKey().getRegisteredName().endsWith("silk_touch"))) {
					return st.getDamageValue() == 1;
				}
			}
			return false;
		}), "應使用絲綢之觸鎬挖除冰磚");
		System.out.println("[ok] break_block tool_match(MISSING_TOOL / silk_touch)");
	}

	/**
	 * mine 指定 fortune 挖鑽石礦：前方石頭用普通鎬開路，時運鎬只消耗在目標鑽石礦上(最多 2 點耐久)。
	 * 簡化：附魔工具由伺服器直接給；石頭與鑽石礦用指令放在 2–3 格外。
	 */
	private void toolMatchMine(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.onServer(s -> {
			var p = k.me(s);
			var enchReg = s.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
			ItemStack plain = new ItemStack(Items.DIAMOND_PICKAXE);
			ItemStack fortune = new ItemStack(Items.DIAMOND_PICKAXE);
			fortune.enchant(enchReg.getOrThrow(Enchantments.FORTUNE), 3);
			p.getInventory().add(plain);
			p.getInventory().add(fortune);
		});
		BlockPos stone1 = c.west(2);
		BlockPos stone2 = c.west(2).above();
		BlockPos dia1 = c.west(3);
		BlockPos dia2 = c.west(3).above();
		k.setBlock(stone1, Blocks.STONE.defaultBlockState());
		k.setBlock(stone2, Blocks.STONE.defaultBlockState());
		k.setBlock(dia1, Blocks.DIAMOND_ORE.defaultBlockState());
		k.setBlock(dia2, Blocks.DIAMOND_ORE.defaultBlockState());
		k.ctx.waitTicks(4);

		String mined = untilDone(k, k.ai.call(k.ctx, "mine",
			args("block", "diamond_ore", "count", 2, "radius", 16, "tool_match", "fortune")), 25);
		check(mined.contains("mined=2/2"), "mine(fortune) 應挖完 2 格鑽石礦：" + mined);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			boolean diamonds = p.getInventory().countItem(Items.DIAMOND) >= 2;
			int fortuneDmg = -1;
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(Items.DIAMOND_PICKAXE)
					&& st.getEnchantments().entrySet().stream().anyMatch(e -> e.getKey().getRegisteredName().endsWith("fortune"))) {
					fortuneDmg = st.getDamageValue();
				}
			}
			return diamonds && fortuneDmg > 0 && fortuneDmg <= 2;
		}), "時運鎬應只用在鑽石礦(耐久損耗 1–2)且取得鑽石");

		k.setBlock(stone1, Blocks.AIR.defaultBlockState());
		k.setBlock(stone2, Blocks.AIR.defaultBlockState());
		k.setBlock(dia1, Blocks.AIR.defaultBlockState());
		k.setBlock(dia2, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] mine tool_match(fortune)");
	}

	/**
	 * 預設保護珍貴工具：快捷列有附魔鑽石鎬、主背包有普通鐵鎬時，未指定 tool_match 挖地獄岩改用鐵鎬，挖黑曜石才用鑽石鎬。
	 * 簡化：附魔鑽石鎬與鐵鎬由伺服器直接放進背包；地獄岩與黑曜石用指令放在 2 格外。
	 */
	private void preciousToolProtection(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.onServer(s -> {
			var p = k.me(s);
			var enchReg = s.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
			ItemStack enchDia = new ItemStack(Items.DIAMOND_PICKAXE);
			enchDia.enchant(enchReg.getOrThrow(Enchantments.EFFICIENCY), 4);
			p.getInventory().setItem(0, enchDia);
			p.getInventory().setItem(15, new ItemStack(Items.IRON_PICKAXE));
		});
		// 手上先拿著附魔鑽石鎬：第一下開挖前要換到鐵鎬那一格，換格沒先送到伺服器的話這一下會記在鑽石鎬上
		k.ctx.runOnClient(mc -> mc.player.getInventory().setSelectedSlot(0));
		k.ctx.waitTicks(2);
		BlockPos rack0 = c.east(2);
		BlockPos rack1 = c.west(2);
		BlockPos rack2 = c.west(2).above();
		k.setBlock(rack0, Blocks.NETHERRACK.defaultBlockState());
		k.setBlock(rack1, Blocks.NETHERRACK.defaultBlockState());
		k.setBlock(rack2, Blocks.NETHERRACK.defaultBlockState());
		k.ctx.waitTicks(4);

		String brkRack = untilDone(k, k.ai.call(k.ctx, "break_block",
			args("x", rack0.getX(), "y", rack0.getY(), "z", rack0.getZ())), 25);
		check(brkRack.contains("broken"), "預設挖地獄岩應成功：" + brkRack);
		String mineRack = untilDone(k, k.ai.call(k.ctx, "mine",
			args("block", "netherrack", "count", 2, "radius", 16)), 25);
		check(mineRack.contains("mined=2/2"), "預設 mine 地獄岩應成功：" + mineRack);
		String picks = k.server.computeOnServer(s -> {
			var p = k.me(s);
			StringBuilder found = new StringBuilder();
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(Items.IRON_PICKAXE)) found.append("iron@").append(i).append('=').append(st.getDamageValue()).append(' ');
				if (st.is(Items.DIAMOND_PICKAXE)) found.append("diamond@").append(i).append('=').append(st.getDamageValue()).append(' ');
			}
			return found.toString().strip();
		});
		check(picks.matches("(.* )?diamond@\\d+=0( .*)?") && picks.matches("(.* )?iron@\\d+=3( .*)?"),
			"挖地獄岩應優先用鐵鎬並讓附魔鑽石鎬無損：" + picks + " | " + brkRack + " | " + mineRack);

		k.cmd("tp @p " + TestKit.pos(c));
		k.setBlock(rack0, Blocks.OBSIDIAN.defaultBlockState());
		k.ctx.waitTicks(4);
		String brkObs = untilDone(k, k.ai.call(k.ctx, "break_block",
			args("x", rack0.getX(), "y", rack0.getY(), "z", rack0.getZ())), 25);
		check(brkObs.contains("broken"), "挖黑曜石應自動改用鑽石鎬：" + brkObs);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			int ironDmg = -1;
			int diaDmg = -1;
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(Items.IRON_PICKAXE)) ironDmg = st.getDamageValue();
				if (st.is(Items.DIAMOND_PICKAXE)) diaDmg = st.getDamageValue();
			}
			return ironDmg == 3 && diaDmg == 1;
		}), "挖黑曜石應使用附魔鑽石鎬(損耗 1)且不再耗損鐵鎬");
		k.setBlock(rack0, Blocks.AIR.defaultBlockState());
		k.setBlock(rack1, Blocks.AIR.defaultBlockState());
		k.setBlock(rack2, Blocks.AIR.defaultBlockState());
		System.out.println("[ok] 預設珍貴工具保護");
	}

	/**
	 * 圓石只在主背包時，goto 能拿出圓石上兩格高的坎，並保護快捷列的生存物資。
	 * 簡化：一格寬的基岩走廊排除繞道，石頭高台保留足夠跳躍空間。
	 */
	private void gotoBringsScaffoldToHotbar(TestKit k, BlockPos c) {
		// 兩格高要先補一格腳步。前、後各留行走空間；較低一側多留跳躍高度。
		int ledgeHeight = 2;
		int landingLength = 5;
		k.cmd("fill " + TestKit.pos(c.offset(-2, -1, -1)) + " " + TestKit.pos(c.offset(landingLength + 1, 5, 1)) + " minecraft:bedrock");
		k.cmd("fill " + TestKit.pos(c.west()) + " " + TestKit.pos(c.above(4)) + " minecraft:air");
		k.cmd("fill " + TestKit.pos(c.east()) + " " + TestKit.pos(c.offset(landingLength, ledgeHeight - 1, 0)) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(c.east().above(ledgeHeight)) + " " + TestKit.pos(c.offset(landingLength, 4, 0)) + " minecraft:air");

		List<Item> essentials = List.of(Items.IRON_PICKAXE, Items.IRON_SWORD, Items.TORCH, Items.COOKED_CHICKEN,
			Items.WATER_BUCKET, Items.BOW, Items.COPPER_TORCH, Items.SHEARS);
		int materialSlot = essentials.size();
		k.clearInventory();
		k.onServer(s -> {
			var p = k.me(s);
			for (int i = 0; i < essentials.size(); i++) p.getInventory().setItem(i, new ItemStack(essentials.get(i)));
			p.getInventory().setItem(materialSlot, new ItemStack(Items.OAK_PLANKS));
			p.getInventory().setItem(Inventory.SELECTION_SIZE, new ItemStack(Items.COBBLESTONE));
			p.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.SHIELD));
		});
		k.cmd("tp @p " + (c.getX() + 0.5) + " " + c.getY() + " " + (c.getZ() + 0.5) + " -90 0");
		check(k.waitUntil(20, mc -> mc.player.blockPosition().equals(c)
			&& mc.player.getInventory().getItem(Inventory.SELECTION_SIZE).is(Items.COBBLESTONE)), "要先同步玩家位置和主背包圓石");

		BlockPos goal = c.offset(landingLength, ledgeHeight, 0);
		String result = TestKit.untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(goal, 25)), 25);
		check(result.contains("arrived="), "應該墊上兩格高的坎抵達： " + result);
		k.onServer(s -> {
			var p = k.me(s);
			for (int i = 0; i < essentials.size(); i++) {
				check(p.getInventory().getItem(i).is(essentials.get(i)), "快捷列的生存物資應留在原位");
			}
			check(p.getOffhandItem().is(Items.SHIELD), "副手盾牌應留在原位");
			check(p.getInventory().getItem(Inventory.SELECTION_SIZE).is(Items.OAK_PLANKS), "應從可換的木板格取出主背包的圓石");
			var level = s.overworld();
			check(level.getBlockState(c).is(Blocks.COBBLESTONE) || level.getBlockState(c.west()).is(Blocks.COBBLESTONE),
				"應該在低側放下圓石墊腳");
			for (int x = 1; x <= landingLength; x++) {
				check(level.getBlockState(c.offset(x, ledgeHeight - 1, 0)).is(Blocks.STONE), "原有地板應保持完整");
			}
		});
	}

	/** 補圓石不打擾正在操作的容器或游標上的物品。 */
	private void scaffoldKeepsInventoryInput(TestKit k) {
		k.clearInventory();
		k.onServer(s -> {
			var p = k.me(s);
			p.getInventory().setItem(Inventory.SELECTION_SIZE, new ItemStack(Items.COBBLESTONE));
			p.openMenu(new SimpleMenuProvider((id, inv, _) -> ChestMenu.threeRows(id, inv), Component.literal("Scaffold test")));
		});
		check(k.waitUntil(40, mc -> mc.player.containerMenu instanceof ChestMenu
			&& mc.player.getInventory().getItem(Inventory.SELECTION_SIZE).is(Items.COBBLESTONE)), "測試容器和圓石要先同步");
		k.ctx.runOnClient(mc -> {
			check(!k.agent().hands.stageScaffold(mc, _ -> false), "容器開啟時不可交換圓石");
			check(mc.player.containerMenu instanceof ChestMenu, "應保留使用中的容器");
			mc.player.closeContainer();
		});
		k.ctx.waitTicks(4);
		k.ctx.runOnClient(mc -> {
			var menu = mc.player.inventoryMenu;
			check(mc.player.containerMenu == menu, "測試容器要先關閉");
			var carried = new ItemStack(Items.STICK);
			menu.setCarried(carried);
			try {
				check(!k.agent().hands.stageScaffold(mc, _ -> false), "游標有物品時不可交換圓石");
				check(menu.getCarried() == carried, "應保留游標物品");
				check(mc.player.getInventory().getItem(Inventory.SELECTION_SIZE).is(Items.COBBLESTONE), "圓石應留在主背包");
			} finally {
				menu.setCarried(ItemStack.EMPTY);
			}
		});
	}

	/**
	 * 快捷列塞滿不能挖的東西、主背包才有鎬：goto 要破牆時把鐵鎬換上快捷列來挖。
	 * 簡化：三面和屋頂是基岩，只剩一面地獄岩牆可以破；快捷列用不能挖的東西塞滿。
	 */
	private void gotoBreaksWallWithTool(TestKit k, BlockPos c) {
		// 快捷列塞滿非挖掘物品、主背包才有鐵鎬與石鎬時，goto 破牆開路也應自動把鐵鎬換上快捷列使用
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.onServer(s -> {
			var p = k.me(s);
			p.getInventory().setItem(0, new ItemStack(Items.IRON_BOOTS));
			p.getInventory().setItem(1, new ItemStack(Items.COOKED_MUTTON, 2));
			p.getInventory().setItem(2, new ItemStack(Items.IRON_SWORD));
			p.getInventory().setItem(3, new ItemStack(Items.STONE_SWORD));
			p.getInventory().setItem(4, new ItemStack(Items.SOUL_SOIL, 4));
			p.getInventory().setItem(5, new ItemStack(Items.FISHING_ROD));
			p.getInventory().setItem(6, new ItemStack(Items.COAL, 4));
			p.getInventory().setItem(7, new ItemStack(Items.COOKED_SALMON, 2));
			p.getInventory().setItem(8, new ItemStack(Items.OAK_PLANKS, 3));
			p.getInventory().setItem(14, new ItemStack(Items.STONE_PICKAXE));
			p.getInventory().setItem(15, new ItemStack(Items.IRON_PICKAXE));
			p.getInventory().setSelectedSlot(1);
		});
		// 用基岩圍起北/南/西與屋頂，只留東側一層地獄岩牆，強迫 goto 透過 Baritone 破牆通行
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				k.setBlock(c.offset(dx, 2, dz), Blocks.BEDROCK.defaultBlockState());
				if (dx == 0 && dz == 0) continue;
				BlockState wall = dx == 1 && dz == 0 ? Blocks.NETHERRACK.defaultBlockState() : Blocks.BEDROCK.defaultBlockState();
				k.setBlock(c.offset(dx, 0, dz), wall);
				k.setBlock(c.offset(dx, 1, dz), wall);
			}
		}
		k.ctx.waitTicks(4);

		BlockPos exitPos = c.east(3);
		String gotoWall = untilDone(k, k.ai.call(k.ctx, "goto",
			args("x", exitPos.getX(), "y", exitPos.getY(), "z", exitPos.getZ(), "range", 0)), 25);
		check(gotoWall.contains("arrived="), "goto 應穿過地獄岩牆抵達目標：" + gotoWall);
		check(k.server.computeOnServer(s -> {
			var p = k.me(s);
			int ironSlot = -1;
			int ironDmg = -1;
			int stoneDmg = -1;
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack st = p.getInventory().getItem(i);
				if (st.is(Items.IRON_PICKAXE)) {
					ironSlot = i;
					ironDmg = st.getDamageValue();
				} else if (st.is(Items.STONE_PICKAXE)) {
					stoneDmg = st.getDamageValue();
				}
			}
			return ironSlot >= 0 && ironSlot < 9 && ironDmg >= 2 && stoneDmg == 0;
		}), "goto 破牆開路應自動把主背包鐵鎬換上快捷列並使用(鐵鎬損耗 ≥ 2、石鎬無損)");
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				for (int dy = 0; dy <= 2; dy++) {
					k.setBlock(c.offset(dx, dy, dz), Blocks.AIR.defaultBlockState());
				}
			}
		}

		System.out.println("[ok] goto 破牆時把主背包的鐵鎬換上快捷列");
	}

	/**
	 * dig_tunnel 護欄：缺火把回 MISSING_MATERIALS(提示木炭)、無火把超過上限回 INVALID_ARGUMENT。
	 * 簡化：只給鑽石鎬、不放地形，檢查前置拒絕條件。
	 */
	private void digTunnelGuards(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.give("minecraft:diamond_pickaxe", 1);
		var noTorch = k.ai.call(k.ctx, "dig_tunnel", args("mode", "flat", "direction", "east", "length", 4, "torch_every", 8));
		k.expectError(noTorch, "MISSING_MATERIALS", "torch_every=8 無火把應回 MISSING_MATERIALS");
		check(noTorch.text().contains("charcoal"), "缺火把提示應提及木炭：" + noTorch.text());

		var tooLongUnlit = k.ai.call(k.ctx, "dig_tunnel", args("mode", "flat", "direction", "east", "length", TunnelPlanner.MAX_UNLIT_LENGTH + 1, "torch_every", 0));
		k.expectError(tooLongUnlit, "INVALID_ARGUMENT", "torch_every=0 超過無火把上限(" + TunnelPlanner.MAX_UNLIT_LENGTH + " 格)應回 INVALID_ARGUMENT");
		System.out.println("[ok] dig_tunnel 火把與長度護欄");
	}

	/**
	 * dig_tunnel 水平礦道：短距無火把回報沿途礦脈、自動插火把、遇 stop_on 礦脈/岩漿/他人方塊停下。
	 * 簡化：山是在平地上用石頭堆出來的長方體；礦、岩漿、別人的木板放在隧道正前方的固定格數，別人的木板是伺服器直接放的。
	 */
	private void digTunnelFlat(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.give("minecraft:diamond_pickaxe", 1);

		// 在平坦場地上方建造封閉石頭山體(超平坦地面為 y=-60，往上抬高避免撞到基岩 y=-64)
		BlockPos base = c.offset(0, 4, -10);
		k.onServer(s -> {
			var lvl = s.overworld();
			for (int dx = -1; dx <= 14; dx++) {
				for (int dy = -3; dy <= 4; dy++) {
					for (int dz = -2; dz <= 2; dz++) {
						lvl.setBlockAndUpdate(base.offset(dx, dy, dz), Blocks.STONE.defaultBlockState());
					}
				}
			}
			lvl.setBlockAndUpdate(base, Blocks.AIR.defaultBlockState());
			lvl.setBlockAndUpdate(base.above(), Blocks.AIR.defaultBlockState());
			// 第 2 格北牆放鐵礦(測 ores=)、第 6 格放鑽石礦(第 4 格插火把後遇鑽石停下)、第 8 格放岩漿、第 10 格放他人木板
			lvl.setBlockAndUpdate(base.offset(2, 0, -1), Blocks.IRON_ORE.defaultBlockState());
			lvl.setBlockAndUpdate(base.offset(6, 0, 0), Blocks.DIAMOND_ORE.defaultBlockState());
			lvl.setBlockAndUpdate(base.offset(8, 0, 0), Blocks.LAVA.defaultBlockState());
			lvl.setBlockAndUpdate(base.offset(10, 0, 0), Blocks.OAK_PLANKS.defaultBlockState());
		});
		k.cmd("tp @p " + base.getX() + " " + base.getY() + " " + base.getZ());
		k.ctx.waitTicks(6);

		String unlit = untilDone(k, k.ai.call(k.ctx, "dig_tunnel",
			args("mode", "flat", "direction", "east", "length", 3, "torch_every", 0)), 25);
		check(unlit.contains("dug=3/3") && unlit.contains("unlit=") && unlit.contains("iron_ore"),
			"無火把短距 3 格應回報 dug=3/3、unlit= 與 iron_ore：" + unlit);

		k.give("minecraft:torch", 8);
		k.ctx.waitTicks(4);
		String stopOre = untilDone(k, k.ai.call(k.ctx, "dig_tunnel",
			args("mode", "flat", "direction", "east", "length", 6, "torch_every", 1, "stop_on", "diamond_ore")), 25);
		check(stopOre.contains("stopped=ore") && stopOre.contains("diamond_ore"),
			"stop_on=diamond_ore 應在動鎬前停下：" + stopOre);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(base.offset(6, 0, 0)).is(Blocks.DIAMOND_ORE)),
			"鑽石礦應完整保留未被盲挖");
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(base.offset(4, 0, 0)).is(Blocks.TORCH)),
			"封閉暗礦道應在第 4 格自動插下火把：" + stopOre);

		k.setBlock(base.offset(6, 0, 0), Blocks.STONE.defaultBlockState());
		k.ctx.waitTicks(4);
		String stopLava = untilDone(k, k.ai.call(k.ctx, "dig_tunnel",
			args("mode", "flat", "direction", "east", "length", 6, "torch_every", 4)), 25);
		check(stopLava.contains("stopped=hazard") && stopLava.contains("hazard=lava"),
			"遇岩漿應事前安全停下：" + stopLava);

		k.setBlock(base.offset(8, 0, 0), Blocks.STONE.defaultBlockState());
		k.ctx.waitTicks(4);
		var hitPlanks = k.ai.call(k.ctx, "dig_tunnel",
			args("mode", "flat", "direction", "east", "length", 6, "torch_every", 4));
		String plankText = TestKit.untilEnds(k, hitPlanks.text(), 20);
		check(plankText.contains("RULE_PROTECTED_BLOCK"),
			"遇他人方塊應以 RULE_PROTECTED_BLOCK 停下：" + plankText);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(base.offset(10, 0, 0)).is(Blocks.OAK_PLANKS)),
			"他人橡木板應保持完整");

		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("fill " + TestKit.pos(base.offset(-1, -3, -2)) + " " + TestKit.pos(base.offset(14, 4, 2)) + " minecraft:air");
		System.out.println("[ok] dig_tunnel 水平礦道與遇礦/岩漿/保護方塊停下");
	}

	/**
	 * dig_tunnel 遇到礫石回填會再挖；挖到一半被接手、人被帶回起點，交還後走回隧道位置接著挖完。
	 * 簡化：石頭山體用指令堆出，礫石是疊在第 2 格頭頂上方的 3 格；接手用暫停任務、傳送回起點來模擬。
	 */
	private void digTunnelRefillAndTakeover(TestKit k, BlockPos c) {
		k.clearInventory();
		k.give("minecraft:diamond_pickaxe", 1);
		BlockPos base = c.offset(0, 4, -10);
		BlockPos gravelCell = base.offset(2, 0, 0);
		k.cmd("fill " + TestKit.pos(base.offset(-1, -3, -2)) + " " + TestKit.pos(base.offset(8, 6, 2)) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(base) + " " + TestKit.pos(base.above()) + " minecraft:air");
		k.cmd("fill " + TestKit.pos(gravelCell.above(2)) + " " + TestKit.pos(gravelCell.above(4)) + " minecraft:gravel");
		k.cmd("tp @p " + TestKit.pos(base));
		k.ctx.waitTicks(6);
		k.agent().events.drainAll();

		var dig = k.ai.call(k.ctx, "dig_tunnel", args("mode", "flat", "direction", "east", "length", 5, "torch_every", 0, "wait_sec", 0));
		check(dig.ok(), "dig_tunnel 沒能開始：" + dig.text());
		check(k.waitUntil(400, mc -> mc.player.getX() > base.getX() + 3 && k.agent().tasks.suspend()), "應該在挖過礫石那一格之後被接手");
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(gravelCell).isAir() && s.overworld().getBlockState(gravelCell.above()).isAir()),
			"掉下來的礫石應該都挖掉了才往前走");
		k.cmd("tp @p " + TestKit.pos(base));
		k.ctx.waitTicks(10);
		k.ctx.runOnClient(mc -> k.agent().tasks.resume());
		String result = TestKit.untilEnds(k, dig.text(), 30);
		double endX = k.ctx.computeOnClient(mc -> mc.player.getX());
		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("fill " + TestKit.pos(base.offset(-1, -3, -2)) + " " + TestKit.pos(base.offset(8, 6, 2)) + " minecraft:air");
		check(result.contains("task_done: task=dig_tunnel") && result.contains("dug=5/5"), "交還後應該走回隧道位置挖完 5 格：" + result);
		check(Math.abs(endX - (base.getX() + 5.5)) < 0.5, "挖完應該站在第 5 格：x=" + fmtD(endX));
		System.out.println("[ok] dig_tunnel 礫石回填會再挖，被接手帶走後走回來接著挖完");
	}

	/**
	 * dig_tunnel 規劃後才落進下一格的礫石：直接往前頂進不去，改交給真的導航挖開走進去，接著照常挖完下一步。
	 * <p>只有「障礙」走得到改用導航這條路：下一步要挖的格子在規劃時就記下，規劃時是空的、之後才有東西掉進來的格子任務自己不挖。
	 * 「落差」走不到：落腳處底下空了在規劃時就停下回報 {@code gap_at}、{@code drop_at}，不會走進去；下半磚的地板算已經到了。
	 * <p>簡化：第 1 步的兩格事先挖空；礫石是用指令生成、先不受重力的落下方塊，放在第 1 步腳下那格，任務開始後才讓它掉下來，
	 * 規劃時那一格是空的，走進去前任務等它落定。第 2 步是石頭，照常直接挖。導航有沒有接手從 Baritone 有沒有在跑看。
	 */
	private void digTunnelGravelAfterPlanning(TestKit k, BlockPos c) {
		k.clearInventory();
		k.give("minecraft:diamond_pickaxe", 1);
		BlockPos base = c.offset(0, 4, 10);
		BlockPos first = base.east();
		k.cmd("fill " + TestKit.pos(base.offset(-1, -3, -2)) + " " + TestKit.pos(base.offset(5, 5, 2)) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(base) + " " + TestKit.pos(first.above()) + " minecraft:air");
		k.cmd("tp @p " + TestKit.pos(base));
		k.ctx.waitTicks(6);
		k.cmd(String.format(java.util.Locale.ROOT, "summon minecraft:falling_block %.1f %.1f %.1f {BlockState:\"minecraft:gravel\",Time:1,NoGravity:1b,Tags:[\"tunnel_gravel\"]}",
			first.getX() + 0.5, first.getY() + 0.6, first.getZ() + 0.5));
		k.ctx.waitTicks(2);
		k.agent().events.drainAll();
		int mark = mark(k);

		var dig = k.ai.call(k.ctx, "dig_tunnel", args("mode", "flat", "direction", "east", "length", 2, "torch_every", 0, "wait_sec", 0));
		check(dig.ok(), "dig_tunnel 沒能開始：" + dig.text());
		k.cmd("data merge entity @e[type=minecraft:falling_block,tag=tunnel_gravel,limit=1] {NoGravity:0b}");
		boolean navUsed = false;
		boolean ended = false;
		for (int t = 0; t < 400 && !ended; t++) {
			navUsed |= k.ctx.computeOnClient(mc -> k.agent().nav.state().active());
			ended = !k.ctx.computeOnClient(mc -> k.agent().tasks.hasActiveTask());
			k.ctx.waitTick();
		}
		String result = TestKit.untilEnds(k, dig.text(), 5);
		double endX = k.ctx.computeOnClient(mc -> mc.player.getX());
		boolean cleared = k.server.computeOnServer(s -> s.overworld().getBlockState(first).isAir());
		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("fill " + TestKit.pos(base.offset(-1, -3, -2)) + " " + TestKit.pos(base.offset(5, 5, 2)) + " minecraft:air");
		boolean done = ended && result.contains("task_done: task=dig_tunnel") && result.contains("dug=2/2");
		// 失敗時印出當次行動記錄
		if (!done || !navUsed || !cleared) System.out.println(since(k, mark));
		check(done, "應該挖完 2 步：" + result);
		check(navUsed, "礫石擋住第 1 步時應該改交給導航：" + result);
		check(cleared, "落下的礫石應該被挖開");
		check(Math.abs(endX - (base.getX() + 2.5)) < 0.5, "挖完應該站在第 2 步：x=" + fmtD(endX));
		System.out.println("[ok] dig_tunnel 規劃後落下的礫石交給導航挖開走進去，接著挖完");
	}

	/**
	 * dig_tunnel 階梯下挖至 target_y：精準挖 3 步後停在目標座標。
	 * 簡化：石頭山體在平地上方用指令堆出，保留離基岩的安全距離。
	 */
	private void digTunnelStairs(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.give("minecraft:diamond_pickaxe", 1);
		k.give("minecraft:torch", 8);

		BlockPos stairStart = c.offset(-10, 6, -10);
		k.onServer(s -> {
			var lvl = s.overworld();
			for (int dx = -1; dx <= 6; dx++) {
				for (int dy = -5; dy <= 3; dy++) {
					for (int dz = -2; dz <= 2; dz++) {
						lvl.setBlockAndUpdate(stairStart.offset(dx, dy, dz), Blocks.STONE.defaultBlockState());
					}
				}
			}
			lvl.setBlockAndUpdate(stairStart, Blocks.AIR.defaultBlockState());
			lvl.setBlockAndUpdate(stairStart.above(), Blocks.AIR.defaultBlockState());
		});
		k.cmd("tp @p " + stairStart.getX() + " " + stairStart.getY() + " " + stairStart.getZ());
		k.ctx.waitTicks(6);

		int targetY = stairStart.getY() - 3;
		String stairs = untilDone(k, k.ai.call(k.ctx, "dig_tunnel",
			args("mode", "stairs_down", "direction", "east", "length", 10, "target_y", targetY, "torch_every", 2)), 25);
		check(stairs.contains("dug=3/3") && stairs.contains("stopped=completed"),
			"階梯下挖應精準挖 3 步到達 target_y：" + stairs);
		check(!stairs.contains("torch_missing"), "階梯上插下的火把都應確認為自己的：" + stairs);
		check(k.server.computeOnServer(s -> k.me(s).blockPosition().equals(stairStart.offset(3, -3, 0))),
			"玩家應位於階梯終點座標");

		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("fill " + TestKit.pos(stairStart.offset(-1, -5, -2)) + " " + TestKit.pos(stairStart.offset(6, 3, 2)) + " minecraft:air");
		System.out.println("[ok] dig_tunnel 階梯下挖");
	}

	/**
	 * 走過兩側地板是岩漿的步道：走到，途中沒碰到岩漿、沒著火。
	 * 簡化：岩漿是平地地板上兩排各 6 格的源頭，四周是石頭，不會流；用 tp 放到起點。
	 */
	private void gotoPastLava(TestKit k, BlockPos c) {
		BlockPos base = c.offset(-6, 0, -6);
		for (int dx = -4; dx <= 1; dx++) {
			k.setBlock(base.offset(dx, -1, 1), Blocks.LAVA.defaultBlockState());
			k.setBlock(base.offset(dx, -1, -1), Blocks.LAVA.defaultBlockState());
		}
		k.cmd("tp @p " + TestKit.pos(base.offset(-6, 0, 0)));
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		String walk = walkUnburnt(k, base.offset(3, 0, 0), 25);
		for (int dx = -4; dx <= 1; dx++) {
			k.setBlock(base.offset(dx, -1, 1), Blocks.STONE.defaultBlockState());
			k.setBlock(base.offset(dx, -1, -1), Blocks.STONE.defaultBlockState());
		}
		k.cmd("tp @p " + TestKit.pos(c));
		check(walk.isEmpty(), "走過岩漿步道：" + walk);
		System.out.println("[ok] 走過岩漿步道，沒碰到岩漿、沒著火");
	}

	/**
	 * 路中間有一根 2 格高的岩漿柱(像岩漿瀑布)：走到，途中沒碰到岩漿、沒著火。
	 * 簡化：岩漿柱是兩格岩漿源，用 tick freeze 凍住不流(真的岩漿瀑布會一直往下流、往旁邊漫)；用 tp 放到起點。
	 */
	private void gotoAroundLavaColumn(TestKit k, BlockPos c) {
		BlockPos pillar = c.offset(0, 0, 6);
		k.cmd("tick freeze");
		k.setBlock(pillar, Blocks.LAVA.defaultBlockState());
		k.setBlock(pillar.above(), Blocks.LAVA.defaultBlockState());
		k.cmd("tp @p " + TestKit.pos(pillar.offset(-4, 0, 0)));
		k.ctx.waitTicks(20);
		k.agent().events.drainAll();
		String walk = walkUnburnt(k, pillar.offset(4, 0, 0), 15);
		k.setBlock(pillar, Blocks.AIR.defaultBlockState());
		k.setBlock(pillar.above(), Blocks.AIR.defaultBlockState());
		k.cmd("tick unfreeze");
		k.cmd("tp @p " + TestKit.pos(c));
		check(walk.isEmpty(), "繞過岩漿柱：" + walk);
		System.out.println("[ok] 繞過岩漿柱，沒碰到岩漿、沒著火");
	}

	/** goto 到 to，每 tick 看有沒有碰到岩漿或著火；全部做到回傳空字串，否則回傳哪裡不對。 */
	private String walkUnburnt(TestKit k, BlockPos to, int maxSec) {
		var go = k.ai.call(k.ctx, "goto", args("x", to.getX(), "y", to.getY(), "z", to.getZ(), "wait_sec", 0));
		if (!go.ok()) return "goto 沒能開始：" + go.text();
		boolean[] lava = {false}, fire = {false};
		k.waitUntil(20 * maxSec, mc -> {
			lava[0] |= mc.player.isInLava();
			fire[0] |= mc.player.isOnFire();
			return !k.agent().tasks.hasActiveTask();
		});
		String end = k.ctx.computeOnClient(mc -> mc.player.blockPosition().toShortString());
		boolean arrived = k.ctx.computeOnClient(mc -> mc.player.blockPosition().distManhattan(to) <= 1);
		StringBuilder bad = new StringBuilder();
		if (!arrived) bad.append("沒走到(停在 ").append(end).append(")；");
		if (lava[0]) bad.append("碰到岩漿；");
		if (fire[0]) bad.append("著火；");
		if (bad.length() > 0) bad.append('\n').append(k.ai.call(k.ctx, "wait_events", args("max_wait_sec", 1)).text());
		return bad.toString();
	}

	/** 不會受傷的摔落高度(26.3 javap LivingEntity.calculateFallDamage：摔落距離扣掉 safe_fall_distance 3 才算傷害)。 */
	private static final double SAFE_DROP = 3.0;
	/** 浮在水面上出發試幾趟(設計取捨：五座村莊的觀察裡約 10 趟水面出發有 1 趟出錯，12 趟大致碰得到一次)。 */
	private static final int FLOAT_STARTS = 12;

	/**
	 * 從 6 格高的土台頂走到地面：到得了，途中一次沒有摔超過 3 格、沒有受傷(直接跳下去會摔 6 格、扣 3 點血)。
	 * 簡化：土台是 3×3 實心泥土，身上只有一把鐵鏟、沒有可以墊腳的方塊；用 tp 放到台頂。
	 */
	private void gotoKeepsFallLimit(TestKit k, BlockPos c) {
		BlockPos foot = c.offset(-8, 0, -8);
		int height = 6;
		k.cmd("fill " + TestKit.pos(foot.offset(-1, 0, -1)) + " " + TestKit.pos(foot.offset(1, height - 1, 1)) + " minecraft:dirt");
		k.clearInventory();
		k.give("minecraft:iron_shovel", 1);
		k.cmd("tp @p " + TestKit.pos(foot.above(height)));
		check(k.waitUntil(40, mc -> mc.player.onGround() && mc.player.blockPosition().equals(foot.above(height))), "要先站上台頂");
		float hpBefore = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		k.agent().events.drainAll();
		BlockPos to = foot.offset(5, 0, 0);
		var go = k.ai.call(k.ctx, "goto", gotoArgs(to, 0));
		check(go.ok(), "goto 沒能開始：" + go.text());
		// 每次離地後往下掉了多少：落地時歸零
		double[] top = {Double.NaN}, worstDrop = {0};
		k.waitUntil(20 * 40, mc -> {
			if (mc.player.onGround()) top[0] = mc.player.getY();
			else if (!Double.isNaN(top[0])) worstDrop[0] = Math.max(worstDrop[0], top[0] - mc.player.getY());
			return !k.agent().tasks.hasActiveTask();
		});
		String result = TestKit.untilEnds(k, go.text(), 5);
		float hpAfter = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		k.cmd("fill " + TestKit.pos(foot.offset(-1, 0, -1)) + " " + TestKit.pos(foot.offset(1, height, 1)) + " minecraft:air");
		k.cmd("tp @p " + TestKit.pos(c));
		check(result.contains("task_done: task=goto") && result.contains("arrived="), "應該從台頂走到地面：" + result);
		check(worstDrop[0] <= SAFE_DROP + 0.01 && hpAfter >= hpBefore,
			"下台途中不該摔超過 " + fmtD(SAFE_DROP) + " 格：最多一次掉了 " + fmtD(worstDrop[0]) + " 格，血量 " + hpBefore + " -> " + hpAfter);
		System.out.println("[ok] 從 6 格高的土台下到地面，最多一次掉 " + fmtD(worstDrop[0]) + " 格、沒受傷");
	}

	/**
	 * 沿著土徑走到目的地旁邊一格：土徑頂面比整格矮一點(0.9375)，人站在上面時 {@code blockPosition()} 落在土徑那一格，
	 * 導航認定的腳位在它上面那一格。兩種算法差一格高度，{@code range=1} 時不該因此算成沒到。
	 * 簡化：土徑是鋪在場地地板上的一條 3 格寬、12 格長的平台；用 tp 放到起點。
	 */
	private void gotoArrivesOnDirtPath(TestKit k, BlockPos c) {
		BlockPos from = c.offset(-10, 0, 6), to = c.offset(1, 0, 6);
		String strip = TestKit.pos(from.offset(0, 0, -1)) + " " + TestKit.pos(to.offset(0, 0, 1));
		k.cmd("fill " + strip + " minecraft:dirt_path");
		k.cmd("tp @p " + TestKit.pos(from.above()));
		check(k.waitUntil(40, mc -> mc.player.onGround() && mc.player.blockPosition().equals(from)), "要先站上土徑(blockPosition 在土徑那一格)");
		k.agent().events.drainAll();
		BlockPos target = to.above();
		var go = k.ai.call(k.ctx, "goto", args("x", target.getX(), "y", target.getY(), "z", target.getZ(), "range", 1, "wait_sec", 0));
		check(go.ok(), "goto 沒能開始：" + go.text());
		k.waitUntil(20 * 30, mc -> !k.agent().tasks.hasActiveTask());
		String result = TestKit.untilEnds(k, go.text(), 5);
		BlockPos stopped = k.ctx.computeOnClient(mc -> mc.player.blockPosition());
		BlockPos feet = k.ctx.computeOnClient(mc -> k.agent().nav.feet());
		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("fill " + strip + " minecraft:air");
		check(result.contains("task_done: task=goto") && result.contains("arrived="),
			"沿土徑走到目的地旁邊應算抵達：停在 " + stopped.toShortString() + "(導航腳位 " + feet.toShortString() + ")，目的地 " + target.toShortString() + "：" + result);
		System.out.println("[ok] 沿土徑走到目的地旁邊算抵達：停在 " + stopped.toShortString() + "，導航腳位 " + feet.toShortString());
	}

	/**
	 * 浮在深水水面上出發：人在水面上下浮動，有時腳位會算到水面上方那格空氣，算路的起點要落在水裡，不能因此算不出路。
	 * 浮動的時機不固定，所以從池心到池邊來回 {@link #FLOAT_STARTS} 趟，每一趟都要上得了岸。
	 * 簡化：池子是石台裡挖出來的 9×9、深 3 格的水槽，池邊是 3 格寬的石台；先用只給水平座標的 goto 游到池心。
	 */
	private void gotoFromFloatingOnDeepWater(TestKit k, BlockPos c) {
		BlockPos pool = c.offset(-10, 0, -10);
		String block = TestKit.pos(pool.offset(-7, 0, -7)) + " " + TestKit.pos(pool.offset(7, 2, 7));
		k.cmd("fill " + block + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(pool.offset(-4, 0, -4)) + " " + TestKit.pos(pool.offset(4, 2, 4)) + " minecraft:water");
		BlockPos rim = pool.offset(6, 3, 0);
		k.cmd("tp @p " + TestKit.pos(rim));
		check(k.waitUntil(40, mc -> mc.player.onGround()), "要先站上池邊");
		String failure = null;
		for (int i = 1; i <= FLOAT_STARTS && failure == null; i++) {
			var in = k.ai.call(k.ctx, "goto", args("x", pool.getX(), "z", pool.getZ(), "range", 1, "wait_sec", 30));
			if (!in.ok() || !in.text().contains("task_done: task=goto")) failure = "第 " + i + " 趟游不到池心：" + in.text();
			// 每趟多等幾個 tick，讓出發時浮動的相位不同
			k.ctx.waitTicks(i);
			if (failure != null) break;
			var out = k.ai.call(k.ctx, "goto", args("x", rim.getX(), "y", rim.getY(), "z", rim.getZ(), "range", 1, "wait_sec", 30));
			if (!out.ok() || !out.text().contains("task_done: task=goto")) failure = "第 " + i + " 趟從池心上不了岸：" + out.text();
		}
		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("fill " + block + " minecraft:air");
		check(failure == null, "浮在深水水面上出發應該都上得了岸：" + failure);
		System.out.println("[ok] 浮在深水水面上出發 " + FLOAT_STARTS + " 趟都上得了岸");
	}

	/**
	 * goto 走到一半被接手：人停下來；交還後接著走到目的地。
	 * 簡化：「被接手」是直接呼叫 tasks.suspend/resume 模擬反射接手，沒有真的反射；平地直線 14 格；用 tp 放到起點。
	 */
	private void gotoContinuesAfterTakeover(TestKit k, BlockPos c) {
		BlockPos from = c.offset(-7, 0, 3), to = c.offset(7, 0, 3);
		k.cmd("tp @p " + TestKit.pos(from));
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		var go = k.ai.call(k.ctx, "goto", gotoArgs(to, 0));
		check(go.ok(), "goto 沒能開始：" + go.text());
		check(k.waitUntil(200, mc -> mc.player.getX() > c.getX() - 2 && k.agent().tasks.suspend()), "應該在走到一半時被接手");
		k.ctx.waitTicks(10);
		double heldAt = k.ctx.computeOnClient(mc -> mc.player.getX());
		k.ctx.waitTicks(20);
		double drift = Math.abs(k.ctx.computeOnClient(mc -> mc.player.getX()) - heldAt);
		check(heldAt < to.getX() - 2 && drift < 0.1, "被接手期間不該自己往前走：停在 x=" + fmtD(heldAt) + "，又動了 " + fmtD(drift) + " 格");
		k.ctx.runOnClient(mc -> k.agent().tasks.resume());
		String result = TestKit.untilEnds(k, go.text(), 20);
		k.cmd("tp @p " + TestKit.pos(c));
		check(result.contains("task_done: task=goto") && result.contains("arrived="), "交還後應該接著走到目的地：" + result);
		System.out.println("[ok] goto 走到一半被接手時停下，交還後走到目的地");
	}

	/**
	 * 跟隨到不了的樓層：回報 PATH_BLOCKED 和高度差。
	 * 簡化：朋友是浮在 4 格高空中、沒有重力的假玩家，下面沒有方塊，不是真的樓層。
	 */
	private void followUnreachableFloor(TestKit k, BlockPos c) {
		TestKit.Friend friend = k.spawnFriend("Ming", c.east(2));
		k.onServer(s -> friend.player.setNoGravity(true));
		k.onServer(s -> friend.player.snapTo(c.getX() + 0.5, c.getY() + 4, c.getZ() + 0.5));
		k.ctx.waitTicks(5);
		k.clearInventory();
		var follow = k.ai.call(k.ctx, "follow", args("player", friend.name, "distance", 2, "max_sec", 15));
		String text = TestKit.untilEnds(k, follow.text(), 18);
		check(text.contains("code=PATH_BLOCKED") && text.contains("delta_y="), "不可達的樓層應回報高度差：" + text);
		System.out.println("[ok] 跟隨到不了的樓層回報高度差");
	}

	/**
	 * 戶外淺水裡 goto 上岸：從水源中央、水流中、低窪水窪都上得了岸，中途可停；有屋頂的起點照舊尋路。
	 * 簡化：水是平地上一格水源流出來的淺水；水窪是挖出來的 5×5 凹槽；「屋頂」只是頭上 3 格的一塊石頭；用 tp 放進水裡。
	 */
	private void outdoorWaterGoto(TestKit k, BlockPos c) {
		k.flatArena(c, 24);
		k.cmd("time set 1000");
		BlockPos source = c.south(14);
		k.setBlock(source, Blocks.WATER.defaultBlockState());
		check(k.waitUntil(180, mc -> mc.level.getFluidState(source.east(7)).is(FluidTags.WATER)),
			"測試場地的水還未流到岸邊");

		BlockPos destination = source.east(10);
		teleport(k, source);
		var started = k.ai.call(k.ctx, "goto", gotoArgs(destination, 0));
		check(started.ok() && k.waitUntil(100, mc -> mc.options.keyUp.isDown()),
			"站在水源中央應啟動上岸流程：" + started.text());
		check(k.ai.call(k.ctx, "stop").ok(), "應可中斷上岸");
		check(k.ctx.computeOnClient(mc -> !mc.options.keyUp.isDown() && !mc.options.keyJump.isDown()),
			"停止後要放開移動鍵");

		assertGotoFrom(k, source, destination);
		assertGotoFrom(k, source.east(2), destination);
		assertGotoFrom(k, source.east(7), destination);

		// 低一格的淺水窪，水流格四周有高一格的岸。
		BlockPos dip = c.north(12);
		k.cmd("fill " + TestKit.pos(dip.offset(-6, 0, -6)) + " " + TestKit.pos(dip.offset(6, 0, 6)) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(dip.offset(-2, 0, -2)) + " " + TestKit.pos(dip.offset(2, 0, 2)) + " minecraft:air");
		k.setBlock(dip, Blocks.WATER.defaultBlockState());
		check(k.waitUntil(100, mc -> mc.level.getFluidState(dip.east(2)).is(FluidTags.WATER)), "水窪尚未形成");
		assertGotoFrom(k, dip, dip.east(5).above());

		// 屋內積水也能原生從水流游出抵達
		k.setBlock(source.above(3), Blocks.STONE.defaultBlockState());
		teleport(k, source);
		check(k.waitUntil(20, mc -> !mc.level.canSeeSky(source.above())), "測試起點應被遮蔽");
		var covered = k.ai.call(k.ctx, "goto", gotoArgs(destination, 15));
		check(covered.ok() && covered.text().contains("task_done: task=goto") && k.myPos().equals(destination),
			"有屋頂的起點應原生游出抵達：" + covered.text());
		System.out.println("[ok] 室外淺水可從水源中央、水流中與較高的岸上岸，停止後放開按鍵");
	}

	/** 原版水槽有換氣空間、無可走上岸路線。基岩隔離地形，讓案例只檢查尋路失敗後的回報。 */
	private void gotoTrappedInWater(TestKit k, BlockPos c) {
		var destination = c.east(4);
		enterClosedWaterPit(k, c);

		var result = k.ai.call(k.ctx, "goto", gotoArgs(destination, 8));
		checkWaterExitFailure(result.text());
	}

	/**
	 * 水流裡的安全靠近(第 5.5 期)：原路能退、須繞回、無法確認回程三種佈置。
	 * 簡化：東側封閉基岩水池大到搜尋額度內查不完，觸發先安全靠近；西側為 1 格深真實水流渠道與下層半磚高台。
	 */
	private void gotoWaterFlowApproach(TestKit k, BlockPos c) {
		k.flatArena(c, 24);
		k.clearInventory();
		k.cmd("time set 1000");

		// 東側封閉基岩水池(內 18×17×15 = 4,590 格水)：目標在池內，水道東端 (c+8, y, 0) 離目標最近(8 格)
		BlockPos target = c.offset(16, 2, 0);
		BlockState bedrock = Blocks.BEDROCK.defaultBlockState();
		BlockState water = Blocks.WATER.defaultBlockState();
		BlockState stone = Blocks.STONE.defaultBlockState();
		BlockState air = Blocks.AIR.defaultBlockState();
		BlockState bottomSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
		k.onServer(s -> {
			var lvl = s.overworld();
			for (int dx = 9; dx <= 28; dx++) {
				for (int dy = 0; dy <= 16; dy++) {
					for (int dz = -9; dz <= 9; dz++) {
						boolean shell = dx == 9 || dx == 28 || dy == 0 || dy == 16 || dz == -9 || dz == 9;
						lvl.setBlock(c.offset(dx, dy, dz), shell ? bedrock : water, 2);
					}
				}
			}
		});
		try {
			// 1) 原路能退：水道下沉 1 格(y-1)、兩側 3 格高石壁(y..y+2)，乾燥起點 c 不被水溢流沖離；順流靠近後以 PATH_BLOCKED 結案，再逆流游回起點
			k.onServer(s -> {
				var lvl = s.overworld();
				for (int dx = 1; dx <= 8; dx++) {
					lvl.setBlockAndUpdate(c.offset(dx, -2, 0), stone);
					lvl.setBlockAndUpdate(c.offset(dx, -1, 0), air);
					for (int dy = 0; dy <= 2; dy++) {
						lvl.setBlockAndUpdate(c.offset(dx, dy, -1), stone);
						lvl.setBlockAndUpdate(c.offset(dx, dy, 1), stone);
					}
				}
				lvl.setBlockAndUpdate(c.offset(1, -1, 0), water);
			});
			check(k.waitUntil(180, mc -> mc.level.getFluidState(c.offset(8, -1, 0)).is(FluidTags.WATER)),
				"下沉水道的水流尚未流到盡頭");
			teleport(k, c);
			int m1 = mark(k);
			String r1 = untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(target, 25)), 25);
			check(!r1.contains("task_done:") && r1.contains("code=PATH_BLOCKED"),
				"水流原路能退不應誤報抵達且應回報 PATH_BLOCKED：" + r1);
			String log1 = since(k, m1);
			check(log1.contains("source=approach"), "原路能退應進入先安全靠近：" + log1);
			check(k.myPos().getX() >= c.getX() + 5,
				"原路能退應順水流靠近目標：停在 " + k.myPos() + "，紀錄：" + log1);
			String back1 = untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(c, 20)), 20);
			check(back1.contains("task_done: task=goto") && k.myPos().distManhattan(c) <= 1,
				"停在水道後應能原路游回起點：" + back1 + "，位置：" + k.myPos());

			// 2) 須繞回：站在半磚高台(頂高 y+1.5)往東下到水道(y)，高台底座擋住西端不溢水；直接游不回高台，南側留 1 格高石岸與步道繞回
			k.onServer(s -> {
				var lvl = s.overworld();
				for (int dx = 1; dx <= 8; dx++) {
					lvl.setBlockAndUpdate(c.offset(dx, -1, 0), stone);
					lvl.setBlockAndUpdate(c.offset(dx, 0, 0), air);
				}
				for (int dx = -1; dx <= 0; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						lvl.setBlockAndUpdate(c.offset(dx, 0, dz), stone);
						lvl.setBlockAndUpdate(c.offset(dx, 1, dz), bottomSlab);
					}
				}
				lvl.setBlockAndUpdate(c.offset(1, 0, 0), water);
				lvl.setBlockAndUpdate(c.offset(2, 1, 1), air);
				lvl.setBlockAndUpdate(c.offset(2, 2, 1), air);
				lvl.setBlockAndUpdate(c.offset(2, 0, 2), stone);
				lvl.setBlockAndUpdate(c.offset(1, 0, 2), stone);
				lvl.setBlockAndUpdate(c.offset(0, 0, 2), stone);
			});
			check(k.waitUntil(180, mc -> mc.level.getFluidState(c.offset(8, 0, 0)).is(FluidTags.WATER)),
				"高台前水道的水流尚未流到盡頭");
			BlockPos ledgeStart = c.offset(-1, 1, 0);
			k.cmd("tp @p " + (c.getX() - 0.5) + " " + (c.getY() + 1.5) + " " + (c.getZ() + 0.5));
			check(k.waitUntil(40, mc -> mc.player.onGround() && mc.player.blockPosition().equals(ledgeStart)), "應先站上半磚高台");
			int m2 = mark(k);
			String r2 = untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(target, 25)), 25);
			check(!r2.contains("task_done:") && r2.contains("code=PATH_BLOCKED"),
				"水流須繞回不應誤報抵達且應回報 PATH_BLOCKED：" + r2);
			String log2 = since(k, m2);
			check(log2.contains("return_nodes="), "須繞回應經回程搜尋確認：" + log2);
			check(k.myPos().getX() >= c.getX() + 5 && k.myPos().getY() == c.getY(),
				"確認有路繞回後應下水靠近目標：停在 " + k.myPos() + "，紀錄：" + log2);
			String back2 = untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(ledgeStart, 25)), 25);
			check(back2.contains("task_done: task=goto") && k.myPos().getY() == ledgeStart.getY()
				&& k.myPos().distManhattan(ledgeStart) <= 1,
				"停在水道後應能從南側步道繞回半磚高台：" + back2 + "，位置：" + k.myPos());

			// 3) 無法確認回程：封掉南側繞回通道，下到水流或平地後完全上不回半磚高台，必須留在高台上不落水
			k.onServer(s -> {
				var lvl = s.overworld();
				lvl.setBlockAndUpdate(c.offset(2, 1, 1), stone);
				lvl.setBlockAndUpdate(c.offset(2, 2, 1), stone);
				lvl.setBlockAndUpdate(c.offset(2, 0, 2), air);
				lvl.setBlockAndUpdate(c.offset(1, 0, 2), air);
				lvl.setBlockAndUpdate(c.offset(0, 0, 2), air);
			});
			k.cmd("tp @p " + (c.getX() - 0.5) + " " + (c.getY() + 1.5) + " " + (c.getZ() + 0.5));
			check(k.waitUntil(40, mc -> mc.player.onGround() && mc.player.blockPosition().equals(ledgeStart)), "應先回到半磚高台");
			int m3 = mark(k);
			String r3 = untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(target, 25)), 25);
			check(!r3.contains("task_done:") && r3.contains("code=PATH_BLOCKED"),
				"無法確認回程不應誤報抵達且應回報 PATH_BLOCKED：" + r3);
			String log3 = since(k, m3);
			check(log3.contains("return_nodes="), "無法確認回程應嘗試找過回程：" + log3);
			check(k.myPos().getY() >= c.getY() + 1 && k.myPos().getX() <= c.getX(),
				"無法確認回程時必須留在高台上、不可下進水流：停在 " + k.myPos() + "，紀錄：" + log3);
			System.out.println("[ok] 水流安全靠近(原路能退、須繞回、無法確認回程)");
		} finally {
			k.onServer(s -> {
				var lvl = s.overworld();
				for (int dx = 1; dx <= 8; dx++) {
					lvl.setBlock(c.offset(dx, -1, 0), stone, 2);
				}
				for (int dx = -2; dx <= 29; dx++) {
					for (int dy = 0; dy <= 16; dy++) {
						for (int dz = -10; dz <= 10; dz++) {
							lvl.setBlock(c.offset(dx, dy, dz), air, 2);
						}
					}
				}
			});
			teleport(k, c);
		}
	}

	/** 用原版水和無進展的移動任務觸發反射，避免全域尋路先結案而跳過脫困分支。 */
	private void unstuckTrappedInWater(TestKit k, BlockPos c) {
		enterClosedWaterPit(k, c);
		int logMark = mark(k);
		Task stalled = new Task(k.agent().kit, "stationary_move") {
			@Override
			public String describe() {
				return "測試移動";
			}

			@Override
			public String progress() {
				return "";
			}

			@Override
			protected blockagent.game.world.TaskPolicy.Builder declare() {
				return super.declare().onFoot();
			}

			/** 一直在「走」卻沒有進展的一步。 */
			@Override
			protected blockagent.game.step.Step flow(Minecraft mc) {
				return new blockagent.game.step.Step() {
					@Override
					public blockagent.core.result.Outcome tick(Minecraft client) {
						return blockagent.core.result.Outcome.PENDING;
					}

					@Override
					public boolean moving() {
						return true;
					}
				};
			}
		};
		check(k.ctx.computeOnClient(_ -> k.agent().tasks.start(stalled, false, null).isOk()), "移動任務應開始");
		check(k.waitUntil(StuckPolicy.Category.WALK.ticks() + TestKit.ticks(2), _ -> !k.agent().tasks.hasActiveTask()),
			"第一次水中脫困就應結案：" + since(k, logMark));
		var result = k.ai.call(k.ctx, "get_task", args("task_id", stalled.id()));
		checkWaterExitFailure(result.text());
		check(since(k, logMark).contains("unstuck_start"), "應由脫困反射結案：" + since(k, logMark));
	}

	private static void enterClosedWaterPit(TestKit k, BlockPos feet) {
		// 落水由上方水源自然流成，頂部有換氣空間但沒有可走的出口。
		k.cmd("fill " + TestKit.pos(feet.offset(-1, -1, -1)) + " " + TestKit.pos(feet.offset(1, 5, 1)) + " bedrock");
		k.cmd("fill " + TestKit.pos(feet) + " " + TestKit.pos(feet.above(4)) + " air");
		k.setBlock(feet.above(2), Blocks.WATER.defaultBlockState());
		check(k.waitUntil(TestKit.ticks(2), mc -> {
			var fluid = mc.level.getFluidState(feet);
			return fluid.is(FluidTags.WATER) && !fluid.isSource();
		}), "水源應自然流到坑底");
		k.cmd("effect give @p minecraft:water_breathing 60");
		teleport(k, feet);
		check(k.waitUntil(TestKit.ticks(2), mc -> mc.player.isInWater()), "玩家應已進入水槽");
	}

	private static void checkWaterExitFailure(String result) {
		check(result.contains("code=PATH_BLOCKED") && result.contains("stuck in water") && result.contains("route to shore"),
			"應回報水中無可走的上岸路線：" + result);
		check(result.contains("hint=") && result.contains("dig_tunnel(mode=stairs_up)") && result.contains("place_block"),
			"應提供挖階梯或墊腳的提示：" + result);
	}

	private static void assertGotoFrom(TestKit k, BlockPos start, BlockPos end) {
		teleport(k, start);
		var arrived = k.ai.call(k.ctx, "goto", gotoArgs(end, 15));
		check(arrived.ok() && arrived.text().contains("task_done: task=goto") && k.myPos().equals(end),
			"goto 應抵達乾地(" + TestKit.pos(start) + " → " + TestKit.pos(end) + ")：" + arrived.text());
	}

	/** 梯子與藤蔓上下攀爬對照情境(與離線 OwnNavExecutorTest 同佈置，核對原版行為與 tick 數)。 */
	private void gotoLadderAndVine(TestKit k, BlockPos c) {
		k.flatArena(c, 16);
		k.clearInventory();
		// 5 格高石頭平台(x=c.x+4..c.x+7, y=c.y..c.y+4)，西側貼梯子(x=c.x+3, z=c.z)
		k.cmd("fill " + TestKit.pos(c.offset(4, 0, -1)) + " " + TestKit.pos(c.offset(7, 4, 1)) + " minecraft:stone");
		BlockState ladder = Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.WEST);
		for (int dy = 0; dy < 5; dy++) k.setBlock(c.offset(3, dy, 0), ladder);
		k.ctx.waitTicks(2);

		BlockPos ground = c;
		BlockPos ladderTop = c.offset(6, 5, 0);
		teleport(k, ground);
		long t0 = k.agent().tick();
		var upLadder = k.ai.call(k.ctx, "goto", gotoArgs(ladderTop, 20));
		long ladderUpTicks = k.agent().tick() - t0;
		check(upLadder.ok() && upLadder.text().contains("task_done: task=goto") && k.myPos().equals(ladderTop),
			"應沿 5 格梯子爬上平台：" + upLadder.text());

		float hpBefore = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		t0 = k.agent().tick();
		var downLadder = k.ai.call(k.ctx, "goto", gotoArgs(ground, 20));
		long ladderDownTicks = k.agent().tick() - t0;
		float hpAfter = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		check(downLadder.ok() && downLadder.text().contains("task_done: task=goto") && k.myPos().equals(ground),
			"應沿 5 格梯子安全爬下：" + downLadder.text());
		check(hpAfter >= hpBefore, "沿梯子爬下不應受摔落傷害：before=" + hpBefore + " after=" + hpAfter);

		// 換成 4 格高平台 + 藤蔓(x=c.x+3, z=c.z+6)
		BlockPos vBase = c.south(6);
		k.cmd("fill " + TestKit.pos(vBase.offset(4, 0, -1)) + " " + TestKit.pos(vBase.offset(7, 3, 1)) + " minecraft:stone");
		BlockState vine = Blocks.VINE.defaultBlockState().setValue(VineBlock.EAST, true);
		for (int dy = 0; dy < 4; dy++) k.setBlock(vBase.offset(3, dy, 0), vine);
		k.ctx.waitTicks(2);

		BlockPos vineTop = vBase.offset(6, 4, 0);
		teleport(k, vBase);
		t0 = k.agent().tick();
		var upVine = k.ai.call(k.ctx, "goto", gotoArgs(vineTop, 20));
		long vineUpTicks = k.agent().tick() - t0;
		check(upVine.ok() && upVine.text().contains("task_done: task=goto") && k.myPos().equals(vineTop),
			"應沿 4 格藤蔓爬上平台：" + upVine.text());

		hpBefore = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		t0 = k.agent().tick();
		var downVine = k.ai.call(k.ctx, "goto", gotoArgs(vBase, 20));
		long vineDownTicks = k.agent().tick() - t0;
		hpAfter = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		check(downVine.ok() && downVine.text().contains("task_done: task=goto") && k.myPos().equals(vBase),
			"應沿 4 格藤蔓安全爬下：" + downVine.text());
		check(hpAfter >= hpBefore, "沿藤蔓爬下不應受摔落傷害：before=" + hpBefore + " after=" + hpAfter);
		System.out.printf("[ok] 梯子與藤蔓上下攀爬通過：ladderUp=%d ladderDown=%d vineUp=%d vineDown=%d%n",
			ladderUpTicks, ladderDownTicks, vineUpTicks, vineDownTicks);
	}

	private static void teleport(TestKit k, BlockPos pos) {
		k.cmd("tp @p " + TestKit.pos(pos));
		check(k.waitUntil(30, mc -> mc.player.blockPosition().equals(pos)), "測試起點不同：" + k.myPos());
		k.agent().events.drainAll();
	}

	// ---- 戰鬥場地的情境 ----

	/** 骷髏的射程(26.3 javap AbstractSkeleton：RangedBowAttackGoal 攻擊半徑 15)。 */
	private static final double SKELETON_RANGE = 15;

	/**
	 * 回家的直線旁邊有怪(不動的骷髏和殭屍)：走到家，一路都在骷髏射程外。
	 * 回程時骷髏已經不在了(移走)，但脫身時記下了牠的位置：照樣在射程外。離殭屍多遠只印出來(沒有原版依據的距離)。
	 * 簡化：骷髏和殭屍都沒有 AI；「看不到了」是用 tp 把骷髏移到 300 格外，記憶是程式直接記下的。
	 */
	private void routeHomeAvoidsGroup(TestKit k, BlockPos c) throws Exception {
		BlockPos home = c.offset(0, 0, 40);
		BlockPos skel = c.offset(5, 0, 20), zomb = c.offset(4, 0, 6);
		k.cmd("summon minecraft:skeleton " + TestKit.pos(skel) + " {NoAI:1b,PersistenceRequired:1b}");
		k.cmd("summon minecraft:zombie " + TestKit.pos(zomb) + " {NoAI:1b,PersistenceRequired:1b}");
		// 帶 NBT 叫出來的骷髏不會自動拿弓；沒弓的骷髏是近戰怪(只繞 8 格)
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		k.ctx.waitTicks(10);
		double[] min = walk(k, home, List.of(skel, zomb));
		System.out.println("[data] 去程：離骷髏最近 " + Math.round(min[0]) + " 格、離殭屍最近 " + Math.round(min[1]) + " 格、到家=" + (min[2] > 0));
		check(min[2] > 0, "應該走到家");
		check(min[0] >= SKELETON_RANGE, "回家應該繞開骷髏到射程外(最近 " + fmtD(min[0]) + " 格)");

		// 記住剛才那群怪的位置，再把骷髏移走(看不到了)、殭屍清掉：回程照樣繞開骷髏原本的位置
		k.ctx.runOnClient(mc -> k.agent().danger.remember(mc, 64, k.agent().tick()));
		k.cmd("tp @e[type=minecraft:skeleton] " + c.getX() + " " + c.getY() + " " + (c.getZ() - 300));
		k.cmd("kill @e[type=minecraft:zombie]");
		k.ctx.waitTicks(20);
		double[] back = walk(k, c, List.of(skel));
		System.out.println("[data] 回程(骷髏已移走、靠記憶)：離原位置最近 " + Math.round(back[0]) + " 格、到達=" + (back[2] > 0));
		check(back[2] > 0, "回程應該走到");
		check(back[0] >= SKELETON_RANGE, "回程應該照記憶繞開骷髏原本的位置(最近 " + fmtD(back[0]) + " 格)");
		k.ctx.runOnClient(mc -> k.agent().danger.clear());
		System.out.println("[ok] 回家繞開怪：骷髏 " + Math.round(min[0]) + " 格、殭屍 " + Math.round(min[1]) + " 格、靠記憶 " + Math.round(back[0]) + " 格");
	}

	/**
	 * 目的地被怪圍住：goto 不卡住，回報 destination_hostile 給 AI。
	 * 簡化：圍住目的地的怪都沒有 AI。
	 */
	private void surroundedDestinationIsReported(TestKit k, BlockPos c) throws Exception {
		BlockPos home = c.offset(0, 0, -25);
		for (int[] o : new int[][]{{3, 0}, {-3, 0}, {0, 3}}) {
			k.cmd("summon minecraft:zombie " + TestKit.pos(home.offset(o[0], 0, o[1])) + " {NoAI:1b,PersistenceRequired:1b}");
		}
		k.cmd("summon minecraft:skeleton " + TestKit.pos(home.offset(0, 0, -5)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		k.ctx.waitTicks(10);
		var r = k.ai.call(k.ctx, "goto", args("x", home.getX(), "y", home.getY(), "z", home.getZ(), "wait_sec", 0));
		k.ai.call(k.ctx, "stop");
		check(r.ok(), "goto 不應該失敗：" + r.text());
		check(r.text().contains("destination_hostile") && r.text().contains("zombie:3") && r.text().contains("skeleton:1"),
			"目的地被怪圍住應該回報 destination_hostile：" + r.text());
		System.out.println("[ok] 目的地被怪圍住：回報 destination_hostile");
	}

	/**
	 * 尋路避開 Baritone 沒擋的碰到才傷人方塊(Hazards.PATH_UNGUARDED)：直線上橫著一排 5 格，凋零玫瑰和點著的營火交錯，
	 * 兩端繞過去只多走幾格。goto 走過去，腳不踩進那排、沒被凋零、沒被燒、走到。照常生怪(晚上)。
	 * 簡化：凋零玫瑰和營火是指令放的一排。
	 */
	private void pathAroundContactBlocks(TestKit k, BlockPos c) throws Exception {
		k.cmd("tp @p " + TestKit.pos(c.offset(-8, 0, 0)));
		k.ctx.waitTicks(5);
		k.difficulty("normal");
		List<BlockPos> row = new java.util.ArrayList<>();
		for (int dz = -2; dz <= 2; dz++) {
			BlockPos b = c.offset(0, 0, dz);
			row.add(b);
			if (dz % 2 == 0) {
				k.setBlock(b.below(), Blocks.DIRT.defaultBlockState());
				k.setBlock(b, Blocks.WITHER_ROSE.defaultBlockState());
			} else {
				k.setBlock(b, Blocks.CAMPFIRE.defaultBlockState());
			}
		}
		k.ctx.waitTicks(5);
		check(k.ctx.computeOnClient(mc -> mc.level.getBlockState(c).is(Blocks.WITHER_ROSE)), "凋零玫瑰應放得上去");
		int mark = mark(k);
		BlockPos to = c.offset(8, 0, 0);
		var go = k.ai.call(k.ctx, "goto", args("x", to.getX(), "y", to.getY(), "z", to.getZ(), "wait_sec", 0));
		check(go.ok(), "goto 應能開始：" + go.text());
		boolean[] stepped = {false}, hurt = {false};
		StringBuilder why = new StringBuilder();
		boolean arrived = k.waitUntil(20 * 20, mc -> {
			BlockPos f = mc.player.blockPosition();
			stepped[0] |= row.contains(f);
			boolean w = mc.player.hasEffect(net.minecraft.world.effect.MobEffects.WITHER), fire = mc.player.isOnFire(), low = mc.player.getHealth() < 20;
			if ((w || fire || low) && !hurt[0]) why.append("wither=").append(w).append(" fire=").append(fire).append(" hp=").append(mc.player.getHealth())
				.append(" at=").append(String.format("%.2f,%.2f", mc.player.getX(), mc.player.getZ())).append(' ');
			hurt[0] |= w || fire || low;
			return f.distManhattan(to) <= 1 && !k.agent().tasks.hasActiveTask();
		});
		String log = since(k, mark);
		k.ai.call(k.ctx, "stop");
		for (BlockPos b : row) {
			k.setBlock(b, Blocks.AIR.defaultBlockState());
			k.setBlock(b.below(), Blocks.STONE.defaultBlockState());
		}
		check(arrived, "應走到目的地：" + log);
		System.out.println("[contact_path] " + why);
		check(!stepped[0], "不該踩進凋零玫瑰或營火那排：" + log);
		check(!hurt[0], "不該被凋零或燒到(" + why + ")：" + log);
		System.out.println("[ok] 尋路繞開凋零玫瑰和點著的營火");
	}

	/**
	 * goto 已經算好路線後，路上才出現燃燒邊緣：outsideScan=false 在掃描範圍內({@link BurnEdges#RANGE})途中點火；
	 * outsideScan=true 在掃描範圍外放岩漿(走近才進掃描範圍)。兩種都要避開落腳點、沒著火並抵達。
	 * 簡化：火與岩漿由伺服器直接放，用 tick freeze 凍住不流也不滅。
	 */
	private void walkPastNewBurnEdge(TestKit k, BlockPos c, boolean outsideScan) throws Exception {
		BlockPos edge = c.east(outsideScan ? BurnEdges.RANGE + 2 : BurnEdges.RANGE - 8);
		BlockPos source = edge.south();
		BlockPos to = c.east(BurnEdges.RANGE + 5);
		int mark = mark(k);
		k.cmd("tick freeze");
		try {
			if (outsideScan) {
				k.setBlock(source, Blocks.LAVA.defaultBlockState());
				k.ctx.waitTicks(12);
			}
			check(k.ai.call(k.ctx, "goto", args("x", to.getX(), "y", to.getY(), "z", to.getZ(), "range", 0, "wait_sec", 0)).ok(),
				"避火 goto 未啟動");
			check(k.waitUntil(50, mc -> k.agent().nav.routeAhead(BurnEdges.RANGE + 16).contains(edge)), "原始路線未經過待測落腳點");
			if (!outsideScan) {
				k.setBlock(source.below(), Blocks.NETHERRACK.defaultBlockState());
				k.setBlock(source, Blocks.FIRE.defaultBlockState());
			}
			boolean[] touched = {false};
			boolean[] burned = {false};
			boolean arrived = k.waitUntil(220, mc -> {
				BlockPos at = mc.player.blockPosition();
				touched[0] |= at.equals(edge);
				burned[0] |= mc.player.isOnFire();
				return at.equals(to);
			});
			long replans = since(k, mark).lines().filter(line -> line.contains("burn edge")).count();
			String result = (outsideScan ? "遠距岩漿" : "途中起火") + " 到達=" + arrived + "，經過危險落腳點=" + touched[0]
				+ "，著火=" + burned[0] + "，重算次數=" + replans;
			System.out.println("[comparison] " + result);
			check(arrived && !touched[0] && !burned[0], result);
		} finally {
			k.ai.call(k.ctx, "stop");
			k.setBlock(source, Blocks.AIR.defaultBlockState());
			k.setBlock(source.below(), Blocks.STONE.defaultBlockState());
			k.cmd("tick unfreeze");
		}
	}

	/** goto 到 to，每 tick 記下離各點的最近水平距離；回傳 [離第 1 點, 離第 2 點, 到了沒(1/0)]。 */
	private static double[] walk(TestKit k, BlockPos to, List<BlockPos> points) {
		var r = k.ai.call(k.ctx, "goto", args("x", to.getX(), "y", to.getY(), "z", to.getZ(), "wait_sec", 0));
		check(r.ok(), "goto 失敗：" + r.text());
		double[] min = {1e9, 1e9, 0};
		for (int t = 0; t < 20 * 45; t++) {
			var pos = k.ctx.computeOnClient(mc -> mc.player.position());
			for (int i = 0; i < points.size() && i < 2; i++) {
				var pt = points.get(i);
				double dx = pos.x - (pt.getX() + 0.5), dz = pos.z - (pt.getZ() + 0.5);
				min[i] = Math.min(min[i], Math.sqrt(dx * dx + dz * dz));
			}
			if (!k.agent().tasks.hasActiveTask()) break;
			k.ctx.waitTick();
		}
		var end = k.ctx.computeOnClient(mc -> mc.player.blockPosition());
		min[2] = end.distManhattan(to) <= 3 ? 1 : 0;
		k.ai.call(k.ctx, "stop");
		return min;
	}
	/**
	 * 平地上的定距水池；近池架高、下池與地面相接。拋竿和咬鉤皆使用原版。
	 * 只走到拋得到的岸邊另由離線的 {@code FishTaskFlowTest} 驗；這裡守原版的浮標落點、咬鉤與漁獲飛回背包。
	 */
	private void fishReachableShore(TestKit k, BlockPos c) {
		BlockPos suspended = c.offset(0, 6, -2), accessible = c.offset(11, -1, 0);
		k.give("fishing_rod", 1);
		k.onServer(s -> {
			var level = s.overworld();
			for (BlockPos b : BlockPos.betweenClosed(suspended.offset(-2, -1, -2), suspended.offset(2, 0, 2))) {
				boolean pool = b.getY() == suspended.getY() && Math.abs(b.getX() - suspended.getX()) <= 1
					&& Math.abs(b.getZ() - suspended.getZ()) <= 1;
				level.setBlockAndUpdate(b, pool ? Blocks.WATER.defaultBlockState() : Blocks.STONE.defaultBlockState());
			}
			for (BlockPos b : BlockPos.betweenClosed(accessible.offset(-1, 0, -2), accessible.offset(2, 0, 2))) {
				level.setBlockAndUpdate(b, Blocks.WATER.defaultBlockState());
			}
		});
		k.ctx.waitTicks(10);
		var reply = k.ai.call(k.ctx, "fish", args("count", 1, "max_sec", 60, "wait_sec", 0));
		check(reply.ok(), "應開始尋找可達岸位：" + reply.text());
		check(k.waitUntil(240, mc -> mc.player.fishing != null
			&& mc.player.fishing.blockPosition().distManhattan(accessible) <= 5), "應到可達的下層水池拋竿：" + k.myPos());
		// 原版的咬鉤、收竿、漁獲進背包只有遊戲裡驗得到；時間到回報部分漁獲由離線的 FishTaskFlowTest 驗
		String result = TestKit.untilEnds(k, reply.text(), 70);
		check(result.contains("task_done") && result.contains("caught=1/1") && result.contains("inv_change="),
			"應等到原版的魚咬鉤、收竿，漁獲進背包：" + result);
	}

	/** 雪層提供可站立的地板但頂面無完整支撐。首個缺位保留回報，後一步補插成功。 */
	private void tunnelMissedTorch(TestKit k, BlockPos c) {
		BlockPos unlit = c.east(), next = c.east(2);
		k.give("diamond_pickaxe", 1);
		k.give("torch", 4);
		var snow = Blocks.SNOW.defaultBlockState().setValue(net.minecraft.world.level.block.SnowLayerBlock.LAYERS, 7);
		k.setBlock(unlit.below(2), Blocks.STONE.defaultBlockState());
		k.setBlock(unlit.below(), snow);
		k.ctx.waitTicks(6);
		var start = k.ai.call(k.ctx, "dig_tunnel", args("mode", "flat", "direction", "east", "length", 2, "torch_every", 1, "wait_sec", 0));
		check(start.ok() && start.text().contains("torch_est_dark=2"), "開工應回報全暗火把估算：" + start.text());
		String result = TestKit.untilEnds(k, start.text(), 15);
		check(result.contains("torch_missing=" + blockagent.game.Fmt.pos(unlit)) && result.contains("torches_placed=1"),
			"首個未插位置應可查，後一步應補插：" + result);
		check(k.server.computeOnServer(s -> s.overworld().getBlockState(next).is(Blocks.TORCH)), "後一步應有火把");
	}

	/**
	 * 門口有壓力板時進出木門：
	 * 1) 門內外都有壓力板時往返不按右鍵、門不開關錯亂，手上拿方塊也不誤放；
	 * 2) 僅單側有壓力板時，無板側轉彎進門能對準手開、有板側靠壓力板免點擊通過；
	 * 3) 人在門格凹入側遇到門關上時能從門內推開離開；
	 * 4) 壓力板被掉落物持續供電卻遭手動關門(OPEN=false, POWERED=true)時，能改由手動開門通過。
	 * 簡化：以 5×5×3 封閉橡木屋隔開內外，牆體不屬玩家所有以避免尋路破牆。
	 */
	private void gotoDoorWithPressurePlates(TestKit k, BlockPos c) {
		BlockPos roomMin = c.offset(2, 0, -2);
		BlockPos roomMax = c.offset(6, 3, 2);
		BlockPos door = c.offset(2, 0, 0);
		BlockPos outsidePlate = door.west();
		BlockPos insidePlate = door.east();
		BlockPos outside = door.west(4);
		BlockPos inside = door.east(3);
		k.onServer(s -> {
			var lvl = s.overworld();
			for (BlockPos p : BlockPos.betweenClosed(roomMin, roomMax)) {
				boolean wall = p.getX() == roomMin.getX() || p.getX() == roomMax.getX()
					|| p.getZ() == roomMin.getZ() || p.getZ() == roomMax.getZ()
					|| p.getY() == roomMax.getY();
				lvl.setBlockAndUpdate(p, wall ? Blocks.OAK_PLANKS.defaultBlockState() : Blocks.AIR.defaultBlockState());
			}
			BlockState lower = Blocks.OAK_DOOR.defaultBlockState()
				.setValue(net.minecraft.world.level.block.DoorBlock.FACING, Direction.EAST)
				.setValue(net.minecraft.world.level.block.DoorBlock.HALF, DoubleBlockHalf.LOWER);
			BlockState upper = lower.setValue(net.minecraft.world.level.block.DoorBlock.HALF, DoubleBlockHalf.UPPER);
			lvl.setBlock(door, lower, 2);
			lvl.setBlock(door.above(), upper, 2);
			lvl.setBlockAndUpdate(outsidePlate, Blocks.OAK_PRESSURE_PLATE.defaultBlockState());
			lvl.setBlockAndUpdate(insidePlate, Blocks.OAK_PRESSURE_PLATE.defaultBlockState());
		});
		k.give("minecraft:oak_planks", 8);
		k.cmd("tp @p " + TestKit.pos(outside));
		k.ctx.waitTicks(10);

		// 1) 內外皆有壓力板：往返各一趟，不搶按右鍵、門不來回開關、不誤放手上木板
		for (int round = 1; round <= 2; round++) {
			waitDoorClosed(k, door, "雙側壓力板第 " + round + " 趟前門應已關上");
			BlockPos target = (round == 1) ? inside : outside;
			int[] stats = walkThroughDoor(k, door, target);
			check(k.myPos().distManhattan(target) <= 1, "雙側壓力板第 " + round + " 趟應到達目標：" + k.myPos());
			check(stats[1] == 0, "雙側壓力板第 " + round + " 趟不應搶按右鍵：rightClicks=" + stats[1]);
			check(stats[0] == 1, "雙側壓力板第 " + round + " 趟門應只開一次不來回開關：openChanges=" + stats[0]);
		}
		check(k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.OAK_PLANKS)) == 8,
			"經過門口壓力板不應誤放手上方塊");

		// 2) 僅門內有壓力板：門外轉彎進門須手開且不誤放，門內出來靠壓力板免按右鍵
		k.setBlock(outsidePlate, Blocks.AIR.defaultBlockState());
		waitDoorClosed(k, door, "單側壓力板進門前門應已關上");
		k.cmd("tp @p " + TestKit.pos(door.offset(-2, 0, 2)));
		k.ctx.waitTicks(6);
		walkThroughDoor(k, door, inside);
		check(k.myPos().distManhattan(inside) <= 1, "無壓力板側轉彎進門應到達屋內：" + k.myPos());
		check(k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.OAK_PLANKS)) == 8,
			"無壓力板側轉彎開門不應誤放手上方塊");

		waitDoorClosed(k, door, "單側壓力板出門前門應已關上");
		int[] outStats = walkThroughDoor(k, door, outside);
		check(k.myPos().distManhattan(outside) <= 1, "門內壓力板出門應到達屋外：" + k.myPos());
		check(outStats[1] == 0 && outStats[0] == 1,
			"門內壓力板出門不應搶按右鍵：openChanges=" + outStats[0] + " rightClicks=" + outStats[1]);

		// 3) 人已在門格凹入側(FACING=EAST 門板在西緣)且門關著：往西離開門格能主動開門不卡住
		waitDoorClosed(k, door, "門格內出門前門應已關上");
		k.cmd("tp @p " + (door.getX() + 0.65) + " " + door.getY() + " " + (door.getZ() + 0.5));
		k.ctx.waitTicks(6);
		walkThroughDoor(k, door, outside);
		check(k.myPos().distManhattan(outside) <= 1, "門格凹入側遇到門關上應能開門脫出：" + k.myPos());

		// 4) 壓力板被物品持續壓住供電但門遭手動關上(OPEN=false, POWERED=true)：能改由手動開門通過
		k.setBlock(outsidePlate, Blocks.OAK_PRESSURE_PLATE.defaultBlockState());
		k.onServer(s -> {
			var lvl = s.overworld();
			var item = new net.minecraft.world.entity.item.ItemEntity(lvl,
				outsidePlate.getX() + 0.5, outsidePlate.getY() + 0.2, outsidePlate.getZ() + 0.5,
				new ItemStack(Items.STICK));
			item.setDeltaMovement(0, 0, 0);
			item.setPickUpDelay(20 * 60);
			lvl.addFreshEntity(item);
		});
		check(k.waitUntil(40, mc -> {
			var ds = mc.level.getBlockState(door);
			return ds.hasProperty(net.minecraft.world.level.block.DoorBlock.POWERED)
				&& ds.getValue(net.minecraft.world.level.block.DoorBlock.POWERED)
				&& ds.getValue(net.minecraft.world.level.block.DoorBlock.OPEN);
		}), "掉落物應觸發木壓力板並把門供電打開");
		k.onServer(s -> {
			var lvl = s.overworld();
			var ds = lvl.getBlockState(door);
			((net.minecraft.world.level.block.DoorBlock) ds.getBlock()).setOpen(null, lvl, ds, door, false);
		});
		check(k.waitUntil(20, mc -> {
			var ds = mc.level.getBlockState(door);
			return ds.getValue(net.minecraft.world.level.block.DoorBlock.POWERED)
				&& !ds.getValue(net.minecraft.world.level.block.DoorBlock.OPEN);
		}), "門應處於已供電但手動關上的狀態");
		k.cmd("tp @p " + TestKit.pos(outside));
		k.ctx.waitTicks(4);
		walkThroughDoor(k, door, inside);
		check(k.myPos().distManhattan(inside) <= 1, "已供電卻關著的門應改由手動開門通過：" + k.myPos());
		System.out.println("[ok] 門口有壓力板時進出木門不搶按右鍵，單側/門內關門/已供電關門皆可通過");
	}

	/**
	 * goto 穿過自己點開的柵欄門後回頭關上；本來就開著的柵欄門維持開著。
	 * 簡化：一圈柵欄圍出南北長的圍欄，西邊的門關著、東邊的門開著，人從圍欄西邊外面走到東邊外面；
	 * 從圍欄兩端繞過去要多走十幾格，比點開一扇門貴。
	 */
	private void gotoClosesGateBehind(TestKit k, BlockPos c) {
		int west = 1, east = 6, half = 6;
		BlockPos closedGate = c.offset(west, 0, 0), openGate = c.offset(east, 0, 0);
		BlockPos start = c.offset(west - 2, 0, 0), goal = c.offset(east + 3, 0, 0);
		k.cmd("fill " + TestKit.pos(c.offset(west - 4, -1, -half - 3)) + " " + TestKit.pos(c.offset(east + 5, -1, half + 3)) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(c.offset(west - 4, 0, -half - 3)) + " " + TestKit.pos(c.offset(east + 5, 2, half + 3)) + " minecraft:air");
		k.onServer(s -> {
			var lvl = s.overworld();
			for (int dx = west; dx <= east; dx++) {
				for (int dz = -half; dz <= half; dz++) {
					if (dx != west && dx != east && dz != -half && dz != half) continue;
					BlockPos p = c.offset(dx, 0, dz);
					if (p.equals(closedGate) || p.equals(openGate)) continue;
					lvl.setBlockAndUpdate(p, Blocks.OAK_FENCE.defaultBlockState());
				}
			}
			BlockState gate = Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(net.minecraft.world.level.block.FenceGateBlock.FACING, Direction.EAST);
			lvl.setBlockAndUpdate(closedGate, gate.setValue(net.minecraft.world.level.block.FenceGateBlock.OPEN, false));
			lvl.setBlockAndUpdate(openGate, gate.setValue(net.minecraft.world.level.block.FenceGateBlock.OPEN, true));
		});
		k.cmd("tp @p " + TestKit.pos(start));
		k.ctx.waitTicks(10);

		String done = untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(goal, 0)), 30);
		check(done.contains("task_done: task=goto"), "應穿過兩扇柵欄門走到圍欄東邊：" + done);
		check(k.myPos().distManhattan(goal) <= 1, "應到達圍欄東邊：" + k.myPos());
		boolean[] gates = k.server.computeOnServer(s -> {
			BlockState a = s.overworld().getBlockState(closedGate), b = s.overworld().getBlockState(openGate);
			var open = net.minecraft.world.level.block.FenceGateBlock.OPEN;
			return new boolean[]{a.is(Blocks.OAK_FENCE_GATE), a.is(Blocks.OAK_FENCE_GATE) && a.getValue(open),
				b.is(Blocks.OAK_FENCE_GATE), b.is(Blocks.OAK_FENCE_GATE) && b.getValue(open)};
		});
		check(gates[0] && gates[2], "兩扇柵欄門都還在(沒有拆門開路)");
		check(!gates[1], "自己點開的柵欄門穿過後應關上");
		check(gates[3], "本來就開著的柵欄門應維持開著");
		System.out.println("[ok] goto 穿過自己開的柵欄門後關上，本來開著的不動");
	}

	/**
	 * 目的地就在柵欄門後一兩格：到了也要關上自己點開的門；目的地就是門格、人還站在門板的位置上時不關。
	 * 簡化：一道南北向的柵欄，中間一扇關著的柵欄門，繞過柵欄兩端要多走十幾格；三趟都從門西邊兩格出發。
	 */
	private void gotoClosesGateAtShortGoal(TestKit k, BlockPos c) {
		int half = 6;
		BlockPos gate = c.offset(1, 0, 0), start = c.offset(-1, 0, 0);
		k.cmd("fill " + TestKit.pos(c.offset(-3, -1, -half - 3)) + " " + TestKit.pos(c.offset(5, -1, half + 3)) + " minecraft:stone");
		k.cmd("fill " + TestKit.pos(c.offset(-3, 0, -half - 3)) + " " + TestKit.pos(c.offset(5, 2, half + 3)) + " minecraft:air");
		k.cmd("fill " + TestKit.pos(gate.offset(0, 0, -half)) + " " + TestKit.pos(gate.offset(0, 0, half)) + " minecraft:oak_fence");
		shortGateTrip(k, gate, start, gate.east(), 0, true, "門後第一格");
		shortGateTrip(k, gate, start, gate.east(2), 1, true, "門後第二格 range=1");
		shortGateTrip(k, gate, start, gate, 0, false, "門格本身");
		System.out.println("[ok] goto 目的地在門後一兩格也關門，目的地是門格不關");
	}

	/** 把柵欄門關回去、站回出發點，goto 到 {@code goal}，再看門是不是照 {@code closes} 關上或開著。 */
	private static void shortGateTrip(TestKit k, BlockPos gate, BlockPos start, BlockPos goal, int range, boolean closes, String what) {
		k.cmd("setblock " + TestKit.pos(gate) + " minecraft:oak_fence_gate[facing=east,open=false]");
		k.cmd("tp @p " + TestKit.pos(start));
		k.ctx.waitTicks(10);
		String done = untilDone(k, k.ai.call(k.ctx, "goto", McpTestClient.args("x", goal.getX(), "y", goal.getY(),
			"z", goal.getZ(), "range", range, "wait_sec", 0)), 30);
		check(done.contains("task_done: task=goto"), what + "應走到：" + done);
		boolean open = k.server.computeOnServer(s -> {
			BlockState st = s.overworld().getBlockState(gate);
			return st.is(Blocks.OAK_FENCE_GATE) && st.getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN);
		});
		check(open != closes, what + (closes ? "：穿過自己點開的柵欄門後應關上" : "：人還站在門格裡不應關門") + " pos=" + k.myPos());
	}

	private static void waitDoorClosed(TestKit k, BlockPos door, String msg) {
		check(k.waitUntil(60, mc -> {
			var ds = mc.level.getBlockState(door);
			return ds.hasProperty(net.minecraft.world.level.block.DoorBlock.OPEN)
				&& !ds.getValue(net.minecraft.world.level.block.DoorBlock.OPEN);
		}), msg);
	}

	/** 執行 goto 並回傳 [門開關切換次數, 期間送出的方塊互動等操作封包數]。 */
	private static int[] walkThroughDoor(TestKit k, BlockPos door, BlockPos target) {
		int actionsBefore = TestKit.ACTIONS.get();
		var started = k.ai.call(k.ctx, "goto", gotoArgs(target, 0));
		check(started.ok(), "goto 啟動失敗：" + started.text());
		int openChanges = 0;
		boolean lastOpen = false;
		for (int t = 0; t < 20 * 12; t++) {
			boolean[] st = k.ctx.computeOnClient(mc -> {
				var ds = mc.level.getBlockState(door);
				boolean open = ds.hasProperty(net.minecraft.world.level.block.DoorBlock.OPEN)
					&& ds.getValue(net.minecraft.world.level.block.DoorBlock.OPEN);
				return new boolean[]{open, k.agent().tasks.hasActiveTask()};
			});
			if (t > 0 && st[0] != lastOpen) openChanges++;
			lastOpen = st[0];
			if (!st[1]) break;
			k.ctx.waitTick();
		}
		k.ai.call(k.ctx, "stop");
		return new int[]{openChanges, TestKit.ACTIONS.get() - actionsBefore};
	}

	/**
	 * 附紅石開關(壓力板、按鈕、拉桿)的鐵門可尋路開門通過，無開關鐵門維持 PATH_BLOCKED 且不可破牆(R90)。
	 */
	private void gotoIronDoorWithSwitches(TestKit k, BlockPos c) {
		BlockPos door = c.east(2);
		BlockPos roomMin = door.offset(0, 0, -3);
		BlockPos roomMax = door.offset(5, 3, 3);
		BlockPos outsidePlate = door.west();
		BlockPos insidePlate = door.east();
		BlockPos outside = door.west(4);
		BlockPos inside = door.east(3);
		BlockPos outsideWallUpper = door.offset(0, 1, 1);
		BlockPos outsideButton = door.offset(-1, 1, 1);
		BlockPos insideWallUpper = door.offset(0, 1, -1);
		BlockPos insideLever = door.offset(1, 1, -1);

		k.onServer(s -> {
			var lvl = s.overworld();
			for (BlockPos p : BlockPos.betweenClosed(roomMin, roomMax)) {
				boolean wall = p.getX() == roomMin.getX() || p.getX() == roomMax.getX()
					|| p.getZ() == roomMin.getZ() || p.getZ() == roomMax.getZ()
					|| p.getY() == roomMax.getY();
				lvl.setBlockAndUpdate(p, wall ? Blocks.OAK_PLANKS.defaultBlockState() : Blocks.AIR.defaultBlockState());
			}
			BlockState lower = Blocks.IRON_DOOR.defaultBlockState()
				.setValue(DoorBlock.FACING, Direction.EAST)
				.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
			BlockState upper = lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
			lvl.setBlock(door, lower, 2);
			lvl.setBlock(door.above(), upper, 2);
			lvl.setBlockAndUpdate(outsideWallUpper, Blocks.STONE_BRICKS.defaultBlockState());
			lvl.setBlockAndUpdate(insideWallUpper, Blocks.STONE_BRICKS.defaultBlockState());
			lvl.setBlockAndUpdate(outsidePlate, Blocks.STONE_PRESSURE_PLATE.defaultBlockState());
			lvl.setBlockAndUpdate(insidePlate, Blocks.STONE_PRESSURE_PLATE.defaultBlockState());
		});
		k.give("minecraft:oak_planks", 8);
		k.cmd("tp @p " + TestKit.pos(outside));
		k.ctx.waitTicks(8);

		// 1) 雙側壓力板：往返都能靠壓力板開鐵門通過，鐵門不應被破壞也不誤放木板
		waitDoorClosed(k, door, "雙側壓力板進鐵門前應關上");
		int[] inStats = walkThroughDoor(k, door, inside);
		check(k.myPos().distManhattan(inside) <= 1, "壓力板鐵門應順利走進屋內：" + k.myPos());
		check(inStats[1] == 0, "壓力板鐵門不應按右鍵：rightClicks=" + inStats[1]);
		waitDoorClosed(k, door, "雙側壓力板出鐵門前應關上");
		walkThroughDoor(k, door, outside);
		check(k.myPos().distManhattan(outside) <= 1, "壓力板鐵門應順利走出屋外：" + k.myPos());

		// 2) 移除壓力板，改在門外裝石頭按鈕、門內裝拉桿：手持木板也能按按鈕進門、扳拉桿出門且不誤放木板
		k.onServer(s -> {
			var lvl = s.overworld();
			lvl.setBlockAndUpdate(outsidePlate, Blocks.AIR.defaultBlockState());
			lvl.setBlockAndUpdate(insidePlate, Blocks.AIR.defaultBlockState());
			lvl.setBlockAndUpdate(outsideButton, Blocks.STONE_BUTTON.defaultBlockState()
				.setValue(ButtonBlock.FACE, AttachFace.WALL)
				.setValue(HorizontalDirectionalBlock.FACING, Direction.WEST));
			lvl.setBlockAndUpdate(insideLever, Blocks.LEVER.defaultBlockState()
				.setValue(LeverBlock.FACE, AttachFace.WALL)
				.setValue(HorizontalDirectionalBlock.FACING, Direction.EAST));
		});
		k.ctx.waitTicks(4);
		waitDoorClosed(k, door, "按鈕開鐵門前應關上");
		walkThroughDoor(k, door, inside);
		check(k.myPos().distManhattan(inside) <= 1, "門外按鈕應打開鐵門並走進屋內：" + k.myPos());
		waitDoorClosed(k, door, "拉桿開鐵門前應關上");
		walkThroughDoor(k, door, outside);
		check(k.myPos().distManhattan(outside) <= 1, "門內拉桿應打開鐵門並走出屋外：" + k.myPos());
		check(k.ctx.computeOnClient(mc -> mc.level.getBlockState(door).is(Blocks.IRON_DOOR)
			&& Inv.count(mc.player, Items.OAK_PLANKS) == 8), "鐵門應完好且不應誤放手上木板");

		// 3) 拿掉所有開關：無開關鐵門必須維持 PATH_BLOCKED，絕不破牆或強行敲門
		k.onServer(s -> {
			var lvl = s.overworld();
			lvl.setBlockAndUpdate(outsideButton, Blocks.AIR.defaultBlockState());
			lvl.setBlockAndUpdate(insideLever, Blocks.AIR.defaultBlockState());
		});
		k.ctx.waitTicks(4);
		waitDoorClosed(k, door, "拆除開關後鐵門應關上");
		String blocked = TestKit.untilDone(k, k.ai.call(k.ctx, "goto", gotoArgs(inside, 10)), 15);
		check(blocked.contains("code=PATH_BLOCKED"), "無開關鐵門應維持 PATH_BLOCKED：" + blocked);
		check(k.ctx.computeOnClient(mc -> mc.level.getBlockState(door).is(Blocks.IRON_DOOR)), "無開關鐵門不可被破壞");
		System.out.println("[ok] 鐵門支援壓力板/按鈕/拉桿通行，無開關鐵門維持 PATH_BLOCKED");
	}

	/**
	 * 高大茂密樹砍完不留浮空樹幹、卡葉子的掉落物會打掉樹葉撿起，且收尾拆淨自家墊腳方塊(R91)。
	 */
	private void mineTallDenseTreeAndLeafDrops(TestKit k, BlockPos c) {
		BlockPos base = c.east(5);
		List<BlockPos> treeLogs = new java.util.ArrayList<>();
		for (int dy = 0; dy <= 8; dy++) treeLogs.add(base.above(dy));
		treeLogs.add(base.offset(1, 6, 1)); // 26 鄰接斜上方樹枝

		k.onServer(s -> {
			var lvl = s.overworld();
			BlockState leaf = Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.PERSISTENT, true);
			for (int dy = 3; dy <= 9; dy++) {
				for (int dx = -2; dx <= 2; dx++) {
					for (int dz = -2; dz <= 2; dz++) {
						if (Math.abs(dx) == 2 && Math.abs(dz) == 2) continue;
						lvl.setBlockAndUpdate(base.offset(dx, dy, dz), leaf);
					}
				}
			}
			BlockState log = Blocks.OAK_LOG.defaultBlockState();
			for (BlockPos p : treeLogs) {
				lvl.setBlockAndUpdate(p, log);
			}
		});
		k.give("minecraft:stone_axe", 1);
		k.give("minecraft:dirt", 16);
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(5);

		// 多放 1 顆已砍落的橡木原木在高層茂密樹葉上，明確驗證收尾能打掉支撐樹葉並撿起
		k.onServer(s -> {
			var lvl = s.overworld();
			BlockPos canopyTop = base.offset(2, 10, 0);
			var trapped = new net.minecraft.world.entity.item.ItemEntity(lvl,
				canopyTop.getX() + 0.5, canopyTop.getY() + 0.05, canopyTop.getZ() + 0.5,
				new ItemStack(Items.OAK_LOG));
			trapped.setDeltaMovement(0, 0, 0);
			lvl.addFreshEntity(trapped);
		});
		k.ctx.waitTicks(3);

		String out = TestKit.untilDone(k, k.ai.call(k.ctx, "mine",
			args("block", "oak_log", "count", treeLogs.size(), "radius", 24, "wait_sec", 30)), 90);
		check(out.contains("task_done: task=mine") && out.contains("mined=" + treeLogs.size() + "/" + treeLogs.size()),
			"砍高大茂密樹應順利完成：" + out);

		int remainingLogs = k.ctx.computeOnClient(mc -> {
			int left = 0;
			for (BlockPos p : treeLogs) {
				if (mc.level.getBlockState(p).is(Blocks.OAK_LOG)) left++;
			}
			return left;
		});
		var leftoverDirtPos = k.ctx.computeOnClient(mc -> {
			var list = new java.util.ArrayList<String>();
			for (BlockPos p : BlockPos.betweenClosed(base.offset(-5, 0, -5), base.offset(5, 10, 5))) {
				if (mc.level.getBlockState(p).is(Blocks.DIRT)) list.add(p.toShortString());
			}
			return list;
		});
		int collectedLogs = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.OAK_LOG));
		var uncollectedDrops = k.ctx.computeOnClient(mc -> {
			var list = new java.util.ArrayList<String>();
			var box = new net.minecraft.world.phys.AABB(base.getX() - 10, base.getY() - 2, base.getZ() - 10,
				base.getX() + 10, base.getY() + 14, base.getZ() + 10);
			for (var item : mc.level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, box)) {
				list.add(item.getItem().getItem() + "@" + String.format("(%.1f,%.1f,%.1f)", item.getX(), item.getY(), item.getZ()));
			}
			return list;
		});
		check(remainingLogs == 0, "高大茂密樹不可留下浮空樹幹：remainingLogs=" + remainingLogs);
		check(leftoverDirtPos.isEmpty(), "砍樹墊腳用的泥土應全部拆淨：leftoverDirt=" + leftoverDirtPos.size() + " pos=" + leftoverDirtPos);
		check(collectedLogs >= treeLogs.size() + 1,
			"砍下與卡在樹葉上的橡木原木都應撿齊：collectedLogs=" + collectedLogs + " expected>=" + (treeLogs.size() + 1)
				+ " remainingDrops=" + uncollectedDrops);
		System.out.println("[ok] 高大茂密樹整棵砍盡(無浮空樹幹、無殘留鷹架、撿起卡樹葉掉落物)：logs=" + collectedLogs);
	}

	/**
	 * 1. NOT_FOUND 提示依目標類型分流：礦石引導用 dig_tunnel，地表資源才建議 search=true。
	 * 2. mine(search=true) 在地表找不到半徑 48 格內目標時，沿水平探索航點走出並找到、採收超過 48 格外的地表方塊。
	 * 簡化：在平地往東鋪一條 3 格寬步道至 +56 格，於 +53/+54 放兩格紅沙(超過 48 格掃描半徑)。
	 * 找不到時的提示來自工具層，search 往外探索沒有離線案例。
	 */
	private void mineSearchExploresSurface(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.cmd("item replace entity @p hotbar.0 with minecraft:iron_pickaxe 1");
		k.cmd("item replace entity @p hotbar.1 with minecraft:iron_shovel 1");
		k.ctx.waitTicks(4);

		// 1. 礦石找不到時提示改用 dig_tunnel(不可誤導去用 search=true)
		var oreMiss = k.ai.call(k.ctx, "mine", args("block", "diamond_ore", "count", 1, "radius", 8, "wait_sec", 0));
		check(!oreMiss.ok() && oreMiss.text().contains("NOT_FOUND") && oreMiss.text().contains("dig_tunnel")
			&& !oreMiss.text().contains("search=true"), "礦石找不到應引導用 dig_tunnel 而非 search=true：" + oreMiss.text());

		// 2. 地表資源找不到時仍建議 search=true
		var surfMiss = k.ai.call(k.ctx, "mine", args("block", "red_sand", "count", 1, "radius", 8, "wait_sec", 0));
		check(!surfMiss.ok() && surfMiss.text().contains("NOT_FOUND") && surfMiss.text().contains("search=true"),
			"地表資源找不到應建議 search=true：" + surfMiss.text());

		// 3. 在 +53/+54(超過 48 格球半徑)同高度放置兩格紅沙，並鋪平往東步道供探索步行
		int y = c.getY();
		k.cmd("fill " + (c.getX() + 14) + " " + (y - 1) + " " + (c.getZ() - 1) + " "
			+ (c.getX() + 58) + " " + (y - 1) + " " + (c.getZ() + 1) + " minecraft:stone");
		k.cmd("fill " + (c.getX() + 14) + " " + y + " " + (c.getZ() - 1) + " "
			+ (c.getX() + 58) + " " + (y + 3) + " " + (c.getZ() + 1) + " minecraft:air");
		BlockPos sand1 = c.east(53), sand2 = c.east(54);
		k.setBlock(sand1, Blocks.RED_SAND.defaultBlockState());
		k.setBlock(sand2, Blocks.RED_SAND.defaultBlockState());
		k.ctx.waitTicks(5);

		try {
			String out = TestKit.untilDone(k, k.ai.call(k.ctx, "mine",
				args("block", "red_sand", "count", 2, "radius", 16, "search", true, "wait_sec", 30)), 60);
			check(out.contains("task_done: task=mine") && out.contains("mined=2/2"),
				"mine(search=true) 應透過水平探索找到並採完 48 格外的地表紅沙：" + out);
			boolean cleared = k.ctx.computeOnClient(mc ->
				mc.level.getBlockState(sand1).isAir() && mc.level.getBlockState(sand2).isAir());
			int got = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.RED_SAND));
			check(cleared && got >= 2, "兩格紅沙應挖乾淨並撿回背包：cleared=" + cleared + " got=" + got);
			System.out.println("[ok] mine(search=true) 地表探索採集 48 格外目標通過，且礦石/地表提示正確分流");
		} finally {
			k.setBlock(sand1, Blocks.AIR.defaultBlockState());
			k.setBlock(sand2, Blocks.AIR.defaultBlockState());
			k.cmd("tp @p " + TestKit.pos(c));
			k.ctx.waitTicks(4);
		}
	}

	/**
	 * 驗證 BlueprintPlacer 純方塊單 tick 快速連放在較大面牆(10×3=30 格)上的放置成功率與完成時間。
	 * 簡化：平地上長 10 格、高 3 格的純石磚牆。
	 */
	/** 蓋到一半被反射接手、人被帶到別處：交還後接著把剩下的格子蓋完，已經蓋好的不重蓋。 */
	private void buildResumesAfterTakeover(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.cmd("item replace entity @p hotbar.0 with minecraft:stone_bricks 32");
		k.ctx.waitTicks(4);
		k.agent().events.drainAll();
		BlockPos from = c.north(3).west(3), to = c.north(3).east(2);
		java.util.function.Supplier<Integer> placedOnServer = () -> k.server.computeOnServer(sv -> {
			int n = 0;
			for (BlockPos p : BlockPos.betweenClosed(from, to.above())) {
				if (sv.overworld().getBlockState(p).is(Blocks.STONE_BRICKS)) n++;
			}
			return n;
		});
		try {
			var build = k.ai.call(k.ctx, "build_wall", args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to),
				"height", 2, "material", "stone_bricks", "wait_sec", 0));
			check(build.ok(), "build_wall 沒能開始：" + build.text());
			int before = 0;
			for (int i = 0; i < 200 && before < 3; i++) {
				before = placedOnServer.get();
				if (before < 3) k.ctx.waitTick();
			}
			boolean taken = k.ctx.computeOnClient(mc -> k.agent().tasks.suspend());
			check(before >= 3 && before < 12 && taken, "應該在蓋到一半時被接手：placed=" + before + " suspended=" + taken);
			k.cmd("tp @p " + TestKit.pos(c.south(3)));
			k.ctx.waitTicks(10);
			k.ctx.runOnClient(mc -> k.agent().tasks.resume());
			String result = TestKit.untilEnds(k, build.text(), 60);
			int placed = placedOnServer.get();
			int left = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.STONE_BRICKS));
			check(result.contains("task_done: task=build_wall") && placed == 12, "交還後應該接著蓋完 12 格：placed=" + placed + " " + result);
			check(left == 20, "每格只用一塊建材：stone_bricks=" + left);
			System.out.println("[ok] build_wall 蓋到一半被接手帶走，交還後接著蓋完");
		} finally {
			k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(to.above()) + " minecraft:air");
		}
	}

	/**
	 * 施工搭著鷹架時被反射接手，回來蓋完並把鷹架拆乾淨；之後在鷹架站過的格子放下自己的方塊，
	 * 下一個施工任務不能把它當成上一輪留下的鷹架拆掉。
	 * 簡化：反射接手用 suspend/resume 代替；高處只有一排 4 格樓梯，第二個施工任務是 2 格矮牆。
	 */
	private void buildSparesBlocksWhereScaffoldStood(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		int bx = c.getX(), by = c.getY(), bz = c.getZ();
		String site = (bx - 2) + " " + by + " " + (bz + 1) + " " + (bx + 6) + " " + (by + 9) + " " + (bz + 6);
		k.cmd("fill " + site + " minecraft:air");
		k.cmd("fill " + (bx + 3) + " " + by + " " + (bz + 3) + " " + (bx + 3) + " " + (by + 7) + " " + (bz + 3) + " minecraft:stone");
		k.give("minecraft:oak_stairs", 8);
		k.give("minecraft:dirt", 32);
		k.give("minecraft:iron_shovel", 1);
		k.give("minecraft:cobblestone", 1);
		k.give("minecraft:stone_bricks", 2);
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		BlockPos origin = new BlockPos(bx + 2, by, bz + 3);
		BlockPos wallFrom = c.north(3).west(1), wallTo = c.north(3);
		try {
			var parts = new com.google.gson.JsonArray();
			parts.add(bpPart("0,7,-1", "0,7,2", "oak_stairs[facing=south,half=bottom]"));
			var create = McpTestClient.args("action", "create", "name", "被接手的高處屋簷",
				"origin", blockagent.game.Fmt.pos(origin).replace(" ", ""), "wait_sec", 0);
			create.add("parts", parts);
			var started = k.ai.call(k.ctx, "build_blueprint", create);
			check(started.ok(), "藍圖沒能開工：" + started.text());

			// 等鷹架搭起來，記下地面那一層的鷹架格，再讓反射接手一下
			java.util.function.Supplier<BlockPos> groundScaffold = () -> k.ctx.computeOnClient(mc -> {
				for (BlockPos scan : BlockPos.betweenClosed(origin.offset(-4, 0, -4), origin.offset(4, 0, 4))) {
					if (mc.level.getBlockState(scan).is(Blocks.DIRT)) return scan.immutable();
				}
				return null;
			});
			BlockPos stood = null;
			for (int i = 0; i < 300 && stood == null; i++) {
				stood = groundScaffold.get();
				if (stood == null) k.ctx.waitTick();
			}
			check(stood != null, "施工期間應該在地面搭起墊腳泥土");
			check(k.ctx.computeOnClient(mc -> k.agent().tasks.suspend()), "應該在搭著鷹架時被接手");
			k.ctx.waitTicks(10);
			k.ctx.runOnClient(mc -> k.agent().tasks.resume());
			String built = TestKit.untilEnds(k, started.text(), 180);
			String doneLine = built.lines().filter(l -> l.contains("task_done:")).findFirst().orElse("");
			check(doneLine.contains("result=built") && !doneLine.contains("scaffold_left"),
				"交還後應該蓋完並拆光鷹架：" + built);
			BlockPos spot = stood;
			check(k.server.computeOnServer(sv -> sv.overworld().getBlockState(spot).isAir()), "鷹架站過的格子應該已經拆掉：" + spot);

			// 在鷹架站過的那一格放下自己的方塊，再開另一個施工任務
			k.cmd("tp @p " + TestKit.pos(spot.south(2)));
			k.ctx.waitTicks(10);
			String placed = TestKit.untilDone(k, k.ai.call(k.ctx, "place_block",
				args("item", "cobblestone", "x", spot.getX(), "y", spot.getY(), "z", spot.getZ())), 20);
			check(k.server.computeOnServer(sv -> sv.overworld().getBlockState(spot).is(Blocks.COBBLESTONE)), "應該放下圓石：" + placed);
			String wall = TestKit.untilDone(k, k.ai.call(k.ctx, "build_wall", args("from", blockagent.game.Fmt.pos(wallFrom),
				"to", blockagent.game.Fmt.pos(wallTo), "height", 1, "material", "stone_bricks", "wait_sec", 30)), 60);
			check(wall.contains("task_done: task=build_wall"), "第二個施工任務應該完成：" + wall);
			check(k.server.computeOnServer(sv -> sv.overworld().getBlockState(spot).is(Blocks.COBBLESTONE)),
				"鷹架站過的格子上後來放的圓石不該被下一個施工任務拆掉：" + wall);
			System.out.println("[ok] 施工被接手後留下的鷹架座標不會讓下一個施工任務拆掉後來放的方塊");
		} finally {
			k.cmd("fill " + site + " minecraft:air");
			k.cmd("fill " + TestKit.pos(wallFrom) + " " + TestKit.pos(wallTo) + " minecraft:air");
		}
	}

	/**
	 * 建材不夠時 build_wall 不開工、不動世界；蓋到一半建材沒了，不乾等到卡住，直接以缺料失敗並說還缺多少。
	 * 簡化：6x2 的石磚牆；「蓋到一半沒了」用指令清掉背包裡的石磚。
	 */
	private void buildWallMissingMaterials(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos from = c.north(3).west(3), to = c.north(3).east(2);
		java.util.function.Supplier<Integer> placedOnServer = () -> k.server.computeOnServer(sv -> {
			int n = 0;
			for (BlockPos p : BlockPos.betweenClosed(from, to.above())) {
				if (sv.overworld().getBlockState(p).is(Blocks.STONE_BRICKS)) n++;
			}
			return n;
		});
		var wallArgs = args("from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to), "height", 2, "material", "stone_bricks", "wait_sec", 0);
		try {
			k.cmd("item replace entity @p hotbar.0 with minecraft:stone_bricks 4");
			k.ctx.waitTicks(4);
			var refused = k.ai.call(k.ctx, "build_wall", wallArgs);
			check(!refused.ok() && refused.text().contains("MISSING_MATERIALS"), "建材不夠時不該開工：" + refused.text());
			k.ctx.waitTicks(10);
			check(placedOnServer.get() == 0, "沒開工就不該放下任何方塊：placed=" + placedOnServer.get());

			k.cmd("item replace entity @p hotbar.0 with minecraft:stone_bricks 32");
			k.ctx.waitTicks(4);
			k.agent().events.drainAll();
			var build = k.ai.call(k.ctx, "build_wall", wallArgs);
			check(build.ok(), "build_wall 沒能開始：" + build.text());
			int before = 0;
			for (int i = 0; i < 200 && before < 3; i++) {
				before = placedOnServer.get();
				if (before < 3) k.ctx.waitTick();
			}
			k.cmd("clear @p minecraft:stone_bricks");
			long cleared = k.agent().tick();
			String result = TestKit.untilEnds(k, build.text(), 40);
			long waited = k.agent().tick() - cleared;
			int placed = placedOnServer.get();
			check(before >= 3 && placed < 12, "應該在蓋到一半時沒了建材：before=" + before + " placed=" + placed);
			check(result.contains("task_failed: task=build_wall") && result.contains("MISSING_MATERIALS"), "蓋到一半缺料應該以缺料失敗：" + result);
			check(waited < StuckPolicy.Category.WORK.ticks(), "缺料應該馬上回報，不該乾等到 20 秒卡住：" + waited + " ticks");
			System.out.println("[ok] build_wall 建材不夠不開工；蓋到一半沒了建材，" + waited + " tick 內以缺料失敗");
		} finally {
			k.cmd("fill " + TestKit.pos(from) + " " + TestKit.pos(to.above()) + " minecraft:air");
		}
	}

	/**
	 * 藍圖改版時拆掉不在新設計裡的自有方塊；demolish 拆光自己蓋的、不動別人放在旁邊的方塊，並刪掉紀錄。
	 * 簡化：設計只有一排 3 格圓石；「別人的方塊」是指令放的石頭。
	 */
	private void blueprintUpdateAndDemolish(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos origin = c.offset(-1, 0, 3);
		BlockPos foreign = origin.offset(1, 0, 1);
		String site = TestKit.pos(origin.offset(-1, 0, -1)) + " " + TestKit.pos(origin.offset(4, 2, 2));
		k.cmd("fill " + site + " minecraft:air");
		k.give("minecraft:cobblestone", 8);
		k.give("minecraft:iron_pickaxe", 1);
		k.ctx.waitTicks(5);
		java.util.function.Function<BlockPos, String> at = p -> k.server.computeOnServer(sv -> sv.overworld().getBlockState(p).toString());
		try {
			var parts = new com.google.gson.JsonArray();
			parts.add(bpPart("0,0,0", "2,0,0", "cobblestone"));
			var create = McpTestClient.args("action", "create", "name", "矮牆", "origin", blockagent.game.Fmt.pos(origin).replace(" ", ""), "wait_sec", 30);
			create.add("parts", parts);
			var started = k.ai.call(k.ctx, "build_blueprint", create);
			var idMatcher = java.util.regex.Pattern.compile("\\bid=([0-9a-f-]+)").matcher(started.text());
			check(idMatcher.find(), "應回傳藍圖 id：" + started.text());
			String id = idMatcher.group(1);
			String built = TestKit.untilDone(k, started, 60);
			check(built.contains("result=built"), "第一版應該蓋好：" + built);

			// 改版：東邊那一格不要了，改成往上疊一格
			var next = new com.google.gson.JsonArray();
			next.add(bpPart("0,0,0", "1,0,0", "cobblestone"));
			next.add(bpPart("0,1,0", "0,1,0", "cobblestone"));
			var update = McpTestClient.args("action", "update", "id", id, "wait_sec", 30);
			update.add("parts", next);
			String updated = TestKit.untilDone(k, k.ai.call(k.ctx, "build_blueprint", update), 60);
			check(updated.contains("task_done:"), "改版應該完成：" + updated);
			check(at.apply(origin.east(2)).contains("air"), "不在新設計裡的自有方塊應該拆掉：" + updated);
			check(at.apply(origin.above()).contains("cobblestone") && at.apply(origin).contains("cobblestone")
				&& at.apply(origin.east()).contains("cobblestone"), "新設計的 3 格都應該是圓石：" + updated);

			// 拆除：自己蓋的拆光，旁邊別人的石頭不動，紀錄刪掉
			k.cmd("setblock " + TestKit.pos(foreign) + " minecraft:stone");
			k.ctx.waitTicks(5);
			String gone = TestKit.untilDone(k, k.ai.call(k.ctx, "build_blueprint", args("action", "demolish", "id", id, "wait_sec", 30)), 60);
			check(gone.contains("task_done:") && gone.contains("demolished"), "拆除應該完成：" + gone);
			check(at.apply(origin).contains("air") && at.apply(origin.east()).contains("air") && at.apply(origin.above()).contains("air"),
				"自己蓋的 3 格都應該拆掉：" + gone);
			check(at.apply(foreign).contains("stone"), "別人放在旁邊的方塊不該動：" + gone);
			String list = k.ai.call(k.ctx, "build_blueprint", args("action", "list")).text();
			check(!list.contains(id), "拆完後紀錄應該刪掉：" + list);
			System.out.println("[ok] 藍圖改版拆掉舊版多出來的自有方塊，demolish 拆光自己蓋的並刪掉紀錄");
		} finally {
			k.cmd("fill " + site + " minecraft:air");
		}
	}

	/**
	 * build_house 在平地上蓋好一間小屋：四面牆與屋頂都放齊，門口留著，結束時沒有留下鷹架。
	 * 簡化：外牆 5x5、室內高 3，門是一個開口(door=none)，沒有窗戶也不鋪地板。
	 */
	private void buildHouseSmall(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos from = c.offset(-2, 0, 3), to = c.offset(2, 0, 7);
		String site = TestKit.pos(from.offset(-2, 0, -2)) + " " + TestKit.pos(to.offset(2, 6, 2));
		k.cmd("fill " + site + " minecraft:air");
		k.give("minecraft:oak_planks", 64);
		k.give("minecraft:oak_planks", 64);
		k.give("minecraft:dirt", 32);
		k.give("minecraft:iron_shovel", 1);
		k.ctx.waitTicks(5);
		try {
			String built = TestKit.untilDone(k, k.ai.call(k.ctx, "build_house", args("from", blockagent.game.Fmt.pos(from),
				"to", blockagent.game.Fmt.pos(to), "material", "oak_planks", "height", 3, "door", "none", "wait_sec", 30)), 240);
			check(built.contains("task_done:") && built.contains("result=built") && !built.contains("scaffold_left"), "小屋應該蓋好並拆光鷹架：" + built);
			String wrong = k.server.computeOnServer(sv -> {
				var lvl = sv.overworld();
				int openings = 0;
				for (BlockPos p : BlockPos.betweenClosed(from, to.above(2))) {
					boolean wall = p.getX() == from.getX() || p.getX() == to.getX() || p.getZ() == from.getZ() || p.getZ() == to.getZ();
					BlockState st = lvl.getBlockState(p);
					if (!wall) {
						if (!st.isAir()) return "室內應該是空的：" + p + " " + st;
					} else if (st.isAir()) {
						openings++;
					} else if (!st.is(Blocks.OAK_PLANKS)) {
						return "牆上有別的方塊：" + p + " " + st;
					}
				}
				if (openings != 2) return "牆上應該只有 2 格高的門口：openings=" + openings;
				for (BlockPos p : BlockPos.betweenClosed(from.above(3), to.above(3))) {
					if (!lvl.getBlockState(p).is(Blocks.OAK_PLANKS)) return "屋頂缺一格：" + p;
				}
				for (BlockPos p : BlockPos.betweenClosed(from.offset(-2, 0, -2), to.offset(2, 6, 2))) {
					if (lvl.getBlockState(p).is(Blocks.DIRT)) return "留下了鷹架：" + p;
				}
				return "";
			});
			check(wrong.isEmpty(), wrong + " " + built);
			System.out.println("[ok] build_house 蓋好 5x5 小屋：牆、屋頂、門口都對，沒有留下鷹架");
		} finally {
			k.cmd("fill " + site + " minecraft:air");
		}
	}

	/**
	 * herd 帶到一半被反射接手：交還後接著把羊帶進圍欄、關門，自己在欄外。
	 * 簡化：反射接手用 suspend/resume 代替；場地與 herd_sheep_through_gate 相同。
	 */
	private void herdResumesAfterTakeover(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		BlockPos from = c.offset(5, 0, -2), to = c.offset(8, 0, 2), gate = c.offset(4, 0, 0);
		int y = c.getY();
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 3) + " " + (c.getX() + 9) + " " + y + " " + (c.getZ() + 3) + " minecraft:oak_fence");
		k.cmd("fill " + (c.getX() + 5) + " " + y + " " + (c.getZ() - 2) + " " + (c.getX() + 8) + " " + y + " " + (c.getZ() + 2) + " minecraft:air");
		k.cmd("setblock " + TestKit.pos(gate) + " minecraft:oak_fence_gate[facing=west]");
		int[] ids = k.server.computeOnServer(s -> new int[]{
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(-6, 0, -2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId(),
			net.minecraft.world.entity.EntityTypes.SHEEP.spawn(s.overworld(), c.offset(-6, 0, 2), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId()});
		k.cmd("item replace entity @p weapon.offhand with minecraft:wheat 2");
		k.ctx.waitTicks(10);
		k.agent().events.drainAll();
		int mark = TestKit.mark(k);
		var herd = k.ai.call(k.ctx, "herd", args("target", "sheep", "count", 2,
			"from", blockagent.game.Fmt.pos(from), "to", blockagent.game.Fmt.pos(to), "wait_sec", 0));
		check(herd.ok(), "herd 沒能開始：" + herd.text());
		// 等走到羊旁邊(羊開始跟)才接手
		boolean near = k.waitUntil(400, mc -> {
			for (int id : ids) {
				var e = mc.level.getEntity(id);
				if (e != null && e.distanceToSqr(mc.player) < 16) return true;
			}
			return false;
		});
		boolean taken = k.ctx.computeOnClient(mc -> k.agent().tasks.suspend());
		check(near && taken, "應該在走到羊旁邊時被接手：near=" + near + " suspended=" + taken);
		k.ctx.waitTicks(10);
		k.ctx.runOnClient(mc -> k.agent().tasks.resume());
		String text = TestKit.untilEnds(k, herd.text(), 180);
		boolean inside = k.server.computeOnServer(s -> {
			for (int id : ids) {
				var e = s.overworld().getEntity(id);
				if (e == null) return false;
				BlockPos b = e.blockPosition();
				if (b.getX() < from.getX() || b.getX() > to.getX() || b.getZ() < from.getZ() || b.getZ() > to.getZ()) return false;
			}
			return true;
		});
		// 失敗時印出當次行動記錄：過不了門時有 gate_blocked(卡在哪一段、人的位置、門格裡的動物數)
		if (!text.contains("task_done: task=herd") || !inside) System.out.println(TestKit.since(k, mark));
		check(text.contains("task_done: task=herd") && text.contains("brought=2") && inside, "交還後應該把 2 隻羊都帶進圍欄：inside=" + inside + " " + text);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(gate).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> mc.player.getX() < gate.getX() + 1), "自己應在圍欄外：" + text);
		System.out.println("[ok] herd 帶到一半被接手，交還後接著把羊帶進圍欄並關門");
	}

	/**
	 * livestock 宰殺到一半被反射接手：交還後已殺的不重算、不多殺，做完出欄關門。
	 * 簡化：反射接手用 suspend/resume 代替；5 頭成年牛、殺 2 留 2，多殺會剩不到 3 頭。牛有沒有從門邊溜出去由其他畜欄情境看。
	 */
	private void livestockResumesAfterTakeover(TestKit k, BlockPos c) {
		fivePen(k, c, true);
		k.cmd("tp @p " + TestKit.pos(c.offset(1, 0, 0)));
		int[] ids = k.server.computeOnServer(s -> {
			int[] out = new int[5];
			for (int i = 0; i < 5; i++) {
				out[i] = net.minecraft.world.entity.EntityTypes.COW.spawn(s.overworld(), c.offset(6 + i % 3, 0, i / 3), net.minecraft.world.entity.EntitySpawnReason.COMMAND).getId();
			}
			return out;
		});
		java.util.function.Supplier<Integer> alive = () -> k.server.computeOnServer(s -> {
			int n = 0;
			for (int id : ids) {
				if (s.overworld().getEntity(id) instanceof net.minecraft.world.entity.animal.cow.Cow cow && cow.isAlive()) n++;
			}
			return n;
		});
		k.give("minecraft:iron_sword", 1);
		k.ctx.waitTicks(10);
		k.agent().events.drainAll();
		var cull = k.ai.call(k.ctx, "livestock", args("action", "cull", "target", "cow", "count", 2, "keep", 2,
			"from", blockagent.game.Fmt.pos(c.offset(5, 0, -2)), "to", blockagent.game.Fmt.pos(c.offset(9, 0, 2)), "wait_sec", 0));
		check(cull.ok(), "livestock 沒能開始：" + cull.text());
		int left = 5;
		for (int i = 0; i < 600 && left == 5; i++) {
			left = alive.get();
			if (left == 5) k.ctx.waitTick();
		}
		boolean taken = k.ctx.computeOnClient(mc -> k.agent().tasks.suspend());
		check(left == 4 && taken, "應該在殺了第一頭之後被接手：alive=" + left + " suspended=" + taken);
		k.ctx.waitTicks(10);
		k.ctx.runOnClient(mc -> k.agent().tasks.resume());
		String text = TestKit.untilEnds(k, cull.text(), 120);
		int remaining = alive.get();
		check(text.contains("task_done: task=livestock") && remaining == 3, "交還後應該只再殺 1 頭(共 2 頭、剩 3 頭)：alive=" + remaining + " " + text);
		check(text.contains("killed=2"), "已殺的數量應該保留：" + text);
		check(k.server.computeOnServer(s -> !s.overworld().getBlockState(c.offset(4, 0, 0)).getValue(net.minecraft.world.level.block.FenceGateBlock.OPEN)),
			"柵欄門應關上：" + text);
		check(k.ctx.computeOnClient(mc -> !inFivePen(mc.player, c)), "自己應在圍欄外：" + text);
		System.out.println("[ok] livestock 宰殺到一半被接手，交還後不多殺，做完出欄關門");
	}

	private void buildWallLarge(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.cmd("item replace entity @p hotbar.0 with minecraft:stone_bricks 64");
		k.ctx.waitTicks(4);

		BlockPos from = c.north(4).west(4), to = c.north(4).east(5);
		int height = 3;
		long startMs = System.currentTimeMillis();
		String out = TestKit.untilDone(k, k.ai.call(k.ctx, "build_wall", args(
			"from", blockagent.game.Fmt.pos(from),
			"to", blockagent.game.Fmt.pos(to),
			"height", height,
			"material", "stone_bricks",
			"wait_sec", 30)), 60);
		long elapsedMs = System.currentTimeMillis() - startMs;

		int placed = k.ctx.computeOnClient(mc -> {
			int n = 0;
			for (int x = from.getX(); x <= to.getX(); x++) {
				for (int dy = 0; dy < height; dy++) {
					if (mc.level.getBlockState(new BlockPos(x, from.getY() + dy, from.getZ())).is(Blocks.STONE_BRICKS)) n++;
				}
			}
			return n;
		});
		try {
			check(out.contains("task_done: task=build_wall") && placed == 30,
				"10x3 純方塊大面牆應全部放齊(30/30)：placed=" + placed + " out=" + out);
			System.out.println("[ok] build_wall 10x3(30 格純方塊)全部成功，耗時 " + elapsedMs + " ms");
		} finally {
			k.cmd("fill " + from.getX() + " " + from.getY() + " " + from.getZ() + " "
				+ to.getX() + " " + (from.getY() + height - 1) + " " + to.getZ() + " minecraft:air");
		}
	}

}
