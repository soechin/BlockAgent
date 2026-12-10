package blockagent.core.world;

import blockagent.core.items.Recipes.FurnaceKind;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作站與存放容器的知識表：一種一列，內容都是 26.3 原版。一列可以對到好幾種方塊(鐵砧照 {@code #minecraft:anvil}、
 * 界伏盒照 {@code #minecraft:shulker_boxes} 方塊標籤，由 {@code StationsTest} 對遊戲資料核對)；每種方塊的物品 id 與方塊 id 相同。
 * 把世界裡的方塊對到列的地方在 {@code game/scan/Stations}。
 */
public enum Station {
	CRAFTING_TABLE(null, Storage.NONE, "crafting_table"),
	FURNACE(FurnaceKind.FURNACE, Storage.NONE, "furnace"),
	BLAST_FURNACE(FurnaceKind.BLAST_FURNACE, Storage.NONE, "blast_furnace"),
	SMOKER(FurnaceKind.SMOKER, Storage.NONE, "smoker"),
	BREWING_STAND(null, Storage.NONE, "brewing_stand"),
	ENCHANTING_TABLE(null, Storage.NONE, "enchanting_table"),
	ANVIL(null, Storage.NONE, "anvil", "chipped_anvil", "damaged_anvil"),
	GRINDSTONE(null, Storage.NONE, "grindstone"),
	SMITHING_TABLE(null, Storage.NONE, "smithing_table"),
	STONECUTTER(null, Storage.NONE, "stonecutter"),
	CHEST(null, Storage.SORTED, "chest"),
	TRAPPED_CHEST(null, Storage.SORTED, "trapped_chest"),
	BARREL(null, Storage.SORTED, "barrel"),
	SHULKER_BOX(null, Storage.NAMED, "shulker_box", "white_shulker_box", "orange_shulker_box", "magenta_shulker_box",
		"light_blue_shulker_box", "yellow_shulker_box", "lime_shulker_box", "pink_shulker_box", "gray_shulker_box",
		"light_gray_shulker_box", "cyan_shulker_box", "purple_shulker_box", "blue_shulker_box", "brown_shulker_box",
		"green_shulker_box", "red_shulker_box", "black_shulker_box"),
	ENDER_CHEST(null, Storage.NAMED, "ender_chest");

	/** 能不能放東西進去，以及什麼時候會用到。 */
	public enum Storage {
		/** 不是存放容器。 */
		NONE,
		/** 分類存放會自己找來用的容器(箱子、陷阱箱、木桶)。 */
		SORTED,
		/** 只有指名那一個時才用的容器(界伏盒、終界箱)。 */
		NAMED
	}

	private static final Map<String, Station> BY_BLOCK = new HashMap<>();

	static {
		for (Station station : values()) {
			for (String block : station.blocks) BY_BLOCK.put(block, station);
		}
	}

	private final FurnaceKind furnace;
	private final Storage storage;
	private final List<String> blocks;

	Station(FurnaceKind furnace, Storage storage, String... blocks) {
		this.furnace = furnace;
		this.storage = storage;
		this.blocks = List.of(blocks);
	}

	/** 這種工作站的方塊 id(不含命名空間)；第一個是原本的樣子。 */
	public List<String> blocks() {
		return blocks;
	}

	/** 隨身帶著、需要時放下來用的那個物品 id(不含命名空間)。 */
	public String item() {
		return blocks.getFirst();
	}

	/** 屬於哪一種熔爐；不是熔爐回 null。 */
	public FurnaceKind furnace() {
		return furnace;
	}

	public Storage storage() {
		return storage;
	}

	/** 這個方塊 id(不含命名空間)是哪種工作站；不是工作站回 null。 */
	public static Station ofBlock(String block) {
		return BY_BLOCK.get(block);
	}

	public static Station ofFurnace(FurnaceKind kind) {
		for (Station station : values()) {
			if (station.furnace == kind) return station;
		}
		throw new IllegalArgumentException("no station for " + kind);
	}

	/** 三種熔爐，照表的順序。 */
	public static List<Station> furnaces() {
		List<Station> out = new ArrayList<>();
		for (Station station : values()) {
			if (station.furnace != null) out.add(station);
		}
		return out;
	}

	/** 分類存放會自己找來用的容器，照表的順序。 */
	public static List<Station> sortedStorage() {
		List<Station> out = new ArrayList<>();
		for (Station station : values()) {
			if (station.storage == Storage.SORTED) out.add(station);
		}
		return out;
	}
}
