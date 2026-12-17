package blockagent.testkit.gather;

import blockagent.testkit.McpTestClient;
import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.core.world.TunnelPlanner;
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
import static blockagent.testkit.TestKit.fmtD;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.since;
import static blockagent.testkit.TestKit.untilDone;

/**
 * 採集類工作：mine(帶工具到快捷列、高大樹木、往地表搜尋)、dig_tunnel，以及走到可以釣魚的岸邊。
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
			arena.test("dig_tunnel_guards", this::digTunnelGuards);
			arena.test("dig_tunnel_flat", this::digTunnelFlat);
			arena.test("fish_reachable_shore", this::fishReachableShore);
			arena.test("tunnel_missed_torch", this::tunnelMissedTorch);
			arena.test("dig_tunnel_stairs", this::digTunnelStairs);
			arena.test("dig_tunnel_refill_and_takeover", this::digTunnelRefillAndTakeover);
			arena.test("dig_tunnel_gravel_after_planning", this::digTunnelGravelAfterPlanning);
			arena.test("mine_tall_dense_tree", this::mineTallDenseTreeAndLeafDrops);
			arena.test("mine_search_explores_surface", this::mineSearchExploresSurface);
		}
		suite.finish();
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
}
