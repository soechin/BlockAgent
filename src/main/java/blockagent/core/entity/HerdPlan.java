package blockagent.core.entity;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 引導動物進圍欄(herd)的純邏輯：圍欄範圍與邊、柵欄門往外的那一格、進圍欄後站哪裡、帶隊時走或等，以及拜訪順序。
 * 不依賴 Minecraft 類別，座標只用整數。
 */
public final class HerdPlan {
	/** 動物被食物引誘時停在離玩家這麼近(javap 26.3 {@code TemptGoal.DEFAULT_STOP_DISTANCE} = 2.5)。 */
	public static final double TEMPT_STOP_DISTANCE = 2.5;
	/**
	 * 引誘中斷後多久才會再被引誘(遊戲 tick)：{@code TemptGoal.stop} 設 {@code calmDown = reducedTickDelay(100)}，
	 * {@code Goal.reducedTickDelay} 除以 2 向上取整，需 50 次 {@code canUse} 遞減。按每兩個遊戲 tick 檢查一次估算，實際還受排程與其他目標影響。
	 */
	public static final int TEMPT_CALM_DOWN_TICKS = 100;
	/**
	 * 被引誘的動物追上來後最遠離玩家多遠才繼續走：牠停在 {@link #TEMPT_STOP_DISTANCE}，排在牠後面的一隻再遠一個身位。
	 * 設計取捨：加 1.5 格(羊、牛的碰撞箱寬 0.9 格，加上牠們之間的間隔)，容得下第二排；更多隻排成三排以上時前面的會等不到最後一排。
	 */
	public static final double LURE_RESUME = TEMPT_STOP_DISTANCE + 1.5;
	/**
	 * 被引誘的動物落後超過這麼遠就停下來等：超過 10 格牠就不再被引誘(javap 26.3 {@code Attributes.TEMPT_RANGE} 預設 10.0)。
	 * 設計取捨：預留 3 格給人停下來前多走的距離，留越多越常停；3 格沒有量過。
	 */
	public static final double LURE_PAUSE = 7;
	/** 拴繩牽著時，彈性距離外 1 格內就算跟上：拴繩在彈性距離內是鬆的，不會再把牠往前拉(幾何推導)。 */
	public static final double LEAD_RESUME_SLACK = 1;
	/**
	 * 拴繩牽著時，離斷線距離還有這麼多就停下來等：超過 12 格拴繩就斷、6 格內是鬆的
	 * (javap 26.3 {@code Leashable.leashSnapDistance} = 12.0、{@code leashElasticDistance} = 6.0)。
	 * 設計取捨：保留斷線距離的四分之一給人的慣性與動物被拉回的回彈；3 格沒有量過。
	 */
	public static final double LEAD_PAUSE_MARGIN = 3;
	/**
	 * 站在正對門那條直線上至少要離門幾格，跟進來的動物才會停在圍欄裡：動物停在離玩家 {@link #TEMPT_STOP_DISTANCE} 處，
	 * 中心要過門內第一格的中心(門 + 1.5 格)，2.5 + 1.5 = 4(幾何推導)。
	 */
	public static final int LANE_MIN_CELLS = (int) Math.ceil(TEMPT_STOP_DISTANCE + 1.5);
	/** 擠在門口時換站位，離引誘停止距離兩邊至少留這麼多(格)：設計取捨，動物小幅晃動時不會改變誰停誰走；留越多，合適的站位越少。 */
	public static final double NUDGE_MARGIN = 0.2;
	/** 圍欄的上下容許：動物站在半磚、乾草塊或剛跳起來時方塊座標會差一格(碰撞箱高度推導)。 */
	public static final int PEN_Y_SLACK = 1;
	/**
	 * 門口：欄內動物離門那格中心(水平，格)比這近，人進出時會被擠出去或趁門開著走出去(gametest 實測，溜出去的牛開門時離門中心約 1.15 格，
	 * 開門時 1.66 格的小牛幾秒內就走到門邊；herd 解繩後停在 x≈5.0、正對 x=4 的門的牛被出門的人推出去)。2 格涵蓋門內那格與左右兩格。
	 */
	public static final double DOORWAY_RADIUS = 2.0;

	/** 帶隊時現在要走還是停下來等落後的動物。 */
	public enum Pace {WALK, WAIT}

	/** 走與等的門檻：最遠那隻離玩家 ≤ {@code resume} 才繼續走，&gt; {@code pause} 就停下來等(中間保持原狀，避免邊界抖動)。 */
	public record Gait(double resume, double pause) {
	}

	/** 手持食物引誘。 */
	public static Gait lure() {
		return new Gait(LURE_RESUME, LURE_PAUSE);
	}

	/** 用拴繩牽：{@code elastic}、{@code snap} 是原版 {@code Leashable.leashElasticDistance}、{@code leashSnapDistance}(預設 6、12)。 */
	public static Gait lead(double elastic, double snap) {
		return new Gait(elastic + LEAD_RESUME_SLACK, snap - LEAD_PAUSE_MARGIN);
	}

	/** 依最遠那隻跟隨的動物離玩家多遠決定走或等；沒有跟隨的動物時傳 0。 */
	public static Pace pace(Pace current, double farthest, Gait gait) {
		if (current == Pace.WALK && farthest > gait.pause()) return Pace.WAIT;
		if (current == Pace.WAIT && farthest <= gait.resume()) return Pace.WALK;
		return current;
	}

	/**
	 * 圍欄內部(動物站的那幾格)：長方形({@link #between})，或從欄內往外找到的任意形狀({@link #of}，見 {@link PenScan})。
	 * 以 (x, z) 一欄一欄記，每欄記腳站的高度範圍。
	 */
	public static final class Pen {
		/** 往四個方向一步 {@code {dx, dz}}：西、東、北、南。 */
		private static final int[][] SIDES = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};

		/** 每欄 (x, z) 腳站的高度 {@code {最低, 最高}}；長方形為 null。 */
		private final Map<Long, int[]> columns;
		private final int minX, minY, minZ, maxX, maxY, maxZ;

		private Pen(Map<Long, int[]> columns, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
			this.columns = columns;
			this.minX = minX;
			this.minY = minY;
			this.minZ = minZ;
			this.maxX = maxX;
			this.maxY = maxY;
			this.maxZ = maxZ;
		}

		/** 兩個角之間的長方形(含兩角)。 */
		public static Pen between(int x1, int y1, int z1, int x2, int y2, int z2) {
			return new Pen(null, Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2), Math.max(x1, x2), Math.max(y1, y2), Math.max(z1, z2));
		}

		/** 這些格子組成的圍欄(至少一格)。 */
		public static Pen of(Collection<Cell> cells) {
			Map<Long, int[]> cols = new HashMap<>();
			int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE;
			int x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
			for (Cell c : cells) {
				cols.merge(key(c.x(), c.z()), new int[]{c.y(), c.y()}, (o, n) -> new int[]{Math.min(o[0], n[0]), Math.max(o[1], n[1])});
				x0 = Math.min(x0, c.x());
				y0 = Math.min(y0, c.y());
				z0 = Math.min(z0, c.z());
				x1 = Math.max(x1, c.x());
				y1 = Math.max(y1, c.y());
				z1 = Math.max(z1, c.z());
			}
			if (cols.isEmpty()) throw new IllegalArgumentException("a pen needs at least one cell");
			return new Pen(Map.copyOf(cols), x0, y0, z0, x1, y1, z1);
		}

		private static long key(int x, int z) {
			return ((long) x << 32) | (z & 0xffffffffL);
		}

		/** 這欄腳站的高度範圍；不在圍欄裡回 null。 */
		private int[] column(int x, int z) {
			if (x < minX || x > maxX || z < minZ || z > maxZ) return null;
			return columns == null ? new int[]{minY, maxY} : columns.get(key(x, z));
		}

		public int minX() {
			return minX;
		}

		public int minY() {
			return minY;
		}

		public int minZ() {
			return minZ;
		}

		public int maxX() {
			return maxX;
		}

		public int maxY() {
			return maxY;
		}

		public int maxZ() {
			return maxZ;
		}

		/** 不是長方形，而是從欄內往外找到的形狀。 */
		public boolean shaped() {
			return columns != null;
		}

		/** 有幾欄 (x, z)。 */
		public int size() {
			return columns == null ? (maxX - minX + 1) * (maxZ - minZ + 1) : columns.size();
		}

		/** 中心(各欄中心的平均；長方形就是正中央)：{@code {x, z}}。 */
		public double[] center() {
			if (columns == null) return new double[]{(minX + maxX + 1) / 2.0, (minZ + maxZ + 1) / 2.0};
			double sx = 0, sz = 0;
			for (long k : columns.keySet()) {
				sx += (int) (k >> 32) + 0.5;
				sz += (int) k + 0.5;
			}
			return new double[]{sx / columns.size(), sz / columns.size()};
		}

		/** 這一格(方塊座標)在圍欄裡嗎；高度容許 {@link #PEN_Y_SLACK}。人或動物的身體在不在裡面用 {@link #holds}。 */
		public boolean contains(int x, int y, int z) {
			int[] col = column(x, z);
			return col != null && y >= col[0] - PEN_Y_SLACK && y <= col[1] + PEN_Y_SLACK;
		}

		/**
		 * 身體在圍欄裡嗎：{@code (x, y, z)} 是腳底中心的精確座標，{@code halfWidth} 是碰撞箱的半寬。中心那格在欄內就算；
		 * 中心落在邊上那格時，整個碰撞箱都在那格中線靠欄內的一側才算(斜角那格兩個軸都要)。
		 * 柵欄、圍牆與關著的柵欄門的碰撞都對稱跨在格子中線上(javap 26.3：{@code FenceBlock} 柱與臂寬 4/16、
		 * {@code WallBlock} 柱寬 8/16 臂寬 6/16、{@code FenceGateBlock} 門板 {@code column(16, 4, 0, 24)})，身體過不了中線：
		 * 貼著柵欄的小動物與擠進門格的人，中心常落在邊上那格，身體其實在某一側。開著的門沒有碰撞，跨在中線上的身體兩邊都不算。
		 */
		public boolean holds(double x, double y, double z, double halfWidth) {
			int bx = (int) Math.floor(x), by = (int) Math.floor(y), bz = (int) Math.floor(z);
			if (contains(bx, by, bz)) return true;
			if (!onEdge(bx, by, bz)) return false;
			double ox = x - (bx + 0.5), oz = z - (bz + 0.5);
			int sx = Math.abs(ox) >= halfWidth ? (int) Math.signum(ox) : 0, sz = Math.abs(oz) >= halfWidth ? (int) Math.signum(oz) : 0;
			return sx != 0 && contains(bx + sx, by, bz) || sz != 0 && contains(bx, by, bz + sz) || sx != 0 && sz != 0 && contains(bx + sx, by, bz + sz);
		}

		/** 圍欄邊上(不在裡面、緊貼某一欄，含斜角)的格子：柵欄、柵欄門在這裡；高度要落在旁邊那欄的範圍內。 */
		public boolean onEdge(int x, int y, int z) {
			if (column(x, z) != null) return false;
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					int[] col = column(x + dx, z + dz);
					if (col != null && y >= col[0] && y <= col[1]) return true;
				}
			}
			return false;
		}

		/** 同 {@link #outward(int, int, int, Boolean)}，不指定優先方向。 */
		public int[] outward(int x, int y, int z) {
			return outward(x, y, z, null);
		}

		/**
		 * 邊上這格往圍欄外的那一步 {@code {dx, dz}}：反方向那格在圍欄裡、這方向那格不在，才能從裡面直直穿過這格出去。
		 * 兩個軸都行時優先 {@code alongX}(true 為東西向、false 為南北向，柵欄門的通行方向)。長方形的四角與不在邊上的格子回 null。
		 */
		public int[] outward(int x, int y, int z, Boolean alongX) {
			if (!onEdge(x, y, z)) return null;
			int[] found = null;
			for (int[] d : SIDES) {
				int[] in = column(x - d[0], z - d[1]);
				if (in == null || y < in[0] - PEN_Y_SLACK || y > in[1] + PEN_Y_SLACK || column(x + d[0], z + d[1]) != null) continue;
				if (alongX == null || alongX == (d[0] != 0)) return d.clone();
				if (found == null) found = d.clone();
			}
			return found;
		}
	}

	/** 一格座標。 */
	public record Cell(int x, int y, int z) {
		double distanceSq(double ox, double oz) {
			double dx = x + 0.5 - ox, dz = z + 0.5 - oz;
			return dx * dx + dz * dz;
		}
	}

	/**
	 * 進圍欄後站哪一格。優先站在正對門、從門往裡連續站得住的那條直線最深處(至少 {@link #LANE_MIN_CELLS} 格)：
	 * 動物沿門的方向直直走進來，停下時也離門夠遠，門關得上。
	 * 直線不夠深時，改站離門最遠的站得住的格子，一樣遠時挑離圍欄中心 {@code center} 近的。{@code out} 是門往外那一步。沒有候選回 null。
	 */
	public static Cell standSpot(List<Cell> standable, Cell gate, int[] out, double[] center) {
		if (out != null) {
			Cell lane = null;
			for (int k = 1; ; k++) {
				int x = gate.x() - out[0] * k, z = gate.z() - out[1] * k;
				Cell next = standable.stream().filter(c -> c.x() == x && c.z() == z)
					.min(Comparator.comparingInt((Cell c) -> Math.abs(c.y() - gate.y()))).orElse(null);
				if (next == null) break;
				if (k >= LANE_MIN_CELLS) lane = next;
			}
			if (lane != null) return lane;
		}
		double gx = gate.x() + 0.5, gz = gate.z() + 0.5;
		return standable.stream().max(Comparator.comparingDouble((Cell c) -> c.distanceSq(gx, gz))
			.thenComparing(Comparator.comparingDouble((Cell c) -> c.distanceSq(center[0], center[1])).reversed())).orElse(null);
	}

	/** 原版 26.3 TemptGoal.tick 用 Entity.distanceToSqr 比腳底的三維距離。站位取候選格底面中心。 */
	public record Position(double x, double y, double z) {
		private double distanceTo(Cell c) {
			double dy = y - c.y();
			return Math.sqrt(c.distanceSq(x, z) + dy * dy);
		}
	}

	/**
	 * 動物擠在門口時站哪一格：離 {@code keep} 那隻在 {@link #TEMPT_STOP_DISTANCE} 內(牠停下來讓路)，
	 * 離其他隻都在那之外(牠們繼續往裡擠)，兩邊都至少留 {@link #NUDGE_MARGIN}，挑差距最大的。
	 * 兩隻並排時一左一右，各自頂在兩旁柵欄伸向門的連接段上，誰也進不來(gametest 實測)。沒有合適的格子回 null。
	 */
	public static Cell nudgeSpot(List<Cell> standable, Position keep, List<Position> others) {
		Cell best = null;
		double bestMargin = NUDGE_MARGIN;
		for (Cell c : standable) {
			double near = TEMPT_STOP_DISTANCE - keep.distanceTo(c);
			double far = others.stream().mapToDouble(o -> o.distanceTo(c)).min().orElse(Double.POSITIVE_INFINITY)
				- TEMPT_STOP_DISTANCE;
			double margin = Math.min(near, far);
			if (margin >= bestMargin) {
				best = c;
				bestMargin = margin;
			}
		}
		return best;
	}

	/**
	 * 關門後、出去前站哪一格：門內第一格左右兩旁站得住的格子，挑離動物群中心({@code herd})遠的那格。
	 * 動物跟過來會停在比自己更裡面的地方，出去時不會擋在路上被推出門外(玩家走過會推開動物，gametest 實測)。
	 * 兩旁都站不住回 null。
	 */
	public static Cell exitSpot(List<Cell> standable, Cell gate, int[] out, double[] herd) {
		if (out == null) return null;
		Cell best = null;
		for (int side : new int[]{1, -1}) {
			int x = gate.x() - out[0] + side * Math.abs(out[1]), z = gate.z() - out[1] + side * Math.abs(out[0]);
			Cell c = cellAt(standable, x, z, gate.y());
			if (c != null && (best == null || c.distanceSq(herd[0], herd[1]) > best.distanceSq(herd[0], herd[1]))) best = c;
		}
		return best;
	}

	/** 在 {@code (x, z)} 的欄內動物擋在門口({@link #DOORWAY_RADIUS} 內)。 */
	public static boolean inDoorway(Cell gate, double x, double z) {
		return gate.distanceSq(x, z) < DOORWAY_RADIUS * DOORWAY_RADIUS;
	}

	/** 擠開一隻動物的走法：先站到 {@code from}，再穿過牠走到 {@code to}，把牠往 {@code to} 那邊推。 */
	public record Shove(Cell from, Cell to) {
	}

	/**
	 * 把門口那隻動物({@code animal} 是牠的水平座標)擠離門口的走法：人走過會推開動物(gametest 實測)，從牠一側穿過牠走到另一側，
	 * 牠就被推往人走的方向。優先往欄內深處推，再往左右推(先推往牠偏的那一側)；{@code from} 與 {@code to} 都要站得住，
	 * {@code to} 要比牠現在離門遠。正對門、貼著門內那排的動物往裡推得從門那格出發，所以只能往旁邊推。{@code out} 是門往外那一步。沒有走法回 null。
	 */
	public static Shove shoveRoute(List<Cell> standable, Cell gate, int[] out, double[] animal) {
		if (out == null) return null;
		int ax = (int) Math.floor(animal[0]), az = (int) Math.floor(animal[1]);
		int px = Math.abs(out[1]), pz = Math.abs(out[0]);
		double side = (animal[0] - gate.x() - 0.5) * px + (animal[1] - gate.z() - 0.5) * pz;
		int s = side >= 0 ? 1 : -1;
		double now = gate.distanceSq(animal[0], animal[1]);
		for (int[] d : new int[][]{{-out[0], -out[1]}, {s * px, s * pz}, {-s * px, -s * pz}}) {
			Cell from = cellAt(standable, ax - d[0], az - d[1], gate.y()), to = cellAt(standable, ax + d[0], az + d[1], gate.y());
			if (from != null && to != null && gate.distanceSq(to.x() + 0.5, to.z() + 0.5) > now) return new Shove(from, to);
		}
		return null;
	}

	/** {@code standable} 裡在 {@code (x, z)} 那一柱、高度最接近 {@code y} 的格子；沒有回 null。 */
	private static Cell cellAt(List<Cell> standable, int x, int z, int y) {
		return standable.stream().filter(q -> q.x() == x && q.z() == z).min(Comparator.comparingInt((Cell q) -> Math.abs(q.y() - y))).orElse(null);
	}

	/** 由 {@code start} 出發，每次走向最近的下一個點的拜訪順序(回傳索引)。 */
	public static List<Integer> visitOrder(double startX, double startZ, List<double[]> points) {
		List<Integer> order = new ArrayList<>();
		boolean[] used = new boolean[points.size()];
		double x = startX, z = startZ;
		for (int n = 0; n < points.size(); n++) {
			int best = -1;
			double bestD = Double.MAX_VALUE;
			for (int i = 0; i < points.size(); i++) {
				if (used[i]) continue;
				double dx = points.get(i)[0] - x, dz = points.get(i)[1] - z, d = dx * dx + dz * dz;
				if (d < bestD) {
					bestD = d;
					best = i;
				}
			}
			used[best] = true;
			order.add(best);
			x = points.get(best)[0];
			z = points.get(best)[1];
		}
		return order;
	}
}
