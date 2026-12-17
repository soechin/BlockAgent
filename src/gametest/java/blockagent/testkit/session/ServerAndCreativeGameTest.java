package blockagent.testkit.session;

import blockagent.testkit.McpTestClient;
import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.Agent;
import blockagent.game.act.FillCommands;
import blockagent.game.ChatGateway;
import blockagent.game.world.Creative;
import blockagent.game.Inv;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerConnection;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;

/**
 * 共用一台專用伺服器驗證伺服器端相容與權限底線：
 * 創造模式(creative_take、飛行落地走路與挖掘、0 次位置拉回)、權限切換(無 op 走 Baritone、有 op 走 /fill 並保護既有方塊、
 * 未授權原始 /fill 被 Mixin 擋下)，以及伺服器踢人斷線立刻結束工作階段。
 * 共同的簡化：專用伺服器設為創造模式、關掉生怪與 spawn-protection，場地為指令鋪出的 40×40 石頭平地；AI 由 {@link McpTestClient} 直接打 MCP。
 */
@SuppressWarnings("UnstableApiUsage")
public class ServerAndCreativeGameTest implements FabricClientGameTest {
	public static final AtomicInteger CORRECTIONS = new AtomicInteger();

	/** 走路(含疾跑跳)每 tick 的水平位移上限：原版平地衝刺約 0.28 格/tick({@link blockagent.core.Survival#SPRINT_SPEED})，起跳瞬速約 0.5–0.6，高於 0.7 表示仍在飛行或異常瞬移。 */
	static final double WALK_MAX_PER_TICK = 0.7;
	/** 單位立方體中心到頂點距離(√3 / 2 ≈ 0.866)：原版 blockInteractionRange 量到方塊表面，測試量到方塊中心。 */
	private static final double BLOCK_CENTER_TO_CORNER = Math.sqrt(3) / 2;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "ServerAndCreativeGameTest");
		if (!suite.willRunAny("creative_take", "creative_movement_mining", "creative_build_permissions", "server_survival_latency", "disconnected_by_kick")) {
			suite.finish();
			return;
		}
		if (!Boolean.getBoolean("blockagent.test.eula")) {
			System.out.println("[skip] ServerAndCreativeGameTest 要啟動專用伺服器(加 -Peula=true 表示同意 Minecraft EULA 才跑)");
			suite.finish();
			return;
		}
		TestKit.suspendWorldPool();
		Properties props = new Properties();
		props.setProperty("gamemode", "creative");
		props.setProperty("spawn-protection", "0");
		props.setProperty("spawn-monsters", "false");
		props.setProperty("server-port", String.valueOf(freePort()));

		boolean[] kicked = {false};
		try (TestDedicatedServerContext server = ctx.worldBuilder().createServer(props)) {
			TestDedicatedServerConnection conn = server.connect();
			try {
				conn.waitForChunksRender();
				McpTestClient ai = McpTestClient.fromRuntimeFile();
				BlockPos c = ctx.computeOnClient(mc -> mc.player.blockPosition());
				server.runCommand("gamerule spawn_mobs false");
				server.runCommand("gamerule advance_time false");
				server.runCommand("time set 1000");
				server.runCommand("gamemode creative @a");
				server.runCommand("fill " + (c.getX() - 20) + " " + c.getY() + " " + (c.getZ() - 20) + " "
					+ (c.getX() + 20) + " " + (c.getY() + 8) + " " + (c.getZ() + 20) + " minecraft:air");
				server.runCommand("fill " + (c.getX() - 20) + " " + (c.getY() - 1) + " " + (c.getZ() - 20) + " "
					+ (c.getX() + 20) + " " + (c.getY() - 1) + " " + (c.getZ() + 20) + " minecraft:stone");
				server.runCommand("tp @a " + c.getX() + " " + c.getY() + " " + c.getZ());
				ctx.waitTicks(15);

				ctx.getInput().pressKey(Agent.get().control.toggleKey);
				ctx.waitTicks(2);
				check(Agent.get().session.isRunning(), "應該是 RUNNING");
				Agent.get().events.drainAll();

				suite.run("creative_take", () -> creativeTake(ctx, ai, server));
				suite.run("creative_movement_mining", () -> creativeMovementAndMining(ctx, ai, server, c));
				suite.run("creative_build_permissions", () -> creativeBuildPermissions(ctx, ai, server, c));
				if (TestKit.optedIn()) {
					suite.run("server_survival_latency", () -> serverSurvivalLatency(ctx, ai, server, c));
				}
				suite.run("disconnected_by_kick", () -> {
					kicked[0] = true;
					disconnectedByKick(ctx, ai, server);
				});
			} finally {
				if (kicked[0]) {
					ctx.setScreen(() -> null);
				} else {
					conn.close();
				}
			}
		} catch (Exception e) {
			suite.run("dedicated_server_setup", () -> {
				throw e;
			});
		}
		suite.finish();
	}

	/**
	 * 向系統要一個現在沒人用的 port 給專用伺服器。原版預設的 25565 在 bin/verify --clients 同時開好幾個客戶端、
	 * 別的工作樹也在跑遊戲測試，或本機開著真的伺服器時會被占走；伺服器綁不上就崩潰，Fabric 會連客戶端一起關掉。
	 * 關掉探測用的 socket 到伺服器綁上之間，port 理論上可能被搶走，但系統配發的臨時 port 很少馬上重發。
	 */
	private static int freePort() {
		try (ServerSocket probe = new ServerSocket(0)) {
			return probe.getLocalPort();
		} catch (IOException e) {
			throw new UncheckedIOException("找不到空的 port 給專用伺服器", e);
		}
	}

	/**
	 * 創造模式 get_self 回報 mode=creative 與 creative_take，可拿一般物品(70 個同步到伺服器)，拒絕管理員物品。
	 * 簡化：背包開頭清空，只驗證單一物品與管理員物品。
	 */
	private void creativeTake(ClientGameTestContext ctx, McpTestClient ai, TestServerContext server) {
		String self = ai.call(ctx, "get_self", args()).text();
		check(self.contains("mode=creative") && self.contains("creative_take"), "get_self 應該寫出創造模式：" + self);

		server.runCommand("clear @a");
		ctx.waitTicks(2);
		var r = ai.call(ctx, "creative_take", args("item", "oak_log", "count", 70));
		check(r.ok(), "creative_take 應該成功：" + r.text());
		ctx.waitTicks(5);
		int client = ctx.computeOnClient(mc -> Inv.count(mc.player, Items.OAK_LOG));
		int srv = server.computeOnServer(s -> s.getPlayerList().getPlayers().getFirst().getInventory().countItem(Items.OAK_LOG));
		check(client == 70 && srv == 70, "客戶端和伺服器都應該有 70 個 oak_log：client=" + client + " server=" + srv);

		var admin = ai.call(ctx, "creative_take", args("item", "command_block"));
		check(!admin.ok() && "INVALID_ARGUMENT".equals(admin.code()), "管理員物品應該被拒：" + admin.text());
		server.runCommand("clear @a");
		ctx.waitTicks(2);
		System.out.println("[ok] creative_take 與管理員物品限制");
	}

	/**
	 * 創造模式飛行中接到移動任務先落地、每 tick 步幅與挖掘距離正常、專用伺服器 0 次位置拉回。
	 * 簡化：先用指令傳到 4 格高開啟飛行，原木柱由伺服器直接放在平地上。
	 */
	private void creativeMovementAndMining(ClientGameTestContext ctx, McpTestClient ai, TestServerContext server, BlockPos c) {
		Run move = flyThenGoto(ctx, ai, server, c.offset(14, 0, 0));
		Run dig = mineLogs(ctx, ai, server, c.offset(-6, 0, 6));
		ctx.waitTicks(15);
		int corrections = CORRECTIONS.get();
		Vec3 cp = ctx.computeOnClient(mc -> mc.player.position());
		Vec3 sp = server.computeOnServer(s -> s.getPlayerList().getPlayers().getFirst().position());
		check(corrections == 0, "伺服器把玩家拉回了 " + corrections + " 次(移動不正常)");
		check(cp.distanceTo(sp) < 0.5, "伺服器和客戶端的位置不一致：client=" + cp + " server=" + sp);
		System.out.println("[ok] 專服移動：" + move + "；挖掘：" + dig + "；伺服器拉回 0 次");
	}

	/**
	 * 專用伺服器權限切換：無 op 走 Baritone(拒絕懸空、創造模式 1 個材料即可 dry_run)；有 op 改用 /fill 蓋懸空牆、保留既有方塊，且未授權原始 /fill 仍被 Mixin 擋下。
	 * 簡化：玻璃由伺服器直接放(算別人的)，權限透過 /op @a 切換。
	 */
	private void creativeBuildPermissions(ClientGameTestContext ctx, McpTestClient ai, TestServerContext server, BlockPos c) {
		BlockPos from = c.offset(4, 14, 4);
		BlockPos to = from.east(3);
		BlockPos protectedBlock = from.east(2);
		var wallArgs = args("from", xyz(from), "to", xyz(to), "height", 1, "material", "oak_planks");

		// 無 op：走導航，懸空應被拒
		check(ctx.computeOnClient(mc -> Creative.isCreative(mc) && !FillCommands.available(mc)), "專用伺服器一般玩家沒有 /fill 權限");
		var denied = ai.call(ctx, "build_wall", wallArgs);
		check(!denied.ok() && "INVALID_ARGUMENT".equals(denied.code()) && denied.text().contains(":unsupported"), "無權限時應走導航：" + denied.text());

		// 創造模式不用指令時，每種材料有 1 個就夠
		server.runCommand("give @a oak_planks 1");
		for (int i = 0; i < 20 && ctx.computeOnClient(mc -> Inv.count(mc.player, Items.OAK_PLANKS)) == 0; i++) ctx.waitTick();
		BlockPos ground = c.offset(-5, 0, -5);
		var preview = ai.call(ctx, "build_wall", args("from", xyz(ground), "to", xyz(ground.east(3)), "height", 1,
			"material", "oak_planks", "dry_run", true));
		check(preview.ok() && preview.text().contains("method=nav") && preview.text().contains("buildable=4")
			&& preview.text().contains("missing=none"), "創造模式 1 個木板應該夠蓋 4 格的牆：" + preview.text());
		server.runCommand("clear @a");

		// 授與 op：改用 /fill，但保留既有方塊，且未授權的原始 /fill 仍被 Mixin 擋下
		server.runCommand("op @a");
		for (int i = 0; i < 40 && !ctx.computeOnClient(FillCommands::available); i++) ctx.waitTick();
		check(ctx.computeOnClient(FillCommands::available), "op 後應取得建造權限");

		server.runOnServer(s -> s.overworld().setBlock(protectedBlock, Blocks.GLASS.defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT));
		for (int i = 0; i < 20 && !ctx.computeOnClient(mc -> mc.level.getBlockState(protectedBlock).is(Blocks.GLASS)); i++) ctx.waitTick();

		var started = ai.call(ctx, "build_wall", wallArgs);
		check(started.ok() && started.text().startsWith("OK started task=build_wall") && started.text().contains("skipped=1"),
			"授權後應能蓋懸空牆並略過既有方塊：" + started.text());
		checkToolText(started.text());
		for (int i = 0; i < 60 && ctx.computeOnClient(mc -> Agent.get().tasks.hasActiveTask()); i++) ctx.waitTick();
		check(server.computeOnServer(s -> {
			for (BlockPos p : BlockPos.betweenClosed(from, to)) {
				if (!s.overworld().getBlockState(p).is(p.equals(protectedBlock) ? Blocks.GLASS : Blocks.OAK_PLANKS)) return false;
			}
			return true;
		}), "指令建造應保留既有玻璃並填完其餘格子");
		check(ctx.computeOnClient(mc -> Agent.get().guard.isOwned(from) && !Agent.get().guard.isOwned(protectedBlock)), "所有權只能包含確認建造的方塊");

		// 指令模式下 build_wall 預設清掉天然泥土、保留伺服器玻璃，且 clear_natural=false 時保留天然泥土
		BlockPos cmdFrom = c.offset(4, 0, -4), cmdTo = cmdFrom.east(2);
		server.runOnServer(s -> {
			s.overworld().setBlock(cmdFrom, Blocks.DIRT.defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
			s.overworld().setBlock(cmdFrom.east(1), Blocks.GLASS.defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
		});
		for (int i = 0; i < 20 && !ctx.computeOnClient(mc -> mc.level.getBlockState(cmdFrom).is(Blocks.DIRT)
			&& mc.level.getBlockState(cmdFrom.east(1)).is(Blocks.GLASS)); i++) ctx.waitTick();
		var cmdKeep = ai.call(ctx, "build_wall", args("from", xyz(cmdFrom), "to", xyz(cmdTo), "height", 1,
			"material", "stone_bricks", "clear_natural", false));
		check(cmdKeep.ok() && cmdKeep.text().contains("skipped=2"), "指令模式 clear_natural=false 應跳過泥土與玻璃：" + cmdKeep.text());
		for (int i = 0; i < 40 && ctx.computeOnClient(mc -> Agent.get().tasks.hasActiveTask()); i++) ctx.waitTick();
		check(server.computeOnServer(s -> s.overworld().getBlockState(cmdFrom).is(Blocks.DIRT)
			&& s.overworld().getBlockState(cmdFrom.east(2)).is(Blocks.STONE_BRICKS)), "clear_natural=false 應只補空格");

		var cmdClear = ai.call(ctx, "build_wall", args("from", xyz(cmdFrom), "to", xyz(cmdTo), "height", 1, "material", "stone_bricks"));
		check(cmdClear.ok() && cmdClear.text().contains("dig=1") && cmdClear.text().contains("skipped=1"),
			"指令模式預設 clear_natural=true 應清掉泥土並略過玻璃：" + cmdClear.text());
		for (int i = 0; i < 40 && ctx.computeOnClient(mc -> Agent.get().tasks.hasActiveTask()); i++) ctx.waitTick();
		check(server.computeOnServer(s -> s.overworld().getBlockState(cmdFrom).is(Blocks.STONE_BRICKS)
			&& s.overworld().getBlockState(cmdFrom.east(1)).is(Blocks.GLASS)), "指令模式應將泥土換為石磚並保留玻璃");
		check(ctx.computeOnClient(mc -> Agent.get().guard.isOwned(cmdFrom)), "指令替換天然泥土後應登記所有權");

		// 未經建造流程授權的原始 /fill 仍應被 Mixin 擋下
		String outside = TestKit.pos(from.north());
		ctx.runOnClient(mc -> ChatGateway.withAiFlag(() -> mc.getConnection().sendCommand("fill "
			+ outside + " " + outside + " minecraft:oak_planks replace minecraft:air")));
		ctx.waitTicks(10);
		check(server.computeOnServer(s -> s.overworld().getBlockState(from.north()).isAir()), "未授權的原始 /fill 仍應被擋下");

		// 單格保護與拆除
		var badBreak = ai.call(ctx, "break_block", args("x", protectedBlock.getX(), "y", protectedBlock.getY(), "z", protectedBlock.getZ()));
		check(!badBreak.ok() && "RULE_PROTECTED_BLOCK".equals(badBreak.code()), "不能拆別人的玻璃：" + badBreak.text());
		var ownBreak = ai.call(ctx, "break_block", args("x", from.getX(), "y", from.getY(), "z", from.getZ()));
		check(ownBreak.ok(), "應能拆除自己的方塊：" + ownBreak.text());
		for (int i = 0; i < 40 && ctx.computeOnClient(mc -> Agent.get().tasks.hasActiveTask()); i++) ctx.waitTick();
		check(server.computeOnServer(s -> s.overworld().getBlockState(from).isAir()) && !ctx.computeOnClient(mc -> Agent.get().guard.isOwned(from)),
			"拆除自己的方塊後應為空氣並移除所有權");
		System.out.println("[ok] 專用伺服器 /fill 權限切換、方塊保護與所有權驗證通過");
	}

	/**
	 * 貼近真實環境連測 4(專用伺服器生存模式確認延遲)：
	 * 切回生存模式 + normal 難度，在真實專用伺服器網路往返下驗證：
	 * 1) 放/拆方塊與所有權帳本確認；
	 * 2) 容器存取物品伺服器同步；
	 * 3) 拉弓中途受保護生物走進彈道線時立即停火保護。
	 */
	private void serverSurvivalLatency(ClientGameTestContext ctx, McpTestClient ai, TestServerContext server, BlockPos c) {
		server.runCommand("deop Player0");
		server.runCommand("gamemode survival @a");
		server.runCommand("difficulty normal");
		server.runCommand("kill @e[type=!minecraft:player]");
		server.runCommand("clear @a");
		server.runCommand("tp @a " + TestKit.pos(c));
		server.runCommand("give @a minecraft:cobblestone 32");
		server.runCommand("give @a minecraft:iron_pickaxe 1");
		server.runCommand("give @a minecraft:chest 1");
		server.runCommand("give @a minecraft:bow 1");
		server.runCommand("give @a minecraft:arrow 16");
		server.runCommand("give @a minecraft:cooked_beef 8");
		ctx.waitTicks(12);

		// 1) 生存模式放方塊、確認所有權並拆除
		BlockPos placed = c.offset(2, 0, 0);
		var rPlace = ai.call(ctx, "place_block", args("item", "cobblestone", "x", placed.getX(), "y", placed.getY(), "z", placed.getZ()));
		check(rPlace.ok(), "專用伺服器生存 place_block 應成功：" + rPlace.text());
		check(server.computeOnServer(s -> s.overworld().getBlockState(placed).is(Blocks.COBBLESTONE)),
			"伺服器端應確認放上圓石");
		check(ctx.computeOnClient(mc -> Agent.get().guard.isOwned(placed)),
			"專用伺服器確認放塊後應登記所有權");
		var rBreak = ai.call(ctx, "break_block", args("x", placed.getX(), "y", placed.getY(), "z", placed.getZ()));
		check(rBreak.ok(), "專用伺服器生存拆除自有方塊應成功：" + rBreak.text());
		for (int i = 0; i < 60 && ctx.computeOnClient(mc -> Agent.get().tasks.hasActiveTask()); i++) ctx.waitTick();
		check(server.computeOnServer(s -> s.overworld().getBlockState(placed).isAir()),
			"伺服器端拆除自有方塊後應為空氣");
		check(!ctx.computeOnClient(mc -> Agent.get().guard.isOwned(placed)),
			"拆除自有方塊後應移除所有權");

		// 2) 容器存取確認同步
		BlockPos chestPos = c.offset(0, 0, 2);
		var rChestPlace = ai.call(ctx, "place_block", args("item", "chest", "x", chestPos.getX(), "y", chestPos.getY(), "z", chestPos.getZ()));
		check(rChestPlace.ok(), "專用伺服器放箱子應成功：" + rChestPlace.text());
		var putItems = new com.google.gson.JsonObject();
		putItems.addProperty("cobblestone", 8);
		var rPut = ai.call(ctx, "chest", args("action", "put", "x", chestPos.getX(), "y", chestPos.getY(), "z", chestPos.getZ(), "items", putItems));
		check(rPut.ok(), "專用伺服器 chest put 應成功：" + rPut.text());
		for (int i = 0; i < 80 && ctx.computeOnClient(mc -> Agent.get().tasks.hasActiveTask()); i++) ctx.waitTick();
		int inChestAfterPut = server.computeOnServer(s -> {
			if (!(s.overworld().getBlockEntity(chestPos) instanceof ChestBlockEntity be)) return -1;
			int n = 0;
			for (int i = 0; i < be.getContainerSize(); i++) {
				ItemStack st = be.getItem(i);
				if (st.is(Items.COBBLESTONE)) n += st.getCount();
			}
			return n;
		});
		check(inChestAfterPut == 8, "伺服器箱子應有 8 個圓石，實際=" + inChestAfterPut);
		var takeItems = new com.google.gson.JsonObject();
		takeItems.addProperty("cobblestone", 4);
		var rTake = ai.call(ctx, "chest", args("action", "take", "x", chestPos.getX(), "y", chestPos.getY(), "z", chestPos.getZ(), "items", takeItems));
		check(rTake.ok(), "專用伺服器 chest take 應成功：" + rTake.text());
		for (int i = 0; i < 80 && ctx.computeOnClient(mc -> Agent.get().tasks.hasActiveTask()); i++) ctx.waitTick();
		int inChestAfterTake = server.computeOnServer(s -> {
			if (!(s.overworld().getBlockEntity(chestPos) instanceof ChestBlockEntity be)) return -1;
			int n = 0;
			for (int i = 0; i < be.getContainerSize(); i++) {
				ItemStack st = be.getItem(i);
				if (st.is(Items.COBBLESTONE)) n += st.getCount();
			}
			return n;
		});
		check(inChestAfterTake == 4, "取出 4 個後伺服器箱子應剩 4 個圓石，實際=" + inChestAfterTake);

		// 3) 拉弓中途村民走進彈道線：專用伺服器下仍應停火零誤傷
		int[] ids = server.computeOnServer(s -> {
			var lvl = s.overworld();
			Skeleton skel = EntityTypes.SKELETON.create(lvl, EntitySpawnReason.COMMAND);
			skel.setPos(c.getX() + 12.5, c.getY(), c.getZ() + 0.5);
			skel.setNoAi(true);
			skel.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BOW));
			lvl.addFreshEntity(skel);
			Villager v = EntityTypes.VILLAGER.create(lvl, EntitySpawnReason.COMMAND);
			v.setPos(c.getX() + 6.5, c.getY(), c.getZ() + 4.5);
			v.setNoAi(true);
			lvl.addFreshEntity(v);
			return new int[]{skel.getId(), v.getId()};
		});
		ctx.waitTicks(6);
		CompletableFuture<McpTestClient.Result> shot = ai.callAsync("shoot", args("item", "bow", "target", String.valueOf(ids[0]), "count", 1));
		boolean moved = false;
		for (int i = 0; i < 80 && !shot.isDone(); i++) {
			ctx.waitTick();
			if (!moved && ctx.computeOnClient(mc -> mc.player.isUsingItem())) {
				moved = true;
				server.runOnServer(s -> {
					var e = s.overworld().getEntity(ids[1]);
					if (e != null) e.setPos(c.getX() + 6.5, c.getY(), c.getZ() + 0.5);
				});
			}
		}
		ctx.waitTicks(20);
		float[] villagerHp = server.computeOnServer(s -> {
			var e = (Villager) s.overworld().getEntity(ids[1]);
			return e == null ? new float[]{0, 20} : new float[]{e.getHealth(), e.getMaxHealth()};
		});
		check(moved, "應在拉弓中途移動村民進彈道線");
		check(villagerHp[0] == villagerHp[1], "拉弓中途受保護村民走進彈道應零誤傷，hp=" + villagerHp[0] + "/" + villagerHp[1]);
		server.runCommand("kill @e[type=!minecraft:player]");
		System.out.println("[ok] 專用伺服器生存確認延遲(放拆塊、箱子同步、拉弓中途護村民)通過");
	}

	/**
	 * 伺服器踢掉玩家後，等待中的 wait_events 立刻返回 disconnected，之後不接受動作。
	 * 簡化：用專用伺服器的 /kick 指令模擬斷線。
	 */
	private void disconnectedByKick(ClientGameTestContext ctx, McpTestClient ai, TestServerContext server) {
		Agent.get().events.drainAll();
		CompletableFuture<McpTestClient.Result> wait = ai.callAsync("wait_events", args("max_wait_sec", 60));
		ctx.waitTicks(5);
		server.runCommand("kick @a 測試：伺服器把玩家踢掉");
		for (int i = 0; i < 100 && !wait.isDone(); i++) ctx.waitTick();
		check(wait.isDone(), "斷線後 wait_events 沒有返回");
		String text = wait.join().text();
		check(text.contains("disconnected"), "應該收到 disconnected：" + text);
		var r = ai.call(ctx, "goto", args("x", 0, "y", 0, "z", 0));
		check(!r.ok() && "SESSION_ENDED".equals(r.code()), "斷線後不接受動作：" + r.text());
		System.out.println("[ok] 斷線：" + text.strip());
	}

	record Run(int ticks, double maxStep, int flyingTicks, double maxReach, int broken) {
		@Override
		public String toString() {
			return String.format("%d tick(%.1f 秒)，最大步幅 %.2f 格，飛行 %d tick%s",
				ticks, ticks / 20.0, maxStep, flyingTicks,
				broken > 0 ? String.format("，挖 %d 格(最遠 %.2f 格)", broken, maxReach) : "");
		}
	}

	static Run sample(ClientGameTestContext ctx, List<BlockPos> watch, int maxTicks) {
		Set<BlockPos> left = new HashSet<>(watch);
		Vec3 last = ctx.computeOnClient(mc -> mc.player.position());
		double maxStep = 0, maxReach = 0;
		int flying = 0, broken = 0, t = 0;
		while (t < maxTicks) {
			ctx.waitTick();
			t++;
			double[] m = ctx.computeOnClient(mc -> new double[]{mc.player.getX(), mc.player.getZ(), mc.player.getAbilities().flying ? 1 : 0,
				Agent.get().tasks.hasActiveTask() ? 1 : 0});
			double dx = m[0] - last.x, dz = m[1] - last.z;
			maxStep = Math.max(maxStep, Math.sqrt(dx * dx + dz * dz));
			last = new Vec3(m[0], 0, m[1]);
			if (m[2] == 1) flying++;
			for (BlockPos p : new ArrayList<>(left)) {
				double d = ctx.computeOnClient(mc -> mc.level.getBlockState(p).isAir() ? mc.player.getEyePosition().distanceTo(Vec3.atCenterOf(p)) : -1);
				if (d >= 0) {
					left.remove(p);
					broken++;
					maxReach = Math.max(maxReach, d);
				}
			}
			if (m[3] == 0) break;
		}
		return new Run(t, maxStep, flying, maxReach, broken);
	}

	static Run flyThenGoto(ClientGameTestContext ctx, McpTestClient ai, TestServerContext server, BlockPos to) {
		server.runCommand("execute as @a at @s run tp @s ~ ~4 ~");
		ctx.waitTicks(1);
		ctx.runOnClient(mc -> {
			mc.player.getAbilities().flying = true;
			mc.player.onUpdateAbilities();
		});
		ctx.waitTicks(10);
		CORRECTIONS.set(0);
		check(ctx.computeOnClient(mc -> mc.player.getAbilities().flying), "測試前應該在飛");
		// wait_sec=0：開始後馬上回來，一個 tick 一個 tick 取樣移動
		var r = ai.call(ctx, "goto", args("x", to.getX(), "y", to.getY(), "z", to.getZ(), "range", 0, "wait_sec", 0));
		check(r.ok(), "goto 應該開始：" + r.text());
		Run run = sample(ctx, List.of(), TestKit.ticks(30));
		check(run.flyingTicks() <= 2, "開始移動後應該馬上落地，實際還飛了 " + run.flyingTicks() + " tick");
		check(run.maxStep() <= WALK_MAX_PER_TICK, "每 tick 的位移超過走路範圍：" + run);
		check(ctx.computeOnClient(mc -> mc.player.blockPosition().distManhattan(to)) <= 1, "應該走到 " + to.toShortString());
		return run;
	}

	static Run mineLogs(ClientGameTestContext ctx, McpTestClient ai, TestServerContext server, BlockPos base) {
		List<BlockPos> logs = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			logs.add(base.above(i));
			logs.add(base.offset(3, i, 2));
		}
		server.runOnServer(s -> {
			for (BlockPos p : logs) s.overworld().setBlock(p, Blocks.OAK_LOG.defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
		});
		ctx.waitTicks(10);
		double range = ctx.computeOnClient(mc -> mc.player.blockInteractionRange());
		var r = ai.call(ctx, "mine", args("block", "oak_log", "count", 6, "radius", 24, "wait_sec", 0));
		check(r.ok(), "mine 應該開始：" + r.text());
		check(r.text().contains("creative: broken blocks do not drop"), "事前檢查應該提醒創造模式不會掉落：" + r.text());
		Run run = sample(ctx, logs, TestKit.ticks(45));
		check(run.broken() == 6, "應該挖掉 6 格：" + run);
		check(run.maxReach() <= range + BLOCK_CENTER_TO_CORNER,
			"挖的時候離方塊太遠(" + run.maxReach() + " > " + range + "+" + String.format("%.3f", BLOCK_CENTER_TO_CORNER) + ")：" + run);
		check(run.maxStep() <= WALK_MAX_PER_TICK, "每 tick 的位移超過走路範圍：" + run);
		return run;
	}

	private static String xyz(BlockPos pos) {
		return TestKit.pos(pos).replace(' ', ',');
	}

	private static void checkToolText(String text) {
		check(!text.contains("/fill") && !text.contains("Baritone") && !text.contains("用指令"),
			"工具應回報遊戲結果而非實作細節：" + text);
	}
}
