package blockagent.game.tasks.station;

import blockagent.core.items.ItemMatcher;
import blockagent.core.items.StashPlan.Carry;
import blockagent.core.items.StashPlan.Load;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Tool;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * deposit 的隨身物品判定與每格存放數量。單元測試用直接 Holder 提供元件，實際物品的預設元件由遊戲測試驗證。
 */
class DepositTaskTest {
	/** 一般物品一格疊 64(原版 Item.DEFAULT_MAX_STACK_SIZE)。 */
	private static final int STACK = 64;

	@BeforeAll
	static void boot() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
	}

	private static ItemStack plain(Item item, int count) {
		return new ItemStack(Holder.direct(item, DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, STACK).build()), count);
	}

	private static ItemStack tool(Item item) {
		return new ItemStack(Holder.direct(item, DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 1)
			.set(DataComponents.TOOL, new Tool(List.of(), 1f, 1, true)).build()));
	}

	private static ItemStack food(Item item, int count) {
		return new ItemStack(Holder.direct(item, DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, STACK)
			.set(DataComponents.FOOD, new FoodProperties(4, 0.6f, false)).build()), count);
	}

	@Test
	void componentsDecideCarryKind() {
		assertEquals(Carry.TOOL, DepositTask.carry(tool(Items.IRON_PICKAXE)));
		assertEquals(Carry.FOOD, DepositTask.carry(food(Items.BREAD, 1)));
		assertNull(DepositTask.carry(food(Items.ROTTEN_FLESH, 1)), "不吃的食物照一般物品存");
		assertEquals(Carry.LIGHT, DepositTask.carry(plain(Items.TORCH, 1)));
		assertEquals(Carry.KIT, DepositTask.carry(plain(Items.STRAW_BED, 1)));
		for (Item bed : Items.BED.asList()) assertEquals(Carry.KIT, DepositTask.carry(plain(bed, 1)), blockagent.game.Inv.id(bed));
		assertNull(DepositTask.carry(plain(Items.COBBLESTONE, 1)));
	}

	private static List<ItemStack> inventory(ItemStack... stacks) {
		List<ItemStack> inv = new ArrayList<>(List.of(stacks));
		while (inv.size() < blockagent.game.Inv.MAIN_SIZE) inv.add(ItemStack.EMPTY);
		return inv;
	}

	@Test
	void defaultAmountsStoreLootAndKeepCarryItems() {
		List<ItemStack> inv = inventory(tool(Items.DIAMOND_PICKAXE), plain(Items.COBBLESTONE, 64), food(Items.BREAD, 5),
			plain(Items.COBBLESTONE, 30), food(Items.ROTTEN_FLESH, 3));
		int[] amounts = DepositTask.storeAmounts(inv, List.of(), List.of());
		assertArrayEquals(new int[]{0, 64, 0, 30, 3}, Arrays.copyOf(amounts, 5));
		List<Load> loads = DepositTask.loads(inv, List.of(), List.of());
		assertEquals(List.of("cobblestone", "rotten_flesh"), loads.stream().map(Load::id).toList());
		assertEquals(List.of(94, 3), loads.stream().map(Load::count).toList());
		assertEquals(List.of(STACK, STACK), loads.stream().map(Load::maxStack).toList());
	}

	@Test
	void keepRetainsFromTheHotbarFirstAndForceStoresCarryItems() {
		List<ItemStack> inv = inventory(plain(Items.COBBLESTONE, 20), tool(Items.STONE_PICKAXE), tool(Items.IRON_PICKAXE),
			plain(Items.COBBLESTONE, 64));
		var keep = List.of(new DepositTask.Keep(Items.COBBLESTONE, ItemMatcher.ANY, 40));
		var force = List.of(new DepositTask.Force(Items.STONE_PICKAXE, ItemMatcher.ANY));
		int[] amounts = DepositTask.storeAmounts(inv, keep, force);
		assertArrayEquals(new int[]{0, 1, 0, 44}, Arrays.copyOf(amounts, 4), "前面 20 個全留，後面那疊再留 20；石鎬強制存、鐵鎬留著");
	}

	@Test
	void keepAlsoLimitsForcedItems() {
		List<ItemStack> inv = inventory(plain(Items.TORCH, 64), plain(Items.TORCH, 32));
		var keep = List.of(new DepositTask.Keep(Items.TORCH, ItemMatcher.ANY, 16));
		var force = List.of(new DepositTask.Force(Items.TORCH, ItemMatcher.ANY));
		List<Load> loads = DepositTask.loads(inv, keep, force);
		assertEquals(1, loads.size());
		assertEquals("torch", loads.getFirst().id());
		assertEquals(80, loads.getFirst().count());
	}
}
