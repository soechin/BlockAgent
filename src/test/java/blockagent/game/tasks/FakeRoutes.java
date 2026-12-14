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
 * {@link FakeClient} 裡生物的走位找路：直線上沒有東西擋、一路腳下都有東西踩就走直線，否則沿格子中心繞過去(四個方向的最短路)。
 * 生物只在同一層走、每一格都要腳下有東西踩(原版 {@code WalkNodeEvaluator} 不走懸空的格子)。
 * 玩家的導航路線改由正式尋路器({@code RouteSearch})計算，不在此重寫。
 */
final class FakeRoutes {
	/** 生物繞路最多看多遠(格)：測試場地的大小，不是原版的數值。 */
	static final int RANGE = 24;

	private final FakeClient c;

	FakeRoutes(FakeClient c) {
		this.c = c;
	}

	/** 這個實體的包圍盒放在 {@code at}(腳底)會不會卡到方塊。 */
	boolean fits(Entity mob, Vec3 at) {
		return !c.level.getBlockCollisions(null, box(mob, at)).iterator().hasNext();
	}

	/** 包圍盒從 {@code from} 移到相鄰一站 {@code to} 一路上會卡到的方塊中最上面那一個(往下跳時就是腳下最近的那一格)；沒有回 null。 */
	BlockPos firstBlocking(Entity mob, Vec3 from, Vec3 to) {
		List<BlockPos> cells = blocking(box(mob, from).minmax(box(mob, to)));
		return cells.isEmpty() ? null : cells.getLast();
	}

	private static AABB box(Entity mob, Vec3 at) {
		double half = mob.getBbWidth() / 2;
		return new AABB(at.x - half, at.y, at.z - half, at.x + half, at.y + mob.getBbHeight(), at.z + half).deflate(1e-4);
	}

	/** 和這個包圍盒重疊、有碰撞形狀的方塊(包圍盒在格子中心時只佔一欄，依序由下往上)。 */
	private List<BlockPos> blocking(AABB box) {
		List<BlockPos> cells = new ArrayList<>();
		for (BlockPos cell : BlockPos.betweenClosed(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ))) {
			var shape = c.blocks.clientBlock(cell).getCollisionShape(c.level, cell);
			if (!shape.isEmpty() && shape.move(cell).toAabbs().stream().anyMatch(box::intersects)) cells.add(cell.immutable());
		}
		return cells;
	}

	/** 關著、手開得了的門或柵欄門(鐵門要紅石才開，javap 26.3 {@code DoorBlock.useWithoutItem} 先看 {@code BlockSetType.canOpenByHand})。 */
	boolean closedDoor(BlockPos pos) {
		BlockState state = c.blocks.clientBlock(pos);
		if (state.getBlock() instanceof FenceGateBlock) return !state.getValue(FenceGateBlock.OPEN);
		return state.getBlock() instanceof DoorBlock door && door.type().canOpenByHand() && !state.getValue(DoorBlock.OPEN);
	}

	/** 實體放在 {@code at}(腳底)時腳下有東西踩：包圍盒正下方半格內碰得到方塊(站在邊緣、一部分懸空也算)。 */
	private boolean floored(Entity mob, Vec3 at) {
		AABB box = box(mob, at);
		return c.level.getBlockCollisions(null, new AABB(box.minX, at.y - 0.5, box.minZ, box.maxX, at.y, box.maxZ)).iterator().hasNext();
	}

	/** 從 {@code from} 直線走到 {@code to}，一路上包圍盒都不會卡到方塊，腳下都有東西踩。 */
	boolean clear(Entity mob, Vec3 from, Vec3 to) {
		int parts = Math.max(1, (int) Math.ceil(Math.hypot(to.x - from.x, to.z - from.z) / 0.25));
		for (int i = 1; i <= parts; i++) {
			double t = (double) i / parts;
			Vec3 at = new Vec3(from.x + (to.x - from.x) * t, from.y, from.z + (to.z - from.z) * t);
			if (!fits(mob, at) || !floored(mob, at)) return false;
		}
		return true;
	}

	/** 從這隻生物現在的位置到 {@code to} 要依序經過的點(最後一個是 {@code to})；只在同一層走，走不到回 null。 */
	List<Vec3> route(Entity mob, Vec3 to) {
		if (mob.getY() == to.y && clear(mob, mob.position(), to)) return List.of(to);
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
				if (!stands(mob, next, start) || !passes(mob, next, at)) continue;
				toward.put(next, at);
				open.add(next);
			}
		}
		if (!toward.containsKey(start)) return null;
		List<Vec3> stops = new ArrayList<>();
		for (BlockPos at = toward.get(start); !at.equals(goal); at = toward.get(at)) {
			stops.add(Vec3.atBottomCenterOf(at));
		}
		stops.add(to);
		return stops;
	}

	/** 這一格站得住：起點，或包圍盒放得下而且腳下有東西踩。 */
	private boolean stands(Entity mob, BlockPos cell, BlockPos start) {
		if (cell.equals(start)) return true;
		if (!fits(mob, Vec3.atBottomCenterOf(cell))) return false;
		return !c.blocks.clientBlock(cell.below()).getCollisionShape(c.level, cell.below()).isEmpty();
	}

	/** 從 {@code from} 橫向移到相鄰的 {@code to} 時包圍盒掃過的地方不卡方塊。 */
	private boolean passes(Entity mob, BlockPos from, BlockPos to) {
		return blocking(box(mob, Vec3.atBottomCenterOf(from)).minmax(box(mob, Vec3.atBottomCenterOf(to)))).isEmpty();
	}
}
