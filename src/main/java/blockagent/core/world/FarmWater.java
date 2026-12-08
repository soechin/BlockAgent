package blockagent.core.world;


import blockagent.core.Plan;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * till_and_plant 的灌溉：哪些耕地被水保濕，缺水的田要在哪幾格放水源。水源放在田裡同一層
 * (挖掉那格土再倒水)，那格就不種。和 Minecraft 無關，座標只用整數。
 */
public final class FarmWater {
	/** 耕地保濕的水平範圍：javap 26.3 {@code FarmlandBlock.isNearWater} 掃 {@code pos.offset(-4, 0, -4)} 到 {@code pos.offset(4, 1, 4)}。 */
	public static final int REACH = 4;
	/** 同上：垂直方向從耕地那層到上面一層。 */
	public static final int ABOVE = 1;
	/** 一格水源保濕的正方形邊長(幾何推導)。 */
	static final int SPAN = 2 * REACH + 1;
	/** 一格水佔掉一格田，至少要多保濕 2 格才划算；只保濕 1 格等於拿一格乾田換一格濕田(幾何推導)。 */
	public static final int MIN_GAIN = 2;

	private static final Comparator<XZ> ORDER = Comparator.comparingInt(XZ::x).thenComparingInt(XZ::z);

	/** 田裡的一欄。 */
	public record XZ(int x, int z) {}

	/** 放水的格子(照放的先後)與放完仍乾的格子(不含放水的格子)。 */
	public record Plan(List<XZ> water, Set<XZ> dry) {}

	private FarmWater() {
	}

	/** 相對耕地 (dx, dy, dz) 的水能不能保濕它。 */
	public static boolean hydrates(int dx, int dy, int dz) {
		return Math.abs(dx) <= REACH && Math.abs(dz) <= REACH && dy >= 0 && dy <= ABOVE;
	}

	/** 水平距離是否在保濕範圍內(垂直範圍由呼叫端先篩)。 */
	public static boolean covers(XZ water, XZ cell) {
		return hydrates(cell.x() - water.x(), 0, cell.z() - water.z());
	}

	/** {@code cells} 裡被 {@code water}(已篩過垂直範圍的水欄)保濕的格子。 */
	public static Set<XZ> wet(Collection<XZ> cells, Collection<XZ> water) {
		Set<XZ> waterSet = water instanceof Set<XZ> s ? s : new HashSet<>(water);
		Set<XZ> wet = new HashSet<>();
		for (XZ c : cells) {
			if (anyWithin(c, waterSet)) wet.add(c);
		}
		return wet;
	}

	private static boolean anyWithin(XZ c, Set<XZ> set) {
		for (int dx = -REACH; dx <= REACH; dx++) {
			for (int dz = -REACH; dz <= REACH; dz++) {
				if (set.contains(new XZ(c.x() + dx, c.z() + dz))) return true;
			}
		}
		return false;
	}

	/**
	 * 排放水的格子：先把乾田的外框切成 9x9 的塊，每塊挑最能保濕的候選格(同分取最靠近塊中央)；
	 * 剩下零星的乾田再從它周圍的候選格補。保濕不到 {@link #MIN_GAIN} 格的不放，最多放 {@code limit} 格。
	 *
	 * @param dry        需要保濕的格子
	 * @param candidates 可以放水的格子(放了水那格就不種)
	 */
	public static Plan plan(Set<XZ> dry, Set<XZ> candidates, int limit) {
		Set<XZ> remaining = new HashSet<>(dry);
		Set<XZ> open = new HashSet<>(candidates);
		List<XZ> water = new ArrayList<>();
		if (remaining.isEmpty() || limit <= 0) return new Plan(water, remaining);
		int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		for (XZ c : remaining) {
			minX = Math.min(minX, c.x());
			minZ = Math.min(minZ, c.z());
			maxX = Math.max(maxX, c.x());
			maxZ = Math.max(maxZ, c.z());
		}
		// 保濕格數只會越放越少：一次不到門檻的候選格之後也不會到，不用再算
		Set<XZ> useless = new HashSet<>();
		for (int tx = minX; tx <= maxX && water.size() < limit; tx += SPAN) {
			int hx = Math.min(tx + SPAN - 1, maxX);
			for (int tz = minZ; tz <= maxZ && water.size() < limit; tz += SPAN) {
				int hz = Math.min(tz + SPAN - 1, maxZ);
				List<XZ> inTile = new ArrayList<>();
				for (XZ c : open) {
					if (c.x() >= tx && c.x() <= hx && c.z() >= tz && c.z() <= hz) inTile.add(c);
				}
				XZ best = best(inTile, (tx + hx) / 2.0, (tz + hz) / 2.0, remaining, useless);
				if (best != null) place(best, remaining, open, water);
			}
		}
		List<XZ> left = new ArrayList<>(remaining);
		left.sort(ORDER);
		for (XZ d : left) {
			if (water.size() >= limit) break;
			if (!remaining.contains(d)) continue;
			List<XZ> near = new ArrayList<>();
			for (int dx = -REACH; dx <= REACH; dx++) {
				for (int dz = -REACH; dz <= REACH; dz++) {
					XZ c = new XZ(d.x() + dx, d.z() + dz);
					if (open.contains(c)) near.add(c);
				}
			}
			XZ best = best(near, d.x(), d.z(), remaining, useless);
			if (best != null) place(best, remaining, open, water);
		}
		return new Plan(water, remaining);
	}

	/** 保濕最多乾田的候選格；同分取離 (cx, cz) 最近，再取座標小的。都不到門檻回 null。 */
	private static XZ best(List<XZ> options, double cx, double cz, Set<XZ> remaining, Set<XZ> useless) {
		options.sort(ORDER);
		XZ best = null;
		int bestGain = MIN_GAIN - 1;
		double bestDist = Double.MAX_VALUE;
		for (XZ c : options) {
			if (useless.contains(c)) continue;
			int gain = gain(c, remaining);
			if (gain < MIN_GAIN) {
				useless.add(c);
				continue;
			}
			double dist = (c.x() - cx) * (c.x() - cx) + (c.z() - cz) * (c.z() - cz);
			if (gain > bestGain || gain == bestGain && dist < bestDist) {
				best = c;
				bestGain = gain;
				bestDist = dist;
			}
		}
		return best;
	}

	/** 在 c 放水能多保濕幾格乾田(c 本身變成水，不算)。 */
	static int gain(XZ c, Set<XZ> remaining) {
		int n = 0;
		for (int dx = -REACH; dx <= REACH; dx++) {
			for (int dz = -REACH; dz <= REACH; dz++) {
				if ((dx != 0 || dz != 0) && remaining.contains(new XZ(c.x() + dx, c.z() + dz))) n++;
			}
		}
		return n;
	}

	private static void place(XZ c, Set<XZ> remaining, Set<XZ> open, List<XZ> water) {
		water.add(c);
		open.remove(c);
		remaining.remove(c);
		remaining.removeIf(d -> covers(c, d));
	}
}
