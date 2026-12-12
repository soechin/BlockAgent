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
 * {@link FakeClient} 裡找路：直線上沒有東西擋就走直線，否則沿格子中心繞過去(四個方向的最短路，像原版與導航沿路徑節點走)。
 * 生物只在同一層走；玩家的導航會上一格台階、往下跳最多 {@link #MAX_DROP} 格，腳下要有東西踩。不跳過缺口、不游泳、不爬梯子。
 */
final class FakeRoutes {
	/** 繞路與導航找目標格最多看多遠(格)：測試場地的大小，不是原版的數值。 */
	static final int RANGE = 24;
	/** 導航最多往下跳幾格(Baritone {@code maxFallHeightNoWater} 的預設值)。 */
	static final int MAX_DROP = 3;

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
	 * {@code playerNav} 是玩家的導航：關著的門與柵欄門當成走得過去，也會換層。上台階是先在原地升一格再走過去，
	 * 往下跳是先走到那一格的正上方再落下(都只在相鄰兩格之間)。
	 */
	List<Vec3> route(Entity mob, Vec3 to, boolean playerNav) {
		if (mob.getY() == to.y && clear(mob, mob.position(), to)) return List.of(to);
		BlockPos start = mob.blockPosition(), goal = BlockPos.containing(to.x, playerNav ? to.y : mob.getY(), to.z);
		Map<BlockPos, BlockPos> toward = new HashMap<>();
		ArrayDeque<BlockPos> open = new ArrayDeque<>();
		toward.put(goal, goal);
		open.add(goal);
		while (!open.isEmpty() && !toward.containsKey(start)) {
			BlockPos at = open.poll();
			for (Direction side : Direction.Plane.HORIZONTAL) {
				// 從 next 走進 at：rise 是 at 比 next 高幾格
				for (int rise = playerNav ? 1 : 0; rise >= (playerNav ? -MAX_DROP : 0); rise--) {
					BlockPos next = at.relative(side).below(rise);
					if (toward.containsKey(next) || next.distManhattan(start) > RANGE) continue;
					if (!stands(mob, next, start, playerNav) || !passes(mob, next, at, rise)) continue;
					toward.put(next, at);
					open.add(next);
				}
			}
		}
		if (!toward.containsKey(start)) return null;
		List<Vec3> stops = new ArrayList<>();
		BlockPos from = start;
		for (BlockPos at = toward.get(start); ; at = toward.get(at)) {
			// 上台階先在原地升上去，往下跳先走到正上方
			if (at.getY() > from.getY()) stops.add(Vec3.atBottomCenterOf(from.above(at.getY() - from.getY())));
			if (at.getY() < from.getY()) stops.add(Vec3.atBottomCenterOf(at.above(from.getY() - at.getY())));
			if (at.equals(goal)) break;
			stops.add(Vec3.atBottomCenterOf(at));
			from = at;
		}
		stops.add(to);
		return stops;
	}

	/**
	 * 玩家導航的目標：從玩家所在的格子照 {@link #route} 同樣的走法(平走、上一格台階、往下跳最多 {@link #MAX_DROP} 格)找出 {@link #RANGE} 格內
	 * 走得到的格子，其中算是到了目標、離玩家直線最近的那一格的腳底中心；走得到的都不是目標就回 null
	 * (Baritone 找的是走得到的目標格，走不到的目標不算；同樣走得到時挑直線最近的，是代價的近似)。
	 */
	Vec3 nearestGoal(Entity player, blockagent.core.nav.Goal goal) {
		BlockPos start = player.blockPosition();
		java.util.Set<BlockPos> seen = new java.util.HashSet<>(List.of(start));
		ArrayDeque<BlockPos> open = new ArrayDeque<>(List.of(start));
		BlockPos best = null;
		while (!open.isEmpty()) {
			BlockPos at = open.poll();
			if (goal.reached(at.getX(), at.getY(), at.getZ()) && (best == null || at.distSqr(start) < best.distSqr(start))) best = at;
			for (Direction side : Direction.Plane.HORIZONTAL) {
				for (int rise = 1; rise >= -MAX_DROP; rise--) {
					BlockPos next = at.relative(side).above(rise);
					if (seen.contains(next) || next.distManhattan(start) > RANGE) continue;
					if (!stands(player, next, start, true) || !passes(player, at, next, rise)) continue;
					seen.add(next);
					open.add(next);
				}
			}
		}
		return best == null ? null : Vec3.atBottomCenterOf(best);
	}

	/** 這一格站得住：起點、(玩家導航)關著的門，或包圍盒放得下而且(玩家導航)腳下有東西踩。 */
	private boolean stands(Entity mob, BlockPos cell, BlockPos start, boolean playerNav) {
		if (cell.equals(start) || playerNav && closedDoor(cell)) return true;
		if (!fits(mob, Vec3.atBottomCenterOf(cell))) return false;
		return !playerNav || !c.blocks.clientBlock(cell.below()).getCollisionShape(c.level, cell.below()).isEmpty();
	}

	/** 從 {@code from} 換到相鄰、高 {@code rise} 格的 {@code to}：上台階要 from 頭上有空間，往下跳要 to 上方一路空著。 */
	private boolean passes(Entity mob, BlockPos from, BlockPos to, int rise) {
		if (rise > 0) return fits(mob, Vec3.atBottomCenterOf(from.above(rise)));
		for (int k = 1; k <= -rise; k++) {
			if (!fits(mob, Vec3.atBottomCenterOf(to.above(k)))) return false;
		}
		return true;
	}
}
