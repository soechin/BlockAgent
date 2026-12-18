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

	/** 守門員與禁墊腳規則是否允許尋路在這一格放墊腳方塊。 */
	boolean canPlace(int x, int y, int z);

	/**
	 * 尋路挖掉 (x, y, z) 這一格除了挖的時間另外加的成本(tick)。預設是 {@link NavCosts#BREAK_PENALTY_TICKS}；
	 * 上層可以依位置調整(自己墊的臨時方塊便宜、緊貼人造方塊的貴)。
	 */
	default double breakPenaltyTicks(int x, int y, int z) {
		return NavCosts.BREAK_PENALTY_TICKS;
	}

	/** (x, y, z) 是自己走路時墊腳放、帳本還記著的臨時方塊(開路經過時要改成正式路面，見 {@link ActionRules#narrowOwnScaffold})。 */
	default boolean ownScaffold(int x, int y, int z) {
		return false;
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
