package blockagent.game.nav;

import blockagent.core.body.Channel;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.NavCosts;
import blockagent.core.nav.PathStep;
import blockagent.core.result.Outcome;
import blockagent.core.world.DoorwayPolicy;
import blockagent.game.act.Body;
import blockagent.game.act.Moves;
import blockagent.game.act.UseBlock;
import blockagent.game.scan.Reach;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 基本移動與木門、柵欄門的執行驅動：
 * {@link MoveKind#WALK}、{@link MoveKind#DIAGONAL}、{@link MoveKind#STEP_UP}、
 * {@link MoveKind#STEP_DOWN}、{@link MoveKind#FALL}、{@link MoveKind#PASS_DOOR}。
 *
 * <p>到達半徑、高度容許值與起跳距離這些門檻是對著離線執行器測試(原版碰撞與按鍵物理)調出來的，
 * 沒有逐一量過邊界，也沒有在實機量過(未驗證)；有原版依據的另外註明。
 */
final class WalkDrivers {
	/** 轉彎或終點的水平到達容許半徑(格)。 */
	static final double TIGHT_ARRIVAL = 0.22;
	/** 連續同方向直走時的水平切換半徑(格)，減少每格煞車停頓。 */
	static final double SMOOTH_ARRIVAL = 0.34;
	/** 過門時垂直於前進軸的對齊容許誤差(格；開著的門板旁餘裕約 0.0125 格，進門前須收斂到此門檻內)。 */
	private static final double DOOR_CENTER_TOL = 0.018;
	/** 過門進入前先在門前中線對齊的鬆門檻(超過就先橫移對中線)。 */
	private static final double DOOR_PREALIGN_TOL = 0.055;
	/** 連續無水平進展且受實體阻擋達此次數後，回報實體阻擋供上層加短暫懲罰重算。 */
	static final int ENTITY_STALL_LIMIT = 10;
	/** 原版開始衝刺的最低飢餓值(26.3 {@code LocalPlayer.hasEnoughFoodToSprint}：food > 6)。 */
	private static final int MIN_SPRINT_FOOD = 6;
	/** 判斷高度差超過原版自動跨上上限({@link NavCosts#MAX_AUTO_STEP_HEIGHT})時留的餘裕(格；站面高度有浮點誤差)。 */
	static final double AUTO_STEP_EPS = 0.02;
	/** 走到終點前最後這段距離(格)內放開衝刺，免得衝過頭。 */
	private static final double SPRINT_RELEASE_DIST = 0.45;
	/** 沿前進方向離起點格心不到這麼遠(格)算還在門前，偏離中線時先橫移對齊。 */
	private static final double DOOR_APPROACH_ALONG = 0.15;
	/** 過門時把橫向偏移放大幾倍當成瞄準點的修正量。 */
	private static final double DOOR_LATERAL_GAIN = 2.5;
	/** 離目標的距離一個 tick 至少要縮短這麼多(格)才算有進展。 */
	static final double STALL_PROGRESS_EPS = 0.03;
	/** 平走、斜走、過門算到達時，高度與終點站面的容許差(格；涵蓋半磚與自動跨上的 0.6 格)。 */
	static final double ARRIVAL_Y_TOL = 0.65;
	/** 平走遇到要跳的高度差時，離終點格心這麼近(格)才起跳。 */
	static final double WALK_JUMP_DIST = 1.1;
	/** 上台階的到達半徑比 {@link #TIGHT_ARRIVAL} 多放寬的量(格)。 */
	static final double STEP_UP_ARRIVAL_SLACK = 0.06;
	/** 上台階算到達時，高度可以比終點站面低多少(格)。 */
	static final double STEP_UP_Y_SLACK = 0.08;
	/** 還差這麼高(格)以上才需要按跳(爬過梯子頂緣、卡在台階邊緣)。 */
	static final double MIN_RISE_TO_JUMP = 0.05;
	/** 上台階時離終點格心這麼近(格)才起跳。 */
	static final double STEP_UP_JUMP_DIST = 1.25;
	/** 下台階的到達半徑比 {@link #TIGHT_ARRIVAL} 多放寬的量(格)。 */
	static final double STEP_DOWN_ARRIVAL_SLACK = 0.08;
	/** 下台階算到達時，高度可以比終點站面高多少(格)。 */
	static final double STEP_DOWN_Y_SLACK = 0.2;
	/** 墜落前還站在起點那一層的高度容許差(格)；低於這個就當成已經離地，要落完才能重算。 */
	static final double FALL_EDGE_Y_SLACK = 0.25;
	/** 墜落落地的水平到達半徑(格)。 */
	static final double FALL_ARRIVAL = 0.35;
	/** 墜落算到達時，高度可以比終點站面高多少(格)。 */
	static final double FALL_Y_SLACK = 0.25;
	/** 落地處比預期的站面低這麼多(格)以上，表示原本的地板不見了，要重算。 */
	static final double FELL_PAST_DEPTH = 0.8;
	/**
	 * 目標在身後多近(格)以內退過去、不轉頭({@link #backsUp})。設計取捨：要涵蓋衝過頭的距離
	 * (實玩的導航傾印({@code nav-dumps})裡，下台階、上台階與游泳在半空中衝過中心的 24 次，離中心最遠 0.24 格)，
	 * 又不能大到新的一步從身後起算(相鄰格心相距 1 格，各步最寬的到達半徑 {@link #FALL_ARRIVAL} 0.35 格，新的一步起點離目標至少約 0.65 格)。
	 * 代價：這段距離內移動方向只有 {@link Body#walk} 的八個方向，靠每個 tick 重新瞄準收斂。
	 */
	static final double BACKSTEP_RADIUS = 0.5;
	/** 目標和視角差超過這麼多(度)算在身後；不到的照常轉頭，路線上 90 度的直角轉彎照轉。 */
	private static final float BEHIND_DEGREES = 90f;

	private WalkDrivers() {
	}

	/** 這個檔案提供的驅動。 */
	static Map<MoveKind, StepDriver> drivers() {
		Map<MoveKind, StepDriver> map = new EnumMap<>(MoveKind.class);
		map.put(MoveKind.WALK, new WalkDriver());
		map.put(MoveKind.DIAGONAL, new DiagonalDriver());
		map.put(MoveKind.STEP_UP, new StepUpDriver());
		map.put(MoveKind.STEP_DOWN, new StepDownDriver());
		map.put(MoveKind.FALL, new FallDriver());
		map.put(MoveKind.PASS_DOOR, new PassDoorDriver());
		return map;
	}

	// ---- 共用幾何與轉向 ----

	static Set<Channel> moveChannels(StepDriver.Context ctx) {
		return ctx.userLooking() ? Set.of(Channel.MOVE) : Channel.WALKING;
	}

	private static float yawToward(double dx, double dz) {
		return (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90f;
	}

	/**
	 * 目標在身後(和視角差超過 90 度)而且不到 {@link #BACKSTEP_RADIUS} 時，退過去而不轉頭。
	 * 這種情形是衝過頭一點點：下台階、上台階與游泳要落地或到位才算到，人常在半空中就過了那一格的中心，
	 * 每個 tick 對準中心會把視角整個翻過來，落地後下一步又翻回去。
	 */
	static boolean backsUp(float facingYaw, double dx, double dz, double dist) {
		return dist < BACKSTEP_RADIUS && Math.abs(Mth.wrapDegrees(yawToward(dx, dz) - facingYaw)) > BEHIND_DEGREES;
	}

	static boolean isStraightContinuation(StepDriver.Context ctx, PathStep step) {
		List<PathStep> route = ctx.route();
		int nextIdx = ctx.stepIndex() + 1;
		if (nextIdx >= route.size()) return false;
		PathStep next = route.get(nextIdx);
		boolean nextPassableStraight = next.kind() == MoveKind.WALK || next.kind() == MoveKind.DIAGONAL
			|| (next.kind() == MoveKind.PASS_DOOR && (step.kind() == MoveKind.PASS_DOOR || !next.handsNeeded()));
		if (!nextPassableStraight) {
			return false;
		}
		if (next.toY() != step.toY()) return false;
		int dx1 = step.toX() - step.fromX();
		int dz1 = step.toZ() - step.fromZ();
		int dx2 = next.toX() - next.fromX();
		int dz2 = next.toZ() - next.fromZ();
		// 同方向或 45 度微彎(點積 > 0)可持續衝刺不煞車，90 度急轉或折返才收油
		return dx1 * dx2 + dz1 * dz2 > 0;
	}

	static boolean canSprintNow(StepDriver.Context ctx, PathStep step, boolean nearDoor, double hDist) {
		if (nearDoor) return false;
		PathPolicy policy = ctx.policy();
		if (policy == null || !policy.rules().sprints()) return false;
		LocalPlayer p = ctx.mc().player;
		if (p == null || p.getFoodData().getFoodLevel() <= MIN_SPRINT_FOOD) return false;
		if (isStraightContinuation(ctx, step)) return true;
		// 終點前最後一段直走維持衝刺，最後一小段收油避免衝過頭
		return ctx.stepIndex() == ctx.route().size() - 1 && step.kind() == MoveKind.WALK && hDist > SPRINT_RELEASE_DIST;
	}

	static double expectedDestY(StepDriver.Context ctx, PathStep step) {
		double y = NavWindow.liveStandSurfaceY(ctx.mc().level, step.toX(), step.toY(), step.toZ());
		return Double.isNaN(y) ? step.toY() : y;
	}

	static boolean blockedByEntity(StepDriver.Context ctx, PathStep step) {
		LocalPlayer p = ctx.mc().player;
		if (p == null) return false;
		AABB box = new AABB(step.toX(), step.toY(), step.toZ(),
			step.toX() + 1.0, step.toY() + NavCosts.PLAYER_HEIGHT, step.toZ() + 1.0);
		List<Entity> blockers = Sense.now(ctx.mc()).in(Entity.class, box,
			e -> e != p && e.isAlive() && (e.canBeCollidedWith(p) || e.isPushable()));
		return !blockers.isEmpty();
	}

	/**
	 * 朝目標走：通常先把視角轉向目標再按前進；目標在身後而且很近時({@link #backsUp})不轉頭，
	 * 照現在的視角按後退與左右鍵退過去(原版後退與左右移動和前進一樣快，見 {@link Body#walk})。
	 */
	static void steerHorizontal(StepDriver.Context ctx, double targetX, double targetZ, boolean sprint) {
		LocalPlayer p = ctx.mc().player;
		double dx = targetX - p.getX();
		double dz = targetZ - p.getZ();
		double dist = Math.hypot(dx, dz);
		if (dist < 1e-4) return;
		if (!ctx.userLooking()) {
			float yaw = backsUp(p.getYRot(), dx, dz, dist) ? p.getYRot() : yawToward(dx, dz);
			ctx.navLookYaw(yaw, 0f);
		}
		Vec3 dir = new Vec3(dx / dist, 0.0, dz / dist);
		boolean forward = ctx.body().walk(p, dir);
		if (sprint && forward) ctx.body().press(Body.Key.SPRINT);
	}

	/**
	 * 沿門口中線導引：進門前若偏離中線超過容許值，先純橫向拉回中線，
	 * 再沿中線前進並對殘餘偏移做強修正，避免卡在開著的門板邊緣(0.0125 格餘裕)。
	 */
	static void steerThroughDoorway(StepDriver.Context ctx, PathStep step, boolean allowAdvance, boolean allowSprint) {
		LocalPlayer p = ctx.mc().player;
		int dx = Integer.compare(step.toX(), step.fromX());
		int dz = Integer.compare(step.toZ(), step.fromZ());
		double fromCx = step.fromX() + 0.5;
		double fromCz = step.fromZ() + 0.5;
		double toCx = step.toX() + 0.5;
		double toCz = step.toZ() + 0.5;

		// 沿前進軸的進度與垂直於前進軸的偏差
		double along = (p.getX() - fromCx) * dx + (p.getZ() - fromCz) * dz;
		double perp = dx != 0 ? (p.getZ() - toCz) : (p.getX() - toCx);
		double absPerp = Math.abs(perp);

		// 還沒進門格且偏移偏大，或是撞到門框且還偏離中線：先純對齊中線
		boolean beforeDoor = along < DOOR_APPROACH_ALONG;
		boolean needSideAlign = (beforeDoor && absPerp > DOOR_PREALIGN_TOL)
			|| (p.horizontalCollision && absPerp > DOOR_CENTER_TOL)
			|| (!allowAdvance && absPerp > DOOR_CENTER_TOL);
		if (needSideAlign) {
			double alignX = dx != 0 ? (beforeDoor ? fromCx : p.getX()) : toCx;
			double alignZ = dz != 0 ? (beforeDoor ? fromCz : p.getZ()) : toCz;
			steerHorizontal(ctx, alignX, alignZ, false);
			return;
		}
		if (!allowAdvance) {
			// 等待門打開時停在門前中線
			ctx.body().standStill();
			return;
		}
		// 朝目標中線前進，若仍有微小橫向偏移則加強橫向修正；已對齊中線且前方暢通直走時允許衝刺
		double aimX = dx != 0 ? toCx : (toCx - perp * DOOR_LATERAL_GAIN);
		double aimZ = dz != 0 ? toCz : (toCz - perp * DOOR_LATERAL_GAIN);
		steerHorizontal(ctx, aimX, aimZ, allowSprint && absPerp <= DOOR_PREALIGN_TOL);
	}

	/** 共用實體阻擋追蹤器(不以 LegacyPrimitivesTest 禁止的欄位命名)。 */
	static final class StallMonitor {
		private double lastDist = Double.POSITIVE_INFINITY;
		private int noProgressCount;

		void reset() {
			lastDist = Double.POSITIVE_INFINITY;
			noProgressCount = 0;
		}

		boolean updateStalled(double distToTarget) {
			if (distToTarget + STALL_PROGRESS_EPS < lastDist) {
				lastDist = distToTarget;
				noProgressCount = 0;
				return false;
			}
			noProgressCount++;
			return noProgressCount >= ENTITY_STALL_LIMIT;
		}
	}

	// ---- 1. WALK：平走(含低地板跨高與已開啟的門中線對齊) ----

	private static final class WalkDriver implements StepDriver {
		private final StallMonitor stall = new StallMonitor();

		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			return moveChannels(ctx);
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			return ctx.mc().player == null || ctx.mc().player.onGround();
		}

		@Override
		public void begin(Context ctx, PathStep step) {
			stall.reset();
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double destY = expectedDestY(ctx, step);
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

			boolean fromDoor = NavWindow.isDoorOrGate(ctx.mc().level, step.fromX(), step.fromY(), step.fromZ());
			boolean toDoor = NavWindow.isDoorOrGate(ctx.mc().level, step.toX(), step.toY(), step.toZ());
			boolean doorway = fromDoor || toDoor;
			// 若原本開著的門中途被關起來，立刻重算改用 PASS_DOOR
			if (doorway) {
				NavWindow.DoorInfo info = NavWindow.inspectDoorway(ctx.mc().level,
					step.fromX(), step.fromY(), step.fromZ(), step.toX(), step.toY(), step.toZ());
				if (info.blocked()) return StepOutcome.replan("door_closed_on_walk");
			}

			// 已經在開著的門格往外走到開闊平地時，不再限速
			boolean clearedExitDoor = fromDoor && !toDoor;
			double tol = (!doorway || clearedExitDoor) && isStraightContinuation(ctx, step) ? SMOOTH_ARRIVAL : TIGHT_ARRIVAL;
			if (hDist <= tol && Math.abs(p.getY() - destY) <= ARRIVAL_Y_TOL) {
				return StepOutcome.DONE;
			}

			if (stall.updateStalled(hDist) && blockedByEntity(ctx, step)) {
				return StepOutcome.entityBlocked("entity_blocking_walk");
			}

			if (doorway && !clearedExitDoor) {
				steerThroughDoorway(ctx, step, true, canSprintNow(ctx, step, false, hDist));
			} else {
				steerHorizontal(ctx, tx, tz, canSprintNow(ctx, step, false, hDist));
				double rise = destY - p.getY();
				if (rise > NavCosts.MAX_AUTO_STEP_HEIGHT + AUTO_STEP_EPS && p.onGround() && hDist < WALK_JUMP_DIST) {
					ctx.body().press(Body.Key.JUMP);
				}
			}
			return StepOutcome.RUNNING;
		}
	}

	// ---- 2. DIAGONAL：斜走 ----

	private static final class DiagonalDriver implements StepDriver {
		private final StallMonitor stall = new StallMonitor();

		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			return moveChannels(ctx);
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			return ctx.mc().player == null || ctx.mc().player.onGround();
		}

		@Override
		public void begin(Context ctx, PathStep step) {
			stall.reset();
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double destY = expectedDestY(ctx, step);
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());
			double tol = isStraightContinuation(ctx, step) ? SMOOTH_ARRIVAL : TIGHT_ARRIVAL;
			if (hDist <= tol && Math.abs(p.getY() - destY) <= ARRIVAL_Y_TOL) {
				return StepOutcome.DONE;
			}
			if (stall.updateStalled(hDist) && blockedByEntity(ctx, step)) {
				return StepOutcome.entityBlocked("entity_blocking_diagonal");
			}
			steerHorizontal(ctx, tx, tz, canSprintNow(ctx, step, false, hDist));
			return StepOutcome.RUNNING;
		}
	}

	// ---- 3. STEP_UP：上一格台階或樓梯 ----

	private static final class StepUpDriver implements StepDriver {
		private final StallMonitor stall = new StallMonitor();

		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			return moveChannels(ctx);
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			return ctx.mc().player == null || ctx.mc().player.onGround();
		}

		@Override
		public void begin(Context ctx, PathStep step) {
			stall.reset();
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double destY = expectedDestY(ctx, step);
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

			if (hDist <= TIGHT_ARRIVAL + STEP_UP_ARRIVAL_SLACK && p.getY() >= destY - STEP_UP_Y_SLACK && p.onGround()) {
				return StepOutcome.DONE;
			}
			if (stall.updateStalled(hDist) && blockedByEntity(ctx, step)) {
				return StepOutcome.entityBlocked("entity_blocking_step_up");
			}

			steerHorizontal(ctx, tx, tz, false);
			double rise = destY - p.getY();
			// 在梯子或藤蔓頂端要跨上高一格平台時持續按住 JUMP 爬過頂緣
			if (p.onClimbable() && rise > MIN_RISE_TO_JUMP) {
				ctx.body().press(Body.Key.JUMP);
				return StepOutcome.RUNNING;
			}
			// 自動跨高(<= 0.6 格，如樓梯與半磚台階)不跳躍，避免低天花板撞頭；高於 0.6 格或卡在邊緣時起跳
			boolean needsJump = rise > NavCosts.MAX_AUTO_STEP_HEIGHT + AUTO_STEP_EPS
				|| (p.horizontalCollision && rise > MIN_RISE_TO_JUMP);
			if (needsJump && p.onGround() && hDist <= STEP_UP_JUMP_DIST) {
				ctx.body().press(Body.Key.JUMP);
			}
			return StepOutcome.RUNNING;
		}
	}

	// ---- 4. STEP_DOWN：下一格台階 ----

	private static final class StepDownDriver implements StepDriver {
		private final StallMonitor stall = new StallMonitor();

		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			return moveChannels(ctx);
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			return ctx.mc().player == null || ctx.mc().player.onGround();
		}

		@Override
		public void begin(Context ctx, PathStep step) {
			stall.reset();
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double destY = expectedDestY(ctx, step);
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

			if (hDist <= TIGHT_ARRIVAL + STEP_DOWN_ARRIVAL_SLACK && p.getY() <= destY + STEP_DOWN_Y_SLACK && (p.onGround() || p.isInWater())) {
				return StepOutcome.DONE;
			}
			if (stall.updateStalled(hDist) && blockedByEntity(ctx, step)) {
				return StepOutcome.entityBlocked("entity_blocking_step_down");
			}
			steerHorizontal(ctx, tx, tz, false);
			return StepOutcome.RUNNING;
		}
	}

	// ---- 5. FALL：安全墜落(2 格以上) ----

	private static final class FallDriver implements StepDriver {
		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			return moveChannels(ctx);
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			if (p == null) return true;
			// 還沒跨出邊緣且站在起點地面上時可以安全重算，一旦離地就必須落完
			return p.onGround() && p.getY() >= step.fromY() - FALL_EDGE_Y_SLACK;
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			LocalPlayer p = ctx.mc().player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double destY = expectedDestY(ctx, step);
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

			if (hDist <= FALL_ARRIVAL && p.getY() <= destY + FALL_Y_SLACK && (p.onGround() || p.isInWater())) {
				return StepOutcome.DONE;
			}
			// 落得比預期還深(地板消失)：落地後立刻重算
			if (p.onGround() && p.getY() < destY - FELL_PAST_DEPTH) {
				return StepOutcome.replan("fell_past_destination");
			}
			steerHorizontal(ctx, tx, tz, false);
			return StepOutcome.RUNNING;
		}
	}

	// ---- 6. PASS_DOOR：木門與柵欄門(對齊中線、壓力板等待、伺服器確認開門) ----

	private static final class PassDoorDriver implements StepDriver {
		/** 已建立而還沒有結果的開門動作；不是 null 表示在等伺服器回覆。 */
		private UseBlock opening;
		/** {@link #opening} 點的那一格；點之前是關著的才記，開成了就回報給導航(側放而開著擋路的門點下去是關上，不算)。 */
		private BlockPos openingClosed;
		private int plateHoldCount;
		private final StallMonitor stall = new StallMonitor();

		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			// 點擊已送出、在等伺服器回覆：只站著等，不再用手也不轉頭
			if (opening != null) return moveChannels(ctx);
			NavWindow.DoorInfo info = NavWindow.inspectDoorway(ctx.mc().level,
				step.fromX(), step.fromY(), step.fromZ(), step.toX(), step.toY(), step.toZ());
			if (!info.blocked()) return moveChannels(ctx);
			DoorwayPolicy.Action action = DoorwayPolicy.decide(true, info.canOpenByHand(), info.open(),
				info.powered(), info.plateWillPower(), true, plateHoldCount);
			if (action == DoorwayPolicy.Action.WAIT_FOR_PLATE) {
				return moveChannels(ctx);
			}
			// 需要用手開門時，出手前一次宣告全部需要的通道(MOVE + LOOK + HANDS)
			return Channel.ALL;
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			return ctx.mc().player == null || ctx.mc().player.onGround();
		}

		@Override
		public void begin(Context ctx, PathStep step) {
			opening = null;
			plateHoldCount = 0;
			stall.reset();
		}

		@Override
		public void reset(Minecraft mc) {
			opening = null;
			plateHoldCount = 0;
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			Minecraft mc = ctx.mc();
			LocalPlayer p = mc.player;
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());

			// 點擊送出後本機會先把門畫成開的；伺服器回覆前不照本機的樣子往前走，被拒絕時人才不會撞上去
			if (opening != null) return awaitDoor(ctx, step);

			NavWindow.DoorInfo info = NavWindow.inspectDoorway(mc.level,
				step.fromX(), step.fromY(), step.fromZ(), step.toX(), step.toY(), step.toZ());

			if (!info.blocked()) {
				double tol = isStraightContinuation(ctx, step) ? SMOOTH_ARRIVAL : TIGHT_ARRIVAL;
				if (hDist <= tol && Math.abs(p.getY() - step.toY()) <= ARRIVAL_Y_TOL) {
					return StepOutcome.DONE;
				}
				if (stall.updateStalled(hDist) && blockedByEntity(ctx, step)) {
					return StepOutcome.entityBlocked("entity_blocking_doorway");
				}
				steerThroughDoorway(ctx, step, true, canSprintNow(ctx, step, false, hDist));
				return StepOutcome.running("walk_through_door");
			}

			// 門擋路：先看壓力板要不要等
			DoorwayPolicy.Action decision = DoorwayPolicy.decide(true, info.canOpenByHand(), info.open(),
				info.powered(), info.plateWillPower(), true, plateHoldCount);
			if (decision == DoorwayPolicy.Action.WAIT_FOR_PLATE) {
				double plateCx = step.fromX() + 0.5;
				double plateCz = step.fromZ() + 0.5;
				int dx = Integer.compare(step.toX(), step.fromX());
				int dz = Integer.compare(step.toZ(), step.fromZ());
				double along = (p.getX() - plateCx) * dx + (p.getZ() - plateCz) * dz;
				double perp = Math.abs(dx != 0 ? p.getZ() - plateCz : p.getX() - plateCx);
				boolean onPlate = along >= 0.0 && along <= DoorwayPolicy.PLATE_CENTER_MARGIN && perp <= DoorwayPolicy.PLATE_CENTER_MARGIN;
				if (!onPlate) {
					steerHorizontal(ctx, plateCx, plateCz, false);
				} else {
					ctx.body().standStill();
					plateHoldCount++;
				}
				return StepOutcome.running("wait_plate");
			}

			if (!info.canOpenByHand()) {
				// 變成鐵門等無法手開的門，重算改走 PASS_IRON_DOOR 或繞路
				return StepOutcome.replan("door_not_hand_openable");
			}

			// 若距離超出互動距離，先沿中線走近一點
			if (!Reach.canReach(p, info.pos())) {
				steerThroughDoorway(ctx, step, true, false);
				return StepOutcome.running("approach_door");
			}

			BlockPos doorPos = info.pos();
			boolean exitDoor = info.exitDoor();
			DoorwayPolicy.Dir moveDir = info.moveDir();
			opening = new UseBlock(ctx.guard(), ctx.tracker(), ctx.hands(), doorPos,
				state -> NavWindow.isDoorCleared(state, exitDoor, moveDir)).serverConfirmed();
			openingClosed = info.open() ? null : doorPos;
			return awaitDoor(ctx, step);
		}

		/** 停在門前中線，帶導航瞄準範圍送出開門並等伺服器確認；有了結果才放掉 {@link #opening}。 */
		private StepOutcome awaitDoor(Context ctx, PathStep step) {
			steerThroughDoorway(ctx, step, false, false);
			Outcome out = Moves.asNavAim(ctx.goalHolder(), ctx.goalVersion(), () -> opening.tick(ctx.mc()), null);
			if (out == null) {
				// 持有者或版本已失效，絕不再出手
				opening = null;
				return StepOutcome.replan("stale_nav_aim");
			}
			if (out.pending()) return StepOutcome.running("door_confirm");
			opening = null;
			if (out.ok()) {
				if (openingClosed != null) ctx.openedDoor(openingClosed);
				return StepOutcome.running("door_opened");
			}
			if (out.kind() == Outcome.Kind.REFUSED) {
				return StepOutcome.failed("door_refused:" + out.reason());
			}
			return StepOutcome.replan("door_use_" + out.kind().name().toLowerCase(java.util.Locale.ROOT));
		}
	}
}
