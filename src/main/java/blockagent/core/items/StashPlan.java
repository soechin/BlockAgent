package blockagent.core.items;


import blockagent.core.Survival;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 背包一次分類存進箱子(deposit)的純邏輯：哪些是隨身物品不存、物品屬於哪一類，以及每種物品分到哪個箱子。
 * 依物品 id 分類，依物品與元件判斷堆疊相容性。
 */
public final class StashPlan {
	private StashPlan() {
	}

	/** 預設不存的隨身物品種類。 */
	public enum Carry {TOOL, WEAPON, ARMOR, FOOD, LIGHT, KIT}

	/** 從物品元件讀出來的特徵：有 {@code TOOL}、武器類元件、穿在人身上的護甲(含鞘翅)、{@code FOOD}。 */
	public record Traits(boolean tool, boolean weapon, boolean armor, boolean food) {
		public static final Traits NONE = new Traits(false, false, false, false);
	}

	/** 沒有 {@code TOOL} 元件但隨身帶著用的工具。 */
	static final Set<String> TOOL_IDS = Set.of("flint_and_steel", "fishing_rod", "shears", "brush", "spyglass", "compass",
		"recovery_compass", "clock", "map", "filled_map", "lead", "bucket", "water_bucket", "carrot_on_a_stick",
		"warped_fungus_on_a_stick");
	/** 沒有武器類元件的武器與盾牌。 */
	static final Set<String> WEAPON_IDS = Set.of("bow", "crossbow", "trident", "mace", "shield");
	/** 照明。 */
	static final Set<String> LIGHT_IDS = Set.of("torch", "soul_torch", "copper_torch");
	/** 保命與移動用品；床(id 以 {@code _bed} 結尾)也算。 */
	static final Set<String> KIT_IDS = Set.of("totem_of_undying", "ender_pearl", "milk_bucket", "potion", "splash_potion",
		"lingering_potion");

	/**
	 * 預設隨身物品的種類；不是隨身物品回傳 null。武器先於工具判斷(劍同時有 {@code TOOL} 元件)；
	 * 食物用 {@link Survival#BAD_FOOD} 排除不吃的(腐肉、蜘蛛眼…)，那些照一般物品存。
	 */
	public static Carry carry(String id, Traits t) {
		if (t.armor()) return Carry.ARMOR;
		if (t.weapon() || WEAPON_IDS.contains(id) || id.endsWith("arrow")) return Carry.WEAPON;
		if (t.tool() || TOOL_IDS.contains(id)) return Carry.TOOL;
		if (t.food() && !Survival.BAD_FOOD.contains(id)) return Carry.FOOD;
		if (LIGHT_IDS.contains(id)) return Carry.LIGHT;
		if (KIT_IDS.contains(id) || id.endsWith("_bed")) return Carry.KIT;
		return null;
	}

	// ---- 物品種類 ----

	static final String MINERALS = "minerals", STONE = "stone", WOOD = "wood", FARM = "farm", MOB_DROPS = "mob_drops";

	private static final Set<String> MINERAL_IDS = Set.of("coal", "charcoal", "diamond", "emerald", "lapis_lazuli", "redstone",
		"quartz", "amethyst_shard", "netherite_scrap", "ancient_debris", "glowstone_dust", "flint");
	/** {@code <名稱>_block} 是礦物壓縮成的方塊。 */
	private static final Set<String> MINERAL_BLOCK_BASES = Set.of("coal", "iron", "gold", "copper", "diamond", "emerald", "lapis",
		"redstone", "netherite", "quartz", "amethyst");
	private static final Set<String> STONE_IDS = Set.of("stone", "cobblestone", "mossy_cobblestone", "cobbled_deepslate", "deepslate",
		"granite", "diorite", "andesite", "tuff", "calcite", "dripstone_block", "pointed_dripstone", "dirt", "coarse_dirt",
		"rooted_dirt", "grass_block", "mud", "clay", "clay_ball", "gravel", "sand", "red_sand", "sandstone", "red_sandstone",
		"netherrack", "blackstone", "basalt", "smooth_basalt", "end_stone", "soul_sand", "soul_soil", "obsidian", "crying_obsidian",
		"magma_block", "moss_block", "terracotta", "ice", "packed_ice", "snow_block");
	private static final Set<String> FARM_IDS = Set.of("wheat", "sugar_cane", "bamboo", "cactus", "pumpkin", "carved_pumpkin",
		"melon", "melon_slice", "cocoa_beans", "nether_wart", "kelp", "dried_kelp", "dried_kelp_block", "hay_block", "egg",
		"sweet_berries", "glow_berries", "carrot", "potato", "beetroot", "apple", "brown_mushroom", "red_mushroom", "vine",
		"lily_pad", "sea_pickle", "sugar", "paper", "honeycomb");
	private static final Set<String> MOB_IDS = Set.of("rotten_flesh", "bone", "bone_meal", "string", "spider_eye", "gunpowder",
		"slime_ball", "leather", "feather", "ink_sac", "glow_ink_sac", "phantom_membrane", "blaze_rod", "blaze_powder", "breeze_rod",
		"ghast_tear", "magma_cream", "prismarine_shard", "prismarine_crystals", "rabbit_hide", "rabbit_foot", "turtle_scute",
		"armadillo_scute", "shulker_shell", "nautilus_shell", "ender_pearl", "ender_eye");

	/** 物品屬於哪一類(礦物、石頭泥土、木頭、農作、怪物掉落)；歸不了類回傳 null。 */
	public static String category(String id) {
		if (MINERAL_IDS.contains(id) || id.endsWith("_ore") || id.startsWith("raw_") || id.endsWith("_ingot") || id.endsWith("_nugget")
			|| (id.endsWith("_block") && MINERAL_BLOCK_BASES.contains(id.substring(0, id.length() - "_block".length())))) {
			return MINERALS;
		}
		if (STONE_IDS.contains(id)) return STONE;
		if (id.endsWith("_log") || id.endsWith("_wood") || id.endsWith("_planks") || id.endsWith("_stem") || id.endsWith("_hyphae")
			|| id.endsWith("_sapling") || id.endsWith("_leaves") || id.startsWith("stripped_") || id.equals("stick")
			|| id.equals("mangrove_propagule") || id.equals("bamboo_block")) {
			return WOOD;
		}
		if (FARM_IDS.contains(id) || id.endsWith("_seeds")) return FARM;
		if (MOB_IDS.contains(id)) return MOB_DROPS;
		return null;
	}

	// ---- 分配 ----

	/** 物品 id 與遊戲端提供的不可變元件識別；相同鍵的物品才能疊在一起。 */
	public record StackKey(String id, Object components) {
	}

	/** 每個物品 id 的數量、每種相容堆疊剩餘容量、空格數。 */
	public record ChestView(Map<String, Integer> counts, Map<StackKey, Integer> room, int free) {
		public ChestView {
			counts = Map.copyOf(counts);
			room = Map.copyOf(room);
		}
	}

	/** 要存的同一種相容堆疊：物品鍵、數量、一格最多疊幾個。 */
	public record Load(StackKey key, int count, int maxStack) {
		public String id() {
			return key.id();
		}
	}

	/** 每個箱子(與 {@code chests} 同順序)要放的物品與數量，和哪裡都放不下的。 */
	public record Plan(List<Map<StackKey, Integer>> perChest, Map<StackKey, Integer> unplaced) {
		public boolean isEmpty() {
			return perChest.stream().allMatch(Map::isEmpty);
		}
	}

	/**
	 * 分配規則，依序：
	 * <ol>
	 *   <li>放回已經有這種物品的箱子(有最多的先)。</li>
	 *   <li>放進已有同一類物品的箱子(同類最多的先；這次分進去的也算，新的一類會集中在同一個箱子)。</li>
	 *   <li>放進空格最多的箱子。</li>
	 * </ol>
	 * 第 1 步先替全部物品做完，避免別的物品先佔掉它原本那箱的空格；同分時照 {@code chests} 的順序(近的先)。
	 */
	public static Plan plan(List<ChestView> chests, List<Load> loads) {
		int n = chests.size();
		int[] free = new int[n];
		List<Map<StackKey, Integer>> room = new ArrayList<>(n), out = new ArrayList<>(n);
		List<Map<String, Integer>> counts = new ArrayList<>(n);
		for (ChestView c : chests) {
			free[out.size()] = c.free();
			room.add(new HashMap<>(c.room()));
			counts.add(new HashMap<>(c.counts()));
			out.add(new LinkedHashMap<>());
		}
		Map<StackKey, Integer> left = new LinkedHashMap<>();
		for (Load l : loads) if (l.count() > 0) left.merge(l.key(), l.count(), Integer::sum);
		Map<StackKey, Integer> stackOf = new HashMap<>();
		for (Load l : loads) stackOf.putIfAbsent(l.key(), Math.max(1, l.maxStack()));

		for (StackKey key : List.copyOf(left.keySet())) {
			List<Integer> order = byScore(n, i -> counts.get(i).getOrDefault(key.id(), 0));
			fill(key, order, left, stackOf.get(key), free, room, counts, out);
		}
		for (StackKey key : List.copyOf(left.keySet())) {
			String cat = category(key.id());
			if (cat != null) {
				List<Integer> order = byScore(n, i -> categoryCount(counts.get(i), cat));
				fill(key, order, left, stackOf.get(key), free, room, counts, out);
			}
			if (!left.containsKey(key)) continue;
			List<Integer> order = byScore(n, i -> free[i]);
			fill(key, order, left, stackOf.get(key), free, room, counts, out);
		}
		List<Map<StackKey, Integer>> perChest = new ArrayList<>(n);
		// 保留照背包順序分配的先後：任務照這個順序放，回報的物品順序才每次一樣
		for (Map<StackKey, Integer> m : out) perChest.add(Collections.unmodifiableMap(m));
		return new Plan(List.copyOf(perChest), Collections.unmodifiableMap(left));
	}

	/** 分數 &gt; 0 的箱子，分數高的先、同分照原順序。 */
	private static List<Integer> byScore(int n, java.util.function.IntUnaryOperator score) {
		List<Integer> order = new ArrayList<>();
		for (int i = 0; i < n; i++) if (score.applyAsInt(i) > 0) order.add(i);
		order.sort(Comparator.comparingInt((Integer i) -> -score.applyAsInt(i)).thenComparingInt(i -> i));
		return order;
	}

	private static int categoryCount(Map<String, Integer> counts, String cat) {
		int sum = 0;
		for (var e : counts.entrySet()) if (cat.equals(category(e.getKey()))) sum += e.getValue();
		return sum;
	}

	/** 照順序把物品塞進箱子：先補相容的未滿堆疊，再用空格。 */
	private static void fill(StackKey key, List<Integer> order, Map<StackKey, Integer> left, int maxStack, int[] free,
							 List<Map<StackKey, Integer>> room, List<Map<String, Integer>> counts, List<Map<StackKey, Integer>> out) {
		for (int i : order) {
			int want = left.getOrDefault(key, 0);
			if (want <= 0) break;
			int partial = maxStack > 1 ? room.get(i).getOrDefault(key, 0) : 0;
			int fromRoom = Math.min(want, partial);
			int slots = Math.min(free[i], ceilDiv(want - fromRoom, maxStack));
			int fromSlots = Math.min(want - fromRoom, slots * maxStack);
			int take = fromRoom + fromSlots;
			if (take <= 0) continue;
			free[i] -= slots;
			room.get(i).put(key, partial - fromRoom + slots * maxStack - fromSlots);
			counts.get(i).merge(key.id(), take, Integer::sum);
			out.get(i).merge(key, take, Integer::sum);
			if (want - take > 0) left.put(key, want - take);
			else left.remove(key);
		}
	}

	private static int ceilDiv(int a, int b) {
		return a <= 0 ? 0 : (a + b - 1) / b;
	}
}
