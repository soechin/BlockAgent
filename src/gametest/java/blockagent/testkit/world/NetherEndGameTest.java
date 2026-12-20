package blockagent.testkit.world;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.core.portal.EndPortalPlanner;
import blockagent.core.portal.EyeTrack;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EndPortalFrameBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.placeRedBed;
import static blockagent.testkit.TestKit.untilDone;

/**
 * 地獄門、維度切換、終界之眼與終界門。
 * 地獄那組在超平坦世界：蓋門點火 → 一般走路不穿門 → 走進門到地獄 → 地獄的規矩 → 跨維度結束任務。
 * 終界那組在原版地形世界(要有要塞，超平坦沒有)：丟眼找要塞、地獄裡丟不出去、填門進終界。
 */
@SuppressWarnings("UnstableApiUsage")
public class NetherEndGameTest implements FabricClientGameTest {
	private static final int EYE_TEST_DIST = 1800;

	/** 這個世界的地獄之旅做到第幾步(換世界時歸零)。 */
	private int portalStep;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "NetherEndGameTest");
		try (var arena = suite.arena(k -> {
			portalStep = 0;
			BlockPos c = k.myPos();
			k.flatArena(c, 12);
			k.start();
			return c;
		})) {
			arena.test("dimension_events", this::dimensionEvents);
			arena.test("nether_scan_height", this::netherScanHeight);
			arena.test("nether_bed_refused", this::netherBedRefused);
			arena.test("build_portal", (k, c) -> portalTrip(k, c, 1));
			arena.continues("walk_around_portal", (k, c) -> portalTrip(k, c, 2));
			arena.continues("enter_portal", (k, c) -> portalTrip(k, c, 3));
			arena.continues("nether_rules", (k, c) -> portalTrip(k, c, 4));
			arena.continues("dimension_change_ends_task", (k, c) -> portalTrip(k, c, 5));
			arena.test("overworld_wart_protected", this::overworldWartProtected);
			arena.test("barter_piglin", this::barterPiglin);
		}
		try (var arena = suite.vanillaArena(k -> {
			k.cmd("difficulty peaceful");
			BlockPos c = surface(k, k.myPos().getX(), k.myPos().getZ());
			k.flatArena(c, 14);
			k.start();
			return c;
		}).afterEach((k, c) -> {
			k.ai.call(k.ctx, "stop");
			k.clearInventory();
			if (k.ctx.computeOnClient(mc -> mc.level == null || !mc.level.dimension().equals(Level.OVERWORLD))) {
				k.cmd("execute in minecraft:overworld run tp @p " + TestKit.pos(c));
				check(k.waitUntil(160, mc -> mc.level != null && mc.level.dimension().equals(Level.OVERWORLD)), "應回主世界");
			}
			k.flatArena(c, 14);
			k.agent().events.drainAll();
		})) {
			arena.test("eye_bearing", this::throwEyes);
			arena.test("nether_eye", this::netherEye);
			arena.test("end_portal", this::fillAndEnter);
		}
		suite.finish();
	}

	/** 地獄之旅的第 step 步；單跑後面的步驟時，先把前面的步驟做完。 */
	private void portalTrip(TestKit k, BlockPos c, int step) throws Exception {
		while (portalStep < step) {
			portalStep++;
			switch (portalStep) {
				case 1 -> buildPortal(k, c);
				case 2 -> walkAroundPortal(k, c);
				case 3 -> enterPortal(k);
				case 4 -> netherRules(k);
				case 5 -> dimensionChangeEndsTask(k, c);
				default -> throw new AssertionError("沒有第 " + portalStep + " 步");
			}
		}
	}

	/**
	 * 進出地獄送維度事件；地獄的 get_self 有傳送門冷卻、沒有天色；地獄墜落不倒水。
	 * 簡化：用 tp 進出地獄，不是走門；地獄裡的落腳處是伺服器在 y=87 鋪的石頭平台；墜落是 tp 到 10 格高。
	 */
	private void dimensionEvents(TestKit k, BlockPos returnTo) throws Exception {
		k.onServer(s -> {
			var nether = s.getLevel(Level.NETHER);
			nether.getChunk(0, 0);
			for (BlockPos p : BlockPos.betweenClosed(-2, 87, -2, 3, 100, 3)) {
				nether.setBlock(p, (p.getY() == 87 ? Blocks.STONE : Blocks.AIR).defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
			}
			placeRedBed(nether, new BlockPos(0, 88, 1));
		});
		k.agent().events.drainAll();
		k.cmd("execute in minecraft:the_nether run tp @p 0.5 88 0.5");
		check(k.waitUntil(160, mc -> mc.level != null && mc.level.dimension().equals(Level.NETHER)), "未抵達地獄");
		String events = k.eventsUntil("dimension_changed:", 6);
		check(events.contains("dim=minecraft:the_nether"), "應送出維度事件：" + events);
		var self = k.ai.call(k.ctx, "get_self");
		check(self.text().contains("portal_cooldown=") && !self.text().contains("time="), "地獄應顯示冷卻並省略天色：" + self.text());
		k.give("minecraft:water_bucket", 1);
		int mark = java.nio.file.Files.readAllLines(k.agent().log.file()).size();
		k.cmd("execute in minecraft:the_nether run tp @p 0.5 98 0.5");
		check(k.waitUntil(60, mc -> mc.player.getY() > 92)
			&& k.waitUntil(100, mc -> mc.level.dimension().equals(Level.NETHER) && mc.player.getY() < 89 && mc.player.onGround()),
			"地獄測試角色應留在地獄並完成墜落");
		check(java.nio.file.Files.readAllLines(k.agent().log.file()).stream().skip(mark).noneMatch(line -> line.contains("fall_start"))
			&& k.ctx.computeOnClient(mc -> mc.player.getInventory().countItem(Items.WATER_BUCKET) == 1),
			"地獄墜落時應保留水桶，並且不觸發倒水反射");
		k.cmd("execute in minecraft:overworld run tp @p " + TestKit.pos(returnTo));
		check(k.waitUntil(160, mc -> mc.level != null && mc.level.dimension().equals(Level.OVERWORLD)), "未返回主世界");
		check(k.eventsUntil("dimension_changed:", 6).contains("dim=minecraft:overworld"), "應送出返回主世界的維度事件");
		k.clearInventory();
		System.out.println("[ok] 維度切換、地獄床保護與水桶反射停用");
	}

	/** 平台與單個地獄磚標記用來固定側偏和高差；掃描讀取真實客戶端區塊。 */
	private void netherScanHeight(TestKit k, BlockPos returnTo) {
		BlockPos marker = new BlockPos(50, 118, 70);
		k.onServer(s -> {
			var level = s.getLevel(Level.NETHER);
			level.getChunk(marker);
			level.setBlockAndUpdate(marker, Blocks.NETHER_BRICKS.defaultBlockState());
			for (BlockPos stop : List.of(new BlockPos(0, 73, 0), new BlockPos(50, 100, 0))) {
				level.getChunk(stop);
				for (BlockPos p : BlockPos.betweenClosed(stop.offset(-1, -1, -1), stop.offset(1, 2, 1))) {
					level.setBlockAndUpdate(p, (p.getY() < stop.getY() ? Blocks.OBSIDIAN : Blocks.AIR).defaultBlockState());
				}
			}
		});
		try {
			k.cmd("execute in minecraft:the_nether run tp @p 0.5 73 0.5");
			check(k.waitUntil(160, mc -> mc.level.dimension().equals(Level.NETHER) && mc.level.isLoaded(marker)), "高處標記的區塊應已載入");
			var request = args("type", "nether_bricks", "radius", 96, "min_y", marker.getY(), "max_y", marker.getY());
			var miss = k.ai.call(k.ctx, "find_blocks", request);
			check(!miss.ok() && miss.text().contains("change height or scan laterally"), "球形距離大於 96 時應提示補掃：" + miss.text());
			k.cmd("execute in minecraft:the_nether run tp @p 50.5 100 0.5");
			check(k.waitUntil(80, mc -> mc.player.getBlockX() == 50 && mc.level.isLoaded(marker)), "應抵達高處的補掃站");
			var found = k.ai.call(k.ctx, "find_blocks", request);
			check(found.ok() && found.text().contains("50,118,70"), "換高度後應掃到同一標記：" + found.text());
		} finally {
			k.cmd("execute in minecraft:overworld run tp @p " + TestKit.pos(returnTo));
			check(k.waitUntil(160, mc -> mc.level.dimension().equals(Level.OVERWORLD)), "應回到共享主世界");
		}
	}

	/**
	 * 地獄的床不能睡(會爆炸)。
	 * 簡化：用 tp 去地獄；平台和床由伺服器直接放。
	 */
	private void netherBedRefused(TestKit k, BlockPos returnTo) {
		k.onServer(s -> {
			var nether = s.getLevel(Level.NETHER);
			nether.getChunk(0, 0);
			for (BlockPos p : BlockPos.betweenClosed(-2, 87, -2, 3, 100, 3)) {
				nether.setBlock(p, (p.getY() == 87 ? Blocks.STONE : Blocks.AIR).defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
			}
			placeRedBed(nether, new BlockPos(0, 88, 1));
		});
		k.agent().events.drainAll();
		k.cmd("execute in minecraft:the_nether run tp @p 0.5 88 0.5");
		check(k.waitUntil(160, mc -> mc.level != null && mc.level.dimension().equals(Level.NETHER)), "未抵達地獄");
		BlockPos bed = new BlockPos(0, 88, 1);
		boolean seen = k.waitUntil(100, mc -> mc.level.getBlockState(bed).is(net.minecraft.tags.BlockTags.BEDS));
		if (!seen) {
			// 分辨是區塊還沒送到客戶端，還是送到了卻沒有床
			String client = k.ctx.computeOnClient(mc -> "client_chunk_loaded=" + mc.level.isLoaded(bed) + " client_block=" + mc.level.getBlockState(bed)
				+ " player=" + blockagent.game.Fmt.exact(mc.player.position()) + " on_ground=" + mc.player.onGround());
			String server = k.server.computeOnServer(s -> "server_block=" + s.getLevel(Level.NETHER).getBlockState(bed)
				+ " server_player=" + blockagent.game.Fmt.exact(k.me(s).position()));
			check(false, "客戶端沒載入地獄的床：" + client + " " + server);
		}
		var sleep = k.ai.call(k.ctx, "sleep", args("x", 0, "y", 88, "z", 1));
		k.expectError(sleep, "INVALID_ARGUMENT", "地獄的床不能使用");
		check(sleep.reason().contains("safely"), "應為維度規則拒絕：" + sleep.text());
		var use = k.ai.call(k.ctx, "use_block", args("x", 0, "y", 88, "z", 1));
		k.expectError(use, "RULE_PROTECTED_BLOCK", "一般右鍵也不能引爆地獄的床");
		k.ctx.waitTicks(TestKit.ticks(1));
		check(k.server.computeOnServer(s -> s.getLevel(Level.NETHER).getBlockState(new BlockPos(0, 88, 1)).is(Blocks.BED.red())),
			"被拒絕後床應完好");
		k.cmd("execute in minecraft:overworld run tp @p " + TestKit.pos(returnTo));
		check(k.waitUntil(160, mc -> mc.level != null && mc.level.dimension().equals(Level.OVERWORLD)), "未返回主世界");
		System.out.println("[ok] 地獄的床拒絕使用");
	}

	private static boolean blockIs(TestKit k, BlockPos p, net.minecraft.world.level.block.Block b) {
		return k.ctx.computeOnClient(mc -> mc.level.getBlockState(p).is(b));
	}

	/**
	 * 缺黑曜石回 MISSING_MATERIALS；補齊後蓋好 10 格框、墊 4 角、點火，門亮起來。
	 * 簡化：平地；材料剛好夠，用指令給。
	 */
	private void buildPortal(TestKit k, BlockPos c) {
		k.give("minecraft:obsidian", 9);
		k.give("minecraft:cobblestone", 4);
		k.give("minecraft:flint_and_steel", 1);
		BlockPos origin = c.offset(3, 0, -1);
		var build = args("action", "build", "x", origin.getX(), "y", origin.getY(), "z", origin.getZ(), "axis", "z", "wait_sec", 60);
		k.expectError(k.ai.call(k.ctx, "portal", build), "MISSING_MATERIALS", "只有 9 個黑曜石");
		k.give("minecraft:obsidian", 1);
		String r = untilDone(k, k.ai.call(k.ctx, "portal", build), 90);
		check(r.contains("lit=true"), "應蓋好並點燃傳送門：" + r);
		check(blockIs(k, origin.offset(0, 1, 1), Blocks.NETHER_PORTAL) && blockIs(k, origin.offset(0, 3, 2), Blocks.NETHER_PORTAL),
			"門裡應是傳送門方塊");
		check(blockIs(k, origin, Blocks.COBBLESTONE) && blockIs(k, origin.offset(0, 4, 3), Blocks.COBBLESTONE),
			"角落應墊圓石");
		check(k.ctx.computeOnClient(mc -> mc.player.getInventory().countItem(Items.OBSIDIAN) == 0), "10 個黑曜石都用在框上");
		System.out.println("[ok] 蓋門、墊角、點火");
	}

	/**
	 * 一般 goto 的直線剛好穿過傳送門，Baritone 要繞過去，不能誤傳到地獄。
	 * 簡化：平地，門就擋在直線上，兩側是空地。
	 */
	private void walkAroundPortal(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c.offset(0, 0, 1)));
		k.ctx.waitTicks(5);
		BlockPos target = c.offset(7, 0, 1);
		String r = untilDone(k, k.ai.call(k.ctx, "goto", args("x", target.getX(), "y", target.getY(), "z", target.getZ(), "wait_sec", 30)), 40);
		check(r.contains("arrived=") && k.ctx.computeOnClient(mc -> mc.level.dimension().equals(Level.OVERWORLD)),
			"goto 應繞過傳送門走到另一邊：" + r);
		System.out.println("[ok] 一般走路不穿過傳送門");
	}

	/**
	 * portal enter 走進門、站到換維度，結果帶抵達點與對應座標。
	 * 簡化：門就是剛蓋好、在身邊的那座，平地。
	 */
	private void enterPortal(TestKit k) {
		String r = untilDone(k, k.ai.call(k.ctx, "portal", args("action", "enter", "wait_sec", 40)), 60);
		check(r.contains("dim=the_nether") && r.contains("linked_xz=") && r.contains("from=overworld"),
			"應進入地獄並回報對應座標：" + r);
		check(k.waitUntil(40, mc -> mc.level.dimension().equals(Level.NETHER)), "客戶端應在地獄");
		System.out.println("[ok] 走進傳送門到地獄");
	}

	/**
	 * 地獄出口門框不能拆；地獄裡不報黑暗；地獄疙瘩算天然、mine 採得到。
	 * 簡化：平台是伺服器在地獄蓋的地獄岩盒子，地獄疙瘩直接放成熟的。
	 */
	private void netherRules(TestKit k) {
		k.ctx.waitTicks(10);
		BlockPos frame = k.ctx.computeOnClient(mc -> {
			BlockPos me = mc.player.blockPosition();
			BlockPos best = null;
			for (BlockPos p : BlockPos.betweenClosed(me.offset(-4, -3, -4), me.offset(4, 4, 4))) {
				if (!mc.level.getBlockState(p).is(Blocks.OBSIDIAN)) continue;
				boolean nextToPortal = false;
				for (Direction d : Direction.values()) nextToPortal |= mc.level.getBlockState(p.relative(d)).is(Blocks.NETHER_PORTAL);
				if (nextToPortal && mc.player.isWithinBlockInteractionRange(p, 0.0)) best = p.immutable();
			}
			return best;
		});
		check(frame != null, "地獄出口附近應找得到門框黑曜石");
		k.give("minecraft:diamond_pickaxe", 1);
		k.expectError(k.ai.call(k.ctx, "break_block", args("x", frame.getX(), "y", frame.getY(), "z", frame.getZ())),
			"RULE_PROTECTED_BLOCK", "地獄生成的門框不能拆");

		// 封閉平台：暗處、有地獄疙瘩(成熟)長在靈魂沙上
		k.onServer(s -> {
			var nether = s.getLevel(Level.NETHER);
			nether.getChunk(0, 0);
			for (BlockPos p : BlockPos.betweenClosed(-4, 86, -4, 4, 92, 4)) {
				boolean shell = Math.abs(p.getX()) == 4 || Math.abs(p.getZ()) == 4 || p.getY() == 86 || p.getY() == 92;
				nether.setBlock(p, (shell || p.getY() == 87 ? Blocks.NETHERRACK : Blocks.AIR).defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
			}
			nether.setBlock(new BlockPos(2, 87, 0), Blocks.SOUL_SAND.defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
			nether.setBlock(new BlockPos(2, 88, 0), Blocks.NETHER_WART.defaultBlockState().setValue(NetherWartBlock.AGE, 3), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
		});
		k.cmd("execute in minecraft:the_nether run tp @p -1.5 88 0.5");
		k.ctx.waitTicks(10);
		k.agent().events.drainAll();
		k.ctx.waitTicks(100);
		String events = k.ai.call(k.ctx, "wait_events", args("max_wait_sec", 1)).text();
		check(!events.contains("low_light"), "地獄沒有天空光，不該報黑暗：" + events);
		String r = untilDone(k, k.ai.call(k.ctx, "mine", args("block", "nether_wart", "count", 1, "radius", 8, "wait_sec", 30)), 40);
		check(k.ctx.computeOnClient(mc -> mc.player.getInventory().countItem(Items.NETHER_WART) >= 1),
			"地獄裡的地獄疙瘩應採得到：" + r);
		System.out.println("[ok] 門框保護、地獄不報黑暗、採到地獄疙瘩");
	}

	/**
	 * 任務進行中被傳到別的維度，任務結束並說明原因。
	 * 簡化：換維度是 /tp 直接傳回主世界，不是走門。
	 */
	private void dimensionChangeEndsTask(TestKit k, BlockPos c) {
		k.agent().events.drainAll();
		// 省略 y 避免猜中地獄半空中的座標在跨維度前就由目標預檢秒回無路
		var r = k.ai.call(k.ctx, "goto", args("x", 60, "z", 0, "wait_sec", 0));
		check(r.ok(), "goto 應能開始：" + r.text());
		k.cmd("execute in minecraft:overworld run tp @p " + TestKit.pos(c));
		check(k.waitUntil(160, mc -> mc.level.dimension().equals(Level.OVERWORLD)), "未返回主世界");
		String events = TestKit.untilEnds(k, r.text(), 8);
		check(events.contains("another dimension"), "跨維度應結束任務：" + events);
		check(events.contains("task_failed: task=goto") && events.contains("code=INTERRUPTED"), "舊目標應回報中斷 " + events);
		k.ctx.waitTicks(20);
		check(k.ctx.computeOnClient(mc -> !k.agent().tasks.hasActiveTask() && !mc.options.keyUp.isDown()
			&& !mc.options.keyAttack.isDown() && !mc.options.keyUse.isDown()), "切換後不應繼續控制移動或互動");
		check(k.server.computeOnServer(s -> k.me(s).blockPosition().equals(c)), "切換後不能繼續走向上一維度的目標");
		k.clearInventory();
		System.out.println("[ok] 跨維度結束任務");
	}

	/**
	 * 主世界的地獄疙瘩是別人種的，不能拆。
	 * 簡化：地獄疙瘩和靈魂沙是伺服器直接放的(算別人的)。
	 */
	private void overworldWartProtected(TestKit k, BlockPos c) {
		if (k.ctx.computeOnClient(mc -> !mc.level.dimension().equals(Level.OVERWORLD))) {
			k.cmd("execute in minecraft:overworld run tp @p " + TestKit.pos(c));
			check(k.waitUntil(160, mc -> mc.level.dimension().equals(Level.OVERWORLD)), "沒回到主世界");
		}
		BlockPos wart = c.offset(-2, 0, 0);
		k.setBlock(wart.below(), Blocks.SOUL_SAND.defaultBlockState());
		k.setBlock(wart, Blocks.NETHER_WART.defaultBlockState().setValue(NetherWartBlock.AGE, 3));
		try {
			k.ctx.waitTicks(5);
			k.expectError(k.ai.call(k.ctx, "break_block", args("x", wart.getX(), "y", wart.getY(), "z", wart.getZ())),
				"RULE_PROTECTED_BLOCK", "主世界的地獄疙瘩不能拆");
			System.out.println("[ok] 主世界的地獄疙瘩受保護");
		} finally {
			k.setBlock(wart, Blocks.AIR.defaultBlockState());
			k.setBlock(wart.below(), Blocks.STONE.defaultBlockState());
		}
	}

	/**
	 * 跟豬布林以物易物：沒金甲可穿直接拒絕；背包有金頭盔就自己先穿上，再把 2 個金錠一個一個給牠、撿回回禮，
	 * 要 3 個卻只有 2 個時換完 2 個說明金錠用完。全程不打豬布林，換完再看一陣子牠也沒生氣。
	 * 簡化：在地獄用伺服器圍一間地獄岩小房間，只放一隻拿金劍的成年豬布林(弩會讓還沒穿金甲前的空檔變成遠程威脅)，
	 * 金錠和頭盔用指令給；用 tp 進出地獄。實玩時旁邊可能還有別的豬布林搶回禮。
	 */
	private void barterPiglin(TestKit k, BlockPos returnTo) {
		var before = k.difficulty();
		k.difficulty("normal");
		k.onServer(s -> {
			var nether = s.getLevel(Level.NETHER);
			nether.getChunk(4, 0);
			for (BlockPos p : BlockPos.betweenClosed(58, 87, -6, 72, 92, 6)) {
				boolean shell = p.getY() == 87 || p.getY() == 92 || p.getX() == 58 || p.getX() == 72 || p.getZ() == -6 || p.getZ() == 6;
				nether.setBlock(p, (shell ? Blocks.NETHERRACK : Blocks.AIR).defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
			}
		});
		int[] pid = {-1};
		try {
			k.cmd("execute in minecraft:the_nether run tp @p 60.5 88 0.5");
			check(k.waitUntil(160, mc -> mc.level != null && mc.level.dimension().equals(Level.NETHER)), "未抵達地獄");
			// 房間是伺服器剛挖的：等客戶端也看到人和豬布林之間是空的、腳下有地板，尋路才不會照舊的地形算
			check(k.waitUntil(TestKit.ticks(5), mc -> {
				for (int x = 61; x <= 67; x++) {
					if (!mc.level.getBlockState(new BlockPos(x, 88, 0)).isAir()
						|| !mc.level.getBlockState(new BlockPos(x, 87, 0)).is(Blocks.NETHERRACK)) return false;
				}
				return true;
			}), "客戶端沒看到地獄的小房間");
			k.give("gold_ingot", 2);
			k.ctx.waitTicks(4);
			var noArmor = k.ai.call(k.ctx, "barter", args("count", 1));
			k.expectError(noArmor, "MISSING_MATERIALS", "沒有金甲可穿應直接拒絕");
			check(noArmor.reason().contains("gold armor"), "應說明要穿金甲：" + noArmor.text());

			k.give("golden_helmet", 1);
			k.give("cobblestone", 16);
			pid[0] = k.server.computeOnServer(s -> {
				var nether = s.getLevel(Level.NETHER);
				var pg = net.minecraft.world.entity.EntityTypes.PIGLIN.spawn(nether, new BlockPos(67, 88, 0),
					net.minecraft.world.entity.EntitySpawnReason.COMMAND);
				pg.setBaby(false);
				pg.setPersistenceRequired();
				pg.setItemSlot(net.minecraft.world.entity.EquipmentSlot.MAINHAND, new net.minecraft.world.item.ItemStack(Items.GOLDEN_SWORD));
				return pg.getId();
			});
			check(k.waitUntil(40, mc -> mc.level.getEntity(pid[0]) != null), "客戶端沒看到豬布林");
			String r = untilDone(k, k.ai.call(k.ctx, "barter", args("count", 3)), 60);
			System.out.println("[barter_piglin] " + r);
			// 頭盔可能是交易自己穿的(回報 wore=)，也可能是豬布林一出現備戰就先穿上了；兩種都算，下面看伺服器上有沒有穿
			check(r.contains("given=2/3") && r.contains("stopped=out_of_gold") && !r.contains("got=none"),
				"應給完 2 個金錠並撿到回禮：" + r);
			check(!r.contains("left_on_ground="), "回禮應全部撿回：" + r);
			k.ctx.waitTicks(TestKit.ticks(3));
			check(k.server.computeOnServer(s -> {
				var p = k.me(s);
				return p.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.HEAD).is(Items.GOLDEN_HELMET)
					&& p.getInventory().countItem(Items.GOLD_INGOT) == 0;
			}), "伺服器端應穿著金頭盔、金錠用完");

			k.give("gold_ingot", 2);
			var started = k.ai.call(k.ctx, "barter", args("target", pid[0], "count", 2, "wait_sec", 0));
			check(started.ok(), "應開始新的以物易物：" + started.text());
			boolean markedDrops = false;
			for (int tick = 0; tick < TestKit.ticks(20) && !markedDrops; tick++) {
				markedDrops = k.server.computeOnServer(s -> {
					var level = s.getLevel(Level.NETHER);
					var drops = level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, k.me(s).getBoundingBox().inflate(14));
					drops.forEach(net.minecraft.world.entity.item.ItemEntity::setNeverPickUp);
					return !drops.isEmpty();
				});
				if (!markedDrops) k.ctx.waitTicks(1);
			}
			if (!markedDrops) {
				throw new AssertionError("應在原版回禮的撿取延遲中鎖住回禮：" + k.ai.call(k.ctx, "get_task").text()
					+ "\n" + k.ai.call(k.ctx, "wait_events", args("max_wait_sec", 0)).text());
			}
			String stopped = TestKit.untilEnds(k, started.text(), 20);
			check(stopped.contains("given=1/2") && stopped.contains("stopped=loot_left_behind") && stopped.contains("left_on_ground="),
				"回禮撿不回時應停止，不能再付金錠：" + stopped);
			check(k.server.computeOnServer(s -> k.me(s).getInventory().countItem(Items.GOLD_INGOT) == 1),
				"第二個金錠應留在背包");

			check(k.server.computeOnServer(s -> s.getLevel(Level.NETHER).getEntity(pid[0]) instanceof net.minecraft.world.entity.monster.piglin.Piglin pg
				&& pg.getHealth() == pg.getMaxHealth() && !pg.isAggressive()), "豬布林應毫髮無傷、也沒生氣");
			System.out.println("[ok] 豬布林以物易物(先穿金甲、金錠用完停下、不傷豬布林)");
		} finally {
			k.onServer(s -> {
				var nether = s.getLevel(Level.NETHER);
				var pg = nether.getEntity(pid[0]);
				if (pg != null) pg.discard();
				// 鎖住撿不回的回禮會留在地上；不清掉的話，同一個世界再跑一次時會被當成新的回禮
				nether.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
					new net.minecraft.world.phys.AABB(58, 87, -6, 73, 93, 7)).forEach(net.minecraft.world.entity.Entity::discard);
			});
			k.clearInventory();
			k.cmd("execute in minecraft:overworld run tp @p " + TestKit.pos(returnTo));
			check(k.waitUntil(160, mc -> mc.level != null && mc.level.dimension().equals(Level.OVERWORLD)), "未返回主世界");
			k.cmd("difficulty " + before.getSerializedName());
		}
	}

	private static BlockPos surface(TestKit k, int x, int z) {
		// 還沒生成的區塊 getHeight 會回最低高度，先把區塊生成出來
		return k.server.computeOnServer(s -> {
			s.overworld().getChunk(x >> 4, z >> 4);
			return new BlockPos(x, s.overworld().getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z), z);
		});
	}

	private static String field(String text, String key) {
		Matcher m = Pattern.compile("\\b" + key + "=([^ \\n]+)").matcher(text);
		return m.find() ? m.group(1) : null;
	}

	private static int eyes(TestKit k) {
		return k.ctx.computeOnClient(mc -> mc.player.getInventory().countItem(Items.ENDER_EYE));
	}

	/**
	 * 方向和伺服器的要塞定位一致；第二次在 side 丟，交叉出的 est 落在要塞附近。
	 * 簡化：難度和平(沒有怪)；起點用 tp 傳到要塞約 1800 格外，再把周圍 14 格整平；第二次也是 tp 到 side，不是走過去。
	 */
	private void throwEyes(TestKit k, BlockPos spawn) {
		BlockPos far = k.server.computeOnServer(s -> s.overworld().findNearestMapStructure(StructureTags.EYE_OF_ENDER_LOCATED, spawn, 100, false));
		check(far != null, "測試世界應有要塞");
		// 實際遊玩時要塞常在 1500–2500 格外，從約 1800 格外開始丟。
		// 起點和 side 都要指向同一座要塞，不然測的是換要塞；沿著要塞四周找一個這樣的起點
		BlockPos c = null;
		for (int i = 0; i < 16 && c == null; i++) {
			double ang = Math.toRadians(i * 22.5);
			int cx = (int) Math.round(far.getX() + Math.sin(ang) * EYE_TEST_DIST), cz = (int) Math.round(far.getZ() - Math.cos(ang) * EYE_TEST_DIST);
			int[] sd = EyeTrack.side(new EyeTrack.Throw(cx, cz, EyeTrack.bearing(cx, cz, far.getX(), far.getZ())), EyeTrack.SIDE_DIST);
			boolean same = k.server.computeOnServer(s -> far.equals(s.overworld().findNearestMapStructure(StructureTags.EYE_OF_ENDER_LOCATED, new BlockPos(cx, 64, cz), 100, false))
				&& far.equals(s.overworld().findNearestMapStructure(StructureTags.EYE_OF_ENDER_LOCATED, new BlockPos(sd[0], 64, sd[1]), 100, false)));
			if (same) c = surface(k, cx, cz);
		}
		check(c != null, "找不到起點和 side 都指向同一座要塞的地方：要塞=" + far.toShortString());
		BlockPos start = c;
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(40);
		k.flatArena(c, 14);
		BlockPos stronghold = k.server.computeOnServer(s -> s.overworld().findNearestMapStructure(StructureTags.EYE_OF_ENDER_LOCATED, start, 100, false));
		double dist = Math.hypot(stronghold.getX() - c.getX(), stronghold.getZ() - c.getZ());
		k.give("minecraft:ender_eye", 4);
		String r = untilDone(k, k.ai.call(k.ctx, "use_item", args("item", "ender_eye")), 30);
		check(r.contains("task_done:") && r.contains("outcome="), "丟出去應回報結果：" + r);
		String bearing = field(r, "bearing");
		String side = field(r, "side");
		check(bearing != null && side != null && r.contains("dove=false"), "應有方向與 side：" + r);
		double expected = EyeTrack.bearing(c.getX(), c.getZ(), stronghold.getX(), stronghold.getZ());
		double diff = Math.abs(((Integer.parseInt(bearing) - expected) % 360 + 540) % 360 - 180);
		// 原版(26.3 javap EnderEyeItem、EyeOfEnder.signalTo/updateDeltaMovement)：眼睛從玩家的 x/z 出發，
		// 水平速度每 tick 都指向要塞的 BlockPos，所以水平路線是指向要塞的直線。誤差只來自模組把方位角四捨五入成整數(0.5°)，
		// 和起點：玩家站在 c 那格中央，離 c 的角落 0.71 格，這裡放寬成 1 格在這個距離下的角度。
		double tol = 0.5 + Math.toDegrees(Math.atan2(1, dist));
		check(diff <= tol, "方向應指向要塞：bearing=" + bearing + " 應約 " + String.format("%.2f", expected)
			+ " 差 " + String.format("%.2f", diff) + "° > " + String.format("%.2f", tol) + "° " + r);
		System.out.println("[ok] 丟眼回報方向 " + bearing + "°，outcome=" + field(r, "outcome"));

		String[] xz = side.split(",");
		BlockPos s2 = surface(k, Integer.parseInt(xz[0]), Integer.parseInt(xz[1]));
		k.cmd("tp @p " + TestKit.pos(s2));
		k.ctx.waitTicks(40);
		k.flatArena(s2, 14);
		k.ctx.waitTicks(20);
		String r2 = untilDone(k, k.ai.call(k.ctx, "use_item", args("item", "ender_eye")), 30);
		String est = field(r2, "est");
		check(est != null && field(r2, "est_nether") != null && r2.contains("memory_write"), "第二次應交叉出 est：" + r2);
		String[] e = est.split(",");
		double off = Math.hypot(Integer.parseInt(e[0]) - stronghold.getX(), Integer.parseInt(e[1]) - stronghold.getZ());
		System.out.println("[data] 距離 " + Math.round(dist) + " 格，est=" + est + " 要塞=" + stronghold.toShortString() + " 差 " + Math.round(off) + " 格");
		// 原版 EyeOfEnder.signalTo：離要塞水平 12 格內，眼睛直接飛向要塞(往下鑽)。est 在 12 格內，走到 est 再丟就會往下鑽；
		// 超過 12 格，到 est 丟出去只會再指一個方向，要再交叉一次
		check(off <= 12, "est 應在要塞 12 格內：est=" + est + " 要塞=" + stronghold.toShortString() + " 差 " + Math.round(off));
		System.out.println("[ok] 兩次交叉估出要塞，距離 " + Math.round(dist) + " 格，誤差 " + Math.round(off) + " 格");
		k.cmd("tp @p " + TestKit.pos(spawn));
		k.ctx.waitTicks(40);
	}

	/**
	 * 地獄沒有要塞，原版不丟也不扣眼睛，回 NOT_FOUND。
	 * 簡化：用 tp 去地獄；平台是伺服器蓋的地獄岩盒子。
	 */
	private void netherEye(TestKit k, BlockPos c) {
		k.give("minecraft:ender_eye", 1);
		k.onServer(s -> {
			var nether = s.getLevel(Level.NETHER);
			for (BlockPos p : BlockPos.betweenClosed(-3, 86, -3, 3, 91, 3)) {
				boolean shell = Math.abs(p.getX()) == 3 || Math.abs(p.getZ()) == 3 || p.getY() == 86 || p.getY() == 91;
				nether.setBlock(p, (shell ? Blocks.NETHERRACK : Blocks.AIR).defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
			}
		});
		k.cmd("execute in minecraft:the_nether run tp @p 0.5 87 0.5");
		check(k.waitUntil(100, mc -> mc.level.dimension().equals(Level.NETHER)), "應到地獄");
		k.ctx.waitTicks(10);
		String r = untilDone(k, k.ai.call(k.ctx, "use_item", args("item", "ender_eye")), 15);
		check(r.contains("task_failed:") && r.contains("NOT_FOUND"), "地獄丟眼睛應 NOT_FOUND：" + r);
		k.ctx.waitTicks(10);
		check(eyes(k) == 1, "眼睛不該被扣");
		System.out.println("[ok] 地獄丟不出去、不扣眼睛");
		k.cmd("execute in minecraft:overworld run tp @p " + TestKit.pos(c));
		check(k.waitUntil(100, mc -> mc.level.dimension().equals(Level.OVERWORLD)), "應回主世界");
	}

	/**
	 * 門框旁 build 拒絕；缺眼睛回缺料；fill 嵌滿亮門；enter 進終界。
	 * 簡化：終界門框用指令放在身邊的平地上，不是要塞裡生成的門框；眼睛直接給。
	 */
	private void fillAndEnter(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.ctx.waitTicks(20);
		BlockPos center = c.offset(5, 0, 0);
		// 原版門框朝內：北排朝南、南排朝北、西排朝東、東排朝西；先放 3 顆眼睛
		int i = 0;
		for (var cell : EndPortalPlanner.ring(center.getX(), center.getY(), center.getZ())) {
			BlockPos p = new BlockPos(cell.x(), cell.y(), cell.z());
			Direction f = cell.z() == center.getZ() - 2 ? Direction.SOUTH : cell.z() == center.getZ() + 2 ? Direction.NORTH
				: cell.x() == center.getX() - 2 ? Direction.EAST : Direction.WEST;
			k.setBlock(p, Blocks.END_PORTAL_FRAME.defaultBlockState().setValue(EndPortalFrameBlock.FACING, f)
				.setValue(EndPortalFrameBlock.HAS_EYE, i++ < 3));
		}
		k.ctx.waitTicks(5);
		k.give("minecraft:obsidian", 10);
		k.give("minecraft:cobblestone", 4);
		k.give("minecraft:flint_and_steel", 1);
		k.expectError(k.ai.call(k.ctx, "portal", args("action", "build")), "INVALID_ARGUMENT", "門框旁 build 不該蓋地獄門");
		k.give("minecraft:ender_eye", 8);
		k.expectError(k.ai.call(k.ctx, "portal", args("action", "fill")), "MISSING_MATERIALS", "9 個空門框只有 8 顆眼睛");
		k.give("minecraft:ender_eye", 1);
		String r = untilDone(k, k.ai.call(k.ctx, "portal", args("action", "fill", "wait_sec", 60)), 90);
		check(r.contains("lit=true") && r.contains("eyes=12/12"), "應嵌滿並亮門：" + r);
		check(k.ctx.computeOnClient(mc -> mc.level.getBlockState(center).is(Blocks.END_PORTAL)), "門心應是終界門");
		check(eyes(k) == 0, "9 顆眼睛都用掉");
		String s = k.ai.call(k.ctx, "get_surroundings", args()).text();
		check(s.contains("end_portal_frame") && s.contains("eyes=12/12"), "周圍環境應列出門框與眼睛數：" + s);
		System.out.println("[ok] build 防呆、缺眼缺料、fill 亮門");

		String e = untilDone(k, k.ai.call(k.ctx, "portal", args("action", "enter", "wait_sec", 40)), 60);
		check(e.contains("dim=the_end") && e.contains("from=overworld"), "應進入終界：" + e);
		check(k.waitUntil(100, mc -> mc.level.dimension().equals(Level.END)), "客戶端應在終界");
		System.out.println("[ok] 走進終界門到終界");
	}
}
