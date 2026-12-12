package blockagent.game.tasks;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link FakeClient} 裡在平地上找路：直線上沒有東西擋就走直線，否則沿格子中心繞過去(同一層、四個方向的最短路，像原版與導航沿路徑節點走)。
 * 不上下坡、不跳、不游泳。
 */
final class FakeRoutes {
	/** 繞路最多看多遠(格)：測試場地的大小，不是原版的數值。 */
	private static final int RANGE = 24;

	private final FakeClient c;

	FakeRoutes(FakeClient c) {
		this.c = c;
	}

	/** 這個實體的包圍盒放在 {@code at}(腳底)會不會卡到方塊。 */
	boolean fits(Entity mob, Vec3 at) {
		double half = mob.getBbWidth() / 2;
		AABB box = new AABB(at.x - half, at.y, at.z - half, at.x + half, at.y + mob.getBbHeight(), at.z + half).deflate(1e-4);
		return !c.level.getBlockCollisions(null, box).iterator().hasNext();
	}

	/** 關著的門或柵欄門。 */
	boolean closedDoor(BlockPos pos) {
		BlockState state = c.blocks.clientBlock(pos);
		if (state.getBlock() instanceof FenceGateBlock) return !state.getValue(FenceGateBlock.OPEN);
		return state.getBlock() instanceof DoorBlock && !state.getValue(DoorBlock.OPEN);
	}

	/** 從 {@code from} 直線走到 {@code to}，一路上包圍盒都不會卡到方塊。 */
	private boolean clear(Entity mob, Vec3 from, Vec3 to) {
		int parts = Math.max(1, (int) Math.ceil(Math.hypot(to.x - from.x, to.z - from.z) / 0.25));
		for (int i = 1; i <= parts; i++) {
			double t = (double) i / parts;
			if (!fits(mob, new Vec3(from.x + (to.x - from.x) * t, from.y, from.z + (to.z - from.z) * t))) return false;
		}
		return true;
	}

	/**
	 * 從這個實體現在的位置到 {@code to} 要依序經過的點(最後一個是 {@code to})；走不到回 null。
	 * {@code opensDoors} 是會自己開門的(玩家的導航)：關著的門與柵欄門當成走得過去。
	 */
	List<Vec3> route(Entity mob, Vec3 to, boolean opensDoors) {
		if (clear(mob, mob.position(), to)) return List.of(to);
		BlockPos start = mob.blockPosition(), goal = BlockPos.containing(to.x, mob.getY(), to.z);
		Map<BlockPos, BlockPos> toward = new HashMap<>();
		ArrayDeque<BlockPos> open = new ArrayDeque<>();
		toward.put(goal, goal);
		open.add(goal);
		while (!open.isEmpty() && !toward.containsKey(start)) {
			BlockPos at = open.poll();
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos next = at.relative(side);
				if (toward.containsKey(next) || next.distManhattan(start) > RANGE) continue;
				boolean passable = next.equals(start) || fits(mob, Vec3.atBottomCenterOf(next)) || opensDoors && closedDoor(next);
				if (!passable) continue;
				toward.put(next, at);
				open.add(next);
			}
		}
		if (!toward.containsKey(start)) return null;
		List<Vec3> stops = new ArrayList<>();
		for (BlockPos at = toward.get(start); !at.equals(goal); at = toward.get(at)) stops.add(Vec3.atBottomCenterOf(at));
		stops.add(to);
		return stops;
	}
}
