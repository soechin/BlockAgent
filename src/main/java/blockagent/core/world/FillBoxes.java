package blockagent.core.world;

/** 把要用同一則 /fill 處理的格子合併成長方體：從起點往 +x、+z、+y 依序擴張，每一格都要符合才擴。 */
public final class FillBoxes {
	private FillBoxes() {
	}

	@FunctionalInterface
	public interface Cell {
		boolean fits(int x, int y, int z);
	}

	/** 長方體的格數(+x、+y、+z 方向)。 */
	public record Size(int dx, int dy, int dz) {
		public int volume() {
			return dx * dy * dz;
		}
	}

	/** 起點那一格本身算符合；回傳的長方體格數不超過 {@code maxVolume}。 */
	public static Size grow(int x, int y, int z, Cell cell, int maxVolume) {
		if (maxVolume < 1) throw new IllegalArgumentException("maxVolume must be positive");
		int dx = 1;
		while (dx < maxVolume && cell.fits(x + dx, y, z)) dx++;
		int dz = 1;
		while (dx * (dz + 1) <= maxVolume && row(x, y, z + dz, dx, cell)) dz++;
		int dy = 1;
		while (dx * dz * (dy + 1) <= maxVolume && layer(x, y + dy, z, dx, dz, cell)) dy++;
		return new Size(dx, dy, dz);
	}

	private static boolean row(int x, int y, int z, int dx, Cell cell) {
		for (int i = 0; i < dx; i++) if (!cell.fits(x + i, y, z)) return false;
		return true;
	}

	private static boolean layer(int x, int y, int z, int dx, int dz, Cell cell) {
		for (int k = 0; k < dz; k++) if (!row(x, y, z + k, dx, cell)) return false;
		return true;
	}
}
