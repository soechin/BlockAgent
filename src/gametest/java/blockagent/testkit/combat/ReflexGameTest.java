package blockagent.testkit.combat;

import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.scan.DangerZones;
import blockagent.core.combat.Posture;
import blockagent.core.Survival;
import blockagent.game.reflex.Reflexes;
import blockagent.game.tasks.move.GotoTask;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Files;
import java.util.List;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.alive;
import static blockagent.testkit.TestKit.anyReflex;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.review;
import static blockagent.testkit.TestKit.fmtD;
import static blockagent.testkit.TestKit.gearUp;
import static blockagent.testkit.TestKit.gotoArgs;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.nearestGroupMob;
import static blockagent.testkit.TestKit.since;
import static blockagent.testkit.TestKit.summaries;
import static blockagent.testkit.TestKit.waitFor;
import static blockagent.testkit.TestKit.waitLog;

/**
 * 反射：進食、墜落、自衛、避岩漿；戰鬥場地裡的撤退(依難度、隔牆、轉角、掩體、遠距)、脫身後接回任務、躲點燃的 TNT。
 * 在超平坦平地上製造狀況，從遊戲狀態、事件和 ActionLog 驗證。
 */
@SuppressWarnings("UnstableApiUsage")
public class ReflexGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "ReflexGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 16);
			k.start();
			return c;
		}).afterEach((k, c) -> k.cleanUp(c, 16))) {
			arena.test("eat_picks_food", (k, c) -> eatReflex(k));
			arena.test("eat_while_walking", this::eatWhileWalking);
			arena.test("eat_pauses_digging_walk", this::eatPausesDiggingWalk);
			arena.test("eat_blocks_task_hands", (k, _) -> eatBlocksTaskHands(k));
			arena.test("totem_refill", this::totemRefill);
			arena.test("totem_unequip", (k, _) -> totemUnequip(k));
			arena.test("gaze_avoid_enderman", this::gazeAvoidEnderman);
			arena.test("fall_keeps_task", this::fallKeepsTask);
			arena.test("self_defense_picks_drops", this::selfDefenseCollectsNearbyDrops);
			arena.test("lava_avoid_gives_up", this::lavaAvoidGivesUp);
			arena.test("lava_avoid_no_path", this::lavaAvoidNoPath);
			arena.test("lava_avoid_escapes_pool", this::lavaAvoidEscapesPool);
			arena.test("extinguish_small_fire", this::extinguishSmallFire);
		}
		// 收拾時停不下來：用還在吃的進食反射模擬，下一個情境要換新世界
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 16);
			k.start();
			return c;
		}).settleWithin(SIMULATED_SETTLE_TICKS)) {
			arena.test("settle_timeout_leaves_reflex", (k, _) -> leaveEatReflexRunning(k));
			arena.test("settle_timeout_new_world", (k, _) -> settleTimeoutDiscardsWorld(k, arena.lastSettleTimeout));
		}
		// 戰鬥場地(耗時，-PtestOnly 列了這個類別、給了 -PtestCase 或 -PcombatTest=true 才跑)
		try (var arena = suite.optInFightArena()) {
			arena.test("difficulty_safety", (k, c) -> difficultyRetreat(k, c));
			arena.test("resume_home", (k, c) -> resumeHomeAfterEscaping(k, c, ShooterBehavior.STILL));
			arena.test("resume_home_pursuit", (k, c) -> resumeHomeAfterEscaping(k, c, ShooterBehavior.PURSUE));
			arena.test("resume_home_moved", (k, c) -> resumeHomeAfterEscaping(k, c, ShooterBehavior.MOVE_INTO_ROUTE));
			arena.test("retreat", (k, c) -> retreatRecoversThenCancelsOnSecondRetreat(k, c));
			arena.test("retreat_wall", (k, c) -> retreatBehindWallDoesNotOscillate(k, c));
			arena.test("terrain_high", (k, c) -> elevatedArcherAndUnreachableCover(k, c));
			arena.test("cover_route", (k, c) -> retreatPrefersLessExposedRoute(k, c));
			arena.test("retreat_corner", (k, c) -> retreatAroundCorner(k, c));
			arena.test("lit_tnt", (k, c) -> runFromLitTnt(k, c));
			arena.test("ghast_far_retreat", (k, c) -> retreatFromFarGhast(k, c));
		}
		suite.finish();
	}

	/** 模擬收拾逾時時只等的 tick 數(依據：原版吃一口要 32 tick，進食反射一開始，2 tick 內一定還沒吃完)。 */
	private static final int SIMULATED_SETTLE_TICKS = 2;
	/** 留下反射的那個情境用的世界，下一個情境拿來比對有沒有換新。 */
	private TestKit settleKit;

	/** 清理逾時的前半：進食反射開始吃就結束情境，收拾時停不下來。 */
	private void leaveEatReflexRunning(TestKit k) {
		k.clearInventory();
		k.give("minecraft:carrot", 10);
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(10));
		check(k.waitUntil(TestKit.ticks(5), mc -> k.agent().reflexes.active() == blockagent.game.reflex.Reflexes.Kind.EAT),
			"餓了應該觸發進食反射");
		settleKit = k;
		System.out.println("[ok] 進食反射還在吃就結束情境");
	}

	/** 清理逾時的後半：警告寫出情境、任務與反射，這個情境換了新世界，也沒有帶著上一個世界的反射。 */
	private void settleTimeoutDiscardsWorld(TestKit k, String warning) {
		check(settleKit != null, "要和 settle_timeout_leaves_reflex 一起跑，它留下停不下來的反射");
		check(warning != null && warning.startsWith("settle_timeout_leaves_reflex ") && warning.contains(" task=none task_id=0 ")
			&& warning.contains(" reflex=eat ") && warning.endsWith(" waited_ticks=" + SIMULATED_SETTLE_TICKS),
			"清理逾時應寫出情境、任務、反射與等待時間：" + warning);
		check(k != settleKit, "清理逾時的世界不該給下一個情境沿用");
		check(k.agent().reflexes.active() == null, "新世界不該帶著上一個世界的反射：" + k.agent().reflexes.active());
		System.out.println("[ok] 清理逾時：" + warning + "，下一個情境換了新世界");
	}

	/**
	 * 進食反射：飢餓度 10、身上有 1 塊腐肉和 10 根胡蘿蔔時吃胡蘿蔔，
	 * 不會因為結束條件改看腐肉的數量而每 2 tick 開始又中止。
	 * 簡化：飢餓度用指令直接設成 10；沒有怪、沒有任務在跑，只有進食反射自己。
	 */
	private void eatReflex(TestKit k) throws Exception {
		k.clearInventory();
		k.give("minecraft:rotten_flesh", 1);
		k.give("minecraft:carrot", 10);
		k.ctx.waitTicks(5);
		var logFile = k.agent().log.file();
		long before = Files.readAllLines(logFile).stream().filter(l -> l.contains("eat_start")).count();
		check(k.ai.call(k.ctx, "set_reflex", args("name", "eat", "enabled", false)).ok(), "應可關閉進食反射");
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(10));
		// 先等客戶端看到飢餓度掉下來，不然一開始就以為吃飽了
		check(k.waitUntil(40, mc -> mc.player.getFoodData().getFoodLevel() <= 10), "客戶端沒收到飢餓度變化");
		try {
			check(k.ai.call(k.ctx, "list_reflexes").text().contains("eat=off"), "應回讀到關閉狀態");
			k.ctx.waitTicks(TestKit.ticks(3));
			check(k.server.computeOnServer(s -> blockagent.game.Inv.count(k.me(s), net.minecraft.world.item.Items.CARROT) == 10)
				&& Files.readAllLines(logFile).stream().filter(l -> l.contains("eat_start")).count() == before,
				"關閉時不可發起進食或消耗食物");
		} finally {
			check(k.ai.call(k.ctx, "set_reflex", args("name", "eat", "enabled", true)).ok(), "應能重新啟用進食");
		}
		check(k.ai.call(k.ctx, "list_reflexes").text().contains("eat=on"), "應回讀到啟用狀態");
		check(k.waitUntil(300, mc -> mc.player.getFoodData().getFoodLevel() >= 15), "進食反射沒有把飢餓度吃回來");
		k.ctx.waitTicks(10);
		long starts = Files.readAllLines(logFile).stream().filter(l -> l.contains("eat_start")).count() - before;
		int carrots = k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, net.minecraft.world.item.Items.CARROT));
		int flesh = k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, net.minecraft.world.item.Items.ROTTEN_FLESH));
		check(flesh == 1, "飢餓度還高時不應該吃腐肉");
		check(carrots < 10, "應該吃了胡蘿蔔");
		check(starts <= (10 - carrots) + 1, "進食反射反覆開始又中止：開始 " + starts + " 次，只吃了 " + (10 - carrots) + " 根胡蘿蔔");
		k.clearInventory();
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(20));
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		System.out.println("[ok] 進食反射吃了 " + (10 - carrots) + " 根胡蘿蔔，開始 " + starts + " 次");
	}

	/**
	 * 走路途中餓了：邊走邊吃，goto 沒有被暫停，人繼續往前，照樣走到。
	 * 簡化：飢餓度用指令直接設成 10；平地上直線走 26 格，沒有怪，路上不用挖也不用放方塊。
	 */
	private void eatWhileWalking(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c.west(13)));
		k.clearInventory();
		k.give("minecraft:carrot", 10);
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(20));
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		var walk = k.ai.call(k.ctx, "goto", TestKit.gotoArgs(c.east(13), 0));
		check(walk.ok(), "goto 無法啟動：" + walk.text());
		var task = k.agent().tasks.current();
		check(k.waitUntil(60, mc -> k.agent().nav.state().walking()), "goto 沒有起步");
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(10));
		check(k.waitUntil(100, mc -> k.agent().reflexes.active() == blockagent.game.reflex.Reflexes.Kind.EAT),
			"走路途中餓了應該觸發進食反射");
		double startX = k.ctx.computeOnClient(mc -> mc.player.getX());
		check(k.waitUntil(100, mc -> k.agent().reflexes.active() == null || k.agent().tasks.runningTask() != task),
			"進食反射沒有結束");
		check(k.ctx.computeOnClient(mc -> k.agent().tasks.runningTask() == task), "進食只用手，不應該暫停空著手走路的 goto");
		double walked = k.ctx.computeOnClient(mc -> mc.player.getX()) - startX;
		check(walked > 0.5, "吃的時候應該繼續往前走：只走了 " + walked + " 格");
		String events = TestKit.untilEnds(k, walk.text(), 20);
		check(events.contains("task_done:"), "goto 應該走到：" + events);
		check(events.contains("reflex=eat") && !events.contains("task_resumed="), "任務沒有被暫停，進食事件不該提到任務：" + events);
		int carrots = k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, net.minecraft.world.item.Items.CARROT));
		check(carrots < 10, "應該吃了胡蘿蔔");
		k.clearInventory();
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(20));
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		System.out.println("[ok] 邊走邊吃：吃的期間往前走了 " + String.format("%.1f", walked) + " 格，goto 沒有被暫停");
	}

	/**
	 * 要挖穿牆才走得出去時餓了：導航要用手，進食先暫停 goto，吃完再接著挖、走到。
	 * 簡化：飢餓度用指令直接設成 10；三面和屋頂是基岩，只剩東側一面地獄岩牆(天然方塊，導航可以拆)，空手挖；沒有怪。
	 */
	private void eatPausesDiggingWalk(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.clearInventory();
		k.give("minecraft:carrot", 10);
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(20));
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				k.setBlock(c.offset(dx, 2, dz), Blocks.BEDROCK.defaultBlockState());
				if (dx == 0 && dz == 0) continue;
				var wall = dx == 1 && dz == 0 ? Blocks.NETHERRACK.defaultBlockState() : Blocks.BEDROCK.defaultBlockState();
				k.setBlock(c.offset(dx, 0, dz), wall);
				k.setBlock(c.offset(dx, 1, dz), wall);
			}
		}
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		var walk = k.ai.call(k.ctx, "goto", TestKit.gotoArgs(c.east(4), 0));
		check(walk.ok(), "goto 無法啟動：" + walk.text());
		check(k.waitUntil(60, mc -> k.agent().nav.state().walking()), "goto 沒有起步");
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(10));
		String events = TestKit.untilEnds(k, walk.text(), 40);
		check(events.contains("task_done:"), "吃完應該接著挖穿牆走到：" + events);
		check(events.contains("reflex=eat") && events.contains("task_resumed="), "導航要用手時，進食應該先暫停 goto：" + events);
		int carrots = k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, net.minecraft.world.item.Items.CARROT));
		check(carrots < 10, "應該吃了胡蘿蔔");
		k.clearInventory();
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(20));
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		System.out.println("[ok] 要挖牆時進食先暫停 goto，吃完接著走到");
	}

	/**
	 * 與進食並行的任務走到要動手的那一步：手的出口把它擋下，任務暫停到吃完，再從第一步接著做完；那一口沒有被打斷。
	 * 簡化：任務是測試自己寫的兩步(不用身體地等到進食反射開始，再把泥土拿到手上)；飢餓度用指令直接設成 10；沒有怪。
	 */
	private void eatBlocksTaskHands(TestKit k) {
		k.clearInventory();
		k.give("minecraft:carrot", 10);
		k.give("minecraft:dirt", 1);
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(20));
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		boolean[] sawEating = {false};
		int[] reached = {0};
		int[] held = {0};
		var task = new blockagent.game.tasks.Task(k.agent().kit, "test_wait_then_hold") {
			@Override
			public String describe() {
				return "測試";
			}

			@Override
			public String progress() {
				return "held=" + held[0];
			}

			@Override
			protected blockagent.game.step.Step flow(net.minecraft.client.Minecraft mc) {
				return blockagent.game.step.Steps.seq(
					blockagent.game.step.Steps.using(() -> blockagent.core.body.Channel.NONE, blockagent.game.step.Wait.until(_ -> {
						sawEating[0] |= k.agent().reflexes.active() == Reflexes.Kind.EAT;
						return sawEating[0];
					})),
					blockagent.game.step.Steps.run(m -> {
						reached[0]++;
						k.agent().hands.hold(m, stack -> stack.is(net.minecraft.world.item.Items.DIRT));
						held[0]++;
					}));
			}
		};
		var started = k.ctx.computeOnClient(mc -> k.agent().tasks.start(task, false, ""));
		check(started.isOk(), "測試任務無法啟動：" + started.text());
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(10));
		String events = TestKit.untilEnds(k, started.text(), 20);
		check(events.contains("task_done:"), "吃完後任務應該接著做完：" + events);
		check(events.contains("reflex=eat") && events.contains("task_resumed="), "任務要動手時應該被暫停到吃完：" + events);
		check(reached[0] == 2 && held[0] == 1, "第一次動手應該被擋下、吃完後才拿得到：到達 " + reached[0] + " 次，拿到 " + held[0] + " 次");
		int carrots = k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, net.minecraft.world.item.Items.CARROT));
		check(carrots < 10, "那一口不該被任務打斷：胡蘿蔔還有 " + carrots + " 根");
		k.clearInventory();
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(20));
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		System.out.println("[ok] 任務要動手時被擋下，吃完才接著做");
	}

	/**
	 * 走路途中連受兩次致命傷：第一次靠副手的不死圖騰活下來，背包裡的另一顆馬上換到副手；
	 * 第二次靠補上的那顆再活一次，用完就沒得補。兩次都立刻送 totem_used。
	 * 簡化：致命傷用 /damage 直接打(generic 傷害，圖騰擋得住)，不是真的怪物或摔落。
	 */
	private void totemRefill(TestKit k, BlockPos c) {
		k.clearInventory();
		k.onServer(s -> {
			var p = k.me(s);
			p.setHealth(p.getMaxHealth());
			p.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.TOTEM_OF_UNDYING));
			// 放在主背包(不在快捷列)，確認不是只找快捷列
			p.getInventory().setItem(20, new ItemStack(Items.TOTEM_OF_UNDYING));
			p.getInventory().add(new ItemStack(Items.BREAD, 8));
		});
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		var go = k.ai.call(k.ctx, "goto", args("x", c.getX() + 12, "z", c.getZ() + 12));
		check(go.ok(), "goto 應該開始：" + go.text());
		k.ctx.waitTicks(10);

		k.cmd("damage @p 100 minecraft:generic");
		String first = k.eventsUntil("totem_used", 10);
		System.out.println("[totem_refill] first: " + first);
		check(first.contains("totems_left=1") && first.contains("offhand=refilled"), "第一次用掉後應補上副手：" + first);
		check(alive(k), "第一次致命傷應被圖騰擋下");
		// 換副手的點擊要一趟來回才到伺服器
		k.ctx.waitTicks(5);
		check(k.server.computeOnServer(s -> k.me(s).getOffhandItem().is(Items.TOTEM_OF_UNDYING)
			&& k.me(s).getInventory().getItem(20).isEmpty()), "伺服器端副手應是背包裡換過來的圖騰");

		// 受傷後的無敵時間過了再打第二次
		k.ctx.waitTicks(TestKit.ticks(2));
		k.cmd("damage @p 100 minecraft:generic");
		String second = k.eventsUntil("totem_used", 10);
		System.out.println("[totem_refill] second: " + second);
		check(second.contains("totems_left=0") && second.contains("offhand=empty"), "最後一顆用掉後應回報沒得補：" + second);
		check(alive(k), "第二次致命傷應被補上的圖騰擋下");
		check(k.server.computeOnServer(s -> k.me(s).getOffhandItem().isEmpty()), "最後一顆用掉後副手應是空的");
		k.ai.call(k.ctx, "stop");
		k.clearInventory();
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		System.out.println("[ok] 不死圖騰用掉後自動補上副手");
	}

	/**
	 * 盯著終界使者的眼睛看：畫面(客戶端)的視角照原本的，送給伺服器的俯仰角要偏開，
	 * 用原版同一個判斷({@code isLookingAtMe(player, 0.025, true, false, eyeY)})在伺服器上確認不算盯著。
	 */
	private void gazeAvoidEnderman(TestKit k, BlockPos c) {
		k.cmd("difficulty normal");
		k.cmd("summon minecraft:enderman " + TestKit.pos(c.east(12)) + " {NoAI:1b,PersistenceRequired:1b}");
		try {
			check(k.waitUntil(40, mc -> !mc.level.getEntitiesOfClass(Enderman.class, mc.player.getBoundingBox().inflate(20)).isEmpty()),
				"客戶端應看到終界使者");
			int stared = 0;
			for (int i = 0; i < 20; i++) {
				boolean clientStares = k.ctx.computeOnClient(mc -> {
					Enderman e = mc.level.getEntitiesOfClass(Enderman.class, mc.player.getBoundingBox().inflate(20)).getFirst();
					blockagent.game.act.Moves.lookAt(mc.player, new Vec3(e.getX(), e.getEyeY(), e.getZ()));
					return e.isLookingAtMe(mc.player, 0.025, true, false, e.getEyeY());
				});
				check(clientStares, "客戶端的視角應正對終界使者的眼睛");
				k.ctx.waitTicks(1);
				boolean serverStares = k.server.computeOnServer(s -> {
					var p = k.me(s);
					Enderman e = p.level().getEntitiesOfClass(Enderman.class, p.getBoundingBox().inflate(20)).getFirst();
					return e.isLookingAtMe(p, 0.025, true, false, e.getEyeY());
				});
				if (serverStares) stared++;
			}
			check(stared == 0, "伺服器上不應算盯著終界使者，卻有 " + stared + " tick 算盯著");
			// 確認是送出去的俯仰角被偏開(不是伺服器還沒收到新視角)：水平方向一樣、俯仰差幾度，畫面上的視角沒變
			float clientPitch = k.ctx.computeOnClient(mc -> mc.player.getXRot());
			float clientYaw = k.ctx.computeOnClient(mc -> mc.player.getYRot());
			float serverPitch = k.server.computeOnServer(s -> k.me(s).getXRot());
			float serverYaw = k.server.computeOnServer(s -> k.me(s).getYRot());
			float offset = Math.abs(serverPitch - clientPitch);
			check(Math.abs(net.minecraft.util.Mth.wrapDegrees(serverYaw - clientYaw)) < 0.5f && offset >= 0.5f && offset <= 10f,
				"伺服器上的視角應只偏俯仰角幾度：client=" + clientYaw + "/" + clientPitch + " server=" + serverYaw + "/" + serverPitch);
			System.out.println("[gaze_avoid_enderman] pitch_offset=" + offset);
			System.out.println("[ok] 送給伺服器的視角避開終界使者的眼睛");
		} finally {
			k.cmd("kill @e[type=minecraft:enderman]");
		}
	}

	private void totemUnequip(TestKit k) {
		k.clearInventory();
		k.onServer(s -> k.me(s).setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.TOTEM_OF_UNDYING)));
		check(k.waitUntil(20, mc -> mc.player.getOffhandItem().is(Items.TOTEM_OF_UNDYING)), "應已拿著副手圖騰");
		var result = k.ai.call(k.ctx, "equip", args("item", "none", "slot", "offhand"));
		check(result.ok(), "應能主動卸下副手圖騰：" + result.text());
		k.ctx.waitTicks(5);
		check(k.server.computeOnServer(s -> k.me(s).getOffhandItem().isEmpty()
			&& k.me(s).getInventory().countItem(Items.TOTEM_OF_UNDYING) == 1), "圖騰應留在主背包，副手保持空白");
		check(k.agent().events.drainAll().stream().noneMatch(event -> event.type().equals("totem_used")),
			"主動卸裝不能發出圖騰救命事件");
	}

	/**
	 * 跟隨中從高處掉下：水桶反射接住，落地後原本的跟隨任務還在。
	 * 簡化：朋友是不動、沒有重力的假玩家；用 tp 把玩家放到 11 格高，不是走著掉下去；落點是平的石頭地。
	 */
	private void fallKeepsTask(TestKit k, BlockPos c) {
		TestKit.Friend friend = k.spawnFriend("Ming", c.east(2));
		k.onServer(s -> {
			friend.player.setNoGravity(true);
			friend.player.snapTo(c.getX() + 0.5, c.getY(), c.getZ() + 0.5);
		});
		k.ctx.waitTicks(5);
		k.give("minecraft:water_bucket", 1);
		var follow = k.ai.call(k.ctx, "follow", args("player", friend.name, "distance", 2, "max_sec", 15, "wait_sec", 0));
		check(follow.ok(), "跟隨任務無法啟動：" + follow.text());
		var task = k.agent().tasks.current();
		k.cmd("tp @p " + TestKit.pos(c.above(11)));
		check(k.waitUntil(100, mc -> k.agent().reflexes.active() == blockagent.game.reflex.Reflexes.Kind.FALL),
			"主世界墜落應觸發水桶反射");
		check(k.waitUntil(100, mc -> mc.player.onGround() && k.agent().reflexes.active() == null)
				&& k.agent().tasks.current() == task,
			"確認落地後應保留原本的任務");
		k.ctx.waitTicks(10);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		check(hp >= 20f, "落地前應倒水接住、不扣血：hp=" + hp);
		int buckets = k.ctx.computeOnClient(mc -> blockagent.game.Inv.count(mc.player, net.minecraft.world.item.Items.WATER_BUCKET));
		check(buckets == 1, "落地後應把水舀回來：water_bucket=" + buckets);
		k.ai.call(k.ctx, "stop");
		k.setBlock(c, Blocks.AIR.defaultBlockState());
		k.agent().events.drainAll();
		System.out.println("[ok] 落地後保留原本的跟隨任務");
	}

	/**
	 * 自衛打死近處的骷髏後，順手撿起牠掉的骨頭才結束反射。
	 * 簡化：骷髏沒有 AI(不走、不射箭)、只有 6 血，挨打是用 /damage 指令假造的；穿全套鐵甲拿鐵劍；骨頭一定會掉。
	 */
	private void selfDefenseCollectsNearbyDrops(TestKit k, BlockPos c) {
		k.cmd("tp @p " + TestKit.pos(c));
		k.cmd("time set 1000");
		k.clearInventory();
		for (String part : new String[]{"helmet", "chestplate", "leggings", "boots"}) {
			k.give("minecraft:iron_" + part, 1);
		}
		k.give("minecraft:iron_sword", 1);
		k.ctx.waitTicks(5);
		// 先啟動往西走的 goto；若自衛未順手撿取，結束後立刻往西走開就會漏掉東側骷髏掉落的骨頭
		BlockPos westGoal = c.west(12);
		var go = k.ai.call(k.ctx, "goto", gotoArgs(westGoal, 0));
		check(go.ok(), "測試 goto 無法啟動：" + go.text());
		k.cmd("summon minecraft:skeleton " + TestKit.pos(c.east(3)) + " {NoAI:1b,Health:6.0f,PersistenceRequired:1b}");
		k.onServer(s -> s.overworld().getEntities(EntityTypes.SKELETON, mob -> mob.isAlive()).forEach(mob -> {
			mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BOW));
			mob.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.LEATHER_HELMET));
			mob.setDropChance(EquipmentSlot.HEAD, 0.0f);
			mob.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.BONE));
			mob.setGuaranteedDrop(EquipmentSlot.OFFHAND);
			mob.setAggressive(true);
		}));
		k.cmd("damage @p 1 minecraft:mob_attack by @e[type=minecraft:skeleton,limit=1]");
		check(k.waitUntil(20 * 12, mc -> mc.player.getInventory().countItem(Items.BONE) >= 1
			&& k.agent().reflexes.active() == null),
			"自衛擊殺近處骷髏後應順手撿起骨頭再結束反射");
		k.ai.call(k.ctx, "stop");
		k.cmd("kill @e[type=minecraft:skeleton]");
		k.cmd("kill @e[type=minecraft:item]");
		System.out.println("[ok] 自衛擊殺後安全順手撿取戰利品");
	}

	/**
	 * 窄廊兩端地板凹槽都是岩漿、拉不開 3 格：避岩漿要很快收手，不原地等 30 秒。
	 * 簡化：窄廊是基岩蓋的、岩漿只有兩格，用 tp 直接放進去，不是走進去；沒有任務在跑。
	 */
	private void lavaAvoidGivesUp(TestKit k, BlockPos c) {
		BlockPos base = c.offset(-6, 0, -6);
		// 情境 1：1×4 窄廊兩端地板凹槽各有岩漿(dx=-4 與 dx=+1，dy=-1)，玩家從 dx=0 退到 dx=-2 後雖距岩漿仍 ≤ 3 格，但已非相鄰且無法再遠離，應迅速結束
		for (int dx = -5; dx <= 2; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				k.setBlock(base.offset(dx, -2, dz), Blocks.BEDROCK.defaultBlockState());
				k.setBlock(base.offset(dx, -1, dz), Blocks.BEDROCK.defaultBlockState());
				k.setBlock(base.offset(dx, 2, dz), Blocks.BEDROCK.defaultBlockState());
				if (dz != 0 || dx == -5 || dx == 2) {
					k.setBlock(base.offset(dx, 0, dz), Blocks.BEDROCK.defaultBlockState());
					k.setBlock(base.offset(dx, 1, dz), Blocks.BEDROCK.defaultBlockState());
				} else {
					k.setBlock(base.offset(dx, 0, dz), Blocks.AIR.defaultBlockState());
					k.setBlock(base.offset(dx, 1, dz), Blocks.AIR.defaultBlockState());
				}
			}
		}
		k.setBlock(base.offset(1, -1, 0), Blocks.LAVA.defaultBlockState());
		k.setBlock(base.offset(-4, -1, 0), Blocks.LAVA.defaultBlockState());
		k.agent().events.drainAll();
		k.cmd("tp @p " + TestKit.pos(base));
		String ev1 = k.eventsUntil("reflex=lava_avoid", 10);
		check(ev1.contains("reflex=lava_avoid") && !ev1.contains("gave_up_after_30s"),
			"避岩漿在無法拉開 3 格外的窄廊不應發呆到 30 秒：" + ev1);

		// 清理場地並把玩家移回安全處
		k.cmd("tp @p " + TestKit.pos(c));
		for (int dx = -5; dx <= 2; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				for (int dy = 0; dy <= 2; dy++) {
					k.setBlock(base.offset(dx, dy, dz), Blocks.AIR.defaultBlockState());
				}
				k.setBlock(base.offset(dx, -1, dz), Blocks.STONE.defaultBlockState());
			}
		}
		System.out.println("[ok] 避岩漿反射在窄廊迅速結束，不會原地發呆 30 秒");
	}

	/**
	 * 被基岩圍在 1×1 格、旁邊凹槽是岩漿：避岩漿回 result=no_path 收手，之後不立刻再觸發。
	 * 簡化：同 lava_avoid_gives_up 的窄廊，再用基岩封成 1×1；用 tp 直接放進去。
	 */
	private void lavaAvoidNoPath(TestKit k, BlockPos c) {
		BlockPos base = c.offset(-6, 0, -6);
		// 先蓋跟 lava_avoid_gives_up 一樣的窄廊
		for (int dx = -5; dx <= 2; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				k.setBlock(base.offset(dx, -2, dz), Blocks.BEDROCK.defaultBlockState());
				k.setBlock(base.offset(dx, -1, dz), Blocks.BEDROCK.defaultBlockState());
				k.setBlock(base.offset(dx, 2, dz), Blocks.BEDROCK.defaultBlockState());
				if (dz != 0 || dx == -5 || dx == 2) {
					k.setBlock(base.offset(dx, 0, dz), Blocks.BEDROCK.defaultBlockState());
					k.setBlock(base.offset(dx, 1, dz), Blocks.BEDROCK.defaultBlockState());
				} else {
					k.setBlock(base.offset(dx, 0, dz), Blocks.AIR.defaultBlockState());
					k.setBlock(base.offset(dx, 1, dz), Blocks.AIR.defaultBlockState());
				}
			}
		}
		k.setBlock(base.offset(1, -1, 0), Blocks.LAVA.defaultBlockState());
		k.setBlock(base.offset(-4, -1, 0), Blocks.LAVA.defaultBlockState());
		// 再封成 1×1 格，旁邊凹槽是岩漿：應迅速回 result=no_path 並進入靜默，不把 AI 卡在 BUSY
		k.setBlock(base.offset(-1, 0, 0), Blocks.BEDROCK.defaultBlockState());
		k.setBlock(base.offset(-1, 1, 0), Blocks.BEDROCK.defaultBlockState());
		k.ctx.waitTicks(2);
		k.agent().events.drainAll();
		k.cmd("tp @p " + TestKit.pos(base));
		String ev2 = k.eventsUntil("reflex=lava_avoid", 10);
		check(ev2.contains("result=no_path"), "無路可退時避岩漿應以 result=no_path 迅速結束：" + ev2);
		String self = k.ai.call(k.ctx, "get_self", args()).text();
		check(!self.contains("active=lava_avoid"), "no_path 收手後靜默期內不應立刻重觸發把 AI 卡住：" + self);

		// 清理場地並把玩家移回安全處
		k.cmd("tp @p " + TestKit.pos(c));
		for (int dx = -5; dx <= 2; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				for (int dy = 0; dy <= 2; dy++) {
					k.setBlock(base.offset(dx, dy, dz), Blocks.AIR.defaultBlockState());
				}
				k.setBlock(base.offset(dx, -1, dz), Blocks.STONE.defaultBlockState());
			}
		}
		System.out.println("[ok] 避岩漿反射在受困時迅速結束");
	}

	/**
	 * 掉進 3×3 深 1 格的岩漿池(四周平坦石岸)：lava_avoid + OwnNav 能自己游出來並退到安全乾地。
	 * 簡化：先給予抗火效果保留真實 isInLava() 與流體物理，避免實機 tick 抖動燒死造成偶發。
	 */
	private void lavaAvoidEscapesPool(TestKit k, BlockPos c) {
		try {
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					k.setBlock(c.offset(dx, -2, dz), Blocks.STONE.defaultBlockState());
					k.setBlock(c.offset(dx, -1, dz), Blocks.LAVA.defaultBlockState());
				}
			}
			k.cmd("effect give @p minecraft:fire_resistance 20 0 true");
			k.ctx.waitTicks(4);
			k.agent().events.drainAll();
			k.cmd("tp @p " + (c.getX() + 0.5) + " " + (c.getY() - 1.0) + " " + (c.getZ() + 0.5));

			String ev = k.eventsUntil("reflex=lava_avoid", 15);
			check(ev.contains("reflex=lava_avoid") && !ev.contains("gave_up_after_30s") && !ev.contains("result=no_path"),
				"掉進 3×3 岩漿池時 lava_avoid 應成功逃出：" + ev);
			boolean inLava = k.ctx.computeOnClient(mc -> mc.player.isInLava());
			BlockPos end = k.myPos();
			int distFromPool = Math.max(Math.max(Math.abs(end.getX() - c.getX()) - 1, Math.abs(end.getZ() - c.getZ()) - 1), 0);
			check(!inLava && distFromPool >= 3,
				"逃出後不應還在岩漿裡且應拉開至少 3 格：inLava=" + inLava + " dist=" + distFromPool + " end=" + end.toShortString());
			System.out.println("[ok] 避岩漿反射從 3×3 岩漿池成功逃回安全乾地");
		} finally {
			k.cmd("tp @p " + TestKit.pos(c.east(6)));
			k.cmd("effect clear @p");
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					k.setBlock(c.offset(dx, -1, dz), Blocks.STONE.defaultBlockState());
				}
			}
			k.ctx.waitTicks(4);
		}
	}

	/**
	 * 單格小火直接打滅，不觸發 lava_avoid；成片 2×2 大火仍觸發 lava_avoid 躲開(R79)。
	 * 簡化：以地獄石墊底避免火自然熄滅。
	 */
	private void extinguishSmallFire(TestKit k, BlockPos c) throws Exception {
		BlockPos firePos = c.east(1);
		k.setBlock(firePos.below(), Blocks.NETHERRACK.defaultBlockState());
		k.ctx.waitTicks(2);
		var logFile = k.agent().log.file();
		int mark = Files.exists(logFile) ? Files.readAllLines(logFile).size() : 0;
		k.setBlock(firePos, Blocks.FIRE.defaultBlockState());
		// 等動作紀錄出現 extinguish_fire，避免在伺服器方塊同步到 client 前就誤判 isAir()
		boolean logged = k.waitUntil(60, _ -> {
			try {
				var cur = Files.readAllLines(logFile);
				return cur.subList(Math.min(mark, cur.size()), cur.size()).stream().anyMatch(l -> l.contains("extinguish_fire"));
			} catch (Exception e) {
				return false;
			}
		});
		boolean extinguished = k.waitUntil(20, mc -> mc.level.getBlockState(firePos).isAir());
		var lines = Files.readAllLines(logFile);
		String log = String.join("\n", lines.subList(Math.min(mark, lines.size()), lines.size()));
		check(logged && extinguished, "腳邊單格火應被直接打滅：" + log);
		check(!log.contains("lava_avoid_start"), "單格小火應直接打滅而不觸發 lava_avoid：" + log);

		// 等 server 結算上一筆打滅封包後，再以單一 fill 同時生成 2×2 成片大火(4 格)，應觸發 lava_avoid 躲開
		k.ctx.waitTicks(3);
		k.agent().events.drainAll();
		k.cmd("fill " + TestKit.pos(c.offset(1, -1, 0)) + " " + TestKit.pos(c.offset(2, -1, 1)) + " minecraft:netherrack");
		k.cmd("fill " + TestKit.pos(c.offset(1, 0, 0)) + " " + TestKit.pos(c.offset(2, 0, 1)) + " minecraft:fire");
		String ev = k.eventsUntil("reflex=lava_avoid", 10);
		check(ev.contains("reflex=lava_avoid"), "2×2 成片的火應觸發 lava_avoid 躲開：" + ev);
		k.cmd("fill " + TestKit.pos(c.offset(1, 0, 0)) + " " + TestKit.pos(c.offset(2, 0, 1)) + " minecraft:air");
		k.cmd("fill " + TestKit.pos(c.offset(1, -1, 0)) + " " + TestKit.pos(c.offset(2, -1, 1)) + " minecraft:stone");
		System.out.println("[ok] 單格小火直接打滅，成片大火改走 lava_avoid");
	}

	// ---- 戰鬥場地的情境 ----

	private enum ShooterBehavior { STILL, PURSUE, MOVE_INTO_ROUTE }

	/**
	 * 撤退門檻照伺服器難度算：血掉到停手線就撤退，吃東西回到回來線才結束。
	 * 簡化：骷髏沒有 AI；血量和飢餓度用程式直接設。
	 */
	private void difficultyRetreat(TestKit k, BlockPos c) throws Exception {
		k.difficulty("normal");
		Difficulty difficulty = k.difficulty();
		boolean hard = difficulty == Difficulty.HARD;
		String self = k.ai.call(k.ctx, "get_self").text();
		check(self.contains("difficulty=" + difficulty.getSerializedName()), "應回報伺服器的難度：" + self);
		k.give("minecraft:bread", 8);
		int mark = mark(k);
		k.cmd("summon minecraft:skeleton " + TestKit.pos(c.east(10)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		k.onServer(s -> {
			var player = k.me(s);
			player.setHealth(10);
			player.getFoodData().setFoodLevel(12);
			player.getFoodData().setSaturation(0);
		});
		k.ctx.waitTicks(24);
		String started = since(k, mark);
		// 停手線不分難度(SPEC §7.2)：沒穿甲、看得到自己的骷髏一箭 → 簡單 6 + 3 = 9、普通 6 + 4 = 10、困難 6 + 6 = 12
		double stop = blockagent.core.Survival.stopHp(k.ctx.computeOnClient(mc -> blockagent.game.scan.SurvivalScan.difficulty(mc.player)), 0, 0,
			java.util.List.of(blockagent.core.Survival.Foe.shooter("skeleton", 10)), false, java.util.List.of());
		boolean expectRetreat = 10 <= stop;
		check(started.contains("retreat_start") == expectRetreat, "10 HP 遇到射手：停手線 " + stop + "，" + (expectRetreat ? "應" : "不應") + "撤退：" + started);
		k.cmd("kill @e[type=minecraft:skeleton]");
		if (expectRetreat) {
			// 停下回血前的安全緩衝：困難難度連續沒有暴露，其他難度射手連續沒看到自己
			int settle = hard ? Posture.HARD_REST_CLEAR_TICKS : Posture.SHOOTER_CLEAR_TICKS;
			// 普通難度：骷髏在平地上 18 格內，kill 前一直看得到自己，計數從 kill 才開始；就算更早開始，也不早於撤退開始(kill 前約 24 tick)，等一半時仍不滿
			k.ctx.waitTicks(settle / 2);
			check(!since(k, mark).contains("\"action\":\"retreat_recover\""),
				"射手消失後未滿 " + settle + " tick 安全緩衝，不應先進入回血：" + since(k, mark));
			check(waitLog(k, mark, "\"action\":\"retreat_recover\"", settle + 10),
				"安全後應進入回血：" + since(k, mark));
			check(waitFor(k, 20 * 15, () -> !anyReflex(k)), "吃東西回到回來線後應結束撤退：" + since(k, mark));
		}
		k.difficulty("easy");
		System.out.println("[ok] 難度 " + difficulty.getSerializedName() + " 的撤退門檻與回血");
	}

	/**
	 * 在回家途中遇到射手，實測脫身後接回同一個 goto，量測回程與重啟自衛。
	 * 簡化：骷髏用指令生在固定位置(只有 PURSUE 有 AI)；MOVE_INTO_ROUTE 是用 tp 把骷髏放到新路線上。
	 */
	private void resumeHomeAfterEscaping(TestKit k, BlockPos c, ShooterBehavior behavior) throws Exception {
		k.difficulty("normal");
		k.give("minecraft:bread", 8);
		BlockPos home = c.offset(0, 0, 42);
		BlockPos west = c.offset(-9, 0, 13);
		BlockPos east = c.offset(8, 0, 14);
		int mark = mark(k);
		var go = k.ai.call(k.ctx, "goto", args("x", home.getX(), "y", home.getY(), "z", home.getZ(), "wait_sec", 0));
		check(go.ok(), "回家 goto 失敗：" + go.text());
		var originalTask = k.agent().tasks.current();
		check(k.waitUntil(80, mc -> mc.player.blockPosition().getZ() >= c.getZ() + 3), "應先開始走回家");
		for (BlockPos archer : List.of(west, east)) {
			k.cmd("summon minecraft:skeleton " + TestKit.pos(archer) + " {NoAI:1b,PersistenceRequired:1b}");
		}
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		k.onServer(server -> server.overworld().getEntities(EntityTypes.SKELETON, mob -> mob.isAlive()).forEach(mob -> {
			mob.setAggressive(true);
			mob.setNoAi(behavior != ShooterBehavior.PURSUE);
		}));
		check(waitLog(k, mark, "self_defense_start", 100), "應在回家途中進入自衛：" + since(k, mark));
		check(waitFor(k, 20 * 20, () -> since(k, mark).contains("self_defense_end")),
			"應有脫身結算：" + since(k, mark));
		BlockPos escapedAt = k.myPos();
		check(k.agent().tasks.current() == originalTask, "應接回原本的 goto：" + since(k, mark));
		if (behavior == ShooterBehavior.MOVE_INTO_ROUTE) {
			// 把骷髏放到恢復路徑前方 AVOID_RANGED_RADIUS(16) 格：遠於當下位置但避怪半徑會蓋到 REPLAN_LOOKAHEAD(12) 內的路徑點，觸發重規劃
			int placeAhead = DangerZones.AVOID_RANGED_RADIUS;
			int minRemaining = Math.max(placeAhead + 2, GotoTask.REPLAN_LOOKAHEAD + 2);
			check(k.waitUntil(100, mc -> k.agent().nav.routeAhead(minRemaining).size() >= minRemaining), "應先算出恢復後的路徑");
			BlockPos acrossRoute = k.ctx.computeOnClient(mc -> k.agent().nav.routeAhead(placeAhead).get(placeAhead - 1));
			k.cmd("tp @e[type=minecraft:skeleton,limit=1,sort=nearest] " + TestKit.pos(acrossRoute));
		}
		double closestToEncounter = Double.MAX_VALUE;
		double closestToLiveShooter = Double.MAX_VALUE;
		// 每秒一筆：人在哪、離家幾格、反射、每隻骷髏在哪與牠的目標(分辨骷髏有沒有跟上、是不是擋在回家的路上)
		StringBuilder trail = new StringBuilder();
		for (int t = 0; t < 20 * 30 && k.agent().tasks.hasActiveTask(); t++) {
			BlockPos at = k.myPos();
			closestToEncounter = Math.min(closestToEncounter, Math.sqrt(Math.min(at.distSqr(west), at.distSqr(east))));
			closestToLiveShooter = Math.min(closestToLiveShooter, nearestGroupMob(k));
			if (t % 20 == 0) trail.append(" | t=").append(t / 20).append("s ").append(pursuitSnapshot(k, home));
			k.ctx.waitTick();
		}
		String log = since(k, mark);
		int starts = log.split("\"action\":\"self_defense_start\"", -1).length - 1;
		boolean arrived = k.myPos().distManhattan(home) <= 3;
		int replans = log.split("\"action\":\"goto_replan\"", -1).length - 1;
		System.out.println("[data] 脫身後回家 behavior=" + behavior + " escaped=" + escapedAt.toShortString() + " end="
			+ k.myPos().toShortString() + " arrived=" + arrived + " starts=" + starts + " replans=" + replans
			+ " closestToEncounter=" + closestToEncounter + " closestToLiveShooter=" + closestToLiveShooter
			+ " | " + summaries(log));
		System.out.println("[resume_home] trail behavior=" + behavior + trail);
		check(alive(k), "被逼退後回家途中應存活：" + log);
		check(arrived || k.agent().tasks.current() == originalTask, "應保有原目標：回家的那個 goto 不該沒到家就結束或被換掉：" + log);
		// 必審：骷髏跟上來擋在回家的路上時，30 秒內到不到得了家看牠跟不跟得上(偶發失敗表 resume_home_pursuit)；活著、任務沒丟是必過
		review(arrived, "被逼退後 30 秒內應回到家", "每秒位置見 [resume_home] trail：" + log);
		if (behavior != ShooterBehavior.PURSUE) check(starts == 1, "射手不追時，脫身後回家路上不該再觸發自衛：" + log);
		k.ai.call(k.ctx, "stop");
		k.ctx.runOnClient(mc -> k.agent().danger.clear());
		k.difficulty("easy");
	}

	/** 回家途中的一筆位置：人、離家幾格、血量、正在跑的反射，與每隻骷髏的位置和牠打的對象。 */
	private static String pursuitSnapshot(TestKit k, BlockPos home) {
		String me = k.ctx.computeOnClient(mc -> {
			var reflex = k.agent().reflexes.active();
			BlockPos p = mc.player.blockPosition();
			return "me=" + p.toShortString() + " home_dist=" + Math.round(Math.sqrt(p.distSqr(home))) + " hp=" + Math.round(mc.player.getHealth())
				+ " reflex=" + (reflex == null ? "none" : reflex.id());
		});
		String skeletons = k.server.computeOnServer(server -> {
			StringBuilder out = new StringBuilder();
			for (var mob : server.overworld().getEntities(EntityTypes.SKELETON, net.minecraft.world.entity.Entity::isAlive)) {
				var target = mob.getTarget();
				out.append(" skeleton=").append(mob.blockPosition().toShortString()).append(" target=").append(target == null ? "none" : target.getName().getString());
			}
			return out.toString();
		});
		return me + skeletons;
	}

	/**
	 * 低血量時撤退會暫停任務、跑開、停下吃東西，回到回來線({@link Survival#recoverHp})才結束並接著做；同一個任務第二次撤退則取消任務。
	 * 簡化：殭屍沒有 AI；低血量用程式直接設。
	 */
	private void retreatRecoversThenCancelsOnSecondRetreat(TestKit k, BlockPos c) throws Exception {
		k.give("minecraft:bread", 8);
		k.cmd("execute as @p at @s run summon minecraft:zombie ~7 ~ ~ {NoAI:1b,PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		// 往跟殭屍垂直的方向走一段，撤退時要暫停這個任務
		var go = k.ai.call(k.ctx, "goto", args("x", c.getX(), "y", c.getY(), "z", c.getZ() + 26, "wait_sec", 0));
		check(go.ok(), "goto 失敗：" + go.text());
		k.ctx.waitTicks(5);
		k.agent().events.drainAll();
		lowHealth(k);
		String ev = k.eventsUntil("reflex=retreat", 40);
		double minRecover = Survival.recoverHp(Survival.BASE_STOP_HP);
		check(ev.contains("result=recovered") && ev.contains("task_resumed="), "第一次撤退應該回血後接著做任務：" + ev);
		check(k.ctx.computeOnClient(mc -> mc.player.getHealth()) >= minRecover, "撤退結束時血量應回到回來線(" + minRecover + ")以上");
		check(k.agent().tasks.hasActiveTask(), "第一次撤退後 goto 應該還在進行");

		// 同一個任務第二次撤退：把殭屍拉到身邊再壓低血量
		k.cmd("execute as @p at @s run tp @e[type=minecraft:zombie,limit=1] ~5 ~ ~");
		lowHealth(k);
		ev = k.eventsUntil("reflex=retreat", 40);
		check(ev.contains("outcome=retreated_twice") && ev.contains("task_cancelled="), "同一個任務第二次撤退應該取消任務：" + ev);
		check(!k.agent().tasks.hasActiveTask(), "第二次撤退後任務應該被取消");
		System.out.println("[ok] 撤退：回血後接著做；同一任務第二次撤退就取消");
	}

	/**
	 * 4 格內有怪但隔一道牆看不到，低血撤退要拉開後回血結束(在跑開和回血之間來回切換的話東西吃不完，回不了血)。
	 * 簡化：牆是指令放的 3×3 石牆；殭屍沒有 AI；低血量用程式直接設。
	 */
	private void retreatBehindWallDoesNotOscillate(TestKit k, BlockPos c) throws Exception {
		k.give("minecraft:bread", 8);
		// 在玩家東側 2 格蓋一道 3×3 石牆，牆後 1 格放不動的殭屍(距離 3 格、視線被牆完全擋住)
		k.cmd("fill " + (c.getX() + 2) + " " + c.getY() + " " + (c.getZ() - 1) + " "
			+ (c.getX() + 2) + " " + (c.getY() + 2) + " " + (c.getZ() + 1) + " minecraft:stone");
		k.cmd("summon minecraft:zombie " + TestKit.pos(c.offset(3, 0, 0)) + " {NoAI:1b,PersistenceRequired:1b}");
		k.ctx.waitTicks(5);
		int mark = mark(k);
		k.agent().events.drainAll();
		lowHealth(k);
		String ev = k.eventsUntil("reflex=retreat", 40);
		String log = since(k, mark);
		k.cmd("fill " + (c.getX() + 2) + " " + c.getY() + " " + (c.getZ() - 1) + " "
			+ (c.getX() + 2) + " " + (c.getY() + 2) + " " + (c.getZ() + 1) + " minecraft:air");
		int recoverLogs = log.split("retreat_recover", -1).length - 1;
		double minRecover = Survival.recoverHp(Survival.BASE_STOP_HP);
		check(ev.contains("result=recovered"), "隔牆低血撤退應該拉開後回血結束：" + ev + "\n" + log);
		check(k.ctx.computeOnClient(mc -> mc.player.getHealth()) >= minRecover, "撤退結束時血量應回到回來線(" + minRecover + ")以上");
		System.out.println("[ok] 隔牆 3 格低血撤退，拉開後回血結束(retreat_recover=" + recoverLogs + ")");
	}

	/**
	 * 高台上的骷髏往下射、旁邊放一個看得到但四周封死走不進去的假掩體格；空手脫身不能卡在假掩體前挨射，必須退回逃跑脫身。
	 * 簡化：高台和假掩體是指令放的方塊。
	 */
	private void elevatedArcherAndUnreachableCover(TestKit k, BlockPos c) throws Exception {
		k.difficulty("normal");
		k.give("minecraft:bread", 8);
		// 東側 10 格蓋 3 格高台放骷髏
		k.cmd("fill " + (c.getX() + 9) + " " + c.getY() + " " + (c.getZ() - 1) + " "
			+ (c.getX() + 11) + " " + (c.getY() + 2) + " " + (c.getZ() + 1) + " minecraft:stone");
		// 西側 4 格蓋一個四周 3 格高封閉的 1×1 空心石框(內部符合 findCover 的隱藏條件但完全走不進去)
		k.cmd("fill " + (c.getX() - 5) + " " + c.getY() + " " + (c.getZ() - 1) + " "
			+ (c.getX() - 3) + " " + (c.getY() + 2) + " " + (c.getZ() + 1) + " minecraft:stone");
		k.cmd("fill " + (c.getX() - 4) + " " + c.getY() + " " + c.getZ() + " "
			+ (c.getX() - 4) + " " + (c.getY() + 1) + " " + c.getZ() + " minecraft:air");
		int mark = mark(k);
		k.cmd("summon minecraft:skeleton " + TestKit.pos(c.offset(10, 3, 0)) + " {PersistenceRequired:1b}");
		k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
		boolean escaped = waitFor(k, 20 * 35, () -> nearestGroupMob(k) > 16 && !anyReflex(k));
		String log = since(k, mark);
		double nearest = nearestGroupMob(k);
		k.difficulty("easy");
		k.cmd("fill " + (c.getX() - 6) + " " + c.getY() + " " + (c.getZ() - 2) + " "
			+ (c.getX() + 12) + " " + (c.getY() + 4) + " " + (c.getZ() + 2) + " minecraft:air");
		check(alive(k), "高台骷髏＋不可達掩體脫身不該死亡：" + summaries(log));
		check(escaped, "應略過不可達掩體並跑出高台骷髏射程(目前最近 " + Math.round(nearest) + " 格)：" + summaries(log));
		System.out.println("[ok] 地形高台＋不可達掩體：成功脫身(距離 " + Math.round(nearest) + " 格)");
	}

	/**
	 * 兩側都有射手時，低血撤退能活著躲到掩體後切斷兩位射手的視線(沿路曝露權重的精確選擇由 CoverRoute 單元測試驗證)。
	 * 簡化：兩隻骷髏都沒有 AI；三道石牆是指令放的掩體(北擋牆、西側掩體、南側掩體)。
	 */
	private void retreatPrefersLessExposedRoute(TestKit k, BlockPos c) throws Exception {
		k.give("minecraft:bread", 8);
		int[] northScreen = {0, -4, 2, -4};  // 遮住北方射手射線的短牆
		int[] westCover = {-3, -1, -3, 0};   // 西側較近的掩體牆
		int[] southCover = {1, 4, 1, 6};     // 南側較遠但沿路早切斷一位射手的掩體牆
		int[][] walls = {northScreen, westCover, southCover};
		for (int[] wall : walls) {
			k.cmd("fill " + TestKit.pos(c.offset(wall[0], 0, wall[1])) + " "
				+ TestKit.pos(c.offset(wall[2], 2, wall[3])) + " minecraft:stone");
		}
		try {
			k.cmd("summon minecraft:skeleton " + TestKit.pos(c.offset(9, 0, -4)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.cmd("summon minecraft:skeleton " + TestKit.pos(c.offset(9, 0, 5)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.cmd("item replace entity @e[type=minecraft:skeleton] weapon.mainhand with minecraft:bow");
			check(k.waitUntil(60, mc -> mc.level.getEntitiesOfClass(Skeleton.class,
				mc.player.getBoundingBox().inflate(16), mc.player::hasLineOfSight).size() == 2), "起點應同時暴露於兩位射手");
			long started = k.agent().tick();
			lowHealth(k);
			check(k.waitUntil(TestKit.ticks(8), mc -> mc.level.getEntitiesOfClass(Skeleton.class,
				mc.player.getBoundingBox().inflate(16), mc.player::hasLineOfSight).isEmpty()),
				"低血撤退應切斷兩位射手的視線");
			check(alive(k), "兩側射手下撤退不應死亡");
			System.out.println("[ok] 兩側射手：低血撤退切斷視線耗時 " + (k.agent().tick() - started) + " tick，位置="
				+ k.myPos().subtract(c).toShortString());
		} finally {
			for (int[] wall : walls) {
				k.cmd("fill " + TestKit.pos(c.offset(wall[0], 0, wall[1])) + " "
					+ TestKit.pos(c.offset(wall[2], 2, wall[3])) + " minecraft:air");
			}
		}
	}

	/**
	 * 低血被近戰怪追時，往能切斷視線的轉角撤退，最後看不到殭屍、自己沒死。
	 * 簡化：殭屍沒有 AI；轉角是指令放的一道牆；低血量用程式直接設。
	 */
	private void retreatAroundCorner(TestKit k, BlockPos c) throws Exception {
		int mark = gearUp(k, true);
		BlockPos wall = c.west(2);
		k.cmd("fill " + TestKit.pos(wall.north(1)) + " " + TestKit.pos(wall.south(1).above(2)) + " minecraft:stone");
		try {
			// 大殭屍(地面 0.117 格/tick)跑得掉才會撤退；小殭屍 0.262 ≥ 0.2525 算跑不掉(SPEC §7.2)，改由自衛原地打
			k.cmd("summon minecraft:zombie " + TestKit.pos(c.east(3)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.ctx.waitTicks(5);
			lowHealth(k);
			boolean retreating = k.waitUntil(40, mc -> k.agent().reflexes.active() == Reflexes.Kind.RETREAT && k.agent().nav.state().active());
			boolean escaped = k.waitUntil(140, mc -> mc.level.getEntitiesOfClass(net.minecraft.world.entity.monster.zombie.Zombie.class,
				mc.player.getBoundingBox().inflate(16), mc.player::hasLineOfSight).isEmpty());
			BlockPos end = k.myPos();
			boolean behindWall = end.getX() < wall.getX() && end.distManhattan(c) <= 10;
			System.out.println("[pursuit] retreat_corner retreating=" + retreating + " escaped=" + escaped + " behind_wall=" + behindWall
				+ " end=" + end.toShortString() + " " + summaries(since(k, mark)));
			check(retreating && escaped && behindWall && alive(k), "近戰追兵附近應選能拉遠距離並切斷視線的轉角");
		} finally {
			k.cmd("fill " + TestKit.pos(wall.north(1)) + " " + TestKit.pos(wall.south(1).above(2)) + " minecraft:air");
		}
	}

	/**
	 * 點燃的 TNT(SPEC §7.1：爆炸範圍 = 威力 4 × 2 = 8 格)：goto 走到一半，旁邊 2 格用紅石方塊點燃 TNT(原版 TntBlock.onPlace，引信 80 tick)。
	 * blast_avoid 反射跑到範圍外，爆炸時離 TNT 超過 8 格、完全沒受傷，之後接著做 goto 走到。普通難度、沒有護甲(站在旁邊炸到會死)。
	 * 簡化：場地是平的石頭(沙漠神殿的陷阱是踩壓力板，TNT 在腳下)。
	 */
	private void runFromLitTnt(TestKit k, BlockPos c) throws Exception {
		k.cmd("tp @p " + TestKit.pos(c.offset(-12, 0, 0)));
		k.ctx.waitTicks(5);
		k.difficulty("normal");
		int mark = mark(k);
		BlockPos to = c.offset(12, 0, 0);
		var go = k.ai.call(k.ctx, "goto", args("x", to.getX(), "y", to.getY(), "z", to.getZ(), "wait_sec", 0));
		check(go.ok(), "goto 應能開始：" + go.text());
		k.ctx.waitTicks(20);
		BlockPos me = k.server.computeOnServer(s -> k.me(s).blockPosition());
		BlockPos tnt = me.offset(0, 0, 2);
		k.setBlock(tnt.offset(0, 0, 1), Blocks.REDSTONE_BLOCK.defaultBlockState());
		k.setBlock(tnt, Blocks.TNT.defaultBlockState());
		double[] lastD = {Double.NaN};
		boolean exploded = false;
		for (int i = 0; i < 20 * 8 && !exploded; i++) {
			k.ctx.waitTick();
			var d = k.server.computeOnServer(s -> {
				var list = s.overworld().getEntitiesOfClass(net.minecraft.world.entity.item.PrimedTnt.class, new net.minecraft.world.phys.AABB(tnt).inflate(4));
				return list.isEmpty() ? null : list.getFirst().position().distanceTo(k.me(s).position());
			});
			if (d != null) lastD[0] = d;
			else exploded = i > 5;
		}
		boolean arrived = k.waitUntil(20 * 20, mc -> mc.player.blockPosition().distManhattan(to) <= 1 && !k.agent().tasks.hasActiveTask());
		k.ctx.waitTicks(20 * 5);
		float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		String log = since(k, mark);
		k.ai.call(k.ctx, "stop");
		k.flatArena(c, 30);
		System.out.println("[lit_tnt] 爆炸前離 TNT " + String.format("%.2f", lastD[0]) + " 格，血量 " + hp + "：" + log.lines()
			.filter(l -> l.contains("_start") || l.contains("_end") || l.contains("task_")).toList());
		check(log.contains("blast_avoid_start"), "點燃的 TNT 在 8 格內應觸發躲爆炸：" + log);
		check(exploded && lastD[0] > 8, "爆炸時應在 8 格外(實際 " + lastD[0] + ")：" + log);
		check(hp >= 20, "不該被炸到(血量 " + hp + ")：" + log);
		check(arrived, "躲完應接著做 goto 走到：" + log);
		System.out.println("[ok] 點燃的 TNT：跑到 " + String.format("%.2f", lastD[0]) + " 格外、沒受傷，接著走到目的地");
	}

	/**
	 * 困難模式低血被遠處的地獄幽靈打：撤退到牆後、看不到牠，進入回血；移動多遠只印出來。
	 * 簡化：地獄幽靈沒有 AI、生在主世界 30 格外；血量用程式設成 6，用 /damage 讓牠先打到自己。
	 */
	private void retreatFromFarGhast(TestKit k, BlockPos c) throws Exception {
		k.difficulty("hard");
		BlockPos wall = c.offset(-4, 0, 0);
		k.cmd("fill " + TestKit.pos(wall.north(2)) + " " + TestKit.pos(wall.south(2).above(2)) + " minecraft:stone");
		try {
			k.give("minecraft:bread", 4);
			int mark = mark(k);
			k.cmd("summon minecraft:ghast " + TestKit.pos(c.east(30).above(2)) + " {NoAI:1b,PersistenceRequired:1b}");
			k.onServer(s -> {
				var p = k.me(s);
				p.setHealth(6);
				p.getFoodData().setFoodLevel(12);
				p.getFoodData().setSaturation(0);
			});
			k.cmd("damage @p 1 minecraft:mob_attack by @e[type=minecraft:ghast,limit=1]");
			check(waitLog(k, mark, "retreat_start", 40), "遠距撤退未觸發");
			Vec3 start = k.ctx.computeOnClient(mc -> mc.player.position());
			boolean recovered = waitLog(k, mark, "retreat_recover", 180);
			double moved = k.ctx.computeOnClient(mc -> mc.player.position().distanceTo(start));
			boolean exposed = k.ctx.computeOnClient(mc -> mc.level.getEntitiesOfClass(net.minecraft.world.entity.monster.Ghast.class,
				mc.player.getBoundingBox().inflate(64), mc.player::hasLineOfSight).size() != 0);
			String result = "遠距撤退移動 " + fmtD(moved) + " 格，進入回血=" + recovered + "，仍在射線上=" + exposed;
			System.out.println("[comparison] " + result);
			check(recovered && !exposed, result);
		} finally {
			k.cmd("fill " + TestKit.pos(wall.north(2)) + " " + TestKit.pos(wall.south(2).above(2)) + " minecraft:air");
			k.difficulty("easy");
		}
	}

	/** 血量 5、飢餓度 12、沒有飽和：撤退要吃兩個麵包才回得到回來線(≥ 12)。 */
	private static void lowHealth(TestKit k) {
		k.onServer(s -> {
			var p = k.me(s);
			p.setHealth(5);
			p.getFoodData().setFoodLevel(12);
			p.getFoodData().setSaturation(0);
		});
		k.ctx.waitTicks(2);
	}
}
