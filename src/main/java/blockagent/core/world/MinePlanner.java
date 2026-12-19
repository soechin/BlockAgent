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
 * 局部採礦與砍整棵樹的純邏輯規劃：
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
	/** 單一礦脈 26 鄰接連通群集的最大掃描上限(設計取捨：涵蓋大型地下礦脈而不致在整片岩層無止境擴張)。 */
	public static final int MAX_VEIN_CLUSTER_SIZE = 64;
	/**
	 * 每挖掉一格目標方塊最多順手擴孔幾格普通方塊(包含腳高與頭高兩層)。
	 * 設計取捨：每格目標配額 2 格足以打通相近礦群間的 1–2 格夾牆與突出石柱、連成開闊洞穴，又避免把整片礦區挖成過大的空洞。
	 */
	public static final int MAX_WIDEN_PER_TARGET = 2;
	/** 擴孔檢查在玩家水平幾格內挑選伸手可及的夾牆或窄道側壁(設計取捨：略小於玩家觸及距離 4.5 格)。 */
	public static final int CAVITY_WIDEN_RADIUS = 3;
	/** 掉落物判斷正下方支撐方塊時的垂直下移偏置(物品實體碰撞箱底面約在方塊頂面上方 0.0–0.05 格)。 */
	public static final double DROP_SUPPORT_Y_EPS = 0.1;

	private static final int[][] CARDINALS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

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
	 * 只要正下方或同格本身是可拆的天然樹葉，且四周沒有任何「非樹葉地面可站點」能直接撿起，就應打破該樹葉。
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

	/**
	 * 從非樹類目標集合中切出 26 鄰接礦脈群集：優先挑「已有格子緊貼現有開放空間({@code exposedToOpen})」的最近群集，
	 * 其次挑離玩家最近的群集(同距離優先最低層)，確保從既有空間向外擴大、清完一群再進下一群。
	 */
	public static Set<Coord> selectVeinCluster(Collection<Coord> allTargets, Coord playerFeet,
											   Predicate<Coord> exposedToOpen) {
		if (allTargets.isEmpty()) return Set.of();
		Set<Coord> pool = allTargets instanceof Set<Coord> s ? new LinkedHashSet<>(s) : new LinkedHashSet<>(allTargets);
		Set<Coord> seen = new HashSet<>();
		Set<Coord> bestCluster = Set.of();
		boolean bestExposed = false;
		double bestDistSq = Double.POSITIVE_INFINITY;
		int bestMinY = Integer.MAX_VALUE;

		for (Coord seed : pool) {
			if (!seen.add(seed)) continue;
			Set<Coord> cluster = extractConnectedCluster(seed, pool, MAX_VEIN_CLUSTER_SIZE);
			seen.addAll(cluster);
			boolean exposed = false;
			double closestSq = Double.POSITIVE_INFINITY;
			int minY = Integer.MAX_VALUE;
			for (Coord c : cluster) {
				if (!exposed && exposedToOpen.test(c)) exposed = true;
				if (c.y() < minY) minY = c.y();
				double dSq = c.distSq(playerFeet);
				if (dSq < closestSq) closestSq = dSq;
			}
			boolean better = bestCluster.isEmpty()
				|| (exposed && !bestExposed)
				|| (exposed == bestExposed && (closestSq < bestDistSq
				|| (Double.compare(closestSq, bestDistSq) == 0 && minY < bestMinY)));
			if (better) {
				bestExposed = exposed;
				bestDistSq = closestSq;
				bestMinY = minY;
				bestCluster = cluster;
			}
		}
		return bestCluster;
	}

	/**
	 * 在同一礦脈群集內決定下一個目標：
	 * 1) 先挑現在伸手安全可挖的；同組內優先挑緊貼既有開放空間的邊緣格，再挑最近格；
	 * 2) 若目前群集沒有伸手可挖的格子，同樣優先選貼近開放空間的最近格去靠近。
	 */
	public static Coord pickNextVeinTarget(Collection<Coord> cluster, Coord playerFeet,
											 Predicate<Coord> reachableNow, Predicate<Coord> exposedToOpen) {
		if (cluster.isEmpty()) return null;
		Coord bestReachable = null;
		boolean bestReachExp = false;
		Coord bestOverall = null;
		boolean bestAllExp = false;
		for (Coord c : cluster) {
			boolean exp = exposedToOpen.test(c);
			if (bestOverall == null || compareExposedThenNear(c, exp, bestOverall, bestAllExp, playerFeet) < 0) {
				bestOverall = c;
				bestAllExp = exp;
			}
			if (reachableNow.test(c)
				&& (bestReachable == null || compareExposedThenNear(c, exp, bestReachable, bestReachExp, playerFeet) < 0)) {
				bestReachable = c;
				bestReachExp = exp;
			}
		}
		return bestReachable != null ? bestReachable : bestOverall;
	}

	private static int compareExposedThenNear(Coord a, boolean aExp, Coord b, boolean bExp, Coord playerFeet) {
		if (aExp != bExp) return aExp ? -1 : 1;
		int dCmp = Double.compare(a.distSq(playerFeet), b.distSq(playerFeet));
		if (dCmp != 0) return dCmp;
		int yCmp = Integer.compare(a.y(), b.y());
		if (yCmp != 0) return yCmp;
		int xCmp = Integer.compare(a.x(), b.x());
		return xCmp != 0 ? xCmp : Integer.compare(a.z(), b.z());
	}

	/**
	 * 在地下採集空間裡挑選下一格要順手擴孔的普通方塊(回 null 表示不需擴孔)。
	 * 只在水平包圍盒 {@code [minX..maxX, minZ..maxZ]} 內、玩家周圍 {@link #CAVITY_WIDEN_RADIUS} 格、
	 * 高度 {@code playerFeet.y()} 與 {@code playerFeet.y() + 1} 內挑選：
	 * <ul>
	 *   <li>優先序 1(夾牆與凸出石柱)：同高四水平鄰格中「相對兩側都是空氣」或「至少三面都是空氣」；</li>
	 *   <li>優先序 2(窄道擴寬)：緊貼已知通道與目標(或入口起點)連線範圍、至少兩面是空氣且非外牆角落的方塊，
	 *       使相近礦脈之間形成開闊連通洞穴而非 1 格曲折通道。</li>
	 * </ul>
	 */
	public static Coord pickCavityWidenCell(Coord playerFeet, Coord target, Coord origin,
											Predicate<Coord> isAir, Predicate<Coord> isWidenable,
											int minX, int maxX, int minZ, int maxZ) {
		int px = playerFeet.x();
		int py = playerFeet.y();
		int pz = playerFeet.z();
		int x0 = Math.max(minX, px - CAVITY_WIDEN_RADIUS);
		int x1 = Math.min(maxX, px + CAVITY_WIDEN_RADIUS);
		int z0 = Math.max(minZ, pz - CAVITY_WIDEN_RADIUS);
		int z1 = Math.min(maxZ, pz + CAVITY_WIDEN_RADIUS);
		Coord best = null;
		int bestScore = Integer.MAX_VALUE;
		double bestDist = Double.POSITIVE_INFINITY;

		for (int x = x0; x <= x1; x++) {
			for (int z = z0; z <= z1; z++) {
				int dx = x - px;
				int dz = z - pz;
				if (dx == 0 && dz == 0) continue;
				if (dx * dx + dz * dz > CAVITY_WIDEN_RADIUS * CAVITY_WIDEN_RADIUS) continue;
				for (int dy = 1; dy >= 0; dy--) {
					int y = py + dy;
					Coord c = new Coord(x, y, z);
					if (isAir.test(c) || !isWidenable.test(c)) continue;
					// 必須確認腳高與頭高其中至少一層值得清開(優先把已開一半的成對清平，避免留單層矮檻)
					Coord mate = new Coord(x, dy == 1 ? py : py + 1, z);
					boolean mateAir = isAir.test(mate);
					int airSides = countCardinalAir(x, y, z, isAir);
					boolean oppositeAir = (isAir.test(new Coord(x + 1, y, z)) && isAir.test(new Coord(x - 1, y, z)))
						|| (isAir.test(new Coord(x, y, z + 1)) && isAir.test(new Coord(x, y, z - 1)));
					int tier;
					if (airSides >= 3 || oppositeAir) {
						tier = 0;
					} else if (mateAir && airSides >= 1) {
						tier = 1;
					} else if (airSides >= 2 && nearCorridor(x, z, origin, playerFeet, target)) {
						tier = 2;
					} else {
						continue;
					}
					double dist = c.distSq(playerFeet);
					int score = tier * 10 + (mateAir ? 0 : 2) + (1 - dy);
					if (score < bestScore || (score == bestScore && dist < bestDist)) {
						bestScore = score;
						bestDist = dist;
						best = c;
					}
				}
			}
		}
		return best;
	}

	private static int countCardinalAir(int x, int y, int z, Predicate<Coord> isAir) {
		int count = 0;
		for (int[] d : CARDINALS) {
			if (isAir.test(new Coord(x + d[0], y, z + d[1]))) count++;
		}
		return count;
	}

	/** 此水平格是否落在入口/玩家到目標的擴孔帶附近(水平 Chebyshev 距離 ≤ 2，控制額外挖掘範圍)。 */
	private static boolean nearCorridor(int x, int z, Coord origin, Coord playerFeet, Coord target) {
		if (target == null) return false;
		if (distToSegmentSq(x, z, playerFeet.x(), playerFeet.z(), target.x(), target.z()) <= 4.0) return true;
		return origin != null && distToSegmentSq(x, z, origin.x(), origin.z(), target.x(), target.z()) <= 4.0;
	}

	private static double distToSegmentSq(double px, double pz, double ax, double az, double bx, double bz) {
		double abx = bx - ax;
		double abz = bz - az;
		double lenSq = abx * abx + abz * abz;
		if (lenSq < 1e-6) {
			double dx = px - ax;
			double dz = pz - az;
			return dx * dx + dz * dz;
		}
		double t = Math.max(0.0, Math.min(1.0, ((px - ax) * abx + (pz - az) * abz) / lenSq));
		double cx = ax + t * abx;
		double cz = az + t * abz;
		double dx = px - cx;
		double dz = pz - cz;
		return dx * dx + dz * dz;
	}
}
