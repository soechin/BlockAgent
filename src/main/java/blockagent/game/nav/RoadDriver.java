package blockagent.game.nav;

import blockagent.core.body.Channel;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.PathStep;
import blockagent.core.result.Outcome;
import blockagent.game.act.Moves;
import blockagent.game.act.PlaceBlock;
import blockagent.game.scan.Reach;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 開路放路面與兩側的驅動(搜尋怎麼排見 {@code ActionRules.withRoadSides})：人站在已經在的路上，把這一步要放的照清單的先後放好、
 * 每一格等伺服器確認，再照一般的走法過去，不蹲到邊上。
 * <p>
 * 鋪路面({@link MoveKind#PAVE})：先挖掉這一步要挖的格子(擋路的身體格子、站上去會受傷的落腳面)，再把落腳面與兩側全部放好，
 * 都確認了才照走一格、斜走或走下一階的驅動走過去；有一格放不了就重算。
 * 其他不放方塊的動作(走、上下台階、挖)帶著兩側時：起點放得到的先放，再交給那個動作原本的驅動，走到之後把剩下的補完才算這一步做完，
 * 補完之前不換路(換了路，這一格就只剩 1 格寬)。沒帶放置的步驟原樣交給原本的驅動。
 */
final class RoadDriver implements StepDriver {
	/** 不放方塊的動作原本的驅動；鋪路面時是 null，改用 {@link #walkers}。 */
	private final StepDriver base;
	/** 鋪路面放好之後走過去用的驅動(走一格、斜走、走下一階)。 */
	private final Map<MoveKind, StepDriver> walkers;
	private final BlockBreaker breaker = new BlockBreaker("pave");
	private PlaceBlock placing;
	/** 已經走到這一步的終點。 */
	private boolean moved;
	/**
	 * 這一步要挖的都挖完了：之後只放與走。挖掉的落腳面(岩漿塊)馬上放回實心方塊，再照清單挖一次就把剛放的挖掉
	 * (審查實測：20 格路 17 格岩漿塊，每一格都挖了又放、等到逾時重算)。
	 */
	private boolean dug;
	/** {@link #moveStep} 上一次算的步驟與結果(每個 tick 都要用，同一步不重算)。 */
	private PathStep moveFor;
	private PathStep move;

	private RoadDriver(StepDriver base, Map<MoveKind, StepDriver> walkers) {
		this.base = base;
		this.walkers = walkers;
	}

	/** 鋪路面的驅動。 */
	static RoadDriver pave() {
		return new RoadDriver(null, WalkDrivers.drivers());
	}

	/** 包住不放方塊的動作原本的驅動，帶著兩側時先放、後補。 */
	static RoadDriver around(StepDriver base) {
		return new RoadDriver(base, Map.of());
	}

	@Override
	public Set<Channel> requiredChannels(Context ctx, PathStep step) {
		if (!hasPlaces(step)) return base.requiredChannels(ctx, step);
		if (moved || placing != null || base == null && !allPlaced(ctx, step)) return Channel.ALL;
		return mover(step).requiredChannels(ctx, moveStep(step));
	}

	@Override
	public boolean canReroute(Context ctx, PathStep step) {
		if (!hasPlaces(step)) return base.canReroute(ctx, step);
		if (placing != null || breaker.confirming()) return false;
		if (moved) return allPlaced(ctx, step);
		return mover(step).canReroute(ctx, moveStep(step));
	}

	@Override
	public void begin(Context ctx, PathStep step) {
		clearState();
		if (hasPlaces(step)) mover(step).begin(ctx, moveStep(step));
		else base.begin(ctx, step);
	}

	@Override
	public void reset(Minecraft mc) {
		clearState();
		if (base != null) base.reset(mc);
		for (StepDriver w : walkers.values()) w.reset(mc);
	}

	private void clearState() {
		breaker.reset();
		if (placing != null) placing.reset();
		placing = null;
		moved = false;
		dug = false;
	}

	@Override
	public StepOutcome tick(Context ctx, PathStep step) {
		if (!hasPlaces(step)) return base.tick(ctx, step);
		Minecraft mc = ctx.mc();
		if (mc.player == null || mc.level == null) return StepOutcome.RUNNING;
		if (placing != null) return pollPlace(ctx);
		if (!moved) {
			if (base == null && !dug) {
				for (PathStep.BlockChange ch : step.changes()) {
					if (ch.kind() != PathStep.BlockChange.ChangeKind.BREAK) continue;
					// 落腳面(岩漿塊)挖掉之後這一步馬上放回實心方塊
					StepOutcome digging = breaker.tick(ctx, new BlockPos(ch.x(), ch.y(), ch.z()), ch.y() == step.toY() - 1);
					if (digging != null) return digging;
				}
				dug = true;
			}
			PathStep.BlockChange next = nextPlace(ctx, step);
			if (next != null) return startPlace(ctx, next);
			if (base == null && !allPlaced(ctx, step)) {
				ctx.body().standStill();
				return StepOutcome.replan("pave_cannot_place");
			}
			StepOutcome move = mover(step).tick(ctx, moveStep(step));
			if (move.kind() != OutcomeKind.DONE) return move;
			moved = true;
		}
		ctx.body().standStill();
		PathStep.BlockChange next = nextPlace(ctx, step);
		if (next != null) return startPlace(ctx, next);
		return allPlaced(ctx, step) ? StepOutcome.DONE : StepOutcome.replan("road_side_cannot_place");
	}

	/** 這一步有沒有要放的格子(開路的路面或兩側)。 */
	private static boolean hasPlaces(PathStep step) {
		for (PathStep.BlockChange ch : step.changes()) {
			if (ch.kind() == PathStep.BlockChange.ChangeKind.PLACE) return true;
		}
		return false;
	}

	/** 要放的格子都已經是伺服器確認的實心方塊。 */
	private static boolean allPlaced(Context ctx, PathStep step) {
		for (PathStep.BlockChange ch : step.changes()) {
			if (ch.kind() == PathStep.BlockChange.ChangeKind.PLACE && !placed(ctx, ch)) return false;
		}
		return true;
	}

	private static boolean placed(Context ctx, PathStep.BlockChange ch) {
		return PlaceDrivers.confirmedSolidSupport(ctx.mc().level, ctx.tracker(), new BlockPos(ch.x(), ch.y(), ch.z()));
	}

	/** 照清單的先後，第一格還沒放、貼的方塊已經在、手也搆得到的；沒有就回 null。 */
	private static PathStep.BlockChange nextPlace(Context ctx, PathStep step) {
		LocalPlayer p = ctx.mc().player;
		for (PathStep.BlockChange ch : step.changes()) {
			if (ch.kind() != PathStep.BlockChange.ChangeKind.PLACE || placed(ctx, ch)) continue;
			BlockPos support = new BlockPos(ch.supportX(), ch.supportY(), ch.supportZ());
			if (PlaceDrivers.confirmedSolidSupport(ctx.mc().level, ctx.tracker(), support) && Reach.canReach(p, support)) return ch;
		}
		return null;
	}

	private StepOutcome startPlace(Context ctx, PathStep.BlockChange ch) {
		Minecraft mc = ctx.mc();
		ctx.body().standStill();
		if (!ctx.hands().hold(mc, PlaceDrivers.scaffoldToUse(mc.player, ctx.policy().excludedScaffolds()))) return StepOutcome.replan("missing_scaffold");
		BlockPos spot = new BlockPos(ch.x(), ch.y(), ch.z());
		BlockPos support = new BlockPos(ch.supportX(), ch.supportY(), ch.supportZ());
		placing = PlaceDrivers.newScaffoldPlace(ctx, spot, support, PlaceDrivers.placementFace(ch));
		return pollPlace(ctx);
	}

	private StepOutcome pollPlace(Context ctx) {
		Minecraft mc = ctx.mc();
		ctx.body().standStill();
		Outcome out = Moves.asNavAim(ctx.goalHolder(), ctx.goalVersion(), () -> placing.tick(mc), null);
		if (out == null) {
			placing.reset();
			placing = null;
			return StepOutcome.replan("stale_nav_aim");
		}
		if (out.pending()) return StepOutcome.running("road_place_confirm");
		placing = null;
		if (out.ok()) return StepOutcome.running("road_placed");
		if (out.kind() == Outcome.Kind.UNMET) return StepOutcome.replan("missing_scaffold");
		return StepOutcome.failed("place_" + out.kind().name().toLowerCase(Locale.ROOT) + ":" + out.reason());
	}

	/** 放好之後走過去用的驅動：原本的驅動，鋪路面時照方向選走一格、斜走或走下一階。 */
	private StepDriver mover(PathStep step) {
		return base != null ? base : walkers.get(walkKind(step));
	}

	private static MoveKind walkKind(PathStep step) {
		if (step.toY() < step.fromY()) return MoveKind.STEP_DOWN;
		return step.toX() != step.fromX() && step.toZ() != step.fromZ() ? MoveKind.DIAGONAL : MoveKind.WALK;
	}

	/** 交給走過去那個驅動的步驟：拿掉放置(這裡放)；鋪路面連挖的也拿掉(這裡挖)。 */
	private PathStep moveStep(PathStep step) {
		if (step != moveFor) {
			move = withoutPlaces(step);
			moveFor = step;
		}
		return move;
	}

	private PathStep withoutPlaces(PathStep step) {
		List<PathStep.BlockChange> rest = new ArrayList<>();
		if (base != null) {
			for (PathStep.BlockChange ch : step.changes()) {
				if (ch.kind() == PathStep.BlockChange.ChangeKind.BREAK) rest.add(ch);
			}
		}
		MoveKind kind = base != null ? step.kind() : walkKind(step);
		return new PathStep(kind, step.fromX(), step.fromY(), step.fromZ(), step.toX(), step.toY(), step.toZ(), rest, 0, step.costTicks(),
			step.timeoutTicks(), step.handsNeeded(), step.safeToCancel());
	}
}
