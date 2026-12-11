package blockagent.game.tasks.build;


import blockagent.game.scan.AreaInspection;
import blockagent.core.result.Outcome;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.tasks.Task;
import blockagent.game.Agent;
import blockagent.game.act.Fill;
import blockagent.game.act.FillCommands;
import blockagent.game.scan.BuildTarget;
import blockagent.game.world.Creative;
import blockagent.core.world.FillBoxes;
import blockagent.core.result.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 使用帶有原方塊狀態篩選條件的 fill：目標和原狀態都相同的格子合併成長方體，一則指令處理一塊；
 * 不必等前一批確認就能送下一批，每批是一個 {@link Fill}，各自等伺服器確認。
 */
public final class CommandBuildTask extends Task {
	private final ClientLevel level;
	private final String what;
	private final Map<BlockPos, BuildTarget> targets;
	private final boolean blueprint;
	private final LinkedHashMap<BlockPos, BlockState> remaining;
	private final int total;
	private final Set<BlockPos> inFlight = new HashSet<>();
	/** 送出去還沒全部確認的批次。 */
	private final List<Fill> batches = new ArrayList<>();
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
		if (!FillCommands.available(mc)) return Outcome.changed(ErrorCode.INTERRUPTED, "server revoked permission for build commands");
		var sent = batches.iterator();
		while (sent.hasNext()) {
			Outcome batch = sent.next().tick(mc);
			if (batch.ok()) sent.remove();
			else if (!batch.pending()) return batch;
		}
		while (agent.fills.ready(mc)) {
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
				(x, y, z) -> sameRun(new BlockPos(x, y, z), previous, target), FillCommands.MAX_FILL_VOLUME);
			BlockPos end = start.offset(size.dx() - 1, size.dy() - 1, size.dz() - 1);
			if (!agent.fills.ready(mc, size.volume())) return Outcome.PENDING;
			Fill batch = new Fill(agent.fills, agent.tracker, level, start, end, previous, target.state(), target::matches).onCell(this::confirm);
			for (BlockPos pos : BlockPos.betweenClosed(start, end)) inFlight.add(pos.immutable());
			// 額度剛問過，這一下就會送出去；回來不是「還在等」就是當下送不出去
			Outcome sending = batch.tick(mc);
			if (!sending.pending()) return sending;
			batches.add(batch);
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
		// 任務不在跑的時候(被接手、已結束)只記這一格不在途中；回來時由 fill 開頭的比對劃掉
		if (inFlight.remove(pos) && running()) {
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
