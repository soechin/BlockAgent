package blockagent.game.tasks.move;


import blockagent.game.step.Kit;
import blockagent.game.world.TaskPolicy;
import blockagent.core.body.Channel;
import blockagent.core.result.Outcome;
import blockagent.game.step.Step;
import blockagent.game.step.Attempts;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.PathChanges;
import blockagent.game.step.WalkTo;
import blockagent.game.nav.Goals;
import blockagent.game.nav.Nav;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.core.nav.PathRules;
import blockagent.game.step.ShoreExit;
import blockagent.game.tasks.Task;
import blockagent.core.StuckPolicy;
import blockagent.game.ActionLog;
import blockagent.game.scan.DangerZones;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** 走到某處(委由 {@link blockagent.game.nav.Nav} 尋路與執行)。 */
public final class GotoTask extends Task {
	private static final int SHORE_TIMEOUT_TICKS = 160;
	private static final int ESCAPE_WATCH_TICKS = 20 * 30;
	private static final int ESCAPE_REPLAN_INTERVAL = 20;
	private static final int ESCAPE_REPLAN_LIMIT = 2;
	public static final int REPLAN_LOOKAHEAD = 12;
	private static final int BURN_REPLAN_INTERVAL = 10;
	/**
	 * 分段循環停下時的提示：先靠近只走不挖不放走得到的地方，再過去要挖或要搭的路一次搜尋算不完
	 * (挖一格的加價見 {@code NavCosts.BREAK_PENALTY_TICKS})，清掉附近的障礙或換個近一點的點都沒有用。
	 */
	static final String LOOP_HINT = "the rest of the way needs digging or building that one search cannot cover: "
		+ "make_path toward the destination from here, or goto a point you know is reachable along the way";
	/**
	 * 省略 y 時，離目標水平距離在到達範圍外這麼多格內才算落腳格。取捨：要大於 0，才能在水平目標判定到達前換掉；
	 * 越遠換，玩家當下的高度越不代表目標附近的地形，參考層容易挑到地底洞穴。取一個區塊寬(16 格)折衷。
	 */
	static final int LANDING_RESOLVE_MARGIN = 16;
	/** 離目標的估計距離比之前最近時又近了這麼多格才算有進展；原地小幅晃動不算。 */
	private static final double PROGRESS_BLOCKS = 1.0;
	/** 中心那欄還沒載入、算不出落腳格時，隔多久(tick)再試。 */
	private static final int LANDING_RETRY_TICKS = 20;
	/**
	 * 走路時往前看幾步導航用不用手：這幾步都不挖、不放方塊，手才讓給只要手的反射(邊走邊吃)。
	 * 設計取捨：10 步，衝刺約 2 秒內會走到；放大會更少機會邊走邊吃，縮小會在快要挖或放時才把手收回來。
	 */
	private static final int HANDS_FREE_STEPS = 10;
	/**
	 * 目標懸在虛空上：到達範圍內每一欄都已載入、整欄沒有方塊。導航走不到目標時會走到水平上離它最近的島邊，
	 * 終界外島的邊常是一格一階往下、只有 1 格厚的斜坡，容易滑下去。有一欄還沒載入就不知道，當成不是。
	 */
	public static boolean overVoid(Goal.NearColumn goal, ColumnProbe column) {
		int range = goal.range();
		for (int dx = -range; dx <= range; dx++) {
			for (int dz = -range; dz <= range; dz++) {
				if (!goal.reached(goal.x() + dx, 0, goal.z() + dz)) continue;
				if (column.at(goal.x() + dx, goal.z() + dz) != Column.EMPTY) return false;
			}
		}
		return true;
	}

	/** 一欄的狀態({@link #overVoid} 用)。 */
	public enum Column {
		UNLOADED, EMPTY, SOLID
	}

	@FunctionalInterface
	public interface ColumnProbe {
		Column at(int x, int z);
	}

	/**
	 * 客戶端世界的欄狀態：WORLD_SURFACE 高度圖會同步到客戶端，整欄沒有方塊時是世界最低高度。
	 * 載入與否要問 chunk source：ClientLevel.hasChunk 一律回 true，沒載入的區塊會被當成空的。
	 */
	public static ColumnProbe columns(Level level) {
		return (x, z) -> {
			if (!level.getChunkSource().hasChunk(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(z))) return Column.UNLOADED;
			return level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) <= level.getMinY() ? Column.EMPTY : Column.SOLID;
		};
	}

	/** 省略 y 時先用只看水平的 {@link Goal.NearColumn}(沿地形走，避免山地猜錯海拔)，走近後換成 {@link Goal.Landing}。 */
	private Goal goal;
	private final String where;
	private final int targetX, targetZ;
	/** 省略 y 時為 null，只算水平距離。 */
	private final Integer targetY;
	private double bestDistance = Double.POSITIVE_INFINITY;
	private final ShoreExit shore = new ShoreExit(kit.body, walk());
	private final Attempts shoreExits = new Attempts(StuckPolicy.MAX_ATTEMPTS);
	/** 算好了、下一段要換上的落腳格目標。 */
	private Goal.Landing pendingLanding;
	/** 導航走不下去了(停下又沒到)。 */
	private boolean stranded;
	/** 最近這一段路的走路步驟(走不到時向它問原因)。 */
	private WalkTo leg;
	/** 剛脫身：接下來一段路要留意追兵有沒有移到路線上。 */
	private boolean escapeArmed;
	private int escapeReplans;
	private List<DangerZones.Zone> routeThreats = List.of();
	private Set<BlockPos> routeBurnEdges = Set.of();
	/** 上一次想重算路線時導航當下不能改道：下一個 tick 就再看一次。 */
	private boolean burnCheckSoon;
	private boolean threatCheckSoon;
	/** 往正上方的高處墊不上去時改用較低的放方塊成本再算一次(見 {@link #isTallClimb})。 */
	private boolean cheapScaffold;
	/** 導航沿路放了、挖了什麼(回報用)；反射接手期間的不算。 */
	private final PathChanges changes = new PathChanges(events, kit.tracker, () -> !suspended);

	public GotoTask(Kit kit, String name, Goal goal, String where, BlockPos target) {
		this(kit, name, goal, where, target.getX(), target.getY(), target.getZ());
	}

	public GotoTask(Kit kit, String name, Goal goal, String where, int targetX, Integer targetY, int targetZ) {
		super(kit, name);
		// 脫身後的第一段路會短暫檢查追兵移動，原本的目的地及任務逾時照舊
		events.whenEscapeEnded(() -> escapeArmed = true);
		this.goal = goal;
		this.where = where;
		this.targetX = targetX;
		this.targetY = targetY;
		this.targetZ = targetZ;
	}

	/** 目標在頭頂上方的高處：要往上 {@link Nav#TALL_CLIMB_BLOCKS} 格以上，而且水平距離不超過高度差(主要是往上，不是往遠處)。 */
	static boolean isTallClimb(int px, int py, int pz, int tx, Integer ty, int tz) {
		if (ty == null) return false;
		int up = ty - py;
		double dx = (double) px - tx, dz = (double) pz - tz;
		return up >= Nav.TALL_CLIMB_BLOCKS && dx * dx + dz * dz <= (double) up * up;
	}

	private boolean retryTallClimb(Minecraft mc) {
		BlockPos at = mc.player.blockPosition();
		if (cheapScaffold || !isTallClimb(at.getX(), at.getY(), at.getZ(), targetX, targetY, targetZ)) return false;
		cheapScaffold = true;
		kit.log.log(ActionLog.Source.ai, "goto_replan", "tall climb from=" + at.toShortString());
		return true;
	}

	/** 玩家到目標的直線格數(省略 y 時只算水平距離)。 */
	static int distanceBlocks(int px, int py, int pz, int tx, Integer ty, int tz) {
		double dx = (double) px - tx;
		double dz = (double) pz - tz;
		double dy = ty == null ? 0.0 : (double) py - ty;
		return (int) Math.round(Math.sqrt(dx * dx + dy * dy + dz * dz));
	}

	@Override
	protected TaskPolicy.Builder declare() {
		// 目的地固定：算不出完整路線時先走到確認回得來、更靠近的地方
		return super.declare().path(() -> PathRules.FREE.cheapScaffold(cheapScaffold).approach(true));
	}

	@Override
	public String describe() {
		var p = Minecraft.getInstance().player;
		if (p == null) return "走到目標";
		BlockPos bp = p.blockPosition();
		return "走到目標，剩 " + distanceBlocks(bp.getX(), bp.getY(), bp.getZ(), targetX, targetY, targetZ) + " 格";
	}

	/** 進度帶著導航沿路的挖放({@link PathChanges#note})：抵達、走不到與取消的結案都附上進度，失敗前已經放了、挖了的也照實回報。 */
	@Override
	public String progress() {
		var p = Minecraft.getInstance().player;
		if (p == null) return "-";
		return Kv.of().raw("target=" + where + " blocks_left=" + (int) Goals.distance(goal, kit.nav.feet()) + landingNote())
			.raw(changes.note()).toString();
	}

	/** 換成落腳格目標後回報參考層的腳高度。 */
	private String landingNote() {
		return goal instanceof Goal.Landing landing ? " layer_y=" + landing.layerY() : "";
	}

	/** 水平距離進入 range + {@link #LANDING_RESOLVE_MARGIN} 內才算落腳格。 */
	static boolean withinLandingReach(int px, int pz, Goal.NearColumn goal) {
		long dx = (long) px - goal.x();
		long dz = (long) pz - goal.z();
		long reach = (long) goal.range() + LANDING_RESOLVE_MARGIN;
		return dx * dx + dz * dz <= reach * reach;
	}

	/** 省略 y 的目標走近了：該把只看水平的目標換成落腳格了。 */
	private boolean landingDue() {
		if (!(goal instanceof Goal.NearColumn xz) || targetY != null || pendingLanding != null) return false;
		BlockPos feet = kit.nav.feet();
		return withinLandingReach(feet.getX(), feet.getZ(), xz);
	}

	/** 算落腳格；中心那欄還沒載入就算不出來，先照水平目標走，稍後再試。 */
	private void resolveLanding(Minecraft mc) {
		Goal.NearColumn xz = (Goal.NearColumn) goal;
		pendingLanding = LandingSpots.resolve(xz.x(), xz.z(), xz.range(), kit.nav.feet().getY(), mc.level.getMinY(), LandingSpots.probe(mc.level));
	}

	@Override
	protected void start(Minecraft mc) {
		bestDistance = Goals.distance(goal, kit.nav.feet());
	}

	/** 和導航判斷這一趟走完了沒用同一份({@link blockagent.game.nav.Nav#reached})，不然導航說到了、這裡卻說沒到。 */
	private boolean reached() {
		return kit.nav.reached(goal);
	}

	/**
	 * 一段一段走到目標：每段交給導航走，同時監看路線(前方新出現會燒到的格子、剛脫身後追兵移到路線上就重算)。
	 * 省略 y 的目標走近後換成只接受現有落腳格的目標再走一段，避免尋路挖洞或爬上牆頂交差。
	 * 導航走不下去時：人在水裡就先上岸({@link ShoreExit}：淺水沿水面走回岸邊，深水游到最近的站位)；
	 * 目標在頭頂高處就改用便宜的墊方塊成本再算一次；都不行才失敗。
	 */
	@Override
	protected Step flow(Minecraft mc) {
		return Steps.loop(this::nextLeg);
	}

	@Override
	protected String result(Minecraft mc) {
		return "arrived=" + where + landingNote();
	}

	/** 下一段路；到了回 null。 */
	private Step nextLeg() {
		Minecraft mc = Minecraft.getInstance();
		if (landingDue()) resolveLanding(mc);
		if (pendingLanding != null) {
			Goal.Landing landing = pendingLanding;
			pendingLanding = null;
			if (landing.isEmpty()) {
				return Steps.result(Outcome.unmet(ErrorCode.PATH_BLOCKED, "no spot to stand or float on within range of " + where)
					.hint("pick another spot, or give y"));
			}
			goal = landing;
			bestDistance = Goals.distance(goal, kit.nav.feet());
			kit.log.log(ActionLog.Source.ai, "goto_landing", "target=" + where + " layer_y=" + landing.layerY());
		}
		if (reached()) return null;
		BlockPos toward = new BlockPos(targetX, targetY != null ? targetY : mc.player.getBlockY(), targetZ);
		WalkTo walk = WalkTo.toward(this, goal, toward, _ -> reached() || pendingLanding != null, _ -> {
			stranded = true;
			return Outcome.OK;
		});
		leg = walk;
		Step progress = _ -> {
			double left = Goals.distance(goal, kit.nav.feet());
			if (left + PROGRESS_BLOCKS < bestDistance) {
				bestDistance = left;
				markProgress();
			}
			return Outcome.PENDING;
		};
		Step landingWatch = Steps.loop(() -> Steps.seq(Wait.until(_ -> landingDue()), Steps.run(this::resolveLanding),
			Wait.until(_ -> true).atLeast(LANDING_RETRY_TICKS)));
		// 這一段只叫導航走，自己不動手；導航接下來要挖、要放方塊時才用到手
		Step watched = Steps.using(() -> kit.nav.handsFree(HANDS_FREE_STEPS) ? Channel.WALKING : Channel.ALL,
			Steps.during(Steps.during(Steps.during(Steps.during(walk, progress), landingWatch), burnWatch()), threatWatch()));
		return Steps.seq(Steps.run(_ -> {
			stranded = false;
			routeBurnEdges = kit.burnEdges.snapshot();
		}), watched, Steps.defer(this::rescue));
	}

	/** 導航走不下去時的補救；補救不了就以走不到失敗。 */
	private Step rescue() {
		Minecraft mc = Minecraft.getInstance();
		if (!stranded) return null;
		stranded = false;
		NavOutcome why = leg == null ? null : leg.failure();
		// 導航自己已因搜尋預算用完(含分段循環)或區塊未載入停在可撤回的水流格，不退回岸邊重來避免來回進出水流
		boolean navReachedLimit = why != null && (why.reason() == NavOutcome.Reason.BUDGET_EXHAUSTED
			|| why.reason() == NavOutcome.Reason.PARTIAL_LOOP || why.reason() == NavOutcome.Reason.UNLOADED_CHUNK);
		if (!navReachedLimit) {
			if (startShoreExit(mc)) return shoreWalk();
			if (ShoreExit.inWater(mc)) return Steps.result(stuckInWater(mc));
		}
		if (retryTallClimb(mc)) return null;
		Outcome blocked = Outcome.unmet(ErrorCode.PATH_BLOCKED, noPath(mc));
		return Steps.result(why != null && why.reason() == NavOutcome.Reason.PARTIAL_LOOP ? blocked.hint(LOOP_HINT) : blocked);
	}

	/** 走不到又困在水裡、上不了岸：導航停下的原因放前面(上岸失敗不是走不到的原因)，再說為什麼上不了岸。 */
	private Outcome stuckInWater(Minecraft mc) {
		return Outcome.unmet(ErrorCode.PATH_BLOCKED, noPath(mc) + "; " + shore.failure()).hint(ShoreExit.NO_ROUTE_HINT);
	}

	/** 走不到的說明：導航有交代原因時附上原因、停在哪裡、離目的地還有幾格(先靠近了一段也不算抵達)。 */
	private String noPath(Minecraft mc) {
		NavOutcome why = leg == null ? null : leg.failure();
		if (why == null) return "no path to " + where + " (blocked, too far, or chunks not loaded)";
		BlockPos at = mc.player.blockPosition();
		return "no path to " + where + ": " + why.detail() + "; stopped at " + at.toShortString() + ", "
			+ distanceBlocks(at.getX(), at.getY(), at.getZ(), targetX, targetY, targetZ) + " blocks away";
	}

	/** 路線前方新出現會燒到的格子(岩漿流過來、火燒過來)就重算；每 {@link #BURN_REPLAN_INTERVAL} 看一次。 */
	private Step burnWatch() {
		return Steps.loop(() -> Steps.seq(
			Wait.until(m -> {
				Set<BlockPos> edges = kit.burnEdges.snapshot();
				return m.player.onGround() && !edges.isEmpty() && edges != routeBurnEdges && kit.nav.state().walking();
			}),
			Steps.run(_ -> burnCheckSoon = replanIfBurnEdgeAppeared()),
			Steps.defer(() -> Wait.until(_ -> true).atLeast(burnCheckSoon ? 1 : BURN_REPLAN_INTERVAL))));
	}

	/** 導航當下不能改道、要下一個 tick 再看回 true。 */
	private boolean replanIfBurnEdgeAppeared() {
		Set<BlockPos> edges = kit.burnEdges.snapshot();
		for (BlockPos pos : kit.nav.routeAhead(REPLAN_LOOKAHEAD)) {
			if (!edges.contains(pos) || routeBurnEdges.contains(pos)) continue;
			if (!kit.nav.canReroute()) return true;
			if (!restartPath()) return true;
			kit.log.log(ActionLog.Source.ai, "goto_replan", "burn edge at=" + pos.toShortString());
			return false;
		}
		return false;
	}

	/** 取消目前的路線、照同一個目標重算；導航沒能取消(只清掉流程、保留當前一步)回 false。 */
	private boolean restartPath() {
		boolean cancelled = kit.nav.cancel();
		if (cancelled) routeBurnEdges = kit.burnEdges.snapshot();
		// 取消後立刻把原目標交回導航重新算路
		walk().to(goal);
		return cancelled;
	}

	/**
	 * 剛脫身後的 {@link #ESCAPE_WATCH_TICKS} 內，每 {@link #ESCAPE_REPLAN_INTERVAL} 看一次追兵有沒有移到路線上，
	 * 最多重算 {@link #ESCAPE_REPLAN_LIMIT} 次。
	 */
	private Step threatWatch() {
		Step check = Steps.seq(
			Steps.defer(() -> Wait.until(_ -> true).atLeast(threatCheckSoon ? 1 : ESCAPE_REPLAN_INTERVAL)),
			Wait.until(m -> m.player.onGround() && kit.nav.state().walking()),
			Steps.run(m -> threatCheckSoon = replanIfThreatMoved(m)));
		Step window = Steps.within(ESCAPE_WATCH_TICKS, Steps.loop(() -> escapeReplans >= ESCAPE_REPLAN_LIMIT ? null : check), _ -> Outcome.OK);
		return Steps.loop(() -> Steps.seq(
			Wait.until(_ -> escapeArmed),
			Steps.run(_ -> {
				escapeArmed = false;
				escapeReplans = 0;
				threatCheckSoon = false;
				routeThreats = kit.danger.snapshot();
			}),
			// 又脫身一次就重新開始這段留意的時間
			Steps.until(_ -> escapeArmed, window),
			Wait.until(_ -> escapeArmed)));
	}

	/** 導航當下不能改道、要下一個 tick 再看回 true。 */
	private boolean replanIfThreatMoved(Minecraft mc) {
		long now = kit.tick();
		List<BlockPos> upcoming = kit.nav.routeAhead(REPLAN_LOOKAHEAD);
		if (upcoming.isEmpty()) return false;
		BlockPos here = mc.player.blockPosition();
		for (DangerZones.Zone zone : kit.danger.snapshot()) {
			// 位置沒實質改變的怪或已離開視野的記憶，原路徑已經考慮過。
			if (zone.until() > now || routeThreats.stream().anyMatch(old -> old.entityId() == zone.entityId()
				&& old.radius() == zone.radius() && old.center().distSqr(zone.center()) < 4)) continue;
			double maxDistance = Math.min(here.distSqr(zone.center()), (double) zone.radius() * zone.radius());
			for (BlockPos pos : upcoming) {
				if (pos.distSqr(zone.center()) >= maxDistance) continue;
				if (!kit.nav.canReroute()) return true;
				if (!restartPath()) return true;
				escapeReplans++;
				routeThreats = kit.danger.snapshot();
				kit.log.log(ActionLog.Source.ai, "goto_replan", "moving threat=" + zone.what()
					+ " at=" + zone.center().toShortString());
				return false;
			}
		}
		return false;
	}

	/** 只有正常尋路失敗、人在水裡(地底也算)，才嘗試上岸：淺水沿水面走回最近的乾地，深水游到最近的站位。 */
	private boolean startShoreExit(Minecraft mc) {
		if (shoreExits.spent()) return false;
		BlockPos start = mc.player.blockPosition();
		// 同樣近的岸邊先找靠近原目標的方向。
		if (!shore.start(mc, kit.tick() + SHORE_TIMEOUT_TICKS,
			Comparator.comparingDouble(d -> Goals.distance(goal, start.relative(d))))) {
			return false;
		}
		shoreExits.take();
		markProgress();
		return true;
	}

	/** 上岸；站得住了就回去接著走。 */
	private Step shoreWalk() {
		return new Step() {
			@Override
			public Outcome tick(Minecraft mc) {
				return switch (shore.tick(mc, kit.tick(), kit.userLooking(), GotoTask.this::markProgress)) {
					case ARRIVED -> {
						markProgress();
						yield Outcome.OK;
					}
					case FAILED -> ShoreExit.inWater(mc) ? stuckInWater(mc)
						: Outcome.unmet(ErrorCode.PATH_BLOCKED, noPath(mc) + "; could not reach dry ground from shallow water")
							.hint("move to the bank and retry goto");
					case WALKING -> Outcome.PENDING;
				};
			}

			@Override
			public void release(Minecraft mc) {
				shore.stop();
			}

			@Override
			public boolean moving() {
				return true;
			}
		};
	}
}
