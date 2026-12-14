package blockagent.core.nav;

import blockagent.core.world.DoorwayPolicy;

import java.util.List;

/**
 * 路徑中的單一步驟：包含動作種類、起訖座標、預期會改動的方塊、耗用墊腳數、成本(tick)、執行逾時與中斷契約。
 * 搜尋展開、採用前重查、執行器與 {@code handsFree}/{@code canReroute} 全部共用這份資料。
 */
public record PathStep(
	MoveKind kind,
	int fromX, int fromY, int fromZ,
	int toX, int toY, int toZ,
	List<BlockChange> changes,
	int scaffoldUsed,
	double costTicks,
	int timeoutTicks,
	boolean handsNeeded,
	boolean safeToCancel
) {
	public PathStep {
		changes = changes == null ? List.of() : List.copyOf(changes);
	}

	/** 此步預期的單格方塊變更(挖掉變空氣，或靠某支撐面放入墊腳方塊)。 */
	public record BlockChange(
		ChangeKind kind,
		int x, int y, int z,
		int supportX, int supportY, int supportZ,
		DoorwayPolicy.Dir supportFaceHoriz,
		int supportFaceY
	) {
		public enum ChangeKind {
			BREAK,
			PLACE
		}

		public static BlockChange breakBlock(int x, int y, int z) {
			return new BlockChange(ChangeKind.BREAK, x, y, z, x, y, z, null, 0);
		}

		/** 放置方塊於 (x, y, z)，點擊支撐格 (supportX, supportY, supportZ) 朝向目標格的那一面。 */
		public static BlockChange placeBlock(int x, int y, int z, int supportX, int supportY, int supportZ) {
			int dx = x - supportX;
			int dy = y - supportY;
			int dz = z - supportZ;
			return new BlockChange(ChangeKind.PLACE, x, y, z, supportX, supportY, supportZ,
				DoorwayPolicy.Dir.fromStep(dx, dz), dy);
		}
	}

	public int breakCount() {
		int n = 0;
		for (BlockChange c : changes) if (c.kind() == BlockChange.ChangeKind.BREAK) n++;
		return n;
	}

	public int placeCount() {
		int n = 0;
		for (BlockChange c : changes) if (c.kind() == BlockChange.ChangeKind.PLACE) n++;
		return n;
	}
}
