package blockagent.game.reflex;

import blockagent.core.reflex.LavaAvoidPolicy;
import java.util.function.Predicate;
import java.util.function.LongSupplier;
import java.util.function.BooleanSupplier;
import blockagent.game.nav.Walk;
import blockagent.core.world.Hazards;
import blockagent.game.act.Body;
import blockagent.game.nav.Goals;
import blockagent.game.scan.HazardScan;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/** 岩漿與火：掉進岩漿，或沒有任務時腳邊有岩漿、成片的火、打不到的火，就走到夠遠的地方。 */
final class LavaAvoidReflex implements Reflex {
	private static final int LAVA_SCAN_RADIUS = 4;
	private static final int LAVA_MAX_COLUMNS = 24;
	/** 找岩漿落腳點的範圍(水平)。 */
	private static final int LAVA_FOOTHOLD_SCAN = 8;

	private final Walk walk;
	private final Body body;
	private final Predicate<BlockPos> canSnuff;
	private final BooleanSupplier taskRunning;
	private final LongSupplier clock;

	private int lavaIdleTicks;
	private int lavaStallTicks;
	private int lavaReplans;
	private Vec3 lavaProgressPos;
	private long lavaQuietUntil = Long.MIN_VALUE;

	LavaAvoidReflex(Walk walk, Body body, Predicate<BlockPos> canSnuff, BooleanSupplier taskRunning, LongSupplier clock) {
		this.walk = walk;
		this.body = body;
		this.canSnuff = canSnuff;
		this.taskRunning = taskRunning;
		this.clock = clock;
	}

	@Override
	public String trigger(Minecraft mc, Reflexes.Kind active) {
		if (mc.player.isInLava()) return "in_lava";
		if (clock.getAsLong() < lavaQuietUntil) return null;
		// 任務在跑時由 Baritone 尋路避開岩漿和火，只有真的掉進去才觸發；沒任務或任務暫停時，
		// 腳邊若是可打滅的小撮火直接打滅而不躲開，只有岩漿、成片的火或打不到時才觸發 lava_avoid(R79)
		if (!taskRunning.getAsBoolean() && burnTouches(mc)) {
			if (HazardScan.allTouchingFiresExtinguishable(mc, canSnuff)) return null;
			return "burn_adjacent";
		}
		return null;
	}

	@Override
	public void begin(Minecraft mc, long taskId) {
		lavaIdleTicks = 0;
		lavaStallTicks = 0;
		lavaReplans = 0;
		lavaProgressPos = mc.player == null ? null : mc.player.position();
		plan(mc);
	}

	@Override
	public String finished(Minecraft mc, int ticks) {
		return !mc.player.isInLava() && burnClear(mc) ? "done" : null;
	}

	/** 這個 tick 的閃避；要結束時回傳原因。 */
	@Override
	public String act(Minecraft mc, int ticks) {
		LocalPlayer p = mc.player;
		boolean inLava = p.isInLava();
		body.press(Body.Key.JUMP, inLava);
		boolean busy = walk.active();
		if (busy) {
			lavaIdleTicks = 0;
			if (lavaProgressPos == null || p.position().distanceToSqr(lavaProgressPos) > 0.25) {
				lavaProgressPos = p.position();
				lavaStallTicks = 0;
			} else {
				lavaStallTicks++;
			}
		} else {
			lavaIdleTicks++;
		}
		boolean lavaAdjacent = burnTouches(mc);
		return switch (LavaAvoidPolicy.action(inLava, lavaAdjacent, busy, lavaIdleTicks, lavaStallTicks, lavaReplans)) {
			case WAIT -> null;
			case REPLAN -> {
				walk.halt();
				lavaIdleTicks = 0;
				lavaStallTicks = 0;
				lavaProgressPos = p.position();
				lavaReplans++;
				plan(mc);
				yield null;
			}
			case MOVED_CLEAR -> "moved_clear";
			case NO_PATH -> "no_path";
		};
	}

	@Override
	public Ending end(Minecraft mc, String how) {
		Ending ending = Ending.resume("move_away_from_lava");
		if (!how.equals("no_path") && !how.startsWith("gave_up")) return ending;
		lavaQuietUntil = clock.getAsLong() + LavaAvoidPolicy.QUIET_TICKS;
		return ending.note(" | hint=no path far from lava; move away with goto/dig_tunnel or place a block over the lava");
	}

	@Override
	public void stop(Minecraft mc) {
		lavaIdleTicks = 0;
		lavaStallTicks = 0;
		lavaReplans = 0;
		lavaProgressPos = null;
		lavaQuietUntil = Long.MIN_VALUE;
	}

	@Override
	public void reset() {
		lavaQuietUntil = 0;
	}

	/** 腳那格碰到岩漿或火(ARCHITECTURE §4.2：在裡面或相鄰 1 格，含斜角)。 */
	private static boolean burnTouches(Minecraft mc) {
		return HazardScan.burnTouches(mc.level, mc.player.blockPosition());
	}

	/** 腳那格離岩漿或火夠遠，算離開(3 格內都沒有)。 */
	private static boolean burnClear(Minecraft mc) {
		BlockPos f = mc.player.blockPosition();
		return Hazards.burnClear(HazardScan.burning(mc.level), f.getX(), f.getY(), f.getZ());
	}

	/**
	 * 離開岩漿或火(ARCHITECTURE §4.2 會燒的方塊：碰到 1、算離開 3、挑落腳點 5)：走去周圍 8 格內站得住、5 格外(4 格內都沒有)的最近一格；
	 * 找不到(例如岩漿海旁)就往遠離周圍岩漿柱的方向跑 5 格。
	 */
	private void plan(Minecraft mc) {
		BlockPos feet = mc.player.blockPosition(), best = null;
		double bestD = Double.MAX_VALUE;
		Hazards.Burning burning = HazardScan.burning(mc.level);
		for (BlockPos b : BlockPos.betweenClosed(feet.offset(-LAVA_FOOTHOLD_SCAN, -2, -LAVA_FOOTHOLD_SCAN), feet.offset(LAVA_FOOTHOLD_SCAN, 2, LAVA_FOOTHOLD_SCAN))) {
			double d = b.distSqr(feet);
			if (d >= bestD || !HazardScan.standable(mc.level, b) || !Hazards.burnFoothold(burning, b.getX(), b.getY(), b.getZ())) continue;
			best = b.immutable();
			bestD = d;
		}
		if (best != null) walk.to(Goals.at(best));
		else walk.to(Goals.away(Hazards.BURN_FOOTHOLD, lavaEscapeTargets(mc, LAVA_SCAN_RADIUS, LAVA_MAX_COLUMNS)));
	}

	/** 收集周圍岩漿的水平座標(依 (x,z) 去重並取最近的 maxColumns 柱)，避免 GoalRunAway 在大岩漿海重複掃描同柱或過多格。 */
	private BlockPos[] lavaEscapeTargets(Minecraft mc, int radius, int maxColumns) {
		BlockPos f = mc.player.blockPosition();
		Map<Long, BlockPos> byColumn = new HashMap<>();
		for (BlockPos b : BlockPos.betweenClosed(f.offset(-radius, -1, -radius), f.offset(radius, 1, radius))) {
			if (!HazardScan.burns(mc.level.getBlockState(b))) continue;
			long key = (((long) b.getX()) << 32) ^ (b.getZ() & 0xffffffffL);
			byColumn.putIfAbsent(key, new BlockPos(b.getX(), f.getY(), b.getZ()));
		}
		if (byColumn.isEmpty()) return new BlockPos[]{f};
		List<BlockPos> cols = new ArrayList<>(byColumn.values());
		cols.sort(Comparator.comparingDouble(pos -> pos.distSqr(f)));
		if (cols.size() > maxColumns) cols = cols.subList(0, maxColumns);
		return cols.toArray(new BlockPos[0]);
	}
}
