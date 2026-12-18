package blockagent.core.nav;

import java.util.HashMap;
import java.util.Map;

/**
 * 帶預期挖放的唯讀網格檢視：疊上路徑前面幾步會改的方塊(挖掉變空氣，放下變實心)，其餘照底層世界，不改動底層。
 * 採用前重查({@link PathValidator})與開路每一步的回程檢查({@link Pathfinder})共用。
 */
final class OverlayGrid implements NavGrid {
	private final NavGrid base;
	private final Map<Long, Cell> overrides = new HashMap<>();

	OverlayGrid(NavGrid base) {
		this.base = base;
	}

	private void apply(PathStep.BlockChange change) {
		long key = Goal.key(change.x(), change.y(), change.z());
		Cell orig = cell(change.x(), change.y(), change.z());
		if (change.kind() == PathStep.BlockChange.ChangeKind.BREAK) {
			overrides.put(key, Cell.AIR.withOpenSky(orig.openSky()));
		} else {
			overrides.put(key, Cell.scaffold(orig.openSky()));
		}
	}

	void apply(PathStep step) {
		for (PathStep.BlockChange ch : step.changes()) apply(ch);
	}

	@Override
	public Cell cell(int x, int y, int z) {
		Cell ov = overrides.get(Goal.key(x, y, z));
		return ov != null ? ov : base.cell(x, y, z);
	}

	@Override
	public boolean canBreak(int x, int y, int z) {
		Cell ov = overrides.get(Goal.key(x, y, z));
		return ov != null ? ov.breakable() : base.canBreak(x, y, z);
	}

	@Override
	public boolean canPlace(int x, int y, int z) {
		return base.canPlace(x, y, z);
	}

	@Override
	public double breakPenaltyTicks(int x, int y, int z) {
		return base.breakPenaltyTicks(x, y, z);
	}

	@Override
	public boolean ownScaffold(int x, int y, int z) {
		return !overrides.containsKey(Goal.key(x, y, z)) && base.ownScaffold(x, y, z);
	}

	@Override
	public double dangerMultiplier(int x, int y, int z) {
		return base.dangerMultiplier(x, y, z);
	}

	@Override
	public boolean breathBlocked(int ax, int ay, int az, int bx, int by, int bz) {
		return base.breathBlocked(ax, ay, az, bx, by, bz);
	}

	@Override
	public boolean partialStopAllowed(int x, int y, int z) {
		return base.partialStopAllowed(x, y, z);
	}

	@Override
	public double transientPenalty(int x, int y, int z) {
		return base.transientPenalty(x, y, z);
	}

	@Override
	public boolean hasIronDoorSwitch(int fromX, int fromY, int fromZ, int doorX, int doorY, int doorZ) {
		return base.hasIronDoorSwitch(fromX, fromY, fromZ, doorX, doorY, doorZ);
	}

	@Override
	public boolean hasPressurePlate(int x, int y, int z) {
		return base.hasPressurePlate(x, y, z);
	}
}
