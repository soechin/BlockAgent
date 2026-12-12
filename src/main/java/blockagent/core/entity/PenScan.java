package blockagent.core.entity;


import blockagent.core.world.Hazards;
import blockagent.core.entity.HerdPlan.Cell;
import blockagent.core.entity.HerdPlan.Pen;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 從欄內一格往外找畜欄的範圍(herd、livestock 認畜欄，hunt、use_on_entity 判斷目標在不在畜欄裡，harvest、till_and_plant 找圍起來的田共用)。
 * 像動物一樣走：一次一格、可以上下一格、往下掉幾格；碰到柵欄、圍牆、柵欄門或其他走不過的方塊(屋牆、山壁)就停。
 * 走不出去而且邊界上有柵欄或圍牆才算畜欄，所以貼著屋牆或山壁蓋的也認得，普通房間、山洞不會被當成畜欄。
 * 不依賴 Minecraft 類別。
 */
public final class PenScan {
	/** 畜欄最多幾格地板(約 32×32)。設計取捨：再大多半是整片基地或村莊被圍牆圍住，不當成畜欄；代價是真的更大的牧場要分區才認得。 */
	public static final int MAX_CELLS = 1024;
	/** 離起點水平最遠幾格(同 herd 找動物的範圍 32 格)。 */
	public static final int MAX_RADIUS = 32;
	/**
	 * 往下找落腳處最多幾格：沒有攻擊目標的生物尋路時最多願意往下走 3 格(javap 26.3 {@code Mob.getMaxFallDistance})，
	 * 3 格內的落差牠走得下去，算圍欄的一部分；再深牠不會自己下去，當成邊界。
	 */
	public static final int MAX_DROP = 3;

	private static final int[][] SIDES = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};

	/** 畜欄邊界方塊：柵欄與圍牆(FENCE，碰撞 1.5 格高，動物跳不過)、柵欄門(GATE)。 */
	public enum Wall {NONE, FENCE, GATE}

	/** 查詢方塊：{@link Hazards.Terrain} 再加上柵欄類。 */
	public interface World extends Hazards.Terrain {
		Wall wall(int x, int y, int z);
	}

	/**
	 * 找到的範圍：{@code enclosed} 為真時是畜欄(走不出去、邊界上有柵欄或圍牆)；
	 * {@code cells} 是走到的格子(腳的位置；沒圍起來時是走到上限為止的那些)，{@code gates} 是碰到的柵欄門。
	 */
	public record Result(boolean enclosed, Set<Cell> cells, List<Cell> gates) {
		public boolean covers(int x, int y, int z) {
			for (int dy = -HerdPlan.PEN_Y_SLACK; dy <= HerdPlan.PEN_Y_SLACK; dy++) {
				if (cells.contains(new Cell(x, y + dy, z))) return true;
			}
			return false;
		}
	}

	/** 從 {@code from}/{@code to} 這塊範圍找畜欄：剛好一個、沒有(用原本的長方形)、或橫跨好幾個(要縮小範圍)。 */
	public record Located(Pen pen, Result found, int pens) {
	}

	/** 結果：要往哪一格走，或碰到邊界、或掉出去。 */
	private sealed interface Step permits To, Blocked, Leak {
	}

	private record To(Cell cell) implements Step {
	}

	private record Blocked(boolean fence) implements Step {
	}

	private record Leak() implements Step {
	}

	private PenScan() {
	}

	/** 動物的腳可以在這格：站得住或浮在水面，而且不是站在柵欄頂上。 */
	public static boolean occupiable(World w, int x, int y, int z) {
		return w.wall(x, y - 1, z) == Wall.NONE && (Hazards.standable(w, x, y, z) || Hazards.waterSurface(w, x, y, z));
	}

	/** 從 (x, y, z) 附近(上下各 {@link HerdPlan#PEN_Y_SLACK} 格內)可以站的那格往外找；附近都站不住回 null。 */
	public static Result around(World w, int x, int y, int z) {
		for (int dy : new int[]{0, 1, -1}) {
			if (occupiable(w, x, y + dy, z)) return flood(w, x, y + dy, z);
		}
		return null;
	}

	/** 從可以站的 (x, y, z) 往外找。 */
	public static Result flood(World w, int sx, int sy, int sz) {
		Set<Cell> cells = new LinkedHashSet<>();
		Set<Cell> gates = new LinkedHashSet<>();
		ArrayDeque<Cell> queue = new ArrayDeque<>();
		Cell seed = new Cell(sx, sy, sz);
		cells.add(seed);
		queue.add(seed);
		boolean fenced = false, leaked = false;
		search:
		while (!queue.isEmpty()) {
			Cell c = queue.poll();
			for (int[] d : SIDES) {
				int nx = c.x() + d[0], nz = c.z() + d[1];
				Wall wall = w.wall(nx, c.y(), nz);
				if (wall != Wall.NONE) {
					fenced = true;
					if (wall == Wall.GATE) gates.add(new Cell(nx, c.y(), nz));
					continue;
				}
				Step s = step(w, c, nx, nz);
				if (s instanceof Blocked b) {
					fenced |= b.fence();
					continue;
				}
				if (s instanceof Leak || Math.abs(nx - sx) > MAX_RADIUS || Math.abs(nz - sz) > MAX_RADIUS) {
					leaked = true;
					break search;
				}
				Cell next = ((To) s).cell();
				if (cells.add(next)) {
					if (cells.size() > MAX_CELLS) {
						leaked = true;
						break search;
					}
					queue.add(next);
				}
			}
		}
		return new Result(!leaked && fenced, Set.copyOf(cells), List.copyOf(gates));
	}

	/** 從 {@code c} 往旁邊那欄 (nx, nz) 走一步(那欄在 c 的高度不是柵欄類)。 */
	private static Step step(World w, Cell c, int nx, int nz) {
		int y = c.y();
		if (occupiable(w, nx, y, nz)) return new To(new Cell(nx, y, nz));
		if (w.solid(nx, y, nz)) {
			// 腳那格有方塊：跳上去(上面站得住、自己頭上也空)，不然就是牆
			Wall above = w.wall(nx, y + 1, nz);
			if (above == Wall.NONE && !w.solid(c.x(), y + 2, c.z()) && occupiable(w, nx, y + 1, nz)) return new To(new Cell(nx, y + 1, nz));
			return new Blocked(above != Wall.NONE);
		}
		if (w.solid(nx, y + 1, nz)) return new Blocked(w.wall(nx, y + 1, nz) != Wall.NONE);
		// 腳那格空的但站不住：往下找落腳處；踩到柵欄頂上或太深都算掉出去
		for (int d = 1; d <= MAX_DROP; d++) {
			if (w.wall(nx, y - d, nz) != Wall.NONE) return new Leak();
			if (occupiable(w, nx, y - d, nz)) return new To(new Cell(nx, y - d, nz));
			if (w.solid(nx, y - d, nz)) return new Blocked(false);
		}
		return new Leak();
	}

	/**
	 * 從 {@code box}(from/to)裡每一格可以站的地方往外找，靠近 box 那一層的先找；找到的格子不再當起點。
	 * 剛好一個畜欄就用它；一個都沒有就用 box 本身；好幾個回 {@code pen} 為 null 與畜欄數。
	 */
	public static Located locate(World w, Pen box) {
		Set<Cell> seen = new HashSet<>();
		List<Result> pens = new ArrayList<>();
		List<Integer> layers = new ArrayList<>();
		for (int y = box.minY(); y <= box.maxY(); y++) layers.add(y);
		for (int dy = 1; dy <= HerdPlan.PEN_Y_SLACK; dy++) {
			layers.add(box.minY() - dy);
			layers.add(box.maxY() + dy);
		}
		for (int y : layers) {
			for (int x = box.minX(); x <= box.maxX(); x++) {
				for (int z = box.minZ(); z <= box.maxZ(); z++) {
					if (seen.contains(new Cell(x, y, z)) || !occupiable(w, x, y, z)) continue;
					Result r = flood(w, x, y, z);
					seen.addAll(r.cells());
					if (r.enclosed()) pens.add(r);
				}
			}
		}
		if (pens.isEmpty()) return new Located(box, null, 0);
		if (pens.size() > 1) return new Located(null, null, pens.size());
		return new Located(Pen.of(pens.getFirst().cells()), pens.getFirst(), 1);
	}
}
