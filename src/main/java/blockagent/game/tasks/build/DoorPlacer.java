package blockagent.game.tasks.build;


import blockagent.core.result.ErrorCode;
import blockagent.core.result.Outcome;
import blockagent.game.act.PlaceBlock;
import blockagent.game.step.Step;
import blockagent.game.step.StepHost;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.AABB;
import blockagent.game.scan.Reach;
import blockagent.game.act.Moves;
import blockagent.game.Agent;
import blockagent.game.build.BuildTarget;
import blockagent.game.world.Creative;
import blockagent.game.Inv;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 藍圖的門(S4.8a)：其他格子都處理完之後，一扇一扇用一般放置裝上。
 * 門的朝向跟著玩家面對的方向，所以站在門朝向的反方向(屋內)那一格，面向門口放下去。
 */
final class DoorPlacer {
	/** 走到放門的位置最多等 10 秒。 */
	private static final int WALK_TICKS = 20 * 10;
	/** 轉頭之後等伺服器收到新的朝向再放(門的朝向是伺服器照玩家的朝向決定的)。 */
	private static final int TURN_TICKS = 3;

	private final Agent agent;
	private final Deque<Map.Entry<BlockPos, BuildTarget>> queue;
	private final Set<BlockPos> cells;
	private final List<String> failed = new ArrayList<>();
	private int placed;

	DoorPlacer(Agent agent, Map<BlockPos, BuildTarget> doors) {
		this.agent = agent;
		this.queue = new ArrayDeque<>(doors.entrySet());
		Set<BlockPos> all = new java.util.HashSet<>();
		for (BlockPos pos : doors.keySet()) {
			all.add(pos);
			all.add(pos.above());
		}
		this.cells = Set.copyOf(all);
	}

	boolean isEmpty() {
		return queue.isEmpty() && placed == 0 && failed.isEmpty();
	}

	/** 門的上下兩格：施工期間不能拿來墊腳，自己放下去的門也不算鷹架。 */
	boolean covers(BlockPos pos) {
		return cells.contains(pos);
	}

	/** 只有正在裝的那扇門的下半格，可以放那種門。 */
	boolean allows(BlockPos pos, Item item) {
		var entry = queue.peekFirst();
		return entry != null && entry.getKey().equals(pos) && entry.getValue().state().getBlock().asItem() == item;
	}

	int placed() {
		return placed;
	}

	/** 沒裝上的門，每個是 {@code x,y,z:原因}(S3.0b)。 */
	List<String> failed() {
		return failed;
	}

	/** 一扇一扇裝完所有的門；裝不上的記下原因跳過，不算失敗。 */
	Step steps(StepHost host) {
		return Steps.loop(() -> nextDoor(host));
	}

	private Step nextDoor(StepHost host) {
		Minecraft mc = Minecraft.getInstance();
		while (!queue.isEmpty()) {
			var entry = queue.peekFirst();
			BlockPos pos = entry.getKey();
			BuildTarget target = entry.getValue();
			BlockState current = mc.level.getBlockState(pos);
			if (target.matches(current)) {
				placed++;
				queue.pollFirst();
				continue;
			}
			String why = cannotPlace(mc, pos, target, current);
			if (why == null) return install(host, pos, target);
			give(pos, why);
		}
		return null;
	}

	/** 這扇門現在放不了的原因；可以放回 null。 */
	private static String cannotPlace(Minecraft mc, BlockPos pos, BuildTarget target, BlockState current) {
		if ((!current.isAir() && !current.canBeReplaced()) || !mc.level.getBlockState(pos.above()).canBeReplaced()) {
			return "blocked_by:" + RuleGuard.shortId(current.isAir() ? mc.level.getBlockState(pos.above()) : current);
		}
		BlockPos below = pos.below();
		if (mc.level.getBlockState(below).getCollisionShape(mc.level, below).isEmpty()) return "no_support";
		Item item = target.state().getBlock().asItem();
		if (Inv.count(mc.player, item) == 0 && !Creative.takeIntoHotbar(mc, item, 1)) return "no_item:" + Inv.id(item);
		return null;
	}

	/** 走到門的內側站好 → 面向門口等伺服器收到朝向 → 放下去等確認。 */
	private Step install(StepHost host, BlockPos pos, BuildTarget target) {
		Item item = target.state().getBlock().asItem();
		Direction facing = target.state().getValue(DoorBlock.FACING);
		BlockPos below = pos.below();
		BlockHitResult hit = Reach.hit(below, Direction.UP);
		Step walk = Steps.within(WALK_TICKS,
			WalkTo.onto(host, pos.relative(facing.getOpposite()), m -> inPosition(m.player, pos, facing), _ -> skip("unreachable")), _ -> skip("unreachable"));
		Step face = Steps.during(Wait.until(_ -> true).atLeast(TURN_TICKS), m -> {
			Moves.lookAt(m.player, hit.getLocation());
			return Outcome.PENDING;
		});
		PlaceBlock put = new PlaceBlock(agent.guard, agent.tracker, agent.hands, pos, s -> s.is(item)).hitting(hit);
		Step place = Steps.mapFailure(Steps.perform(put), o -> switch (o.kind()) {
			case REFUSED -> skip("rule:" + o.code());
			case UNMET -> skip("cannot_hold:" + Inv.id(item));
			case REJECTED -> skip(put.reply() == null ? "obstructed" : "placed_other:" + describe(put.reply().state()));
			default -> skip("not_placed");
		});
		Step all = Steps.seq(walk, m -> {
			if (m.player.containerMenu != m.player.inventoryMenu) m.player.closeContainer();
			return Outcome.OK;
		}, face, place, _ -> {
			BlockState now = put.reply().state();
			return target.matches(now) ? Outcome.OK : skip("placed_other:" + describe(now));
		});
		return Steps.mapFailure(all, o -> {
			if (o.kind() != Outcome.Kind.CHANGED) return o;
			give(pos, o.reason());
			return Outcome.OK;
		});
	}

	/** 這扇門裝不上：{@code reason} 是回報給 AI 的原因。 */
	private static Outcome skip(String reason) {
		return Outcome.changed(ErrorCode.INVALID_ARGUMENT, reason);
	}

	/**
	 * 要站在門的內側、面向門口，而且身體不能卡在門的兩格裡(站在門口上時原版放不下去，方向也算不準)。
	 * 門朝哪邊看的是玩家面向最接近的水平方向：側向偏移比前後距離大時會裝歪 90°(H12)。
	 */
	private static boolean inPosition(LocalPlayer player, BlockPos pos, Direction facing) {
		Vec3 toDoor = Vec3.atCenterOf(pos).subtract(player.position());
		double ahead = toDoor.x * facing.getStepX() + toDoor.z * facing.getStepZ();
		double side = Math.abs(toDoor.x * facing.getStepZ()) + Math.abs(toDoor.z * facing.getStepX());
		boolean clear = !player.getBoundingBox().intersects(new AABB(pos).expandTowards(0, 1, 0));
		return ahead >= 0.8 && side <= 1.0 && side < ahead && clear && Reach.canReach(player, pos.below());
	}

	private static String describe(BlockState state) {
		return net.minecraft.commands.arguments.blocks.BlockStateParser.serialize(state);
	}

	private void give(BlockPos pos, String reason) {
		failed.add(blockagent.game.Fmt.pos(pos) + ":" + reason);
		agent.log.log(blockagent.game.ActionLog.Source.ai, "door_skip", pos.toShortString() + " " + reason);
		if (!queue.isEmpty() && queue.peekFirst().getKey().equals(pos)) queue.pollFirst();
	}
}
