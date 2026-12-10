package blockagent.game.tasks.build;


import blockagent.game.scan.AreaInspection;
import blockagent.core.result.Outcome;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.tasks.Task;
import blockagent.game.Agent;
import blockagent.game.build.BuildCommands;
import blockagent.game.build.BuildTarget;
import blockagent.game.world.Creative;
import blockagent.core.world.FillBoxes;
import blockagent.core.result.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 使用帶有原方塊狀態篩選條件的 fill：目標和原狀態都相同的格子合併成長方體，一則指令處理一塊；
 * 不必等前一批確認就能送下一批，每批各自在 {@link BuildCommands#CONFIRM_TICKS} 內要收到伺服器確認。
 */
public final class CommandBuildTask extends Task {
	private record Batch(long sentAt, Set<BlockPos> cells) {
	}

	private final ClientLevel level;
	private final String what;
	private final Map<BlockPos, BuildTarget> targets;
	private final boolean blueprint;
	private final LinkedHashMap<BlockPos, BlockState> remaining;
	private final int total;
	private final Set<BlockPos> inFlight = new HashSet<>();
	private final Deque<Batch> batches = new ArrayDeque<>();
	private final DoorPlacer doors;
	/** 清場用：開工後被別人改掉或自己消失的格子跳過不算失敗(像 clear_area 一樣)。 */
	private boolean skipChanged;
	private int changed;
	private Runnable onComplete;
	private String verb = "built";
	private String action = "蓋";

	public CommandBuildTask(Agent agent, ClientLevel level, String name, String what, Block material,
						Map<BlockPos, BlockState> targets) {
		this(agent, level, name, what, BuildTarget.uniform(targets.keySet(), material), targets, false, Map.of());
	}

	/** {@code doors} 在指令填完之後用一般放置裝上(S4.8a)，門沒辦法用指令放。 */
	public CommandBuildTask(Agent agent, ClientLevel level, String name, String what, Map<BlockPos, BuildTarget> targets,
							Map<BlockPos, BlockState> original, boolean blueprint, Map<BlockPos, BuildTarget> doors) {
		super(agent, name);
		this.level = level;
		this.what = what;
		this.targets = Map.copyOf(targets);
		this.blueprint = blueprint;
		this.remaining = new LinkedHashMap<>();
		for (BlockPos pos : targets.keySet()) this.remaining.put(pos, original.get(pos));
		this.total = remaining.size();
		this.doors = new DoorPlacer(agent, doors);
	}

	/** 完成時的結果(給 AI 的 result=，例如 built、demolished)，以及全部做完時要做的事(例如刪掉藍圖紀錄)。 */
	public CommandBuildTask onComplete(String verb, Runnable action) {
		this.verb = verb;
		this.onComplete = action;
		return this;
	}

	/** 清場：開工後變了的格子跳過，結果多一個 changed=。 */
	public CommandBuildTask clearing() {
		this.skipChanged = true;
		this.action = "清除";
		return this;
	}

	@Override
	public String describe() {
		return action + what;
	}

	@Override
	public Progress hudProgress() {
		return new Progress(total - remaining.size(), total);
	}

	@Override
	public String progress() {
		return "blocks=" + (total - remaining.size()) + "/" + total;
	}

	/** 指令一批一批填完 → 裝門 → 收尾。 */
	@Override
	protected Step flow(Minecraft mc) {
		Step fill = Steps.mapFailure(this::fill, o -> remaining.isEmpty() ? o : new Outcome(o.kind(), o.code(), o.reason() + "; " + remainingText(), o.hint()));
		Step all = Steps.seq(fill, doors.steps(this), Steps.run(_ -> {
			if (onComplete != null && doors.failed().isEmpty()) onComplete.run();
		}));
		return Steps.guard(m -> m.level == level ? Outcome.OK : Outcome.changed(ErrorCode.INTERRUPTED, "dimension changed"), all);
	}

	@Override
	protected String result(Minecraft mc) {
		String note = changed > 0 ? " changed=" + changed : "";
		if (doors.placed() > 0) note += " doors=" + doors.placed();
		if (!doors.failed().isEmpty()) note += " doors_failed=" + String.join(";", doors.failed());
		return "result=" + verb + note;
	}

	/** 被取消時說明確認了幾格、還剩哪些。 */
	@Override
	protected void tidy(Minecraft mc) {
		super.tidy(mc);
		if (status == Status.CANCELLED) failReason += "; confirmed " + (total - remaining.size()) + "/" + total + "; " + remainingText();
	}

	/** 每 tick：已經符合的格子劃掉、看前面送出的批次有沒有逾時、額度夠就再送下一批；全部確認完才算做完。 */
	private Outcome fill(Minecraft mc) {
		// 已經符合的格子(例如要挖空的格子本來就是空的)不用送指令
		var it = remaining.entrySet().iterator();
		while (it.hasNext()) {
			BlockPos pos = it.next().getKey();
			if (!inFlight.contains(pos) && targets.get(pos).matches(level.getBlockState(pos))) {
				it.remove();
				markProgress();
			}
		}
		if (remaining.isEmpty()) return Outcome.OK;
		if (!Creative.isCreative(mc)) return Outcome.changed(ErrorCode.WRONG_GAME_MODE, "no longer in creative mode");
		if (!BuildCommands.available(mc)) return Outcome.changed(ErrorCode.INTERRUPTED, "server revoked permission for build commands");
		while (!batches.isEmpty() && batches.peekFirst().cells().stream().noneMatch(inFlight::contains)) batches.pollFirst();
		if (!batches.isEmpty() && agent.tick() - batches.peekFirst().sentAt() >= BuildCommands.CONFIRM_TICKS) {
			return Outcome.timeout(ErrorCode.TIMEOUT, "no server confirmation for this batch within 5 s");
		}
		while (agent.blockCommands.ready(mc)) {
			BlockPos start = nextStart();
			if (start == null) return Outcome.PENDING;
			BlockState previous = placeableState(start);
			BuildTarget target = targets.get(start);
			if (previous == null) {
				if (skipChanged) {
					remaining.remove(start);
					changed++;
					markProgress();
					continue;
				}
				return Outcome.unmet(ErrorCode.PATH_BLOCKED, "target changed, protected or unloaded at " + blockagent.game.Fmt.pos(start));
			}
			var size = FillBoxes.grow(start.getX(), start.getY(), start.getZ(),
				(x, y, z) -> sameRun(new BlockPos(x, y, z), previous, target), BuildCommands.MAX_FILL_VOLUME);
			BlockPos end = start.offset(size.dx() - 1, size.dy() - 1, size.dz() - 1);
			if (!agent.blockCommands.ready(mc, size.volume())) return Outcome.PENDING;
			if (!agent.blockCommands.fill(mc, start, end, previous, target.state())) {
				return Outcome.rejected(ErrorCode.INTERRUPTED, "could not continue building");
			}
			long sentAt = agent.tick();
			Set<BlockPos> cells = new HashSet<>();
			for (BlockPos pos : BlockPos.betweenClosed(start, end)) {
				BlockPos cell = pos.immutable();
				cells.add(cell);
				inFlight.add(cell);
				agent.tracker.expectCommandChange(level, cell, target::matches, sentAt + BuildCommands.CONFIRM_TICKS, this::confirm);
			}
			batches.addLast(new Batch(sentAt, cells));
		}
		return Outcome.PENDING;
	}

	/** 照施工順序第一個還沒送出的格子。 */
	private BlockPos nextStart() {
		for (BlockPos pos : remaining.keySet()) if (!inFlight.contains(pos)) return pos;
		return null;
	}

	private boolean sameRun(BlockPos pos, BlockState previous, BuildTarget target) {
		return !inFlight.contains(pos) && target.equals(targets.get(pos)) && placeableState(pos) == previous;
	}

	private BlockState placeableState(BlockPos pos) {
		BlockState expected = remaining.get(pos);
		if (expected == null || !AreaInspection.validTarget(level, pos)) return null;
		BlockState current = level.getBlockState(pos);
		if (blueprint && !level.isUnobstructed(targets.get(pos).state(), pos, CollisionContext.empty())) return null;
		// 前一批可能已讓相連的花草消失。空氣仍可填，其他新出現的方塊要保留。
		return (current == expected || current.isAir()) && agent.guard.canPlaceInto(level, pos).allowed() ? current : null;
	}

	private void confirm(BlockPos pos) {
		if (running() && inFlight.remove(pos)) {
			remaining.remove(pos);
			markProgress();
		}
	}

	private String remainingText() {
		return "remaining=" + remaining.size() + " at="
			+ String.join(";", remaining.keySet().stream().limit(6).map(blockagent.game.Fmt::pos).toList())
			+ (remaining.size() > 6 ? ";..." : "");
	}
}
