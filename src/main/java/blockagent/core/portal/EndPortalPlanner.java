package blockagent.core.portal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 終界傳送門的門框配置(docs/SPEC.md S4.2k)。純座標計算，不碰遊戲物件。
 * 12 個門框圍成 5×5 去掉四角的一圈，門心是中間 3×3；原版的門框都朝內(facing 指向門心)。
 */
public final class EndPortalPlanner {
	public static final int FRAMES = 12;

	public record Cell(int x, int y, int z) {}

	/** 一個門框：座標、朝向(水平單位向量 fx,fz)與有沒有眼睛。 */
	public record Frame(int x, int y, int z, int fx, int fz, boolean eye) {
		Cell cell() {
			return new Cell(x, y, z);
		}
	}

	/**
	 * 找到的一圈門框。
	 * @param center  門心(3×3 的中間那格)
	 * @param frames  圈上找到的門框
	 * @param missing 圈上缺門框的格子
	 */
	public record Ring(Cell center, List<Frame> frames, List<Cell> missing) {
		public int eyes() {
			int n = 0;
			for (Frame f : frames) if (f.eye()) n++;
			return n;
		}

		public List<Frame> empty() {
			List<Frame> out = new ArrayList<>();
			for (Frame f : frames) if (!f.eye()) out.add(f);
			return out;
		}

		public boolean complete() {
			return missing.isEmpty();
		}
	}

	private EndPortalPlanner() {
	}

	/** 以 (x,y,z) 為門心的 12 個門框位置。 */
	public static List<Cell> ring(int x, int y, int z) {
		List<Cell> out = new ArrayList<>(FRAMES);
		for (int d = -1; d <= 1; d++) {
			out.add(new Cell(x + d, y, z - 2));
			out.add(new Cell(x + d, y, z + 2));
			out.add(new Cell(x - 2, y, z + d));
			out.add(new Cell(x + 2, y, z + d));
		}
		return out;
	}

	/** 門心周圍 3×3 的門洞。 */
	public static List<Cell> interior(int x, int y, int z) {
		List<Cell> out = new ArrayList<>(9);
		for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) out.add(new Cell(x + dx, y, z + dz));
		return out;
	}

	/**
	 * 從附近的門框找出最完整的一圈：每個門框往朝向前進 2 格、左右各偏 0–1 格當門心候選，
	 * 圈上找到最多門框的候選勝出(同分取先出現的)。一個門框都沒有回傳 null。
	 */
	public static Ring find(List<Frame> frames) {
		Map<Cell, Frame> at = new HashMap<>();
		for (Frame f : frames) at.put(f.cell(), f);
		Ring best = null;
		for (Frame f : frames) {
			for (int k = -1; k <= 1; k++) {
				// 朝向的左右方向是 (-fz, fx)
				Cell c = new Cell(f.x() + 2 * f.fx() - k * f.fz(), f.y(), f.z() + 2 * f.fz() + k * f.fx());
				List<Frame> found = new ArrayList<>();
				List<Cell> missing = new ArrayList<>();
				for (Cell r : ring(c.x(), c.y(), c.z())) {
					Frame hit = at.get(r);
					if (hit != null) found.add(hit);
					else missing.add(r);
				}
				if (best == null || found.size() > best.frames().size()) best = new Ring(c, List.copyOf(found), List.copyOf(missing));
			}
		}
		return best;
	}
}
