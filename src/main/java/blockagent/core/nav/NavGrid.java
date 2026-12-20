package blockagent.core.nav;

/**
 * 尋路器讀的世界與規則介面(純介面，不引用 Minecraft 類別)。
 * 遊戲內由 {@code game/nav} 的視窗實作，離線測試由合成地形或專案地圖實作。
 */
public interface NavGrid {
	/** 查詢 (x, y, z) 的格子屬性；未載入或超出視窗應回傳 {@link Cell#UNLOADED}。 */
	Cell cell(int x, int y, int z);

	/** 守門員與任務規則是否允許尋路順手破壞這格。 */
	boolean canBreak(int x, int y, int z);

	/**
	 * 回報用：{@link #canBreak} 是 false 的格子是哪一種保護(例：別人的方塊、傳送門框、這條路走過的地板、挖了會讓受保護的方塊掉下來)。
	 * 只在排路停下、要說明原因時問；答不出(或其實准挖)回 null。
	 */
	default String breakDenial(int x, int y, int z) {
		return null;
	}

	/** 回報用：(x, y, z) 是什麼方塊(例：{@code nether_bricks}、{@code lava (falling)})。預設照格子的分類說個大概。 */
	default String describe(int x, int y, int z) {
		return ActionRules.describeCell(cell(x, y, z));
	}

	/**
	 * 禁墊腳規則是否允許尋路在這一格放方塊。只回答規則，不看那一格現在是什麼：能不能直接放上去(可替換的方塊、岩漿)由各動作看
	 * {@link #cell}，同一步先挖掉再放的照樣准。
	 */
	boolean canPlace(int x, int y, int z);

	/**
	 * 尋路挖掉 (x, y, z) 這一格除了挖的時間另外加的成本(tick)。預設是 {@link NavCosts#BREAK_PENALTY_TICKS}；
	 * 上層可以依位置調整(自己墊的臨時方塊便宜、緊貼人造方塊的貴)。
	 */
	default double breakPenaltyTicks(int x, int y, int z) {
		return NavCosts.BREAK_PENALTY_TICKS;
	}

	/** 此格的危險成本倍數(預設 1.0；貼近火/岩漿為 10.0、怪的警戒圈為 4.0、逃出龍息雲內為 10.0)。 */
	default double dangerMultiplier(int x, int y, int z) {
		return 1.0;
	}

	/** 從 (ax, ay, az) 移到 (bx, by, bz) 是否會穿過禁入的龍息雲。 */
	default boolean breathBlocked(int ax, int ay, int az, int bx, int by, int bz) {
		return false;
	}

	/**
	 * 部分路徑(未載入邊界前、反射與戰鬥的小預算用完時先走的一段)能不能停在 (x, y, z)：上層的安全條件，
	 * 例如不停在龍息雲邊、不停在貼著火與岩漿的格子。沒有准許停下的候選時不走部分路徑。
	 */
	default boolean partialStopAllowed(int x, int y, int z) {
		return true;
	}

	/** 執行受阻時針對這一格加上的短暫成本(同一趟導航重算用，會一起進傾印)。 */
	default double transientPenalty(int x, int y, int z) {
		return 0.0;
	}

	/** 從 (fromX, fromY, fromZ) 進入位於 (doorX, doorY, doorZ) 的鐵門時，這一側是否有可觸發並供電的開關。 */
	default boolean hasIronDoorSwitch(int fromX, int fromY, int fromZ, int doorX, int doorY, int doorZ) {
		return false;
	}

	/** (x, y, z) 是否有壓力板(供過門成本與執行器判斷不搶按右鍵)。 */
	default boolean hasPressurePlate(int x, int y, int z) {
		return false;
	}
}
