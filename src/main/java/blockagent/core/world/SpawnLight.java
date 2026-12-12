package blockagent.core.world;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

/**
 * 區域光照掃描與補光(light_area)的純邏輯：照原版 26.3 生怪亮度條件把一格分成「白天也會生怪」「只有夜晚(或雷雨)會生怪」
 * 「不會因亮度生怪」，並估算光源能照到的範圍、挑下一盞光源放哪裡。不依賴 Minecraft 類別，座標只用整數。
 */
public final class SpawnLight {
	/** 光照最大值；{@code monster_spawn_block_light_limit} 等於它時原版不看方塊光(javap 26.3 {@code Monster.isDarkEnoughToSpawn} 的 {@code bipush 15}/{@code if_icmpge})。 */
	public static final int MAX_LIGHT = 15;
	/**
	 * 最暗時天空光扣掉的量：{@code Level.updateSkyBrightness} 取 {@code skyDarken = 15 - SKY_LIGHT_LEVEL}；
	 * 26.3 {@code timeline/day.json} 夜晚 {@code sky_light_level} 乘 0.26666668(15 → 4)，{@code WeatherAttributes} 下雨/打雷也往 4.0 混，
	 * 所以最暗是 15 - 4 = 11。打雷時原版另用固定 10(比 11 亮)，同樣歸在「夜晚」那類。
	 */
	public static final int NIGHT_SKY_DARKEN = 11;
	/** 白天(天空光未減)：26.3 {@code day.json} 白天 {@code sky_light_level} 乘 1.0，{@code skyDarken} 為 0。 */
	public static final int DAY_SKY_DARKEN = 0;
	/** 每盞光源最多從幾個候選點裡挑：只看離玩家最近的這些，設計取捨，限制 client thread 每次評分的成本(挑點每放一盞才做一次)；代價是可能漏掉遠處較佳的位置，評分花多久沒有量過。 */
	public static final int MAX_CANDIDATES = 256;

	/** 這一格會不會因為亮度生怪。 */
	public enum Exposure {
		/** 夠亮，不會生怪。 */
		NONE,
		/** 只在夜晚或雷雨時夠暗。 */
		NIGHT,
		/** 白天也夠暗(室內、洞穴、地底)。 */
		ALWAYS
	}

	/**
	 * 維度的生怪亮度規則(原版 {@code DimensionType}，26.3 資料包 {@code dimension_type/*.json})：
	 * {@code blockLightLimit} 為 {@code monster_spawn_block_light_limit}(主世界與終界 0、地獄 15)，
	 * {@code maxSpawnLight} 為 {@code monster_spawn_light_level} 的上限(主世界 uniform 0–7 取 7、地獄 7、終界 15)。
	 */
	public record Rules(int blockLightLimit, int maxSpawnLight) {
	}

	public record Spot(int x, int y, int z) {
		public int distance(Spot o) {
			return Math.abs(x - o.x) + Math.abs(y - o.y) + Math.abs(z - o.z);
		}
	}

	private SpawnLight() {
	}

	/**
	 * 照 {@code Monster.isDarkEnoughToSpawn} 判斷：方塊光超過 {@code blockLightLimit} 就不會生；否則看原始亮度
	 * {@code max(天空光 - skyDarken, 方塊光)} 能不能小於等於亮度抽樣的上限。天空光那道 {@code > random(32)} 只降低機率，不擋死。
	 */
	public static Exposure exposure(int blockLight, int skyLight, Rules rules) {
		if (rules.blockLightLimit() < MAX_LIGHT && blockLight > rules.blockLightLimit()) return Exposure.NONE;
		if (raw(skyLight, blockLight, DAY_SKY_DARKEN) <= rules.maxSpawnLight()) return Exposure.ALWAYS;
		if (raw(skyLight, blockLight, NIGHT_SKY_DARKEN) <= rules.maxSpawnLight()) return Exposure.NIGHT;
		return Exposure.NONE;
	}

	/** 原版 {@code LevelLightEngine.getRawBrightness}：天空光扣掉減光後和方塊光取大者。 */
	static int raw(int skyLight, int blockLight, int skyDarken) {
		return Math.max(skyLight - skyDarken, blockLight);
	}

	/** 不論天空多暗都不會生怪所需的最低方塊光；回傳大於 {@link #MAX_LIGHT} 表示光靠方塊光擋不住。 */
	public static int neededBlockLight(Rules rules) {
		return rules.blockLightLimit() < MAX_LIGHT ? rules.blockLightLimit() + 1 : rules.maxSpawnLight() + 1;
	}

	/**
	 * 亮度 {@code emission} 的光源在不被擋住時能讓幾格(曼哈頓距離)內都夠亮：方塊光每走一格減 1，
	 * 所以距離 d 的亮度是 {@code emission - d}，要至少 {@link #neededBlockLight}。照不亮任何格(連光源那格都不夠)回 -1。
	 */
	public static int reach(int emission, Rules rules) {
		int r = emission - neededBlockLight(rules);
		return r < 0 ? -1 : r;
	}

	/**
	 * 從 {@code candidates} 挑下一盞光源的位置：能照到最多 {@code dark} 格的優先，一樣多時挑離 {@code from} 最近的。
	 * 覆蓋數假設光不被牆擋住；實際照到多少由呼叫端放下後重新掃描決定。沒有候選回 -1。
	 */
	public static int pick(List<Spot> dark, List<Spot> candidates, int reach, Spot from) {
		if (reach < 0) return pick(candidates, from, _ -> 0);
		SpotIndex index = new SpotIndex(dark, reach);
		return pick(candidates, from, index::countCovered);
	}

	private static int pick(List<Spot> candidates, Spot from, ToIntFunction<Spot> coverage) {
		int best = -1, bestCover = -1, bestDist = Integer.MAX_VALUE;
		for (int i = 0; i < candidates.size(); i++) {
			Spot c = candidates.get(i);
			int cover = coverage.applyAsInt(c);
			int dist = c.distance(from);
			if (cover > bestCover || cover == bestCover && dist < bestDist) {
				best = i;
				bestCover = cover;
				bestDist = dist;
			}
		}
		return best;
	}

	/**
	 * 估計要幾盞光源才能照亮全部 {@code dark}(光源只能放在 {@code lightable} 上)：重複 {@link #pick} 並扣掉照得到的格。
	 * 和任務一樣只從還暗著的可放點挑，光被牆擋住時實際會多一些；可放點都照亮後剩下的暗格不再算。
	 */
	public static int estimate(List<Spot> dark, List<Spot> lightable, int reach, Spot from) {
		if (reach < 0 || dark.isEmpty() || lightable.isEmpty()) return 0;
		SpotIndex left = new SpotIndex(dark, reach);
		var open = new LinkedHashSet<>(nearest(lightable, from, lightable.size()));
		SpotIndex openIndex = new SpotIndex(open, reach);
		int lights = 0;
		while (left.remaining > 0 && !open.isEmpty()) {
			List<Spot> candidates = open.stream().limit(MAX_CANDIDATES).toList();
			Spot c = candidates.get(pick(candidates, from, left::countCovered));
			left.removeCovered(c, _ -> {});
			openIndex.removeCovered(c, open::remove);
			lights++;
		}
		return lights;
	}

	/** 以光源有效距離 + 1 分桶，只需掃描光照範圍接觸到的桶，再以曼哈頓距離精確篩選。 */
	private static final class SpotIndex {
		private final Map<Spot, List<Spot>> buckets = new HashMap<>();
		private final int reach;
		private final int width;
		private int remaining;

		SpotIndex(Iterable<Spot> spots, int reach) {
			this.reach = reach;
			width = reach + 1;
			for (Spot spot : spots) {
				Spot bucket = new Spot(bucket(spot.x()), bucket(spot.y()), bucket(spot.z()));
				buckets.computeIfAbsent(bucket, _ -> new ArrayList<>()).add(spot);
				remaining++;
			}
		}

		int countCovered(Spot center) {
			return visitCovered(center, null);
		}

		void removeCovered(Spot center, Consumer<Spot> onRemove) {
			remaining -= visitCovered(center, onRemove);
		}

		private int bucket(int coordinate) {
			return Math.floorDiv(coordinate, width);
		}

		private int visitCovered(Spot center, Consumer<Spot> onRemove) {
			int covered = 0;
			int xMax = bucket(center.x() + reach), yMax = bucket(center.y() + reach), zMax = bucket(center.z() + reach);
			for (int x = bucket(center.x() - reach); x <= xMax; x++) {
				for (int y = bucket(center.y() - reach); y <= yMax; y++) {
					for (int z = bucket(center.z() - reach); z <= zMax; z++) {
						Spot key = new Spot(x, y, z);
						List<Spot> points = buckets.get(key);
						if (points == null) continue;
						if (onRemove == null) {
							for (Spot point : points) if (center.distance(point) <= reach) covered++;
							continue;
						}
						int before = points.size();
						points.removeIf(point -> {
							if (center.distance(point) > reach) return false;
							onRemove.accept(point);
							return true;
						});
						covered += before - points.size();
						if (points.isEmpty()) buckets.remove(key);
					}
				}
			}
			return covered;
		}
	}

	/** 離 {@code from} 最近的前 {@code max} 個(距離相同照原順序)。 */
	public static List<Spot> nearest(List<Spot> spots, Spot from, int max) {
		return spots.stream().sorted(Comparator.comparingInt(s -> s.distance(from))).limit(max).toList();
	}
}
