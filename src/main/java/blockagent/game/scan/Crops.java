package blockagent.game.scan;

import net.minecraft.world.level.Level;
import net.minecraft.core.Direction;
import net.minecraft.core.BlockPos;
import blockagent.core.world.CropFacts;
import blockagent.core.world.CropFacts.Harvest;
import blockagent.core.world.CropTable;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.IntegerProperty;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 作物的判斷。種類固定的特性查 {@link CropTable}；這裡把方塊與物品對到表的那一列，並讀方塊當下的年齡。
 * 判斷「這是哪種作物、怎麼收、怎麼種」都經這裡，不要在任務裡自己比對方塊種類。
 */
public final class Crops {
	private Crops() {
	}

	/** 查不到時放進快取的佔位(ConcurrentHashMap 不能存 null)。 */
	private static final CropFacts NOT_A_CROP = new CropFacts("", null, null, false, Harvest.NONE, -1, false, null, CropFacts.TwoByTwo.NO,
		false, CropFacts.Needs.GROUND_ONLY);

	private static final Map<Block, CropFacts> PLANTS = new ConcurrentHashMap<>();
	private static final Map<Block, CropFacts> FRUITS = new ConcurrentHashMap<>();
	private static final Map<Item, CropFacts> PLANT_ITEMS = new ConcurrentHashMap<>();

	/**
	 * 這個方塊是哪種會收或會回報的植物：長成的作物、剛種下的芽(竹筍)，以及沒列在表裡的耕地作物；不是就回 null。
	 * 樹苗、靠果實收成的藤蔓與果實本身不算(果實另看 {@link #ofFruit})。
	 */
	public static CropFacts plant(BlockState state) {
		CropFacts facts = PLANTS.computeIfAbsent(state.getBlock(), block -> {
			String id = id(block);
			CropFacts row = CropTable.ofBlock(id);
			if (row == null) row = CropTable.ofSprout(id);
			if (row == null) return block instanceof CropBlock ? CropTable.OTHER_TILLED : NOT_A_CROP;
			return row.harvest() == Harvest.NONE || row.harvest() == Harvest.FRUIT ? NOT_A_CROP : row;
		});
		return facts == NOT_A_CROP ? null : facts;
	}

	/** 這個方塊是哪種作物結的果實(西瓜、南瓜)；不是就回 null。 */
	public static CropFacts ofFruit(BlockState state) {
		CropFacts facts = FRUITS.computeIfAbsent(state.getBlock(), block -> {
			CropFacts row = CropTable.ofFruit(id(block));
			return row == null ? NOT_A_CROP : row;
		});
		return facts == NOT_A_CROP ? null : facts;
	}

	/** 用這個物品種的作物；不是就回 null。 */
	public static CropFacts ofPlantItem(Item item) {
		CropFacts facts = PLANT_ITEMS.computeIfAbsent(item, i -> {
			CropFacts row = CropTable.ofPlantItem(BuiltInRegistries.ITEM.getKey(i).getPath());
			return row == null ? NOT_A_CROP : row;
		});
		return facts == NOT_A_CROP ? null : facts;
	}

	/** 這格是直立作物長成的那種方塊(竹筍不算)。 */
	public static boolean column(BlockState state) {
		CropFacts facts = plant(state);
		return facts != null && facts.harvest() == Harvest.COLUMN && is(state, facts.block());
	}

	/**
	 * 整株挖掉或右鍵採的作物熟了沒：耕地作物與地獄疙瘩長到最大年齡，甜莓叢年齡大於採過後的年齡。
	 * 直立作物看的是長多高，不在這裡。
	 */
	public static boolean ripe(BlockState state) {
		CropFacts facts = plant(state);
		if (facts == null) return false;
		if (state.getBlock() instanceof CropBlock crop) return crop.isMaxAge(state);
		IntegerProperty age = ageProperty(state);
		if (age == null) return false;
		return switch (facts.harvest()) {
			case PICK -> state.getValue(age) > facts.pickedAge();
			case BREAK -> state.getValue(age).equals(Collections.max(age.getPossibleValues()));
			case NONE, COLUMN, FRUIT -> false;
		};
	}

	/** 右鍵採的作物現在是不是剛採過(年齡還沒長回可採的年齡)。 */
	public static boolean justPicked(BlockState state) {
		CropFacts facts = plant(state);
		IntegerProperty age = facts == null || facts.harvest() != Harvest.PICK ? null : ageProperty(state);
		return age != null && state.getValue(age) <= facts.pickedAge();
	}

	/** 原版作物的年齡屬性各自宣告，但都叫 age(AGE_1 到 AGE_25 共用同一個名字)。 */
	private static IntegerProperty ageProperty(BlockState state) {
		for (var property : state.getProperties()) {
			if (property instanceof IntegerProperty age && BlockStateProperties.AGE_3.getName().equals(age.getName())) return age;
		}
		return null;
	}

	/** 長成的方塊。 */
	public static Block block(CropFacts facts) {
		return blockOf(facts.block());
	}

	/** 種下去會出現的方塊(竹子是竹筍)。 */
	public static Block sprout(CropFacts facts) {
		return blockOf(facts.sprout() != null ? facts.sprout() : facts.block());
	}

	/** 果實掛上藤蔓後藤蔓變成的方塊；不結果的回 null。 */
	public static Block attachedStem(CropFacts facts) {
		return facts.attachedStem() == null ? null : blockOf(facts.attachedStem());
	}

	/** 種下去用的物品。 */
	public static Item plantItem(CropFacts facts) {
		return BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace(facts.plantItem()));
	}

	/** 底下那格已經是同一種植物(往上疊或已種過)。 */
	public static boolean alreadyPlanted(CropFacts facts, BlockState ground) {
		return ground.is(sprout(facts)) || ground.is(block(facts));
	}

	/**
	 * 種不活時是不是「地面種類對了、但缺別的條件」：只有 {@link CropFacts#needs} 另有條件的作物(甘蔗要水、仙人掌四面要空)才問得出來。
	 * 地面對的意思是底下已經是同一種作物，或在原版 {@code canSurvive} 查的支撐標籤裡(javap 26.3 SugarCaneBlock、CactusBlock)。
	 */
	public static boolean groundSupports(CropFacts facts, BlockState ground) {
		return switch (facts.needs()) {
			case WATER_BESIDE -> ground.is(block(facts)) || ground.is(BlockTags.SUPPORTS_SUGAR_CANE);
			case CLEAR_SIDES -> ground.is(block(facts)) || ground.is(BlockTags.SUPPORTS_CACTUS);
			case GROUND_ONLY -> false;
		};
	}

	/** 可以鋤成耕地或已經是耕地的土。 */
	public static boolean tillable(BlockState state) {
		return farmland(state) || state.is(BlockTags.TURNS_INTO_FARMLAND);
	}

	/** 一格田與它正上方的狀態，勘查田地和補鋤前都要一起看。 */
	public record Plot(BlockState ground, BlockState above) {
		public boolean bareDirt() {
			return is(ground, "dirt") && above.isAir();
		}

		public boolean emptyFarmland() {
			return farmland(ground) && above.isAir();
		}
	}

	public static Plot plot(Level level, BlockPos cell) {
		return new Plot(level.getBlockState(cell), level.getBlockState(cell.above()));
	}

	public static boolean farmlandAt(Level level, BlockPos cell) {
		return farmland(level.getBlockState(cell));
	}

	public static boolean farmland(BlockState state) {
		return state.is(net.minecraft.world.level.block.Blocks.FARMLAND);
	}

	/** plant 工具能種的物品(直接種在地面的)，照表的順序。 */
	public static List<Item> groundPlantItems() {
		return plantItems(false);
	}

	/** till_and_plant 工具能種的種子(種在耕地上的)，照表的順序。 */
	public static List<Item> tilledPlantItems() {
		return plantItems(true);
	}

	private static List<Item> plantItems(boolean tilled) {
		List<Item> out = new ArrayList<>();
		for (CropFacts row : CropTable.rows()) if (row.tilled() == tilled) out.add(plantItem(row));
		return out;
	}

	/** 觀察時列「自己種的、熟了」的作物要掃的方塊：整株挖的耕地作物、果實、右鍵採的；直立作物與地獄疙瘩由呼叫端另外處理。 */
	public static List<Block> ripeScanBlocks() {
		List<Block> out = new ArrayList<>();
		for (CropFacts row : CropTable.rows()) {
			if (row.harvest() == Harvest.FRUIT) out.add(blockOf(row.fruit()));
			else if (row.harvest() == Harvest.PICK || row.harvest() == Harvest.BREAK && row.tilled()) out.add(block(row));
		}
		return out;
	}

	private static boolean is(BlockState state, String blockId) {
		return id(state.getBlock()).equals(blockId);
	}

	private static String id(Block block) {
		return BuiltInRegistries.BLOCK.getKey(block).getPath();
	}

	/** 一格作物對自己來說的分類：熟了可以收、還沒熟、別人的、不是作物(或這格不用算)。 */
	public enum Status {RIPE, UNRIPE, OTHERS, NONE}

	/** 某一格是不是自己的(所有權由呼叫端回答)。 */
	@FunctionalInterface
	public interface Owned {
		boolean at(Level level, BlockPos pos);
	}

	/** 直立作物底格上面那格：所有權看底下那格。 */
	public static boolean onColumn(BlockState state, BlockState below) {
		return column(state) && below.is(state.getBlock());
	}

	/**
	 * 一格植物的分類(不含果實)。{@code owned} 是所有權格({@link #onColumn} 時是底下那格，否則是這格)是不是自己的。
	 * 直立作物的底格上面那格是自己的底格就收；別人的整株在底格算一次；自己長高了的底格由上面那格算，沒長高的回報還沒熟。
	 */
	public static Status classify(BlockState state, BlockState below, BlockState above, boolean owned) {
		Block b = state.getBlock();
		if (column(state)) {
			if (below.is(b)) return owned ? Status.RIPE : Status.NONE; // 別人的直立作物已在底格算過
			if (!owned) return Status.OTHERS;
			return above.is(b) ? Status.NONE : Status.UNRIPE;
		}
		if (plant(state) == null) return Status.NONE;
		if (!owned) return Status.OTHERS;
		return ripe(state) ? Status.RIPE : Status.UNRIPE;
	}

	/** 這格現在的分類：熟了而且是自己種的才是 RIPE。 */
	public static Status status(Owned owned, Level level, BlockPos pos, BlockState state) {
		if (ofFruit(state) != null) return fruitOfOwnStem(owned, level, pos, state) ? Status.RIPE : Status.OTHERS;
		if (plant(state) == null) return Status.NONE;
		BlockState below = level.getBlockState(pos.below());
		return classify(state, below, level.getBlockState(pos.above()), owned.at(level, onColumn(state, below) ? pos.below() : pos));
	}

	private static boolean fruitOfOwnStem(Owned owned, Level level, BlockPos pos, BlockState state) {
		Block attachedStem = attachedStem(ofFruit(state));
		for (Direction side : Direction.Plane.HORIZONTAL) {
			BlockPos stem = pos.relative(side);
			BlockState adjacent = level.getBlockState(stem);
			if (adjacent.is(attachedStem) && adjacent.getValue(BlockStateProperties.HORIZONTAL_FACING) == side.getOpposite()
				&& owned.at(level, stem)) return true;
		}
		return false;
	}

	private static Block blockOf(String id) {
		return BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(id));
	}
}
