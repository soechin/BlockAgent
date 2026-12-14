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

	/** 此格的危險成本倍數(預設 1.0；貼近火/岩漿為 10.0、怪的警戒圈為 4.0、逃出龍息雲內為 10.0)。 */
	default double dangerMultiplier(int x, int y, int z) {
		return 1.0;
	}

	/** 從 (ax, ay, az) 移到 (bx, by, bz) 是否會穿過禁入的龍息雲。 */
	default boolean breathBlocked(int ax, int ay, int az, int bx, int by, int bz) {
		return false;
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
