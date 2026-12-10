package blockagent.game.tasks.build;


import blockagent.game.tasks.Moves;
import blockagent.game.tasks.Task;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import blockagent.core.world.PlantLayout;
import blockagent.core.world.SpawnLight;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.scan.LightScan;
import blockagent.game.world.OwnershipTracker;
import blockagent.game.tools.Tools;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * light_area：在範圍內一盞一盞放火把或燈籠，直到沒有能補的生怪點。每盞放下後等客戶端光照算完再重新掃描，
 * 下一盞挑能照到最多暗處的可放點({@link SpawnLight#pick})，所以牆擋住的光由重掃修正。
 * 只放在自己或天然的地板上(見 {@link LightScan#blocker})，放置照常經守門員檢查並記成自己的方塊。
 */
public final class LightAreaTask extends Task {
	/** 一次最多放幾盞：一組 64 個光源(原版火把與燈籠的堆疊上限)，更大的區域分次呼叫(經驗值)。 */
	public static final int MAX_LIGHTS = 64;
	/** 走不到的格子等這麼久就略過：Baritone 停下後 2 秒，同 plant(經驗值)。 */
	private static final int WALK_GIVE_UP_TICKS = 40;
	/**
	 * 放下後最多等這麼久讓客戶端光照更新：26.3 {@code ClientLevel.update} 每畫格才跑 {@code runLightUpdates}，
	 * 等到光源那格的方塊光等於光源亮度就繼續；1 秒足以涵蓋低畫格率(經驗值)。
	 */
	private static final int LIGHT_SETTLE_MAX_TICKS = 20;
	/** 自己站在要放燈籠的格子上時往外讓開的距離：離開那一格又仍在觸及範圍內(幾何推導，同 plant)。 */
	private static final double STEP_ASIDE_DISTANCE = 2;
	/** 讓開最多等這麼久(同走不到的放棄時間)。 */
	private static final int STEP_ASIDE_MAX_TICKS = 40;

	static final String UNREACHABLE = "unreachable";
	static final String NOT_PLACED = "not_placed";
	static final String BLOCKED_BY_ENTITY = "blocked_by_entity";

	private enum Phase {PLAN, WALK, ACT, STEP_ASIDE, CONFIRM, SETTLE}

	private final ClientLevel level;
	private final BlockPos min;
	private final BlockPos max;
	private final Item item;
	private final Block block;
	private final int emission;
	private final int reach;
	private final int estimate;
	private final Set<BlockPos> failed = new HashSet<>();
	private final List<PlantLayout.Cell> skipped = new ArrayList<>();
	private Phase phase = Phase.PLAN;
	private BlockPos target;
	private int placed;
	private int waitTicks;
	private boolean steppedAside;
	private CompletableFuture<OwnershipTracker.Confirmation> confirm;

	public LightAreaTask(Agent agent, ClientLevel level, BlockPos min, BlockPos max, Item item, int estimate) {
		super(agent, "light_area");
		this.level = level;
		this.min = min.immutable();
		this.max = max.immutable();
		this.item = item;
		this.block = LightScan.block(item);
		this.emission = LightScan.emission(item);
		this.reach = SpawnLight.reach(emission, LightScan.rules(level));
		this.estimate = estimate;
	}

	@Override
	public String describe() {
		return "補光 " + name(item);
	}

	@Override
	public Progress hudProgress() {
		return new Progress(placed, Math.max(placed, estimate));
	}

	@Override
	public String progress() {
		Kv kv = Kv.of().put("item", Inv.id(item)).put("placed", placed);
		if (running() && target != null) kv.put("target", Fmt.pos(target));
		return kv.toString();
	}

	@Override
	public boolean moves() {
		return true;
	}

	private void skip(String reason) {
		failed.add(target);
		skipped.add(new PlantLayout.Cell(target.getX(), target.getY(), target.getZ(), reason));
		phase = Phase.PLAN;
	}

	private void approach() {
		resetApproach();
		path(new GoalNear(target.below(), 2));
		phase = Phase.WALK;
		waitTicks = 0;
	}

	@Override
	protected void tick(Minecraft mc) {
		if (mc.level != level) {
			fail(ErrorCode.INTERRUPTED, "dimension changed");
			return;
		}
		switch (phase) {
			case PLAN -> plan(mc);
			case WALK -> {
				trackApproach(mc, target.below());
				if (Moves.canReach(mc.player, target.below())) {
					Bari.stopAll();
					phase = Phase.ACT;
				} else if (!Bari.busy() && waitTicks++ > WALK_GIVE_UP_TICKS) {
					skip(UNREACHABLE);
				}
			}
			case ACT -> act(mc);
			case STEP_ASIDE -> {
				// Baritone 下一 tick 才開始走：至少等 2 tick 再看它停了沒
				if (!Bari.busy() && waitTicks > 1 || ++waitTicks > STEP_ASIDE_MAX_TICKS) {
					Bari.stopAll();
					if (Moves.canReach(mc.player, target.below())) phase = Phase.ACT;
					else skip(UNREACHABLE);
				}
			}
			case CONFIRM -> {
				if (!confirm.isDone()) return;
				BlockState st = confirm.join().state();
				if (st != null && st.is(block)) {
					placed++;
					markProgress();
					phase = Phase.SETTLE;
					waitTicks = 0;
				} else skip(NOT_PLACED);
			}
			case SETTLE -> {
				if (level.getBrightness(LightLayer.BLOCK, target) >= emission || ++waitTicks > LIGHT_SETTLE_MAX_TICKS) phase = Phase.PLAN;
			}
		}
	}

	private void plan(Minecraft mc) {
		if (placed >= MAX_LIGHTS) {
			finish(mc, "max_lights");
			return;
		}
		LightScan.Result scan = LightScan.scan(agent, level, min, max, block);
		List<SpawnLight.Spot> open = scan.lightable().stream().map(LightScan.Spot::pos).filter(p -> !failed.contains(p)).map(LightScan::point).toList();
		if (open.isEmpty()) {
			finish(mc, null);
			return;
		}
		if (Inv.countWithOffhand(mc.player, s -> s.is(item)) == 0) {
			finish(mc, "out_of_" + Inv.id(item));
			return;
		}
		SpawnLight.Spot me = LightScan.point(mc.player.blockPosition());
		List<SpawnLight.Spot> candidates = SpawnLight.nearest(open, me, SpawnLight.MAX_CANDIDATES);
		SpawnLight.Spot pick = candidates.get(SpawnLight.pick(scan.spots().stream().map(LightScan.Spot::point).toList(), candidates, reach, me));
		target = new BlockPos(pick.x(), pick.y(), pick.z());
		steppedAside = false;
		waitTicks = 0;
		if (Moves.canReach(mc.player, target.below())) phase = Phase.ACT;
		else approach();
	}

	private void act(Minecraft mc) {
		// 等走路的時候世界可能變了：真的要放之前再問一次
		String why = LightScan.blocker(agent, level, target, block);
		if (why != null) {
			skip(why);
			return;
		}
		BlockState light = block.defaultBlockState();
		if (!light.getCollisionShape(level, target).isEmpty() && Tools.entityBlocksPlacement(mc, target, light)) {
			if (steppedAside) {
				skip(BLOCKED_BY_ENTITY);
				return;
			}
			steppedAside = true;
			path(new GoalRunAway(STEP_ASIDE_DISTANCE, target));
			phase = Phase.STEP_ASIDE;
			waitTicks = 0;
			return;
		}
		if (!Inv.selectInHandWithOffhand(mc, s -> s.is(item))) {
			phase = Phase.PLAN;
			return;
		}
		long mark = agent.guard.blockMark();
		if (!Moves.useOn(mc, target.below(), Direction.UP).consumesAction()) {
			skip(agent.guard.blockedAfter(mark) != null ? LightScan.PROTECTED : NOT_PLACED);
			return;
		}
		confirm = agent.tracker.confirmPlacement(level, target, block);
		phase = Phase.CONFIRM;
	}

	/** 結案：回報放了幾盞，以及重新掃描後還剩哪些生怪點、為什麼沒補。 */
	private void finish(Minecraft mc, String stopped) {
		if (stopped != null && stopped.startsWith("out_of_") && placed == 0) {
			fail(ErrorCode.MISSING_MATERIALS, "no " + Inv.id(item) + " left in inventory");
			return;
		}
		LightScan.Result left = LightScan.scan(agent, level, min, max, block);
		BlockPos from = mc.player.blockPosition();
		Kv kv = Kv.of().put("placed", placed).putIf(stopped != null, "stopped", stopped)
			.add(LightScan.summary(level, left, from, item, LightScan.estimate(left, from, item)));
		PlantLayout.reasons(skipped).forEach(kv::put);
		done(kv.toString());
	}

	@Override
	protected void onStop(Minecraft mc) {
		Bari.stopAll();
	}

	/** 反射接手時可能被帶走或換了手上的東西：還沒點下去的這一格從頭來(同 plant)。 */
	@Override
	protected void onResume(Minecraft mc) {
		waitTicks = 0;
		if (target == null) return;
		if (phase == Phase.ACT || phase == Phase.WALK || phase == Phase.STEP_ASIDE) {
			if (Moves.canReach(mc.player, target.below())) phase = Phase.ACT;
			else approach();
		}
	}
}
