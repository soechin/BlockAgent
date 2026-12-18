package blockagent.game.tasks.build;

import blockagent.core.StuckPolicy;
import blockagent.core.body.Channel;
import blockagent.core.nav.ActionRules;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.core.nav.RoadLegs;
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
import blockagent.game.world.WorkSite;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 開一條通往目的地的路({@code make_path})：路線交給導航搜尋決定({@link PathRules#builds})，走、挖、放只照花的時間計價，
 * 同樣快時貼著這次開路的起點到目的地的直線走。目的地太遠整條算不到，一段一段開：每一段沿那條直線往前推進一段距離
 * ({@link RoadLegs})，到了接著算下一段，離目的地不到一段才以目的地為目標。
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
	/** 每個 tick 記下導航接下來幾步的落腳格(正在走的這一步與下一步：一步走完的那個 tick 導航可能已經換到下一步)。 */
	private static final int PLANNED_LOOKAHEAD = 2;
	/** 開路的尋路規則(起點落腳處另外照人站在哪裡開關)。 */
	private static final PathRules ROAD_RULES = PathRules.FREE.builds(true).fallAtMost(1);

	private final int tx;
	private final int tz;
	private final Integer ty;
	private final Goal goal;
	/** 導航沿路放了、挖了什麼(回報用)；反射接手期間的不算。 */
	private final PathChanges changes = PathChanges.road(events, kit.tracker, () -> !suspended);
	/** 走到過的導航落腳格(含出發點，依先後；3 格寬的路上腳下跨到兩側那幾格不算)；第一格是這次開路的起點，各段沿它到目的地的直線往前推進。 */
	private final List<BlockPos> route = new ArrayList<>();
	/** 導航排過的每一步的落腳格(路的中線；3 格寬的路兩側那兩格不算)。 */
	private final Set<BlockPos> planned = new HashSet<>();
	/** 走到過的落腳格腳下撐得住人的地板(開路的路面)。 */
	private final Set<BlockPos> floors = new HashSet<>();
	/**
	 * 這次開路自己放下、還在的方塊。路兩側補的方塊，往下開台階時下一步要挖開(3 格寬的橋往下一階，落腳那一欄的路面高度正是前一步
	 * 補在前方的那一格)；自己放的方塊是正式方塊，尋路照規則不拆，要標成任務正要清掉的格子才挖得開。走過的地板除外。
	 */
	private final Set<BlockPos> ownPlaced = new HashSet<>();
	/**
	 * 後面的搜尋不准挖掉的格子：這條路走到過的落腳格的地板。一次搜尋只認得自己這段路上的地板，前一段走過的路面會被下一段挖穿
	 * (堡壘驗收第 3 條：往下挖的階梯挖掉了上一段剛走過的兩格路面，路斷了，goto 回程要墊腳)。只記導航排過的落腳格({@link #planned})。
	 * 這次自己放的其餘方塊標成可以清掉的格子({@link #ownPlaced})。尋路執行緒會讀，換新的一份不改舊的。
	 */
	private volatile WorkSite site = WorkSite.NONE;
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
		// 人還站在這次開路的起點時，第一步連起點的落腳處一起補(PathRules.padsStart)；走開之後的重算不補
		return super.declare().stuck(StuckPolicy.Category.WORK).breaksAnything()
			.path(() -> ROAD_RULES.padsStart(!route.isEmpty() && kit.nav.feet().equals(route.getFirst())))
			.site(() -> site);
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
		BlockPos feet = kit.nav.feet().immutable();
		route.add(feet);
		keepFloor(mc, feet);
		events.whenSelfPlaced((pos, _) -> {
			if (!suspended && ownPlaced.add(pos.immutable())) updateSite();
		});
		events.whenSelfBroke((pos, _) -> {
			if (ownPlaced.remove(pos)) updateSite();
		});
	}

	/** 走到過的導航落腳格(含出發點，依先後)；測試用來沿路檢查。 */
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
	/** 站在導航排過的新的一個落腳格上就記進路線(見 {@link #nextLeg} 裡的說明)。 */
	private void recordStand(Minecraft mc) {
		BlockPos now = kit.nav.feet();
		if (now.equals(route.getLast()) || !planned.contains(now) || !standable(mc, now)) return;
		route.add(now.immutable());
		kit.tracker.keepAsFormal(now.below());
		keepFloor(mc, now);
		markProgress();
	}

	private Step nextLeg() {
		if (stopNote != null || kit.nav.reached(goal)) return null;
		BlockPos feet = kit.nav.feet();
		BlockPos start = route.getFirst();
		Goal legGoal = RoadLegs.next(start.getX(), start.getZ(), tx, ty, tz, goal, feet.getX(), feet.getY(), feet.getZ());
		BlockPos toward = new BlockPos(tx, ty != null ? ty : feet.getY(), tz);
		if (legGoal instanceof Goal.Ahead a) {
			double share = a.reach() / a.length();
			toward = new BlockPos((int) Math.floor(a.fromX() + (tx - a.fromX()) * share), feet.getY(), (int) Math.floor(a.fromZ() + (tz - a.fromZ()) * share));
		}
		WalkTo walk = WalkTo.toward(this, legGoal, toward, _ -> kit.nav.reached(legGoal), _ -> {
			stranded = true;
			return Outcome.OK;
		});
		leg = walk;
		// 每走到導航排過的一個落腳格就記下來，算進度(跨台階途中經過的其他格不算；往下一階時下一步可能在人落地前就開始，不等落地)；
		// 腳下是自家的尋路墊腳就改記成正式路面
		// (之後的導航不會把它當墊腳拆掉)，地板也記成後面的搜尋不准挖。3 格寬的路上腳下那格常跨到兩側，那兩格不算：它們不是路的中線，
		// 兩側的方塊又是往下開台階時要挖開的
		Step track = m -> {
			planned.addAll(kit.nav.routeAhead(PLANNED_LOOKAHEAD));
			recordStand(m);
			return Outcome.PENDING;
		};
		Step watched = Steps.using(() -> kit.nav.handsFree(HANDS_FREE_STEPS) ? Channel.WALKING : Channel.ALL, Steps.during(walk, track));
		// 走到這一段終點的那個 tick 導航就收工，沿路記錄沒機會記到最後那一格，走完再記一次
		return Steps.seq(Steps.run(_ -> stranded = false), watched, Steps.run(this::recordStand), Steps.defer(this::afterLeg));
	}

	/** 人站穩在 {@code feet} 這一格：站在地上，而且照尋路的站位定義({@link ActionRules#standSurfaceY})這一格站得住。 */
	/** 腳在 {@code feet} 時的地板記成不准挖；腳下不是撐得住人的方塊(水、梯子那一格)不記，之後還能在那裡鋪。 */
	private void keepFloor(Minecraft mc, BlockPos feet) {
		BlockPos floor = feet.below().immutable();
		if (!NavWindow.liveGrid(mc.level).cell(floor.getX(), floor.getY(), floor.getZ()).solidSupport()) return;
		if (floors.add(floor)) updateSite();
	}

	private void updateSite() {
		Set<BlockPos> clearing = new HashSet<>(ownPlaced);
		clearing.removeAll(floors);
		site = new WorkSite(floors, "floor of the path this make_path already made", clearing, Set.of(), Set.of());
	}

	/** 腳在 {@code feet} 這一格站得住(落腳面在；往下一階時人還在落，不等落地)。 */
	private static boolean standable(Minecraft mc, BlockPos feet) {
		return !Double.isNaN(ActionRules.standSurfaceY(NavWindow.liveGrid(mc.level), feet.getX(), feet.getY(), feet.getZ()));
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
				.hint("bring several stacks of netherrack, dirt or cobblestone (a long road needs much more than this stretch) and call "
					+ "make_path again; the part already made is kept"));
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
