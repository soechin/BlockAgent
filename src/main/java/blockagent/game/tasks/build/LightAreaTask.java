package blockagent.game.tasks.build;


import blockagent.game.step.Kit;
import blockagent.game.world.TaskPolicy;
import blockagent.core.nav.Goal;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.nav.Goals;
import blockagent.game.scan.Reach;
import blockagent.core.result.Outcome;
import blockagent.game.act.PlaceBlock;
import blockagent.game.tasks.Task;
import blockagent.core.world.PlantLayout;
import blockagent.core.world.SpawnLight;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.scan.LightScan;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * light_area：在範圍內一盞一盞放火把或燈籠，直到沒有能補的生怪點。每盞放下後等客戶端光照算完再重新掃描，
 * 下一盞挑能照到最多暗處的可放點({@link SpawnLight#pick})，所以牆擋住的光由重掃修正。
 * 只放在自己或天然的地板上(見 {@link LightScan#blocker})，放置照常經守門員檢查並記成自己的方塊。
 */
public final class LightAreaTask extends Task {
	/** 一次最多放幾盞。設計取捨：一組 64 個光源(原版火把與燈籠的堆疊上限)用完就結束，更大的區域分次呼叫。 */
	public static final int MAX_LIGHTS = 64;
	/**
	 * 放下後最多等這麼久讓客戶端光照更新：26.3 {@code ClientLevel.update} 每畫格才跑 {@code runLightUpdates}，
	 * 等到光源那格的方塊光等於光源亮度就繼續；最多等一秒。量測(light_area_skips_others_build 5 次，10 倍速)：都在下一個 tick 就更新；畫格率很低時夠不夠沒有量；不夠時下一盞會照還沒更新的亮度挑位置。
	 */
	private static final int LIGHT_SETTLE_MAX_TICKS = 20;
	/** 自己站在要放燈籠的格子上時往外讓開的距離：離開那一格又仍在觸及範圍內(幾何推導，同 plant)。 */
	private static final double STEP_ASIDE_DISTANCE = 2;
	/** 讓開最多等這麼久(同走不到的放棄時間)。 */
	private static final int STEP_ASIDE_MAX_TICKS = 40;

	static final String UNREACHABLE = "unreachable";
	static final String NOT_PLACED = "not_placed";
	static final String BLOCKED_BY_ENTITY = "blocked_by_entity";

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
	private BlockPos target;
	private int placed;
	/** 已經送出放置的那一格；被打斷後回來，那一格的方塊光已經是光源的亮度就算放好了。 */
	private BlockPos sent;
	/** 為什麼不再放了(放滿上限、光源用完)；沒有可補的點而結束時是 null。 */
	private String stopped;

	public LightAreaTask(Kit kit, ClientLevel level, BlockPos min, BlockPos max, Item item, int estimate) {
		super(kit, "light_area");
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
	protected TaskPolicy.Builder declare() {
		return super.declare().onFoot();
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
	protected Step flow(Minecraft mc) {
		return Steps.guard(m -> m.level == level ? Outcome.OK : Outcome.changed(ErrorCode.INTERRUPTED, "dimension changed"),
			Steps.loop(this::nextLight));
	}

	/** 回報為什麼停，以及重新掃描後還剩哪些生怪點、為什麼沒補；光源與放了幾盞在 {@link #progress} 裡。 */
	@Override
	protected String result(Minecraft mc) {
		LightScan.Result left = LightScan.scan(kit.guard, level, min, max, block);
		BlockPos from = mc.player.blockPosition();
		Kv kv = Kv.of().putIf(stopped != null, "stopped", stopped)
			.add(LightScan.summary(level, left, from, LightScan.estimate(left, from, item)));
		PlantLayout.reasons(skipped).forEach(kv::put);
		return kv.toString();
	}

	private static Outcome cannot(String reason) {
		return Outcome.changed(ErrorCode.INVALID_ARGUMENT, reason);
	}

	/**
	 * 一盞一輪：重新掃描、挑能照到最多暗處的可放點 → 走到搆得到 → 讓開、放下去 → 等光照算完。
	 * 這一格放不成就記下原因換別格；沒有可補的點、放滿上限或光源用完就結束。
	 */
	private Step nextLight() {
		Minecraft mc = Minecraft.getInstance();
		if (sent != null && level.getBrightness(LightLayer.BLOCK, sent) >= emission) lit();
		sent = null;
		if (placed >= MAX_LIGHTS) {
			stopped = "max_lights";
			return null;
		}
		LightScan.Result scan = LightScan.scan(kit.guard, level, min, max, block);
		List<SpawnLight.Spot> open = scan.lightable().stream().map(LightScan.Spot::pos).filter(p -> !failed.contains(p)).map(LightScan::point).toList();
		if (open.isEmpty()) return null;
		if (Inv.countWithOffhand(mc.player, s -> s.is(item)) == 0) {
			if (placed == 0) return Steps.result(Outcome.unmet(ErrorCode.MISSING_MATERIALS, "no " + Inv.id(item) + " left in inventory"));
			stopped = "out_of_" + Inv.id(item);
			return null;
		}
		SpawnLight.Spot me = LightScan.point(mc.player.blockPosition());
		List<SpawnLight.Spot> candidates = SpawnLight.nearest(open, me, SpawnLight.MAX_CANDIDATES);
		SpawnLight.Spot pick = candidates.get(SpawnLight.pick(scan.spots().stream().map(LightScan.Spot::point).toList(), candidates, reach, me));
		BlockPos spot = new BlockPos(pick.x(), pick.y(), pick.z());
		target = spot;
		BlockPos floor = spot.below();
		Step round = Steps.seq(
			WalkTo.toward(this, Goals.near(floor, 2), floor, m -> Reach.canReach(m.player, floor), _ -> cannot(UNREACHABLE)),
			Steps.defer(() -> stepAside(spot)),
			Steps.defer(() -> put(spot)),
			// 等客戶端光照算完再重新掃描
			Wait.until(_ -> level.getBrightness(LightLayer.BLOCK, spot) >= emission).atMost(LIGHT_SETTLE_MAX_TICKS));
		return Steps.mapFailure(round, o -> {
			if (o.kind() != Outcome.Kind.CHANGED) return o;
			failed.add(spot);
			skipped.add(new PlantLayout.Cell(spot.getX(), spot.getY(), spot.getZ(), o.reason()));
			return Outcome.OK;
		});
	}

	private void lit() {
		placed++;
		markProgress();
	}

	/** 放下去的方塊有碰撞(燈籠)而有生物站在那一格上。 */
	private boolean occupied(Minecraft mc, BlockPos spot) {
		BlockState light = block.defaultBlockState();
		return !light.getCollisionShape(level, spot).isEmpty() && PlaceBlock.entityBlocksPlacement(mc, spot, light);
	}

	/** 自己站在要放的那一格上時先往外讓開；讓開以後還有東西擋著，由 {@link #put} 略過這一格。 */
	private Step stepAside(BlockPos spot) {
		Minecraft mc = Minecraft.getInstance();
		// 等走路的時候世界可能變了：真的要放之前再問一次
		String why = LightScan.blocker(kit.guard, level, spot, block);
		if (why != null) return Steps.result(cannot(why));
		if (!occupied(mc, spot)) return null;
		Goal aside = Goals.away(STEP_ASIDE_DISTANCE, spot);
		Step walk = WalkTo.toward(this, aside, spot, m -> Goals.reached(aside, m.player.blockPosition()), _ -> Outcome.OK);
		return Steps.within(STEP_ASIDE_MAX_TICKS, walk, _ -> Outcome.OK);
	}

	/** 放下去並等伺服器回報：手上沒有了就回去重新規劃(由它收尾)，其他放不成的原因記下來換別格。 */
	private Step put(BlockPos spot) {
		Minecraft mc = Minecraft.getInstance();
		String why = LightScan.blocker(kit.guard, level, spot, block);
		if (why != null) return Steps.result(cannot(why));
		if (occupied(mc, spot)) return Steps.result(cannot(BLOCKED_BY_ENTITY));
		if (!Reach.canReach(mc.player, spot.below())) return Steps.result(cannot(UNREACHABLE));
		PlaceBlock place = new PlaceBlock(kit.guard, kit.tracker, kit.hands, spot, s -> s.is(item)).offhandToo();
		return Steps.seq(
			Steps.run(_ -> sent = spot),
			Steps.mapFailure(Steps.seq(Steps.perform(place), Steps.run(_ -> {
				lit();
				sent = null;
			})), o -> o.kind() == Outcome.Kind.UNMET ? Outcome.OK : cannot(o.kind() == Outcome.Kind.REFUSED ? LightScan.PROTECTED : NOT_PLACED)));
	}
}
