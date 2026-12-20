package blockagent.testkit.build;

import blockagent.testkit.McpTestClient;
import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.core.StuckPolicy;
import blockagent.game.Inv;
import blockagent.game.act.Confirm;
import blockagent.game.act.Moves;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;

import java.util.List;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.untilDone;

/**
 * 施工類工作：clear_area、build_blueprint、build_wall、place_block、light_area、make_path，以及拆方塊時挑工具與保護貴重工具。
 */
@SuppressWarnings("UnstableApiUsage")
public class BuildGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "BuildGameTest");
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
			arena.test("pickup_capacity", this::pickupCapacity);
			arena.test("dig_restart", this::digRestart);
			arena.test("placement_contact", this::placementContact);
			arena.test("chest_balance", this::chestBalance);
			arena.test("craft_balance", this::craftBalance);
			arena.test("lead_contact", this::leadContact);
			arena.test("rod_contact", this::rodContact);
			arena.test("gate_prediction", this::gatePrediction);
			arena.test("place_facing", this::placeFacing);
			arena.test("place_half_sneak", this::testPlaceHalfSneakAndGuard);
			arena.test("light_area_skips_others_build", this::lightAreaSkipsOthersBuild);
			arena.test("build_wall_refill_hotbar", this::buildWallFromMainInventory);
			arena.test("build_wall_clears_natural_terrain", this::buildWallClearsNaturalTerrain);
			arena.test("tool_match_break", this::toolMatchBreak);
			arena.test("precious_tool_protection", this::preciousToolProtection);
			arena.test("build_wall_large", this::buildWallLarge);
			arena.test("build_resumes_after_takeover", this::buildResumesAfterTakeover);
			arena.test("build_spares_blocks_where_scaffold_stood", this::buildSparesBlocksWhereScaffoldStood);
			arena.test("build_wall_missing_materials", this::buildWallMissingMaterials);
			arena.test("blueprint_update_and_demolish", this::blueprintUpdateAndDemolish);
			arena.test("build_house_small", this::buildHouseSmall);
			arena.test("make_path_road", this::makePathRoad);
			arena.test("make_path_lava_ring", this::makePathLavaRing);
			arena.test("make_path_platform_gap", this::makePathPlatformGap);
		}
		// 地獄開路：每次重建的獨立世界(測試世界的種子固定為 1，地獄照原版生成)，開過的地形不會留給重跑
		try (var arena = suite.arena(w -> w.worldBuilder().create(), BuildGameTest::netherSetup)) {
			arena.test("make_path_nether", this::makePathNether);
		}
		try (var arena = suite.optInArena(w -> w.worldBuilder().create(), BuildGameTest::netherSetup)) {
			arena.test("nether_path_scan", (k, _) -> netherPathScan(k));
			arena.test("nether_terrain_capture", (k, _) -> netherTerrainCapture(k));
		}
		// 每次重建原版世界，重跑用 -PtestSeed=紀錄的數字。
		String seed = System.getProperty("blockagent.test.seed", "1");
		try (var arena = suite.arena(TestKit.vanillaWorld(seed, true), k -> {
			k.difficulty("normal");
			k.cmd("gamerule spawn_mobs true");
			k.cmd("gamerule spawn_monsters true");
			k.cmd("gamerule advance_time true");
			k.start();
			return k.myPos();
		}).freshOnRepeat()) {
			arena.test("nether_road_sample", (k, _) -> sampleRoad(k));
		}
		suite.finish();
	}

	private void sampleRoad(TestKit k) {
		giveNetherKit(k);
		var endpoints = k.server.computeOnServer(s -> {
			ServerLevel level = s.getLevel(net.minecraft.world.level.Level.NETHER);
			long seed = level.getSeed();
			System.out.println("[data] sample version=" + net.minecraft.SharedConstants.getCurrentVersion().name()
				+ " seed=" + seed + " difficulty=" + level.getDifficulty() + " setup=tp,netherKit");
			// 奇偶種子分成短軸向與長斜向。從固定基準附近選柱，只查腳底與頭部，不以能不能走通篩選。
			var random = new java.util.Random(seed);
			boolean diagonal = (seed & 1) == 0;
			int run = (diagonal ? 24 : 12) + random.nextInt(6);
			int side = diagonal ? run / 2 : 0;
			String replay = System.getenv("BLOCKAGENT_TEST_ROAD");
			String offset = System.getenv("BLOCKAGENT_TEST_OFFSET");
			if (offset != null) {
				check(replay == null, "指定重播時不可同時指定探索方向");
				String[] pair = offset.split(",", -1);
				check(pair.length == 2, "BLOCKAGENT_TEST_OFFSET 需要 dx,dz");
				run = Integer.parseInt(pair[0]);
				side = Integer.parseInt(pair[1]);
				check(run != 0 || side != 0, "起訖不能在同一欄");
			}
			for (int i = 0; i < 8; i++) {
				BlockPos anchor = NETHER_FROM.south(random.nextInt(33) - 16);
				// 明確指定方向時，每次變換兩個區塊，避免八次都在同一面岩壁找起點。
				if (offset != null) anchor = anchor.east(32 * i);
				BlockPos from, to;
				if (replay == null) {
					from = sampleFeet(level, anchor);
					to = sampleFeet(level, anchor.offset(run, 0, side));
				} else {
					// 重播只接受紀錄的兩格。原場地失效時不能悄悄換下一條。
					int[] xyz = java.util.Arrays.stream(replay.split(",")).mapToInt(Integer::parseInt).toArray();
					check(xyz.length == 6, "BLOCKAGENT_TEST_ROAD 需要起訖六個座標");
					from = new BlockPos(xyz[0], xyz[1], xyz[2]);
					to = new BlockPos(xyz[3], xyz[4], xyz[5]);
					check(standable(level, xyz[0], xyz[1], xyz[2]) && standable(level, xyz[3], xyz[4], xyz[5]),
						"原路線的起點或終點無法站立 " + replay);
				}
				if (from == null || to == null) {
					System.out.println("[data] invalid anchor=" + anchor + " dx=" + run + " dz=" + side
						+ " noStand=" + (from == null ? "start" : "goal"));
					continue;
				}
				var line = new blockagent.core.nav.RoadLine(new blockagent.core.nav.Goal.Road(
					from.getX(), from.getY(), from.getZ(), to.getX(), to.getY(), to.getZ()));
				StringBuilder terrain = new StringBuilder();
				for (int col = 0; col < line.size(); col++) {
					var at = new BlockPos(line.x(col), (int) Math.round(line.baseY(col)), line.z(col));
					terrain.append(level.getFluidState(at.below()).is(net.minecraft.tags.FluidTags.LAVA) ? 'L'
						: solid(level, at.getX(), at.getY(), at.getZ()) ? '#'
						: standable(level, at.getX(), at.getY(), at.getZ()) ? '.' : '?');
				}
				System.out.println("[data] candidate from=" + from.toShortString() + " to=" + to.toShortString()
					+ " profile=" + terrain + " independentWalk=" + walkReach(level, from, to));
				return List.of(from, to);
			}
			return List.<BlockPos>of();
		});
		check(!endpoints.isEmpty(), "沒有合法起訖，這次沒有測到路線");
		BlockPos from = endpoints.getFirst(), to = endpoints.getLast();
		System.out.println("[data] replay ORG_GRADLE_PROJECT_testSeed=" + k.server.computeOnServer(s -> s.overworld().getSeed())
			+ " BLOCKAGENT_TEST_ROAD=" + (from.toShortString() + "," + to.toShortString()).replace(" ", "")
			+ " bin/verify cases nether_road_sample");
		k.cmd("execute in minecraft:the_nether run tp @p " + TestKit.pos(from));
		// 保留原短題的雙端載入。超出原取樣範圍時由導航實際推進載入，地形讀取只發生在伺服器。
		boolean extended = Math.max(Math.abs(to.getX() - from.getX()), Math.abs(to.getZ() - from.getZ())) > 29;
		check(k.waitUntil(400, mc -> mc.level.dimension().equals(net.minecraft.world.level.Level.NETHER)
			&& mc.level.isLoaded(from) && (extended || mc.level.isLoaded(to)) && mc.player.blockPosition().equals(from)), "起點或終點未就緒");
		System.out.println("[data] horizontal=" + Math.hypot(to.getX() - from.getX(), to.getZ() - from.getZ())
			+ " targetLoadedAtStart=" + k.ctx.computeOnClient(mc -> mc.level.isLoaded(to)));
		k.onServer(s -> {
			var p = k.me(s);
			System.out.println("[data] initial hp=" + p.getHealth() + " food=" + p.getFoodData().getFoodLevel()
				+ " inventory=" + p.getInventory().getNonEquipmentItems());
		});
		int mark = TestKit.mark(k);
		int[] before = k.server.computeOnServer(s -> hurtAndDeaths(k.me(s)));
		try {
			var outward = new java.util.LinkedHashSet<BlockPos>();
			if (!sampleLeg(k, "make_path", to, outward)) return;
			var back = new java.util.LinkedHashSet<BlockPos>();
			boolean arrived = sampleLeg(k, "goto", from, back);
			long shared = back.stream().filter(outward::contains).count();
			System.out.println("[data] return arrived=" + arrived + " sharedFeet=" + shared + "/" + back.size()
				+ " outwardFeet=" + outward.size() + " walkAfter=" + k.server.computeOnServer(s ->
					walkReach(s.getLevel(net.minecraft.world.level.Level.NETHER), from, to)));
		} finally {
			String log = TestKit.since(k, mark);
			var searches = log.lines().filter(row -> row.contains("\"nav_search\"") && row.contains("road ")).toList();
			System.out.println("[data] roadSearches=" + searches.size()
				+ " partial=" + searches.stream().filter(row -> row.contains("status=partial")).count()
				+ " hazardReplans=" + log.lines().filter(row -> row.contains("\"nav_replan\"") && row.contains("hazard_cost_increased")).count());
			for (String row : log.lines().toList()) {
				if (row.contains("\"nav_search\"") || row.contains("\"nav_step\"") || row.contains("\"nav_replan\"")
					|| row.contains("\"task_failed\"") || row.contains("\"source\":\"reflex\"")) System.out.println("[road-event] " + row);
			}
			int[] after = k.server.computeOnServer(s -> hurtAndDeaths(k.me(s)));
			System.out.println("[data] damageTenths=" + (after[0] - before[0]) + " deaths=" + (after[1] - before[1]));
			check(after[1] == before[1], "地獄試走死亡");
			TestKit.review(after[0] == before[0], "地獄試走未受傷", "傷害 " + (after[0] - before[0]) / 10.0);
		}
	}

	/** 從熔岩海上方到比基準高 32 格的洞穴，先選接近基準高度的合法站位。 */
	private static BlockPos sampleFeet(ServerLevel level, BlockPos anchor) {
		for (int offset = 0; offset <= 32; offset++) {
			for (int y : new int[]{anchor.getY() + offset, anchor.getY() - offset}) {
				if (y < 32 || !standable(level, anchor.getX(), y, anchor.getZ())) continue;
				var feet = new BlockPos(anchor.getX(), y, anchor.getZ());
				if (level.getBlockState(feet.below()).isFaceSturdy(level, feet.below(), Direction.UP)
					&& !level.getBlockState(feet.below()).is(Blocks.MAGMA_BLOCK) && level.getBlockState(feet).isAir()) return feet;
			}
		}
		return null;
	}

	/** 一趟只下令一次。逐 tick 觀測站位，沒有下一段傳送、補給或重試。 */
	private static boolean sampleLeg(TestKit k, String action, BlockPos goal, java.util.Set<BlockPos> feet) {
		boolean build = action.equals("make_path");
		int mark = TestKit.mark(k);
		var command = args("x", goal.getX(), "y", goal.getY(), "z", goal.getZ(), "wait_sec", 0);
		if (!build) command.addProperty("range", 0);
		System.out.println("[data] command=" + action + " " + command);
		var result = k.ai.call(k.ctx, action, command);
		check(result.ok(), action + " 啟動失敗 " + result.text());
		int still = 0, longest = 0;
		boolean reached = false;
		BlockPos last = null;
		// 採樣上限沿用既有地獄開路與回程預算。只數站在地上的格子，跳過的欄位不推定經過。
		int limit = (build ? NETHER_MAKE_SECONDS : NETHER_WALK_SECONDS) * 20;
		for (int t = 0; t < limit && k.ctx.computeOnClient(mc -> k.agent().tasks.hasActiveTask()); t++) {
			BlockPos pos = k.ctx.computeOnClient(mc -> mc.player.onGround() ? k.agent().nav.feet().immutable() : null);
			if (pos != null) feet.add(pos);
			// 等到 MCP 事件送達才查位置，玩家可能已滑出終點格。同步觀察伺服器是否實際進過該格。
			if (!reached) reached = k.server.computeOnServer(s -> k.me(s).blockPosition().equals(goal));
			still = pos != null && pos.equals(last) ? still + 1 : 0;
			longest = Math.max(longest, still);
			last = pos;
			k.ctx.waitTick();
		}
		boolean entered = reached || k.server.computeOnServer(s -> k.me(s).blockPosition().equals(goal));
		String end = TestKit.untilEnds(k, result.text(), NETHER_WALK_SECONDS);
		String log = TestKit.since(k, mark);
		boolean success = end.contains("task_done: task=" + action) && (!build || end.contains("arrived=true"));
		System.out.println("[data] leg=" + action + " goal=" + goal.toShortString() + " longestStillTicks=" + longest
			+ " serverEntered=" + entered + " feet=" + feet.stream().map(BlockPos::toShortString).toList() + " result=" + end.replace('\n', ' '));
		k.onServer(s -> {
			var p = k.me(s);
			var level = s.getLevel(net.minecraft.world.level.Level.NETHER);
			long unsupported = feet.stream().filter(at -> !solid(level, at.getX(), at.getY() - 1, at.getZ())).count();
			var dark = feet.stream().filter(at -> level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, at) == 0).toList();
			System.out.println("[data] leg=" + action + " darkFeet=" + dark.stream().map(BlockPos::toShortString).toList()
				+ " missingTorch=" + end.contains("torch_missing=") + " unlit=" + end.contains("unlit="));
			System.out.println("[data] leg=" + action + " server=" + p.blockPosition() + " noFloorSamples=" + unsupported
				+ " zeroBlockLight=" + dark.size() + " food=" + p.getFoodData().getFoodLevel() + " hp=" + p.getHealth()
				+ " cobble=" + p.getInventory().countItem(Items.COBBLESTONE) + " torches=" + p.getInventory().countItem(Items.TORCH));
			if (success) {
				check(entered || p.blockPosition().equals(goal), "回報抵達但伺服器未進入終點 " + goal);
				System.out.println("[data] settledOnGoal=" + p.blockPosition().equals(goal) + " goal=" + goal);
			}
		});
		check(!log.contains("partial_segment_loop"), "自然地形出現分段循環，須核對同趟搜尋 " + end);
		if (!build) check(!end.contains("placed=") && !end.contains("dug=") && !log.contains("\"nav_step\""), "回程額外施工 " + end);
		return TestKit.review(success && !feet.isEmpty(), build ? "自然地獄開路抵達且有站位" : "自然地獄單次回程抵達且有站位", end);
	}

	private static BlockPos netherSetup(TestKit k) {
		k.cmd("difficulty peaceful");
		k.start();
		return k.myPos();
	}

	/** 固定初速與容量，直接觀察原版撿取，排除尋路與掉落表。 */
	private void pickupCapacity(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		for (int space : new int[]{2, 1, 0}) {
			k.onServer(s -> {
				var inv = k.me(s).getInventory();
				for (int i = 0; i < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; i++) {
					inv.setItem(i, i == 0 ? new ItemStack(Items.STONE, 64 - space) : new ItemStack(Items.DIRT, 64));
				}
			});
			check(TestKit.waitFor(k, Confirm.BLOCK_USED.ticks(), () -> k.ctx.computeOnClient(mc ->
				mc.player.getInventory().countItem(Items.STONE) == 64 - space)), "初始背包未同步");
			var drop = k.server.computeOnServer(s -> {
				var item = new net.minecraft.world.entity.item.ItemEntity(s.overworld(), c.getX() + 0.5, c.getY(), c.getZ() + 0.5,
					new ItemStack(Items.STONE, 2));
				item.setDeltaMovement(0, 0, 0);
				item.setDefaultPickUpDelay();
				check(s.overworld().addFreshEntity(item), "未生成掉落物");
				return item;
			});
			// 原版預設十 tick 禁撿，另留一段同長時間讓玩家碰到物品。
			k.ctx.waitTicks(20);
			k.onServer(s -> {
				int left = drop.isRemoved() ? 0 : drop.getItem().getCount();
				int gained = k.me(s).getInventory().countItem(Items.STONE) - (64 - space);
				System.out.println("[data] pickup_capacity space=" + space + " gained=" + gained + " left=" + left);
				check(drop.tickCount >= 10 && gained == space && left == 2 - space, "拾取或地面餘量不符，容量 " + space);
				if (!drop.isRemoved()) drop.discard();
			});
			check(TestKit.waitFor(k, Confirm.BLOCK_USED.ticks(), () -> k.ctx.computeOnClient(mc ->
				mc.player.getInventory().countItem(Items.STONE) == 64)), "拾取後背包未同步");
		}
	}

	/** 共用場地清背包不會重設快捷欄。把指定數量放到當前主手，等兩端都就緒再操作。 */
	private static void prepareHand(TestKit k, net.minecraft.world.item.Item item, int amount) {
		k.cmd("item replace entity @p weapon.mainhand with minecraft:" + Inv.id(item) + " " + amount);
		check(k.waitUntil(Confirm.BLOCK_USED.ticks(), mc -> {
			var held = mc.player.getMainHandItem();
			return held.is(item) && held.getCount() == amount;
		}), "客戶端主手未同步 " + item);
		k.onServer(s -> {
			var p = k.me(s);
			var held = p.getMainHandItem();
			System.out.println("[data] selected=" + p.getInventory().getSelectedSlot() + " hand=" + held);
			check(held.is(item) && held.getCount() == amount, "伺服器主手不符 " + item);
		});
	}

	/** 挖石頭途中放手，靜候一秒後交給正式任務重挖。先空手，避免上一輪產物混入。 */
	private void digRestart(TestKit k, BlockPos c) {
		BlockPos at = c.south(3);
		for (boolean pick : new boolean[]{false, true}) {
			k.clearInventory();
			k.cmd("tp @p " + TestKit.pos(c) + " 0 0");
			k.setBlock(at, Blocks.STONE.defaultBlockState());
			if (pick) prepareHand(k, Items.STONE_PICKAXE, 1);
			k.ctx.waitTicks(5);
			k.ctx.runOnClient(mc -> {
				check(mc.player.getMainHandItem().is(Items.STONE_PICKAXE) == pick, "主手未就緒");
				check(mc.gameMode.startDestroyBlock(at, Direction.NORTH), "開始挖掘被拒");
				check(mc.gameMode.continueDestroyBlock(at, Direction.NORTH), "續挖被拒");
				mc.gameMode.stopDestroyBlock();
			});
			k.ctx.waitTicks(20);
			check(k.server.computeOnServer(s -> s.overworld().getBlockState(at).is(Blocks.STONE)
				&& k.me(s).getMainHandItem().getDamageValue() == 0), "放手後仍拆除或耗損工具");
			String result = untilDone(k, k.ai.call(k.ctx, "break_block",
				args("x", at.getX(), "y", at.getY(), "z", at.getZ())), 25);
			check(result.contains("state=broken"), result);
			k.onServer(s -> {
				int damage = k.me(s).getMainHandItem().getDamageValue();
				int loot = k.me(s).getInventory().countItem(Items.COBBLESTONE)
					+ s.overworld().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
						new net.minecraft.world.phys.AABB(at).inflate(4)).stream().filter(e -> e.getItem().is(Items.COBBLESTONE))
						.mapToInt(e -> e.getItem().getCount()).sum();
				System.out.println("[data] dig_restart pick=" + pick + " damage=" + damage + " cobble=" + loot);
				check(s.overworld().getBlockState(at).isAir(), "伺服器還有石頭");
				check(damage == (pick ? 1 : 0) && loot == (pick ? 1 : 0), "工具耗損或產物錯誤");
			});
			check(k.ctx.computeOnClient(mc -> mc.level.getBlockState(at).isAir()), "客戶端還有石頭");
		}
	}

	/** 固定面南，從上方放置，及從門背面開門。占用格檢查無耗材，不當成伺服器拒絕注入。 */
	private void placementContact(TestKit k, BlockPos c) {
		BlockPos at = c.south(2);
		for (String mode : new String[]{"dirt", "stairs", "occupied", "reverse"}) {
			boolean gate = mode.equals("reverse");
			boolean occupied = mode.equals("occupied");
			boolean stairs = mode.equals("stairs");
			var item = stairs ? Items.OAK_STAIRS : Items.DIRT;
			var before = gate ? Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.FACING, Direction.NORTH)
				: occupied ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState();
			var expected = gate ? before.setValue(FenceGateBlock.OPEN, true).setValue(FenceGateBlock.FACING, Direction.SOUTH)
				: occupied ? before : stairs ? Blocks.OAK_STAIRS.defaultBlockState().setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.SOUTH)
				: Blocks.DIRT.defaultBlockState();
			k.clearInventory();
			k.cmd("tp @p " + TestKit.pos(c) + " 0 0");
			k.setBlock(at, before);
			if (!gate) prepareHand(k, item, 2);
			k.ctx.waitTicks(5);
			var pending = k.ctx.computeOnClient(mc -> {
				check(mc.level.getBlockState(at).equals(before), mode + " 起始格錯誤");
				var result = Moves.useOn(mc, gate ? at : at.below(), gate ? Direction.NORTH : Direction.UP);
				check(result.consumesAction() != occupied, mode + " 點擊結果 " + result);
				check(mc.level.getBlockState(at).equals(expected), mode + " 預測錯誤 " + mc.level.getBlockState(at));
				return occupied ? null : k.agent().tracker.observeUse(mc.level, at);
			});
			if (!occupied) {
				check(TestKit.waitFor(k, Confirm.BLOCK_USED.ticks(), pending::isDone) && expected.equals(pending.join().state()),
					mode + " 回覆不符");
			} else k.ctx.waitTicks(20); // 不成功的點擊沒有預測要等，觀察一秒
			int kept = gate ? 0 : occupied ? 2 : 1;
			k.onServer(s -> {
				int count = k.me(s).getInventory().countItem(item);
				var actual = s.overworld().getBlockState(at);
				System.out.println("[data] placement_contact " + mode + " state=" + actual + " kept=" + count);
				check(actual.equals(expected) && count == kept, mode + " 伺服器方塊或耗材不符");
			});
			check(k.ctx.computeOnClient(mc -> mc.level.getBlockState(at).equals(expected)
				&& mc.player.getInventory().countItem(item) == kept), mode + " 結算錯誤");
		}
	}

	/** 原版箱子點擊與關閉。普通點取時游標帶物關閉，快速移動時只留一件容量。 */
	private void chestBalance(TestKit k, BlockPos c) {
		BlockPos at = c.south(2);
		k.cmd("tp @p " + TestKit.pos(c));
		k.setBlock(at, Blocks.CHEST.defaultBlockState());
		for (boolean quick : new boolean[]{false, true}) {
			k.clearInventory();
			k.onServer(s -> {
				var chest = (net.minecraft.world.level.block.entity.ChestBlockEntity) s.overworld().getBlockEntity(at);
				chest.setItem(0, new ItemStack(Items.STONE, 2));
				if (quick) {
					var inv = k.me(s).getInventory();
					for (int i = 0; i < Inv.MAIN_SIZE; i++) {
						inv.setItem(i, i == 0 ? new ItemStack(Items.STONE, 63) : new ItemStack(Items.DIRT, 64));
					}
				}
			});
			k.ctx.waitTicks(5);
			k.ctx.runOnClient(mc -> Moves.useOn(mc, at, Direction.NORTH));
			check(TestKit.waitFor(k, Confirm.MENU_OPENED.ticks(), () -> k.ctx.computeOnClient(mc ->
				mc.player.containerMenu instanceof net.minecraft.world.inventory.ChestMenu menu
					&& menu.getSlot(0).getItem().getCount() == 2)), "箱子未同步");
			k.ctx.runOnClient(mc -> {
				var menu = mc.player.containerMenu;
				Inv.click(mc, menu, 0, 0, quick ? net.minecraft.world.inventory.ContainerInput.QUICK_MOVE
					: net.minecraft.world.inventory.ContainerInput.PICKUP);
				check(menu.getSlot(0).getItem().getCount() == (quick ? 1 : 0), "箱格預測錯誤");
				check(menu.getCarried().getCount() == (quick ? 0 : 2), "游標預測錯誤");
				mc.player.closeContainer();
			});
			int kept = quick ? 64 : 2;
			check(TestKit.waitFor(k, Confirm.BLOCK_USED.ticks(), () -> k.server.computeOnServer(s ->
				k.me(s).containerMenu == k.me(s).inventoryMenu && k.me(s).getInventory().countItem(Items.STONE) == kept)),
				"伺服器關箱後背包不符");
			k.onServer(s -> {
				var chest = (net.minecraft.world.level.block.entity.ChestBlockEntity) s.overworld().getBlockEntity(at);
				int left = chest.countItem(Items.STONE);
				System.out.println("[data] chest_balance quick=" + quick + " kept=" + kept + " left=" + left);
				check(left == (quick ? 1 : 0) && k.me(s).inventoryMenu.getCarried().isEmpty(), "關箱後箱內或游標不符");
			});
			check(TestKit.waitFor(k, Confirm.BLOCK_USED.ticks(), () -> k.ctx.computeOnClient(mc ->
				mc.player.containerMenu == mc.player.inventoryMenu && mc.player.containerMenu.getCarried().isEmpty()
					&& mc.player.getInventory().countItem(Items.STONE) == kept)), "客戶端關箱後未同步");
		}
	}

	/** 對照 CraftTaskFlowTest 的兩個既有輸入。確認產物與餘料，不把替身點擊 tick 當成規格。 */
	private void craftBalance(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		for (boolean table : new boolean[]{false, true}) {
			k.clearInventory();
			k.give("oak_planks", table ? 3 : 4);
			if (table) {
				k.setBlock(c.east(3), Blocks.CRAFTING_TABLE.defaultBlockState());
				k.give("stick", 2);
			}
			String item = table ? "wooden_pickaxe" : "stick";
			int wanted = table ? 1 : 8;
			var result = untilDone(k, k.ai.call(k.ctx, "craft", args("item", item, "count", wanted)), 30);
			check(result.contains("task_done: task=craft") && result.contains("made=" + wanted + "/" + wanted), result);
			k.onServer(s -> {
				var p = k.me(s);
				var inv = p.getInventory();
				int sticks = inv.countItem(Items.STICK);
				int picks = inv.countItem(Items.WOODEN_PICKAXE);
				System.out.println("[data] craft_balance table=" + table + " sticks=" + sticks + " picks=" + picks);
				check(inv.countItem(Items.OAK_PLANKS) == 0 && sticks == (table ? 0 : 8) && picks == (table ? 1 : 0), "材料與產物不符");
				check(p.inventoryMenu == p.containerMenu && p.containerMenu.getCarried().isEmpty(), "合成後仍占用畫面或游標");
			});
		}
	}

	/** 固定一隻沒有 AI 的羊。只驗拴繩歸屬及耗用，不驗羊自行跟隨。 */
	private void leadContact(TestKit k, BlockPos c) {
		k.clearInventory();
		k.cmd("tp @p " + TestKit.pos(c) + " 0 0");
		prepareHand(k, Items.LEAD, 1);
		int id = k.server.computeOnServer(s -> {
			var sheep = net.minecraft.world.entity.EntityTypes.SHEEP.create(s.overworld(), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
			sheep.setNoAi(true);
			sheep.setPos(c.getX() + 0.5, c.getY(), c.getZ() + 2.5);
			check(s.overworld().addFreshEntity(sheep), "生成羊失敗");
			return sheep.getId();
		});
		check(TestKit.waitFor(k, Confirm.MENU_OPENED.ticks(), () -> k.ctx.computeOnClient(mc -> mc.level.getEntity(id) != null)), "羊尚未載入");
		k.ctx.runOnClient(mc -> {
			var sheep = mc.level.getEntity(id);
			var hit = new net.minecraft.world.phys.EntityHitResult(sheep, sheep.getBoundingBox().getCenter());
			check(mc.gameMode.interact(mc.player, sheep, hit, net.minecraft.world.InteractionHand.MAIN_HAND).consumesAction(), "牽羊未送出");
		});
		check(TestKit.waitFor(k, Confirm.BLOCK_USED.ticks(), () -> k.server.computeOnServer(s ->
			s.overworld().getEntity(id) instanceof net.minecraft.world.entity.Leashable sheep && sheep.getLeashHolder() == k.me(s)
				&& k.me(s).getInventory().countItem(Items.LEAD) == 0)), "伺服器牽繩狀態或數量錯誤");
		check(TestKit.waitFor(k, Confirm.BLOCK_USED.ticks(), () -> k.ctx.computeOnClient(mc ->
			mc.level.getEntity(id) instanceof net.minecraft.world.entity.Leashable sheep && sheep.getLeashHolder() == mc.player
				&& mc.player.getInventory().countItem(Items.LEAD) == 0)), "客戶端牽繩未同步");
		System.out.println("[data] lead_contact holder=player leads=0");
	}

	/** 在空中收回，避開咬鉤與隨機掉落。 */
	private void rodContact(TestKit k, BlockPos c) {
		k.clearInventory();
		k.cmd("tp @p " + TestKit.pos(c) + " 0 -45");
		prepareHand(k, Items.FISHING_ROD, 1);
		k.ctx.waitTicks(5);
		for (boolean out : new boolean[]{true, false}) {
			k.ctx.runOnClient(mc -> check(mc.gameMode.useItem(mc.player, net.minecraft.world.InteractionHand.MAIN_HAND).consumesAction(), "釣竿操作被拒"));
			check(TestKit.waitFor(k, Confirm.BLOCK_USED.ticks(), () -> k.server.computeOnServer(s -> (k.me(s).fishing != null) == out)
				&& k.ctx.computeOnClient(mc -> (mc.player.fishing != null) == out)), "浮標狀態未同步 " + out);
			System.out.println("[data] rod_contact bobber=" + out);
		}
	}

	/** FakeClient 校準。只驗平地正面空手開門，不經導航、任務或取消。 */
	private void gatePrediction(TestKit k, BlockPos c) {
		BlockPos gate = c.south(2);
		var feet = net.minecraft.world.phys.Vec3.atBottomCenterOf(c);
		var closed = Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.FACING, Direction.SOUTH);
		var open = closed.setValue(FenceGateBlock.OPEN, true);
		k.clearInventory();
		k.cmd("tp @p " + TestKit.pos(c) + " 0 0");
		k.setBlock(gate, closed);
		int budget = Confirm.BLOCK_USED.ticks();
		check(TestKit.waitFor(k, budget, () -> k.ctx.computeOnClient(mc -> mc.player.position().equals(feet)
			&& mc.player.getDirection() == Direction.SOUTH && mc.player.getInventory().isEmpty()
			&& mc.level.getBlockState(c.below()).is(Blocks.STONE) && mc.level.getBlockState(gate).equals(closed))),
			"開門前客戶端場地與玩家未就緒");
		check(k.server.computeOnServer(s -> k.me(s).position().equals(feet) && k.me(s).getInventory().isEmpty()
			&& k.me(s).getDirection() == Direction.SOUTH && s.overworld().getBlockState(gate).equals(closed)), "開門前伺服器未就緒");

		// 同一客戶端回呼內讀預測，避免讀到已套用的伺服器更新。
		var pending = k.ctx.computeOnClient(mc -> {
			check(Moves.useOn(mc, gate, Direction.NORTH).consumesAction(), "空手開門被拒絕");
			var reply = k.agent().tracker.observeUse(mc.level, gate);
			check(mc.level.getBlockState(gate).equals(open) && !reply.isDone(), "未觀察到確認前的開門預測");
			return reply;
		});
		check(TestKit.waitFor(k, budget, pending::isDone), "未收到開門回覆");
		var ack = pending.join();
		boolean accepted = k.server.computeOnServer(s -> s.overworld().getBlockState(gate).equals(open));
		boolean confirmed = open.equals(ack.state());
		boolean settled = k.ctx.computeOnClient(mc -> mc.level.getBlockState(gate).equals(open));
		boolean unchanged = k.server.computeOnServer(s -> k.me(s).position().equals(feet) && k.me(s).getInventory().isEmpty())
			&& k.ctx.computeOnClient(mc -> mc.player.position().equals(feet) && mc.player.getInventory().isEmpty());
		System.out.println("[data] gate_prediction " + net.minecraft.SharedConstants.getCurrentVersion().name()
			+ " south=" + (gate.getZ() - c.getZ()) + " closed=true predicted=true pending=true server=" + accepted
			+ " reply=" + confirmed + " settled=" + settled + " stationaryEmpty=" + unchanged
			+ " ticks=" + (ack.receivedTick() - ack.sentTick()));
		check(accepted, "伺服器沒有開門");
		check(confirmed, "回覆不是開門狀態 " + ack);
		check(settled, "確認後客戶端不是開門狀態");
		check(unchanged, "位置或背包改變");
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
		BlockPos outside = base.offset(-2, 0, 3);
		k.setBlock(outside, Blocks.SNOW.defaultBlockState());
		var cleared = k.ai.call(k.ctx, "clear_area", McpTestClient.args(
			"block", "snow",
			"from", (bx - 2) + "," + by + "," + (bz + 2),
			"to", (bx - 1) + "," + by + "," + (bz + 2),
			"wait_sec", 30));
		check(cleared.ok() && cleared.text().contains("cleared=2") && cleared.text().contains("unreachable=0"),
			"clear_area 應該清掉兩格一層雪：" + cleared.text());
		k.onServer(s -> {
			var level = s.overworld();
			check(level.getBlockState(outside.north()).isAir() && level.getBlockState(outside.north().east()).isAir(),
				"伺服器上仍有指定薄雪");
			check(level.getBlockState(outside).equals(Blocks.SNOW.defaultBlockState()), "不應清掉界外同種薄雪");
		});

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
		// break_block 不撿掉落物：留在地上的那塊地獄岩滾進撿取範圍時，接著的 mine 撿到它就湊滿 2 塊、只挖 1 塊。這裡驗工具保護，先清掉
		k.cmd("kill @e[type=minecraft:item,x=" + rack0.getX() + ",y=" + rack0.getY() + ",z=" + rack0.getZ() + ",distance=..6]");
		check(k.waitUntil(20, mc -> mc.level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
			new net.minecraft.world.phys.AABB(rack0).inflate(6)).isEmpty()), "break_block 留下的掉落物應已清掉");
		String mineRack = untilDone(k, k.ai.call(k.ctx, "mine",
			args("block", "netherrack", "count", 2, "radius", 16)), 25);
		check(mineRack.contains("task_done: task=mine") && mineRack.contains("collected=") && mineRack.contains("mined=2 "),
			"預設 mine 地獄岩應成功：" + mineRack);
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

	/**
	 * make_path 從場地西邊開到東邊偏南 3 格(斜線)：沿路依序是 3 格高的天然石牆、2 格寬 1 格深的溝、一排岩漿、別人的磚牆、
	 * 2 格高的石頭高台。路由導航照時間挑：挖穿石牆或繞、踩台階下溝再上來、岩漿那一排鋪成 3 格寬(不留一格寬的窄橋)、
	 * 繞開磚牆、上下高台，別人的磚一塊都不動；開完再用 goto 從終點走回起點，回報沒有 placed、dug 就代表沿路只用走的到得了。
	 * 簡化：場地是平的石頭地面。
	 */
	private void makePathRoad(TestKit k, BlockPos c) {
		k.clearInventory();
		k.give("minecraft:iron_pickaxe", 1);
		k.give("minecraft:cobblestone", 64);
		BlockPos start = c.west(14);
		BlockPos goal = c.east(14).south(3);
		int y = c.getY();
		// 起點到目的地的直線：主軸 x，第 i 段的 z 偏 round(i × 3 / 28)
		java.util.function.IntUnaryOperator lineZ = x -> c.getZ() + Math.round((x - start.getX()) * 3 / 28f);
		// 由西往東：天然石牆(第 3 段，出發後頭兩段只開 1 格寬)、2 格寬的溝、一排岩漿、別人的磚牆(擋在直線上，要繞)、2 格高的石頭高台。
		// 磚牆放在前段：3 格寬的路繞過去後，每段最多偏回 1 格，要留夠段數回到目的地那一格。
		int stoneX = c.getX() - 11;
		int ditchX = c.getX() - 9;
		int lavaX = c.getX() - 6;
		k.cmd("fill " + stoneX + " " + y + " " + (c.getZ() - 6) + " " + stoneX + " " + (y + 2) + " " + (c.getZ() + 6) + " minecraft:stone");
		k.cmd("fill " + ditchX + " " + (y - 1) + " " + (c.getZ() - 6) + " " + (ditchX + 1) + " " + (y - 1) + " " + (c.getZ() + 6) + " minecraft:air");
		k.cmd("fill " + lavaX + " " + (y - 1) + " " + (c.getZ() - 6) + " " + lavaX + " " + (y - 1) + " " + (c.getZ() + 6) + " minecraft:lava");
		k.cmd("fill " + (c.getX() + 4) + " " + y + " " + (c.getZ() - 8) + " " + (c.getX() + 9) + " " + (y + 1) + " " + (c.getZ() + 8) + " minecraft:stone");
		int wallX = c.getX() - 2;
		int wallZ = lineZ.applyAsInt(wallX);
		k.cmd("fill " + wallX + " " + y + " " + (wallZ - 2) + " " + wallX + " " + (y + 3) + " " + (wallZ + 2) + " minecraft:bricks");
		k.cmd("tp @p " + start.getX() + " " + y + " " + start.getZ());
		k.ctx.waitTicks(10);

		String res = untilDone(k, k.ai.call(k.ctx, "make_path", args("x", goal.getX(), "z", goal.getZ(), "wait_sec", 1)), 240);
		check(res.contains("task_done: task=make_path") && res.contains("arrived=true"), "make_path 應開到目的地：" + res);
		k.ctx.waitTicks(5);
		String wrong = k.server.computeOnServer(s -> {
			ServerLevel lvl = s.overworld();
			for (BlockPos p : BlockPos.betweenClosed(wallX, y, wallZ - 2, wallX, y + 3, wallZ + 2)) {
				if (!lvl.getBlockState(p).is(Blocks.BRICKS)) return "別人的磚被動了：" + p.toShortString();
			}
			// 岩漿那一排被蓋掉的格子連成一段段：每段至少 3 格寬，或貼著那一排的端點(端點外是石頭地面)
			int run = 0;
			for (int z = c.getZ() - 6; z <= c.getZ() + 7; z++) {
				boolean covered = z <= c.getZ() + 6 && lvl.getFluidState(new BlockPos(lavaX, y - 1, z)).isEmpty();
				if (covered) {
					run++;
					continue;
				}
				boolean atEnd = z - run == c.getZ() - 6 || z == c.getZ() + 7;
				if (run > 0 && run < 3 && !atEnd) return "岩漿上鋪成 " + run + " 格寬：到 " + lavaX + "," + (y - 1) + "," + (z - 1);
				run = 0;
			}
			return "";
		});
		check(wrong.isEmpty(), wrong + "；回傳=" + res);
		String back = untilDone(k, k.ai.call(k.ctx, "goto", args("x", start.getX(), "y", y, "z", start.getZ(), "wait_sec", 1)), 120);
		check(back.contains("task_done: task=goto") && !back.contains("placed=") && !back.contains("dug="), "沿路應只用走的走得回起點：" + back);

		// 第二段：從 5 格高的天然石頭高台上出發，開到 28 格外的地面。路要在高台裡往下切出台階貼著地面走，不在半空搭橋
		int rowZ = c.getZ() - 14;
		k.cmd("fill " + (c.getX() - 17) + " " + y + " " + (rowZ - 3) + " " + (c.getX() - 6) + " " + (y + 4) + " " + (rowZ + 3) + " minecraft:stone");
		k.give("minecraft:cobblestone", 64);
		k.cmd("tp @p " + (c.getX() - 14) + " " + (y + 5) + " " + rowZ);
		k.ctx.waitTicks(10);
		McpTestClient.Result started = k.ai.call(k.ctx, "make_path", args("x", c.getX() + 14, "z", rowZ, "wait_sec", 0));
		List<Stood> walked = feetWhileBusy(k, 20 * 240);
		String down = untilDone(k, started, 30);
		check(down.contains("task_done: task=make_path") && down.contains("arrived=true"), "從高台下到地面應開到目的地：" + down);
		k.ctx.waitTicks(5);
		// 站上去的那一刻腳下是實心方塊(之後往下挖一格是正常的開路，所以不看結束時的地形)
		String offGround = walked.stream().filter(f -> !f.solidBelow()).findFirst()
			.map(f -> "人站過的格子底下不是實心：" + f.pos().toShortString() + " " + f.seen()).orElse(walked.size() < 20 ? "記到的站位太少：" + walked : "");
		check(offGround.isEmpty(), offGround + "；回傳=" + down);
		String floating = k.server.computeOnServer(s -> {
			ServerLevel lvl = s.overworld();
			// 高台是石頭，路放下的是圓石：圓石底下一路到地面都不能有空格(沒有懸空的橋)。
			// 在高台裡往下切的台階頭上留著高台的頂層石頭，那是天花板不是路面
			for (int x = c.getX() - 13; x <= c.getX() + 14; x++) {
				for (int yy = y + 6; yy >= y; yy--) {
					if (!lvl.getBlockState(new BlockPos(x, yy, rowZ)).is(Blocks.COBBLESTONE)) continue;
					for (int under = yy - 1; under >= y - 1; under--) {
						BlockPos p = new BlockPos(x, under, rowZ);
						if (lvl.getBlockState(p).isAir()) return "路面底下懸空：" + p.toShortString();
					}
				}
			}
			BlockPos goalFeet = new BlockPos(c.getX() + 14, y, rowZ);
			return lvl.getBlockState(goalFeet.below()).isAir() ? "目的地懸空：" + goalFeet.toShortString() : "";
		});
		check(floating.isEmpty(), floating + "；回傳=" + down);
	}


	/**
	 * 起點是 3×3 的石頭小島，外面一圈 5 格寬的岩漿(地面那一層；底下兩層泥土再下去是基岩，從岩漿底下挖隧道頭頂會貼著岩漿，
	 * 導航不挖)，目的地在圈外：鋪路是唯一的走法。岩漿上的路段要是 3 格寬(那一排被蓋掉的格子連成至少 3 格)，
	 * 人沒受傷；開完用 goto 走回起點，回報沒有 placed、dug 就代表願意走這條鋪出來的路。
	 */
	private void makePathLavaRing(TestKit k, BlockPos c) {
		k.clearInventory();
		k.give("minecraft:iron_pickaxe", 1);
		k.give("minecraft:cobblestone", 64);
		int y = c.getY();
		int inner = 2;
		int outer = 6;
		k.cmd("fill " + (c.getX() - outer) + " " + (y - 1) + " " + (c.getZ() - outer) + " " + (c.getX() + outer) + " " + (y - 1) + " "
			+ (c.getZ() + outer) + " minecraft:lava");
		k.cmd("fill " + (c.getX() - inner + 1) + " " + (y - 1) + " " + (c.getZ() - inner + 1) + " " + (c.getX() + inner - 1) + " " + (y - 1)
			+ " " + (c.getZ() + inner - 1) + " minecraft:stone");
		k.cmd("tp @p " + c.getX() + " " + y + " " + c.getZ());
		k.ctx.waitTicks(10);
		int[] before = k.server.computeOnServer(s -> hurtAndDeaths(k.me(s)));
		BlockPos goal = c.east(12);
		String res = untilDone(k, k.ai.call(k.ctx, "make_path", args("x", goal.getX(), "z", goal.getZ(), "wait_sec", 1)), 240);
		check(res.contains("task_done: task=make_path") && res.contains("arrived=true"), "make_path 應從岩漿圈裡開出來：" + res);
		k.ctx.waitTicks(5);
		String narrow = k.server.computeOnServer(s -> {
			ServerLevel lvl = s.overworld();
			int coveredCells = 0;
			// 圈上每一欄(東西向)與每一列(南北向)：被蓋掉的格子連成的每一段，至少 3 格或貼著圈的邊(圈外是石頭)
			for (int line = -outer; line <= outer; line++) {
				for (boolean alongZ : new boolean[]{true, false}) {
					int run = 0;
					for (int i = -outer; i <= outer + 1; i++) {
						int dx = alongZ ? line : i;
						int dz = alongZ ? i : line;
						boolean ring = i <= outer && (Math.abs(dx) >= inner || Math.abs(dz) >= inner);
						BlockPos p = new BlockPos(c.getX() + dx, y - 1, c.getZ() + dz);
						if (ring && lvl.getFluidState(p).isEmpty()) {
							run++;
							if (alongZ) coveredCells++;
							continue;
						}
						boolean atEdge = i - run == -outer || !ring;
						if (run > 0 && run < 3 && !atEdge) return "岩漿上鋪成 " + run + " 格寬，到 " + p.toShortString();
						run = 0;
					}
				}
			}
			return coveredCells < 3 * (outer - inner + 1) ? "鋪過岩漿的格子太少：" + coveredCells : "";
		});
		check(narrow.isEmpty(), narrow + "；回傳=" + res);
		String back = untilDone(k, k.ai.call(k.ctx, "goto", args("x", c.getX(), "y", y, "z", c.getZ(), "wait_sec", 1)), 120);
		check(back.contains("task_done: task=goto") && !back.contains("placed=") && !back.contains("dug="), "回程應只用走的走回小島：" + back);
		int[] after = k.server.computeOnServer(s -> hurtAndDeaths(k.me(s)));
		check(after[0] == before[0] && after[1] == before[1], "不應受傷：受到 " + (after[0] - before[0]) / 10.0 + " 點傷害");
	}

	/**
	 * 兩座 {@link #GAP_PLATFORM_HEIGHT} 格高的石頭平台，中間隔著 5 格寬的缺口(底下是場地的地面)：從西邊平台開到東邊平台，
	 * 橋和兩岸一樣高、3 格寬；開完用 goto 走回起點，回報沒有 placed、dug 就代表願意走這座高橋。
	 */
	/**
	 * 缺口兩邊平台的高度(設計取捨：低一兩格走兩側落差仍超過 {@code NavCosts.DEFAULT_MAX_FALL} = 3，一樣要 3 格寬還多上下，
	 * 低三格才安全卻要先挖三階下去再挖三階上來，所以照規則該和兩岸一樣高。4 格高時低一格兩側剛好 3 格、1 格寬就安全，
	 * 照規則會低一格走，那是允許的結果，記在離線案例 {@code MakePathTaskFlowTest.aShallowGapIsCrossedOneLowerAndOneWide})。
	 */
	private static final int GAP_PLATFORM_HEIGHT = 6;

	private void makePathPlatformGap(TestKit k, BlockPos c) {
		k.clearInventory();
		k.give("minecraft:iron_pickaxe", 1);
		k.give("minecraft:cobblestone", 64);
		int y = c.getY();
		int top = y + GAP_PLATFORM_HEIGHT;
		k.cmd("fill " + (c.getX() - 14) + " " + y + " " + (c.getZ() - 3) + " " + (c.getX() - 3) + " " + (top - 1) + " " + (c.getZ() + 3) + " minecraft:stone");
		k.cmd("fill " + (c.getX() + 3) + " " + y + " " + (c.getZ() - 3) + " " + (c.getX() + 14) + " " + (top - 1) + " " + (c.getZ() + 3) + " minecraft:stone");
		BlockPos start = new BlockPos(c.getX() - 10, top, c.getZ());
		k.cmd("tp @p " + start.getX() + " " + top + " " + start.getZ());
		k.ctx.waitTicks(10);
		BlockPos goal = new BlockPos(c.getX() + 10, top, c.getZ());
		String res = untilDone(k, k.ai.call(k.ctx, "make_path", args("x", goal.getX(), "y", top, "z", goal.getZ(), "wait_sec", 1)), 240);
		check(res.contains("task_done: task=make_path") && res.contains("arrived=true"), "make_path 應搭橋到對面平台：" + res);
		check(count(res, "placed") >= 15, "缺口 5 格應搭 3 格寬的橋過去：" + res);
		k.ctx.waitTicks(5);
		String gap = k.server.computeOnServer(s -> {
			ServerLevel lvl = s.overworld();
			for (int x = c.getX() - 2; x <= c.getX() + 2; x++) {
				for (int dz = -1; dz <= 1; dz++) {
					if (lvl.getBlockState(new BlockPos(x, top - 1, c.getZ() + dz)).isAir()) return "缺口 x=" + x + " z=" + dz + " 沒有和兩岸一樣高、3 格寬的橋面";
				}
			}
			return "";
		});
		check(gap.isEmpty(), gap + "；回傳=" + res);
		String back = untilDone(k, k.ai.call(k.ctx, "goto", args("x", start.getX(), "y", top, "z", start.getZ(), "wait_sec", 1)), 120);
		check(back.contains("task_done: task=goto") && !back.contains("placed=") && !back.contains("dug="), "回程應只用走的走過橋：" + back);
	}

	/** 人站在一格的中間：離格心不到這麼多格(設計取捨：碰撞箱半寬 0.3，這樣碰撞箱離格子邊緣至少 0.05 格，不會踩在隔壁格的邊上)。 */
	private static final double CENTERED = 0.15;

	/** 人站過的一格、腳下是不是實心方塊，與當時的位置和原版算出的支撐方塊(失敗時看)。 */
	record Stood(BlockPos pos, boolean solidBelow, String seen) {
	}

	/**
	 * 任務做完之前，記下人站過的每一格(連續相同的只記一次)：站在地上、在一格的中間，原版移動時算出的支撐方塊是腳下那一格，
	 * 就算站在實心方塊上。支撐方塊不是腳下那一格的讀數，要連續兩個 tick 在同一格都這樣才記成「底下不是實心」：只看一個 tick 會誤報，
	 * 跨台階、挖下一格的途中，人的中心已經過到下一欄、腳還踩在上一格的邊上(衝刺時人在一格中間通常只停一個 tick，所以站得住的讀數一個 tick 就記)。
	 */
	static List<Stood> feetWhileBusy(TestKit k, int maxTicks) {
		List<Stood> feet = new java.util.ArrayList<>();
		Stood previous = null;
		for (int t = 0; t < maxTicks; t++) {
			Stood now = k.ctx.computeOnClient(mc -> {
				var p = mc.player.position();
				boolean centered = Math.abs(p.x - Math.floor(p.x) - 0.5) < CENTERED && Math.abs(p.z - Math.floor(p.z) - 0.5) < CENTERED;
				if (!mc.player.onGround() || !centered) return null;
				BlockPos at = k.agent().nav.feet().immutable();
				BlockPos support = mc.player.mainSupportingBlockPos.orElse(null);
				return new Stood(at, at.below().equals(support), String.format(java.util.Locale.ROOT, "pos=%.2f,%.2f,%.2f support=%s", p.x, p.y, p.z,
					support == null ? "none" : support.toShortString()));
			});
			boolean fresh = now != null && (feet.isEmpty() || !feet.getLast().pos().equals(now.pos()));
			if (fresh && now.solidBelow()) {
				feet.add(now);
			} else if (fresh && previous != null && !previous.solidBelow() && previous.pos().equals(now.pos())) {
				feet.add(new Stood(now.pos(), false, previous.seen() + " / " + now.seen()));
			}
			previous = now;
			if (!k.ctx.computeOnClient(mc -> k.agent().tasks.hasActiveTask())) break;
			k.ctx.waitTick();
		}
		return feet;
	}

	/**
	 * 地獄開路情境的起點與終點(腳站的那一格)，由 {@code nether_path_scan} 在種子 1 的地獄裡挑出(設計取捨：一條直線上同時有
	 * 要挖穿的山壁、一次跨不過去的寬岩漿與高低差，長度在 60–100 格)。往東 97 格，掃描的剖面
	 * (符號見 {@link #netherPathScan})：
	 * <pre>
	 * ..\../..\.......\.#.\..v\.\\.\.v...LLLLLLLLL.....##########################LLLLLLLLLLLLLLLLLLLL..
	 * </pre>
	 * 前 33 格從 y=44 一路下到岩漿海的高度(y=32，中間兩處 3 格的落差)，接著 9 格岩漿、5 格岸、26 格貼著岩漿海的岩壁、
	 * 20 格岩漿，終點在對岸的 2 格岸上。基準的地獄開路案例({@code bin/baseline/gen.py})用同一條線。
	 */
	private static final BlockPos NETHER_FROM = new BlockPos(1020, 44, -1500);
	private static final BlockPos NETHER_TO = new BlockPos(1117, 32, -1500);
	/** 這條線至少要挖放幾格(設計取捨：直線上 26 格岩壁與兩段岩漿，直著開光岩壁就要挖幾十格；只靠走則是繞 124 格、一格不動)。 */
	private static final int NETHER_MIN_WORK = 30;
	/**
	 * 開出來的路最長幾格(設計取捨：直線 97 格，只靠走繞 124 格；離線重放 {@code NetherRoadReplayTest} 走 97 欄，
	 * 遊戲裡的長度另外算進挖台階上下時站過的格子，實測 112；取 120，超過就是沒偏好直線)。
	 */
	private static final int NETHER_MAX_LENGTH = 120;
	/** 開路最多等 20 分鐘(設計取捨)：100 段每段挖放幾格約幾秒，留幾倍餘裕；超過就算開不通。 */
	private static final int NETHER_MAKE_SECONDS = 20 * 60;
	/** goto 單趟最多等 2 分鐘(設計取捨)：走路約每秒 4 格，100 格約半分鐘，留四倍給繞彎與上下台階。 */
	private static final int NETHER_WALK_SECONDS = 120;

	/**
	 * make_path 在真實的地獄地形開路(種子 1 的地獄，和實玩基準的地獄開路案例同一條線)：起點到終點的直線上有要挖穿的山壁、
	 * 要跨過的岩漿、要上下的高低差。身上帶鑽石鎬、鐵鏟、鐵斧、128 個圓石、火把、麵包、兩瓶抗火藥水，穿鐵甲。
	 * 只靠走要沿現成地形繞 124 格；路要走很多趟，開路應接近直線、真的動工。
	 * 開完用 goto 走回起點、再走到終點：兩趟都到得了，回報沒有 placed、dug(goto 只在真的放了或挖了才報)，就代表路只用走的過得去；
	 * 最後照續做與反方向的用法再呼叫一次 make_path 回起點：from 是去程的目的地、目標是去程的起點(同一條線)，開好的路就在那裡，
	 * 不挖也不放。整段沒死、沒受傷(岩漿、火、岩漿塊與摔落都會扣血)。
	 * 簡化：難度和平、不生怪；起點用 tp 進地獄，不是走傳送門。
	 */
	private void makePathNether(TestKit k, BlockPos c) {
		giveNetherKit(k);
		k.cmd("execute in minecraft:the_nether run tp @p " + TestKit.pos(NETHER_FROM));
		check(k.waitUntil(400, mc -> mc.level.dimension().equals(net.minecraft.world.level.Level.NETHER) && mc.level.isLoaded(NETHER_FROM.east(16))),
			"應抵達地獄起點");
		k.ctx.waitTicks(40);
		int[] before = k.server.computeOnServer(s -> hurtAndDeaths(k.me(s)));
		int mark = TestKit.mark(k);
		try {
			long t0 = System.nanoTime();
			var start = k.ai.call(k.ctx, "make_path", args("x", NETHER_TO.getX(), "y", NETHER_TO.getY(), "z", NETHER_TO.getZ(),
				"wait_sec", 0));
			var records = new java.util.ArrayList<String>();
			var pending = new java.util.HashMap<BlockPos, BlockState>();
			var confirmed = new java.util.HashSet<BlockPos>();
			var placed = new java.util.HashSet<BlockPos>();
			k.ctx.runOnClient(mc -> {
				check(k.agent().tasks.hasActiveTask(), "開路任務應已啟動");
				var events = k.agent().tasks.events();
				events.whenSelfPlaced((pos, _) -> placed.add(pos.immutable()));
				events.whenSelfBroke((pos, state) -> {
					var stack = mc.player.getMainHandItem();
					String held = stack.isEmpty() ? "hand" : Inv.id(stack);
					String pair = blockagent.game.world.RuleGuard.shortId(state) + " " + held;
					records.add(pair);
					// 拆掉本趟剛鋪的方塊也要驗工具，但 dug 只計原有地形。
					if (!placed.contains(pos)) pending.put(pos.immutable(), state);
					else System.out.println("[nether-dig] removed own placement=" + pos);
					System.out.println("[nether-dig] tick=" + k.agent().tick() + " pos=" + pos.toShortString() + " " + pair);
				});
				events.whenServerBlock((_, pos, state) -> {
					BlockState was = pending.remove(pos);
					if (was == null) return;
					if (!state.is(was.getBlock())) confirmed.add(pos.immutable());
					else System.out.println("[nether-dig] unchanged=" + pos);
				});
			});
			String made = untilDone(k, start, NETHER_MAKE_SECONDS);
			long t1 = System.nanoTime();
			System.out.println("[nether] make_path " + (t1 - t0) / 1_000_000_000 + " s：" + made.replace('\n', ' '));
			String digs = digReport(records);
			System.out.println("[nether] 每次挖的方塊、手持物：" + digs);
			System.out.println("[nether] " + searchReport(TestKit.since(k, mark)));
			check(made.contains("task_done: task=make_path") && made.contains("arrived=true"), "make_path 應開到終點：" + made);
			System.out.println("[nether-dig] attempts=" + records.size() + " confirmed=" + confirmed.size() + " pending=" + pending.keySet());
			check(!confirmed.isEmpty() && confirmed.size() == count(made, "dug"), "伺服器確認與回報不符 " + confirmed.size() + " " + made);
			check(!digs.contains("工具不對"), "整趟都應拿對的工具挖：" + digs);
			// 只靠走要繞 124 格；路要走很多趟，直著開(鑿山壁、鋪過岩漿)比較划算
			check(count(made, "dug") + count(made, "placed") >= NETHER_MIN_WORK, "這條線應真的動工：" + made);
			check(count(made, "length") <= NETHER_MAX_LENGTH, "應接近直線：" + made);
			for (BlockPos goal : List.of(NETHER_FROM, NETHER_TO)) {
				long w0 = System.nanoTime();
				String walked = untilDone(k, k.ai.call(k.ctx, "goto", args("x", goal.getX(), "y", goal.getY(), "z", goal.getZ(), "wait_sec", 1)),
					NETHER_WALK_SECONDS);
				System.out.println("[nether] goto " + goal.toShortString() + " " + (System.nanoTime() - w0) / 1_000_000_000 + " s：" + walked.replace('\n', ' '));
				check(walked.contains("task_done: task=goto") && !walked.contains("placed=") && !walked.contains("dug="),
					"沿路應只用走的到得了 " + goal.toShortString() + "：" + walked);
			}
			// 反方向再開一次：from 與目標對調(去程回報的 from 與 to)，和去程是同一條線，剛開好的路整段照走，不挖不放
			String again = untilDone(k, k.ai.call(k.ctx, "make_path", args("from", blockagent.game.Fmt.pos(NETHER_TO),
				"x", NETHER_FROM.getX(), "y", NETHER_FROM.getY(), "z", NETHER_FROM.getZ(), "wait_sec", 1)), NETHER_MAKE_SECONDS);
			System.out.println("[nether] make_path 回起點 dug=" + count(again, "dug") + " placed=" + count(again, "placed") + "：" + again.replace('\n', ' '));
			check(again.contains("task_done: task=make_path") && again.contains("arrived=true"), "應開得回起點：" + again);
			check(count(again, "dug") == 0 && count(again, "placed") == 0, "沿同一條線開回起點不應再挖放：" + again);
			check(count(again, "torches_placed") == 0, "沿同一條已照亮的路開回起點不應再插火把：" + again);
			int[] after = k.server.computeOnServer(s -> hurtAndDeaths(k.me(s)));
			check(after[1] == before[1], "不應死亡：" + (after[1] - before[1]) + " 次");
			// 和平難度沒有怪會打人：受到的傷害只會來自岩漿、火、岩漿塊與摔落
			check(after[0] == before[0], "不應受傷(岩漿、火、岩漿塊、摔落)：受到 " + (after[0] - before[0]) / 10.0 + " 點傷害");
			String log = TestKit.since(k, mark);
			check(!log.contains("\"lava_avoid_start\"") && !log.contains("\"on_fire_start\""), "不應觸發躲岩漿或著火的反射");
		} finally {
			k.ai.call(k.ctx, "stop");
			k.cmd("execute in minecraft:overworld run tp @p " + TestKit.pos(c));
			k.waitUntil(400, mc -> mc.level.dimension().equals(net.minecraft.world.level.Level.OVERWORLD));
		}
	}

	/** 任務回報裡 {@code key=數字} 的數字(task_done 那一行的；沒有就是 0)。 */
	private static int count(String result, String key) {
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("task_done: task=\\w+[^\\n]*? " + key + "=(\\d+)").matcher(result);
		return m.find() ? Integer.parseInt(m.group(1)) : 0;
	}

	/**
	 * 開路途中導航每次搜尋展開了幾個節點(nav_search 紀錄)：次數、平均、最多、幾次把預算用完；開路排路在遊戲主執行緒上花的毫秒數(plan_ms)：
	 * 合計與最多；
	 * 以及鋪岩漿的步數與放下的方塊數(nav_step 紀錄的 PAVE)。
	 */
	private static String searchReport(String log) {
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"nav_search\"[^}]*?expanded=(\\d+) budget=(\\d+)").matcher(log);
		int searches = 0, exhausted = 0, max = 0;
		long total = 0;
		while (m.find()) {
			int expanded = Integer.parseInt(m.group(1));
			searches++;
			total += expanded;
			max = Math.max(max, expanded);
			// 直線排路不使用展開額度，budget=0 不能算耗盡。
			int budget = Integer.parseInt(m.group(2));
			if (budget > 0 && expanded >= budget) exhausted++;
		}
		java.util.regex.Matcher plan = java.util.regex.Pattern.compile("\"nav_search\"[^}]*? plan_ms=(\\d+)").matcher(log);
		long planTotal = 0, planMax = 0;
		while (plan.find()) {
			long ms = Long.parseLong(plan.group(1));
			planTotal += ms;
			planMax = Math.max(planMax, ms);
		}
		java.util.regex.Matcher pave = java.util.regex.Pattern.compile("\"nav_step\"[^}]*?kind=PAVE cells=\\\\\"([^\\\\\"]*)").matcher(log);
		int paveSteps = 0, pavePlaced = 0;
		while (pave.find()) {
			paveSteps++;
			pavePlaced += pave.group(1).split("place@", -1).length - 1;
		}
		return "搜尋 " + searches + " 次，展開節點平均 " + (searches == 0 ? 0 : total / searches) + "、最多 " + max + "，用完預算 " + exhausted
			+ " 次；排路共 " + planTotal + " ms、最久一次 " + planMax + " ms；鋪岩漿 " + paveSteps + " 步、放 " + pavePlaced + " 格";
	}

	/** 玩家真的要去地獄開路時會帶的東西(和基準的地獄開路案例一樣)：藥水放在背包裡不預先喝。 */
	static void giveNetherKit(TestKit k) {
		k.clearInventory();
		for (String tool : NETHER_TOOLS) k.give("minecraft:" + tool, 1);
		k.give("minecraft:cobblestone", 128);
		k.give("minecraft:torch", 64);
		k.give("minecraft:bread", 16);
		k.give("potion[potion_contents={potion:\"minecraft:fire_resistance\"}]", 2);
		k.onServer(s -> {
			var me = k.me(s);
			me.setItemSlot(net.minecraft.world.entity.EquipmentSlot.HEAD, new ItemStack(Items.IRON_HELMET));
			me.setItemSlot(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE));
			me.setItemSlot(net.minecraft.world.entity.EquipmentSlot.LEGS, new ItemStack(Items.IRON_LEGGINGS));
			me.setItemSlot(net.minecraft.world.entity.EquipmentSlot.FEET, new ItemStack(Items.IRON_BOOTS));
		});
	}

	/**
	 * 存給離線重放的地獄開路地形(只在點名時跑)：起點到終點那條線往外，東西各多 30 格、南北各 45 格，高度 y=16 到 100
	 * (岩漿海 y=31 以下幾格到沿線最高的山頂以上；設計取捨：繞路與翻山的範圍都在裡面)。照 make_path 的規則與 {@link #giveNetherKit}
	 * 的工具擷取，寫到 {@code build/nether-road}，確認後整個資料夾複製到 {@code src/test/resources/blockagent/nav/nether-road/}
	 * (離線重放在 {@code NetherRoadReplayTest})。規則只在任務進行中才有，所以先開始開路、拿到規則就停下。
	 */
	private void netherTerrainCapture(TestKit k) throws Exception {
		giveNetherKit(k);
		k.cmd("execute in minecraft:the_nether run tp @p " + TestKit.pos(NETHER_FROM));
		check(k.waitUntil(400, mc -> mc.level.dimension().equals(net.minecraft.world.level.Level.NETHER) && mc.level.isLoaded(NETHER_FROM.east(16))),
			"應抵達地獄起點");
		k.ctx.waitTicks(40);
		var go = k.ai.call(k.ctx, "make_path", args("x", NETHER_TO.getX(), "y", NETHER_TO.getY(), "z", NETHER_TO.getZ(), "wait_sec", 0));
		check(go.ok(), "擷取地形前要先開始開路：" + go.text());
		k.ctx.waitTicks(2);
		blockagent.game.nav.PathPolicy policy = k.ctx.computeOnClient(mc -> ((blockagent.game.nav.OwnNav) k.agent().nav).policy());
		k.ai.call(k.ctx, "stop");
		k.ctx.waitTicks(5);
		check(policy != null && policy.rules().builds(), "擷取地形時開路應該還在進行(才有開路規則)：" + policy);
		blockagent.testkit.nav.TerrainCapture.capture(k, policy, net.minecraft.world.level.Level.NETHER,
			NETHER_FROM.getX() - 30, 16, NETHER_FROM.getZ() - 45, NETHER_TO.getX() - NETHER_FROM.getX() + 61, 85, 91,
			(level, x, z) -> new BlockPos(x, NETHER_ROOF_TOP, z), blockagent.testkit.session.SmokeGameTest.projectRoot().resolve("build/nether-road"));
		k.cmd("execute in minecraft:overworld run tp @p 0 -60 0");
		k.waitUntil(400, mc -> mc.level.dimension().equals(net.minecraft.world.level.Level.OVERWORLD));
	}

	/** 擷取地獄地形時人站的高度：地獄頂層基岩(y=123–127)的上面，不會卡在石頭裡、也不會往下摔。 */
	private static final int NETHER_ROOF_TOP = 128;

	/** 地獄情境帶的工具。 */
	private static final List<String> NETHER_TOOLS = List.of("diamond_pickaxe", "iron_shovel", "iron_axe");

	/** 核對每次預測破壞的手持物，含伺服器未確認的嘗試。 */
	private static String digReport(List<String> records) {
		java.util.Map<String, Integer> stats = new java.util.TreeMap<>();
		for (String pair : records) stats.merge(pair, 1, Integer::sum);
		StringBuilder out = new StringBuilder();
		for (var e : stats.entrySet()) {
			String[] bh = e.getKey().split(" ");
			out.append("\n  ").append(bh[0]).append(" 用 ").append(bh[1]).append("：").append(e.getValue()).append(" 次");
			if (!rightTool(bh[0], bh[1])) out.append("　工具不對");
		}
		return out.toString();
	}

	private static boolean rightTool(String block, String held) {
		var state = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(net.minecraft.resources.Identifier.withDefaultNamespace(block))
			.defaultBlockState();
		float best = 1;
		for (String t : NETHER_TOOLS) best = Math.max(best, speed(t, state));
		return best <= 1 || speed(held, state) >= best;
	}

	private static float speed(String item, net.minecraft.world.level.block.state.BlockState state) {
		if (item.equals("hand")) return 1;
		return new ItemStack(net.minecraft.core.registries.BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.withDefaultNamespace(item)))
			.getDestroySpeed(state);
	}

	/** 原版統計：受到的傷害(單位是 0.1 點)與死亡次數。 */
	static int[] hurtAndDeaths(net.minecraft.server.level.ServerPlayer p) {
		var stats = p.getStats();
		return new int[]{stats.getValue(net.minecraft.stats.Stats.CUSTOM.get(net.minecraft.stats.Stats.DAMAGE_TAKEN)),
			stats.getValue(net.minecraft.stats.Stats.CUSTOM.get(net.minecraft.stats.Stats.DEATHS))};
	}

	/** 掃描的候選起點：地獄裡 x、z 各取這幾個值的格點(離原點 500 格以上，避開別的地獄情境動過的地方)。設計取捨。 */
	private static final int[] SCAN_CENTERS = {-1500, -1000, -500, 500, 1000, 1500};
	/** 候選線的終點離起點 60–100 格(設計取捨：題目要的長度)，挑這段裡最遠一個站得住的欄。 */
	private static final int SCAN_MIN = 60;
	private static final int SCAN_LENGTH = 100;

	/**
	 * 只在點名時跑：在種子 1 的地獄裡，從 {@link #SCAN_CENTERS} 的每個格點、每個站得住的地面，往東與往南各走 {@link #SCAN_LENGTH} 格
	 * (終點是 {@link #SCAN_MIN} 格以後最遠一個站得住的欄)，
	 * 用簡化的走法(同高優先，上下一格，擋住就當挖穿，底下是岩漿就當鋪在岩漿面上)印出每一欄的地形符號與高度，給人挑地獄開路情境的線。
	 * 符號：{@code .} 平走、{@code /} 上一格、{@code \} 下一格、{@code #} 要挖穿、{@code L} 岩漿面、{@code v} 往下超過一格、{@code ~} 懸空。
	 * 每條線另外照只用走的(上一格、往下最多 3 格、不進岩漿)在線的周圍找起點到終點的路：{@code walk=no} 是只靠走到不了、
	 * {@code walk=yes} 是走得到、{@code walk=?} 是範圍內沒找完。走不到的排前面，同一類照分數排。
	 */
	private void netherPathScan(TestKit k) {
		java.util.List<String> lines = new java.util.ArrayList<>();
		for (int cx : SCAN_CENTERS) {
			for (int cz : SCAN_CENTERS) {
				lines.addAll(k.server.computeOnServer(s -> scanFrom(s.getLevel(net.minecraft.world.level.Level.NETHER), cx, cz)));
			}
		}
		lines.sort(java.util.Comparator.comparing((String line) -> !line.contains("walk=no")).thenComparing(java.util.Comparator.reverseOrder()));
		for (String line : lines) System.out.println(line);
	}

	/** 只用走的找路時，起訖兩點連線外圍多找幾格(設計取捨：繞路通常在 30 格內，再遠就不算現成的路)。 */
	private static final int WALK_MARGIN = 32;
	/** 只用走的找路最多看幾個站位(設計取捨：範圍約 160×64×80 格，站得住的格子只佔一小部分)。 */
	private static final int WALK_MAX_CELLS = 200_000;
	/** 只用走的往下最多掉幾格(同導航預設的安全摔落 {@code NavCosts.DEFAULT_MAX_FALL})。 */
	private static final int WALK_MAX_DROP = 3;

	/** 只用走的從 {@code from} 到不到得了 {@code to}(腳站的格子)：回 yes、no，範圍內沒找完回 ?。 */
	private static String walkReach(ServerLevel l, BlockPos from, BlockPos to) {
		int x0 = Math.min(from.getX(), to.getX()) - WALK_MARGIN, x1 = Math.max(from.getX(), to.getX()) + WALK_MARGIN;
		int z0 = Math.min(from.getZ(), to.getZ()) - WALK_MARGIN, z1 = Math.max(from.getZ(), to.getZ()) + WALK_MARGIN;
		java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>();
		java.util.Set<Long> seen = new java.util.HashSet<>();
		queue.add(from);
		seen.add(from.asLong());
		while (!queue.isEmpty()) {
			if (seen.size() > WALK_MAX_CELLS) return "?";
			BlockPos p = queue.poll();
			if (p.equals(to)) return "yes";
			for (Direction d : Direction.Plane.HORIZONTAL) {
				int x = p.getX() + d.getStepX(), z = p.getZ() + d.getStepZ();
				if (x < x0 || x > x1 || z < z0 || z > z1) continue;
				BlockPos next = null;
				if (standable(l, x, p.getY(), z)) next = new BlockPos(x, p.getY(), z);
				else if (clear(l, p.getX(), p.getY() + 2, p.getZ()) && standable(l, x, p.getY() + 1, z)) next = new BlockPos(x, p.getY() + 1, z);
				else if (clear(l, x, p.getY(), z) && clear(l, x, p.getY() + 1, z)) {
					for (int dy = 1; dy <= WALK_MAX_DROP && next == null; dy++) {
						if (!clear(l, x, p.getY() - dy, z)) break;
						if (standable(l, x, p.getY() - dy, z)) next = new BlockPos(x, p.getY() - dy, z);
					}
				}
				if (next != null && seen.add(next.asLong())) queue.add(next);
			}
		}
		return "no";
	}

	private static java.util.List<String> scanFrom(ServerLevel nether, int cx, int cz) {
		java.util.List<String> out = new java.util.ArrayList<>();
		for (int y = 33; y <= 110; y++) {
			if (!standable(nether, cx, y, cz)) continue;
			for (int[] d : new int[][]{{1, 0}, {0, 1}}) {
				StringBuilder marks = new StringBuilder();
				StringBuilder heights = new StringBuilder();
				int h = y;
				int prevH = y;
				int walls = 0;
				int lava = 0;
				int gaps = 0;
				int climb = 0;
				int end = 0;
				int[] stats = new int[4];
				for (int i = 1; i <= SCAN_LENGTH; i++) {
					int x = cx + d[0] * i;
					int z = cz + d[1] * i;
					char m;
					if (standable(nether, x, h, z)) {
						m = '.';
					} else if (standable(nether, x, h + 1, z) && clear(nether, x, h + 2, z)) {
						m = '/';
						h++;
					} else if (standable(nether, x, h - 1, z)) {
						m = '\\';
						h--;
					} else if (solid(nether, x, h, z) || solid(nether, x, h + 1, z)) {
						m = '#';
						walls++;
					} else {
						int drop = 0;
						for (int dy = 2; dy <= 4 && drop == 0; dy++) if (standable(nether, x, h - dy, z)) drop = dy;
						int lavaTop = 0;
						for (int dy = 1; dy <= 4 && lavaTop == 0; dy++) {
							if (nether.getFluidState(new BlockPos(x, h - dy, z)).is(net.minecraft.tags.FluidTags.LAVA)) lavaTop = h - dy;
						}
						if (drop > 0) {
							m = 'v';
							h -= drop;
						} else if (lavaTop != 0) {
							m = 'L';
							lava++;
							h = lavaTop + 1;
						} else {
							m = '~';
							gaps++;
						}
					}
					climb += Math.abs(h - prevH);
					prevH = h;
					marks.append(m);
					heights.append(' ').append(h);
					if (i >= SCAN_MIN && ".\\/".indexOf(m) >= 0) {
						end = i;
						stats = new int[]{walls, lava, climb, gaps};
					}
				}
				if (end == 0) continue;
				String[] hs = heights.toString().strip().split(" ");
				int gy = Integer.parseInt(hs[end - 1]);
				int score = Math.min(stats[0], 15) + Math.min(stats[1], 25) + Math.min(stats[2], 20) - 3 * stats[3];
				String walk = walkReach(nether, new BlockPos(cx, y, cz), new BlockPos(cx + d[0] * end, gy, cz + d[1] * end));
				out.add(String.format(java.util.Locale.ROOT, "[scan] walk=%s score=%03d from=%d,%d,%d dir=%s goal=%d,%d,%d length=%d walls=%d lava=%d climb=%d gaps=%d%n  %s%n  h:%s",
					walk, score, cx, y, cz, d[0] == 1 ? "east" : "south", cx + d[0] * end, gy, cz + d[1] * end, end, stats[0], stats[1], stats[2], stats[3],
					marks.substring(0, end), String.join(" ", java.util.Arrays.copyOf(hs, end))));
			}
		}
		return out;
	}

	private static boolean solid(ServerLevel l, int x, int y, int z) {
		BlockPos p = new BlockPos(x, y, z);
		return !l.getBlockState(p).getCollisionShape(l, p).isEmpty();
	}

	private static boolean clear(ServerLevel l, int x, int y, int z) {
		BlockPos p = new BlockPos(x, y, z);
		return l.getBlockState(p).getCollisionShape(l, p).isEmpty() && l.getFluidState(p).isEmpty();
	}

	/** 腳下站得住(實心、不是岩漿)，腳與頭兩格是空的。 */
	private static boolean standable(ServerLevel l, int x, int y, int z) {
		return solid(l, x, y - 1, z) && clear(l, x, y, z) && clear(l, x, y + 1, z);
	}
}
