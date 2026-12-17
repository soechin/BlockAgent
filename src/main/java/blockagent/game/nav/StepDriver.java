package blockagent.game.nav;

import blockagent.core.body.Channel;
import blockagent.core.nav.PathStep;
import blockagent.game.act.Body;
import blockagent.game.act.Hands;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.List;
import java.util.Set;

/**
 * 單種尋路動作({@code MoveKind})的執行驅動介面。
 * 每個動作各自負責：宣告需要的身體通道、回答何時可安全中斷、每 tick 推進並回報完成/重算/受阻。
 */
interface StepDriver {
	/** 驅動單 tick 推進後的狀態。 */
	enum OutcomeKind {
		/** 這一步還在進行中。 */
		RUNNING,
		/** 這一步已完成，可進入下一步。 */
		DONE,
		/** 現場條件已改變，需重算路徑。 */
		REPLAN,
		/** 方塊沒變但被實體擋住，請上層施加短暫懲罰重算。 */
		ENTITY_BLOCKED,
		/** 確定無法完成這一步。 */
		FAILED
	}

	record StepOutcome(OutcomeKind kind, String note) {
		static final StepOutcome RUNNING = new StepOutcome(OutcomeKind.RUNNING, "");
		static final StepOutcome DONE = new StepOutcome(OutcomeKind.DONE, "done");

		static StepOutcome running(String note) {
			return new StepOutcome(OutcomeKind.RUNNING, note);
		}

		static StepOutcome replan(String note) {
			return new StepOutcome(OutcomeKind.REPLAN, note);
		}

		static StepOutcome entityBlocked(String note) {
			return new StepOutcome(OutcomeKind.ENTITY_BLOCKED, note);
		}

		static StepOutcome failed(String note) {
			return new StepOutcome(OutcomeKind.FAILED, note);
		}
	}

	/** 執行驅動運作所需的共用依賴與當趟上下文。 */
	interface Context {
		Minecraft mc();

		Body body();

		Hands hands();

		RuleGuard guard();

		OwnershipTracker tracker();

		PathPolicy policy();

		Object goalHolder();

		long goalVersion();

		boolean userLooking();

		/** 目前整條路徑與正在執行的步驟索引(供驅動預看是否直走或即將轉彎/落差)。 */
		List<PathStep> route();

		int stepIndex();

		/** 這一步已經執行了幾個 tick(從 0 起算)。 */
		int stepElapsed();

		/** 導航自己水平轉向(帶著持有者與目標版本驗證，不取消路徑；若使用者轉視角或無視角通道則略過)。 */
		boolean navLookYaw(float yaw, float pitch);

		/** 這一格是否為任務預計要蓋的藍圖/牆體格子(是的話不標為尋路墊腳)。 */
		boolean isPlannedCell(BlockPos pos);

		/** 伺服器確認這一趟把 {@code pos}(門的下半格或柵欄門)從關著點成開著；穿過後由導航決定要不要關回去。 */
		void openedDoor(BlockPos pos);
	}

	/** 這一步這一 tick 全部需要用到的通道(出手前一次檢查)。 */
	Set<Channel> requiredChannels(Context ctx, PathStep step);

	/** 這一步當下是否可安全中斷並重算(半空中、墜落途中不可)。 */
	boolean canReroute(Context ctx, PathStep step);

	/** 切換到這一步時重置驅動內部狀態。 */
	default void begin(Context ctx, PathStep step) {
	}

	/** 推進一個 client tick。 */
	StepOutcome tick(Context ctx, PathStep step);

	/** 這一步結束或被取消時收尾。 */
	default void reset(Minecraft mc) {
	}
}
