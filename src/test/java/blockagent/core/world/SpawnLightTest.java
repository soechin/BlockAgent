package blockagent.core.world;

import blockagent.core.world.SpawnLight.Exposure;
import blockagent.core.world.SpawnLight.Rules;
import blockagent.core.world.SpawnLight.Spot;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SpawnLightTest {
	/** 26.3 dimension_type：主世界 block_light_limit=0、light_level uniform 0–7；地獄 15、7；終界 0、15。 */
	private static final Rules OVERWORLD = new Rules(0, 7);
	private static final Rules NETHER = new Rules(SpawnLight.MAX_LIGHT, 7);
	private static final Rules END = new Rules(0, SpawnLight.MAX_LIGHT);
	/** 原版火把亮度(TorchBlock 方塊狀態 getLightEmission)。 */
	private static final int TORCH = 14;

	@Test
	void overworldAnyBlockLightStopsSpawns() {
		assertEquals(Exposure.NONE, SpawnLight.exposure(1, 0, OVERWORLD));
		assertEquals(Exposure.NONE, SpawnLight.exposure(1, 15, OVERWORLD));
		assertEquals(Exposure.ALWAYS, SpawnLight.exposure(0, 0, OVERWORLD));
	}

	@Test
	void overworldSkyLightDecidesDayOrNight() {
		// 白天天空光 = 原始亮度：7 以下白天也會生，8 以上只剩夜晚(15 - 11 = 4 <= 7)
		assertEquals(Exposure.ALWAYS, SpawnLight.exposure(0, 7, OVERWORLD));
		assertEquals(Exposure.NIGHT, SpawnLight.exposure(0, 8, OVERWORLD));
		assertEquals(Exposure.NIGHT, SpawnLight.exposure(0, 15, OVERWORLD));
	}

	@Test
	void netherIgnoresBlockLimitAndUsesRawBrightness() {
		assertEquals(Exposure.ALWAYS, SpawnLight.exposure(7, 0, NETHER));
		assertEquals(Exposure.NONE, SpawnLight.exposure(8, 0, NETHER));
	}

	@Test
	void endSpawnsInFullSkyLightButNotNextToLight() {
		assertEquals(Exposure.ALWAYS, SpawnLight.exposure(0, 15, END));
		assertEquals(Exposure.NONE, SpawnLight.exposure(1, 15, END));
	}

	@Test
	void reachFollowsNeededBlockLight() {
		assertEquals(1, SpawnLight.neededBlockLight(OVERWORLD));
		assertEquals(8, SpawnLight.neededBlockLight(NETHER));
		// 火把 14：距離 13 那格亮度 1 仍夠；地獄要 8，只到距離 6
		assertEquals(13, SpawnLight.reach(TORCH, OVERWORLD));
		assertEquals(6, SpawnLight.reach(TORCH, NETHER));
		assertEquals(-1, SpawnLight.reach(7, NETHER));
	}

	@Test
	void pickPrefersMostCoverageThenNearest() {
		List<Spot> dark = List.of(new Spot(0, 0, 0), new Spot(1, 0, 0), new Spot(2, 0, 0), new Spot(10, 0, 0));
		// 距離 1 內：(1,0,0) 蓋 3 格，最多
		assertEquals(1, SpawnLight.pick(dark, dark, 1, new Spot(10, 0, 0)));
		// 一樣多時挑離起點近的
		List<Spot> pair = List.of(new Spot(0, 0, 0), new Spot(5, 0, 0));
		assertEquals(1, SpawnLight.pick(pair, pair, 1, new Spot(6, 0, 0)));
		assertEquals(-1, SpawnLight.pick(dark, List.of(), 1, new Spot(0, 0, 0)));
	}

	@Test
	void estimateCoversAFloorWithFewLights() {
		List<Spot> room = new ArrayList<>();
		for (int x = 0; x < 10; x++) {
			for (int z = 0; z < 10; z++) room.add(new Spot(x, 64, z));
		}
		// 10x10 中心到角落曼哈頓 10：一盞火把(13)就夠
		assertEquals(1, SpawnLight.estimate(room, room, 13, new Spot(0, 64, 0)));
		List<Spot> strip = new ArrayList<>();
		for (int x = 0; x < 30; x++) strip.add(new Spot(x, 64, 0));
		// 30 格長走廊：第一盞放在 x=13 蓋到 0–26，剩下 27–29 再一盞
		assertEquals(2, SpawnLight.estimate(strip, strip, 13, new Spot(0, 64, 0)));
	}

	@Test
	void estimateSkipsSpotsNoLightCanReach() {
		// 只有 (0,0,0) 能放，離它 20 格的暗處照不到：只算一盞
		List<Spot> dark = List.of(new Spot(0, 0, 0), new Spot(20, 0, 0));
		assertEquals(1, SpawnLight.estimate(dark, List.of(new Spot(0, 0, 0)), 13, new Spot(0, 0, 0)));
		assertEquals(0, SpawnLight.estimate(dark, dark, -1, new Spot(0, 0, 0)));
		assertEquals(0, SpawnLight.estimate(dark, List.of(), 13, new Spot(0, 0, 0)));
	}

	@Test
	void indexedEstimateMatchesGreedyAcrossLayersAndNegativeCoordinates() {
		// 多層、不規則的暗格跨過座標 0 與候選上限，覆蓋距離取自地獄的普通火把。
		int reach = SpawnLight.reach(TORCH, NETHER);
		Spot from = new Spot(-2, 0, 1);
		List<Spot> dark = new ArrayList<>();
		List<Spot> open = new ArrayList<>();
		for (int x = -10; x <= 10; x++) {
			for (int z = -10; z <= 10; z++) {
				for (int y : new int[]{-4, 0, 4}) {
					Spot spot = new Spot(x, y, z);
					dark.add(spot);
					if ((x + y + z) % 3 != 0) open.add(spot);
				}
			}
		}
		List<Spot> remaining = new ArrayList<>(dark);
		List<Spot> candidates = new ArrayList<>(open);
		int expected = 0;
		while (!remaining.isEmpty() && !candidates.isEmpty()) {
			List<Spot> nearest = SpawnLight.nearest(candidates, from, SpawnLight.MAX_CANDIDATES);
			Spot best = nearest.stream().max(java.util.Comparator.comparingLong(
				c -> remaining.stream().filter(d -> c.distance(d) <= reach).count())).orElseThrow();
			remaining.removeIf(d -> best.distance(d) <= reach);
			candidates.removeIf(c -> best.distance(c) <= reach);
			expected++;
		}
		assertEquals(expected, SpawnLight.estimate(dark, open, reach, from));
	}

	@Test
	void nearestKeepsClosestFirst() {
		List<Spot> spots = List.of(new Spot(5, 0, 0), new Spot(1, 0, 0), new Spot(3, 0, 0));
		assertEquals(List.of(new Spot(1, 0, 0), new Spot(3, 0, 0)), SpawnLight.nearest(spots, new Spot(0, 0, 0), 2));
	}
}
