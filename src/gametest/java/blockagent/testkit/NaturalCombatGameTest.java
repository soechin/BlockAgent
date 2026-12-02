package blockagent.testkit;

import blockagent.game.reflex.Reflexes;
import com.google.gson.GsonBuilder;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import static blockagent.testkit.McpTestClient.args;
import static blockagent.testkit.TestKit.alive;
import static blockagent.testkit.TestKit.check;
import static blockagent.testkit.TestKit.mark;
import static blockagent.testkit.TestKit.since;

/**
 * 自然地形夜間實戰壓測：不用 flatArena，直接用原版 WorldPresets.NORMAL 生成真實世界，
 * 透過 {@code findClosestBiome3d} 自動跳到三種典型地形(開闊地、密林、陡坡山地)，在午夜 normal 難度＋自然生怪下實測。
 * 共同的簡化：用 tp 直接傳到找到的地形；時間直接跳到午夜；mob_griefing 關掉(苦力怕炸不壞地形)；每個情境從滿血、滿飽食度開始，先清掉身邊的怪。
 * <p>
 * 預設跳過(不隨 build／一般 runClientGameTest 執行)；手動跑：
 * <ul>
 *   <li>預設種子：{@code ./gradlew runClientGameTest -PtestOnly=NaturalCombatGameTest}</li>
 *   <li>隨機新地圖：{@code ./gradlew runClientGameTest -PtestOnly=NaturalCombatGameTest -PtestSeed=random}</li>
 *   <li>多張地圖連測：{@code ./gradlew runClientGameTest -PtestOnly=NaturalCombatGameTest -PtestSeed=seedA,seedB,random}</li>
 *   <li>只跑單一情境：再加 {@code -PtestCase=open_early_trek,forest_geared_ambush,hills_geared_trek,hills_early_ambush}</li>
 * </ul>
 */
@SuppressWarnings("UnstableApiUsage")
public class NaturalCombatGameTest implements FabricClientGameTest {
	private static final String DEFAULT_SEED = TestKit.DEFAULT_VANILLA_SEED;
	/** 壓測迴圈每 10 tick(0.5 秒)取樣一次血量與位置。 */
	private static final int SAMPLE_TICKS = 10;
	private static final int SAMPLES_PER_SEC = TestKit.TICKS_PER_SEC / SAMPLE_TICKS;
	/** 遭遇戰提前結算的最小等候秒數：清光 16 格內怪至少等 3 秒；若只看不到怪，至少等 10 秒且連續 6 秒安全才結算。 */
	private static final int AMBUSH_MIN_CLEAR_SECS = 3;
	private static final int AMBUSH_MIN_CALM_WAIT_SECS = 10;
	private static final int AMBUSH_CALM_CONFIRM_SECS = 6;
	private static final Set<String> OPEN_BIOMES = Set.of("plains", "sunflower_plains", "savanna", "meadow", "desert");
	private static final Set<String> FOREST_BIOMES = Set.of("forest", "dark_forest", "birch_forest", "old_growth_birch_forest", "taiga", "snowy_taiga", "jungle");
	private static final Set<String> HILL_BIOMES = Set.of("windswept_hills", "windswept_gravelly_hills", "windswept_forest", "stony_peaks", "jagged_peaks", "snowy_slopes", "savanna_plateau", "badlands");

	private record RunStat(String seed, String scenario, String biome, boolean trek, boolean survived, boolean arrived,
		long secs, float minHp, float endHp, int deaths, int retreats, int disengaged, int hitsTaken, int shieldBlocks,
		int kills, int swings, int crits, int shots, int arrowHits) {
	}

	private final List<RunStat> stats = new ArrayList<>();

	@Override
	public void runTest(ClientGameTestContext ctx) {
		stats.clear();
		TestKit.Suite suite = new TestKit.Suite(ctx, "NaturalCombatGameTest");
		for (String seed : resolveSeeds()) {
			runOneWorld(suite, seed);
		}
		printSummary();
		suite.finish();
	}

	private void printSummary() {
		if (stats.isEmpty()) return;
		int total = stats.size();
		long survived = stats.stream().filter(RunStat::survived).count();
		long treks = stats.stream().filter(RunStat::trek).count();
		long arrived = stats.stream().filter(s -> s.trek() && s.arrived()).count();
		double avgMinHp = stats.stream().mapToDouble(RunStat::minHp).average().orElse(0);
		double avgEndHp = stats.stream().mapToDouble(RunStat::endHp).average().orElse(0);
		double avgSecs = stats.stream().mapToLong(RunStat::secs).average().orElse(0);
		double avgHits = stats.stream().mapToInt(RunStat::hitsTaken).average().orElse(0);
		int kills = stats.stream().mapToInt(RunStat::kills).sum();
		int blocks = stats.stream().mapToInt(RunStat::shieldBlocks).sum();
		int retreats = stats.stream().mapToInt(RunStat::retreats).sum();
		int deaths = stats.stream().mapToInt(RunStat::deaths).sum();
		int swings = stats.stream().mapToInt(RunStat::swings).sum();
		int crits = stats.stream().mapToInt(RunStat::crits).sum();
		System.out.println("[natural-summary] 場次=" + total + " 存活=" + survived + "/" + total
			+ (treks > 0 ? " 夜行抵達=" + arrived + "/" + treks : "")
			+ " 平均最低HP=" + String.format(Locale.ROOT, "%.1f", avgMinHp)
			+ " 平均結束HP=" + String.format(Locale.ROOT, "%.1f", avgEndHp)
			+ " 平均耗時=" + String.format(Locale.ROOT, "%.1fs", avgSecs)
			+ " 平均挨打=" + String.format(Locale.ROOT, "%.1f", avgHits)
			+ " 總擊殺=" + kills + " 盾擋=" + blocks + " 撤退=" + retreats + " 暴擊=" + crits + "/" + swings);
		writeBenchmarkJson(total, survived, treks, arrived, avgMinHp, avgEndHp, avgSecs, avgHits, kills, blocks, retreats, deaths, swings, crits);
	}

	private void writeBenchmarkJson(int total, long survived, long treks, long arrived, double avgMinHp, double avgEndHp,
		double avgSecs, double avgHits, int kills, int blocks, int retreats, int deaths, int swings, int crits) {
		String outPath = System.getProperty("blockagent.test.benchmarkOut");
		if (outPath == null || outPath.isBlank()) return;
		Map<String, Object> summary = new LinkedHashMap<>();
		summary.put("runs", total);
		summary.put("survived", survived);
		summary.put("treks", treks);
		summary.put("arrived", arrived);
		summary.put("avgMinHp", round1(avgMinHp));
		summary.put("avgEndHp", round1(avgEndHp));
		summary.put("avgSecs", round1(avgSecs));
		summary.put("avgHitsTaken", round1(avgHits));
		summary.put("totalKills", kills);
		summary.put("totalShieldBlocks", blocks);
		summary.put("totalRetreats", retreats);
		summary.put("totalDeaths", deaths);
		summary.put("totalSwings", swings);
		summary.put("totalCrits", crits);
		Map<String, Object> doc = new LinkedHashMap<>();
		doc.put("summary", summary);
		doc.put("runs", stats);
		try {
			Path p = Path.of(outPath);
			if (p.getParent() != null) Files.createDirectories(p.getParent());
			Files.writeString(p, new GsonBuilder().setPrettyPrinting().create().toJson(doc) + "\n", StandardCharsets.UTF_8);
			System.out.println("[natural-benchmark] 已寫入 " + p.toAbsolutePath());
		} catch (Exception e) {
			System.out.println("[warn] 寫入戰鬥基準報告失敗：" + e);
		}
	}

	private static double round1(double v) {
		return Math.round(v * 10.0) / 10.0;
	}

	private static List<String> resolveSeeds() {
		String raw = System.getProperty("blockagent.test.seed");
		if (raw == null || raw.isBlank()) return List.of(DEFAULT_SEED);
		List<String> out = new ArrayList<>();
		for (String part : raw.split(",")) {
			String s = part.strip();
			if (s.isEmpty()) continue;
			if ("random".equalsIgnoreCase(s)) out.add("wild-" + ThreadLocalRandom.current().nextInt(100_000, 999_999));
			else out.add(s);
		}
		return out.isEmpty() ? List.of(DEFAULT_SEED) : out;
	}

	/** 這個世界找到的三種地形起點。 */
	private BlockPos openSpot, forestSpot, hillSpot;

	private void runOneWorld(TestKit.Suite suite, String seed) {
		TestKit.Setup setup = k -> {
			BlockPos spawn = dryLandNear(k, k.myPos().getX(), k.myPos().getZ());
			k.cmd("tp @p " + TestKit.pos(spawn));
			k.difficulty("normal");
			k.cmd("time set 18000");
			k.cmd("gamerule mob_griefing false");
			k.cmd("gamerule spawn_mobs true");
			k.cmd("gamerule spawn_monsters true");
			k.onServer(net.minecraft.server.MinecraftServer::updateMobSpawningFlags);
			k.start();

			openSpot = findBiomeSpot(k, spawn, OPEN_BIOMES, spawn);
			forestSpot = findBiomeSpot(k, spawn, FOREST_BIOMES, dryLandNear(k, spawn.getX() + 60, spawn.getZ() - 40));
			hillSpot = findBiomeSpot(k, spawn, HILL_BIOMES, dryLandNear(k, spawn.getX() - 60, spawn.getZ() + 40));

			System.out.println("[natural] seed=" + seed
				+ " open=" + openSpot.toShortString() + "(" + biomeAt(k, openSpot) + ")"
				+ " forest=" + forestSpot.toShortString() + "(" + biomeAt(k, forestSpot) + ")"
				+ " hills=" + hillSpot.toShortString() + "(" + biomeAt(k, hillSpot) + ")");
			return spawn;
		};
		try (var arena = DEFAULT_SEED.equals(seed)
			? suite.optInVanillaArena(setup)
			: suite.optInArena(TestKit.vanillaWorld(seed, true), setup)) {
			arena.test("open_early_trek", (k, c) -> openEarlyTrek(k, seed, openSpot));
			arena.test("forest_geared_ambush", (k, c) -> forestGearedAmbush(k, seed, forestSpot));
			arena.test("hills_geared_trek", (k, c) -> hillsGearedTrek(k, seed, hillSpot));
			arena.test("hills_early_ambush", (k, c) -> hillsEarlyAmbush(k, seed, dryLandNear(k, hillSpot.getX() - 40, hillSpot.getZ() - 30)));
			arena.test("realistic_overworld_dusk", (k, c) -> realisticOverworldDusk(k, openSpot));
			arena.test("realistic_water_cave_tnt", (k, c) -> realisticWaterCaveTnt(k, c));
		}
	}

	/**
	 * 情境 1：開闊地(plains/savanna)無樹幹掩體，前期無甲石劍夜行 70 格＋2 組巡邏怪。
	 * 簡化：2 組巡邏怪用指令生在路線旁的固定位置；其他同 NaturalCombat 的共同簡化。
	 */
	private void openEarlyTrek(TestKit k, String seed, BlockPos start) throws Exception {
		reset(k, start);
		k.give("minecraft:stone_sword", 1);
		k.give("minecraft:bread", 12);

		BlockPos dest = dryLandNear(k, start.getX() + 65, start.getZ() + 25);
		spawnPatrol(k, start.getX() + 20, start.getZ() + 8, List.of(EntityTypes.ZOMBIE, EntityTypes.ZOMBIE, EntityTypes.SKELETON));
		spawnPatrol(k, start.getX() + 44, start.getZ() + 17, List.of(EntityTypes.CREEPER, EntityTypes.SKELETON, EntityTypes.SKELETON));

		runTrek(k, seed, "open_early_trek", biomeAt(k, start), "開闊地前期夜行", start, dest, 75);
	}

	/**
	 * 情境 2：密林(forest/dark_forest/taiga)樹幹與低枝環境，全套含弓箭遭遇 2 骷髏＋1 苦力怕＋2 殭屍。
	 * 簡化：5 隻怪用指令一次生在身邊；其他同 NaturalCombat 的共同簡化。
	 */
	private void forestGearedAmbush(TestKit k, String seed, BlockPos site) throws Exception {
		reset(k, site);
		for (String item : List.of("iron_helmet", "iron_chestplate", "iron_leggings", "iron_boots", "shield", "stone_sword", "bow")) {
			k.give("minecraft:" + item, 1);
		}
		k.give("minecraft:arrow", 24);
		k.give("minecraft:bread", 12);

		int mark = mark(k);
		spawnAt(k, site.getX() + 5, site.getZ() + 2, EntityTypes.ZOMBIE);
		spawnAt(k, site.getX() - 5, site.getZ() - 2, EntityTypes.ZOMBIE);
		spawnAt(k, site.getX() + 4, site.getZ() - 6, EntityTypes.CREEPER);
		spawnAt(k, site.getX() + 10, site.getZ() + 4, EntityTypes.SKELETON);
		spawnAt(k, site.getX() - 9, site.getZ() + 7, EntityTypes.SKELETON);

		runAmbush(k, seed, "forest_geared_ambush", biomeAt(k, site), "密林全套遭遇戰", site, mark, 75, true);
	}

	/**
	 * 情境 3：陡坡山地(windswept_hills/stony_peaks)大高低差，中期鐵套＋盾＋石劍夜行 80 格＋3 組巡邏怪。
	 * 簡化：3 組巡邏怪用指令生在路線旁的固定位置；其他同 NaturalCombat 的共同簡化。
	 */
	private void hillsGearedTrek(TestKit k, String seed, BlockPos start) throws Exception {
		reset(k, start);
		for (String item : List.of("iron_helmet", "iron_chestplate", "iron_leggings", "iron_boots", "shield", "stone_sword")) {
			k.give("minecraft:" + item, 1);
		}
		k.give("minecraft:bread", 16);

		BlockPos dest = dryLandNear(k, start.getX() + 75, start.getZ() + 30);
		spawnPatrol(k, start.getX() + 18, start.getZ() + 8, List.of(EntityTypes.ZOMBIE, EntityTypes.SKELETON));
		spawnPatrol(k, start.getX() + 40, start.getZ() + 16, List.of(EntityTypes.CREEPER, EntityTypes.ZOMBIE, EntityTypes.SKELETON));
		spawnPatrol(k, start.getX() + 60, start.getZ() + 24, List.of(EntityTypes.ZOMBIE, EntityTypes.ZOMBIE, EntityTypes.SKELETON));

		runTrek(k, seed, "hills_geared_trek", biomeAt(k, start), "山地鐵套夜行", start, dest, 95);
	}

	/**
	 * 情境 4：陡坡山地弱裝遭遇戰(只有石劍＋麵包、無甲無盾)，面對 2 殭屍＋1 骷髏驗證脫身與撤退保命。
	 * 簡化：3 隻怪用指令一次生在身邊；起點挑旁邊的乾地；其他同 NaturalCombat 的共同簡化。
	 */
	private void hillsEarlyAmbush(TestKit k, String seed, BlockPos site) throws Exception {
		reset(k, site);
		k.give("minecraft:stone_sword", 1);
		k.give("minecraft:bread", 12);

		int mark = mark(k);
		spawnAt(k, site.getX() + 5, site.getZ() + 1, EntityTypes.ZOMBIE);
		spawnAt(k, site.getX() + 5, site.getZ() - 2, EntityTypes.ZOMBIE);
		spawnAt(k, site.getX() - 10, site.getZ() + 3, EntityTypes.SKELETON);

		runAmbush(k, seed, "hills_early_ambush", biomeAt(k, site), "山地弱裝遭遇戰", site, mark, 55, false);
	}

	// ---- 執行與統計 ----

	private void runTrek(TestKit k, String seed, String scenario, String biome, String title, BlockPos start, BlockPos dest, int maxSecs) throws Exception {
		String label = "[" + seed + "] " + title + "(" + biome + ")";
		int mark = mark(k);
		var go = k.ai.call(k.ctx, "goto", args("x", dest.getX(), "z", dest.getZ(), "range", 4, "wait_sec", 0));
		check(go.ok(), label + " goto 失敗：" + go.text());

		long t0 = k.agent().tick();
		float minHp = 20f;
		int minY = start.getY(), maxY = start.getY();
		double bestDist = horizDist(start, dest);
		boolean arrived = false;
		boolean taskStopped = false;

		for (int i = 0; i < maxSecs * SAMPLES_PER_SEC; i++) {
			k.ctx.waitTicks(SAMPLE_TICKS);
			var pos = k.ctx.computeOnClient(mc -> mc.player.blockPosition());
			float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
			minHp = Math.min(minHp, hp);
			minY = Math.min(minY, pos.getY());
			maxY = Math.max(maxY, pos.getY());
			double dist = horizDist(pos, dest);
			bestDist = Math.min(bestDist, dist);
			if (dist <= 6) {
				arrived = true;
				break;
			}
			if (!k.agent().tasks.hasActiveTask() && k.agent().reflexes.active() == null) {
				taskStopped = true;
				break;
			}
		}

		long secs = (k.agent().tick() - t0) / 20;
		var endPos = k.ctx.computeOnClient(mc -> mc.player.blockPosition());
		float endHp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		String log = since(k, mark);
		k.ai.call(k.ctx, "stop");

		int fights = countOccurrences(log, "\"action\":\"fight_summary\"");
		int kills = TestKit.sumFightMetric(log, "kills=");
		int disengaged = countOccurrences(log, "result=disengaged");
		int retreats = countOccurrences(log, "\"action\":\"retreat_start\"");
		int deaths = countOccurrences(log, "死在 ");
		int totalCrits = TestKit.sumFightMetric(log, "crits=");
		int totalSwings = TestKit.sumFightMetric(log, "swings=");
		int shots = TestKit.sumFightMetric(log, "shots=");
		int arrowHits = TestKit.sumFightMetric(log, "arrow_hits=");
		int drawCancels = TestKit.sumFightMetric(log, "draw_cancelled=");
		int drownings = countOccurrences(log, "\"action\":\"drowning_start\"");
		int totalBlocks = TestKit.sumFightMetric(log, "shield_blocks=");
		int totalHits = TestKit.sumFightMetric(log, "hits_taken=");
		double moved = horizDist(start, endPos);

		System.out.println("[natural-data] " + label + "："
			+ "耗時=" + secs + "s 抵達=" + arrived + " 任務提前結束=" + taskStopped
			+ " 位移=" + Math.round(moved) + "格(最近距終點" + Math.round(bestDist) + "格)"
			+ " 海拔=" + minY + ".." + maxY + "(落差" + (maxY - minY) + ")"
			+ " 最低HP=" + String.format("%.1f", minHp) + " 結束HP=" + String.format("%.1f", endHp)
			+ " 死亡=" + deaths
			+ " 戰鬥=" + fights + "(擊殺=" + kills + ",脫身=" + disengaged + ")"
			+ " 撤退=" + retreats
			+ " 揮劍=" + totalSwings + "(暴擊=" + totalCrits + ")"
			+ " 射箭=" + shots + "(結算前確認命中=" + arrowHits + ") 收弓=" + drawCancels + " 盾擋=" + totalBlocks + " 挨打=" + totalHits + " 溺水搶佔=" + drownings);
		for (String line : TestKit.fightSummaries(log)) {
			System.out.println("  [fight] " + line);
		}

		stats.add(new RunStat(seed, scenario, biome, true, alive(k), arrived, secs, minHp, endHp, deaths, retreats, disengaged,
			totalHits, totalBlocks, kills, totalSwings, totalCrits, shots, arrowHits));
		check(alive(k), label + " 在自然地形夜行時死亡(死亡次數=" + deaths + ")：\n" + String.join("\n", TestKit.fightSummaries(log)));
		System.out.println("[ok] " + label + " 存活完成(最低HP=" + String.format("%.1f", minHp) + " 結束HP=" + String.format("%.1f", endHp) + ")");
	}

	private void runAmbush(TestKit k, String seed, String scenario, String biome, String title, BlockPos site, int mark, int maxSecs, boolean expectFight) throws Exception {
		String label = "[" + seed + "] " + title + "(" + biome + ")";
		long t0 = k.agent().tick();
		float minHp = 20f;
		int minY = site.getY(), maxY = site.getY();
		int calmSteps = 0;
		boolean engaged = false;
		for (int i = 0; i < maxSecs * SAMPLES_PER_SEC; i++) {
			k.ctx.waitTicks(SAMPLE_TICKS);
			var pos = k.ctx.computeOnClient(mc -> mc.player.blockPosition());
			float hp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
			minHp = Math.min(minHp, hp);
			minY = Math.min(minY, pos.getY());
			maxY = Math.max(maxY, pos.getY());
			Reflexes.Kind reflex = k.agent().reflexes.active();
			engaged |= reflex == Reflexes.Kind.SELF_DEFENSE;
			boolean calm = reflex == null && visibleHostiles(k, 16) == 0;
			calmSteps = calm ? calmSteps + 1 : 0;
			// 怪還在繞過樹或山坡時，沒有射線不代表交戰已結束。
			boolean cleared = nearbyHostiles(k, 16) == 0 && reflex == null && i >= AMBUSH_MIN_CLEAR_SECS * SAMPLES_PER_SEC;
			boolean stayedCalm = i >= AMBUSH_MIN_CALM_WAIT_SECS * SAMPLES_PER_SEC && calmSteps >= AMBUSH_CALM_CONFIRM_SECS * SAMPLES_PER_SEC;
			if ((!expectFight || engaged) && (cleared || stayedCalm)) break;
		}
		long secs = (k.agent().tick() - t0) / 20;
		float endHp = k.ctx.computeOnClient(mc -> mc.player.getHealth());
		String log = since(k, mark);
		int left16 = nearbyHostiles(k, 16);
		int fights = countOccurrences(log, "\"action\":\"fight_summary\"");
		int kills = TestKit.sumFightMetric(log, "kills=");
		int disengaged = countOccurrences(log, "result=disengaged");
		int retreats = countOccurrences(log, "\"action\":\"retreat_start\"");
		int deaths = countOccurrences(log, "死在 ");
		int totalCrits = TestKit.sumFightMetric(log, "crits=");
		int totalSwings = TestKit.sumFightMetric(log, "swings=");
		int shots = TestKit.sumFightMetric(log, "shots=");
		int arrowHits = TestKit.sumFightMetric(log, "arrow_hits=");
		int drawCancels = TestKit.sumFightMetric(log, "draw_cancelled=");
		int drownings = countOccurrences(log, "\"action\":\"drowning_start\"");
		int totalBlocks = TestKit.sumFightMetric(log, "shield_blocks=");
		int totalHits = TestKit.sumFightMetric(log, "hits_taken=");

		System.out.println("[natural-data] " + label + "："
			+ "耗時=" + secs + "s 16格內剩怪=" + left16
			+ " 海拔=" + minY + ".." + maxY + "(落差" + (maxY - minY) + ")"
			+ " 最低HP=" + String.format("%.1f", minHp) + " 結束HP=" + String.format("%.1f", endHp)
			+ " 死亡=" + deaths
			+ " 戰鬥=" + fights + "(擊殺=" + kills + ",脫身=" + disengaged + ")"
			+ " 撤退=" + retreats
			+ " 揮劍=" + totalSwings + "(暴擊=" + totalCrits + ")"
			+ " 射箭=" + shots + "(結算前確認命中=" + arrowHits + ") 收弓=" + drawCancels + " 盾擋=" + totalBlocks + " 挨打=" + totalHits + " 溺水搶佔=" + drownings);
		for (String line : TestKit.fightSummaries(log)) {
			System.out.println("  [fight] " + line);
		}

		stats.add(new RunStat(seed, scenario, biome, false, alive(k), false, secs, minHp, endHp, deaths, retreats, disengaged,
			totalHits, totalBlocks, kills, totalSwings, totalCrits, shots, arrowHits));
		check(alive(k), label + " 死亡(死亡次數=" + deaths + ")：\n" + String.join("\n", TestKit.fightSummaries(log)));
		System.out.println("[ok] " + label + " 存活完成(最低HP=" + String.format("%.1f", minHp) + " 結束HP=" + String.format("%.1f", endHp) + ")");
	}

	// ---- 生態域與地表查詢 ----

	private static BlockPos findBiomeSpot(TestKit k, BlockPos origin, Set<String> biomeNames, BlockPos fallback) {
		return k.server.computeOnServer(s -> {
			ServerLevel level = s.overworld();
			var found = level.findClosestBiome3d(
				h -> h.unwrapKey().map(key -> biomeNames.contains(key.identifier().getPath())).orElse(false),
				origin, 1600, 32, 64);
			BlockPos base = found != null ? found.getFirst() : fallback;
			return dryLandNear(level, base.getX(), base.getZ());
		});
	}

	private static BlockPos dryLandNear(TestKit k, int x, int z) {
		return k.server.computeOnServer(s -> dryLandNear(s.overworld(), x, z));
	}

	/** 優先找附近非水／非岩漿的實心陸地格，找不到則退回原座標地表。 */
	private static BlockPos dryLandNear(ServerLevel level, int cx, int cz) {
		for (int r = 0; r <= 24; r += 4) {
			for (int dx = -r; dx <= r; dx += (r == 0 ? 1 : r)) {
				for (int dz = -r; dz <= r; dz += (r == 0 ? 1 : r)) {
					int x = cx + dx, z = cz + dz;
					level.getChunk(x >> 4, z >> 4);
					int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
					BlockPos pos = new BlockPos(x, y, z);
					if (level.getFluidState(pos).isEmpty() && level.getFluidState(pos.below()).isEmpty()
						&& !level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty()) {
						return pos;
					}
				}
			}
		}
		level.getChunk(cx >> 4, cz >> 4);
		return new BlockPos(cx, level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, cx, cz), cz);
	}

	private static String biomeAt(TestKit k, BlockPos pos) {
		return k.server.computeOnServer(s -> {
			ServerLevel level = s.overworld();
			level.getChunk(pos.getX() >> 4, pos.getZ() >> 4);
			return level.getBiome(pos).unwrapKey().map(key -> key.identifier().getPath()).orElse("?");
		});
	}

	private static void spawnAt(TestKit k, int x, int z, EntityType<? extends Mob> type) {
		spawnPatrol(k, x, z, List.of(type));
	}

	/** 在 (x, z) 附近的真實地表生成一組怪(骷髏自動給弓、持久化不消失)。 */
	private static void spawnPatrol(TestKit k, int x, int z, List<EntityType<? extends Mob>> types) {
		int[][] offsets = {{0, 0}, {3, 1}, {-2, 2}, {2, -2}};
		k.onServer(s -> {
			ServerLevel level = s.overworld();
			for (int i = 0; i < types.size(); i++) {
				int sx = x + offsets[i % offsets.length][0];
				int sz = z + offsets[i % offsets.length][1];
				level.getChunk(sx >> 4, sz >> 4);
				int sy = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, sx, sz);
				Mob mob = types.get(i).create(level, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
				if (mob == null) continue;
				mob.snapTo(sx + 0.5, sy, sz + 0.5, 0, 0);
				mob.setPersistenceRequired();
				if (types.get(i) == EntityTypes.SKELETON) {
					mob.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BOW));
				}
				level.addFreshEntity(mob);
			}
		});
		k.ctx.waitTicks(4);
	}

	private static int nearbyHostiles(TestKit k, double radius) {
		var me = k.ctx.computeOnClient(mc -> mc.player.position());
		return k.server.computeOnServer(s -> {
			int n = 0;
			for (var t : List.of(EntityTypes.ZOMBIE, EntityTypes.SKELETON, EntityTypes.CREEPER, EntityTypes.SPIDER)) {
				for (var _ : s.overworld().getEntities(t, x -> x.isAlive() && x.position().distanceTo(me) <= radius)) n++;
			}
			return n;
		});
	}

	private static int visibleHostiles(TestKit k, double radius) {
		return k.ctx.computeOnClient(mc -> {
			var p = mc.player;
			int n = 0;
			for (var e : mc.level.getEntities(p, p.getBoundingBox().inflate(radius), x -> x instanceof Enemy && x.isAlive())) {
				if (e.distanceTo(p) <= radius && p.hasLineOfSight(e)) n++;
			}
			return n;
		});
	}

	private static void reset(TestKit k, BlockPos at) throws Exception {
		k.cmd("kill @e[type=!minecraft:player]");
		k.ai.call(k.ctx, "stop");
		k.waitUntil(20 * 10, mc -> k.agent().reflexes.active() != Reflexes.Kind.RETREAT
			&& k.agent().reflexes.active() != Reflexes.Kind.SELF_DEFENSE);
		k.ctx.runOnClient(mc -> k.agent().danger.clear());
		k.onServer(s -> {
			var p = k.me(s);
			p.setHealth(p.getMaxHealth());
			p.getFoodData().setFoodLevel(20);
			p.getFoodData().setSaturation(5);
		});
		k.clearInventory();
		k.cmd("tp @p " + TestKit.pos(at));
		// 跨生態域長距離傳送後留時間讓客戶端區塊與 Baritone 快取同步
		k.ctx.waitTicks(30);
		k.agent().events.drainAll();
		TestKit.markReset(k);
	}

	private static double horizDist(BlockPos a, BlockPos b) {
		return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
	}

	private static int countOccurrences(String text, String needle) {
		return text.split(java.util.regex.Pattern.quote(needle), -1).length - 1;
	}

	/**
	 * 貼近真實環境連測 1(主世界自然地形)：原版固定種子、normal、自然生怪開啟、跨黃昏(12850 + advance_time true)、
	 * 中途不補血不重給裝，依序跑「移動 → 停工空檔等跨入黑夜自然生怪 → 遭遇反射 → 帶著損耗恢復再移動」。
	 */
	private void realisticOverworldDusk(TestKit k, BlockPos start) throws Exception {
		reset(k, start);
		k.difficulty("normal");
		k.cmd("gamerule spawn_mobs true");
		k.cmd("gamerule spawn_monsters true");
		k.onServer(net.minecraft.server.MinecraftServer::updateMobSpawningFlags);
		k.cmd("gamerule advance_time true");
		k.cmd("time set 12950");
		TestKit.giveIronArmor(k);
		k.give("minecraft:iron_sword", 1);
		k.give("minecraft:shield", 1);
		k.give("minecraft:cooked_beef", 12);
		int mark = mark(k);
		try {
			// 階段 1：黃昏前自然地形移動
			BlockPos mid = dryLandNear(k, start.getX() + 30, start.getZ() + 10);
			var r1 = k.ai.call(k.ctx, "goto", args("x", mid.getX(), "y", mid.getY(), "z", mid.getZ(), "range", 2, "wait_sec", 0));
			check(r1.ok(), "realistic_overworld_dusk 階段 1 goto 應啟動：" + r1.text());
			check(TestKit.waitFor(k, TestKit.ticks(45), () -> !k.agent().tasks.hasActiveTask() || !alive(k)),
				"階段 1 移動逾時");
			check(alive(k), "階段 1 移動應存活");
			check(horizDist(k.myPos(), mid) <= 8, "階段 1 應到達目標附近，實際距離=" + horizDist(k.myPos(), mid));

			// 階段 2：停工空檔，靠 advance_time 跨過日落進入黑夜並等待原版自然生怪(不手動補血裝)
			BlockPos[] naturalTarget = {null};
			boolean nightAndSpawned = TestKit.waitFor(k, TestKit.ticks(55), () -> {
				if (!alive(k)) return true;
				long dayTime = k.server.computeOnServer(s -> s.overworld().getOverworldClockTime() % 24000L);
				if (dayTime < 13200) return false;
				BlockPos near = k.server.computeOnServer(s -> {
					var me = k.me(s);
					net.minecraft.world.entity.Entity surfaceClosest = null, anyClosest = null;
					double bestSurfSq = 96.0 * 96.0, bestAnySq = 128.0 * 128.0;
					for (var e : s.overworld().getEntities(me, me.getBoundingBox().inflate(112, 140, 112), x -> x instanceof Enemy && x.isAlive())) {
						double dSq = e.distanceToSqr(me);
						if (e.getY() >= me.getY() - 8 && dSq < bestSurfSq) {
							bestSurfSq = dSq;
							surfaceClosest = e;
						}
						if (dSq < bestAnySq) {
							bestAnySq = dSq;
							anyClosest = e;
						}
					}
					net.minecraft.world.entity.Entity pick = surfaceClosest != null ? surfaceClosest : anyClosest;
					return pick == null ? null : pick.blockPosition();
				});
				if (near != null) {
					naturalTarget[0] = near;
					return true;
				}
				return false;
			});
			check(alive(k), "跨黃昏空檔期間不該死亡");
			long afterDusk = k.server.computeOnServer(s -> s.overworld().getOverworldClockTime() % 24000L);
			int totalEnemies = k.server.computeOnServer(s -> {
				int n = 0;
				for (var e : s.overworld().getAllEntities()) if (e instanceof Enemy && e.isAlive()) n++;
				return n;
			});
			check(afterDusk >= 13200, "advance_time 應自然推進至黑夜(>=13200)，實際=" + afterDusk);
			check(nightAndSpawned && naturalTarget[0] != null,
				"黑夜停工空檔應自然生出敵對生物(dayTime=" + afterDusk + " totalEnemies=" + totalEnemies + ")");

			// 往自然生出的怪附近推進，讓自衛／撤退／進食反射自然觸發並處理
			var r2 = k.ai.call(k.ctx, "goto", args("x", naturalTarget[0].getX(), "y", naturalTarget[0].getY(),
				"z", naturalTarget[0].getZ(), "range", 4, "wait_sec", 0));
			check(r2.ok(), "階段 2 接近自然生怪應啟動：" + r2.text());
			TestKit.waitFor(k, TestKit.ticks(40), () -> !alive(k)
				|| (!k.agent().tasks.hasActiveTask() && k.agent().reflexes.active() == null
					&& since(k, mark).contains("_start\"")));
			// 再留停工恢復空檔讓任何正在跑的反射(自衛／進食／撤退)完整收尾
			TestKit.waitFor(k, TestKit.ticks(20), () -> !alive(k) || k.agent().reflexes.active() == null);
			check(alive(k), "階段 2 夜間遭遇與恢復應存活");

			// 階段 3：不補血不補裝，帶著損耗回走自然地形
			BlockPos back = dryLandNear(k, start.getX() + 6, start.getZ() + 2);
			var r3 = k.ai.call(k.ctx, "goto", args("x", back.getX(), "y", back.getY(), "z", back.getZ(), "range", 3, "wait_sec", 0));
			check(r3.ok(), "階段 3 回程 goto 應啟動：" + r3.text());
			TestKit.waitFor(k, TestKit.ticks(45), () -> !k.agent().tasks.hasActiveTask() || !alive(k));
			check(alive(k), "階段 3 帶著損耗回程應存活");
			String log = since(k, mark);
			System.out.println("[realistic_overworld_dusk] dayTime=" + afterDusk
				+ " reflexStarts=" + countOccurrences(log, "_start\"")
				+ " hp=" + k.ctx.computeOnClient(mc -> mc.player.getHealth()));
		} finally {
			k.cmd("gamerule advance_time false");
			k.cmd("time set 18000");
		}
	}

	/**
	 * 貼近真實環境連測 2(自然水域上岸 ＋ 洞穴明暗落差隧道 ＋ 連鎖短引信 TNT)：
	 * 三個階段連續執行、不重設血量與裝備，驗證真實水岸上岸、黑暗落差挖隧道插火把、以及連鎖短引信 TNT 閃避／掩體。
	 */
	private void realisticWaterCaveTnt(TestKit k, BlockPos spawn) throws Exception {
		BlockPos[] waterAndShore = findNaturalWaterShore(k, spawn);
		check(waterAndShore != null, "原版種子應找得到自然水域與乾岸");
		BlockPos waterPos = waterAndShore[0];
		BlockPos dryShore = waterAndShore[1];
		reset(k, waterPos);
		k.difficulty("normal");
		k.cmd("time set 6000");
		k.cmd("gamerule spawn_monsters true");
		k.cmd("gamerule mob_griefing true");
		TestKit.giveIronArmor(k);
		k.give("minecraft:iron_sword", 1);
		k.give("minecraft:shield", 1);
		k.give("minecraft:iron_pickaxe", 1);
		k.give("minecraft:torch", 24);
		k.give("minecraft:cobblestone", 24);
		k.give("minecraft:cooked_beef", 16);
		try {
			// 階段 2a：自然水域上岸
			var rShore = k.ai.call(k.ctx, "goto", args("x", dryShore.getX(), "y", dryShore.getY(), "z", dryShore.getZ(), "range", 2, "wait_sec", 0));
			check(rShore.ok(), "自然水域上岸 goto 應啟動：" + rShore.text());
			check(TestKit.waitFor(k, TestKit.ticks(45), () -> !k.agent().tasks.hasActiveTask() || !alive(k)),
				"自然水域上岸逾時");
			check(alive(k), "自然水域上岸應存活");
			boolean onDryLand = k.ctx.computeOnClient(mc -> !mc.player.isInWater());
			check(onDryLand && horizDist(k.myPos(), dryShore) <= 5,
				"應上到自然乾岸，實際 pos=" + k.myPos().toShortString() + " inWater=" + !onDryLand);

			// 階段 2b：直接帶著 2a 狀態進入下方自然岩層黑暗洞穴(明暗落差 + 階梯向下挖隧道並自動插火把)
			BlockPos caveStart = new BlockPos(dryShore.getX(), Math.max(24, dryShore.getY() - 16), dryShore.getZ());
			k.onServer(s -> {
				ServerLevel lvl = s.overworld();
				// 清出 3×3×3 封閉起點室並確保階梯路徑四周與下方為實心岩石(天空光 0、方塊光 0，不被隨機水袋中斷)
				for (BlockPos p : BlockPos.betweenClosed(caveStart.offset(-2, -12, -2), caveStart.offset(14, 4, 2))) {
					if (p.getX() >= caveStart.getX() - 1 && p.getX() <= caveStart.getX() + 1
						&& p.getY() >= caveStart.getY() && p.getY() <= caveStart.getY() + 2
						&& p.getZ() >= caveStart.getZ() - 1 && p.getZ() <= caveStart.getZ() + 1) {
						lvl.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
					} else if (lvl.getBlockState(p).isAir() || !lvl.getFluidState(p).isEmpty()) {
						lvl.setBlock(p, Blocks.STONE.defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
					}
				}
			});
			k.cmd("tp @p " + TestKit.pos(caveStart));
			k.ctx.waitTicks(12);
			int darkLight = k.server.computeOnServer(s -> s.overworld().getBrightness(LightLayer.BLOCK, caveStart)
				+ s.overworld().getBrightness(LightLayer.SKY, caveStart));
			check(darkLight == 0, "洞穴隧道起點應完全黑暗(light=0)，實際=" + darkLight);
			k.agent().events.drainAll();
			var rTunnel = k.ai.call(k.ctx, "dig_tunnel", args("mode", "stairs_down", "direction", "east", "length", 8, "torch_every", 3, "wait_sec", 0));
			check(rTunnel.ok(), "洞穴階梯隧道 dig_tunnel 應啟動：" + rTunnel.text());
			check(TestKit.waitFor(k, TestKit.ticks(75), () -> !k.agent().tasks.hasActiveTask() || !alive(k)),
				"洞穴階梯隧道逾時");
			String tunnelEvents = k.ai.call(k.ctx, "wait_events", args("max_wait_sec", 1)).text();
			check(alive(k), "洞穴隧道階段應存活：" + tunnelEvents);
			int torchesPlaced = k.server.computeOnServer(s -> {
				ServerLevel lvl = s.overworld();
				int n = 0;
				for (BlockPos p : BlockPos.betweenClosed(caveStart.offset(-1, -12, -2), caveStart.offset(12, 3, 2))) {
					if (lvl.getBlockState(p).is(Blocks.TORCH) || lvl.getBlockState(p).is(Blocks.WALL_TORCH)) n++;
				}
				return n;
			});
			check(torchesPlaced >= 1, "黑暗洞穴隧道應自動插火把，實際火把數=" + torchesPlaced + " events=" + tunnelEvents);

			// 階段 2c：帶著 2b 狀態回到自然地面，點燃連鎖短引信 TNT(主 TNT 炸開相鄰 TNT 產生 10–29 tick 短引信)
			k.cmd("tp @p " + TestKit.pos(dryShore));
			k.ctx.waitTicks(10);
			int tntMark = mark(k);
			k.onServer(s -> {
				ServerLevel lvl = s.overworld();
				// 在旁留一根天然石柱作掩體，對面放主 TNT(fuse=35)與待連鎖的副 TNT 方塊
				BlockPos pillar = dryShore.offset(3, 0, 0);
				lvl.setBlock(pillar, Blocks.COBBLESTONE.defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
				lvl.setBlock(pillar.above(), Blocks.COBBLESTONE.defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
				BlockPos chainBlock = dryShore.offset(-2, 0, 0);
				lvl.setBlock(chainBlock, Blocks.TNT.defaultBlockState(), Block.UPDATE_ALL, Block.UPDATE_LIMIT);
				PrimedTnt primary = new PrimedTnt(lvl, dryShore.getX() - 2.5, dryShore.getY() + 0.5, dryShore.getZ() + 0.5, null);
				primary.setFuse(35);
				lvl.addFreshEntity(primary);
			});
			boolean[] sawShortFuse = {false};
			TestKit.waitFor(k, TestKit.ticks(10), () -> {
				if (!alive(k)) return true;
				boolean shortFound = k.server.computeOnServer(s -> {
					for (PrimedTnt t : s.overworld().getEntitiesOfClass(PrimedTnt.class, new AABB(dryShore).inflate(16))) {
						if (t.getFuse() <= 30) return true;
					}
					return false;
				});
				if (shortFound) sawShortFuse[0] = true;
				return false;
			});
			String tntLog = since(k, tntMark);
			check(alive(k), "連鎖短引信 TNT 後應存活：" + tntLog);
			check(tntLog.contains("blast_avoid_start"), "點燃 TNT 應觸發 blast_avoid：" + tntLog);
			check(sawShortFuse[0], "應確實觀察到主 TNT 連鎖點燃出短引信 TNT");
			System.out.println("[realistic_water_cave_tnt] water=" + waterPos.toShortString()
				+ " shore=" + dryShore.toShortString() + " torches=" + torchesPlaced
				+ " hp=" + k.ctx.computeOnClient(mc -> mc.player.getHealth()));
		} finally {
			k.cmd("gamerule mob_griefing false");
			k.cmd("time set 18000");
		}
	}

	/** 在原版地形中找一處深水(至少 2 格深)與 6–12 格內的自然乾岸，回傳 {waterPos, dryShore}。 */
	private static BlockPos[] findNaturalWaterShore(TestKit k, BlockPos origin) {
		return k.server.computeOnServer(s -> {
			ServerLevel lvl = s.overworld();
			for (int r = 8; r <= 240; r += 8) {
				for (int dx = -r; dx <= r; dx += 8) {
					for (int dz = -r; dz <= r; dz += 8) {
						if (Math.abs(dx) != r && Math.abs(dz) != r) continue;
						int x = origin.getX() + dx, z = origin.getZ() + dz;
						lvl.getChunk(x >> 4, z >> 4);
						int topY = lvl.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
						BlockPos water = new BlockPos(x, topY, z);
						if (!lvl.getBlockState(water).is(Blocks.WATER) || !lvl.getBlockState(water.below()).is(Blocks.WATER)
							|| !lvl.getBlockState(water.above()).isAir()) continue;
						for (int[] dir : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
							for (int d = 6; d <= 12; d++) {
								int sx = x + dir[0] * d, sz = z + dir[1] * d;
								lvl.getChunk(sx >> 4, sz >> 4);
								int sy = lvl.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, sx, sz);
								BlockPos shore = new BlockPos(sx, sy, sz);
								if (Math.abs(sy - topY) <= 4
									&& lvl.getFluidState(shore).isEmpty()
									&& lvl.getFluidState(shore.below()).isEmpty()
									&& !lvl.getBlockState(shore.below()).getCollisionShape(lvl, shore.below()).isEmpty()
									&& lvl.getBlockState(shore).getCollisionShape(lvl, shore).isEmpty()
									&& lvl.getBlockState(shore.above()).getCollisionShape(lvl, shore.above()).isEmpty()) {
									return new BlockPos[]{water, shore};
								}
							}
						}
					}
				}
			}
			return null;
		});
	}
}
