package blockagent.testkit.session;

import blockagent.testkit.McpTestClient;
import blockagent.testkit.Suite;
import blockagent.testkit.TestKit;
import blockagent.game.ActionLog;
import blockagent.game.Control;
import blockagent.testkit.mixin.WindowInvoker;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.inventory.CraftingScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.entity.SignTextSlot;

import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.check;

/**
 * 工作階段：按鍵、滑鼠與接手、暫停鍵 1 秒內停下、暫停時反射不動、HUD、失焦不暫停、結束後交還控制、離開世界。
 * 專用伺服器斷線的情境在 ServerAndCreativeGameTest。
 */
@SuppressWarnings("UnstableApiUsage")
public class SessionGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "SessionGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 20);
			return c;
		}).afterEach(SessionGameTest::cleanUp)) {
			arena.test("walk_contact", this::walkContact);
			arena.test("edge_landing", this::edgeLanding);
			arena.test("edge_switch", this::edgeSwitch);
			arena.test("shield_contact", this::shieldContact);
			arena.test("keys_no_conflict", (k, c) -> keysNoConflict(k));
			arena.test("mouse_and_cursor", (k, c) -> mouseAndCursor(k, c));
			arena.test("pause_stops", this::pauseStops);
			arena.test("pause_cancels_bow", (k, _) -> pauseCancelsBow(k));
			arena.test("right_click_release", (k, c) -> rightClickRelease(k));
			arena.test("paused_no_reflex", (k, c) -> {
				k.start();
				pausedNoReflex(k);
			});
			arena.test("hud_status", (k, c) -> hudStatus(k));
			arena.test("instant_actions_busy", this::instantActionsBusy);
			arena.test("movement_handoff_releases_keys", this::movementHandoffReleasesKeys);
			arena.test("task_result_overflow", this::taskResultOverflow);
			arena.test("action_log_audit", (k, c) -> {
				k.start();
				actionLogAudit(k, c);
			});
			arena.test("unfocused_keeps_running", (k, c) -> {
				k.start();
				unfocusedKeepsRunning(k, c);
			});
			// 結束工作階段後這個世界就不能再跑別的情境，放最後
			arena.test("end_session_handback", (k, c) -> {
				k.start();
				endSessionAndVerifyHandback(k);
				unfocusedPausesAfterSessionEnd(k);
			});
		}
		suite.test("left_world", this::leftWorldEndsSession);
		suite.finish();
	}

	/** 每個情境結束後收拾方塊、實體、背包與玩家狀態(不動工作階段的 READY/PAUSED/RUNNING 切換)。 */
	/** 只比較按鍵能通過的高度。直道尾端設牆，消除輸入起訖相差一 tick 的影響。 */
	private void walkContact(TestKit k, BlockPos c) {
		boolean auto = k.ctx.computeOnClient(mc -> mc.options.autoJump().get());
		try {
			k.ctx.runOnClient(mc -> mc.options.autoJump().set(false));
			for (String mode : new String[]{"flat", "slab", "wall", "jump"}) {
				String surface = switch (mode) {
					case "flat" -> "air";
					case "slab" -> "stone_slab[type=bottom]";
					default -> "stone";
				};
				k.cmd("tp @p " + TestKit.pos(c) + " 0 0");
				k.cmd("fill " + TestKit.pos(c.south()) + " " + TestKit.pos(c.south(5)) + " " + surface);
				k.cmd("fill " + TestKit.pos(c.south(6)) + " " + TestKit.pos(c.south(6).above(3)) + " stone");
				k.ctx.waitTicks(5);
				var input = k.ctx.getInput();
				if (mode.equals("jump")) input.holdKey(o -> o.keyJump);
				try {
					// 兩秒前進足以走到五格外。放開一秒後應已落地。
					input.holdKeyFor(o -> o.keyUp, 40);
				} finally {
					input.releaseKey(o -> o.keyJump);
				}
				k.ctx.waitTicks(20);
				var server = k.server.computeOnServer(s -> k.me(s).position());
				var client = k.ctx.computeOnClient(mc -> mc.player.position());
				double rise = mode.equals("slab") ? 0.5 : mode.equals("jump") ? 1 : 0;
				int end = mode.equals("wall") ? 0 : 5;
				System.out.println("[data] walk_contact " + mode + " server=" + server + " client=" + client + " start=" + c);
				for (var at : java.util.List.of(server, client)) {
					check(BlockPos.containing(at).getZ() - c.getZ() == end && at.y == c.getY() + rise, mode + " 停點 " + at);
				}
				check(k.ctx.computeOnClient(mc -> mc.player.onGround() && !mc.options.keyUp.isDown()
					&& !mc.options.keyJump.isDown()), mode + " 未落地或未放開按鍵");
			}
		} finally {
			k.ctx.runOnClient(mc -> mc.options.autoJump().set(auto));
		}
	}

	/** 已載入區塊的交界，左側固定一格落點。岩漿只查接觸，不比火傷。 */
	private void edgeLanding(TestKit k, BlockPos c) {
		BlockPos edge = new BlockPos(c.getX() & ~15, c.getY(), c.getZ());
		BlockPos pit = edge.west();
		for (var side : net.minecraft.core.Direction.Plane.HORIZONTAL) k.setBlock(pit.relative(side), Blocks.STONE.defaultBlockState());
		// 飢餓低於自然回血門檻，避免等待同步時回血。
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(16));
		for (Block fluid : List.of(Blocks.WATER, Blocks.AIR, Blocks.LAVA)) {
			k.cmd("tp @p " + TestKit.pos(edge.above()));
			k.setBlock(pit, fluid.defaultBlockState());
			k.ctx.waitTicks(5);
			k.cmd("tp @p " + TestKit.pos(fluid == Blocks.LAVA ? pit : pit.above(4)));
			k.ctx.waitTicks(30); // 四格落地後留出同步時間
			int contact = k.server.computeOnServer(s -> k.me(s).isInLava() ? 2 : k.me(s).isInWater() ? 1 : 0);
			float hp = k.server.computeOnServer(s -> k.me(s).getHealth());
			System.out.println("[data] edge_landing pit=" + pit + " fluid=" + fluid + " contact=" + contact + " hp=" + hp);
			check(contact == (fluid == Blocks.LAVA ? 2 : fluid == Blocks.WATER ? 1 : 0), "伺服器流體接觸不符");
			check(k.ctx.computeOnClient(mc -> mc.level.isLoaded(edge) && mc.level.isLoaded(pit) && mc.level.getBlockState(edge).is(Blocks.STONE)
				&& mc.level.getBlockState(pit).is(fluid) && mc.player.isInLava() == (fluid == Blocks.LAVA)
				&& mc.player.isInWater() == (fluid == Blocks.WATER)), "交界方塊或客戶端流體接觸不符");
			if (fluid != Blocks.LAVA) check(hp == (fluid == Blocks.WATER ? 20 : 19), "落地血量 " + hp);
		}
	}

	/** 跨已載入的區塊邊界，直接拉下地面拉桿，不經任務與導航。 */
	private void edgeSwitch(TestKit k, BlockPos c) {
		BlockPos lever = new BlockPos(c.getX() & ~15, c.getY(), c.getZ());
		BlockPos door = lever.west();
		k.cmd("tp @p " + TestKit.pos(lever.north(2)) + " 0 0");
		k.clearInventory();
		k.onServer(s -> {
			var lower = Blocks.IRON_DOOR.defaultBlockState();
			s.overworld().setBlock(door, lower, Block.UPDATE_CLIENTS);
			s.overworld().setBlock(door.above(), lower.setValue(net.minecraft.world.level.block.DoorBlock.HALF,
				net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER), Block.UPDATE_CLIENTS);
		});
		k.cmd("setblock " + TestKit.pos(lever) + " lever[face=floor]");
		k.ctx.waitTicks(5);
		for (boolean open : new boolean[]{true, false}) {
			k.ctx.runOnClient(mc -> check(blockagent.game.act.Moves.useOn(mc, lever, net.minecraft.core.Direction.UP).consumesAction(), "拉桿被拒"));
			for (BlockPos pos : List.of(door, door.above())) {
				check(TestKit.waitFor(k, 20, () -> k.server.computeOnServer(s ->
					s.overworld().getBlockState(pos).getValue(net.minecraft.world.level.block.DoorBlock.OPEN) == open)
					&& k.ctx.computeOnClient(mc -> mc.level.getBlockState(pos).getValue(net.minecraft.world.level.block.DoorBlock.OPEN) == open)),
					"拉桿未在一秒內切換門 " + pos);
			}
			System.out.println("[data] edge_switch bothOpen=" + open);
		}
	}

	/** 固定傷害源，不啟動生物 AI。盾牌已舉穩後，依次由前、後方各打一記。 */
	private void shieldContact(TestKit k, BlockPos c) {
		k.clearInventory();
		k.cmd("tp @p " + TestKit.pos(c) + " 0 0");
		k.cmd("item replace entity @p weapon.offhand with shield");
		k.onServer(s -> k.me(s).getFoodData().setFoodLevel(16));
		var original = k.difficulty();
		k.cmd("difficulty normal");
		k.ctx.waitTicks(20);
		var input = k.ctx.getInput();
		input.holdKey(o -> o.keyUse);
		try {
			for (int side : new int[]{1, -1}) {
				k.ctx.waitTicks(20); // 超過盾牌預熱及前一次傷害冷卻
				k.onServer(s -> {
					var p = k.me(s);
					check(p.getItemBlockingWith() != null, "盾牌未就緒");
					var attacker = net.minecraft.world.entity.EntityTypes.ZOMBIE.create(s.overworld(), net.minecraft.world.entity.EntitySpawnReason.COMMAND);
					attacker.setPos(p.getX(), p.getY(), p.getZ() + side * 2);
					var source = p.damageSources().mobAttack(attacker);
					p.hurtServer(s.overworld(), source, 4);
					float first = p.getHealth();
					p.hurtServer(s.overworld(), source, 3);
					float weaker = p.getHealth();
					p.hurtServer(s.overworld(), source, 6);
					System.out.println("[data] shield_contact side=" + side + " hp=" + first + "," + weaker + "," + p.getHealth());
					check(first == (side == 1 ? 20 : 16) && weaker == first && p.getHealth() == (side == 1 ? 20 : 14),
						"盾向或冷卻扣血不符");
				});
			}
		} finally {
			input.releaseKey(o -> o.keyUse);
			k.cmd("difficulty " + original.getSerializedName());
		}
	}

	private static void cleanUp(TestKit k, BlockPos c) {
		if (k.agent().session.state() == blockagent.core.Session.State.ENDED) return;
		if (k.agent().session.isRunning()) k.ai.call(k.ctx, "stop");
		k.cmd("kill @e[type=!minecraft:player]");
		k.clearInventory();
		k.onServer(s -> {
			var p = k.me(s);
			p.setRemainingFireTicks(0);
			p.setHealth(p.getMaxHealth());
			p.getFoodData().setFoodLevel(20);
			p.getFoodData().setSaturation(5);
		});
		k.flatArena(c, 20);
		k.agent().events.drainAll();
	}

	/**
	 * 暫停鍵和游標鍵的預設值不跟原版按鍵衝突。
	 * 簡化：只比對預設按鍵，沒看使用者改過鍵或裝了其他模組的情況。
	 */
	private void keysNoConflict(TestKit k) {
		// 預設鍵不能和原版按鍵衝突
		boolean conflict = k.ctx.computeOnClient(mc -> {
			for (KeyMapping mine : new KeyMapping[] {k.agent().control.toggleKey, k.agent().control.cursorKey}) {
				for (KeyMapping km : mc.options.keyMappings) if (km != mine && !km.isUnbound() && km.same(mine)) return true;
			}
			return false;
		});
		check(!conflict, "暫停鍵或游標鍵和其他按鍵衝突");

	}

	/**
	 * 交棒給 AI 時放開游標；點遊戲畫面抓回游標不算接手也不算攻擊；轉視角不暫停、Baritone 不轉鏡頭；游標鍵放開和抓回。
	 * 簡化：滑鼠和按鍵由測試 API 送，不是真的滑鼠；視窗焦點不受作業系統干擾。
	 */
	private void mouseAndCursor(TestKit k, BlockPos c) {
		k.ctx.runOnClient(mc -> mc.mouseHandler.grabMouse());
		check(k.ctx.computeOnClient(mc -> mc.mouseHandler.isMouseGrabbed()), "交棒前應可用滑鼠轉視角");
		k.start();
		check(k.ctx.computeOnClient(mc -> !mc.mouseHandler.isMouseGrabbed() && mc.gui.screen() == null),
			"交棒給 AI 後應在遊戲畫面釋放游標");

		BlockPos table = c.offset(0, 0, 2);
		k.setBlock(table, Blocks.CRAFTING_TABLE.defaultBlockState());
		var opened = k.ai.call(k.ctx, "use_block", args("x", table.getX(), "y", table.getY(), "z", table.getZ()));
		check(opened.ok(), "打開工作台失敗：" + opened.text());
		k.ctx.waitForScreen(CraftingScreen.class);
		k.ctx.runOnClient(mc -> mc.player.closeContainer());
		k.ctx.waitForScreen(null);
		check(k.ctx.computeOnClient(mc -> !mc.mouseHandler.isMouseGrabbed()), "關閉工作台後游標應保持釋放");

		check(k.ctx.computeOnClient(mc -> mc.isWindowActive() && mc.gui.screen() == null), "滑鼠測試需要遊戲視窗有焦點");
		// 點遊戲畫面抓回游標：按住 5 tick，沒被吃掉的話接手偵測一定會抓到
		k.ctx.getInput().holdMouseFor(InputConstants.MOUSE_BUTTON_LEFT, 5);
		k.ctx.waitTicks(2);
		check(k.ctx.computeOnClient(mc -> mc.mouseHandler.isMouseGrabbed()), "AI 進行中點遊戲畫面應抓回游標");
		check(k.agent().session.isRunning(), "點遊戲畫面抓回游標不應算使用者接手");
		check(k.ctx.computeOnClient(mc -> !mc.options.keyAttack.isDown()), "抓回游標的那一下不應算攻擊");

		float yaw = k.ctx.computeOnClient(mc -> mc.player.getYRot());
		k.ctx.getInput().moveCursor(0, 0); // 原版會略過抓取滑鼠後的第一個移動事件
		k.ctx.getInput().moveCursor(100, 0);
		k.ctx.runOnClient(mc -> mc.mouseHandler.handleAccumulatedMovement());
		check(k.waitUntil(20, mc -> Math.abs(mc.player.getYRot() - yaw) > 2), "滑鼠移動沒有轉動視角");
		k.ctx.waitTicks(2);
		check(k.agent().session.isRunning(), "單純轉動視角不應暫停 AI");
		check(k.agent().control.userLooking(), "使用者轉視角時應維持自由視角");

		// 游標鍵：放開、再抓住、再放開
		k.ctx.getInput().pressKey(k.agent().control.cursorKey);
		check(k.ctx.computeOnClient(mc -> !mc.mouseHandler.isMouseGrabbed()), "按游標鍵應放開游標");
		k.ctx.getInput().pressKey(k.agent().control.cursorKey);
		check(k.ctx.computeOnClient(mc -> mc.mouseHandler.isMouseGrabbed()), "再按游標鍵應抓回游標");
		k.ctx.getInput().pressKey(k.agent().control.cursorKey);
		check(k.ctx.computeOnClient(mc -> !mc.mouseHandler.isMouseGrabbed()), "第三次按游標鍵應放開游標");
		check(k.agent().session.isRunning(), "游標鍵不應暫停 AI");

	}

	/**
	 * AI 走路時鏡頭朝前進方向；按暫停鍵 1 秒內停下、不再送操作、取消任務、恢復滑鼠，並發出事件。
	 * 簡化：鐵礦用指令放在平地的地板上，排成一列；暫停鍵由測試 API 送。
	 */
	private void pauseStops(TestKit k, BlockPos c) {
		k.start();
		// 遠處角落放礦(距離 23+ 格，確保走過 Control.LOOK_AROUND_MS=3 秒仍在行走)，開始挖
		for (int i = 0; i < 10; i++) {
			k.setBlock(c.offset(18 + (i % 2), -1, 15 + (i / 2)), Blocks.IRON_ORE.defaultBlockState());
		}
		k.give("minecraft:stone_pickaxe", 1);
		var r = k.ai.call(k.ctx, "mine", args("block", "iron_ore", "count", 10, "wait_sec", 0));
		check(r.ok(), "mine 失敗：" + r.text());
		check(k.waitUntil(100, mc -> k.agent().nav.state().active() && mc.player.getDeltaMovement().horizontalDistanceSqr() > 0.001), "導航沒有開始移動");
		// 使用者停止轉視角超過 Control.LOOK_AROUND_MS(3 秒)後，鏡頭跟著前進方向(視線與速度夾角小於約 37 度，cos > 0.8)
		int waitLookTicks = (int) (Control.LOOK_AROUND_MS / 50) + TestKit.ticks(3);
		check(k.waitUntil(waitLookTicks, mc -> {
			if (k.agent().control.userLooking()) return false;
			var v = mc.player.getDeltaMovement();
			double len = Math.sqrt(v.x * v.x + v.z * v.z);
			if (len < 0.05) return false;
			var look = mc.player.getLookAngle();
			double lookLen = Math.sqrt(look.x * look.x + look.z * look.z);
			return lookLen > 0.1 && (look.x * v.x + look.z * v.z) / (len * lookLen) > 0.8;
		}), "AI 走路時鏡頭沒有朝向前進方向");

		k.pressToggle();
		int afterPress = TestKit.ACTIONS.get();
		k.ctx.waitTicks(20);
		boolean stopped = k.ctx.computeOnClient(mc -> !k.agent().nav.state().active()
			&& !mc.options.keyUp.isDown() && !mc.options.keyJump.isDown() && !mc.options.keyAttack.isDown() && !mc.options.keyUse.isDown()
			&& !mc.gameMode.isDestroying() && mc.player.getDeltaMovement().horizontalDistanceSqr() < 0.0001);
		String detail = k.ctx.computeOnClient(mc -> "nav=" + k.agent().nav.state().activity()
			+ " up=" + mc.options.keyUp.isDown() + " jump=" + mc.options.keyJump.isDown() + " attack=" + mc.options.keyAttack.isDown()
			+ " use=" + mc.options.keyUse.isDown() + " destroying=" + mc.gameMode.isDestroying()
			+ " v=" + mc.player.getDeltaMovement().horizontalDistanceSqr());
		check(stopped, "按下暫停鍵後 1 秒內沒有停下：" + detail);
		check(TestKit.ACTIONS.get() == afterPress, "暫停後還送出了 " + (TestKit.ACTIONS.get() - afterPress) + " 個操作");
		check(!k.agent().tasks.hasActiveTask(), "任務應該被取消");
		check(k.ctx.computeOnClient(mc -> mc.mouseHandler.isMouseGrabbed()), "暫停後應恢復滑鼠轉視角");
		String ev = k.eventsUntil("user_paused:", 5);
		check(ev.contains("[URGENT] user_paused:") && ev.contains("[PROMPT] task_cancelled: task=mine"), "事件：" + ev);
		System.out.println("[ok] 暫停後 20 tick 內停下：" + ev.strip());

	}

	/** 暫停不會發射已拉滿的弓。簡化：用原版物品和使用封包拉弓，箭和弓用指令提供。 */
	private void pauseCancelsBow(TestKit k) {
		k.start();
		k.give("bow", 1);
		k.give("arrow", 1);
		var equipped = k.ai.call(k.ctx, "equip", args("item", "bow"));
		check(equipped.ok(), "裝備弓失敗：" + equipped.text());
		k.ctx.runOnClient(mc -> {
			mc.options.keyUse.setDown(true);
			mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
		});
		check(k.waitUntil(TestKit.ticks(3), mc -> mc.player.getUseItem().is(Items.BOW)
			&& BowItem.getPowerForTime(mc.player.getTicksUsingItem()) >= 1.0f), "弓應已拉滿");
		k.pressToggle();
		check(k.waitUntil(TestKit.ticks(2), mc -> !mc.player.isUsingItem() && !mc.options.keyUse.isDown()), "暫停後應收弓");
		k.ctx.waitTicks(TestKit.ticks(1));
		check(k.server.computeOnServer(s -> !k.me(s).isUsingItem() && k.me(s).getInventory().countItem(Items.ARROW) == 1),
			"伺服器應確認收弓且沒有消耗箭");
	}

	/**
	 * 在遊戲畫面按下右鍵、介面打開後才放開：放開要清掉按著的狀態，恢復後不會馬上又被判成接手。
	 * 簡化：介面是背包，按鍵和滑鼠由測試 API 送；關介面直接呼叫 closeContainer。
	 */
	private void rightClickRelease(TestKit k) {
		if (k.agent().session.state() != blockagent.core.Session.State.PAUSED) {
			k.start();
			k.pressToggle();
			k.eventsUntil("user_paused:", 5);
		}
		// 在遊戲畫面按下右鍵、介面打開後才放開：放開要清掉按著的狀態，恢復後不能馬上又被判成接手
		k.ctx.getInput().holdMouse(InputConstants.MOUSE_BUTTON_RIGHT);
		k.ctx.waitTicks(2);
		check(k.ctx.computeOnClient(mc -> mc.mouseHandler.isRightPressed()), "模擬按下右鍵沒有生效");
		k.ctx.getInput().pressKey(o -> o.keyInventory);
		check(k.waitUntil(20, mc -> mc.gui.screen() != null), "物品欄沒有打開");
		k.ctx.getInput().releaseMouse(InputConstants.MOUSE_BUTTON_RIGHT);
		k.ctx.runOnClient(mc -> mc.player.closeContainer());
		check(k.waitUntil(20, mc -> mc.gui.screen() == null), "物品欄沒有關上");
		check(k.ctx.computeOnClient(mc -> !mc.mouseHandler.isRightPressed()), "介面開著時放開右鍵，狀態應該清掉");

		k.pressToggle(); // 恢復
		k.eventsUntil("user_resumed:", 5);
		k.ctx.waitTicks(5);
		check(k.agent().session.isRunning(), "恢復後不應又被判成使用者接手，狀態是 " + k.agent().session.state());
		check(k.ctx.computeOnClient(mc -> !mc.mouseHandler.isMouseGrabbed()), "恢復 AI 時應再次釋放游標");
	}

	/**
	 * 暫停時反射不動(不吃東西、不滅火)。
	 * 簡化：飢餓度和著火用指令直接設，旁邊沒有真的火。
	 */
	private void pausedNoReflex(TestKit k) throws Exception {
		k.pressToggle(); // 暫停
		k.eventsUntil("user_paused:", 3);
		var logFile = k.agent().log.file();
		long before = Files.readAllLines(logFile).stream().filter(l -> l.contains("\"source\":\"" + ActionLog.Source.reflex + "\"")).count();
		k.give("minecraft:bread", 3);
		k.onServer(s -> {
			k.me(s).getFoodData().setFoodLevel(6);
			k.me(s).setRemainingFireTicks(100);
		});
		k.ctx.waitTicks(60);
		long after = Files.readAllLines(logFile).stream().filter(l -> l.contains("\"source\":\"" + ActionLog.Source.reflex + "\"")).count();
		check(after == before, "暫停時反射不應該動(多了 " + (after - before) + " 筆反射紀錄)");
		check(k.ctx.computeOnClient(mc -> mc.player.getFoodData().getFoodLevel()) <= 6, "暫停時不應該自己吃東西");
		k.onServer(s -> {
			var p = k.me(s);
			p.setRemainingFireTicks(0);
			p.setHealth(p.getMaxHealth());
			p.getFoodData().setFoodLevel(20);
		});
		k.ctx.waitTicks(5);
		k.pressToggle(); // 恢復
		k.agent().events.drainAll();
		System.out.println("[ok] 暫停時反射沒有動作");
	}

	/**
	 * set_status 的文字顯示在 HUD 第二行。
	 * 簡化：只看 HUD 要畫的文字，沒看畫面上真的畫出來的樣子。
	 */
	private void hudStatus(TestKit k) {
		k.start();
		var status = k.ai.call(k.ctx, "set_status", McpTestClient.args("text", "屋外有苦力怕，在避難屋等天亮"));
		check(status.ok(), "設定 HUD 失敗：" + status.text());
		k.ctx.waitFor(mc -> !k.agent().hud.line().contains("苦力怕")
			&& k.agent().hud.lines().equals(List.of(k.agent().hud.line(), "屋外有苦力怕，在避難屋等天亮")));
		System.out.println("[ok] HUD 顯示 set_status");
	}

	/**
	 * ActionLog 稽核：立即回傳與錯誤細節、唯讀查詢摘要與隱私過濾、以及 call_id/task_id/event_id/events_delivered 串接。
	 * 簡化：在平地測試場地放告示牌並透過 MCP 呼叫工具，直接讀取 JSONL 紀錄檔核對。
	 */
	private void actionLogAudit(TestKit k, BlockPos c) throws Exception {
		k.give("minecraft:iron_sword", 1);
		BlockPos signPos = c.offset(0, 0, 3);
		k.setBlock(signPos, Blocks.OAK_SIGN.defaultBlockState());
		k.onServer(s -> {
			SignBlockEntity be = (SignBlockEntity) s.overworld().getBlockEntity(signPos);
			be.setText(new SignText(
				List.of(Component.literal("SECRET_SIGN_AUDIT"), Component.empty(), Component.empty(), Component.empty()),
				List.of(Component.literal("SECRET_SIGN_AUDIT"), Component.empty(), Component.empty(), Component.empty()),
				DyeColor.BLACK, false), SignTextSlot.FRONT);
			be.setChanged();
			s.overworld().sendBlockUpdated(signPos, be.getBlockState(), be.getBlockState(), Block.UPDATE_ALL);
		});
		k.ctx.waitTicks(5);
		int mark = TestKit.mark(k);

		var eqOk = k.ai.call(k.ctx, "equip", args("item", "iron_sword"));
		check(eqOk.ok(), "equip 應成功：" + eqOk.text());
		var eqMiss = k.ai.call(k.ctx, "equip", args("item", "diamond_sword"));
		check(!eqMiss.ok(), "缺少鑽石劍應回錯：" + eqMiss.text());

		var surr = k.ai.call(k.ctx, "get_surroundings", args("radius", 8));
		check(surr.ok() && surr.text().contains("SECRET_SIGN_AUDIT"), "AI 應看得到告示牌：" + surr.text());
		var found = k.ai.call(k.ctx, "find_blocks", args("type", "oak_sign,diamond_ore", "radius", 12));
		check(found.ok(), "find_blocks 應成功：" + found.text());

		BlockPos far = c.offset(16, 0, 0);
		var go1 = k.ai.call(k.ctx, "goto", args("x", far.getX(), "y", far.getY(), "z", far.getZ(), "wait_sec", 0));
		check(go1.ok(), "第一個 goto 應開工：" + go1.text());
		var goBusy = k.ai.call(k.ctx, "goto", args("x", far.getX(), "y", far.getY(), "z", far.getZ(), "wait_sec", 0));
		check(!goBusy.ok() && "BUSY".equals(goBusy.code()), "第二個同名 goto 應回 BUSY：" + goBusy.text());
		var stopped = k.ai.call(k.ctx, "stop");
		check(stopped.ok() && stopped.text().contains("task_cancelled"), "stop 應成功並附帶 task_cancelled：" + stopped.text());
		var afterStop = k.ai.call(k.ctx, "get_task");
		check(afterStop.ok() && afterStop.text().contains("task=none"), "stop 後應無任務：" + afterStop.text());

		List<String> rawLines = Files.readAllLines(k.agent().log.file());
		List<String> added = rawLines.subList(Math.min(mark, rawLines.size()), rawLines.size());
		String joined = String.join("\n", added);
		check(!joined.contains("SECRET_SIGN_AUDIT"), "ActionLog 不得落盤告示牌文字：" + joined);

		List<JsonObject> entries = added.stream().map(l -> JsonParser.parseString(l).getAsJsonObject()).toList();
		JsonObject equipOkRow = entries.stream()
			.filter(e -> "equip".equals(e.get("action").getAsString())
				&& "iron_sword".equals(e.getAsJsonObject("args").get("item").getAsString()))
			.findFirst().orElseThrow();
		check(equipOkRow.get("call_id").getAsLong() > 0
			&& equipOkRow.get("result").getAsString().contains("OK equipped item=iron_sword slot=mainhand"),
			"equip 成功應保留回傳欄位：" + equipOkRow);

		JsonObject equipErrRow = entries.stream()
			.filter(e -> "equip".equals(e.get("action").getAsString())
				&& "diamond_sword".equals(e.getAsJsonObject("args").get("item").getAsString()))
			.findFirst().orElseThrow();
		String errRes = equipErrRow.get("result").getAsString();
		check(errRes.contains("ERR MISSING_MATERIALS") && errRes.contains("have=0 need=1") && errRes.contains("hint="),
			"立即錯誤應保留計數與 hint：" + equipErrRow);

		JsonObject surrRow = entries.stream()
			.filter(e -> "get_surroundings".equals(e.get("action").getAsString()))
			.findFirst().orElseThrow();
		check(surrRow.get("result").getAsString().contains("sign")
			&& surrRow.get("result").getAsString().contains("truncated="),
			"get_surroundings 應記錄摘要與截斷狀態：" + surrRow);

		JsonObject findRow = entries.stream()
			.filter(e -> "find_blocks".equals(e.get("action").getAsString()))
			.findFirst().orElseThrow();
		check(findRow.get("result").getAsString().contains("found=oak_sign:1@")
			&& findRow.get("result").getAsString().contains("not_found=diamond_ore"),
			"find_blocks 應記錄找到與沒找到的摘要：" + findRow);

		JsonObject taskStart = entries.stream()
			.filter(e -> "task_start".equals(e.get("action").getAsString()))
			.findFirst().orElseThrow();
		long taskId = taskStart.get("task_id").getAsLong();
		long goCallId = taskStart.get("call_id").getAsLong();
		check(taskId > 0 && goCallId > 0, "task_start 應有 task_id 與 call_id：" + taskStart);

		JsonObject goOkRow = entries.stream()
			.filter(e -> "goto".equals(e.get("action").getAsString()) && e.get("call_id").getAsLong() == goCallId)
			.findFirst().orElseThrow();
		check(goOkRow.get("task_id").getAsLong() == taskId, "goto 與 task_start 應共用 task_id：" + goOkRow);

		JsonObject goBusyRow = entries.stream()
			.filter(e -> "goto".equals(e.get("action").getAsString()) && e.get("call_id").getAsLong() != goCallId)
			.findFirst().orElseThrow();
		check(goBusyRow.get("result").getAsString().contains("ERR BUSY"), "第二個 goto 應以不同 call_id 記 BUSY：" + goBusyRow);

		JsonObject stopRow = entries.stream()
			.filter(e -> "stop".equals(e.get("action").getAsString()))
			.findFirst().orElseThrow();
		long stopCallId = stopRow.get("call_id").getAsLong();
		check(stopRow.get("task_id").getAsLong() == taskId, "stop 應關聯被取消的 task_id：" + stopRow);

		JsonObject taskCancelled = entries.stream()
			.filter(e -> "task_cancelled".equals(e.get("action").getAsString()) && e.get("task_id").getAsLong() == taskId)
			.findFirst().orElseThrow();
		long cancelEventId = taskCancelled.get("event_id").getAsLong();
		check(cancelEventId > 0 && taskCancelled.get("call_id").getAsLong() == goCallId
			&& taskCancelled.get("result").getAsString().contains("by_call=" + stopCallId),
			"task_cancelled 應串接原任務、事件 ID 與取消呼叫：" + taskCancelled);

		JsonObject delivered = entries.stream()
			.filter(e -> "events_delivered".equals(e.get("action").getAsString())
				&& e.has("event_ids") && e.getAsJsonArray("event_ids").toString().contains(String.valueOf(cancelEventId)))
			.findFirst().orElseThrow();
		check(delivered.get("result").getAsString().contains("via=response_suffix tool=stop")
			&& delivered.get("result").getAsString().contains("task_cancelled:1")
			&& delivered.get("call_id").getAsLong() == stopCallId,
			"events_delivered 應記錄送出途徑、呼叫 ID 與事件 ID：" + delivered);

		System.out.println("[ok] ActionLog 立即回傳、唯讀摘要、隱私過濾與 ID 串接驗證通過");
	}

	/**
	 * 失焦 1.5 秒：沒有暫停選單、遊戲沒暫停、goto 繼續走、不改使用者的 pauseOnLostFocus。
	 * 簡化：失焦是直接改視窗的焦點旗標，不是真的切到別的程式。
	 */
	private void unfocusedKeepsRunning(TestKit k, BlockPos c) {
		BlockPos target = c.offset(-18, 0, 0);
		var r = k.ai.call(k.ctx, "goto", args("x", target.getX(), "y", target.getY(), "z", target.getZ(), "wait_sec", 0));
		check(r.ok(), "goto 失敗：" + r.text());
		k.ctx.waitTicks(10);
		double x0 = k.ctx.computeOnClient(mc -> mc.player.getX());
		unfocusFor(k, 1500);
		boolean ok = k.ctx.computeOnClient(mc -> mc.gui.screen() == null && !mc.isPaused());
		double x1 = k.ctx.computeOnClient(mc -> mc.player.getX());
		check(ok, "失焦後跳出了選單或遊戲暫停了");
		check(Math.abs(x1 - x0) > 2, "失焦後應該繼續走(移動 " + Math.abs(x1 - x0) + " 格)");
		check(k.agent().tasks.hasActiveTask() || TestKit.untilEnds(k, r.text(), 1).contains("task_done: task=goto"), "任務不應該被中斷");
		check(k.ctx.computeOnClient(mc -> mc.options.pauseOnLostFocus), "不應該改使用者的 pauseOnLostFocus");
		System.out.println("[ok] 失焦 1.5 秒，沒有暫停，移動了 " + Math.round(Math.abs(x1 - x0)) + " 格");

		k.ai.call(k.ctx, "stop");
		// 焦點設回來：之後要確認結束時交還滑鼠，失焦時抓不到滑鼠
		k.ctx.runOnClient(mc -> ((WindowInvoker) (Object) mc.getWindow()).blockagent$setFocused(true));
		k.ctx.waitTicks(5);
	}

	/**
	 * 對照組：工作階段結束後 Mixin 不再介入，同樣的失焦會跳出暫停選單(不然失焦不暫停證明不了什麼)。
	 * 簡化：同 unfocused_keeps_running，失焦是直接改視窗的焦點旗標。
	 */
	private void unfocusedPausesAfterSessionEnd(TestKit k) {
		check(!k.agent().session.inWorldSession(), "對照組要在工作階段結束後執行");
		try {
			unfocusFor(k, 1000);
			boolean pausedScreen = k.ctx.computeOnClient(mc -> mc.gui.screen() instanceof PauseScreen);
			check(pausedScreen, "對照組：工作階段結束後失焦應該跳出暫停選單(否則失焦不暫停那條證明不了什麼)");
			System.out.println("[ok] 對照組：Mixin 不介入時會跳出暫停選單");
		} finally {
			k.ctx.runOnClient(mc -> {
				((WindowInvoker) (Object) mc.getWindow()).blockagent$setFocused(true);
				mc.gui.setScreen(null);
			});
			k.ctx.waitTicks(5);
		}
	}

	/** 用真實時間模擬失焦(原版的判斷是失焦超過 500 ms)；每個 tick 都重設，避免作業系統的焦點事件把它改回來。 */
	private static void unfocusFor(TestKit k, long ms) {
		long end = System.currentTimeMillis() + ms;
		boolean everUnfocused = false;
		while (System.currentTimeMillis() < end) {
			k.ctx.runOnClient(mc -> ((WindowInvoker) (Object) mc.getWindow()).blockagent$setFocused(false));
			everUnfocused |= !k.ctx.computeOnClient(mc -> mc.getWindow().isFocused());
			k.ctx.waitTick();
		}
		check(everUnfocused, "視窗的焦點狀態沒有變成 false，模擬失焦無效");
	}

	/**
	 * 結束工作階段後：停止接受動作，也不再放開使用者按住的移動鍵。
	 * 簡化：直接呼叫 session.end 結束工作階段，不是真的離開世界。
	 */
	private void endSessionAndVerifyHandback(TestKit k) {
		k.ctx.runOnClient(_ -> k.agent().session.end(blockagent.core.Session.EndReason.LEFT_WORLD));
		k.ctx.waitTicks(2);
		k.expectError(k.ai.call(k.ctx, "goto", args("x", 0, "y", 0, "z", 0)), "SESSION_ENDED", "工作階段結束後不接受動作");

		var start = k.ctx.computeOnClient(mc -> mc.player.position());
		k.ctx.getInput().holdKeyFor(o -> o.keyUp, 20);
		double moved = k.ctx.computeOnClient(mc -> mc.player.position().distanceTo(start));
		check(moved > 2.0, "結束後使用者按住前進鍵 1 秒只移動了 " + moved + " 格(按鍵被放開了？)");
	}

	/**
	 * 離開世界：等待中的 wait_events 在 2 秒內返回 left_world，之後不接受動作。
	 * 簡化：離開的是單人世界，不是專用伺服器斷線(那個在 ServerAndCreativeGameTest)。
	 */
	private void leftWorldEndsSession(ClientGameTestContext ctx) throws Exception {
		McpTestClient ai;
		CompletableFuture<McpTestClient.Result> wait;
		try (TestSingleplayerContext sp = ctx.worldBuilder().create()) {
			TestKit k = new TestKit(ctx, sp);
			k.start();
			ai = k.ai;
			check(ai.call(ctx, "memory_write", args("key", "places_proof", "value", "camp 2,70,2")).ok(), "應能記下營地");
			check(ai.call(ctx, "memory_read").text().contains("camp 2,70,2"), "應能讀取本世界營地");
			check(ai.call(ctx, "plan", args("action", "set", "goal", "camp-proof", "steps", "visit camp")).ok()
				&& ai.call(ctx, "plan").text().contains("camp-proof"), "應能讀取本世界計畫");
			wait = ai.callAsync("wait_events", args("max_wait_sec", 60));
			ctx.waitTicks(5);
		} // 離開世界
		for (int i = 0; i < 40 && !wait.isDone(); i++) ctx.waitTick();
		check(wait.isDone(), "離開世界後 wait_events 沒有在 2 秒內返回");
		String text = wait.join().text();
		check(text.contains("left_world"), "應該收到 left_world：" + text);
		var r = ai.call(ctx, "goto", args("x", 0, "y", 0, "z", 0));
		check(!r.ok() && "SESSION_ENDED".equals(r.code()), "離開後不接受動作：" + r.text());
		System.out.println("[ok] 離開世界：" + text.strip());
		// 同一個遊戲程序進另一個測試世界，舊世界的計畫與座標不應外洩。
		try (TestSingleplayerContext next = ctx.worldBuilder().create()) {
			TestKit k = new TestKit(ctx, next);
			k.start();
			var memory = k.ai.call(ctx, "memory_read");
			var plan = k.ai.call(ctx, "plan");
			check(memory.ok() && !memory.text().contains("places_proof") && plan.ok() && !plan.text().contains("camp-proof"),
				"新世界不應沿用舊世界的營地或計畫 " + memory.text() + " " + plan.text());
			check(k.ai.call(ctx, "memory_write", args("key", "places_proof", "value", "new camp")).ok()
				&& k.ai.call(ctx, "memory_delete", args("key", "places_proof")).ok(), "新世界應能獨立寫入和刪除");
			var after = k.ai.call(ctx, "memory_read");
			check(after.ok() && !after.text().contains("places_proof"), "刪除後不應再出現營地");
		}
	}
	/** 以正常 goto 結案，再用佇列滿載逼出可補查的結案。 */
	private void instantActionsBusy(TestKit k, BlockPos c) {
		k.start();
		k.give("minecraft:stone", 3);
		var start = k.ai.call(k.ctx, "goto", TestKit.gotoArgs(c.east(18), 0));
		check(start.ok(), "應開始前往遠處：" + start.text());
		k.expectError(k.ai.call(k.ctx, "drop", args("item", "stone")), "BUSY", "移動期間不可丟棄物品");
		k.expectError(k.ai.call(k.ctx, "equip", args("item", "stone", "slot", "offhand")), "BUSY", "移動期間不可更換副手");
		var stop = k.ai.call(k.ctx, "stop");
		check(stop.ok() && stop.text().contains("task=goto"), "原本的移動任務仍應可停止：" + stop.text());
		var drop = k.ai.call(k.ctx, "drop", args("item", "stone", "count", 3));
		check(drop.ok() && drop.text().contains("count=3"), "任務停止後應可丟出完整的三顆石頭：" + drop.text());
	}

	private void movementHandoffReleasesKeys(TestKit k, BlockPos c) {
		k.start();
		var start = k.ai.call(k.ctx, "goto", TestKit.gotoArgs(c.east(18), 0));
		check(start.ok(), "應開始移動：" + start.text());
		check(k.ctx.computeOnClient(mc -> {
			var o = mc.options;
			boolean crouch = o.toggleCrouch().get(), sprint = o.toggleSprint().get();
			try {
				o.toggleCrouch().set(true);
				o.toggleSprint().set(true);
				var keys = java.util.List.of(o.keyUp, o.keyDown, o.keyLeft, o.keyRight, o.keyJump, o.keyShift, o.keySprint);
				var body = k.agent().body;
				// 任務這一 tick 說要按的鍵，交給反射之後就不算了
				for (var key : blockagent.game.act.Body.Key.values()) body.press(key);
				body.commit(mc);
				boolean pressed = keys.stream().allMatch(KeyMapping::isDown);
				for (var key : blockagent.game.act.Body.Key.values()) body.press(key);
				boolean suspended = k.agent().tasks.suspend();
				body.commit(mc);
				boolean released = keys.stream().noneMatch(KeyMapping::isDown);
				// 使用者交出控制前留下的鍵(不是 AI 按的)，AI 接手時一次放開
				for (KeyMapping key : keys) {
					if (!key.isDown()) key.setDown(true);
				}
				body.takeOver(mc);
				return pressed && suspended && released && keys.stream().noneMatch(KeyMapping::isDown);
			} finally {
				o.toggleCrouch().set(crouch);
				o.toggleSprint().set(sprint);
				k.agent().tasks.resume();
			}
		}), "任務交給反射時、AI 接手時，移動鍵與切換模式的蹲下、疾跑鍵都應釋放");
		k.ai.call(k.ctx, "stop");
	}

	private void taskResultOverflow(TestKit k, BlockPos c) {
		k.start();
		var start = k.ai.call(k.ctx, "goto", TestKit.gotoArgs(c.east(6), 0));
		var taskId = java.util.regex.Pattern.compile("task_id=(\\d+)").matcher(start.text());
		check(start.ok() && taskId.find(), "開工應回報任務 ID：" + start.text());
		long id = Long.parseLong(taskId.group(1));
		check(k.waitUntil(160, mc -> !k.agent().tasks.hasActiveTask()), "應完成 goto");
		var queue = k.agent().events;
		for (int n = 0; n < blockagent.core.EventQueue.CAPACITY; n++) {
			queue.add("task_cancelled", blockagent.core.Event.Level.PROMPT, "synthetic " + n);
		}
		var recovered = k.ai.call(k.ctx, "get_task", args("task_id", id));
		check(recovered.ok() && recovered.text().contains("task_done task=goto") && recovered.text().contains("task_id=" + id),
			"應可按 ID 補查丟出佇列的結案：" + recovered.text());
		check(recovered.text().contains("events_dropped"), "溢位應回警告");
		check(!recovered.text().contains("[PROMPT] task_done: task=goto"), "結案須先被溢位淘汰才是在測補查");
		var latest = k.ai.call(k.ctx, "get_task");
		check(latest.ok() && latest.text().contains("task=none") && latest.text().contains("task_done task=goto"),
			"閒置時 get_task() 應顯示最近一筆結案：" + latest.text());
	}

}
