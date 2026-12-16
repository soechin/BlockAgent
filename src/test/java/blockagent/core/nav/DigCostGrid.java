package blockagent.core.nav;

import java.util.Set;

/**
 * 離線場景用：在原本的地形上加上受保護的方塊與自己墊的方塊，照遊戲裡 {@code NavWindow} 的規則回答挖掘的代價。
 * 受保護的方塊不能挖；自己墊的方塊照 {@link NavCosts#OWN_SCAFFOLD_BREAK_PENALTY_TICKS}；
 * 直接貼著受保護方塊的照 {@link NavCosts#TOUCHING_PROTECTED_BREAK_PENALTY_TICKS}，
 * 只在斜角碰到的照 {@link NavCosts#BESIDE_PROTECTED_BREAK_PENALTY_TICKS}。
 */
final class DigCostGrid implements NavGrid {
	private final NavGrid base;
	private final Set<Long> guarded;
	private final Set<Long> scaffold;

	/** {@code guarded}、{@code scaffold} 是 {@link Goal#key} 編的位置。 */
	DigCostGrid(NavGrid base, Set<Long> guarded, Set<Long> scaffold) {
		this.base = base;
		this.guarded = guarded;
		this.scaffold = scaffold;
	}

	@Override
	public double breakPenaltyTicks(int x, int y, int z) {
		if (scaffold.contains(Goal.key(x, y, z))) return NavCosts.OWN_SCAFFOLD_BREAK_PENALTY_TICKS;
		double penalty = NavCosts.BREAK_PENALTY_TICKS;
		for (int dx = -1; dx <= 1; dx++) {
			for (int dy = -1; dy <= 1; dy++) {
				for (int dz = -1; dz <= 1; dz++) {
					if (!guarded.contains(Goal.key(x + dx, y + dy, z + dz))) continue;
					if (Math.abs(dx) + Math.abs(dy) + Math.abs(dz) == 1) return NavCosts.TOUCHING_PROTECTED_BREAK_PENALTY_TICKS;
					penalty = NavCosts.BESIDE_PROTECTED_BREAK_PENALTY_TICKS;
				}
			}
		}
		return penalty;
	}

	@Override
	public Cell cell(int x, int y, int z) {
		return base.cell(x, y, z);
	}

	@Override
	public boolean canBreak(int x, int y, int z) {
		return !guarded.contains(Goal.key(x, y, z)) && base.canBreak(x, y, z);
	}

	@Override
	public boolean canPlace(int x, int y, int z) {
		return base.canPlace(x, y, z);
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
