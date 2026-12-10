package blockagent.core.world;

import blockagent.core.world.CropFacts.Harvest;
import blockagent.core.world.CropFacts.Needs;
import blockagent.core.world.CropFacts.TwoByTwo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 作物的知識表：一種一列，內容都是 26.3 原版(javap)。讀方塊狀態的地方(年齡、底下是不是同一株)在 {@code game/scan/Crops}。
 * 列的順序就是 plant 與 till_and_plant 工具列給 AI 的順序。
 */
public final class CropTable {
	private CropTable() {
	}

	private static final String NAMESPACE = "minecraft:";

	private static final List<CropFacts> ROWS = new ArrayList<>();
	private static final Map<String, CropFacts> BY_BLOCK = new LinkedHashMap<>();
	private static final Map<String, CropFacts> BY_SPROUT = new LinkedHashMap<>();
	private static final Map<String, CropFacts> BY_FRUIT = new LinkedHashMap<>();
	private static final Map<String, CropFacts> BY_PLANT_ITEM = new LinkedHashMap<>();

	/**
	 * 沒列在表裡、但屬於原版 {@code CropBlock} 的耕地作物(火把花)：長到最大年齡後整株挖掉，不補種也不能用工具種。
	 */
	public static final CropFacts OTHER_TILLED = new CropFacts("", null, null, true, Harvest.BREAK, -1, false, null, TwoByTwo.NO, false,
		Needs.GROUND_ONLY);

	static {
		// ---- 樹苗：照 #minecraft:saplings 物品標籤(含杜鵑叢與紅樹胎生苗)。2x2 照 TreeGrower 的靜態初始化：
		//      雲杉、叢林木同時有單株樹與大樹，深色橡木、蒼白橡木只有大樹，單株不會長 ----
		sapling("oak_sapling", TwoByTwo.NO);
		sapling("spruce_sapling", TwoByTwo.OPTIONAL);
		sapling("birch_sapling", TwoByTwo.NO);
		sapling("jungle_sapling", TwoByTwo.OPTIONAL);
		sapling("acacia_sapling", TwoByTwo.NO);
		sapling("cherry_sapling", TwoByTwo.NO);
		sapling("dark_oak_sapling", TwoByTwo.REQUIRED);
		sapling("pale_oak_sapling", TwoByTwo.REQUIRED);
		sapling("poplar_sapling", TwoByTwo.NO);
		sapling("mangrove_propagule", TwoByTwo.NO);
		sapling("azalea", TwoByTwo.NO);
		sapling("flowering_azalea", TwoByTwo.NO);

		// ---- 直立作物：挖掉一格上面整段跟著斷(SugarCaneBlock/BambooStalkBlock/CactusBlock 的 updateShape 在底下撐不住時
		//      排 1 tick 後斷掉)，所以挖底格上面那格、底格留著 ----
		// 甘蔗：地面對了還要四周有水或霜冰(SugarCaneBlock.canSurvive)
		add(new CropFacts("sugar_cane", "sugar_cane", null, false, Harvest.COLUMN, -1, false, null, TwoByTwo.NO, false, Needs.WATER_BESIDE));
		// 竹子：放在地上先是竹筍(BambooStalkBlock.getStateForPlacement)，上面長出竹子後竹筍換成竹子(BambooSaplingBlock.updateShape)
		add(new CropFacts("bamboo", "bamboo", "bamboo_sapling", false, Harvest.COLUMN, -1, false, null, TwoByTwo.NO, false, Needs.GROUND_ONLY));

		// 地獄疙瘩：種在靈魂沙，年齡 3 成熟(NetherWartBlock.MAX_AGE)；收完補種
		add(new CropFacts("nether_wart", "nether_wart", null, false, Harvest.BREAK, -1, true, null, TwoByTwo.NO, false, Needs.GROUND_ONLY));
		// 甜莓叢：年齡大於 1 時右鍵掉落戰利品並設回 1(SweetBerryBushBlock.useWithoutItem)
		add(new CropFacts("sweet_berry_bush", "sweet_berries", null, false, Harvest.PICK, 1, false, null, TwoByTwo.NO, false, Needs.GROUND_ONLY));
		// 仙人掌：四面有實心方塊就會壞(CactusBlock.canSurvive 看四面 isSolid())，而仙人掌本身是實心的，相鄰種會互相弄壞
		add(new CropFacts("cactus", "cactus", null, false, Harvest.COLUMN, -1, false, null, TwoByTwo.NO, true, Needs.CLEAR_SIDES));

		// ---- 耕地作物：長到最大年齡(CropBlock.isMaxAge)後整株挖掉，收完補種 ----
		tilled("wheat", "wheat_seeds");
		tilled("carrots", "carrot");
		tilled("potatoes", "potato");
		tilled("beetroots", "beetroot_seeds");
		// 西瓜、南瓜：藤蔓留著，果實結在旁邊；掛果時藤蔓換成 attached_ 開頭的方塊(StemBlock.randomTick)，
		// 果實被拿走再換回來(AttachedStemBlock.updateShape)
		add(new CropFacts("melon_stem", "melon_seeds", null, true, Harvest.FRUIT, -1, false, "melon", TwoByTwo.NO, false, Needs.GROUND_ONLY));
		add(new CropFacts("pumpkin_stem", "pumpkin_seeds", null, true, Harvest.FRUIT, -1, false, "pumpkin", TwoByTwo.NO, false,
			Needs.GROUND_ONLY));
	}

	private static void sapling(String id, TwoByTwo twoByTwo) {
		add(new CropFacts(id, id, null, false, Harvest.NONE, -1, false, null, twoByTwo, false, Needs.GROUND_ONLY));
	}

	private static void tilled(String block, String seed) {
		add(new CropFacts(block, seed, null, true, Harvest.BREAK, -1, true, null, TwoByTwo.NO, false, Needs.GROUND_ONLY));
	}

	private static void add(CropFacts row) {
		ROWS.add(row);
		BY_BLOCK.put(row.block(), row);
		BY_PLANT_ITEM.put(row.plantItem(), row);
		if (row.sprout() != null) BY_SPROUT.put(row.sprout(), row);
		if (row.fruit() != null) BY_FRUIT.put(row.fruit(), row);
	}

	/** 全部的列，照表的順序。 */
	public static List<CropFacts> rows() {
		return Collections.unmodifiableList(ROWS);
	}

	/** 長成的方塊是這個 ID 的作物；沒有回 null。 */
	public static CropFacts ofBlock(String blockId) {
		return BY_BLOCK.get(blockId);
	}

	/** 剛種下時是這個方塊的作物(竹筍)；沒有回 null。 */
	public static CropFacts ofSprout(String blockId) {
		return BY_SPROUT.get(blockId);
	}

	/** 果實是這個方塊的作物(西瓜、南瓜)；沒有回 null。 */
	public static CropFacts ofFruit(String blockId) {
		return BY_FRUIT.get(blockId);
	}

	/** 用這個物品種的作物；沒有回 null。 */
	public static CropFacts ofPlantItem(String itemId) {
		return BY_PLANT_ITEM.get(itemId);
	}

	/**
	 * 帳本記的方塊(含命名空間的 ID)長成現在這格仍是同一株：藤蔓掛果與採果時在兩種方塊間互換；
	 * 竹筍上面長出竹子就換成竹子。
	 */
	public static boolean samePlant(String owned, String current) {
		if (owned == null || current == null || !owned.startsWith(NAMESPACE) || !current.startsWith(NAMESPACE)) return false;
		String from = owned.substring(NAMESPACE.length()), to = current.substring(NAMESPACE.length());
		for (CropFacts row : ROWS) {
			String attached = row.attachedStem();
			if (attached != null && (row.block().equals(from) && attached.equals(to) || attached.equals(from) && row.block().equals(to))) {
				return true;
			}
			if (row.sprout() != null && row.sprout().equals(from) && row.block().equals(to)) return true;
		}
		return false;
	}
}
