package blockagent.testkit.nav;

import blockagent.testkit.McpTestClient;
import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.scan.BurnEdges;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.List;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.fmtD;
import static blockagent.testkit.TestKit.gotoArgs;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.since;
import static blockagent.testkit.TestKit.untilDone;
import static blockagent.testkit.Fixtures.teleport;

/**
 * goto 與 follow：拆牆、墊腳、岩漿、落差、門與柵欄門、梯子與藤蔓；戰鬥場地裡 goto 繞開怪、目的地被怪圍住、繞開碰到才傷人的方塊、路上新出現的岩漿。
 */
@SuppressWarnings("UnstableApiUsage")
public class GotoGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "GotoGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 18);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 18))) {
			arena.test("goto_breaks_wall_with_tool", this::gotoBreaksWallWithTool);
			arena.test("goto_brings_scaffold_to_hotbar", this::gotoBringsScaffoldToHotbar);
			arena.test("scaffold_keeps_inventory_input", (k, _) -> scaffoldKeepsInventoryInput(k));
			arena.test("goto_past_lava", this::gotoPastLava);
			arena.test("goto_around_lava_column", this::gotoAroundLavaColumn);
			arena.test("goto_keeps_fall_limit", this::gotoKeepsFallLimit);
			arena.test("goto_continues_after_takeover", this::gotoContinuesAfterTakeover);
			arena.test("goto_arrives_on_dirt_path", this::gotoArrivesOnDirtPath);
			arena.test("follow_unreachable_floor", this::followUnreachableFloor);
			arena.test("follow_turn_and_stop", this::followTurnAndStop);
			arena.test("goto_block_and_look", this::gotoBlockAndLook);
			arena.test("goto_ladder_and_vine", this::gotoLadderAndVine);
			arena.test("goto_door_pressure_plate", this::gotoDoorWithPressurePlates);
			arena.test("goto_closes_gate_behind", this::gotoClosesGateBehind);
			arena.test("goto_closes_gate_at_short_goal", this::gotoClosesGateAtShortGoal);
			arena.test("goto_iron_door_switches", this::gotoIronDoorWithSwitches);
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
			// 回報放了幾格、留下哪幾格，和伺服器上的圓石一致(主背包只有 1 個圓石)
			BlockPos step = level.getBlockState(c).is(Blocks.COBBLESTONE) ? c : c.west();
			check(result.contains(" placed=1 ") && result.contains(" scaffold_left=" + Fmt.pos(step) + " ") && !result.contains(" dug="),
				"回報要寫出放下的 1 格圓石與它的位置： " + result);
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
			// 伺服器端直接改手上的欄位不會通知客戶端：同一個世界連跑時客戶端還選著上一輪的鐵鎬格，換上鐵鎬就以為不用再告訴伺服器，伺服器拿著羊肉挖
			p.connection.send(new net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket(1));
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
		// 回報挖了幾格，和伺服器上少掉的地獄岩一致；沒有放東西
		int broken = k.server.computeOnServer(s -> (s.overworld().getBlockState(c.east()).isAir() ? 1 : 0)
			+ (s.overworld().getBlockState(c.east().above()).isAir() ? 1 : 0));
		check(gotoWall.contains(" dug=" + broken + " ") && broken == 2 && !gotoWall.contains(" placed="),
			"回報要寫出挖掉的地獄岩格數： " + gotoWall);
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

	/** 只移動假朋友，玩家自行追上兩段，停止後不再跟著走。 */
	private void followTurnAndStop(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		var friend = k.spawnFriend("Lin", c.east(9));
		var start = k.ai.call(k.ctx, "follow", args("player", friend.name, "distance", 2, "max_sec", 40, "wait_sec", 0));
		check(start.ok(), "應開始跟隨 " + start.text());
		for (BlockPos end : new BlockPos[]{c.east(9), c.east(9).south(9)}) {
			friend.moveTo(end.getX() + 0.5, end.getY(), end.getZ() + 0.5);
			// 跟隨距離 2 格，計入方塊取整後允許落在相鄰一格。
			check(TestKit.waitFor(k, TestKit.ticks(15), () -> k.ctx.computeOnClient(mc -> mc.player.blockPosition().distSqr(end) <= 9
				&& k.agent().tasks.hasActiveTask()) && k.server.computeOnServer(s -> k.me(s).distanceTo(friend.player) <= 3.5)),
				"未跟到轉折點 " + end + " server=" + k.server.computeOnServer(s -> k.me(s).blockPosition()));
			System.out.println("[data] follow target=" + end + " serverDistance=" + k.server.computeOnServer(s -> k.me(s).distanceTo(friend.player)));
		}
		check(k.ai.call(k.ctx, "stop", args()).ok(), "停止跟隨失敗");
		k.ctx.waitTicks(20);
		var stopped = k.myPos();
		friend.moveTo(c.getX() + 0.5, c.getY(), c.getZ() + 0.5);
		k.ctx.waitTicks(40);
		check(!k.agent().tasks.hasActiveTask() && k.myPos().equals(stopped), "停跟後不應重啟追蹤");
	}

	/** 兩個同型目標，近處拉桿前有牆。先驗朝向，避免後續 use_block 自動轉向掩蓋錯誤。 */
	private void gotoBlockAndLook(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		BlockPos near = c.east(6), far = c.west(10);
		for (BlockPos p : new BlockPos[]{near, far}) k.cmd("setblock " + TestKit.pos(p) + " minecraft:lever[face=floor]");
		k.cmd("fill " + TestKit.pos(c.east(3).north()) + " " + TestKit.pos(c.east(3).south().above(2)) + " minecraft:bedrock");
		check(k.waitUntil(40, mc -> mc.level.getBlockState(near).is(Blocks.LEVER) && mc.level.getBlockState(far).is(Blocks.LEVER)),
			"兩個拉桿都應載入");
		String result = untilDone(k, k.ai.call(k.ctx, "goto_block", args("type", "lever", "radius", 14, "wait_sec", 0)), 20);
		check(result.contains("task_done: task=goto_block") && k.server.computeOnServer(s -> k.me(s).blockPosition().distManhattan(near) <= 1),
			"應繞牆靠近較近的拉桿 " + result);
		var target = args("x", near.getX(), "y", near.getY(), "z", near.getZ());
		check(k.ai.call(k.ctx, "look_at", target).ok(), "轉向失敗");
		check(k.ctx.computeOnClient(mc -> {
			var direction = net.minecraft.world.phys.Vec3.atCenterOf(near).subtract(mc.player.getEyePosition()).normalize();
			return mc.player.getViewVector(1).dot(direction) >= Math.cos(Math.toRadians(1));
		}), "視線與拉桿中心夾角應在一度內");
		check(k.ai.call(k.ctx, "use_block", target).ok(), "應能操作該拉桿");
		k.onServer(s -> {
			var powered = net.minecraft.world.level.block.state.properties.BlockStateProperties.POWERED;
			check(s.overworld().getBlockState(near).getValue(powered) && !s.overworld().getBlockState(far).getValue(powered),
				"只應打開較近的拉桿");
		});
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

	/** 梯子與藤蔓上下攀爬對照情境(與離線 OwnNavWalkTest 同佈置，核對原版行為與 tick 數)。 */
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
}
