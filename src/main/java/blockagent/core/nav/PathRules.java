package blockagent.core.nav;

/**
 * 走路的一方對導航的要求。導航每次算路前照這份要求設定自己，沒有人提要求時用 {@link #FREE}。
 *
 * @param breaks        可以挖方塊開路
 * @param places        可以放方塊墊腳
 * @param sprints       可以衝刺
 * @param maxFall       沒有水接時最多摔幾格；{@link #DEFAULT_FALL} 表示用導航自己的上限
 * @param cheapScaffold 放方塊墊腳不加額外成本；確定只能靠墊高才到得了時才用，平常加成本是為了有路就走路
 * @param portals       可以走進傳送門
 * @param approach      算不出完整路線時，可以先走到確認回得來、離目的地更近的地方(目的地固定的 {@code goto}，與 {@code hunt} 走向目標時用；
 *                      hunt 自己看每一趟有沒有走近，見 {@code HuntTask.MIN_TRIP_GAIN})
 * @param closesDoors   穿過自己點開的木門或柵欄門後回頭關上(見 {@link DoorClosing})；自己管門的任務(畜欄)關掉
 * @param builds        開路(make_path)：挖、放、走只照花的時間計價，不加「有路就別動地形」的加價；每一步做完都要走得回去
 *                      ({@code Pathfinder})；放下的方塊是正式方塊；挖開會流進水的格子不挖；腳下是岩漿或岩漿塊時鋪成實心(見 {@link MoveKind#PAVE})
 * @param padsStart     開路時起點是這條路的起點：第一步連起點那一格的落腳處一起補好(見 {@code ActionRules.withLandingPad})。
 *                      開到一半重算時起點是人剛好站的地方(可能踩在路邊那一格上)，不補
 */
public record PathRules(boolean breaks, boolean places, boolean sprints, int maxFall, boolean cheapScaffold, boolean portals,
						boolean approach, boolean closesDoors, boolean builds, boolean padsStart) {
	public static final int DEFAULT_FALL = 0;
	public static final PathRules FREE = new PathRules(true, true, true, DEFAULT_FALL, false, false, false, true, false, false);

	/** 只用走的：不挖也不放。 */
	public PathRules walkOnly() {
		return new PathRules(false, false, sprints, maxFall, cheapScaffold, portals, approach, closesDoors, builds, padsStart);
	}

	public PathRules places(boolean allowed) {
		return new PathRules(breaks, allowed, sprints, maxFall, cheapScaffold, portals, approach, closesDoors, builds, padsStart);
	}

	public PathRules noSprint() {
		return new PathRules(breaks, places, false, maxFall, cheapScaffold, portals, approach, closesDoors, builds, padsStart);
	}

	/** 摔落上限放寬到至少 {@code blocks} 格。 */
	public PathRules fallUpTo(int blocks) {
		return new PathRules(breaks, places, sprints, Math.max(maxFall, blocks), cheapScaffold, portals, approach, closesDoors, builds, padsStart);
	}

	/** 摔落上限收緊到最多 {@code blocks} 格。 */
	public PathRules fallAtMost(int blocks) {
		int limit = maxFall == DEFAULT_FALL ? blocks : Math.min(maxFall, blocks);
		return new PathRules(breaks, places, sprints, limit, cheapScaffold, portals, approach, closesDoors, builds, padsStart);
	}

	public PathRules cheapScaffold(boolean cheap) {
		return new PathRules(breaks, places, sprints, maxFall, cheap, portals, approach, closesDoors, builds, padsStart);
	}

	public PathRules portals(boolean allowed) {
		return new PathRules(breaks, places, sprints, maxFall, cheapScaffold, allowed, approach, closesDoors, builds, padsStart);
	}

	public PathRules approach(boolean allowed) {
		return new PathRules(breaks, places, sprints, maxFall, cheapScaffold, portals, allowed, closesDoors, builds, padsStart);
	}

	public PathRules closesDoors(boolean allowed) {
		return new PathRules(breaks, places, sprints, maxFall, cheapScaffold, portals, approach, allowed, builds, padsStart);
	}

	public PathRules padsStart(boolean on) {
		return new PathRules(breaks, places, sprints, maxFall, cheapScaffold, portals, approach, closesDoors, builds, on);
	}

	/** 開路：見 {@code builds}。 */
	public PathRules builds(boolean on) {
		return new PathRules(breaks, places, sprints, maxFall, cheapScaffold, portals, approach, closesDoors, on, padsStart);
	}
}
