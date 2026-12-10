package blockagent.game.tasks.move;


import blockagent.game.tasks.ShoreExit;
import blockagent.game.tasks.Task;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalXZ;
import blockagent.core.StuckPolicy;
import blockagent.game.ActionLog;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.combat.DangerZones;
import blockagent.mcp.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** 走到某處(Baritone CustomGoalProcess)。 */
public final class GotoTask extends Task {
	private static final int SHORE_TIMEOUT_TICKS = 160;
	private static final int ESCAPE_WATCH_TICKS = 20 * 30;
	private static final int ESCAPE_REPLAN_INTERVAL = 20;
	private static final int ESCAPE_REPLAN_LIMIT = 2;
	public static final int REPLAN_LOOKAHEAD = 12;
	private static final int BURN_REPLAN_INTERVAL = 10;
	/**
	 * 省略 y 時，離目標水平距離在到達範圍外這麼多格內才算落腳格。取捨：要大於 0，才能在水平目標判定到達前換掉；
	 * 越遠換，玩家當下的高度越不代表目標附近的地形，參考層容易挑到地底洞穴。取一個區塊寬(16 格)折衷。
	 */
	static final int LANDING_RESOLVE_MARGIN = 16;
	/** 中心那欄還沒載入、算不出落腳格時，隔多久(tick)再試。 */
	private static final int LANDING_RETRY_TICKS = 20;
	/** 只比對水平座標的目標(省略 y 時離目標還遠的那段用，沿地形走，避免山地猜錯海拔；走近後換成 {@link GoalLanding})。 */
	public record GoalNearXZ(int x, int z, int range) implements Goal {
		@Override
		public boolean isInGoal(int px, int py, int pz) {
			long dx = (long) px - x;
			long dz = (long) pz - z;
			return dx * dx + dz * dz <= (long) range * range;
		}

		@Override
		public double heuristic(int px, int py, int pz) {
			return GoalXZ.calculate(px - x, pz - z);
		}

		@Override
		public double heuristic() {
			return GoalXZ.calculate(range, 0);
		}

		/**
		 * 目標懸在虛空上：到達範圍內每一欄都已載入、整欄沒有方塊。Baritone 走不到目標時會走到水平上離它最近的島邊，
		 * 終界外島的邊常是一格一階往下、只有 1 格厚的斜坡，容易滑下去。有一欄還沒載入就不知道，當成不是。
		 */
		public boolean overVoid(ColumnProbe column) {
			for (int dx = -range; dx <= range; dx++) {
				for (int dz = -range; dz <= range; dz++) {
					if (!isInGoal(x + dx, 0, z + dz)) continue;
					if (column.at(x + dx, z + dz) != Column.EMPTY) return false;
				}
			}
			return true;
		}
	}

	/** 一欄的狀態(GoalNearXZ.overVoid 用)。 */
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

	/** 省略 y 時先用 {@link GoalNearXZ}，走近後換成 {@link GoalLanding}。 */
	private Goal goal;
	private final String where;
	private final int targetX, targetZ;
	/** 省略 y 時為 null，只算水平距離。 */
	private final Integer targetY;
	private int idleTicks;
	private double bestHeuristic = Double.POSITIVE_INFINITY;
	private final ShoreExit shore = new ShoreExit();
	private int shoreAttempts;
	private long escapeWatchArmedAt = Long.MIN_VALUE / 2;
	private long escapeWatchUntil;
	private long nextThreatCheck;
	private int escapeReplans;
	private List<DangerZones.Zone> routeThreats = List.of();
	private Set<BlockPos> routeBurnEdges = Set.of();
	private long nextBurnCheck;
	private long nextLandingTry;
	/** 往正上方的高處墊不上去時改用 Baritone 預設的放方塊成本再算一次(見 {@link #isTallClimb})。 */
	private boolean cheapScaffold;

	public GotoTask(Agent agent, String name, Goal goal, String where, BlockPos target) {
		this(agent, name, goal, where, target.getX(), target.getY(), target.getZ());
	}

	public GotoTask(Agent agent, String name, Goal goal, String where, int targetX, Integer targetY, int targetZ) {
		super(agent, name);
		this.goal = goal;
		this.where = where;
		this.targetX = targetX;
		this.targetY = targetY;
		this.targetZ = targetZ;
	}

	/**
	 * 往上墊這麼多格以上才算高處：{@link Bari#BLOCK_PLACEMENT_PENALTY} 下每墊一格約 74 tick，
	 * Baritone 的啟發值每往上一格只估約 2.5 tick(javap baritone {@code GoalYLevel.calculate}：{@code JUMP_ONE_BLOCK_COST})，
	 * 差額要靠展開周圍的平地補足。4 格(翻牆)以內多展開的範圍 2 秒內算得完；
	 * 再高就得把方圓上百格都展開，搜尋必定逾時而回報無路。
	 */
	static final int TALL_CLIMB_BLOCKS = 5;

	/** 目標在頭頂上方的高處：要往上 {@link #TALL_CLIMB_BLOCKS} 格以上，而且水平距離不超過高度差(主要是往上，不是往遠處)。 */
	static boolean isTallClimb(int px, int py, int pz, int tx, Integer ty, int tz) {
		if (ty == null) return false;
		int up = ty - py;
		double dx = (double) px - tx, dz = (double) pz - tz;
		return up >= TALL_CLIMB_BLOCKS && dx * dx + dz * dz <= (double) up * up;
	}

	@Override
	public boolean cheapScaffold() {
		return cheapScaffold;
	}

	private boolean retryTallClimb(Minecraft mc) {
		BlockPos at = mc.player.blockPosition();
		if (cheapScaffold || !isTallClimb(at.getX(), at.getY(), at.getZ(), targetX, targetY, targetZ)) return false;
		cheapScaffold = true;
		Bari.applySettings();
		idleTicks = 0;
		restartPath();
		agent.log.log(ActionLog.Source.ai, "goto_replan", "tall climb from=" + at.toShortString());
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
	public String describe() {
		var p = Minecraft.getInstance().player;
		if (p == null) return "走到目標";
		BlockPos bp = p.blockPosition();
		return "走到目標，剩 " + distanceBlocks(bp.getX(), bp.getY(), bp.getZ(), targetX, targetY, targetZ) + " 格";
	}

	@Override
	public String progress() {
		var p = Minecraft.getInstance().player;
		if (p == null) return "-";
		return "target=" + where + " cost_left=" + (int) Math.sqrt(Math.max(0, goal.heuristic(p.blockPosition()))) + landingNote();
	}

	/** 換成落腳格目標後回報參考層的腳高度。 */
	private String landingNote() {
		return goal instanceof GoalLanding landing ? " layer_y=" + landing.layerY() : "";
	}

	/** 水平距離進入 range + {@link #LANDING_RESOLVE_MARGIN} 內才算落腳格。 */
	static boolean withinLandingReach(int px, int pz, GoalNearXZ goal) {
		long dx = (long) px - goal.x();
		long dz = (long) pz - goal.z();
		long reach = (long) goal.range() + LANDING_RESOLVE_MARGIN;
		return dx * dx + dz * dz <= reach * reach;
	}

	/**
	 * 省略 y 的目標走近了：換成只接受現有落腳格的目標，避免 Baritone 挖洞或爬上牆頂交差。
	 * 換了(或範圍內沒有落腳格而失敗)回傳 true；中心那欄還沒載入就先照水平目標走，稍後再試。
	 */
	private boolean switchToLanding(Minecraft mc) {
		if (!(goal instanceof GoalNearXZ xz) || targetY != null || agent.tick() < nextLandingTry) return false;
		BlockPos feet = Bari.playerFeet();
		if (!withinLandingReach(feet.getX(), feet.getZ(), xz)) return false;
		GoalLanding landing = GoalLanding.resolve(xz.x(), xz.z(), xz.range(), feet.getY(), mc.level.getMinY(), GoalLanding.probe(mc.level));
		if (landing == null) {
			nextLandingTry = agent.tick() + LANDING_RETRY_TICKS;
			return false;
		}
		if (landing.isEmpty()) {
			fail(ErrorCode.PATH_BLOCKED, "no spot to stand or float on within range of " + where,
				"pick another spot, or give y");
			return true;
		}
		goal = landing;
		bestHeuristic = goal.heuristic(feet);
		agent.log.log(ActionLog.Source.ai, "goto_landing", "target=" + where + " layer_y=" + landing.layerY());
		startPath();
		return true;
	}

	@Override
	public boolean moves() {
		return true;
	}

	@Override
	protected void start(Minecraft mc) {
		bestHeuristic = goal.heuristic(mc.player.blockPosition());
		if (!switchToLanding(mc)) startPath();
	}

	private void startPath() {
		routeBurnEdges = agent.burnEdges.snapshot();
		path(goal);
	}

	@Override
	protected void tick(Minecraft mc) {
		if (switchToLanding(mc)) return;
		// 落腳格照 Baritone 認定的腳位置算(薄地板、半磚上跟 blockPosition 差一格)
		BlockPos feet = goal instanceof GoalLanding ? Bari.playerFeet() : mc.player.blockPosition();
		if (goal.isInGoal(feet)) {
			done("arrived=" + where + landingNote());
			return;
		}
		if (shore.active()) {
			walkToShore(mc);
			return;
		}
		if (replanIfBurnEdgeAppeared(mc) || replanIfThreatMoved(mc)) return;
		double h = goal.heuristic(mc.player.blockPosition());
		if (h + 4.0 < bestHeuristic) {
			bestHeuristic = h;
			markProgress();
		}
		if (!Bari.isWalking()) {
			if (++idleTicks > StuckPolicy.IDLE_CONFIRM_TICKS && !startShoreExit(mc)) {
				if (ShoreExit.inWater(mc)) {
					fail(ErrorCode.PATH_BLOCKED, ShoreExit.NO_ROUTE_REASON, ShoreExit.NO_ROUTE_HINT);
				} else if (!retryTallClimb(mc)) {
					fail(ErrorCode.PATH_BLOCKED, "no path to " + where + " (blocked, too far, or chunks not loaded)");
				}
			}
		} else {
			idleTicks = 0;
		}
	}

	/** 脫身後的第一段路會短暫檢查追兵移動，原本的目的地及任務逾時照舊。 */
	@Override
	public void onEscapeReflexEnded() {
		long now = agent.tick();
		escapeWatchArmedAt = now;
		escapeWatchUntil = now + ESCAPE_WATCH_TICKS;
		nextThreatCheck = now + ESCAPE_REPLAN_INTERVAL;
		escapeReplans = 0;
	}

	private boolean replanIfBurnEdgeAppeared(Minecraft mc) {
		long now = agent.tick();
		if (now < nextBurnCheck || !mc.player.onGround()) return false;
		Set<BlockPos> edges = agent.burnEdges.snapshot();
		if (edges.isEmpty() || edges == routeBurnEdges) return false;
		if (!Bari.hasCurrentPath()) return false;
		nextBurnCheck = now + BURN_REPLAN_INTERVAL;
		var upcoming = Bari.upcomingPath(REPLAN_LOOKAHEAD);
		if (upcoming.isEmpty()) return false;
		for (BlockPos pos : upcoming) {
			if (!edges.contains(pos) || routeBurnEdges.contains(pos)) continue;
			if (!Bari.safeToReplan()) {
				nextBurnCheck = now + 1;
				return false;
			}
			if (restartPath()) {
				agent.log.log(ActionLog.Source.ai, "goto_replan", "burn edge at=" + pos.toShortString());
			} else {
				nextBurnCheck = now + 1;
			}
			return true;
		}
		return false;
	}

	private boolean restartPath() {
		boolean cancelled = Bari.cancelPathing();
		// Baritone 可能清掉流程、保留當前一步，這時也要交回原目標。
		if (cancelled) startPath();
		else path(goal);
		return cancelled;
	}

	private boolean replanIfThreatMoved(Minecraft mc) {
		long now = agent.tick();
		if (now >= escapeWatchUntil || now < nextThreatCheck || escapeReplans >= ESCAPE_REPLAN_LIMIT
			|| !mc.player.onGround()) return false;
		if (!Bari.hasCurrentPath()) return false;
		nextThreatCheck = now + ESCAPE_REPLAN_INTERVAL;
		var upcoming = Bari.upcomingPath(REPLAN_LOOKAHEAD);
		if (upcoming.isEmpty()) return false;
		BlockPos here = mc.player.blockPosition();
		for (DangerZones.Zone zone : agent.danger.snapshot()) {
			// 位置沒實質改變的怪或已離開視野的記憶，原路徑已經考慮過。
			if (zone.until() > now || routeThreats.stream().anyMatch(old -> old.entityId() == zone.entityId()
				&& old.radius() == zone.radius() && old.center().distSqr(zone.center()) < 4)) continue;
			double maxDistance = Math.min(here.distSqr(zone.center()), (double) zone.radius() * zone.radius());
			for (BlockPos pos : upcoming) {
				if (pos.distSqr(zone.center()) >= maxDistance) continue;
				if (!Bari.safeToReplan()) {
					nextThreatCheck = now + 1;
					return false;
				}
				if (restartPath()) {
					escapeReplans++;
					routeThreats = agent.danger.snapshot();
					agent.log.log(ActionLog.Source.ai, "goto_replan", "moving threat=" + zone.what()
						+ " at=" + zone.center().toShortString());
				} else {
					nextThreatCheck = now + 1;
				}
				return true;
			}
		}
		return false;
	}

	/** 只有正常尋路失敗、腳底有支撐的室外淺水，才嘗試沿水面走回最近的乾地。 */
	private boolean startShoreExit(Minecraft mc) {
		if (StuckPolicy.isExhausted(shoreAttempts)) return false;
		BlockPos start = mc.player.blockPosition();
		// 同樣近的岸邊先找靠近原目標的方向。
		if (!shore.start(mc, agent.tick() + SHORE_TIMEOUT_TICKS,
			Comparator.comparingDouble(d -> goal.heuristic(start.relative(d))), true)) {
			return false;
		}
		shoreAttempts++;
		markProgress();
		return true;
	}

	private void walkToShore(Minecraft mc) {
		switch (shore.tick(mc, agent.tick(), agent.control.userLooking(), this::markProgress)) {
			case ARRIVED -> {
				idleTicks = 0;
				markProgress();
				startPath();
			}
			case FAILED -> {
				if (ShoreExit.inWater(mc)) {
					fail(ErrorCode.PATH_BLOCKED, ShoreExit.NO_ROUTE_REASON, ShoreExit.NO_ROUTE_HINT);
				} else {
					fail(ErrorCode.PATH_BLOCKED, "could not reach dry ground from shallow water", "move to the bank and retry goto");
				}
			}
			case WALKING -> {
			}
		}
	}

	@Override
	protected void onStop(Minecraft mc) {
		shore.stop(mc);
		Bari.stopAll();
	}

	public static boolean shouldShiftEscapeWatch(long watchUntil, long armedAt, long suspendedAt) {
		return watchUntil > 0 && armedAt <= suspendedAt;
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		if (shouldShiftEscapeWatch(escapeWatchUntil, escapeWatchArmedAt, suspendedAt)) {
			escapeWatchArmedAt += pausedTicks;
			escapeWatchUntil += pausedTicks;
			if (nextThreatCheck > 0) nextThreatCheck += pausedTicks;
		}
		shore.shiftDeadline(pausedTicks);
	}

	@Override
	protected void onResume(Minecraft mc) {
		if (agent.tick() < escapeWatchUntil) routeThreats = agent.danger.snapshot();
		startPath();
	}
}
