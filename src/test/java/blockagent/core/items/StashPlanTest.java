package blockagent.core.items;


import blockagent.core.Survival;
import blockagent.core.items.StashPlan.Carry;
import blockagent.core.items.StashPlan.ChestView;
import blockagent.core.items.StashPlan.Load;
import blockagent.core.items.StashPlan.Plan;
import blockagent.core.items.StashPlan.StackKey;
import blockagent.core.items.StashPlan.Traits;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StashPlanTest {
	/** 箱子一般物品一格疊 64、工具一格 1(原版 Item.DEFAULT_MAX_STACK_SIZE)。 */
	private static final int STACK = 64;
	/** 單箱 27 格(原版 ChestMenu 3 列)。 */
	private static final int SINGLE = 27;

	private static ChestView empty() {
		return new ChestView(Map.of(), Map.of(), SINGLE);
	}

	private static ChestView holding(String id, int count, int room, int free) {
		return new ChestView(Map.of(id, count), room > 0 ? Map.of(key(id), room) : Map.of(), free);
	}

	private static Load load(String id, int count) {
		return new Load(key(id), count, STACK);
	}

	private static StackKey key(String id) {
		return new StackKey(id, null);
	}

	@Test
	void carryKeepsToolsWeaponsArmorGoodFoodLightAndKit() {
		assertEquals(Carry.ARMOR, StashPlan.carry("iron_chestplate", new Traits(false, false, true, false)));
		assertEquals(Carry.WEAPON, StashPlan.carry("iron_sword", new Traits(true, true, false, false)), "劍同時有 TOOL，算武器");
		assertEquals(Carry.WEAPON, StashPlan.carry("bow", Traits.NONE));
		assertEquals(Carry.WEAPON, StashPlan.carry("spectral_arrow", Traits.NONE));
		assertEquals(Carry.WEAPON, StashPlan.carry("shield", Traits.NONE));
		assertEquals(Carry.TOOL, StashPlan.carry("iron_pickaxe", new Traits(true, false, false, false)));
		assertEquals(Carry.TOOL, StashPlan.carry("water_bucket", Traits.NONE));
		assertEquals(Carry.FOOD, StashPlan.carry("bread", new Traits(false, false, false, true)));
		assertEquals(Carry.LIGHT, StashPlan.carry("torch", Traits.NONE));
		assertEquals(Carry.KIT, StashPlan.carry("red_bed", Traits.NONE));
		assertEquals(Carry.KIT, StashPlan.carry("totem_of_undying", Traits.NONE));
	}

	@Test
	void carryStoresBadFoodAndPlainMaterials() {
		for (String bad : Survival.BAD_FOOD) assertNull(StashPlan.carry(bad, new Traits(false, false, false, true)), bad);
		assertNull(StashPlan.carry("cobblestone", Traits.NONE));
		assertNull(StashPlan.carry("raw_iron", Traits.NONE));
		assertNull(StashPlan.carry("redstone_torch", Traits.NONE), "紅石火把不是照明");
		assertNull(StashPlan.carry("bedrock", Traits.NONE));
		assertNull(StashPlan.carry("lava_bucket", Traits.NONE), "岩漿桶是燃料，照一般物品存");
	}

	@Test
	void categoriesGroupCommonLoot() {
		assertEquals(StashPlan.MINERALS, StashPlan.category("raw_iron"));
		assertEquals(StashPlan.MINERALS, StashPlan.category("deepslate_diamond_ore"));
		assertEquals(StashPlan.MINERALS, StashPlan.category("copper_ingot"));
		assertEquals(StashPlan.MINERALS, StashPlan.category("gold_nugget"));
		assertEquals(StashPlan.MINERALS, StashPlan.category("iron_block"));
		assertEquals(StashPlan.MINERALS, StashPlan.category("lapis_lazuli"));
		assertEquals(StashPlan.STONE, StashPlan.category("cobbled_deepslate"));
		assertEquals(StashPlan.STONE, StashPlan.category("dirt"));
		assertEquals(StashPlan.WOOD, StashPlan.category("spruce_log"));
		assertEquals(StashPlan.WOOD, StashPlan.category("stripped_oak_wood"));
		assertEquals(StashPlan.WOOD, StashPlan.category("crimson_stem"));
		assertEquals(StashPlan.FARM, StashPlan.category("wheat_seeds"));
		assertEquals(StashPlan.FARM, StashPlan.category("sugar_cane"));
		assertEquals(StashPlan.MOB_DROPS, StashPlan.category("gunpowder"));
		assertNull(StashPlan.category("stone_block"), "不是礦物壓縮方塊");
		assertNull(StashPlan.category("enchanted_book"));
	}

	@Test
	void sameItemGoesBackToTheChestHoldingMostOfIt() {
		List<ChestView> chests = List.of(holding("cobblestone", 10, 54, SINGLE - 1), holding("cobblestone", 200, 56, 10), empty());
		Plan p = StashPlan.plan(chests, List.of(load("cobblestone", 100)));
		assertEquals(Map.of(), p.perChest().get(0));
		assertEquals(Map.of(key("cobblestone"), 100), p.perChest().get(1));
		assertTrue(p.unplaced().isEmpty());
	}

	@Test
	void sameItemOverflowsToTheNextChestHoldingIt() {
		List<ChestView> chests = List.of(holding("dirt", 64, 0, 1), holding("dirt", 10, 54, SINGLE - 1));
		Plan p = StashPlan.plan(chests, List.of(load("dirt", 200)));
		assertEquals(Map.of(key("dirt"), 64), p.perChest().get(0), "同種最多那箱只剩 1 格");
		assertEquals(Map.of(key("dirt"), 136), p.perChest().get(1), "先補 54 個未滿堆疊，再用 2 格");
	}

	@Test
	void sameItemMatchesRunBeforeOthersTakeTheSpace() {
		// 礦物箱只剩 1 格；新的石頭若先跑類別/空格分配會佔掉它，原本就有的生鐵就沒地方放
		List<ChestView> chests = List.of(new ChestView(Map.of("raw_iron", 64, "cobblestone", 1), Map.of(key("cobblestone"), 63), 1),
			new ChestView(Map.of(), Map.of(), 0));
		Plan p = StashPlan.plan(chests, List.of(load("andesite", 64), load("raw_iron", 20)));
		assertEquals(Map.of(key("raw_iron"), 20), p.perChest().get(0));
		assertEquals(Map.of(key("andesite"), 64), p.unplaced());
	}

	@Test
	void newItemFollowsItsCategoryAndNewCategoriesClusterTogether() {
		List<ChestView> chests = List.of(empty(), holding("cobblestone", 64, 0, SINGLE - 1), empty());
		Plan p = StashPlan.plan(chests, List.of(load("andesite", 30), load("raw_gold", 5), load("raw_copper", 7)));
		assertEquals(Map.of(key("andesite"), 30), p.perChest().get(1), "石頭類跟著圓石");
		assertEquals(Map.of(key("raw_gold"), 5, key("raw_copper"), 7), p.perChest().get(0), "沒有礦物箱：兩種礦物放進同一個空箱");
		assertEquals(Map.of(), p.perChest().get(2));
	}

	@Test
	void uncategorizedItemsGoToTheChestWithMostFreeSlots() {
		List<ChestView> chests = List.of(holding("dirt", 64, 0, 3), holding("bone", 5, 59, 20));
		Plan p = StashPlan.plan(chests, List.of(load("enchanted_book", 1)));
		assertEquals(Map.of(key("enchanted_book"), 1), p.perChest().get(1));
	}

	@Test
	void unstackableItemsTakeOneSlotEachAndOverflowIsReported() {
		List<ChestView> chests = List.of(new ChestView(Map.of(), Map.of(), 2));
		Plan p = StashPlan.plan(chests, List.of(new Load(key("golden_sword"), 3, 1)));
		assertEquals(Map.of(key("golden_sword"), 2), p.perChest().getFirst());
		assertEquals(Map.of(key("golden_sword"), 1), p.unplaced());
	}

	@Test
	void differentComponentsUseSeparateSpaceAndKeepItemPreference() {
		StackKey plain = key("cobblestone");
		StackKey named = new StackKey("cobblestone", "named");
		var nearlyFull = new ChestView(Map.of(plain.id(), STACK - 1), Map.of(plain, 1), 0);
		var sameItemWithRoom = new ChestView(Map.of(plain.id(), 1), Map.of(), 1);
		Plan p = StashPlan.plan(List.of(nearlyFull, sameItemWithRoom, empty()),
			List.of(new Load(plain, 1, STACK), new Load(named, 2, 1)));
		assertEquals(Map.of(plain, 1), p.perChest().get(0));
		assertEquals(Map.of(named, 1), p.perChest().get(1), "同 ID 箱仍優先，但只容得下一件最大堆疊數為 1 的物品");
		assertEquals(Map.of(named, 1), p.perChest().get(2));
		assertTrue(p.unplaced().isEmpty());
	}

	@Test
	void emptyWhenNothingFits() {
		Plan p = StashPlan.plan(List.of(new ChestView(Map.of("stone", 64), Map.of(), 0)), List.of(load("stone", 5)));
		assertTrue(p.isEmpty());
		assertEquals(Map.of(key("stone"), 5), p.unplaced());
		assertTrue(StashPlan.plan(List.of(empty()), List.of()).isEmpty());
	}
}
