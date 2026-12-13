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
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Predicate;

/**
 * {@link FakeClient} 裡找路：直線上沒有東西擋、一路腳下都有東西踩就走直線，否則沿格子中心繞過去(四個方向的最短路，像原版與導航沿路徑節點走)。
 * 每一格都要腳下有東西踩(原版 {@code WalkNodeEvaluator} 與 Baritone 都不走懸空的格子)。生物只在同一層走；玩家的導航會上一格台階、
 * 往下跳最多 {@link #MAX_DROP} 格，關著的門只有手開得了的才當成走得過去(鐵門不行，原版 {@code BlockSetType.canOpenByHand})。
 * 不跳過缺口、不游泳、不爬梯子。挖路與墊高的代價({@link #DIG_COST}、{@link #PLACE_COST})與「走不到才挖、才墊」是替身自訂的，
 * 不是 Baritone 的：案例裡釘住的挖路、墊高路線與 tick 只代表替身。
 */
final class FakeRoutes {
	/** 繞路與導航找目標格最多看多遠(格)：測試場地的大小，不是原版的數值。 */
	static final int RANGE = 24;
	/** 導航最多往下跳幾格(Baritone {@code maxFallHeightNoWater} 的預設值)。 */
	static final int MAX_DROP = 3;
	/** 挖路時挖一個方塊比走一格多出的代價(測試用的取捨：挖遠比走貴，不是 Baritone 的數值)。 */
	private static final int DIG_COST = 8;
	/** 墊一個方塊比走一格多出的代價(同上，只取「墊高比走貴」)。 */
	private static final int PLACE_COST = 8;

	/** 玩家導航的路線：依序要走的點，與路上要在腳下墊方塊的格子(走到那一格正上方時放)。 */
	record Route(List<Vec3> stops, Set<BlockPos> scaffold) {
	}

	private final FakeClient c;
	/** 找路時當成挖得掉的方塊(導航挖路時用)；null 表示不挖。 */
	private Predicate<BlockPos> digs;

	FakeRoutes(FakeClient c) {
		this.c = c;
	}

	/** 這個實體的包圍盒放在 {@code at}(腳底)會不會卡到方塊(找挖路的路線時，挖得掉的不算)。 */
	boolean fits(Entity mob, Vec3 at) {
		AABB box = box(mob, at);
		if (digs == null) return !c.level.getBlockCollisions(null, box).iterator().hasNext();
		for (BlockPos cell : blocking(box)) {
			if (!digs.test(cell)) return false;
		}
		return true;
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

	/**
	 * 玩家導航到 {@code goal} 的路線：先找不必挖也不必墊的；沒有時，再找把 {@code digs} 接受的方塊挖掉({@code digs} 是 null 就不挖)、
	 * {@code pillars} 時原地墊高的路線(見 {@link #workRoute}；Baritone 照代價挑路，挖與墊的代價比繞一段路高得多，這裡簡化成走不到才挖、才墊)。
	 * 都沒有回 null。
	 */
	Route playerRoute(Entity player, blockagent.core.nav.Goal goal, Predicate<BlockPos> digs, boolean pillars) {
		Vec3 to = nearestGoal(player, goal);
		if (to != null) {
			List<Vec3> walk = route(player, to, true);
			return walk == null ? null : new Route(walk, Set.of());
		}
		if (digs == null && !pillars) return null;
		this.digs = digs == null ? _ -> false : digs;
		try {
			return workRoute(player, goal, pillars);
		} finally {
			this.digs = null;
		}
	}

	/**
	 * 要挖或墊的路線：照 {@link #route} 同樣的走法，再加上 {@code pillars} 時原地墊高一格(Baritone {@code MovementPillar}：跳起來在腳下放方塊)。
	 * 每走一格代價 1，每挖一個方塊另加 {@link #DIG_COST}、每墊一個另加 {@link #PLACE_COST}，找到代價最小的目標格
	 * (Baritone 的做法：走一格約 4.6 tick，挖與放照花的時間再加懲罰，這裡只取「挖、墊都遠比走貴」)。{@link #RANGE} 格內沒有回 null。
	 */
	private Route workRoute(Entity player, blockagent.core.nav.Goal goal, boolean pillars) {
		BlockPos start = player.blockPosition();
		Map<BlockPos, Integer> cost = new HashMap<>(Map.of(start, 0));
		Map<BlockPos, BlockPos> parent = new HashMap<>();
		PriorityQueue<BlockPos> open = new PriorityQueue<>(Comparator.comparingInt(cost::get));
		open.add(start);
		while (!open.isEmpty()) {
			BlockPos at = open.poll();
			if (goal.reached(at.getX(), at.getY(), at.getZ())) {
				List<BlockPos> cells = new ArrayList<>(List.of(at));
				while (parent.containsKey(cells.getFirst())) cells.addFirst(parent.get(cells.getFirst()));
				Set<BlockPos> scaffold = new HashSet<>();
				for (int i = 1; i < cells.size(); i++) {
					if (cells.get(i).equals(cells.get(i - 1).above())) scaffold.add(cells.get(i - 1));
				}
				return new Route(stops(cells, Vec3.atBottomCenterOf(at)), scaffold);
			}
			BlockPos up = at.above();
			// 原地墊高：腳下這一格放方塊，人升到上面一格(頭頂擋著的照樣挖)
			if (pillars && up.distManhattan(start) <= RANGE && c.blocks.clientBlock(at).canBeReplaced() && fits(player, Vec3.atBottomCenterOf(up))) {
				int step = cost.get(at) + 1 + PLACE_COST + DIG_COST * blocking(box(player, Vec3.atBottomCenterOf(up))).size();
				if (step < cost.getOrDefault(up, Integer.MAX_VALUE)) {
					cost.put(up, step);
					parent.put(up, at);
					open.remove(up);
					open.add(up);
				}
			}
			for (Direction side : Direction.Plane.HORIZONTAL) {
				for (int rise = 1; rise >= -MAX_DROP; rise--) {
					BlockPos next = at.relative(side).above(rise);
					if (next.distManhattan(start) > RANGE || !stands(player, next, start, true) || !passes(player, at, next, rise, true)) continue;
					int step = cost.get(at) + 1 + DIG_COST * dug(player, at, next, rise);
					if (step >= cost.getOrDefault(next, Integer.MAX_VALUE)) continue;
					cost.put(next, step);
					parent.put(next, at);
					open.remove(next);
					open.add(next);
				}
			}
		}
		return null;
	}

	/** 從 {@code from} 換到相鄰、高 {@code rise} 格的 {@code to} 要挖掉幾個方塊(升上去的那一格頭頂、往下跳經過的格子與落點)。 */
	private int dug(Entity mob, BlockPos from, BlockPos to, int rise) {
		Set<BlockPos> cells = new HashSet<>(blocking(box(mob, Vec3.atBottomCenterOf(to))));
		if (rise > 0) cells.addAll(blocking(box(mob, Vec3.atBottomCenterOf(from.above(rise)))));
		for (int k = 1; k <= -rise; k++) cells.addAll(blocking(box(mob, Vec3.atBottomCenterOf(to.above(k)))));
		return cells.size();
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
	private boolean clear(Entity mob, Vec3 from, Vec3 to) {
		int parts = Math.max(1, (int) Math.ceil(Math.hypot(to.x - from.x, to.z - from.z) / 0.25));
		for (int i = 1; i <= parts; i++) {
			double t = (double) i / parts;
			Vec3 at = new Vec3(from.x + (to.x - from.x) * t, from.y, from.z + (to.z - from.z) * t);
			if (!fits(mob, at) || !floored(mob, at)) return false;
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
					if (!stands(mob, next, start, playerNav) || !passes(mob, next, at, rise, playerNav)) continue;
					toward.put(next, at);
					open.add(next);
				}
			}
		}
		if (!toward.containsKey(start)) return null;
		List<BlockPos> cells = new ArrayList<>(List.of(start));
		for (BlockPos at = toward.get(start); !at.equals(cells.getLast()); at = toward.get(at)) cells.add(at);
		return stops(cells, to);
	}

	/** 依序經過這些相鄰的格子(第一格是起點、最後一格是終點)要走的點，最後一個是 {@code to}。 */
	private static List<Vec3> stops(List<BlockPos> cells, Vec3 to) {
		List<Vec3> stops = new ArrayList<>();
		for (int i = 1; i < cells.size(); i++) {
			BlockPos from = cells.get(i - 1), at = cells.get(i);
			boolean pillar = at.equals(from.above());
			// 上台階先在原地升上去，往下跳先走到正上方(原地墊高本來就在同一欄)
			if (at.getY() > from.getY() && !pillar) stops.add(Vec3.atBottomCenterOf(from.above(at.getY() - from.getY())));
			if (at.getY() < from.getY()) stops.add(Vec3.atBottomCenterOf(at.above(from.getY() - at.getY())));
			if (i < cells.size() - 1) stops.add(Vec3.atBottomCenterOf(at));
		}
		stops.add(to);
		return stops;
	}

	/**
	 * 玩家導航的目標：從玩家所在的格子照 {@link #route} 同樣的走法(平走、上一格台階、往下跳最多 {@link #MAX_DROP} 格)找出 {@link #RANGE} 格內
	 * 走得到的格子，其中算是到了目標、離玩家直線最近的那一格的腳底中心；走得到的都不是目標就回 null
	 * (Baritone 找的是走得到的目標格，走不到的目標不算；同樣走得到時挑直線最近的，是代價的近似)。
	 */
	private Vec3 nearestGoal(Entity player, blockagent.core.nav.Goal goal) {
		BlockPos start = player.blockPosition();
		Set<BlockPos> seen = new HashSet<>(List.of(start));
		ArrayDeque<BlockPos> open = new ArrayDeque<>(List.of(start));
		BlockPos best = null;
		while (!open.isEmpty()) {
			BlockPos at = open.poll();
			if (goal.reached(at.getX(), at.getY(), at.getZ()) && (best == null || at.distSqr(start) < best.distSqr(start))) best = at;
			for (Direction side : Direction.Plane.HORIZONTAL) {
				for (int rise = 1; rise >= -MAX_DROP; rise--) {
					BlockPos next = at.relative(side).above(rise);
					if (seen.contains(next) || next.distManhattan(start) > RANGE) continue;
					if (!stands(player, next, start, true) || !passes(player, at, next, rise, true)) continue;
					seen.add(next);
					open.add(next);
				}
			}
		}
		return best == null ? null : Vec3.atBottomCenterOf(best);
	}

	/** 這一格站得住：起點、(玩家導航)手開得了的關著的門，或包圍盒放得下而且腳下有東西踩。 */
	private boolean stands(Entity mob, BlockPos cell, BlockPos start, boolean playerNav) {
		if (cell.equals(start) || playerNav && closedDoor(cell)) return true;
		if (!fits(mob, Vec3.atBottomCenterOf(cell))) return false;
		return !c.blocks.clientBlock(cell.below()).getCollisionShape(c.level, cell.below()).isEmpty();
	}

	/**
	 * 從 {@code from} 換到相鄰、高 {@code rise} 格的 {@code to}：上台階要 from 頭上有空間，往下跳要 to 上方一路空著，
	 * 橫著過去的那一段包圍盒掃過的地方也不能卡到方塊(門板、柵欄這類只佔格子一邊的方塊，兩端都放得下也過不去)。
	 * 玩家導航的關著、手開得了的門不算擋。
	 */
	private boolean passes(Entity mob, BlockPos from, BlockPos to, int rise, boolean playerNav) {
		if (rise > 0 && !fits(mob, Vec3.atBottomCenterOf(from.above(rise)))) return false;
		for (int k = 1; k <= -rise; k++) {
			if (!fits(mob, Vec3.atBottomCenterOf(to.above(k)))) return false;
		}
		BlockPos a = rise > 0 ? from.above(rise) : from, b = rise > 0 ? to : to.above(-rise);
		for (BlockPos cell : blocking(box(mob, Vec3.atBottomCenterOf(a)).minmax(box(mob, Vec3.atBottomCenterOf(b))))) {
			if (!(playerNav && closedDoor(cell)) && (digs == null || !digs.test(cell))) return false;
		}
		return true;
	}
}
