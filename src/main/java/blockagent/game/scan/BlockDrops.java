package blockagent.game.scan;

import blockagent.core.VanillaData;
import blockagent.core.items.BlockLoot;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 挖掉一格會掉什麼：方塊、狀態與手上的工具對到原版方塊掉落表({@link BlockLoot})。
 * 掉落表從類別路徑上的 Minecraft jar 讀，第一次用到時讀一次。
 */
public final class BlockDrops {
	private BlockDrops() {
	}

	private static final class Table {
		static final BlockLoot LOOT = load();

		private static BlockLoot load() {
			try {
				return VanillaData.blockLootFromClasspath(BlockDrops.class.getClassLoader());
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}
	}

	/**
	 * 不知道用哪一把工具挖、只知道有沒有絲綢之觸時，{@code block} 可能掉的物品(狀態也不知道，例如門的上下半都算)。
	 * 沒有掉落表的方塊當成掉它自己的物品。
	 */
	public static Set<Item> possible(Block block, boolean silkTouch) {
		Optional<BlockLoot.Drops> drops = Table.LOOT.drops(id(block), null, BlockLoot.Tool.unknown(silkTouch));
		Set<Item> out = new LinkedHashSet<>();
		if (drops.isEmpty()) {
			if (!new ItemStack(block.asItem()).isEmpty()) out.add(block.asItem());
			return out;
		}
		for (String item : drops.get().possible()) item(item).ifPresent(out::add);
		return out;
	}

	/**
	 * 用 {@code tool} 挖掉 {@code state} 一定掉的物品與至少幾個。照原版 {@code ServerPlayerGameMode.destroyBlock}：
	 * 方塊要對的工具才掉({@code Player.hasCorrectToolForDrops})而手上的不對時什麼都不掉；沒有掉落表的方塊算不掉。
	 */
	public static Map<Item, Integer> guaranteed(BlockState state, ItemStack tool) {
		if (state.requiresCorrectToolForDrops() && !tool.isCorrectToolForDrops(state)) return Map.of();
		Map<String, Integer> enchantments = new HashMap<>();
		for (var e : tool.getEnchantments().entrySet()) enchantments.put(e.getKey().getRegisteredName(), e.getIntValue());
		String toolId = tool.isEmpty() ? BlockLoot.Tool.BARE_HAND.item() : BuiltInRegistries.ITEM.getKey(tool.getItem()).toString();
		Optional<BlockLoot.Drops> drops = Table.LOOT.drops(id(state.getBlock()), properties(state), new BlockLoot.Tool(toolId, enchantments));
		Map<Item, Integer> out = new LinkedHashMap<>();
		drops.ifPresent(d -> d.guaranteed().forEach((item, n) -> item(item).ifPresent(i -> out.merge(i, n, Integer::sum))));
		return out;
	}

	private static String id(Block block) {
		return BuiltInRegistries.BLOCK.getKey(block).toString();
	}

	private static Map<String, String> properties(BlockState state) {
		Map<String, String> out = new HashMap<>();
		for (Property<?> p : state.getProperties()) out.put(p.getName(), name(state, p));
		return out;
	}

	private static <T extends Comparable<T>> String name(BlockState state, Property<T> p) {
		return p.getName(state.getValue(p));
	}

	private static Optional<Item> item(String id) {
		return BuiltInRegistries.ITEM.getOptional(Identifier.parse(id)).filter(i -> !new ItemStack(i).isEmpty());
	}
}
