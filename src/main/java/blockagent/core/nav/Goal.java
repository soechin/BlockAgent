package blockagent.core.nav;

import java.util.List;
import java.util.Set;

/**
 * 導航的目標：腳站到哪些格子算到了。每一種都不可變，建好以後可以交給尋路執行緒讀(docs/DEV_RULES.md §3)。
 * 座標都是腳所在的方塊格。
 */
public sealed interface Goal {
	/** 腳在 (x,y,z) 這格算不算到了。 */
	boolean reached(int x, int y, int z);

	/**
	 * 從 (x,y,z) 到目標大約還差幾格：水平可以走斜線，上下一格算一格，不看地形。
	 * 只用來比遠近、看有沒有進展；到了不保證是 0(見各型別)。
	 */
	double distance(int x, int y, int z);

	/** 站上這一格。 */
	record Block(int x, int y, int z) implements Goal {
		@Override
		public boolean reached(int px, int py, int pz) {
			return px == x && py == y && pz == z;
		}

		@Override
		public double distance(int px, int py, int pz) {
			return blocks(px - x, py - y, pz - z);
		}
	}

	/** 離這一格的直線距離在 {@code range} 格內。 */
	record Near(int x, int y, int z, int range) implements Goal {
		@Override
		public boolean reached(int px, int py, int pz) {
			long dx = (long) px - x, dy = (long) py - y, dz = (long) pz - z;
			return dx * dx + dy * dy + dz * dz <= (long) range * range;
		}

		@Override
		public double distance(int px, int py, int pz) {
			return Math.max(0, blocks(px - x, py - y, pz - z) - range);
		}
	}

	/**
	 * 站到這個方塊旁邊，伸手搆得到：腳或頭跟它同一格或貼著它的一面。
	 * 腳的高度比方塊低時多容許一格，因為頭在腳上面一格。
	 */
	record Beside(int x, int y, int z) implements Goal {
		@Override
		public boolean reached(int px, int py, int pz) {
			int dy = py - y;
			return Math.abs(px - x) + Math.abs(dy < 0 ? dy + 1 : dy) + Math.abs(pz - z) <= 1;
		}

		@Override
		public double distance(int px, int py, int pz) {
			return Math.max(0, blocks(px - x, py - y, pz - z) - 1);
		}
	}

	/** 這一欄，高度不拘。 */
	record Column(int x, int z) implements Goal {
		@Override
		public boolean reached(int px, int py, int pz) {
			return px == x && pz == z;
		}

		@Override
		public double distance(int px, int py, int pz) {
			return flat(px - x, pz - z);
		}
	}

	/** 水平距離在 {@code range} 格內，高度不拘。 */
	record NearColumn(int x, int z, int range) implements Goal {
		@Override
		public boolean reached(int px, int py, int pz) {
			long dx = (long) px - x, dz = (long) pz - z;
			return dx * dx + dz * dz <= (long) range * range;
		}

		@Override
		public double distance(int px, int py, int pz) {
			return Math.max(0, flat(px - x, pz - z) - range);
		}
	}

	/** 水平座標。 */
	record Spot(int x, int z) {
	}

	/** 離開 {@code from} 的每一點：水平距離都不小於 {@code distance}，高度不拘。 */
	record Away(List<Spot> from, double distance) implements Goal {
		public Away {
			if (from.isEmpty()) throw new IllegalArgumentException("from 不能是空的");
			from = List.copyOf(from);
		}

		@Override
		public boolean reached(int px, int py, int pz) {
			// 門檻取整數(無條件捨去)，跟格子座標算出來的距離平方比
			int min = (int) (distance * distance);
			for (Spot s : from) {
				long dx = (long) px - s.x(), dz = (long) pz - s.z();
				if (dx * dx + dz * dz < min) return false;
			}
			return true;
		}

		@Override
		public double distance(int px, int py, int pz) {
			double missing = 0;
			for (Spot s : from) missing = Math.max(missing, distance - Math.hypot(px - s.x(), pz - s.z()));
			return missing;
		}
	}

	/**
	 * 一組挑好的落腳格({@link #key} 編碼)，站上其中任一格就算到。距離照中心那一欄與參考層 {@code layerY} 估，
	 * 所以到了不一定是 0。
	 */
	record Landing(int x, int z, int range, int layerY, Set<Long> cells) implements Goal {
		public Landing {
			cells = Set.copyOf(cells);
		}

		@Override
		public boolean reached(int px, int py, int pz) {
			return cells.contains(key(px, py, pz));
		}

		@Override
		public double distance(int px, int py, int pz) {
			return blocks(px - x, py - layerY, pz - z);
		}

		/** 範圍內沒有任何落腳格。 */
		public boolean isEmpty() {
			return cells.isEmpty();
		}
	}

	/**
	 * 開路({@code make_path})：沿 (fromX, fromZ) 到 (toX, toZ) 的直線開一條路到目的地。起點是這次開路開工時站的位置，
	 * 中途重排也照同一條線({@link RoadLine})。腳站上目的地那一欄就算到；{@code toY} 不是 null 時還要站在那個高度。
	 */
	record Road(int fromX, int fromY, int fromZ, int toX, Integer toY, int toZ) implements Goal {
		@Override
		public boolean reached(int px, int py, int pz) {
			return px == toX && pz == toZ && (toY == null || py == toY);
		}

		@Override
		public double distance(int px, int py, int pz) {
			return blocks(px - toX, toY == null ? 0 : py - toY, pz - toZ);
		}

		/** 目的地本身(腳站的那一格；沒有高度時是那一欄)。 */
		public Goal destination() {
			return toY == null ? new Column(toX, toZ) : new Block(toX, toY, toZ);
		}
	}

	/** 其中任一個到了就算到。 */
	record AnyOf(List<Goal> goals) implements Goal {
		public AnyOf {
			if (goals.isEmpty()) throw new IllegalArgumentException("goals 不能是空的");
			goals = List.copyOf(goals);
		}

		@Override
		public boolean reached(int px, int py, int pz) {
			for (Goal g : goals) {
				if (g.reached(px, py, pz)) return true;
			}
			return false;
		}

		@Override
		public double distance(int px, int py, int pz) {
			double best = Double.POSITIVE_INFINITY;
			for (Goal g : goals) best = Math.min(best, g.distance(px, py, pz));
			return best;
		}
	}

	/** {@code goal} 裡面只認 {@code region} 內的格子。距離照 {@code goal} 估。 */
	record Within(Goal goal, Region region) implements Goal {
		@Override
		public boolean reached(int px, int py, int pz) {
			return goal.reached(px, py, pz) && region.contains(px, py, pz);
		}

		@Override
		public double distance(int px, int py, int pz) {
			return goal.distance(px, py, pz);
		}
	}

	/** 一塊範圍。實作必須不可變：尋路執行緒會讀。 */
	@FunctionalInterface
	interface Region {
		boolean contains(int x, int y, int z);
	}

	/** 紀錄用的簡短寫法：種類與座標，例如 {@code near 12,-57,3 r=1}。組合的目標最多寫出前 {@link #DESCRIBED_PARTS} 個。 */
	static String describe(Goal goal) {
		return switch (goal) {
			case Block b -> "block " + b.x() + "," + b.y() + "," + b.z();
			case Near n -> "near " + n.x() + "," + n.y() + "," + n.z() + " r=" + n.range();
			case Beside b -> "beside " + b.x() + "," + b.y() + "," + b.z();
			case Column c -> "column " + c.x() + "," + c.z();
			case NearColumn c -> "column " + c.x() + "," + c.z() + " r=" + c.range();
			case Away a -> "away d=" + a.distance() + " from=" + listed(a.from(), s -> s.x() + "," + s.z(), ";");
			case Landing l -> "landing " + l.x() + "," + l.z() + " r=" + l.range() + " y=" + l.layerY() + " cells=" + l.cells().size();
			case Road r -> "road " + r.fromX() + "," + r.fromY() + "," + r.fromZ() + ">" + r.toX() + "," + (r.toY() == null ? "?" : r.toY()) + "," + r.toZ();
			case AnyOf any -> "any(" + listed(any.goals(), Goal::describe, " | ") + ")";
			case Within w -> describe(w.goal()) + " within_region";
		};
	}

	/** {@link #describe} 組合目標寫出的個數上限(設計取捨：紀錄一行看得完，其餘只寫還有幾個)。 */
	int DESCRIBED_PARTS = 3;

	private static <T> String listed(List<T> items, java.util.function.Function<T, String> one, String separator) {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < Math.min(items.size(), DESCRIBED_PARTS); i++) {
			if (i > 0) sb.append(separator);
			sb.append(one.apply(items.get(i)));
		}
		if (items.size() > DESCRIBED_PARTS) sb.append(separator).append('+').append(items.size() - DESCRIBED_PARTS);
		return sb.toString();
	}

	/** 落腳格的編碼。 */
	static long key(int x, int y, int z) {
		return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
	}

	/** 水平走斜線的格數。 */
	private static double flat(long dx, long dz) {
		long ax = Math.abs(dx), az = Math.abs(dz);
		return Math.max(ax, az) + (Math.sqrt(2) - 1) * Math.min(ax, az);
	}

	private static double blocks(long dx, long dy, long dz) {
		return flat(dx, dz) + Math.abs(dy);
	}
}
