package blockagent.core;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 用 26.3 jar 內建的原版配方測試事前檢查(docs/SPEC.md S4.4、T11(a))。 */
class RecipesTest {
	static VanillaData data;
	static Recipes recipes;

	@BeforeAll
	static void load() throws Exception {
		data = VanillaData.fromClasspath(RecipesTest.class.getClassLoader());
		recipes = data.recipes();
	}

	@Test
	void loadsVanillaRecipes() {
		assertTrue(data.recipeCount() > 2000, "應該載入原版配方：" + data.recipeCount());
		assertFalse(recipes.craftingRecipesFor("stone_pickaxe").isEmpty());
		assertEquals("minecraft:iron_ingot", recipes.smeltingFor("raw_iron").result());
		assertTrue(data.itemTag("minecraft:planks").contains("minecraft:oak_planks"));
		assertTrue(data.itemTag("minecraft:logs").contains("minecraft:oak_log"), "tag 裡的 tag 要展開");
	}

	@Test
	void stonePickaxeMissingCobblestone() {
		// T11(a)：背包只有木板和木棍
		var plan = recipes.planCraft("stone_pickaxe", 1, Map.of("minecraft:oak_planks", 8, "minecraft:stick", 4), false);
		assertFalse(plan.ok());
		assertEquals(Map.of("cobblestone|#stone_tool_materials", 3), plan.missing());
	}

	@Test
	void stonePickaxeWithTableFromPlanks() {
		var plan = recipes.planCraft("stone_pickaxe", 1,
			Map.of("minecraft:oak_planks", 4, "minecraft:stick", 2, "minecraft:cobblestone", 3), false);
		assertTrue(plan.ok(), plan.missing().toString());
		assertTrue(plan.needsTable());
		assertTrue(plan.placesTable());
		assertEquals("minecraft:crafting_table", plan.steps().get(0).recipe().result());
		assertEquals("minecraft:stone_pickaxe", plan.steps().getLast().recipe().result());
	}

	@Test
	void tableFromLogsWhenNoPlanks() {
		var plan = recipes.planCraft("stone_pickaxe", 1,
			Map.of("minecraft:oak_log", 1, "minecraft:stick", 2, "minecraft:cobblestone", 3), false);
		assertTrue(plan.ok(), plan.missing().toString());
		assertEquals("minecraft:oak_planks", plan.steps().get(0).recipe().result());
		assertEquals("minecraft:crafting_table", plan.steps().get(1).recipe().result());
	}

	@Test
	void noTableNeededWhenNearby() {
		var plan = recipes.planCraft("stone_pickaxe", 1,
			Map.of("minecraft:stick", 2, "minecraft:cobblestone", 3), true);
		assertTrue(plan.ok());
		assertFalse(plan.placesTable());
		assertEquals(1, plan.steps().size());
	}

	@Test
	void sticksDoNotNeedTableAndMissingSticksAreReported() {
		var sticks = recipes.planCraft("stick", 8, Map.of("minecraft:birch_planks", 4), false);
		assertTrue(sticks.ok());
		assertFalse(sticks.needsTable());
		assertEquals(2, sticks.steps().getFirst().crafts());

		// 「單一目標」：缺木棍不會自動去做，只回報
		var pick = recipes.planCraft("stone_pickaxe", 1, Map.of("minecraft:cobblestone", 3, "minecraft:oak_planks", 10), true);
		assertEquals(Map.of("stick", 2), pick.missing());
	}

	@Test
	void whiteBedReportsMissingPlanksNotDye() {
		// 試玩時：3 個白羊毛、木板不夠，卻回報缺 white_dye 和別色的床(挑到 dye_white_bed)
		var plan = recipes.planCraft("white_bed", 1, Map.of("minecraft:white_wool", 3, "minecraft:oak_planks", 1), true);
		assertEquals(Map.of("oak_planks|#planks", 2), plan.missing());
		assertEquals("minecraft:white_bed", plan.steps().getLast().recipe().id());

		// 染色配方缺得比較少(2 vs 3)也一樣報主要配方
		var none = recipes.planCraft("white_bed", 1, Map.of("minecraft:white_wool", 3), true);
		assertEquals(Map.of("oak_planks|#planks", 3), none.missing());
	}

	@Test
	void primaryRecipeTriedBeforeDyeRecipe() {
		// 兩種做法都夠時，不要把別色的床拿去染
		var plan = recipes.planCraft("white_bed", 1, Map.of("minecraft:white_wool", 3, "minecraft:oak_planks", 3,
			"minecraft:white_dye", 1, "minecraft:orange_bed", 1), true);
		assertTrue(plan.ok());
		assertEquals("minecraft:white_bed", plan.steps().getLast().recipe().id());

		// 只有染色的材料時，還是可以用染色配方
		var dye = recipes.planCraft("white_bed", 1, Map.of("minecraft:white_dye", 1, "minecraft:orange_bed", 1), true);
		assertTrue(dye.ok(), dye.missing().toString());
		assertEquals("minecraft:dye_white_bed", dye.steps().getLast().recipe().id());
	}

	/** R13：需要工作台又缺料時，工作台缺的木板要另外標註 (for_crafting_table)，不和成品木板混在一起。 */
	@Test
	void woodenPickaxeSeparatesCraftingTableMissingPlanks() {
		var plan = recipes.planCraft("wooden_pickaxe", 1, Map.of(), false);
		assertFalse(plan.ok());
		assertEquals(3, plan.missing().get("oak_planks|#wooden_tool_materials"));
		assertEquals(2, plan.missing().get("stick"));
		assertEquals(4, plan.missing().get("oak_planks|#planks(for_crafting_table)"));
		assertEquals(3, plan.missing().size());
	}

	@Test
	void whiteWoolPrefersStringOverDye() {
		var empty = recipes.planCraft("white_wool", 1, Map.of(), false);
		assertFalse(empty.ok());
		assertEquals(Map.of("string", 4), empty.missing());
		assertEquals("minecraft:white_wool_from_string", empty.steps().getLast().recipe().id());

		var fromString = recipes.planCraft("white_wool", 1, Map.of("minecraft:string", 4), false);
		assertTrue(fromString.ok(), fromString.missing().toString());
		assertEquals("minecraft:white_wool_from_string", fromString.steps().getLast().recipe().id());

		var fromDye = recipes.planCraft("white_wool", 1, Map.of("minecraft:orange_wool", 1, "minecraft:white_dye", 1), false);
		assertTrue(fromDye.ok(), fromDye.missing().toString());
		assertEquals("minecraft:dye_white_wool", fromDye.steps().getLast().recipe().id());
	}

	@Test
	void fuelTable() {
		assertEquals(1600, Recipes.burnTicks("coal", true));
		assertEquals(300, Recipes.burnTicks("spruce_log", true));
		assertEquals(300, Recipes.burnTicks("oak_planks", true));
		assertEquals(150, Recipes.burnTicks("spruce_slab", true));
		assertEquals(100, Recipes.burnTicks("stick", true));
		assertEquals(50, Recipes.burnTicks("bamboo", true));
		assertEquals(200, Recipes.burnTicks("wooden_pickaxe", true));
		assertEquals(0, Recipes.burnTicks("dirt", false));
	}

	@Test
	void loadsBlastingAndSmokingRecipesAndFurnacePriority() {
		assertTrue(recipes.blastingRecipeCount() >= 20, "應載入高爐配方：" + recipes.blastingRecipeCount());
		assertTrue(recipes.smokingRecipeCount() >= 8, "應載入煙燻爐配方：" + recipes.smokingRecipeCount());
		assertEquals("minecraft:iron_ingot", recipes.blastingFor("raw_iron").result());
		assertEquals("minecraft:cooked_beef", recipes.smokingFor("beef").result());

		assertEquals(java.util.List.of(Recipes.FurnaceKind.BLAST_FURNACE, Recipes.FurnaceKind.FURNACE),
			recipes.supportedFurnaces("raw_iron"));
		assertEquals(java.util.List.of(Recipes.FurnaceKind.SMOKER, Recipes.FurnaceKind.FURNACE),
			recipes.supportedFurnaces("beef"));
		assertEquals(java.util.List.of(Recipes.FurnaceKind.FURNACE),
			recipes.supportedFurnaces("sand"));

		var ownBlast = new Recipes.FurnaceCandidate<>("own_blast", Recipes.FurnaceKind.BLAST_FURNACE, true, 100);
		var otherBlast = new Recipes.FurnaceCandidate<>("other_blast", Recipes.FurnaceKind.BLAST_FURNACE, false, 4);
		var ownFurnace = new Recipes.FurnaceCandidate<>("own_furnace", Recipes.FurnaceKind.FURNACE, true, 9);
		var otherFurnace = new Recipes.FurnaceCandidate<>("other_furnace", Recipes.FurnaceKind.FURNACE, false, 1);
		var ownSmoker = new Recipes.FurnaceCandidate<>("own_smoker", Recipes.FurnaceKind.SMOKER, true, 1);

		var ironKinds = recipes.supportedFurnaces("raw_iron");
		assertEquals("own_blast", Recipes.selectPreferredFurnace(
			java.util.List.of(otherFurnace, ownFurnace, otherBlast, ownBlast, ownSmoker), ironKinds));
		assertEquals("other_blast", Recipes.selectPreferredFurnace(
			java.util.List.of(otherFurnace, ownFurnace, otherBlast, ownSmoker), ironKinds));
		assertEquals("own_furnace", Recipes.selectPreferredFurnace(
			java.util.List.of(otherFurnace, ownFurnace, ownSmoker), ironKinds));
		assertEquals("other_furnace", Recipes.selectPreferredFurnace(
			java.util.List.of(otherFurnace, ownSmoker), ironKinds));
		assertNull(Recipes.selectPreferredFurnace(java.util.List.of(ownSmoker), ironKinds));
	}

	@Test
	void loadsBrewingRecipesForFireResistanceAndNightVision() {
		assertTrue(recipes.brewingRecipeCount() > 250, "應該載入原版釀造配方：" + recipes.brewingRecipeCount());
		assertTrue(recipes.isBrewingReagent("nether_wart"));
		assertTrue(recipes.isBrewingReagent("minecraft:magma_cream"));
		assertFalse(recipes.isBrewingReagent("diamond"));
		var awkward = recipes.brewingFor("potion", "water", "nether_wart");
		assertNotNull(awkward);
		assertEquals("potion[awkward]", awkward.outputLabel());
		assertEquals("potion[water]", awkward.inputLabel());
		assertEquals("potion[fire_resistance]", recipes.brewingFor("minecraft:potion", "awkward", "magma_cream").outputLabel());
		assertEquals("potion[night_vision]", recipes.brewingFor("potion", "awkward", "golden_carrot").outputLabel());
		assertEquals("splash_potion[fire_resistance]", recipes.brewingFor("potion", "fire_resistance", "gunpowder").outputLabel());
		// 水瓶直接加熔岩球只會變成平凡藥水，地獄疙瘩不能釀已經是 awkward 的瓶子
		assertEquals("potion[mundane]", recipes.brewingFor("potion", "water", "magma_cream").outputLabel());
		assertNull(recipes.brewingFor("potion", "awkward", "nether_wart"));
		assertNull(recipes.brewingFor("glass_bottle", null, "nether_wart"));
	}

	@Test
	void smithingUpgradeNeedsUpgradeTemplateAndNetheriteIngot() {
		var up = recipes.smithingFor("netherite_upgrade_smithing_template", "diamond_sword", "netherite_ingot");
		assertNotNull(up);
		assertFalse(up.trim());
		assertEquals("minecraft:netherite_sword", up.result());
		assertEquals("minecraft:netherite_chestplate",
			recipes.smithingFor("netherite_upgrade_smithing_template", "diamond_chestplate", "netherite_ingot").result());
		// 材料、模板、底材任一格不對都不成立
		assertNull(recipes.smithingFor("netherite_upgrade_smithing_template", "diamond_sword", "diamond"));
		assertNull(recipes.smithingFor("coast_armor_trim_smithing_template", "diamond_sword", "netherite_ingot"));
		assertNull(recipes.smithingFor("netherite_upgrade_smithing_template", "iron_sword", "netherite_ingot"));
		assertEquals(List.of("netherite_upgrade_smithing_template+netherite_ingot"), recipes.smithingOptions("diamond_sword"));
		assertTrue(recipes.smithingOptions("stick").isEmpty());
	}

	@Test
	void smithingTrimTakesAnyArmorAndTrimMaterial() {
		assertTrue(recipes.smithingRecipeCount() >= 30, "應該載入原版鍛造配方：" + recipes.smithingRecipeCount());
		var trim = recipes.smithingFor("coast_armor_trim_smithing_template", "iron_chestplate", "amethyst_shard");
		assertNotNull(trim);
		assertTrue(trim.trim());
		assertEquals("minecraft:coast", trim.pattern());
		assertNotNull(recipes.smithingFor("minecraft:sentry_armor_trim_smithing_template", "netherite_boots", "minecraft:redstone"));
		assertNull(recipes.smithingFor("coast_armor_trim_smithing_template", "iron_chestplate", "oak_planks"), "不是紋飾材料");
		assertNull(recipes.smithingFor("coast_armor_trim_smithing_template", "diamond_sword", "iron_ingot"), "武器不能加紋飾");
		// 鑽石胸甲兩種都能做：升級一項、紋飾合成一項
		List<String> opts = recipes.smithingOptions("diamond_chestplate");
		assertEquals(2, opts.size(), opts.toString());
		assertEquals("netherite_upgrade_smithing_template+netherite_ingot", opts.getFirst());
		assertTrue(opts.get(1).contains("coast_armor_trim_smithing_template") && opts.get(1).contains("amethyst_shard"), opts.get(1));
	}

	@Test
	void stonecutterCutsOneInputIntoResultCount() {
		var slab = recipes.stonecutFor("stone", "stone_brick_slab");
		assertNotNull(slab);
		assertEquals(2, slab.resultCount(), "1 個石頭切 2 個石磚半磚");
		assertEquals(1, recipes.stonecutFor("minecraft:stone", "minecraft:stone_bricks").resultCount());
		// 圓石切不出石磚，只能切圓石的樓梯、半磚、牆
		assertNull(recipes.stonecutFor("cobblestone", "stone_bricks"));
		assertTrue(recipes.stonecutResults("cobblestone").contains("minecraft:cobblestone_stairs"));
		assertTrue(recipes.stonecutInputs("stone_brick_stairs").containsAll(List.of("minecraft:stone", "minecraft:stone_bricks")),
			recipes.stonecutInputs("stone_brick_stairs").toString());
		assertTrue(recipes.stonecutResults("oak_planks").isEmpty(), "木頭不能用切石機");
	}
}
