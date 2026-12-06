package blockagent.game;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.pathing.goals.Goal;
import baritone.api.utils.input.Input;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import java.util.List;
import java.util.function.Predicate;

/** Baritone 的存取與固定設定(docs/SPEC.md S1.4)。 */
public final class Bari {
	private Bari() {
	}

	public static IBaritone b() {
		return BaritoneAPI.getProvider().getPrimaryBaritone();
	}

	public static void applySettings() {
		Settings s = BaritoneAPI.getSettings();
		s.chatControl.value = false;
		s.chatControlAnyway.value = false;
		s.prefixControl.value = false;
		s.allowInventory.value = false;
		s.buildIgnoreExisting.value = true;
		s.allowParkour.value = false;
		s.allowParkourPlace.value = false;
		s.allowWaterBucketFall.value = false;
		Agent agent = Agent.get();
		s.freeLook.value = agent != null && agent.control.userLooking();
		s.chatDebug.value = false;
		s.desktopNotifications.value = false;
		s.allowBreak.value = true;
		s.allowPlace.value = true;
		s.allowSprint.reset();
		s.exploreForBlocks.reset();
		s.maxFallHeightNoWater.reset();
		s.buildInLayers.reset();
		s.layerOrder.reset();
		// 蓋建時不挖掉已經蓋好的方塊(預設只是成本乘 10，必要時還是會挖)
		s.breakCorrectBlockPenaltyMultiplier.value = 1_000_000d;
		// 提高破塊尋路代價(預設 2.0，穿 1×2 石牆只比走路貴 ~5 格)；設 16.0 讓有路時優先走礦道，且低於放方塊代價(20.0)避免亂搭橋
		s.blockBreakAdditionalPenalty.value = 16.0d;
		// 不拿劍挖方塊，避免拿劍砍樹、挖石頭耗損耐久
		s.useSwordToMine.value = false;
		// 尋路避開敵對生物(S9.1b)：8 格內有怪的路線成本較高。Baritone 已排除沒生氣的終界使者、殭屍化豬布林和亮處的蜘蛛
		s.avoidance.value = true;
		// 任務宣告的 Baritone 選項由這裡統一套用，暫停或結束時還原為基準值；自衛、撤退期間不准放或挖(docs/ARCHITECTURE.md §5)
		var task = runningTask();
		// 傳送門方塊 Baritone 當成空氣，一般走路不准穿過，只有進門任務可以(S4.2k)
		s.blocksToAvoid.value = avoidPortal(task) ? List.of(Blocks.NETHER_PORTAL) : List.of();
		if (task != null) task.adjustBaritone(s);
		var reflex = agent == null ? null : agent.reflexes.active();
		if (reflex != null && reflex.walksOnly()) {
			s.allowPlace.value = false;
			s.allowBreak.value = false;
		}
	}

	/** Baritone 尋路時自己按右鍵墊腳(不含 Baritone 依藍圖施工)：放置紀錄用來分辨這種放置。 */
	public static boolean placingForPath() {
		IBaritone baritone = b();
		return baritone.getInputOverrideHandler().isInputForcedDown(Input.CLICK_RIGHT)
			&& !baritone.getBuilderProcess().isActive();
	}

	/** Baritone 可以拿來墊腳的物品清單(唯讀)。 */
	public static List<net.minecraft.world.item.Item> throwawayItems() {
		return BaritoneAPI.getSettings().acceptableThrowawayItems.value;
	}

	/** 在 client thread 換好墊腳方塊，讓 Baritone 第一次計算路徑時就能讀到。 */
	public static boolean preparePathing(Predicate<ItemStack> reserved) {
		return BaritoneAPI.getSettings().allowPlace.value
			&& Inv.stageScaffold(Minecraft.getInstance(), throwawayItems(), reserved);
	}

	public static void path(Goal goal) {
		IBaritone baritone = b();
		if (Minecraft.getInstance().player != null && !goal.isInGoal(baritone.getPlayerContext().playerFeet())) {
			preparePathing(_ -> false);
		}
		baritone.getCustomGoalProcess().setGoalAndPath(goal);
	}

	public static void mine(Block[] blocks) {
		preparePathing(_ -> false);
		b().getMineProcess().mine(blocks);
	}

	private static blockagent.game.tasks.Task runningTask() {
		Agent agent = Agent.get();
		return agent == null ? null : agent.tasks.runningTask();
	}

	private static boolean avoidPortal(blockagent.game.tasks.Task task) {
		return task == null || !task.crossesDimensions();
	}

	/** 每 20 tick 檢查一次，被改動就改回去。 */
	public static void enforceSettings(long tick) {
		if (tick % 20 != 0) return;
		Settings s = BaritoneAPI.getSettings();
		if (s.chatControl.value || s.chatControlAnyway.value || s.prefixControl.value || s.allowInventory.value
			|| !s.buildIgnoreExisting.value || s.allowParkour.value || s.allowParkourPlace.value || s.allowWaterBucketFall.value
			|| s.breakCorrectBlockPenaltyMultiplier.value < 1_000_000d || s.blockBreakAdditionalPenalty.value != 16.0d
			|| !s.avoidance.value || s.blocksToAvoid.value.contains(Blocks.NETHER_PORTAL) != avoidPortal(runningTask())
			|| s.chatDebug.value || s.desktopNotifications.value || s.useSwordToMine.value) {
			applySettings();
		}
	}

	/**
	 * 走路時鏡頭跟著前進方向(freeLook=false)；使用者用滑鼠看別的地方時改成 true，
	 * Baritone 只改移動方向、不動鏡頭(S1.4、S8.2a)。
	 */
	public static void syncFreeLook(boolean userLooking) {
		Settings s = BaritoneAPI.getSettings();
		if (s.freeLook.value != userLooking) s.freeLook.value = userLooking;
	}

	/** 取消所有 Baritone 行為並清空輸入覆蓋(S8.2 第 2 步)。 */
	public static void stopAll() {
		IBaritone b = b();
		b.getPathingBehavior().cancelEverything();
		b.getMineProcess().cancel();
		// setGoal(null) 不會把流程狀態清掉(isActive 仍是 true)，要用 onLostControl
		b.getCustomGoalProcess().onLostControl();
		b.getGetToBlockProcess().onLostControl();
		b.getBuilderProcess().onLostControl();
		b.getMineProcess().onLostControl();
		b.getInputOverrideHandler().clearAllKeys();
	}

	/**
	 * 裝的是不是 unoptimized 版的 Baritone(H10)。混淆版(baritone-standalone-fabric)的類別名稱被改掉了，
	 * 模組的三個 Baritone Mixin 會靜默略過，守門員在尋路時就不會生效，所以啟動時要明講。
	 */
	public static boolean mixinTargetsPresent() {
		ClassLoader cl = Bari.class.getClassLoader();
		for (String c : new String[]{"baritone.pathing.movement.CalculationContext", "baritone.process.BuilderProcess",
			"baritone.utils.ToolSet", "baritone.utils.pathing.Avoidance", "baritone.pathing.calc.AStarPathFinder",
			"baritone.pathing.path.PathExecutor", "baritone.pathing.movement.movements.MovementTraverse"}) {
			try {
				Class.forName(c, false, cl);
			} catch (ClassNotFoundException | LinkageError e) {
				return false;
			}
		}
		return true;
	}

	public static boolean busy() {
		IBaritone b = b();
		return b.getPathingBehavior().isPathing() || b.getMineProcess().isActive() || b.getCustomGoalProcess().isActive()
			|| b.getGetToBlockProcess().isActive() || b.getBuilderProcess().isActive();
	}

	/**
	 * 遊戲關閉時關掉 Baritone 的執行緒池。它的執行緒不是 daemon，不關的話 JVM 不會結束，
	 * 26.3 的 ClientShutdownWatchdog 會因此產生一份 crash report。
	 */
	public static void shutdownExecutor() {
		try {
			Object ex = Class.forName("baritone.Baritone").getMethod("getExecutor").invoke(null);
			if (ex instanceof java.util.concurrent.ExecutorService es) es.shutdownNow();
		} catch (ReflectiveOperationException | RuntimeException e) {
			blockagent.BlockAgentMod.LOG.warn("關閉 Baritone 執行緒池失敗：{}", e.toString());
		}
	}
}
