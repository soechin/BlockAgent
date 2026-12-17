package blockagent.game.tasks;


import blockagent.game.step.Kit;
import java.util.Set;
import java.util.function.Supplier;
import blockagent.core.body.Channel;
import blockagent.game.world.WorldEvents;
import blockagent.game.world.TaskPolicy;
import blockagent.game.nav.Walk;
import blockagent.game.act.MenuOps;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.step.Step;
import blockagent.game.step.StepHost;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import blockagent.game.act.Body;
import blockagent.game.act.Moves;

/**
 * 背景任務。所有方法都在 client thread 執行。
 * 任務中途被擋下或失敗時直接結束，並說明做到哪裡、為什麼停，不會自己換方法。
 */
public abstract class Task implements StepHost {
	public enum Status {RUNNING, DONE, FAILED, CANCELLED}

	public final Kit kit;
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
	/** 失敗時建議的下一步；null 用錯誤碼的預設。 */
	protected String failHint;
	protected boolean suspended;
	/** 被反射暫停的 tick(恢復時把暫停的時間從逾時裡扣掉)。 */
	protected long suspendedAt;
	protected boolean openedContainer;
	/** 開始時所在的維度；跨維度後不是 {@link #crossesDimensions()} 的任務會被結束。 */
	net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> startDim;
	/** 任務的整個流程({@link #flow})；第一次 tick 時建立。 */
	private Step steps;
	/** 步驟都做完了，下一個 tick 回報結果。 */
	private boolean flowFinished;

	protected final WorldEvents events = new WorldEvents();
	private volatile TaskPolicy policy;
	/** 這個任務的走路：步驟與任務自己都經它使用導航。 */
	private final Walk walk;

	protected Task(Kit kit, String name) {
		this.kit = kit;
		this.name = name;
		this.walk = kit.walks.open();
		this.timeoutTicks = kit.config.taskTimeoutMinutes * 60L * 20L;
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

	/** 做到哪裡(給 AI 看的 KV)，例如 {@code mined=4/10}。 */
	public abstract String progress();

	/** HUD 在正文後面顯示的 done/total。 */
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
	 * 任務在這裡用步驟描述整個流程，只在第一次 tick 時建立一次。
	 * 反射接手時所有步驟被放棄，恢復後從第一步重新走：做到哪裡記在任務的欄位上，步驟每次照當下的狀態決定要做什麼。
	 */
	protected abstract Step flow(Minecraft mc);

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

	/** 每 tick 推進流程；步驟都做完的下一個 tick 回報結果。 */
	final void tick(Minecraft mc) {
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

	/** 結束、被取消或被反射暫停時：放掉所有步驟(停下導航…)，再收拾畫面({@link #tidy})。 */
	final void release(Minecraft mc) {
		if (steps != null) steps.release(mc);
		tidy(mc);
	}

	/** 反射暫時接手時(自衛、進食)：放掉步驟，結束後從第一步接著做；宣告了 {@code endsWhenInterrupted} 的任務就此結束。 */
	final void suspendForReflex(Minecraft mc) {
		release(mc);
		Supplier<Outcome> ends = policy().endsOnInterrupt();
		if (ends != null) fail(ends.get());
	}

	@Override
	public final Walk walk() {
		return walk;
	}

	/** 自己看著 {@code target} 往前走一 tick(先停下導航，不交給它)；使用者在看別處時不動鏡頭也不走。 */
	public final void pressToward(Minecraft mc, Vec3 target) {
		walk.halt();
		if (kit.userLooking()) return;
		Moves.lookAtWithPitch(mc.player, target, 0);
		kit.body.press(Body.Key.FORWARD);
	}

	/** 這一 tick 任務在控制移動(脫困反射只管會移動的任務)：看現在那一步；還沒建立步驟時看它是不是宣告全程用腳走。 */
	public final boolean moves() {
		return steps != null ? steps.moving() : policy().onFoot();
	}

	/** 這一 tick 任務用到身體的哪些通道：看現在那一步；還沒建立步驟時當成全部。 */
	public final Set<Channel> uses() {
		return steps != null ? steps.uses() : Channel.ALL;
	}

	/**
	 * 任務的政策宣告(見 {@link TaskPolicy})：只在第一次被問到時組一次。
	 * 子類別接在 {@code super.declare()} 後面補自己的項目；會隨進度改變的項目宣告成判斷式。
	 */
	protected TaskPolicy.Builder declare() {
		return TaskPolicy.declare();
	}

	public final TaskPolicy policy() {
		TaskPolicy declared = policy;
		if (declared == null) {
			declared = declare().build();
			policy = declared;
		}
		return declared;
	}

	/** 世界事件；任務在建構時訂閱自己要聽的。 */
	public final WorldEvents events() {
		return events;
	}

	/** 超過預設 {@link #timeoutTicks} 前的最後收尾機會(例如拆除殘留鷹架)；回傳 true 代表任務已自行延長並進入收尾階段。 */
	protected boolean beforeTimeout(Minecraft mc) {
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

	/** 失敗；reason 是一句短英文。 */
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
	 * 不要讓 AI 誤以為是方塊本身的問題(回報成 NO_STATION 會被當成「打不開」)。
	 */
	protected final void failToOpen(String reason) {
		var v = kit.guard.blockedWithin(60);
		if (v != null) fail(v.code(), reason + "; blocked by a rule: " + v.reason());
		else fail(ErrorCode.NO_STATION, reason);
	}

	/** 任務有進展時呼叫。 */
	public final void markProgress() {
		lastProgressTick = kit.tick();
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
		return kit.tick() - lastProgressTick;
	}

	protected final long elapsed() {
		return kit.tick() - startTick;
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
					startTick = kit.tick();
					lastProgressTick = startTick;
					startDim = mc.level.dimension();
					start(mc);
				} else if (paused) {
					paused = false;
					suspended = false;
					long away = kit.tick() - suspendedAt;
					startTick += away;
					lastProgressTick += away;
				}
				if (running()) Task.this.tick(mc);
				if (running()) return Outcome.PENDING;
				Task.this.release(mc);
				if (status == Status.DONE) return Outcome.OK;
				return Outcome.unmet(failCode == null ? ErrorCode.INTERRUPTED : failCode, failReason == null ? "stopped" : failReason).hint(failHint);
			}

			@Override
			public void release(Minecraft mc) {
				if (!started || paused || !running()) return;
				paused = true;
				suspended = true;
				suspendedAt = kit.tick();
				suspendForReflex(mc);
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
