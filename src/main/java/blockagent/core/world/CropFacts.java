package blockagent.core.world;

/**
 * 一種作物固定不變的特性({@link CropTable} 的一列)。長到哪個年齡、底下是不是同一種植物這類當下狀態不在這裡。
 *
 * @param block      長成的方塊 ID(不含命名空間)；靠果實收成的是藤蔓
 * @param plantItem  種下去用的物品 ID
 * @param sprout     種下去先出現的方塊 ID，和 {@code block} 不同時才有，否則是 null
 * @param tilled     種在耕地上(till_and_plant 種)；否則直接種在地面(plant 種)
 * @param harvest    收法
 * @param pickedAge  {@link Harvest#PICK} 採過後回到的年齡，大於它才採得到；其他收法是 -1
 * @param replant    收完用 {@code plantItem} 補種
 * @param fruit      {@link Harvest#FRUIT} 結出的果實方塊 ID；其他收法是 null
 * @param twoByTwo   樹苗能不能或只能 2x2 種
 * @param crowds     相鄰種會互相弄壞，至少要隔一格
 * @param needs      地面種類對了以後還要什麼才種得活
 */
public record CropFacts(String block, String plantItem, String sprout, boolean tilled, Harvest harvest, int pickedAge, boolean replant,
	String fruit, TwoByTwo twoByTwo, boolean crowds, Needs needs) {

	/** 收法。 */
	public enum Harvest {
		/** 不收(樹苗長成樹以後用 mine 砍)。 */
		NONE,
		/** 長到最大年齡後整株挖掉。 */
		BREAK,
		/** 右鍵採收，植株留著。 */
		PICK,
		/** 從底格往上長：挖底格上面那格，底格留著繼續長。 */
		COLUMN,
		/** 藤蔓留著，挖旁邊結的果實。 */
		FRUIT
	}

	/** 樹苗能不能或只能 2x2 種。 */
	public enum TwoByTwo {NO, OPTIONAL, REQUIRED}

	/** 地面種類對了以後還要什麼才種得活。 */
	public enum Needs {
		/** 只看地面。 */
		GROUND_ONLY,
		/** 地面旁邊要有水。 */
		WATER_BESIDE,
		/** 四面不能有實心方塊。 */
		CLEAR_SIDES
	}

	/** 果實掛上藤蔓後藤蔓變成的方塊 ID(原版的命名：attached_ 加藤蔓 ID)；不結果的是 null。 */
	public String attachedStem() {
		return harvest == Harvest.FRUIT ? "attached_" + block : null;
	}

	/** 最小間距：2x2 組不能重疊；{@link #crowds} 的不能相鄰。 */
	public int minSpacing(boolean group) {
		return group || crowds ? 2 : 1;
	}
}
