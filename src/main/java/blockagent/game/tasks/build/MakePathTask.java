package blockagent.game.tasks.build;

import blockagent.core.StuckPolicy;
import blockagent.core.body.Channel;
import blockagent.core.nav.ActionRules;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.Outcome;
import blockagent.game.Fmt;
import blockagent.game.nav.NavWindow;
import blockagent.game.step.Kit;
import blockagent.game.step.PathChanges;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.WalkTo;
import blockagent.game.tasks.Task;
import blockagent.game.world.TaskPolicy;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;

/**
 * 開一條通往目的地的路({@code make_path})：路線交給導航搜尋決定({@link PathRules#builds})，走、挖、放只照花的時間計價，
 * 同樣快時貼著當下位置到目的地的直線走。導航一次找一段(額度用完先做最有進展的那一段)，做完接著找。
 * 每一步做完都走得回去：不往下摔超過一格、沒有單向的走法，回程的 {@code goto} 照原路就走得過。
 * 放下的方塊是路面(正式放置)；腳下是岩漿時鋪成三格寬，站上去會受傷的地板(岩漿塊)換掉。
 *
 * <p>材料：路線照有料的情況選，導航採用前核對身上的填料，不夠就停在那一串放置之前，以缺料停下並報這一段還缺幾個；
 * 補了再呼叫一次，開好的部分照走。
 */
public final class MakePathTask extends Task {
	/**
	 * 整趟期限照直線長度每格 30 秒算，至少 2 分鐘(設計取捨，未驗證)：遠大於實測的每格不到 1 秒(地獄情境 97 格 67 秒)，
	 * 只收尾真的卡住而卡住偵測沒抓到的情形；卡住另由施工類的卡住門檻(20 秒沒進展)收尾。
	 */
	private static final long TICKS_PER_BLOCK = 20L * 30;
	/**
	 * 走路時往前看幾步導航用不用手：和 {@code goto} 同一個取捨(10 步，衝刺約 2 秒內會走到)，這幾步都不挖不放手才讓給反射。
	 */
	private static final int HANDS_FREE_STEPS = 10;

	private final int tx;
	private final int tz;
	private final Integer ty;
	private final Goal goal;
	/** 導航沿路放了、挖了什麼(回報用)；反射接手期間的不算。 */
	private final PathChanges changes = PathChanges.road(events, kit.tracker, () -> !suspended);
	/** 走過的每一格(含出發點，依先後)。 */
	private final List<BlockPos> route = new ArrayList<>();
	/** 最近這一段路的走路步驟(走不到時向它問原因)。 */
	private WalkTo leg;
	/** 導航走不下去了(停下又沒到)。 */
	private boolean stranded;
	private String stopNote;

	public MakePathTask(Kit kit, int tx, Integer ty, int tz, int distance) {
		super(kit, "make_path");
		this.tx = tx;
		this.ty = ty;
		this.tz = tz;
		this.goal = ty == null ? new Goal.Column(tx, tz) : new Goal.Block(tx, ty, tz);
		this.timeoutTicks = Math.max(20L * 120, distance * TICKS_PER_BLOCK);
	}

	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().stuck(StuckPolicy.Category.WORK).breaksAnything().path(PathRules.FREE.builds(true).fallAtMost(1));
	}

	@Override
	public String describe() {
		return "開路";
	}

	@Override
	public Progress hudProgress() {
		int length = length();
		return new Progress(length, length + blocksLeft(kit.nav.feet()));
	}

	@Override
	public String progress() {
		Kv kv = Kv.of().put("length", length()).put("dug", changes.dug()).put("placed", changes.placed());
		BlockPos feet = kit.nav.feet();
		return kv.put("pos", Fmt.pos(feet)).put("blocks_left", blocksLeft(feet)).toString();
	}

	@Override
	protected void start(Minecraft mc) {
		route.add(kit.nav.feet().immutable());
	}

	/** 走過的每一格(含出發點，依先後)；測試用來沿路檢查。 */
	List<BlockPos> route() {
		return List.copyOf(route);
	}

	/** 走過幾格(出發點不算)。 */
	private int length() {
		return Math.max(0, route.size() - 1);
	}

	/** 離目的地還有幾格：水平方向較長的那一軸的格數；給了高度時上下差比較多就算上下差。 */
	private int blocksLeft(BlockPos p) {
		int across = Math.max(Math.abs(tx - p.getX()), Math.abs(tz - p.getZ()));
		return ty == null ? across : Math.max(across, Math.abs(ty - p.getY()));
	}

	@Override
	protected Step flow(Minecraft mc) {
		return Steps.loop(this::nextLeg);
	}

	@Override
	protected String result(Minecraft mc) {
		return stopNote != null ? stopNote : Kv.of().put("arrived", true).toString();
	}

	/** 下一段路；到了或停下時回 null。 */
	private Step nextLeg() {
		if (stopNote != null || kit.nav.reached(goal)) return null;
		BlockPos toward = new BlockPos(tx, ty != null ? ty : kit.nav.feet().getY(), tz);
		WalkTo walk = WalkTo.toward(this, goal, toward, _ -> kit.nav.reached(goal), _ -> {
			stranded = true;
			return Outcome.OK;
		});
		leg = walk;
		// 每站上新的一格記下來，算進度(跨台階途中、還沒站穩的那幾 tick 不算)；腳下是自家的尋路墊腳就改記成正式路面，
		// 之後的導航不會把它當墊腳拆掉
		Step track = m -> {
			BlockPos feet = kit.nav.feet();
			if (!feet.equals(route.getLast()) && standsOn(m, feet)) {
				route.add(feet.immutable());
				kit.tracker.keepAsFormal(feet.below());
				markProgress();
			}
			return Outcome.PENDING;
		};
		Step watched = Steps.using(() -> kit.nav.handsFree(HANDS_FREE_STEPS) ? Channel.WALKING : Channel.ALL, Steps.during(walk, track));
		return Steps.seq(Steps.run(_ -> stranded = false), watched, Steps.defer(this::afterLeg));
	}

	/** 人站穩在 {@code feet} 這一格：站在地上，而且照尋路的站位定義({@link ActionRules#standSurfaceY})這一格站得住。 */
	private static boolean standsOn(Minecraft mc, BlockPos feet) {
		return mc.player.onGround()
			&& !Double.isNaN(ActionRules.standSurfaceY(NavWindow.liveGrid(mc.level), feet.getX(), feet.getY(), feet.getZ()));
	}

	/** 導航停下又沒到：照它交代的原因結案。 */
	private Step afterLeg() {
		if (!stranded) return null;
		NavOutcome why = leg == null ? null : leg.failure();
		NavOutcome.Reason reason = why == null ? NavOutcome.Reason.NO_PATH : why.reason();
		String where = "stopped at " + Fmt.pos(kit.nav.feet());
		return switch (reason) {
			case MISSING_MATERIALS -> Steps.result(Outcome.unmet(ErrorCode.MISSING_MATERIALS,
					"not enough fill blocks for the stretch ahead (counted for the part in sight, not the whole way): "
						+ why.detail() + "; " + where)
				.hint("bring netherrack, dirt or cobblestone and call make_path again; the part already made is kept"));
			case UNLOADED_CHUNK -> {
				stopNote = Kv.of().put("arrived", false).put("stopped", "unloaded").toString();
				yield null;
			}
			default -> Steps.result(Outcome.unmet(ErrorCode.PATH_BLOCKED,
					"no way forward (protected or others' blocks, liquid, unbreakable): " + (why == null ? "no path" : why.detail()) + "; " + where)
				.hint("pick a different destination, or clear the obstacle"));
		};
	}
}
