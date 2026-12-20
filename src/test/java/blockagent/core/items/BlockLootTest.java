package blockagent.core.items;

import blockagent.core.VanillaData;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 原版方塊掉落表(26.3 客戶端 jar)的判讀：可能掉什麼、一定掉什麼、至少幾個。 */
class BlockLootTest {
	private static final BlockLoot.Tool HAND = BlockLoot.Tool.BARE_HAND;
	private static final BlockLoot.Tool PICKAXE = new BlockLoot.Tool("minecraft:iron_pickaxe", Map.of());
	private static final BlockLoot.Tool SILK_PICKAXE = new BlockLoot.Tool("minecraft:iron_pickaxe", Map.of("minecraft:silk_touch", 1));
	private static final BlockLoot.Tool SHEARS = new BlockLoot.Tool("minecraft:shears", Map.of());
	private static BlockLoot loot;

	@BeforeAll
	static void load() throws Exception {
		loot = VanillaData.blockLootFromClasspath(BlockLootTest.class.getClassLoader());
	}

	private static BlockLoot.Drops drops(String block, Map<String, String> state, BlockLoot.Tool tool) {
		return loot.drops("minecraft:" + block, state, tool).orElseThrow(() -> new AssertionError("沒有掉落表：" + block));
	}

	@Test
	void grassBlockDropsDirtUnlessSilkTouched() {
		assertEquals(Map.of("minecraft:dirt", 1), drops("grass_block", Map.of("snowy", "false"), HAND).guaranteed());
		assertEquals(Set.of("minecraft:dirt"), drops("grass_block", null, BlockLoot.Tool.unknown(false)).possible());
		assertEquals(Map.of("minecraft:grass_block", 1), drops("grass_block", Map.of("snowy", "false"), SILK_PICKAXE).guaranteed());
	}

	@Test
	void shortGrassDropsSeedsByChanceAndItselfOnlyToShears() {
		BlockLoot.Drops hand = drops("short_grass", Map.of(), HAND);
		assertEquals(Set.of("minecraft:wheat_seeds"), hand.possible());
		assertEquals(Map.of(), hand.guaranteed(), "種子 1/8 的機率，不算一定掉");
		assertEquals(Map.of("minecraft:short_grass", 1), drops("short_grass", Map.of(), SHEARS).guaranteed());
		assertEquals(Set.of("minecraft:short_grass", "minecraft:wheat_seeds"), drops("short_grass", null, BlockLoot.Tool.unknown(false)).possible());
	}

	@Test
	void stoneGivesCobblestoneAndGlassNothingWithoutSilkTouch() {
		assertEquals(Map.of("minecraft:cobblestone", 1), drops("stone", Map.of(), PICKAXE).guaranteed());
		assertEquals(Map.of("minecraft:stone", 1), drops("stone", Map.of(), SILK_PICKAXE).guaranteed());
		assertEquals(Set.of(), drops("glass", Map.of(), PICKAXE).possible());
		assertEquals(Map.of("minecraft:glass", 1), drops("glass", Map.of(), SILK_PICKAXE).guaranteed());
	}

	@Test
	void theBlockStateDecidesCountAndWhichHalfDrops() {
		assertEquals(Map.of("minecraft:oak_slab", 2), drops("oak_slab", Map.of("type", "double", "waterlogged", "false"), HAND).guaranteed());
		assertEquals(Map.of("minecraft:oak_slab", 1), drops("oak_slab", Map.of("type", "bottom", "waterlogged", "false"), HAND).guaranteed());
		assertEquals(Map.of("minecraft:oak_door", 1), drops("oak_door", Map.of("half", "lower"), HAND).guaranteed());
		assertEquals(Map.of(), drops("oak_door", Map.of("half", "upper"), HAND).guaranteed());
		assertEquals(Set.of("minecraft:oak_door"), drops("oak_door", null, HAND).possible(), "不知道哪一半：可能掉");
		assertEquals(Map.of("minecraft:snowball", 3), drops("snow", Map.of("layers", "3"), HAND).guaranteed());
		assertEquals(Map.of("minecraft:flower_pot", 1, "minecraft:poppy", 1), drops("potted_poppy", Map.of(), HAND).guaranteed());
	}

	@Test
	void chancesAndFortune() {
		BlockLoot.Drops gravel = drops("gravel", Map.of(), HAND);
		assertEquals(Set.of("minecraft:flint", "minecraft:gravel"), gravel.possible());
		assertEquals(Map.of(), gravel.guaranteed(), "前面的燧石看運氣，礫石也不一定");
		// 時運 III 的燧石機率是 1(table_bonus 的最後一格)
		BlockLoot.Tool fortune = new BlockLoot.Tool("minecraft:iron_shovel", Map.of("minecraft:fortune", 3));
		assertEquals(Map.of("minecraft:flint", 1), drops("gravel", Map.of(), fortune).guaranteed());
		BlockLoot.Drops leaves = drops("oak_leaves", Map.of(), HAND);
		assertEquals(Set.of("minecraft:oak_sapling", "minecraft:stick", "minecraft:apple"), leaves.possible());
		assertEquals(Map.of(), leaves.guaranteed());
		assertEquals(Map.of("minecraft:oak_leaves", 1), drops("oak_leaves", Map.of(), SHEARS).guaranteed());
	}

	@Test
	void oresGiveAtLeastTheirBaseCount() {
		assertEquals(Map.of("minecraft:raw_iron", 1), drops("iron_ore", Map.of(), PICKAXE).guaranteed());
		// 青金石 set_count uniform 4..9
		assertEquals(Map.of("minecraft:lapis_lazuli", 4), drops("lapis_ore", Map.of(), PICKAXE).guaranteed());
		assertEquals(Map.of("minecraft:amethyst_shard", 4), drops("amethyst_cluster", Map.of(), PICKAXE).guaranteed());
	}

	/** 依據：26.3 的方塊掉落表裡出現的條件、項目與修改種類都是 {@link BlockLoot} 認得的，每一張都判讀得完。 */
	@Test
	void everyVanillaTableUsesOnlyKnownKinds() throws Exception {
		Set<String> conditions = new TreeSet<>();
		Set<String> entries = new TreeSet<>();
		Set<String> modifiers = new TreeSet<>();
		int tables = 0;
		try (ZipFile z = new ZipFile(jar().toFile())) {
			var en = z.entries();
			while (en.hasMoreElements()) {
				ZipEntry e = en.nextElement();
				String n = e.getName();
				if (!n.startsWith("data/minecraft/loot_table/blocks/") || !n.endsWith(".json")) continue;
				tables++;
				try (InputStream in = z.getInputStream(e)) {
					walk(JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)), conditions, entries, modifiers);
				}
				String block = "minecraft:" + n.substring("data/minecraft/loot_table/blocks/".length(), n.length() - 5);
				assertTrue(loot.drops(block, Map.of(), PICKAXE).isPresent(), block);
				assertTrue(loot.drops(block, null, BlockLoot.Tool.unknown(true)).isPresent(), block);
			}
		}
		assertEquals(1201, tables);
		assertEquals(Set.of("minecraft:all_of", "minecraft:any_of", "minecraft:entity_properties", "minecraft:inverted", "minecraft:location_check",
			"minecraft:match_block", "minecraft:match_tool", "minecraft:random_chance", "minecraft:survives_explosion", "minecraft:table_bonus",
			"minecraft:tool/can_shear", "minecraft:tool/can_silk_touch"), conditions);
		assertEquals(Set.of("minecraft:alternatives", "minecraft:dynamic", "minecraft:item"), entries);
		assertEquals(Set.of("minecraft:apply_bonus", "minecraft:copy_components", "minecraft:copy_state", "minecraft:explosion_decay",
			"minecraft:limit_count", "minecraft:set_count"), modifiers);
	}

	private static void walk(JsonElement v, Set<String> conditions, Set<String> entries, Set<String> modifiers) {
		if (v.isJsonArray()) {
			for (JsonElement e : v.getAsJsonArray()) walk(e, conditions, entries, modifiers);
			return;
		}
		if (!v.isJsonObject()) return;
		JsonObject o = v.getAsJsonObject();
		for (String key : new String[] {"condition", "term", "terms"}) {
			if (!o.has(key)) continue;
			JsonElement c = o.get(key);
			for (JsonElement one : c.isJsonArray() ? c.getAsJsonArray().asList() : java.util.List.of(c)) {
				conditions.add(one.isJsonPrimitive() ? one.getAsString() : one.getAsJsonObject().get("type").getAsString());
			}
		}
		if (o.has("entries")) o.getAsJsonArray("entries").forEach(e -> entries.add(e.getAsJsonObject().get("type").getAsString()));
		if (o.has("children")) o.getAsJsonArray("children").forEach(e -> entries.add(e.getAsJsonObject().get("type").getAsString()));
		if (o.has("modifier")) {
			JsonElement m = o.get("modifier");
			for (JsonElement one : m.isJsonArray() ? m.getAsJsonArray().asList() : java.util.List.of(m)) {
				modifiers.add(one.getAsJsonObject().get("type").getAsString());
			}
		}
		for (Map.Entry<String, JsonElement> e : o.entrySet()) walk(e.getValue(), conditions, entries, modifiers);
	}

	private static Path jar() throws Exception {
		String spec = BlockLootTest.class.getClassLoader().getResource("data/minecraft/recipe/stone_pickaxe.json").getFile();
		return Path.of(new URI(spec.substring(0, spec.indexOf("!/"))));
	}
}
