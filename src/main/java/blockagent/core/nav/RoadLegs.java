package blockagent.core.nav;

/**
 * 長路一段一段開({@code make_path})：目的地太遠，整條算不到也沒必要算，朝目的地直走、邊走邊算。
 * 每一段的目標是沿這次開路的起點到目的地那條直線往前推進 {@link #LEG} 格({@link Goal.Ahead})，站得住、離直線不超過
 * {@link #HALF_WIDTH} 格、高度離朝目的地的斜線不超過 {@link #HEIGHT_SLACK} 格就算到；離目的地不到一段時才以目的地本身為目標。
 * 直線各段之間不變，路不會隨著每段的出發點漂走。
 */
public final class RoadLegs {
	/**
	 * 一段往前推進幾格(設計取捨，離線重放 {@code FortressRoadReplayTest} 量的：一段的搜尋要遠低於開路的節點額度({@link SearchConfig#ROAD_TOTAL_BUDGET})，
	 * 在客戶端載入的範圍內。第 2 條(349 格)12、16、24、32 格比過：搜尋最多用到 834、2714、14193 個節點，32 格有 3 次用完；
	 * 停下來重算 29、22、15、12 次，路長都在直線的 1.01 到 1.04 倍。取 16：離額度遠，停的次數比 12 格少)。
	 */
	public static final int LEG = 16;
	/** 一段的終點離直線最遠幾格(設計取捨：和一段一樣長，繞過岩漿湖或山的路有地方落腳；再遠就不是朝目的地直走)。 */
	public static final int HALF_WIDTH = LEG;
	/**
	 * 目的地有高度時，一段的終點離斜線上下最多幾格。斜線每段重新瞄準：從這一段出發的腳下拉到目的地(設計取捨，離線重放
	 * {@code FortressRoadReplayTest} 與 {@code NetherRoadReplayTest} 量的：不限高度時地獄那條線先爬上去、終點前再挖下來，
	 * 回程整段重開(挖 54 放 58)，堡壘第 2 條最後兩段用完額度；斜線固定從整條路的起點拉時，回程被斜線逼著離開去程的路；
	 * 3 格時地獄那條線回程同樣整段重開；6、8 格兩條都直直開到、回程不動工，取 6)。
	 */
	public static final int HEIGHT_SLACK = 6;

	private RoadLegs() {
	}

	/**
	 * 從 (x, y, z) 出發，這一段的目標：離目的地還遠就沿起點 (fromX, fromZ) 到目的地 (toX, toZ) 的直線推進一段，否則就是 {@code destination}。
	 * 目的地有高度 {@code toY} 時，這一段的高度照從腳下朝目的地高度的斜線走(每段重新瞄準，見 {@link #HEIGHT_SLACK})；
	 * 沒有高度時是 null(高度不拘)。起點和目的地同一欄時也是 {@code destination}。
	 */
	public static Goal next(int fromX, int fromZ, int toX, Integer toY, int toZ, Goal destination, int x, int y, int z) {
		if (fromX == toX && fromZ == toZ) return destination;
		Goal.Ahead whole = new Goal.Ahead(fromX, fromZ, toX, toZ, 0, HALF_WIDTH, y, toY, HEIGHT_SLACK);
		double along = Math.max(0, whole.along(x, z));
		double reach = along + LEG;
		if (reach >= whole.length()) return destination;
		// 斜線過腳下 (along, y) 與目的地 (length, toY)，往回延伸到直線起點那一端的高度
		double baseY = toY == null ? y : y - (toY - y) * along / (whole.length() - along);
		return new Goal.Ahead(fromX, fromZ, toX, toZ, reach, HALF_WIDTH, baseY, toY, HEIGHT_SLACK);
	}
}
