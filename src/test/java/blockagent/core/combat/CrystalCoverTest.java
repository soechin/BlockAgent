package blockagent.core.combat;


import blockagent.core.Survival;
import blockagent.core.world.Hazards;
import blockagent.core.combat.CrystalCover.Cell;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 近戰打終界水晶的站位與擋塊(CrystalCover)，以及原版柱頂的露出比例。 */
class CrystalCoverTest {
	/** 玩家碰撞箱寬 0.6、高 1.8(26.3 EntityType.PLAYER)。 */
	private static final double PLAYER_WIDTH = 0.6, PLAYER_HEIGHT = 1.8;
	/** 全套鑽石：護甲 20、韌性 8。 */
	private static final int DIAMOND_ARMOR = 20;
	private static final double DIAMOND_TOUGHNESS = 8;
	/** 原版 AABB.clip 的邊界誤差。 */
	private static final double EPS = 1e-7;

	// ---- 原版柱頂的露出比例 ----

	/**
	 * 原版終界柱頂(26.3 javap EndSpikeFeature.placeSpike)：柱子中心 (0,0) 往下是黑曜石(頂面 y=0)，中心那格 y=0 是基岩，
	 * 水晶站在基岩上，爆炸中心 (0.5, 1, 0.5)。
	 */
	private static Set<List<Integer>> pillarTop() {
		Set<List<Integer>> solid = new HashSet<>();
		for (int x = -3; x <= 3; x++) {
			for (int z = -3; z <= 3; z++) solid.add(List.of(x, -1, z));
		}
		solid.add(List.of(0, 0, 0));
		return solid;
	}

	/** 線段在 (0,1) 之間穿進某一格的某一面就算擋住(照 26.3 javap AABB.clip/clipPoint：邊界放寬 1e-7)。 */
	private static Hazards.LineClear cells(Set<List<Integer>> solid) {
		return (ax, ay, az, bx, by, bz) -> {
			for (List<Integer> c : solid) {
				if (hits(ax, ay, az, bx, by, bz, c.get(0), c.get(1), c.get(2))) return false;
			}
			return true;
		};
	}

	private static boolean hits(double ax, double ay, double az, double bx, double by, double bz, int x, int y, int z) {
		double[] a = {ax, ay, az}, d = {bx - ax, by - ay, bz - az}, min = {x, y, z};
		for (int axis = 0; axis < 3; axis++) {
			if (Math.abs(d[axis]) <= EPS) continue;
			double face = d[axis] > 0 ? min[axis] : min[axis] + 1;
			double t = (face - a[axis]) / d[axis];
			if (t <= 0 || t >= 1) continue;
			boolean inside = true;
			for (int o = 0; o < 3; o++) {
				if (o == axis) continue;
				double v = a[o] + d[o] * t;
				if (v <= min[o] - EPS || v >= min[o] + 1 + EPS) inside = false;
			}
			if (inside) return true;
		}
		return false;
	}

	private static DragonPolicy.Box playerAt(Cell feet) {
		double half = PLAYER_WIDTH / 2;
		return new DragonPolicy.Box(feet.x() + 0.5 - half, feet.y(), feet.z() + 0.5 - half,
			feet.x() + 0.5 + half, feet.y() + PLAYER_HEIGHT, feet.z() + 0.5 + half);
	}

	private static double exposure(Set<List<Integer>> solid, Cell feet) {
		return Hazards.seenPercent(0.5, 1, 0.5, playerAt(feet), cells(solid));
	}

	@Test
	void pillarTopBedrockHidesTheLowerRows() {
		// 腳比水晶底部低 1 格：碰撞箱 5 排取樣點裡，比基岩頂面低的 3 排被基岩擋住，剩上面 2 排
		assertEquals(0.4, exposure(pillarTop(), new Cell(3, 0, 0)), 1e-9);
		assertEquals(0.4, exposure(pillarTop(), new Cell(2, 0, 0)), 1e-9);
		// 平地上(沒有柱子和基岩)全部看得到
		assertEquals(1.0, exposure(new HashSet<>(), new Cell(3, 0, 0)), 1e-9);
	}

	@Test
	void oneBlockAtHeadHeightCoversTheRest() {
		Set<List<Integer>> solid = pillarTop();
		solid.add(List.of(2, 1, 0));
		assertEquals(0.0, exposure(solid, new Cell(3, 0, 0)), 1e-9);
	}

	@Test
	void damageOnPillarTopInDiamondArmor() {
		// 腳在 (3,0,0)：離爆炸中心 √10 格，露出 0.4；普通難度、全套鑽石
		double raw = Hazards.explosionDamage(Hazards.CRYSTAL_POWER, Math.sqrt(10), 0.4);
		assertEquals(17.0, raw, 0.1);
		double taken = Survival.taken(CombatPolicy.Difficulty.NORMAL, new Survival.Hit(raw, 0), DIAMOND_ARMOR, DIAMOND_TOUGHNESS,
			Survival.Protection.NONE, Survival.DamageKind.EXPLOSION);
		assertEquals(6.3, taken, 0.1);
		// 身體全部露出、離 3 格：鑽石甲也擋不住
		double open = Survival.taken(CombatPolicy.Difficulty.NORMAL, new Survival.Hit(Hazards.explosionDamage(Hazards.CRYSTAL_POWER, 3, 1), 0),
			DIAMOND_ARMOR, DIAMOND_TOUGHNESS, Survival.Protection.NONE, Survival.DamageKind.EXPLOSION);
		assertTrue(open > 20, "全露出應超過 20 血，實際=" + open);
	}

	@Test
	void explosionKnockbackDistance() {
		assertEquals(0.75 * 0.4 * 3.5, Hazards.explosionKnockbackDistance(Hazards.CRYSTAL_POWER, 3, 0.4, 0), 1e-9);
		assertEquals(0, Hazards.explosionKnockbackDistance(Hazards.CRYSTAL_POWER, 3, 0, 0), 1e-9);
		assertEquals(0, Hazards.explosionKnockbackDistance(Hazards.CRYSTAL_POWER, 3, 1, 1), 1e-9);
		assertEquals(0, Hazards.explosionKnockbackDistance(Hazards.CRYSTAL_POWER, 12.01, 1, 0), 1e-9);
	}

	// ---- 擋塊候選 ----

	@Test
	void coverCellsLieBetweenStanceAndCrystal() {
		List<Cell> straight = CrystalCover.coverCells(new Cell(3, 0, 0), 0, 0);
		assertEquals(List.of(new Cell(1, 0, 0), new Cell(2, 0, 0), new Cell(1, 1, 0), new Cell(2, 1, 0)), straight);
		List<Cell> diagonal = CrystalCover.coverCells(new Cell(2, 5, 2), 0, 0);
		// 3×3 矩形去掉站位和水晶兩直行，兩層
		assertEquals(14, diagonal.size());
		assertFalse(diagonal.contains(new Cell(2, 5, 2)));
		assertFalse(diagonal.contains(new Cell(0, 6, 0)));
		assertTrue(diagonal.contains(new Cell(1, 6, 1)));
	}

	@Test
	void pointToBoxMeasuresToTheNearestFace() {
		var crystal = new DragonPolicy.Box(-0.5, 1, -0.5, 1.5, 3, 1.5);
		assertEquals(0, CrystalCover.pointToBox(0.5, 2, 0.5, crystal), 1e-9);
		assertEquals(2.0, CrystalCover.pointToBox(3.5, 1.62, 0.5, crystal), 1e-9);
		assertEquals(Math.sqrt(2 * 2 + 2 * 2), CrystalCover.pointToBox(3.5, 1.62, 3.5, crystal), 1e-9);
	}

	// ---- 挑站位 ----

	/** 測試用 Probe：taken 照表、pushed 的站位會被推下去、unusable 的組合搆不到或放不上。 */
	private static CrystalCover.Probe probe(java.util.function.BiFunction<Cell, Cell, Double> taken, Set<Cell> pushed,
		BiPredicate<Cell, Cell> unusable, List<String> calls) {
		return new CrystalCover.Probe() {
			public boolean usable(Cell stance, Cell cover) {
				return !unusable.test(stance, cover);
			}

			public Hazards.Blast blast(Cell stance, Cell cover) {
				calls.add(stance + "|" + cover);
				return new Hazards.Blast(taken.apply(stance, cover), pushed.contains(stance));
			}
		};
	}

	private static final Cell HERE = new Cell(3, 0, 0), NEAR = new Cell(2, 0, 0), FAR = new Cell(0, 0, 4);

	@Test
	void prefersNoBlockWhenAlreadySafe() {
		var pick = CrystalCover.pick(List.of(HERE), HERE, 0, 0, true, 20, 6,
			probe((s, c) -> c == null ? 6.0 : 6.0, Set.of(), (s, c) -> false, new ArrayList<>()));
		assertNotNull(pick.best());
		assertNull(pick.best().cover(), "不放方塊一樣安全時不放");
	}

	@Test
	void placesTheBlockThatKeepsHealthAboveTheStopLine() {
		Cell cover = new Cell(2, 1, 0);
		var pick = CrystalCover.pick(List.of(HERE), HERE, 0, 0, true, 20, 9,
			probe((s, c) -> cover.equals(c) ? 1.0 : 15.0, Set.of(), (s, c) -> false, new ArrayList<>()));
		assertEquals(cover, pick.best().cover());
		assertEquals(1.0, pick.best().taken(), 1e-9);
	}

	@Test
	void refusesWithoutBlocksWhenOnlyABlockWouldHelp() {
		List<String> calls = new ArrayList<>();
		var pick = CrystalCover.pick(List.of(HERE), HERE, 0, 0, false, 20, 9,
			probe((s, c) -> c != null ? 1.0 : 15.0, Set.of(), (s, c) -> false, calls));
		assertNull(pick.best());
		assertEquals(15.0, pick.leastTaken().taken(), 1e-9);
		assertEquals(List.of(HERE + "|null"), calls, "沒有方塊時不算擋塊");
	}

	@Test
	void skipsSpotsWhereTheBlastPushesYouOff() {
		var pick = CrystalCover.pick(List.of(HERE, NEAR), HERE, 0, 0, false, 20, 6,
			probe((s, c) -> 6.0, Set.of(HERE), (s, c) -> false, new ArrayList<>()));
		assertEquals(NEAR, pick.best().stance(), "柱邊會被推下去，往內站一格");
	}

	@Test
	void walksFurtherOnlyWhenItSavesEnoughHealth() {
		// 遠處少扣 1 點：走 √17 格的分數(約 2.1)不划算
		var stay = CrystalCover.pick(List.of(FAR, HERE), HERE, 0, 0, false, 20, 6,
			probe((s, c) -> s.equals(FAR) ? 5.0 : 6.0, Set.of(), (s, c) -> false, new ArrayList<>()));
		assertEquals(HERE, stay.best().stance());
		// 少扣 4 點就值得走
		var go = CrystalCover.pick(List.of(FAR, HERE), HERE, 0, 0, false, 20, 6,
			probe((s, c) -> s.equals(FAR) ? 2.0 : 6.0, Set.of(), (s, c) -> false, new ArrayList<>()));
		assertEquals(FAR, go.best().stance());
	}

	@Test
	void stopsSearchingOnceWalkingAloneCostsMore() {
		List<String> calls = new ArrayList<>();
		CrystalCover.pick(List.of(new Cell(3, 0, 40), HERE), HERE, 0, 0, false, 20, 6,
			probe((s, c) -> 0.5, Set.of(), (s, c) -> false, calls));
		assertEquals(List.of(HERE + "|null"), calls, "光走路分數就超過時不再算遠處的站位");
	}

	@Test
	void reportsNothingWhenNoSpotCanReachOrSee() {
		var pick = CrystalCover.pick(List.of(HERE, NEAR), HERE, 0, 0, true, 20, 6,
			probe((s, c) -> 0.0, Set.of(), (s, c) -> true, new ArrayList<>()));
		assertNull(pick.best());
		assertNull(pick.leastTaken());
	}

	@Test
	void stopLineBoundary() {
		assertTrue(CrystalCover.survives(20, 6, 13.9));
		assertFalse(CrystalCover.survives(20, 6, 14));
		assertFalse(CrystalCover.safe(20, 6, new Hazards.Blast(1, true)));
		assertTrue(CrystalCover.safe(20, 6, new Hazards.Blast(1, false)));
	}
}
