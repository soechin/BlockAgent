package blockagent.testkit;

import baritone.api.BaritoneAPI;
import blockagent.game.ActionLog;
import blockagent.game.Bari;
import blockagent.game.Control;
import blockagent.testkit.mixin.WindowInvoker;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.inventory.CraftingScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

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
		TestKit.Suite suite = new TestKit.Suite(ctx, "SessionGameTest");
		try (var arena = suite.arena(k -> {
			BlockPos c = k.myPos();
			k.flatArena(c, 20);
			return c;
		})) {
			arena.test("keys_no_conflict", (k, c) -> keysNoConflict(k));
			arena.test("mouse_and_cursor", (k, c) -> mouseAndCursor(k, c));
			arena.test("pause_stops", this::pauseStops);
			arena.test("right_click_release", (k, c) -> rightClickRelease(k));
			arena.test("paused_no_reflex", (k, c) -> {
				k.start();
				pausedNoReflex(k);
			});
			arena.test("hud_status", (k, c) -> hudStatus(k));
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
		check(k.agent().control.userLooking() && BaritoneAPI.getSettings().freeLook.value, "使用者轉視角時 Baritone 不應轉鏡頭");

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
		// 遠處放礦，開始挖
		for (int i = 0; i < 10; i++) k.setBlock(c.offset(15, -1, -10 + i * 2), Blocks.IRON_ORE.defaultBlockState());
		k.give("minecraft:stone_pickaxe", 1);		var r = k.ai.call(k.ctx, "mine", args("block", "iron_ore", "count", 10, "wait_sec", 0));
		check(r.ok(), "mine 失敗：" + r.text());
		check(k.waitUntil(100, mc -> Bari.busy() && mc.player.getDeltaMovement().horizontalDistanceSqr() > 0.001), "Baritone 沒有開始移動");
		// 使用者停止轉視角超過 Control.LOOK_AROUND_MS(3 秒)後，鏡頭跟著前進方向(視線與速度夾角小於約 37 度，cos > 0.8)
		int waitLookTicks = (int) (Control.LOOK_AROUND_MS / 50) + TestKit.ticks(3);
		check(k.waitUntil(waitLookTicks, mc -> {
			if (k.agent().control.userLooking() || BaritoneAPI.getSettings().freeLook.value) return false;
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
		boolean stopped = k.ctx.computeOnClient(mc -> !Bari.busy()
			&& !mc.options.keyUp.isDown() && !mc.options.keyJump.isDown() && !mc.options.keyAttack.isDown() && !mc.options.keyUse.isDown()
			&& !mc.gameMode.isDestroying() && mc.player.getDeltaMovement().horizontalDistanceSqr() < 0.0001);
		String detail = k.ctx.computeOnClient(mc -> "busy=" + Bari.busy() + " pathing=" + Bari.b().getPathingBehavior().isPathing()
			+ " mine=" + Bari.b().getMineProcess().isActive() + " goal=" + Bari.b().getCustomGoalProcess().isActive()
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
		check(k.agent().tasks.hasActiveTask() || k.eventsUntil("task_done: task=goto", 1).contains("task_done: task=goto"), "任務不應該被中斷");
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
	}
}
