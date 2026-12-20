package blockagent.core.nav;

import blockagent.core.world.DoorwayPolicy;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** 合成地形建構器(純 {@code core} 測試輔助，不引用 Minecraft 類別)。 */
final class SyntheticGrid implements NavGrid {
	private final Map<Long, Cell> cells = new HashMap<>();
	private final Set<Long> protectedBlocks = new HashSet<>();
	/** 不准挖的格子答得出的原因(哪一種保護，{@link NavGrid#breakDenial})；沒寫的答不出。 */
	private final Map<Long, String> denials = new HashMap<>();
	private final Set<Long> noScaffold = new HashSet<>();
	private final Map<Long, Double> dangerMult = new HashMap<>();
	private final Map<Long, Double> transientPen = new HashMap<>();
	private final Set<String> ironSwitches = new HashSet<>();
	private final Set<Long> pressurePlates = new HashSet<>();
	private final Set<Long> unloaded = new HashSet<>();
	private final Set<String> breathEdges = new HashSet<>();
	private Predicate<int[]> partialStop = _ -> true;
	private static final Cell GROUND_SURFACE = Cell.solid(15.0, true, true);
	private static final Cell GROUND_BELOW = Cell.solid(15.0, true, false);

	private Cell defaultCell = Cell.AIR;
	private int groundTop = Integer.MIN_VALUE;
	private int groundBottom = Integer.MAX_VALUE;

	SyntheticGrid defaultCell(Cell c) {
		this.defaultCell = c;
		return this;
	}

	/**
	 * 鋪一片沒有邊界的地層：沒有另外設定的格子，{@code bottomY}–{@code topY} 之間一律是可挖的實心方塊。
	 * 不佔記憶體，給需要大片平地的實驗用。
	 */
	SyntheticGrid ground(int topY, int bottomY) {
		this.groundTop = topY;
		this.groundBottom = bottomY;
		return this;
	}

	SyntheticGrid set(int x, int y, int z, Cell c) {
		long k = Goal.key(x, y, z);
		unloaded.remove(k);
		cells.put(k, c);
		return this;
	}

	SyntheticGrid floor(int x0, int z0, int x1, int z1, int y) {
		return fill(x0, y, z0, x1, y, z1, Cell.solid(15.0, true, true));
	}

	SyntheticGrid fill(int x0, int y0, int z0, int x1, int y1, int z1, Cell c) {
		for (int x = Math.min(x0, x1); x <= Math.max(x0, x1); x++) {
			for (int y = Math.min(y0, y1); y <= Math.max(y0, y1); y++) {
				for (int z = Math.min(z0, z1); z <= Math.max(z0, z1); z++) {
					set(x, y, z, c);
				}
			}
		}
		return this;
	}

	SyntheticGrid air(int x, int y, int z) {
		return set(x, y, z, Cell.AIR);
	}

	SyntheticGrid stone(int x, int y, int z) {
		return set(x, y, z, Cell.solid(15.0, true, true));
	}

	SyntheticGrid bedrock(int x, int y, int z) {
		return set(x, y, z, Cell.solid(Double.POSITIVE_INFINITY, false, true));
	}

	SyntheticGrid water(int x, int y, int z) {
		return set(x, y, z, new Cell(Cell.StateKind.KNOWN, 0.0, 0.0, List.of(),
			false, true, true, Cell.FluidKind.WATER, Cell.ClimbKind.NONE, Cell.DoorKind.NONE,
			null, false, false, false, Cell.HazardKind.NONE, false, false, true, Double.POSITIVE_INFINITY));
	}

	SyntheticGrid lava(int x, int y, int z) {
		return set(x, y, z, new Cell(Cell.StateKind.KNOWN, 0.0, 0.0, List.of(),
			false, false, false, Cell.FluidKind.LAVA, Cell.ClimbKind.NONE, Cell.DoorKind.NONE,
			null, false, false, false, Cell.HazardKind.LAVA, false, false, true, Double.POSITIVE_INFINITY));
	}

	SyntheticGrid ladder(int x, int y, int z) {
		return set(x, y, z, new Cell(Cell.StateKind.KNOWN, 0.0, 0.0, List.of(),
			false, true, false, Cell.FluidKind.NONE, Cell.ClimbKind.LADDER, Cell.DoorKind.NONE,
			null, false, false, false, Cell.HazardKind.NONE, false, true, true, 10.0));
	}

	SyntheticGrid bottomSlab(int x, int y, int z) {
		return set(x, y, z, new Cell(Cell.StateKind.KNOWN, 0.0, 0.5, List.of(new Box3(0, 0, 0, 1, 0.5, 1)),
			true, true, false, Cell.FluidKind.NONE, Cell.ClimbKind.NONE, Cell.DoorKind.NONE,
			null, false, false, false, Cell.HazardKind.NONE, false, true, true, 15.0));
	}

	SyntheticGrid fence(int x, int y, int z) {
		return set(x, y, z, new Cell(Cell.StateKind.KNOWN, 0.0, 1.5, List.of(new Box3(0.375, 0, 0.375, 0.625, 1.5, 0.625)),
			false, false, false, Cell.FluidKind.NONE, Cell.ClimbKind.NONE, Cell.DoorKind.NONE,
			null, false, false, false, Cell.HazardKind.NONE, false, true, true, 15.0));
	}

	/**
	 * 柵欄門。關著時門板厚 4、高 24 像素，橫在格子正中(javap 26.3 {@code FenceGateBlock} 的 {@code Block.column(16, 4, 0, 24)}，
	 * 朝東西時轉 90 度)：朝東西的門板沿 z 方向、從 x 方向穿過，朝南北的反過來。開著時沒有碰撞。
	 */
	SyntheticGrid fenceGate(int x, int y, int z, DoorwayPolicy.Dir facing, boolean open) {
		boolean alongZ = facing.dx != 0;
		Box3 panel = alongZ ? new Box3(6 / 16.0, 0, 0, 10 / 16.0, 1.5, 1) : new Box3(0, 0, 6 / 16.0, 1, 1.5, 10 / 16.0);
		return set(x, y, z, new Cell(Cell.StateKind.KNOWN, 0.0, open ? 0.0 : 1.5, open ? List.of() : List.of(panel),
			false, open, false, Cell.FluidKind.NONE, Cell.ClimbKind.NONE, Cell.DoorKind.FENCE_GATE,
			facing, false, open, false, Cell.HazardKind.NONE, false, true, true, 15.0));
	}

	SyntheticGrid woodDoor(int x, int y, int z, DoorwayPolicy.Dir facing, boolean open) {
		Cell lower = new Cell(Cell.StateKind.KNOWN, 0.0, 1.0, List.of(),
			false, open, false, Cell.FluidKind.NONE, Cell.ClimbKind.NONE, Cell.DoorKind.WOOD_DOOR,
			facing, false, open, false, Cell.HazardKind.NONE, false, true, false, 15.0);
		set(x, y, z, lower);
		set(x, y + 1, z, lower);
		return this;
	}

	SyntheticGrid ironDoor(int x, int y, int z, DoorwayPolicy.Dir facing, boolean open) {
		Cell lower = new Cell(Cell.StateKind.KNOWN, 0.0, 1.0, List.of(),
			false, open, false, Cell.FluidKind.NONE, Cell.ClimbKind.NONE, Cell.DoorKind.IRON_DOOR,
			facing, false, open, false, Cell.HazardKind.NONE, false, false, false, Double.POSITIVE_INFINITY);
		set(x, y, z, lower);
		set(x, y + 1, z, lower);
		return this;
	}

	SyntheticGrid ironSwitch(int fromX, int fromY, int fromZ, int doorX, int doorY, int doorZ) {
		ironSwitches.add(fromX + "," + fromY + "," + fromZ + "->" + doorX + "," + doorY + "," + doorZ);
		return this;
	}

	SyntheticGrid pressurePlate(int x, int y, int z) {
		pressurePlates.add(Goal.key(x, y, z));
		return this;
	}

	SyntheticGrid protect(int x, int y, int z) {
		protectedBlocks.add(Goal.key(x, y, z));
		return this;
	}

	/** 不准挖，答得出是哪一種保護({@link NavGrid#breakDenial})。 */
	SyntheticGrid protect(int x, int y, int z, String denial) {
		denials.put(Goal.key(x, y, z), denial);
		return protect(x, y, z);
	}

	SyntheticGrid protectBox(int x0, int y0, int z0, int x1, int y1, int z1) {
		for (int x = Math.min(x0, x1); x <= Math.max(x0, x1); x++) {
			for (int y = Math.min(y0, y1); y <= Math.max(y0, y1); y++) {
				for (int z = Math.min(z0, z1); z <= Math.max(z0, z1); z++) {
					protect(x, y, z);
				}
			}
		}
		return this;
	}

	SyntheticGrid noScaffold(int x, int y, int z) {
		noScaffold.add(Goal.key(x, y, z));
		return this;
	}

	SyntheticGrid unload(int x, int y, int z) {
		unloaded.add(Goal.key(x, y, z));
		return this;
	}

	SyntheticGrid unloadColumn(int x, int z, int yMin, int yMax) {
		for (int y = yMin; y <= yMax; y++) unload(x, y, z);
		return this;
	}

	SyntheticGrid danger(int x, int y, int z, double mult) {
		dangerMult.put(Goal.key(x, y, z), mult);
		return this;
	}

	/** 部分路徑只准停在符合條件的格子(參數是 {x, y, z})。 */
	SyntheticGrid partialStop(Predicate<int[]> allowed) {
		partialStop = allowed;
		return this;
	}

	/** 從 a 走到 b 會穿過龍息雲。 */
	SyntheticGrid breathAcross(int ax, int ay, int az, int bx, int by, int bz) {
		breathEdges.add(ax + "," + ay + "," + az + ">" + bx + "," + by + "," + bz);
		return this;
	}

	SyntheticGrid transientPenalty(int x, int y, int z, double penalty) {
		transientPen.put(Goal.key(x, y, z), penalty);
		return this;
	}

	@Override
	public Cell cell(int x, int y, int z) {
		long k = Goal.key(x, y, z);
		if (unloaded.contains(k)) return Cell.UNLOADED;
		Cell c = cells.get(k);
		if (c != null) return c;
		if (y <= groundTop && y >= groundBottom) return y == groundTop ? GROUND_SURFACE : GROUND_BELOW;
		return defaultCell;
	}

	@Override
	public boolean canBreak(int x, int y, int z) {
		return !protectedBlocks.contains(Goal.key(x, y, z));
	}

	@Override
	public String breakDenial(int x, int y, int z) {
		return denials.get(Goal.key(x, y, z));
	}

	@Override
	public boolean canPlace(int x, int y, int z) {
		return !noScaffold.contains(Goal.key(x, y, z));
	}

	@Override
	public double dangerMultiplier(int x, int y, int z) {
		return dangerMult.getOrDefault(Goal.key(x, y, z), 1.0);
	}

	@Override
	public boolean partialStopAllowed(int x, int y, int z) {
		return partialStop.test(new int[]{x, y, z});
	}

	@Override
	public boolean breathBlocked(int ax, int ay, int az, int bx, int by, int bz) {
		return breathEdges.contains(ax + "," + ay + "," + az + ">" + bx + "," + by + "," + bz);
	}

	@Override
	public double transientPenalty(int x, int y, int z) {
		return transientPen.getOrDefault(Goal.key(x, y, z), 0.0);
	}

	@Override
	public boolean hasIronDoorSwitch(int fromX, int fromY, int fromZ, int doorX, int doorY, int doorZ) {
		return ironSwitches.contains(fromX + "," + fromY + "," + fromZ + "->" + doorX + "," + doorY + "," + doorZ);
	}

	@Override
	public boolean hasPressurePlate(int x, int y, int z) {
		return pressurePlates.contains(Goal.key(x, y, z));
	}
}
