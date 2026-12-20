package blockagent.testkit.gather;

import blockagent.testkit.McpTestClient;
import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.Inv;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.untilDone;

/**
 * 採集類工作：mine(帶工具到快捷列、高大樹木、往地表搜尋)，以及走到可以釣魚的岸邊。
 */
@SuppressWarnings("UnstableApiUsage")
public class MineGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "MineGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 18);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 18))) {
			arena.test("mine_brings_tool_to_hotbar", this::mineBringsToolToHotbar);
			arena.test("mine_resumes_after_takeover", this::mineResumesAfterTakeover);
			arena.test("mine_log_without_axe", this::mineLogWithoutAxe);
			arena.test("tool_match_mine", this::toolMatchMine);
			arena.test("fish_reachable_shore", this::fishReachableShore);
			arena.test("mine_tall_dense_tree", this::mineTallDenseTreeAndLeafDrops);
			arena.test("mine_search_explores_surface", this::mineSearchExploresSurface);
			arena.test("mine_thin_platform_and_lava_safety", this::mineThinPlatformAndLavaSafety);
			arena.test("mine_cavity_and_return", this::mineCavityAndReturn);
		}
		try (var arena = suite.optInArena(TestKit.vanillaWorld(TestKit.DEFAULT_VANILLA_SEED, false), k -> {
			k.cmd("difficulty peaceful");
			k.start();
			return k.myPos();
		})) {
			arena.test("mine_terrain_capture", (k, _) -> mineTerrainCapture(k));
			arena.test("mine_natural_return", (k, _) -> mineNaturalReturn(k));
		}
		suite.finish();
	}

	/** 預設種子 natural-cave.meta.json 的站位。只傳送到洞內一次，滿包與空出四格共用同一礦脈。 */
	private void mineNaturalReturn(TestKit k) {
		BlockPos start = new BlockPos(84, 18, 88);
		k.cmd("tp @p " + TestKit.pos(start));
		k.clearInventory();
		k.onServer(s -> {
			var inv = k.me(s).getInventory();
			for (int i = 0; i < Inv.MAIN_SIZE; i++) inv.setItem(i, new ItemStack(Items.COBBLESTONE, 64));
			inv.setItem(0, new ItemStack(Items.IRON_PICKAXE));
			inv.setItem(1, new ItemStack(Items.IRON_ORE, 10));
		});
		check(k.waitUntil(200, mc -> mc.player.blockPosition().equals(start) && Inv.count(mc.player, Items.IRON_ORE) == 10
			&& Inv.count(mc.player, Items.COBBLESTONE) == (Inv.MAIN_SIZE - 2) * 64), "天然洞穴滿包準備失敗");
		var ores = k.server.computeOnServer(s -> {
			var found = new java.util.HashSet<BlockPos>();
			for (var pos : BlockPos.betweenClosed(start.offset(-12, -12, -12), start.offset(12, 12, 12))) {
				if (s.overworld().getBlockState(pos).is(Blocks.IRON_ORE)) found.add(pos.immutable());
			}
			return found;
		});
		check(ores.size() >= 8 && ores.stream().map(BlockPos::getY).distinct().count() > 1, "天然鐵礦數量或高低差不足");
		var refused = k.ai.call(k.ctx, "mine", args("block", "iron_ore", "count", 1, "radius", 12, "wait_sec", 0));
		check(!refused.ok() && "INVENTORY_FULL".equals(refused.code()) && refused.text().contains("free_slots=0")
			&& k.ctx.computeOnClient(mc -> !k.agent().tasks.hasActiveTask()), "剩餘礦石堆疊不能裝粗鐵 " + refused.text());
		k.onServer(s -> {
			check(ores.stream().allMatch(p -> s.overworld().getBlockState(p).is(Blocks.IRON_ORE))
				&& Inv.count(k.me(s), Items.RAW_IRON) == 0 && k.me(s).blockPosition().equals(start), "滿包不應移動或開挖");
			for (int i = 2; i < 6; i++) k.me(s).getInventory().setItem(i, ItemStack.EMPTY);
		});
		check(k.waitUntil(40, mc -> Inv.count(mc.player, Items.COBBLESTONE) == (Inv.MAIN_SIZE - 6) * 64), "空出四格未同步");
		String mined = untilDone(k, k.ai.call(k.ctx, "mine", args("block", "iron_ore", "count", 8, "radius", 12, "wait_sec", 0)), 120);
		check(mined.contains("task_done: task=mine") && mined.contains("collected=8/8"), "天然礦脈應收齊 " + mined);
		k.onServer(s -> {
			var removed = ores.stream().filter(p -> !s.overworld().getBlockState(p).is(Blocks.IRON_ORE)).toList();
			int got = Inv.count(k.me(s), Items.RAW_IRON);
			System.out.println("[data] natural iron seed=" + s.overworld().getSeed() + " start=" + start + " removed=" + removed
				+ " received=" + got + " returnFrom=" + k.me(s).blockPosition());
			check(got == 8 && removed.size() == 8 && Inv.count(k.me(s), Items.IRON_ORE) == 10, "原有鐵礦、實挖與粗鐵不符");
			check(!k.me(s).blockPosition().equals(start), "未離開起點，無法驗回程");
		});
		String back = untilDone(k, k.ai.call(k.ctx, "goto", args("x", start.getX(), "y", start.getY(), "z", start.getZ(),
			"range", 0, "wait_sec", 0)), 60);
		check(back.contains("task_done: task=goto") && k.server.computeOnServer(s -> k.me(s).blockPosition().equals(start)
			&& Inv.count(k.me(s), Items.RAW_IRON) == 8), "應帶粗鐵回洞穴起點 " + back);
	}

	/**
	 * 點名才跑：在預設種子 Overworld 掃描並擷取一座含足夠鐵礦的天然地下洞穴到
	 * {@code build/mine-terrain/natural-cave.{nbt,meta.json}}，供離線 {@code MineCavityBenchmarkTest} 重放。
	 */
	private void mineTerrainCapture(TestKit k) throws Exception {
		int[] found = k.server.computeOnServer(sv -> {
			var lvl = sv.overworld();
			BlockPos bestPos = null;
			int bestIron = -1;
			int bestOther = 0;
			// 掃描 (-128..128, -16..48, -128..128)，確保區塊先載入並找無岩漿威脅的天然洞穴站位
			for (int x = -128; x <= 128; x += 4) {
				for (int z = -128; z <= 128; z += 4) {
					lvl.getChunk(x >> 4, z >> 4);
					for (int y = -16; y <= 48; y += 2) {
						BlockPos p = new BlockPos(x, y, z);
						if (!lvl.getBlockState(p).isAir() || !lvl.getBlockState(p.above()).isAir()) continue;
						BlockState below = lvl.getBlockState(p.below());
						if (below.getCollisionShape(lvl, p.below()).isEmpty() || !below.getFluidState().isEmpty()) continue;
						if (lvl.canSeeSky(p)) continue;
						int airCount = 0;
						boolean lavaNear = false;
						for (BlockPos q : BlockPos.betweenClosed(p.offset(-2, 0, -2), p.offset(2, 2, 2))) {
							BlockState st = lvl.getBlockState(q);
							if (st.isAir()) airCount++;
							if (st.is(Blocks.LAVA)) lavaNear = true;
						}
						if (airCount < 12 || lavaNear) continue;
						for (BlockPos q : BlockPos.betweenClosed(p.offset(-4, -2, -4), p.offset(4, 2, 4))) {
							if (lvl.getBlockState(q).is(Blocks.LAVA)) {
								lavaNear = true;
								break;
							}
						}
						if (lavaNear) continue;
						int iron = 0, other = 0;
						for (BlockPos q : BlockPos.betweenClosed(p.offset(-9, -3, -9), p.offset(9, 4, 9))) {
							BlockState st = lvl.getBlockState(q);
							if (st.is(Blocks.IRON_ORE) || st.is(Blocks.DEEPSLATE_IRON_ORE)) iron++;
							else if (st.is(Blocks.COAL_ORE) || st.is(Blocks.DEEPSLATE_COAL_ORE)
								|| st.is(Blocks.COPPER_ORE) || st.is(Blocks.DEEPSLATE_COPPER_ORE)
								|| st.is(Blocks.GOLD_ORE) || st.is(Blocks.DEEPSLATE_GOLD_ORE)) {
								other++;
							}
						}
						if (iron > bestIron || (iron == bestIron && other > bestOther)) {
							bestIron = iron;
							bestOther = other;
							bestPos = p.immutable();
						}
					}
				}
			}
			if (bestPos == null) return null;
			return new int[]{bestPos.getX(), bestPos.getY(), bestPos.getZ(), bestIron, bestOther};
		});
		check(found != null && found[3] >= 10,
			"在 -128..128, y=-16..48 找不到含至少 10 塊鐵礦的天然洞穴："
				+ (found == null ? "null" : ("iron=" + found[3] + " other=" + found[4])));
		BlockPos start = new BlockPos(found[0], found[1], found[2]);
		BlockPos origin = start.offset(-12, -6, -12);
		net.minecraft.core.Vec3i size = new net.minecraft.core.Vec3i(25, 17, 25);
		int ironCount = found[3], otherCount = found[4];
		java.nio.file.Path outDir = blockagent.testkit.session.SmokeGameTest.projectRoot().resolve("build/mine-terrain");
		java.nio.file.Files.createDirectories(outDir);
		net.minecraft.nbt.CompoundTag tag = k.server.computeOnServer(sv -> {
			var lvl = sv.overworld();
			// 先確保範圍內所有區塊已載入
			for (int cx = origin.getX() >> 4; cx <= (origin.getX() + size.getX() - 1) >> 4; cx++) {
				for (int cz = origin.getZ() >> 4; cz <= (origin.getZ() + size.getZ() - 1) >> 4; cz++) {
					lvl.getChunk(cx, cz);
				}
			}
			var tpl = new net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate();
			tpl.fillFromWorld(lvl, origin, size, false, List.of(Blocks.VOID_AIR));
			return tpl.save(new net.minecraft.nbt.CompoundTag());
		});
		net.minecraft.nbt.NbtIo.writeCompressed(tag, outDir.resolve("natural-cave.nbt"));
		java.util.Map<String, Object> meta = new java.util.LinkedHashMap<>();
		meta.put("origin", List.of(origin.getX(), origin.getY(), origin.getZ()));
		meta.put("size", List.of(size.getX(), size.getY(), size.getZ()));
		meta.put("start", List.of(start.getX(), start.getY(), start.getZ()));
		meta.put("ironOreCount", ironCount);
		meta.put("otherOreCount", otherCount);
		String json = new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(meta) + "\n";
		java.nio.file.Files.writeString(outDir.resolve("natural-cave.meta.json"), json, java.nio.charset.StandardCharsets.UTF_8);
		System.out.println("[ok] mine_terrain_capture start=" + start.toShortString()
			+ " origin=" + origin.toShortString() + " iron=" + ironCount + " other=" + otherCount);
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
		check(mined.ok() && mined.text().contains("task_done: task=mine") && mined.text().contains("collected=2/2"),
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
		check(result.contains("task_done: task=mine") && result.contains("collected=3/3"), "交還後應該接著挖滿 3 塊：" + result);
		check(left == 1 && cobble == 3, "應該只挖掉 3 塊、掉落物都撿起來：left=" + left + " cobbled_deepslate=" + cobble + " " + result);
		System.out.println("[ok] mine 挖到一半被接手帶走，交還後接著挖滿並撿齊");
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
		check(mined.contains("task_done: task=mine") && mined.contains("collected="), "mine(fortune) 應實收至少 2 顆鑽石：" + mined);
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
		var before = k.server.computeOnServer(s -> Inv.summary(k.me(s)));
		var reply = k.ai.call(k.ctx, "fish", args("count", 1, "max_sec", 60, "wait_sec", 0));
		check(reply.ok(), "應開始尋找可達岸位：" + reply.text());
		check(k.waitUntil(240, mc -> mc.player.fishing != null
			&& mc.player.fishing.blockPosition().distManhattan(accessible) <= 5), "應到可達的下層水池拋竿：" + k.myPos());
		// 原版的咬鉤、收竿、漁獲進背包只有遊戲裡驗得到；時間到回報部分漁獲由離線的 FishTaskFlowTest 驗
		String result = TestKit.untilEnds(k, reply.text(), 70);
		check(result.contains("task_done") && result.contains("caught=1/1") && result.contains("inv_change="),
			"應等到原版的魚咬鉤、收竿，漁獲進背包：" + result);
		var after = k.server.computeOnServer(s -> Inv.summary(k.me(s)));
		String delta = Inv.diff(before, after);
		check(after.entrySet().stream().anyMatch(e -> e.getValue() > before.getOrDefault(e.getKey(), 0))
			&& java.util.Arrays.asList(result.split("\\s+")).contains("inv_change=" + delta), "漁獲應與伺服器實收相符 " + delta + " " + result);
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

		int expectedLogs = treeLogs.size() + 1;
		String out = TestKit.untilDone(k, k.ai.call(k.ctx, "mine",
			args("block", "oak_log", "count", expectedLogs, "radius", 24, "wait_sec", 30)), 90);
		check(out.contains("task_done: task=mine") && out.contains("collected=" + expectedLogs + "/" + expectedLogs),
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
	 * 1. NOT_FOUND 提示依目標類型分流：礦石引導用 make_path，地表資源才建議 search=true。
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

		// 1. 礦石找不到時提示改用 make_path(不可誤導去用 search=true)
		var oreMiss = k.ai.call(k.ctx, "mine", args("block", "diamond_ore", "count", 1, "radius", 8, "wait_sec", 0));
		check(!oreMiss.ok() && oreMiss.text().contains("NOT_FOUND") && oreMiss.text().contains("make_path")
			&& !oreMiss.text().contains("search=true"), "礦石找不到應引導用 make_path 而非 search=true：" + oreMiss.text());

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
			check(out.contains("task_done: task=mine") && out.contains("collected=2/2"),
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
	 * A(R166)：1 格厚懸空終界石平台上採終界石，不挖掉腳下支撐、不摔落受傷。
	 * B：礦脈正下方緊貼岩漿時，只採安全那幾塊、不挖穿貼著岩漿的方塊並回報原因。
	 */
	private void mineThinPlatformAndLavaSafety(TestKit k, BlockPos c) {
		BlockPos platCenter = c.offset(0, 6, 0);
		BlockPos lavaPos = c.offset(3, -2, 0);
		BlockPos unsafeOre = c.offset(3, -1, 0);
		BlockPos safeOre1 = c.offset(3, 0, 0);
		BlockPos safeOre2 = c.offset(3, 1, 0);
		try {
			// A) 5×5 一格厚懸空終界石平台(離地 6 格)
			k.clearInventory();
			k.give("minecraft:stone_pickaxe", 1);
			k.cmd("effect give @p minecraft:instant_health 1 4 true");
			k.cmd("fill " + TestKit.pos(platCenter.offset(-2, 0, -2)) + " " + TestKit.pos(platCenter.offset(2, 0, 2)) + " minecraft:end_stone");
			k.cmd("tp @p " + TestKit.pos(platCenter.above()));
			k.ctx.waitTicks(6);
			k.agent().events.drainAll();

			var thinReply = k.ai.call(k.ctx, "mine", args("block", "end_stone", "count", 6, "radius", 8, "wait_sec", 45));
			int thinGot = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.END_STONE));
			boolean thinDoneOk = thinReply.ok() && thinReply.text().contains("task_done: task=mine")
				&& thinReply.text().contains("collected=6/6") && thinGot >= 6;
			boolean thinFailHonest = thinReply.text().contains("task_failed") && thinReply.text().contains("code=PATH_BLOCKED")
				&& thinReply.text().contains("drops_left=");
			check(thinDoneOk || thinFailHonest,
				"薄地面採終界石應實收滿 6 或誠實回報 PATH_BLOCKED+drops_left：got=" + thinGot + " reply=" + thinReply.text());
			double endY = k.ctx.computeOnClient(mc -> mc.player.getY());
			float hpAfterThin = k.ctx.computeOnClient(mc -> mc.player.getHealth());
			check(endY >= platCenter.getY() + 0.9 && hpAfterThin >= 20.0f,
				"薄地面採集不得挖掉腳下掉落或受傷：endY=" + endY + " platY=" + platCenter.getY() + " hp=" + hpAfterThin);

			// 清理 A 的懸空平台與掉落物
			k.cmd("tp @p " + TestKit.pos(c));
			k.cmd("fill " + TestKit.pos(platCenter.offset(-2, 0, -2)) + " " + TestKit.pos(platCenter.offset(2, 0, 2)) + " minecraft:air");
			k.cmd("kill @e[type=minecraft:item,distance=..18]");
			k.ctx.waitTicks(5);

			// B) 礦脈下方緊貼岩漿
			k.clearInventory();
			k.give("minecraft:iron_pickaxe", 1);
			k.setBlock(lavaPos, Blocks.LAVA.defaultBlockState());
			k.setBlock(unsafeOre, Blocks.IRON_ORE.defaultBlockState());
			k.setBlock(safeOre1, Blocks.IRON_ORE.defaultBlockState());
			k.setBlock(safeOre2, Blocks.IRON_ORE.defaultBlockState());
			k.ctx.waitTicks(5);
			k.agent().events.drainAll();

			var lavaReply = k.ai.call(k.ctx, "mine", args("block", "iron_ore", "count", 3, "radius", 8, "wait_sec", 30));
			int rawIron = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.RAW_IRON));
			boolean unsafeIntact = k.server.computeOnServer(sv -> sv.overworld().getBlockState(unsafeOre).is(Blocks.IRON_ORE));
			boolean inLava = k.ctx.computeOnClient(mc -> mc.player.isInLava());
			float hpAfterLava = k.ctx.computeOnClient(mc -> mc.player.getHealth());
			check(rawIron >= 2, "安全那兩塊鐵礦應採回背包：rawIron=" + rawIron + " reply=" + lavaReply.text());
			check(unsafeIntact, "岩漿正上方那塊鐵礦不得被挖穿");
			check(!inLava && hpAfterLava >= 20.0f, "不得掉進岩漿或受傷：inLava=" + inLava + " hp=" + hpAfterLava);
			check(lavaReply.text().contains("lava"), "未採滿原因應提到岩漿：" + lavaReply.text());
			System.out.println("[ok] mine 薄地面不挖腳下、岩漿上方鐵礦不挖穿且採回安全目標");
		} finally {
			k.cmd("tp @p " + TestKit.pos(c));
			k.cmd("fill " + TestKit.pos(platCenter.offset(-2, 0, -2)) + " " + TestKit.pos(platCenter.offset(2, 0, 2)) + " minecraft:air");
			k.setBlock(safeOre1, Blocks.AIR.defaultBlockState());
			k.setBlock(safeOre2, Blocks.AIR.defaultBlockState());
			k.setBlock(unsafeOre, Blocks.STONE.defaultBlockState());
			k.setBlock(lavaPos, Blocks.STONE.defaultBlockState());
			k.cmd("kill @e[type=minecraft:item,distance=..18]");
			k.ctx.waitTicks(4);
		}
	}

	/**
	 * 實心石塊區內兩群相鄰鐵礦(共 8 塊)：mine 採齊 8 塊並附 inv_change，接著 goto 能走回起點。
	 */
	private void mineCavityAndReturn(TestKit k, BlockPos c) {
		BlockPos boxMin = c.offset(2, 0, -3);
		BlockPos boxMax = c.offset(8, 3, 3);
		try {
			k.clearInventory();
			k.give("minecraft:iron_pickaxe", 1);
			k.give("minecraft:dirt", 16);
			k.cmd("tp @p " + TestKit.pos(c));
			k.cmd("fill " + TestKit.pos(boxMin) + " " + TestKit.pos(boxMax) + " minecraft:stone");
			k.cmd("fill " + TestKit.pos(c.offset(2, 0, -1)) + " " + TestKit.pos(c.offset(3, 2, 1)) + " minecraft:air");
			k.cmd("fill " + TestKit.pos(c.offset(5, 0, -1)) + " " + TestKit.pos(c.offset(6, 1, -1)) + " minecraft:iron_ore");
			k.cmd("fill " + TestKit.pos(c.offset(5, 0, 1)) + " " + TestKit.pos(c.offset(6, 1, 1)) + " minecraft:iron_ore");
			k.ctx.waitTicks(5);
			k.agent().events.drainAll();

			String mined = TestKit.untilDone(k, k.ai.call(k.ctx, "mine",
				args("block", "iron_ore", "count", 8, "radius", 12, "wait_sec", 30)), 60);
			check(mined.contains("task_done: task=mine") && mined.contains("collected=8/8"),
				"兩群鐵礦應全部採完：" + mined);
			check(mined.contains("inv_change="), "完成事件應附 inv_change：" + mined);
			int rawIron = k.ctx.computeOnClient(mc -> Inv.count(mc.player, Items.RAW_IRON));
			check(rawIron >= 8, "應實收至少 8 個粗鐵：rawIron=" + rawIron);

			var back = k.ai.call(k.ctx, "goto", args("x", c.getX(), "y", c.getY(), "z", c.getZ(), "wait_sec", 30));
			check(back.ok() && back.text().contains("task_done: task=goto"),
				"採礦後 goto 應能走回起點：" + back.text());
			System.out.println("[ok] mine 兩群鐵礦採齊並附 inv_change，goto 成功回起點");
		} finally {
			k.cmd("tp @p " + TestKit.pos(c));
			k.cmd("fill " + TestKit.pos(boxMin) + " " + TestKit.pos(boxMax) + " minecraft:air");
			k.cmd("kill @e[type=minecraft:item,distance=..18]");
			k.ctx.waitTicks(4);
		}
	}
}
