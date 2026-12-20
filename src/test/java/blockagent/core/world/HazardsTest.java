package blockagent.core.world;


import blockagent.core.combat.Fighter;
import blockagent.core.Survival;
import blockagent.core.combat.DragonPolicy;
import blockagent.core.combat.DragonPolicy.Cloud;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 地形與危險(docs/SPEC.md §7.1)。 */
class HazardsTest {
	// ---- 4.1 這格能不能站 ----

	/** 測試用地形：列出的格子有碰撞或有液體，其他是空氣；x ≥ 100 的區塊沒載入。 */
	private static Hazards.Terrain terrain(Set<List<Integer>> solid, Set<List<Integer>> fluid) {
		return new Hazards.Terrain() {
			public boolean loaded(int x, int y, int z) {
				return x < 100;
			}

			public boolean solid(int x, int y, int z) {
				return solid.contains(List.of(x, y, z));
			}

			public boolean fluid(int x, int y, int z) {
				return fluid.contains(List.of(x, y, z));
			}

			/** 測試用的液體都當成水。 */
			public boolean water(int x, int y, int z) {
				return fluid.contains(List.of(x, y, z));
			}
		};
	}

	@Test
	void standable() {
		Set<List<Integer>> solid = new HashSet<>(Set.of(List.of(0, 63, 0), List.of(100, 63, 0)));
		Set<List<Integer>> fluid = new HashSet<>();
		assertTrue(Hazards.standable(terrain(solid, fluid), 0, 64, 0));
		// 腳下沒東西
		assertFalse(Hazards.standable(terrain(solid, fluid), 1, 64, 0));
		// 區塊沒載入
		assertFalse(Hazards.standable(terrain(solid, fluid), 100, 64, 0));
		// 頭那格有碰撞
		solid.add(List.of(0, 65, 0));
		assertFalse(Hazards.standable(terrain(solid, fluid), 0, 64, 0));
		solid.remove(List.of(0, 65, 0));
		// 頭那格有液體(例如水從上面流下來)
		fluid.add(List.of(0, 65, 0));
		assertFalse(Hazards.standable(terrain(solid, fluid), 0, 64, 0));
		fluid.clear();
		// 腳那格有液體
		fluid.add(List.of(0, 64, 0));
		assertFalse(Hazards.standable(terrain(solid, fluid), 0, 64, 0));
		fluid.clear();
		// 腳那格有碰撞
		solid.add(List.of(0, 64, 0));
		assertFalse(Hazards.standable(terrain(solid, fluid), 0, 64, 0));
	}

	@Test
	void waterSurface() {
		Set<List<Integer>> solid = new HashSet<>();
		Set<List<Integer>> fluid = new HashSet<>(Set.of(List.of(0, 62, 0), List.of(0, 63, 0), List.of(100, 63, 0)));
		assertTrue(Hazards.waterSurface(terrain(solid, fluid), 0, 63, 0), "最上層的水");
		assertFalse(Hazards.waterSurface(terrain(solid, fluid), 0, 62, 0), "頭那格還是水");
		assertFalse(Hazards.waterSurface(terrain(solid, fluid), 0, 64, 0), "腳那格是空氣");
		assertFalse(Hazards.waterSurface(terrain(solid, fluid), 100, 63, 0), "區塊沒載入");
		// 頭那格有碰撞(例如睡蓮以外的方塊蓋住水面)
		solid.add(List.of(0, 64, 0));
		assertFalse(Hazards.waterSurface(terrain(solid, fluid), 0, 63, 0));
		solid.clear();
		// 腳那格有碰撞的含水方塊
		solid.add(List.of(0, 63, 0));
		assertFalse(Hazards.waterSurface(terrain(solid, fluid), 0, 63, 0));
	}

	/** 淺水踩得到底、頭在水面上；深水踩不到底或頭在水裡；站位是乾地或淺水。 */
	@Test
	void shallowAndDeepWater() {
		Set<List<Integer>> solid = new HashSet<>(Set.of(List.of(0, 62, 0), List.of(1, 61, 0), List.of(2, 62, 0)));
		Set<List<Integer>> fluid = new HashSet<>(Set.of(List.of(0, 63, 0), List.of(1, 62, 0), List.of(1, 63, 0)));
		Hazards.Terrain t = terrain(solid, fluid);
		assertTrue(Hazards.shallowWater(t, 0, 63, 0), "一格深、底下是實心");
		assertFalse(Hazards.deepWater(t, 0, 63, 0));
		assertTrue(Hazards.foothold(t, 0, 63, 0));
		assertFalse(Hazards.shallowWater(t, 1, 63, 0), "兩格深：最上層的水底下還是水");
		assertTrue(Hazards.deepWater(t, 1, 63, 0));
		assertTrue(Hazards.deepWater(t, 1, 62, 0), "沉在水底、頭也在水裡");
		assertFalse(Hazards.foothold(t, 1, 63, 0));
		assertTrue(Hazards.foothold(t, 2, 63, 0), "站得住的乾地");
		assertFalse(Hazards.deepWater(t, 2, 63, 0), "空氣不是水");
		assertFalse(Hazards.deepWater(t, 100, 63, 0), "區塊沒載入");
	}

	// ---- 龍息雲 ----

	@Test
	void breathDistances() {
		// 剛落地的龍火球雲：中心 (0,64,0)、半徑 3
		List<Cloud> clouds = List.of(new Cloud(0, 64, 0, 3));
		// 2.9 格：在雲裡
		assertTrue(Hazards.breathTouches(2.9, 64, 0, clouds));
		// 3.0 格(剛好在邊上)：沒碰到，但還不算離開
		assertFalse(Hazards.breathTouches(3.0, 64, 0, clouds));
		assertFalse(Hazards.breathClear(3.0, 64, 0, clouds));
		// 3.9 格：離邊 0.9，不算離開
		assertFalse(Hazards.breathClear(3.9, 64, 0, clouds));
		// 4.0 格：離邊 1，算離開；但不能當落腳點
		assertTrue(Hazards.breathClear(4.0, 64, 0, clouds));
		assertFalse(Hazards.breathFoothold(4.0, 64, 0, clouds));
		// 4.4 格不行，4.5 格可以當落腳點
		assertFalse(Hazards.breathFoothold(4.4, 64, 0, clouds));
		assertTrue(Hazards.breathFoothold(4.5, 64, 0, clouds));
		// 斜的也一樣用水平距離：(3, 3) 離中心 4.24，離邊 1.24
		assertEquals(Math.hypot(3, 3) - 3, Hazards.breathEdge(3, 64, 3, clouds), 1e-9);
		assertTrue(Hazards.breathClear(3, 64, 3, clouds));
		assertFalse(Hazards.breathFoothold(3, 64, 3, clouds));
	}

	@Test
	void breathCloudGrows() {
		// 站在 4.0 格(離邊 1)算離開；約 4 秒後雲半徑 3 → 3.5(每秒約 +0.13)，離邊只剩 0.5，不再算離開；
		// 約 7.5 秒後半徑到 4，又碰到了。所以離開後不能停在原地。
		assertTrue(Hazards.breathClear(4.0, 64, 0, List.of(new Cloud(0, 64, 0, 3))));
		assertFalse(Hazards.breathClear(4.0, 64, 0, List.of(new Cloud(0, 64, 0, 3.5))));
		assertFalse(Hazards.breathTouches(4.0, 64, 0, List.of(new Cloud(0, 64, 0, 3.99))));
		assertTrue(Hazards.breathTouches(4.0, 64, 0, List.of(new Cloud(0, 64, 0, 4.01))));
	}

	@Test
	void breathHeight() {
		// 雲高 0.5 格：腳在 64.49 碰得到、64.5 碰不到；頭(腳 + 1.8)在 62.21 碰得到、62.19 碰不到
		List<Cloud> clouds = List.of(new Cloud(0, 64, 0, 3));
		assertTrue(Hazards.breathTouches(0, 64.49, 0, clouds));
		assertFalse(Hazards.breathTouches(0, 64.5, 0, clouds));
		assertEquals(Double.POSITIVE_INFINITY, Hazards.breathEdge(0, 64.5, 0, clouds));
		assertTrue(Hazards.breathTouches(0, 62.21, 0, clouds));
		assertFalse(Hazards.breathTouches(0, 62.19, 0, clouds));
		// 沒有雲
		assertTrue(Hazards.breathFoothold(0, 64, 0, List.of()));
	}

	@Test
	void nearestOfSeveralClouds() {
		List<Cloud> clouds = List.of(new Cloud(0, 64, 0, 3), new Cloud(10, 64, 0, 5));
		// x = 4.2：離第一朵邊 1.2，離第二朵邊 0.8 → 取 0.8
		assertEquals(0.8, Hazards.breathEdge(4.2, 64, 0, clouds), 1e-9);
		assertFalse(Hazards.breathClear(4.2, 64, 0, clouds));
	}

	// ---- 預測噴火、龍頭、翅膀 ----

	@Test
	void predictedFlame() {
		// 停著的龍：身體 (0,0)、頭 (6.5,0) → 噴火中心頭前 2.5 格 (9,0)、半徑 5
		Cloud flame = Hazards.predictedFlame(DragonPolicy.SITTING_FLAMING, 6.5, 0, 0, 0).orElseThrow();
		assertEquals(9, flame.x(), 1e-9);
		assertEquals(0, flame.z(), 1e-9);
		assertEquals(5, flame.radius(), 1e-9);
		assertTrue(Hazards.predictedFlame(DragonPolicy.SITTING_ATTACKING, 6.5, 0, 0, 0).isPresent());
		assertTrue(Hazards.predictedFlame(DragonPolicy.SITTING_SCANNING, 6.5, 0, 0, 0).isEmpty());
		assertTrue(Hazards.predictedFlame(DragonPolicy.HOLDING_PATTERN, 6.5, 0, 0, 0).isEmpty());
		// 距離同龍息雲：13.9 碰到、14.0 沒碰到、15.0 算離開、15.5 可當落腳點；不看高度
		List<Cloud> clouds = List.of(flame);
		assertTrue(Hazards.breathTouches(13.9, 80, 0, clouds));
		assertFalse(Hazards.breathTouches(14.0, 64, 0, clouds));
		assertTrue(Hazards.breathClear(15.0, 64, 0, clouds));
		assertFalse(Hazards.breathFoothold(15.4, 64, 0, clouds));
		assertTrue(Hazards.breathFoothold(15.5, 64, 0, clouds));
	}

	private static DragonPolicy.Box box(double cx, double y, double cz, double w, double h) {
		return new DragonPolicy.Box(cx - w / 2, y, cz - w / 2, cx + w / 2, y + h, cz + w / 2);
	}

	@Test
	void dragonHeadAndWings() {
		// 頭 x 6–7、y 65–66；咬的範圍往外 1 格 → x 到 8。玩家寬 0.6：中心 8.29 碰到、8.31 沒碰到
		DragonPolicy.Parts parts = new DragonPolicy.Parts(box(6.5, 65, 0, 1, 1), box(4.5, 64.5, 0, 3, 3),
			box(0, 66, 4.5, 4, 2), box(0, 66, -4.5, 4, 2));
		assertTrue(Hazards.dragonTouches(8.29, 64, 0, parts, false));
		assertFalse(Hazards.dragonTouches(8.31, 64, 0, parts, false));
		// 翅膀 z 2.5–6.5，水平擴 4 → z 到 10.5；只在龍飛時算。玩家中心 z 10.79 碰到、10.81 沒碰到
		assertTrue(Hazards.dragonTouches(0, 64, 10.79, parts, true));
		assertFalse(Hazards.dragonTouches(0, 64, 10.81, parts, true));
		assertFalse(Hazards.dragonTouches(0, 64, 10.79, parts, false));
		// 翅膀 y 66–68，上下擴 2 再往下移 2 → y 62–68：腳在 68 碰不到
		assertFalse(Hazards.dragonTouches(0, 68, 9, parts, true));
		assertTrue(Hazards.dragonTouches(0, 67.9, 9, parts, true));
	}

	// ---- 會燒的方塊 ----

	private static Hazards.Burning burning(int[]... cells) {
		Set<List<Integer>> set = new HashSet<>();
		for (int[] c : cells) set.add(List.of(c[0], c[1], c[2]));
		return (x, y, z) -> set.contains(List.of(x, y, z));
	}

	@Test
	void burnDistances() {
		Hazards.Burning lava = burning(new int[]{0, 64, 0});
		// 在裡面、正旁邊、斜角：碰到
		assertTrue(Hazards.burnTouches(lava, 0, 64, 0));
		assertTrue(Hazards.burnTouches(lava, 1, 64, 0));
		assertTrue(Hazards.burnTouches(lava, 1, 64, 1));
		// 2 格：沒碰到，但還不算離開
		assertFalse(Hazards.burnTouches(lava, 2, 64, 0));
		assertFalse(Hazards.burnClear(lava, 2, 64, 0));
		// 3 格(含斜角 3,3)：3 格內還有，不算離開
		assertFalse(Hazards.burnClear(lava, 3, 64, 0));
		assertFalse(Hazards.burnClear(lava, 3, 64, 3));
		// 4 格：算離開，但不能當落腳點
		assertTrue(Hazards.burnClear(lava, 4, 64, 0));
		assertFalse(Hazards.burnFoothold(lava, 4, 64, 4));
		// 5 格：可以當落腳點
		assertTrue(Hazards.burnFoothold(lava, 5, 64, 0));
		assertTrue(Hazards.burnFoothold(lava, 5, 64, -5));
		assertEquals(4, Hazards.burnDistance(lava, 4, 64, 2, 10));
		assertEquals(11, Hazards.burnDistance(lava, 20, 64, 0, 10));
	}

	@Test
	void burnHeights() {
		// 看腳下一層、腳、頭三層：旁邊一格低一層的岩漿池算碰到，低兩層不算
		assertTrue(Hazards.burnTouches(burning(new int[]{1, 63, 0}), 0, 64, 0));
		assertFalse(Hazards.burnTouches(burning(new int[]{1, 62, 0}), 0, 64, 0));
		// 頭的高度旁邊有火
		assertTrue(Hazards.burnTouches(burning(new int[]{-1, 65, 1}), 0, 64, 0));
		// 頭上面那層不算
		assertFalse(Hazards.burnTouches(burning(new int[]{1, 66, 0}), 0, 64, 0));
	}

	@Test
	void miningNextToLava() {
		// 洞穴裡往 +x 挖隧道，腳在 y = 12。挖開 (1,12,0) 後露出 (2,12,0) 的岩漿：離 2 格，還沒碰到，但不算離開
		Hazards.Burning revealed = burning(new int[]{2, 12, 0});
		assertFalse(Hazards.burnTouches(revealed, 0, 12, 0));
		assertFalse(Hazards.burnClear(revealed, 0, 12, 0));
		// 岩漿流進剛挖開的 (1,12,0)：碰到，要往回走
		Hazards.Burning flowed = burning(new int[]{2, 12, 0}, new int[]{1, 12, 0});
		assertTrue(Hazards.burnTouches(flowed, 0, 12, 0));
		// 沿隧道往 −x 退：x = −2 離 3 格還不算離開，x = −3 離 4 格算離開，x = −4 離 5 格才能當落腳點
		assertFalse(Hazards.burnClear(flowed, -2, 12, 0));
		assertTrue(Hazards.burnClear(flowed, -3, 12, 0));
		assertFalse(Hazards.burnFoothold(flowed, -3, 12, 0));
		assertTrue(Hazards.burnFoothold(flowed, -4, 12, 0));
		// 腳下一層斜角露出岩漿(往下挖到岩漿湖邊)也算碰到
		assertTrue(Hazards.burnTouches(burning(new int[]{1, 11, 1}), 0, 12, 0));
	}

	@Test
	void smallFirePatchDistinguishesSingleFireFromLavaAndLargePatch() {
		Hazards.Burning none = (_, _, _) -> false;
		// 腳邊單格火、腳下火、以及 3 格零星火都屬可就地打滅的小撮火
		assertTrue(Hazards.isSmallFirePatch(none, burning(new int[]{1, 64, 0}), 0, 64, 0));
		assertTrue(Hazards.isSmallFirePatch(none, burning(new int[]{0, 64, 0}), 0, 64, 0));
		assertTrue(Hazards.isSmallFirePatch(none, burning(new int[]{1, 64, 0}, new int[]{1, 64, 1}, new int[]{0, 64, 1}), 0, 64, 0));
		// 4 格連成 2×2 火海(超過 SMALL_FIRE_MAX)視為成片的火，不可直接靠單格滅火忽略
		assertFalse(Hazards.isSmallFirePatch(none, burning(
			new int[]{1, 64, 0}, new int[]{2, 64, 0}, new int[]{1, 64, 1}, new int[]{2, 64, 1}), 0, 64, 0));
		// 腳邊只要混有岩漿，一律走避岩漿
		assertFalse(Hazards.isSmallFirePatch(burning(new int[]{-1, 64, 0}), burning(new int[]{1, 64, 0}), 0, 64, 0));
		// 沒碰到火(2 格外)不算
		assertFalse(Hazards.isSmallFirePatch(none, burning(new int[]{2, 64, 0}), 0, 64, 0));
	}

	@Test
	void creeperAboutToExplode() {
		// 苦力怕在 2.5 格開始膨脹(3 格內就會開始)：爆炸直徑 6，d = 2.5 / 6，e = 1 − d，(e² + e) / 2 × 7 × 6 + 1 = 20.40
		double raw = Hazards.explosionDamage(Hazards.CREEPER_POWER, 2.5, 1);
		assertEquals(20.40, raw, 0.01);
		// 全鐵普通扣甲後 16.48(滿血也剩不到 4)，全鑽普通 8.24，全鐵困難 26.92 直接死
		assertEquals(16.48, Survival.taken(Fighter.Difficulty.NORMAL, new Survival.Hit(raw, 0), 15, 0), 0.01);
		assertEquals(8.24, Survival.taken(Fighter.Difficulty.NORMAL, new Survival.Hit(raw, 0), 20, 8), 0.01);
		assertEquals(26.92, Survival.taken(Fighter.Difficulty.HARD, new Survival.Hit(raw, 0), 15, 0), 0.01);
		// 貼身 43，6 格整還有 1，6.01 格外 0：碰到是 ≤ 6，落腳點與算離開是 6 格外
		assertEquals(43, Hazards.explosionDamage(Hazards.CREEPER_POWER, 0, 1), 1e-9);
		assertEquals(1, Hazards.explosionDamage(Hazards.CREEPER_POWER, 6, 1), 1e-9);
		assertEquals(0, Hazards.explosionDamage(Hazards.CREEPER_POWER, 6.01, 1), 1e-9);
		assertTrue(Hazards.explosionTouches(Hazards.CREEPER_POWER, 6));
		assertFalse(Hazards.explosionTouches(Hazards.CREEPER_POWER, 6.01));
		// 膨脹 30 tick 才炸；從 2.5 格衝刺到 6 格外要 3.5 / 0.2806 = 12.5 tick，來得及
		assertTrue((6 - 2.5) / Survival.SPRINT_SPEED < Hazards.CREEPER_FUSE_TICKS);
		// 充能的苦力怕 12 格、TNT 8 格
		assertTrue(Hazards.explosionTouches(Hazards.CHARGED_CREEPER_POWER, 11.9));
		assertFalse(Hazards.explosionTouches(Hazards.TNT_POWER, 8.1));
		// 只露出一半身體時傷害變少：e = 0.5 × (1 − 2.5/6)
		assertTrue(Hazards.explosionDamage(Hazards.CREEPER_POWER, 2.5, 0.5) < raw / 2);
	}

	@Test
	void fallDamage() {
		// 3 格內不扣，4 格扣 1，10 格扣 7，23 格扣 20(滿血摔死)
		assertEquals(0, Hazards.fallDamage(3, "stone"), 1e-9);
		assertEquals(1, Hazards.fallDamage(4, "stone"), 1e-9);
		assertEquals(7, Hazards.fallDamage(10, "stone"), 1e-9);
		assertEquals(20, Hazards.fallDamage(23, "stone"), 1e-9);
		// 摔進水、細雪、藤蔓不扣；乾草塊 × 0.2 → 23 格扣 4；黏液塊 0；石筍距離 +2.5、× 2 → 4 格扣 7
		assertEquals(0, Hazards.fallDamage(23, "water"), 1e-9);
		assertEquals(0, Hazards.fallDamage(23, "powder_snow"), 1e-9);
		assertEquals(0, Hazards.fallDamage(23, "vine"), 1e-9);
		assertEquals(4, Hazards.fallDamage(23, "hay_block"), 1e-9);
		assertEquals(0, Hazards.fallDamage(23, "slime_block"), 1e-9);
		assertEquals(7, Hazards.fallDamage(4, "pointed_dripstone"), 1e-9);
	}

	private static Hazards.Blocks blocks(String[]... cells) {
		java.util.Map<List<Integer>, String> map = new java.util.HashMap<>();
		for (String[] c : cells) map.put(List.of(Integer.parseInt(c[0]), Integer.parseInt(c[1]), Integer.parseInt(c[2])), c[3]);
		return (x, y, z) -> map.getOrDefault(List.of(x, y, z), "air");
	}

	@Test
	void contactBlocks() {
		// 站在甜莓叢、凋零玫瑰、營火、細雪裡(腳或頭那格)
		for (String id : List.of("sweet_berry_bush", "wither_rose", "campfire", "soul_campfire", "powder_snow")) {
			assertTrue(Hazards.contactTouches(blocks(new String[]{"0", "64", "0", id}), 0, 64, 0), id);
		}
		assertTrue(Hazards.contactTouches(blocks(new String[]{"0", "65", "0", "powder_snow"}), 0, 64, 0));
		// 踩在岩漿塊上
		assertTrue(Hazards.contactTouches(blocks(new String[]{"0", "63", "0", "magma_block"}), 0, 64, 0));
		// 旁邊的岩漿塊不算(只有踩上去才扣)
		assertFalse(Hazards.contactTouches(blocks(new String[]{"1", "63", "0", "magma_block"}), 0, 64, 0));
		// 仙人掌在前後左右(腳或頭高度)算碰到，斜角、隔一格不算
		assertTrue(Hazards.contactTouches(blocks(new String[]{"1", "64", "0", "cactus"}), 0, 64, 0));
		assertTrue(Hazards.contactTouches(blocks(new String[]{"0", "65", "-1", "cactus"}), 0, 64, 0));
		assertFalse(Hazards.contactTouches(blocks(new String[]{"1", "64", "1", "cactus"}), 0, 64, 0));
		assertFalse(Hazards.contactTouches(blocks(new String[]{"2", "64", "0", "cactus"}), 0, 64, 0));
		assertFalse(Hazards.contactTouches(blocks(), 0, 64, 0));
	}

	// ---- 虛空 ----

	@Test
	void voidPenalty() {
		assertEquals(0, Hazards.voidPenalty(24), 1e-9);
		assertEquals(0, Hazards.voidPenalty(30), 1e-9);
		assertTrue(Hazards.voidPenalty(23.9) > 0);
		assertEquals(0.25, Hazards.voidPenalty(12), 1e-9);
		assertEquals(1, Hazards.voidPenalty(0), 1e-9);
	}

	// ---- 尋路成本 ----

	@Test
	void pathCost() {
		assertEquals(10, Hazards.pathCost(true, false));
		assertEquals(10, Hazards.pathCost(false, true));
		assertEquals(1, Hazards.pathCost(false, false));
		// Baritone 沒擋的：凋零玫瑰、點著的營火相鄰 1 格(含斜角、頭那層)，腳下那層的岩漿塊相鄰 1 格，仙人掌前後左右；甜莓叢 Baritone 本來就不穿過，熄滅的營火不傷人
		java.util.Map<String, String> ids = java.util.Map.of("0,0,0", "wither_rose", "10,1,10", "soul_campfire", "20,0,20", "cactus",
			"30,0,30", "sweet_berry_bush", "40,0,40", "campfire_unlit", "50,-1,50", "magma_block");
		Hazards.Blocks b = (x, y, z) -> ids.getOrDefault(x + "," + y + "," + z, "air");
		assertTrue(Hazards.pathContact(b, 0, 0, 0));
		assertTrue(Hazards.pathContact(b, 1, 0, 1), "斜角");
		assertFalse(Hazards.pathContact(b, 2, 0, 0), "隔一格");
		assertTrue(Hazards.pathContact(b, 9, 0, 10), "頭那層旁邊");
		assertTrue(Hazards.pathContact(b, 21, 0, 20), "仙人掌旁");
		assertFalse(Hazards.pathContact(b, 21, 0, 21), "仙人掌斜角");
		assertFalse(Hazards.pathContact(b, 30, 0, 30));
		assertFalse(Hazards.pathContact(b, 40, 0, 40));
		// 腳下那層的岩漿塊和岩漿、火一樣算到相鄰 1 格(斜走擦過它的角會被當成腳下的方塊)
		assertTrue(Hazards.pathContact(b, 51, 0, 51), "腳下那層斜角的岩漿塊");
		assertFalse(Hazards.pathContact(b, 52, 0, 50), "隔一格");
		assertFalse(Hazards.pathContact(b, 50, 1, 50), "高一層就不是腳下");
	}

	// ---- R49：摔落保護、飄浮後摔落、擊退危險、爆炸露出比例 ----

	@Test
	void fallDamageWithProtection() {
		// 摔 23 格原傷 20；摔落保護 IV(EPF 12)減傷 48% → 10.4；加上全身保護 IV 達上限 EPF 20 減傷 80% → 4.0
		assertEquals(10.4, Hazards.fallDamage(23, "stone", 12), 1e-9);
		assertEquals(4.0, Hazards.fallDamage(23, "stone", 20), 1e-9);
		assertEquals(4.0, Hazards.fallDamage(23, "stone", 28), 1e-9);
		assertEquals(0.0, Hazards.fallDamage(23, "water", 0), 1e-9);
	}

	@Test
	void levitationFallPrediction() {
		// 界伏蚌飄浮 I(amplifier=0)200 tick(10 秒)：約上升 9.1 格，平地摔落約 6 點傷害
		double rise = Hazards.levitationPeakRise(0, 0, 200, Double.POSITIVE_INFINITY);
		assertTrue(rise > 8.5 && rise < 10.0, "飄浮 I 10 秒上升約 9 格，實際=" + rise);
		double dmg = Hazards.levitationFallDamage(0, 0, 0, 200, Double.POSITIVE_INFINITY, "stone", false, 0);
		assertTrue(dmg >= 5 && dmg <= 7, "從平地飄浮 10 秒摔傷應在 5–7，實際=" + dmg);
		// 有 2 格天花板淨空：最多只升 2 格，摔落 ≤ 3 格不扣血
		assertEquals(2.0, Hazards.levitationPeakRise(0, 0, 200, 2.0), 1e-9);
		assertEquals(0.0, Hazards.levitationFallDamage(0, 0, 0, 200, 2.0, "stone", false, 0), 1e-9);
		// 有緩降效果：摔傷 0
		assertEquals(0.0, Hazards.levitationFallDamage(10, 0, 1, 200, Double.POSITIVE_INFINITY, "stone", true, 0), 1e-9);
		// 有摔落保護 IV(EPF 12)明顯減傷
		assertEquals(dmg * (1.0 - 12.0 / 25.0),
			Hazards.levitationFallDamage(0, 0, 0, 200, Double.POSITIVE_INFINITY, "stone", false, 12), 1e-9);
	}

	@Test
	void knockbackDistanceAndDangerProjection() {
		double base = Hazards.knockbackDistance(Hazards.BASE_KNOCKBACK_STRENGTH, 0, 0);
		double kb2 = Hazards.knockbackDistance(Hazards.BASE_KNOCKBACK_STRENGTH, 2, 0);
		double netherite = Hazards.knockbackDistance(Hazards.BASE_KNOCKBACK_STRENGTH, 0, 0.4);
		double fullResist = Hazards.knockbackDistance(Hazards.BASE_KNOCKBACK_STRENGTH, 2, 1.0);
		assertTrue(base > 1.0 && kb2 > base * 3.0);
		assertEquals(base * 0.6, netherite, 1e-9);
		assertEquals(0.0, fullResist, 1e-9);

		// 玩家在 (0.5, 64, 0.5)，被朝 +x 推開：+2 格處有岩漿/仙人掌/深坑
		Hazards.KnockbackProbe hazardAtTwo = (bx, by, bz) -> bx == 2 && bz == 0;
		assertFalse(Hazards.knockbackEndangers(0.5, 64, 0.5, 1, 0, 1.0, hazardAtTwo));
		assertTrue(Hazards.knockbackEndangers(0.5, 64, 0.5, 1, 0, 2.0, hazardAtTwo));
		// 反方向(-x)安全
		assertFalse(Hazards.knockbackEndangers(0.5, 64, 0.5, -1, 0, 4.0, hazardAtTwo));
		// 完全抗擊退(距離 0)不觸發
		assertFalse(Hazards.knockbackEndangers(0.5, 64, 0.5, 1, 0, 0.0, hazardAtTwo));
	}

	@Test
	void seenPercentExplosionOcclusion() {
		DragonPolicy.Box player = box(0.5, 64, 0.5, 0.6, 1.8);
		// 全無遮擋：1.0
		assertEquals(1.0, Hazards.seenPercent(4.5, 64.5, 0.5, player, (ax, ay, az, bx, by, bz) -> true), 1e-9);
		// 完全被牆擋住：0.0
		assertEquals(0.0, Hazards.seenPercent(4.5, 64.5, 0.5, player, (ax, ay, az, bx, by, bz) -> false), 1e-9);
		// 只有頭上半段(y >= 65)看得到爆炸中心：部分露出(介於 0 與 1 之間)
		double partial = Hazards.seenPercent(4.5, 65.5, 0.5, player, (ax, ay, az, bx, by, bz) -> ay >= 65.0);
		assertTrue(partial > 0.2 && partial < 0.8, "半身掩體露出應在 0.2–0.8，實際=" + partial);
	}
	@Test
	void breathPathAllowsOnlyEgressFromTheCloudItStartedIn() {
		var first = new DragonPolicy.Cloud(0, 64, 0, 1);
		var second = new DragonPolicy.Cloud(4, 64, 0, 1);
		var both = java.util.List.of(first, second);
		assertTrue(Hazards.breathPathBlocked(-2, 64, 0, 0, 64, 0, both, false));
		assertTrue(Hazards.breathPathBlocked(-2, 64, 0, 2, 64, 0, both, true));
		assertFalse(Hazards.breathPathBlocked(0, 64, 0, 2, 64, 0, both, true));
		assertTrue(Hazards.breathPathBlocked(0, 64, 0, 4, 64, 0, both, true));
		assertFalse(Hazards.breathPathBlocked(-2, 66, 0, 2, 66, 0, both, false));
		assertTrue(Hazards.breathPathBlocked(-2, 66, 0, 2, 62, 0, both, false));
		assertFalse(Hazards.breathPathBlocked(-2, 64, 1, 2, 64, 1, both, false));
	}

}
