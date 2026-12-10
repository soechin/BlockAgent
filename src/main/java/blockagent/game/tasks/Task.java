package blockagent.game.tasks;


import blockagent.core.nav.Goal;
import blockagent.core.nav.PathRules;
import net.minecraft.world.item.ItemStack;
import java.util.function.Predicate;
import blockagent.game.Agent;
import blockagent.game.act.MenuOps;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.step.Step;
import blockagent.game.step.StepHost;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 背景任務(docs/SPEC.md S4.3)。所有方法都在 client thread 執行。
 * 任務中途被擋下或失敗時直接結束，並說明做到哪裡、為什麼停(S4.5)，不會自己換方法。
 */
public abstract class Task implements StepHost {
	public enum Status {RUNNING, DONE, FAILED, CANCELLED}

	public final Agent agent;
	protected final String name;
	/** 供 ActionLog 與跨執行緒讀取(Baritone/MCP 執行緒可能查目前任務 ID)。 */
	volatile long id;
	volatile long callId;
	protected long startTick;
	/** 最後一次有進展(放下、挖掉、收成一格…)的 tick；脫困反射用它分辨「站著做事」和「真的卡住」。 */
	long lastProgressTick;
	/** 任務實際推進的次數(僅 markProgress 遞增，不受暫停平移影響)；脫困反射用來判斷是否陷入原地死循環。 */
	private int progressCount;
	/** 走向單一目標時的歷史最近距離(格)，單調遞減；只有真正比先前紀錄更近才算進展，來回踱步不會重置。 */
	private double approachBestDist = Double.POSITIVE_INFINITY;
	protected long timeoutTicks;
	protected Status status = Status.RUNNING;
	String resultText;
	/** 僅寫入 ActionLog 的附加診斷資訊(例如伺服器確認時序)，不改變送給 AI 的事件文字。 */
	String logDetail;
	protected ErrorCode failCode;
	protected String failReason;
	/** 失敗時建議的下一步；null 用錯誤碼的預設(S3.0d)。 */
	protected String failHint;
	protected boolean suspended;
	/** 被反射暫停的 tick(恢復時把暫停的時間從逾時裡扣掉)。 */
	protected long suspendedAt;
	protected boolean openedContainer;
	/** 開始時所在的維度；跨維度後不是 {@link #crossesDimensions()} 的任務會被結束。 */
	net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> startDim;
	private Goal lastGoal;
	/** 用步驟寫成的任務的整個流程({@link #flow})；直接覆寫 {@link #tick} 的任務沒有。 */
	private Step steps;
	/** 步驟都做完了，下一個 tick 回報結果。 */
	private boolean flowFinished;

	protected Task(Agent agent, String name) {
		this.agent = agent;
		this.name = name;
		this.timeoutTicks = agent.config.taskTimeoutMinutes * 60L * 20L;
	}

	public String name() {
		return name;
	}

	public long id() {
		return id;
	}

	public long callId() {
		return callId;
	}

	/** ActionLog 寫入 task_done 時用的結果摘要(預設同 {@code resultText}，讀書任務可覆寫排除全文)。 */
	protected String logResultText() {
		return resultText;
	}

	protected final void setLogDetail(String detail) {
		this.logDetail = detail;
	}

	/** 只給 HUD 用(給人看，繁體中文)：寫動作和遊戲裡的中文名稱，例如「挖 鐵礦」；不帶進度和座標。 */
	public abstract String describe();

	/** 做到哪裡(給 AI 看的 KV，S3.0)，例如 {@code mined=4/10}。 */
	public abstract String progress();

	/** HUD 在正文後面顯示的 done/total(S8.3)。 */
	public record Progress(int done, int total) {}

	/** 只給 HUD 用；有計數的任務覆寫，數字跟 {@link #progress()} 一致。沒有計數回 null。 */
	public Progress hudProgress() {
		return null;
	}

	/** 物品在遊戲語言裡的名稱(給 HUD)。 */
	protected static String name(net.minecraft.world.item.Item item) {
		return new net.minecraft.world.item.ItemStack(item).getHoverName().getString();
	}

	/** 方塊在遊戲語言裡的名稱(給 HUD)。 */
	protected static String name(net.minecraft.world.level.block.Block block) {
		return block.getName().getString();
	}

	/** 開始執行(已通過事前檢查)。 */
	protected void start(Minecraft mc) {
	}

	/**
	 * 用步驟寫成的任務在這裡描述整個流程，只在第一次 tick 時建立一次。
	 * 反射接手時所有步驟被放棄，恢復後從第一步重新走：做到哪裡記在任務的欄位上，步驟每次照當下的狀態決定要做什麼。
	 * 這種任務不覆寫 {@link #tick}、{@link #onStop}、{@link #onResume} 與 {@link #moves}。
	 */
	protected Step flow(Minecraft mc) {
		throw new IllegalStateException(name + " defines neither tick nor flow");
	}

	/** {@link #flow} 的步驟全部做完時給 AI 的結果 KV。 */
	protected String result(Minecraft mc) {
		return "";
	}

	/** {@link #flow} 的步驟被放棄後收拾畫面上的東西；預設關掉自己開的容器，游標或格子裡留著東西的任務覆寫它先歸還。 */
	protected void tidy(Minecraft mc) {
		closeOwnMenu(mc);
	}

	/** 關掉這個任務自己開的容器畫面(使用者開的不動)。 */
	protected final void closeOwnMenu(Minecraft mc) {
		if (openedContainer) MenuOps.close(mc);
		openedContainer = false;
	}

	protected void tick(Minecraft mc) {
		if (flowFinished) {
			done(result(mc));
			return;
		}
		if (steps == null) steps = flow(mc);
		Outcome o = steps.tick(mc);
		if (o.pending()) return;
		if (o.failed()) {
			fail(o);
			return;
		}
		// 最後一步的點擊要到這個 tick 結束才送往伺服器；晚一個 tick 回報並關畫面，AI 收到結果時伺服器已經收到這些點擊
		flowFinished = true;
	}

	/** 被取消或被反射打斷時：停下 Baritone、關掉容器等。 */
	protected void onStop(Minecraft mc) {
		if (steps != null) steps.release(mc);
		tidy(mc);
	}

	/** 反射暫時接手時(自衛、進食)；結束後 onResume 接著做。 */
	protected void onSuspend(Minecraft mc) {
		onStop(mc);
	}

	/** 恢復時：如果任務還在走路，重新設定剛才的目標(反射會清掉 Baritone 的目標)。 */
	protected void onResume(Minecraft mc) {
		if (steps == null && lastGoal != null && moves()) path(lastGoal);
	}

	/** 用 Baritone 走到某處，並記住目標(恢復時會用到)。 */
	public final void path(Goal goal) {
		lastGoal = goal;
		agent.nav.go(goal);
	}

	@Override
	public final void walk(Goal goal) {
		path(goal);
	}

	@Override
	public final void haltWalk() {
		agent.nav.stop();
	}

	@Override
	public final boolean walkActive() {
		return agent.nav.busy();
	}

	/** 有移動的任務才需要脫困反射(S9.1 unstuck)。 */
	public boolean moves() {
		return steps != null && steps.moving();
	}

	/** 此任務的卡住門檻類別(預設走路 10 秒；施工與挖掘類覆寫為 {@link blockagent.core.StuckPolicy.Category#WORK})。 */
	public blockagent.core.StuckPolicy.Category stuckCategory() {
		return blockagent.core.StuckPolicy.Category.WALK;
	}

	/** 任務本身就是要換維度(進傳送門)：尋路可以穿過傳送門，換維度後也不會被結束。 */
	public boolean crossesDimensions() {
		return false;
	}

	/**
	 * 任務全程需要用腳走動、不能坐在載具上開始(預設跟 {@link #moves()} 相同；
	 * {@code ClearAreaTask} 在建構當下 {@code walking == false}，需獨立宣告，P3-M13)。
	 */
	public boolean requiresFoot() {
		return moves();
	}

	/** 被反射暫停後恢復時，將任務內部以 {@code agent.tick()} 記住的倒數時間戳一併平移(P3-M13)。 */
	protected void onShiftTimers(long pausedTicks) {
	}

	/** 超過預設 {@link #timeoutTicks} 前的最後收尾機會(例如拆除殘留鷹架)；回傳 true 代表任務已自行延長並進入收尾階段。 */
	protected boolean beforeTimeout(Minecraft mc) {
		return false;
	}

	/** 任務走路時對導航的要求(每次套用導航設定時讀一次)，例如清空區域時不准挖和放。預設不設限。 */
	public PathRules pathRules() {
		return PathRules.FREE;
	}

	public void onSelfBroke(BlockPos pos, BlockState before) {
	}

	/** 自己放下一格方塊(客戶端預測成功，不管是任務、Baritone 還是反射放的)。 */
	public void onSelfPlaced(BlockPos pos, BlockState state) {
	}

	/** 伺服器確認或預測結算一格方塊狀態時呼叫(client thread)。 */
	public void onServerBlockState(ClientLevel level, BlockPos pos, BlockState state) {
	}

	/** 附近有新掉落物實體載入時呼叫(client thread)。 */
	public void onItemSpawn(ItemEntity item) {
	}

	/** 伺服器通知自己撿起掉落物時呼叫(client thread，實體尚未移除)。 */
	public void onItemPickedUp(ItemEntity item, int amount) {
	}

	/** 收到伺服器的動物發情愛心事件時呼叫(client thread)。 */
	public void onLoveHearts(Entity entity) {
	}

	public void onSystemMessage(String text) {
	}

	/** 撤退或保命反射結束、任務即將恢復前呼叫(client thread)。 */
	public void onEscapeReflexEnded() {
	}

	/**
	 * 此任務是否因施工或保留門框而禁止破壞該格；回傳禁止原因字串，不保護時回傳 {@code null}。
	 * Baritone 尋路執行緒與 client thread 都會呼叫，覆寫者須只讀執行緒安全的狀態(DEV_RULES §3)。
	 */
	public String protectedBlockReason(int x, int y, int z) {
		return null;
	}

	/**
	 * 尋路是否允許順手清除此任務正準備清掉的格子。
	 * Baritone 尋路執行緒會呼叫，覆寫者須只讀執行緒安全的狀態(DEV_RULES §3)。
	 */
	public boolean isClearingBlock(int x, int y, int z) {
		return false;
	}

	/**
	 * 尋路是否允許順手開採此類方塊(例如本次 {@code mine} 的目標方塊)。
	 * Baritone 尋路執行緒會呼叫，覆寫者須只讀執行緒安全的狀態(DEV_RULES §3)。
	 */
	public boolean isPathBreakTarget(BlockState state) {
		return false;
	}

	/** 此任務本來就會主動破壞該類方塊(用於區分正常作業與意外的尋路拆屋 {@code path_break} 記錄，client thread)。 */
	public boolean expectsBlockBreak(BlockState before) {
		return false;
	}

	/** 此任務是否核准目前這次方塊破壞(client thread)；回傳 {@code false} 時靜默拒絕。 */
	public boolean authorizesBreak(BlockPos pos) {
		return true;
	}

	/** 此任務執行期間是否禁止任何方塊放置(client thread)；回傳 {@code true} 時靜默拒絕。 */
	public boolean forbidsPlacement() {
		return false;
	}

	/** 此任務是否允許在指定位置放置指定物品(client thread)。 */
	public boolean permitsPlacement(Level level, BlockPos pos, Item item) {
		return true;
	}

	/**
	 * Baritone 尋路是否禁止把該格拿來墊腳(例如門口、藍圖預留空位或計畫放置格)。
	 * Baritone 尋路執行緒會呼叫，覆寫者須只讀執行緒安全的狀態(DEV_RULES §3)。
	 */
	public boolean forbidsScaffold(int x, int y, int z) {
		return false;
	}

	/** 該格是否為本任務正式建造計畫的一部分(用於區分正式建築與尋路墊腳，client thread)。 */
	public boolean isPlannedCell(BlockPos pos) {
		return false;
	}

	/**
	 * 這個任務要留在快捷列的物品(指定的工具、正要蓋的建材)：別人換東西上快捷列時最後才擠掉它們，
	 * 被反射暫停期間也算數。沒有要留的回傳 {@code null}。只在 client thread 呼叫。
	 */
	public Predicate<ItemStack> hotbarKeep() {
		return null;
	}

	/** 自衛反射挑選威脅時是否應忽略此實體(例如正在主動狩獵的目標或剛穿金甲冷靜中的豬布林，client thread)。 */
	public boolean ignoresDefenseThreat(Entity entity, Entity recentAttacker) {
		return false;
	}

	/** 任務本身是否會依停手線自行停手進食(避免進食反射在低血時搶接，client thread)。 */
	public boolean managesLowHpEating() {
		return false;
	}

	/** 任務是否正在主動處理終界龍龍身閃避(client thread)。 */
	public boolean handlesDragonBody() {
		return false;
	}

	/** 任務是否正在等待並使用告示牌編輯畫面(client thread)。 */
	public boolean expectsSignEditor() {
		return false;
	}

	/** 完成；text 是給 AI 看的結果 KV，例如 {@code got=8 block=iron_ore}。 */
	protected final void done(String text) {
		if (status != Status.RUNNING) return;
		status = Status.DONE;
		resultText = text;
	}

	/** 失敗並附上比錯誤碼預設更具體的下一步。 */
	protected final void fail(ErrorCode code, String reason, String hint) {
		fail(code, reason);
		if (status == Status.FAILED && failCode == code && reason.equals(failReason)) failHint = hint;
	}

	/** 失敗；reason 是一句短英文(S3.0d)。 */
	protected final void fail(ErrorCode code, String reason) {
		if (status != Status.RUNNING) return;
		status = Status.FAILED;
		failCode = code;
		failReason = reason;
	}

	/** 以步驟或動作的失敗結果結束任務。 */
	protected final void fail(Outcome failure) {
		fail(failure.code(), failure.reason(), failure.hint());
	}

	/**
	 * 打不開工作台、熔爐、箱子時：最近 3 秒內有動作被規矩擋下，就照實回報那個原因，
	 * 不要讓 AI 誤以為是方塊本身的問題(2026-11-22 試玩：被擋下卻回報 NO_STATION「打不開」)。
	 */
	protected final void failToOpen(String reason) {
		var v = agent.guard.blockedWithin(60);
		if (v != null) fail(v.code(), reason + "; blocked by a rule: " + v.reason());
		else fail(ErrorCode.NO_STATION, reason);
	}

	/** 任務有進展時呼叫。 */
	public final void markProgress() {
		lastProgressTick = agent.tick();
		progressCount++;
	}

	/** 切換新的走路目標或完成一次交戰打擊時重設接近目標的最短距離。 */
	@Override
	public final void resetApproach() {
		approachBestDist = Double.POSITIVE_INFINITY;
	}

	/** 離目標比先前最佳紀錄再近至少 1 格時標記進展(單調遞減，來回踱步或脫困折返不會假造進展)。 */
	public final void trackApproach(net.minecraft.world.phys.Vec3 from, net.minecraft.world.phys.Vec3 to) {
		double dist = from.distanceTo(to);
		if (approachBestDist == Double.POSITIVE_INFINITY) {
			approachBestDist = dist;
			return;
		}
		if (dist + 1.0 <= approachBestDist) {
			approachBestDist = dist;
			markProgress();
		}
	}

	/** {@link #trackApproach(net.minecraft.world.phys.Vec3, net.minecraft.world.phys.Vec3)} 的簡寫。 */
	public final void trackApproach(Minecraft mc, net.minecraft.world.phys.Vec3 target) {
		if (mc.player != null && target != null) {
			trackApproach(mc.player.position(), target);
		}
	}

	/** {@link #trackApproach(net.minecraft.world.phys.Vec3, net.minecraft.world.phys.Vec3)} 的方塊座標簡寫。 */
	@Override
	public final void trackApproach(Minecraft mc, BlockPos target) {
		if (mc.player != null && target != null) {
			trackApproach(mc.player.position(), net.minecraft.world.phys.Vec3.atCenterOf(target));
		}
	}

	public final int progressCount() {
		return progressCount;
	}

	public final long ticksSinceProgress() {
		return agent.tick() - lastProgressTick;
	}

	protected final long elapsed() {
		return agent.tick() - startTick;
	}

	public boolean running() {
		return status == Status.RUNNING;
	}

	public final Status status() {
		return status;
	}

	public final ErrorCode failCode() {
		return failCode;
	}

	public final String failReason() {
		return failReason;
	}

	public final String failHint() {
		return failHint;
	}

	/**
	 * 把這個任務當成另一個任務流程裡的一步來跑(複合任務，例如蓋傳送門框再點火)：第一次輪到時開始，
	 * 被放棄時暫停、再輪到時接著做；它完成就算這一步做完，失敗就以它的原因失敗。同一個任務只取一次。
	 */
	public final Step asStep() {
		return new Step() {
			private boolean started;
			private boolean paused;

			@Override
			public Outcome tick(Minecraft mc) {
				if (!started) {
					started = true;
					startTick = agent.tick();
					lastProgressTick = startTick;
					startDim = mc.level.dimension();
					start(mc);
				} else if (paused) {
					paused = false;
					suspended = false;
					long away = agent.tick() - suspendedAt;
					startTick += away;
					lastProgressTick += away;
					onShiftTimers(away);
					onResume(mc);
				}
				if (running()) Task.this.tick(mc);
				if (running()) return Outcome.PENDING;
				onStop(mc);
				if (status == Status.DONE) return Outcome.OK;
				return Outcome.unmet(failCode == null ? ErrorCode.INTERRUPTED : failCode, failReason == null ? "stopped" : failReason).hint(failHint);
			}

			@Override
			public void release(Minecraft mc) {
				if (!started || paused || !running()) return;
				paused = true;
				suspended = true;
				suspendedAt = agent.tick();
				onSuspend(mc);
			}

			@Override
			public boolean moving() {
				return started && running() && moves();
			}
		};
	}

	@Override
	public final void markOpenedContainer(boolean v) {
		openedContainer = v;
	}
}
