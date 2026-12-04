package blockagent.core;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 引導動物進圍欄(herd)的純邏輯：圍欄範圍與邊、柵欄門往外的那一格、進圍欄後站哪裡、帶隊時走或等，以及拜訪順序。
 * 不依賴 Minecraft 類別，座標只用整數。
 */
public final class HerdPlan {
	/** 動物被食物引誘時停在離玩家這麼近(javap 26.3 {@code TemptGoal.DEFAULT_STOP_DISTANCE} = 2.5)。 */
	public static final double TEMPT_STOP_DISTANCE = 2.5;
	/**
	 * 引誘中斷後多久才會再被引誘(遊戲 tick)：{@code TemptGoal.stop} 設 {@code calmDown = reducedTickDelay(100)}，
	 * 在 {@code canUse} 裡遞減；沒在跑的目標每 2 tick 才檢查一次 {@code canUse}，所以換算回遊戲 tick 是 100。
	 */
	public static final int TEMPT_CALM_DOWN_TICKS = 100;
	/** 被引誘的動物追上來後最遠離玩家多遠才繼續走：停止距離再加 1.5 格，容下排在後面的那幾隻(經驗值)。 */
	public static final double LURE_RESUME = TEMPT_STOP_DISTANCE + 1.5;
	/** 被引誘的動物落後超過這麼遠就停下來等：離原版引誘範圍(10 格)留 3 格，停下前多走的一兩步不會甩掉牠(經驗值)。 */
	public static final double LURE_PAUSE = 7;
	/** 拴繩牽著時，彈性距離外 1 格內就算跟上：拴繩在彈性距離內是鬆的，不會再把牠往前拉(幾何推導)。 */
	public static final double LEAD_RESUME_SLACK = 1;
	/** 拴繩牽著時，離斷線距離還有這麼多就停下來等：玩家停下前多走的一兩步與拉力回彈不會扯斷拴繩(經驗值)。 */
	public static final double LEAD_PAUSE_MARGIN = 3;
	/**
	 * 站在正對門那條直線上至少要離門幾格，跟進來的動物才會停在圍欄裡：動物停在離玩家 {@link #TEMPT_STOP_DISTANCE} 處，
	 * 中心要過門內第一格的中心(門 + 1.5 格)，2.5 + 1.5 = 4(幾何推導)。
	 */
	public static final int LANE_MIN_CELLS = (int) Math.ceil(TEMPT_STOP_DISTANCE + 1.5);
	/** 擠在門口時換站位，離引誘停止距離兩邊至少留這麼多(格)：動物一兩步的晃動不會改變誰停誰走(經驗值)。 */
	public static final double NUDGE_MARGIN = 0.2;
	/** 圍欄的上下容許：動物站在半磚、乾草塊或剛跳起來時方塊座標會差一格(碰撞箱高度推導)。 */
	public static final int PEN_Y_SLACK = 1;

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

	/** 圍欄內部(動物站的那幾格，含頭尾)。 */
	public record Pen(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
		public static Pen between(int x1, int y1, int z1, int x2, int y2, int z2) {
			return new Pen(Math.min(x1, x2), Math.min(y1, y2), Math.min(z1, z2), Math.max(x1, x2), Math.max(y1, y2), Math.max(z1, z2));
		}

		private boolean insideXz(int x, int z) {
			return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
		}

		/** 這一格(動物或玩家腳下那格的方塊座標)在圍欄裡嗎；高度容許 {@link #PEN_Y_SLACK}。 */
		public boolean contains(int x, int y, int z) {
			return insideXz(x, z) && y >= minY - PEN_Y_SLACK && y <= maxY + PEN_Y_SLACK;
		}

		/** 圍欄邊上(緊貼內部外圍那一圈，含四角)的格子：柵欄、柵欄門在這裡。 */
		public boolean onEdge(int x, int y, int z) {
			if (y < minY || y > maxY || insideXz(x, z)) return false;
			return x >= minX - 1 && x <= maxX + 1 && z >= minZ - 1 && z <= maxZ + 1;
		}

		/**
		 * 邊上這格往圍欄外的那一步 {@code {dx, dz}}：只有正對內部某一格的邊(非四角)才進得去，四角與不在邊上的格子回 null。
		 */
		public int[] outward(int x, int y, int z) {
			if (!onEdge(x, y, z)) return null;
			boolean west = x == minX - 1, east = x == maxX + 1, north = z == minZ - 1, south = z == maxZ + 1;
			if ((west || east) && (north || south)) return null;
			if (west) return new int[]{-1, 0};
			if (east) return new int[]{1, 0};
			return north ? new int[]{0, -1} : new int[]{0, 1};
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
	 * 直線不夠深時，改站離門最遠的站得住的格子，一樣遠時挑離圍欄中心近的。沒有候選回 null。
	 */
	public static Cell standSpot(List<Cell> standable, Cell gate, Pen pen) {
		int[] out = pen.outward(gate.x(), gate.y(), gate.z());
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
		double cx = (pen.minX() + pen.maxX() + 1) / 2.0, cz = (pen.minZ() + pen.maxZ() + 1) / 2.0;
		double gx = gate.x() + 0.5, gz = gate.z() + 0.5;
		return standable.stream().max(Comparator.comparingDouble((Cell c) -> c.distanceSq(gx, gz))
			.thenComparing(Comparator.comparingDouble((Cell c) -> c.distanceSq(cx, cz)).reversed())).orElse(null);
	}

	/**
	 * 動物擠在門口時站哪一格：離 {@code keep} 那隻在 {@link #TEMPT_STOP_DISTANCE} 內(牠停下來讓路)，
	 * 離其他隻都在那之外(牠們繼續往裡擠)，兩邊都至少留 {@link #NUDGE_MARGIN}，挑差距最大的。
	 * 兩隻並排時一左一右，各自頂在兩旁柵欄伸向門的連接段上，誰也進不來(gametest 實測)。沒有合適的格子回 null。
	 */
	public static Cell nudgeSpot(List<Cell> standable, double[] keep, List<double[]> others) {
		Cell best = null;
		double bestMargin = NUDGE_MARGIN;
		for (Cell c : standable) {
			double near = TEMPT_STOP_DISTANCE - Math.sqrt(c.distanceSq(keep[0], keep[1]));
			double far = others.stream().mapToDouble(o -> Math.sqrt(c.distanceSq(o[0], o[1]))).min().orElse(Double.POSITIVE_INFINITY)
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
	public static Cell exitSpot(List<Cell> standable, Cell gate, Pen pen, double[] herd) {
		int[] out = pen.outward(gate.x(), gate.y(), gate.z());
		if (out == null) return null;
		Cell best = null;
		for (int side : new int[]{1, -1}) {
			int x = gate.x() - out[0] + side * Math.abs(out[1]), z = gate.z() - out[1] + side * Math.abs(out[0]);
			Cell c = standable.stream().filter(q -> q.x() == x && q.z() == z)
				.min(Comparator.comparingInt((Cell q) -> Math.abs(q.y() - gate.y()))).orElse(null);
			if (c != null && (best == null || c.distanceSq(herd[0], herd[1]) > best.distanceSq(herd[0], herd[1]))) best = c;
		}
		return best;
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
