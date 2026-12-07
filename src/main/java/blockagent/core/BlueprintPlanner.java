package blockagent.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 藍圖斜屋頂、懸挑邊角與高處鷹架的純邏輯規劃(docs/SPEC.md §4)：
 * 控制何時由 Baritone 切回逐格精準擺放、哪一格先放、哪裡能站或搭鷹架柱，以及由上往下拆鷹架的順序與保留條件。
 * 不依賴 Minecraft 類別，方便單元測試(DEV_RULES §4)。
 */
public final class BlueprintPlanner {
	private BlueprintPlanner() {
	}

	/** 尋路方無進展幾 tick 後改交給精準逐格擺放，避免在高處屋簷或邊角停在 0/N 等到滿 20 秒(R88)。 */
	public static final int BARITONE_HANDOFF_TICKS = 80;
	/** 轉向與潛行鍵等待 3 client tick，讓 ServerPlayer 收到對齊後的偏航/俯仰與 shift 狀態再右鍵(與 PlaceTask 一致)。 */
	public static final int TURN_WAIT_TICKS = 3;
	/** 逐格精準放置送出後等待伺服器確認的上限 tick。 */
	public static final int CONFIRM_WAIT_TICKS = 25;
	/** 若伺服器確認的方塊狀態仍不合設計(R87)，最多拆掉重放幾次。 */
	public static final int MAX_MISPLACE_RETRIES = 2;
	/** 同一格尋路/擺放失敗最多重試幾輪後標記 blocked。 */
	public static final int MAX_CELL_ATTEMPTS = 3;
	/** 前往站位或鷹架柱頂端無進展上限 tick(2.5 秒)。 */
	public static final int STAND_PATH_STALL_TICKS = 50;
	/** 拆鷹架單一目標走不到時的等待上限(3 秒)後切換下一格。 */
	public static final int CLEAN_STALL_TICKS = 60;
	/** 拆鷹架期間無任何方塊消失的逾時上限(30 秒)。 */
	public static final int CLEAN_IDLE_TIMEOUT_TICKS = 30 * 20;
	/** 拆鷹架總時長安全上限(120 秒，足夠生存模式手挖多根高處泥土/圓石鷹架)。 */
	public static final int CLEAN_MAX_TICKS = 120 * 20;
	/** 站位與鷹架柱搜尋的水平半徑(對應 MC 26.3 生存互動距離 BLOCK_INTERACTION_RANGE=4.5)。 */
	public static final int MAX_STAND_SEARCH_RADIUS = 4;
	/** 找鷹架柱落腳地面時最多往下掃幾格。 */
	public static final int MAX_PILLAR_SCAN_DOWN = 12;
	/** 26.3 玩家站立眼睛高度(Avatar.STANDING_DIMENSIONS)。 */
	public static final double EYE_HEIGHT_STANDING = 1.62;
	/** 26.3 玩家潛行眼睛高度。 */
	public static final double EYE_HEIGHT_SNEAKING = 1.27;
	/** 26.3 生存模式預設互動距離(Attributes.BLOCK_INTERACTION_RANGE)。 */
	public static final double DEFAULT_BLOCK_REACH = 4.5;
	/** 挑遠距站位或柱頂時預留的安全邊界，避免站在格內邊緣超出距離。 */
	public static final double REACH_MARGIN = 0.25;

	public record Coord(int x, int y, int z) {
		public Coord above() {
			return new Coord(x, y + 1, z);
		}

		public Coord below() {
			return new Coord(x, y - 1, z);
		}

		public double distSq(Coord other) {
			double dx = x - other.x;
			double dy = y - other.y;
			double dz = z - other.z;
			return dx * dx + dy * dy + dz * dz;
		}
	}

	/** 尚未完成的藍圖目標格狀態摘要。 */
	public record TargetCandidate(Coord pos, boolean exactOrientation, boolean hasSupport, boolean hasMaterial, boolean reachableNow) {
	}

	/** 鷹架柱頂端落腳格與需要往上墊幾格。 */
	public record ScaffoldGoal(Coord topFoot, int pillarHeight) {
	}

	/** 查詢方塊是否可作為臨時鷹架柱落腳與通道。 */
	public interface PillarWorld {
		/** 這格是不是藍圖目標、門、預留空位或禁墊區(絕不能放鷹架進去)。 */
		boolean isForbiddenOrTarget(int x, int y, int z);

		/** 這格能不能由我們放進臨時墊腳方塊(無不可清障礙且規則允許)。 */
		boolean canPlaceScaffoldInto(int x, int y, int z);

		/** 這格站在上面時身體/頭部能不能通過(非實心且非液體)。 */
		boolean isHeadroomClear(int x, int y, int z);

		/** 這格上方能否安全起始往上疊柱(完整頂面且非液體/下層半磚等易卡失敗方塊)。 */
		boolean isSturdyBase(int x, int y, int z);
	}

	/**
	 * 26.3 {@code Player.isWithinBlockInteractionRange} 判定(javap 驗證)：
	 * 站在 {@code (standX, standY, standZ)} 中心、眼高 {@code eyeHeight} 時，
	 * 眼睛到目標格 {@code [tx..tx+1, ty..ty+1, tz..tz+1]} AABB 的距離小於 {@code maxRange}。
	 */
	public static boolean withinReach(int standX, int standY, int standZ,
									  int targetX, int targetY, int targetZ,
									  double eyeHeight, double maxRange) {
		double ex = standX + 0.5;
		double ey = standY + eyeHeight;
		double ez = standZ + 0.5;
		double dx = axisDistToUnitBox(ex, targetX);
		double dy = axisDistToUnitBox(ey, targetY);
		double dz = axisDistToUnitBox(ez, targetZ);
		return dx * dx + dy * dy + dz * dz < maxRange * maxRange;
	}

	private static double axisDistToUnitBox(double p, int boxMin) {
		if (p < boxMin) return boxMin - p;
		if (p > boxMin + 1.0) return p - (boxMin + 1.0);
		return 0.0;
	}

	/** 站在 {@code stand} 格時，身體兩格(腳與頭)是否重疊目標格 {@code target}。 */
	public static boolean overlapsStandingBody(int standX, int standY, int standZ,
											   int targetX, int targetY, int targetZ) {
		return standX == targetX && standZ == targetZ && (targetY == standY || targetY == standY + 1);
	}

	/** 尚未完成的「需精準朝向/半磚/門扇等指定屬性」目標中最低的 Y 層；沒有時回傳 {@link Integer#MAX_VALUE}。 */
	public static int exactCeilingY(Collection<TargetCandidate> unbuilt) {
		int min = Integer.MAX_VALUE;
		for (TargetCandidate c : unbuilt) {
			if (c.exactOrientation() && c.pos().y() < min) min = c.pos().y();
		}
		return min;
	}

	/** 最低待蓋純方塊 Y 是否仍在所有指定屬性層與 Baritone 停滯門檻之下。 */
	public static boolean shouldUseBaritone(int minPlainY, int minExactY, int baritoneCutoffY) {
		return minPlainY < minExactY && minPlainY < baritoneCutoffY;
	}

	/** Baritone 超過 {@link #BARITONE_HANDOFF_TICKS} 無進展或提早停擺時交給精準擺放。 */
	public static boolean shouldHandoffToDirect(long ticksSinceProgress, boolean baritoneActive, int idleTicks) {
		return ticksSinceProgress >= BARITONE_HANDOFF_TICKS
			|| (!baritoneActive && idleTicks >= BARITONE_HANDOFF_TICKS / 2);
	}

	/**
	 * 依支撐拓撲(由下往上、先挑有鄰格可貼靠者，同層先掃目前伸手可及者再看距離與先純方塊後精準屬性)挑下一格。
	 * 沒有任何有材料且有支撐的候選時回傳 {@code null}。
	 */
	public static TargetCandidate pickNextCell(Collection<TargetCandidate> candidates, Coord playerFeet, Set<Coord> blocked) {
		List<TargetCandidate> ready = new ArrayList<>();
		int minSupportedY = Integer.MAX_VALUE;
		for (TargetCandidate c : candidates) {
			if (!c.hasSupport() || !c.hasMaterial() || blocked.contains(c.pos())) continue;
			ready.add(c);
			if (c.pos().y() < minSupportedY) minSupportedY = c.pos().y();
		}
		if (ready.isEmpty()) return null;
		int layerY = minSupportedY;
		TargetCandidate best = null;
		for (TargetCandidate c : ready) {
			if (c.pos().y() != layerY) continue;
			if (best == null || compareInLayer(c, best, playerFeet) < 0) best = c;
		}
		return best;
	}

	private static int compareInLayer(TargetCandidate a, TargetCandidate b, Coord playerFeet) {
		if (a.reachableNow() != b.reachableNow()) return a.reachableNow() ? -1 : 1;
		int distCmp = Double.compare(a.pos().distSq(playerFeet), b.pos().distSq(playerFeet));
		if (distCmp != 0) return distCmp;
		if (a.exactOrientation() != b.exactOrientation()) return a.exactOrientation() ? 1 : -1;
		int xCmp = Integer.compare(a.pos().x(), b.pos().x());
		if (xCmp != 0) return xCmp;
		return Integer.compare(a.pos().z(), b.pos().z());
	}

	/**
	 * 從現成可站位置挑出不會擋住目標格、又能同時搆到 {@code target} 與貼靠格 {@code against} 的落腳點，
	 * 先選同層或略低於目標、高度差小且離玩家近者。
	 */
	public static List<Coord> rankStandSpots(Collection<Coord> standableCandidates, Coord target, Coord against,
											   Coord playerFeet, double eyeHeight, double reach) {
		double safeReach = Math.max(1.0, reach - REACH_MARGIN);
		List<Coord> valid = new ArrayList<>();
		for (Coord q : standableCandidates) {
			if (overlapsStandingBody(q.x(), q.y(), q.z(), target.x(), target.y(), target.z())) continue;
			if (!withinReach(q.x(), q.y(), q.z(), target.x(), target.y(), target.z(), eyeHeight, safeReach)) continue;
			if (!withinReach(q.x(), q.y(), q.z(), against.x(), against.y(), against.z(), eyeHeight, safeReach)) continue;
			valid.add(q);
		}
		valid.sort(Comparator
			.<Coord>comparingInt(q -> q.y() <= target.y() ? 0 : 1)
			.thenComparingInt(q -> Math.abs(q.y() - target.y()))
			.thenComparingDouble(q -> q.distSq(playerFeet))
			.thenComparingInt(Coord::y)
			.thenComparingInt(Coord::x)
			.thenComparingInt(Coord::z));
		return valid;
	}

	/**
	 * 當現有地面/屋頂都搆不到高處屋簷或尖頂時，找出離目標最近且能合法往上疊出的乾淨鷹架柱。
	 * 若現有地面或既有鷹架上方只需再墊更少格數，優先重複利用該柱以減少殘留。
	 */
	public static List<ScaffoldGoal> rankScaffoldColumns(Coord target, Coord against, Coord playerFeet,
														   PillarWorld world, double eyeHeight, double reach) {
		double safeReach = Math.max(1.0, reach - REACH_MARGIN);
		List<ScaffoldGoal> out = new ArrayList<>();
		int minTopY = target.y() - MAX_STAND_SEARCH_RADIUS;
		int maxTopY = target.y();
		for (int dx = -MAX_STAND_SEARCH_RADIUS; dx <= MAX_STAND_SEARCH_RADIUS; dx++) {
			for (int dz = -MAX_STAND_SEARCH_RADIUS; dz <= MAX_STAND_SEARCH_RADIUS; dz++) {
				int sx = target.x() + dx;
				int sz = target.z() + dz;
				int baseFootY = findBaseFootY(sx, target.y(), sz, world);
				if (baseFootY == Integer.MIN_VALUE) continue;
				for (int topFootY = Math.max(baseFootY + 1, minTopY); topFootY <= maxTopY; topFootY++) {
					if (overlapsStandingBody(sx, topFootY, sz, target.x(), target.y(), target.z())) continue;
					if (!withinReach(sx, topFootY, sz, target.x(), target.y(), target.z(), eyeHeight, safeReach)) continue;
					if (!withinReach(sx, topFootY, sz, against.x(), against.y(), against.z(), eyeHeight, safeReach)) continue;
					if (!world.isHeadroomClear(sx, topFootY, sz) || !world.isHeadroomClear(sx, topFootY + 1, sz)) continue;
					if (world.isForbiddenOrTarget(sx, topFootY, sz) || !isColumnClear(sx, sz, baseFootY, topFootY - 1, world)) continue;
					out.add(new ScaffoldGoal(new Coord(sx, topFootY, sz), topFootY - baseFootY));
					break; // 同一根柱子挑最低能搆到的頂端即可，再高只會多墊多拆
				}
			}
		}
		out.sort(Comparator
			.comparingInt(ScaffoldGoal::pillarHeight)
			.thenComparingDouble(g -> g.topFoot().distSq(playerFeet))
			.thenComparingInt(g -> g.topFoot().y())
			.thenComparingInt(g -> g.topFoot().x())
			.thenComparingInt(g -> g.topFoot().z()));
		return out;
	}

	private static int findBaseFootY(int x, int startY, int z, PillarWorld world) {
		for (int y = startY; y >= startY - MAX_PILLAR_SCAN_DOWN; y--) {
			if (world.isHeadroomClear(x, y, z) && world.isSturdyBase(x, y - 1, z)) {
				return y;
			}
		}
		return Integer.MIN_VALUE;
	}

	private static boolean isColumnClear(int x, int z, int fromY, int toY, PillarWorld world) {
		for (int y = fromY; y <= toY; y++) {
			if (world.isForbiddenOrTarget(x, y, z) || !world.canPlaceScaffoldInto(x, y, z)) return false;
		}
		return true;
	}

	/**
	 * 拆鷹架整理清單時：若該格還在等待伺服器放置確認({@code isPendingSelf})必須先保留，
	 * 避免剛墊完就觸發失敗或收尾時提早把尚未同步的鷹架移出清理集合(R88)。
	 */
	public static boolean shouldRetainScaffold(boolean isAir, boolean isOwned, boolean canBreak, boolean isPendingSelf) {
		if (isPendingSelf) return true;
		return !isAir && isOwned && canBreak;
	}

	/**
	 * 決定下一格要拆的鷹架：先從「現在伸手搆得到、且正上方已無自家鷹架」的最高處開始拆；
	 * 若目前沒有搆得到的，優先走向還未放棄過的最高處(由上往下，免得先拆下面把上面的困在半空)。
	 */
	public static Coord pickNextCleanupTarget(Collection<Coord> scaffolds, Coord playerFeet,
											  Predicate<Coord> isReachable, Set<Coord> skipped) {
		if (scaffolds.isEmpty()) return null;
		Set<Coord> set = scaffolds instanceof Set<Coord> s ? s : new HashSet<>(scaffolds);
		Coord bestReachable = null;
		for (Coord s : set) {
			if (!isReachable.test(s)) continue;
			boolean hasUpper = set.contains(s.above());
			if (bestReachable == null) {
				bestReachable = s;
				continue;
			}
			boolean bestHasUpper = set.contains(bestReachable.above());
			if (hasUpper != bestHasUpper) {
				if (!hasUpper) bestReachable = s;
				continue;
			}
			if (s.y() != bestReachable.y()) {
				if (s.y() > bestReachable.y()) bestReachable = s;
				continue;
			}
			if (s.distSq(playerFeet) < bestReachable.distSq(playerFeet)) bestReachable = s;
		}
		if (bestReachable != null) return bestReachable;

		Coord bestUnseen = null;
		Coord bestAny = null;
		for (Coord s : set) {
			if (bestAny == null || compareTopThenNear(s, bestAny, playerFeet) < 0) bestAny = s;
			if (!skipped.contains(s) && (bestUnseen == null || compareTopThenNear(s, bestUnseen, playerFeet) < 0)) {
				bestUnseen = s;
			}
		}
		return bestUnseen != null ? bestUnseen : bestAny;
	}

	private static int compareTopThenNear(Coord a, Coord b, Coord playerFeet) {
		int yCmp = Integer.compare(b.y(), a.y());
		if (yCmp != 0) return yCmp;
		int dCmp = Double.compare(a.distSq(playerFeet), b.distSq(playerFeet));
		if (dCmp != 0) return dCmp;
		int xCmp = Integer.compare(a.x(), b.x());
		return xCmp != 0 ? xCmp : Integer.compare(a.z(), b.z());
	}
}
