package blockagent.game.scan;

import blockagent.core.items.Recipes.FurnaceKind;
import blockagent.core.world.Station;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工作站與存放容器的判斷。哪種方塊是哪種工作站查 {@link Station}；這裡把世界裡的方塊對到表的那一列。
 * 判斷「這是不是工作台、熔爐、箱子」都經這裡，不要在任務、工具或觀察裡自己比對方塊種類。
 */
public final class Stations {
	private Stations() {
	}

	private static final Map<Block, Optional<Station>> CACHE = new ConcurrentHashMap<>();

	/** 這個方塊是哪種工作站；不是工作站回 null。 */
	public static Station of(BlockState state) {
		return CACHE.computeIfAbsent(state.getBlock(),
			block -> Optional.ofNullable(Station.ofBlock(BuiltInRegistries.BLOCK.getKey(block).getPath()))).orElse(null);
	}

	public static boolean is(BlockState state, Station station) {
		return of(state) == station;
	}

	/** 這幾種工作站的所有方塊，照表的順序(找方塊用)。 */
	public static List<Block> blocks(Station... stations) {
		return blocks(List.of(stations));
	}

	public static List<Block> blocks(List<Station> stations) {
		List<Block> out = new ArrayList<>();
		for (Station station : stations) {
			for (String id : station.blocks()) out.add(BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(id)));
		}
		return out;
	}

	/** 隨身帶著、需要時放下來用的那個物品。 */
	public static Item item(Station station) {
		return BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace(station.item()));
	}

	/** 這個方塊是哪一種熔爐；不是熔爐回 null。 */
	public static FurnaceKind furnaceKind(BlockState state) {
		Station station = of(state);
		return station == null ? null : station.furnace();
	}

	/** 分類存放會自己找來用的容器：箱子、陷阱箱、木桶。 */
	public static boolean sortedStorage(BlockState state) {
		Station station = of(state);
		return station != null && station.storage() == Station.Storage.SORTED;
	}

	/** 能放東西進去的容器：除了分類存放用的，還有指名才用的界伏盒與終界箱。 */
	public static boolean storage(BlockState state) {
		Station station = of(state);
		return station != null && station.storage() != Station.Storage.NONE;
	}
}
