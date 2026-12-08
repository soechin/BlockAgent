package blockagent.core.world;

import blockagent.core.world.BlueprintPlanner.Coord;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 局部採礦與砍整棵樹的純邏輯規劃(docs/REVIEW.md R91、R93)：
 * <ul>
 *   <li>把連在一起的原木(26 鄰接，含對角樹枝與 2×2 粗樹幹)歸成同一棵樹，整棵砍完再換下一棵；</li>
 *   <li>單棵樹內由下往上砍(先砍當前可達的最低層，再墊高清除高處殘幹)，避免留下浮空樹幹；</li>
 *   <li>計算掉落物下方是否卡在天然樹葉上，以及無純地面可撿點時應優先打掉的支撐樹葉。</li>
 * </ul>
 * 不依賴 Minecraft 類別，方便單元測試(DEV_RULES §4)。
 */
public final class MinePlanner {
	/** 單棵樹 26 鄰接連通群集的最大掃描上限(巨型叢林/黑橡木不超過此數，避免極端連山樹海卡幀)。 */
	public static final int MAX_TREE_CLUSTER_SIZE = 512;
	/** 掉落物判斷正下方支撐方塊時的垂直下移偏置(物品實體碰撞箱底面約在方塊頂面上方 0.0–0.05 格)。 */
	public static final double DROP_SUPPORT_Y_EPS = 0.1;

	private MinePlanner() {
	}

	/** 目標座標是否在起點半徑球體內(純邏輯，供單元測試直接驗證)。 */
	public static boolean withinRadius(int ox, int oy, int oz, int x, int y, int z, int radius) {
		long dx = (long) x - ox;
		long dy = (long) y - oy;
		long dz = (long) z - oz;
		return dx * dx + dy * dy + dz * dz <= (long) radius * radius;
	}

	/**
	 * 從 {@code seed} 出發做 26 鄰接(含三維斜對角，涵蓋橡木/相思木斜枝與黑橡木 2×2 樹幹)BFS，
	 * 取出屬於同一棵樹的原木座標集合。
	 */
	public static Set<Coord> extractConnectedCluster(Coord seed, Set<Coord> candidates, int maxSize) {
		if (seed == null || !candidates.contains(seed) || maxSize <= 0) return Set.of();
		Set<Coord> visited = new LinkedHashSet<>();
		Deque<Coord> queue = new ArrayDeque<>();
		visited.add(seed);
		queue.add(seed);
		while (!queue.isEmpty() && visited.size() < maxSize) {
			Coord cur = queue.poll();
			for (int dy = -1; dy <= 1; dy++) {
				for (int dx = -1; dx <= 1; dx++) {
					for (int dz = -1; dz <= 1; dz++) {
						if (dx == 0 && dy == 0 && dz == 0) continue;
						Coord next = new Coord(cur.x() + dx, cur.y() + dy, cur.z() + dz);
						if (!visited.contains(next) && candidates.contains(next)) {
							visited.add(next);
							queue.add(next);
							if (visited.size() >= maxSize) return visited;
						}
					}
				}
			}
		}
		return visited;
	}

	/**
	 * 從所有候選原木中切出所有 26 鄰接連通群集，挑選離玩家最近的那一棵(同距離優先最低層)，
	 * 回傳該棵樹的完整原木群集，確保整棵砍完才轉向下一棵。
	 */
	public static Set<Coord> selectTreeCluster(Collection<Coord> allLogs, Coord playerFeet) {
		if (allLogs.isEmpty()) return Set.of();
		Set<Coord> pool = allLogs instanceof Set<Coord> s ? new LinkedHashSet<>(s) : new LinkedHashSet<>(allLogs);
		Set<Coord> seen = new HashSet<>();
		Set<Coord> bestCluster = Set.of();
		double bestDistSq = Double.POSITIVE_INFINITY;
		int bestMinY = Integer.MAX_VALUE;

		for (Coord seed : pool) {
			if (!seen.add(seed)) continue;
			Set<Coord> cluster = extractConnectedCluster(seed, pool, MAX_TREE_CLUSTER_SIZE);
			seen.addAll(cluster);
			int minY = Integer.MAX_VALUE;
			double clusterClosestSq = Double.POSITIVE_INFINITY;
			for (Coord c : cluster) {
				if (c.y() < minY) minY = c.y();
				double dSq = c.distSq(playerFeet);
				if (dSq < clusterClosestSq) clusterClosestSq = dSq;
			}
			if (clusterClosestSq < bestDistSq
				|| (Double.compare(clusterClosestSq, bestDistSq) == 0 && minY < bestMinY)) {
				bestDistSq = clusterClosestSq;
				bestMinY = minY;
				bestCluster = cluster;
			}
		}
		return bestCluster;
	}

	/**
	 * 決定同一棵樹內下一個要砍的原木：
	 * 1) 先看「現在伸手就搆得到」的原木，挑最底層(最低 Y，其次最近)，避免先把低處全砍光導致沒砍完前上面懸空或白繞路；
	 * 2) 都搆不到時，一樣選剩餘最低層(最低 Y，其次最近)去走過去或搭鷹架上去。
	 */
	public static Coord pickNextTreeLog(Collection<Coord> cluster, Coord playerFeet, Predicate<Coord> reachableNow) {
		if (cluster.isEmpty()) return null;
		Coord bestReachable = null;
		Coord bestOverall = null;
		for (Coord c : cluster) {
			if (bestOverall == null || compareBottomThenNear(c, bestOverall, playerFeet) < 0) {
				bestOverall = c;
			}
			if (reachableNow.test(c) && (bestReachable == null || compareBottomThenNear(c, bestReachable, playerFeet) < 0)) {
				bestReachable = c;
			}
		}
		return bestReachable != null ? bestReachable : bestOverall;
	}

	private static int compareBottomThenNear(Coord a, Coord b, Coord playerFeet) {
		int yCmp = Integer.compare(a.y(), b.y());
		if (yCmp != 0) return yCmp;
		int dCmp = Double.compare(a.distSq(playerFeet), b.distSq(playerFeet));
		if (dCmp != 0) return dCmp;
		int xCmp = Integer.compare(a.x(), b.x());
		return xCmp != 0 ? xCmp : Integer.compare(a.z(), b.z());
	}

	/** 計算掉落物正下方正在撐住它的方塊格座標(物理底面往下 {@link #DROP_SUPPORT_Y_EPS})。 */
	public static Coord dropSupportPos(double ix, double iy, double iz) {
		return new Coord((int) Math.floor(ix), (int) Math.floor(iy - DROP_SUPPORT_Y_EPS), (int) Math.floor(iz));
	}

	/**
	 * 判斷一個未被撿起的掉落物是否應先打掉它所停靠/卡住的天然樹葉方塊，讓物品掉到地面再撿：
	 * 只要正下方或同格本身是可拆的天然樹葉，且四周沒有任何「非樹葉地面可站點」能直接撿起，就應打破該樹葉(R91)。
	 */
	public static boolean shouldBreakLeafForDrop(boolean leafCanBeBroken, boolean hasNonLeafPickupSpot) {
		return leafCanBeBroken && !hasNonLeafPickupSpot;
	}

	/** 將目標集合照離玩家最近排序(局部非樹類方塊如礦脈用)。 */
	public static List<Coord> sortNearest(Collection<Coord> targets, Coord playerFeet) {
		List<Coord> out = new ArrayList<>(targets);
		out.sort(Comparator
			.comparingDouble((Coord c) -> c.distSq(playerFeet))
			.thenComparingInt(Coord::y)
			.thenComparingInt(Coord::x)
			.thenComparingInt(Coord::z));
		return out;
	}
}
