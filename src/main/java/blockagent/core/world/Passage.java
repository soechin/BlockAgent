package blockagent.core.world;

import java.util.ArrayDeque;
import java.util.BitSet;

/**
 * 在人旁邊放一格實心方塊會不會把路堵住：只看人周圍一小塊範圍裡走得到的落腳格(站立條件照 {@link Hazards#standable})，
 * 放下去之後原本從人腳下走得到的落腳格裡有沒有變得走不到的。一格寬的礦道、剛開好的路、峭壁上的窄道這類只有一條路的格子都算堵住；
 * 開闊地上少一格還繞得過去，不算。
 * <p>
 * 門與柵欄門({@link Doorways})當成走得過去的格子(人會開了走過去)，所以門裡外只靠門前那一格相連時，門前那一格也算堵住。
 * <p>
 * 走法只算東南西北走一格，同高、上一階(起跳那一欄頭上要多一格空)或下一階(下去那一欄在人的高度要空)，不算斜走、游泳與爬梯；
 * 範圍外繞回來的路看不到，所以會把某些其實繞得過去的格子當成堵住(寧可多避開)。放下去的方塊上面不算新的落腳格：
 * 要跳上工作站才過得去的路也算堵住。
 * <p>
 * 純邏輯：建的時候把範圍裡的地形抄一份，之後每問一格只在這份上面重算。
 */
public final class Passage {
	/**
	 * 看人周圍水平幾格。設計取捨：自動放的位置最遠離人 2 格，往外再看 2 格才分得出放下去的格子兩邊是不是只靠它相連；
	 * 代價是更遠處才繞回來的路看不到，那種格子會被當成堵住。
	 */
	public static final int RADIUS = 4;
	/** 看人腳下上下幾格的落腳格。設計取捨：自動放的位置在人腳下上下 1 格內，再多看 1 格容得下一段上下一階的路。 */
	public static final int HEIGHT = 2;
	/** 落腳格要查到腳下 1 格與頭上 2 格(上一階時起跳那一欄頭上要空)。 */
	private static final int BELOW = 1;
	private static final int ABOVE = 2;
	private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

	private final int x0;
	private final int y0;
	private final int z0;
	private final int sx;
	private final int sy;
	private final int sz;
	private final int width;
	private final int tall;
	private final BitSet solid;
	private final BitSet fluid;
	private final BitSet loaded;
	private final BitSet door;
	private final BitSet before;

	/** 查方塊：這格是不是門或柵欄門。 */
	public interface Doorways {
		boolean at(int x, int y, int z);
	}

	private Passage(Hazards.Terrain t, Doorways doors, int x, int y, int z) {
		this.x0 = x - RADIUS;
		this.y0 = y - HEIGHT - BELOW;
		this.z0 = z - RADIUS;
		this.width = 2 * RADIUS + 1;
		this.tall = 2 * HEIGHT + BELOW + ABOVE + 1;
		this.sx = x;
		this.sy = y;
		this.sz = z;
		int n = width * width * tall;
		solid = new BitSet(n);
		fluid = new BitSet(n);
		loaded = new BitSet(n);
		door = new BitSet(n);
		for (int i = 0; i < width; i++) {
			for (int j = 0; j < tall; j++) {
				for (int k = 0; k < width; k++) {
					int idx = index(x0 + i, y0 + j, z0 + k);
					loaded.set(idx, t.loaded(x0 + i, y0 + j, z0 + k));
					solid.set(idx, t.solid(x0 + i, y0 + j, z0 + k));
					fluid.set(idx, t.fluid(x0 + i, y0 + j, z0 + k));
					door.set(idx, doors.at(x0 + i, y0 + j, z0 + k));
				}
			}
		}
		before = reach(Integer.MIN_VALUE, 0, 0);
	}

	/** 人腳在 (x,y,z)：抄下周圍的地形與門。 */
	public static Passage around(Hazards.Terrain t, Doorways doors, int x, int y, int z) {
		return new Passage(t, doors, x, y, z);
	}

	/** 在 (x,y,z) 放一格實心方塊後，原本從人腳下走得到的落腳格(它自己除外)有沒有走不到的。 */
	public boolean blockedBy(int x, int y, int z) {
		if (!nodeInside(x, y, z) || !before.get(index(x, y, z))) return false;
		BitSet after = reach(x, y, z);
		BitSet lost = (BitSet) before.clone();
		lost.andNot(after);
		lost.clear(index(x, y, z));
		return !lost.isEmpty();
	}

	/** 從人腳下出發走得到的落腳格；(px,py,pz) 當成實心(px 為 {@code Integer.MIN_VALUE} 時不放)。 */
	private BitSet reach(int px, int py, int pz) {
		BitSet seen = new BitSet(width * width * tall);
		ArrayDeque<int[]> queue = new ArrayDeque<>();
		seen.set(index(sx, sy, sz));
		queue.add(new int[]{sx, sy, sz});
		while (!queue.isEmpty()) {
			int[] c = queue.poll();
			for (int[] d : SIDES) {
				int nx = c[0] + d[0], nz = c[2] + d[1];
				for (int dy = -1; dy <= 1; dy++) {
					int ny = c[1] + dy;
					if (!nodeInside(nx, ny, nz) || seen.get(index(nx, ny, nz)) || !stand(nx, ny, nz, px, py, pz)) continue;
					// 上一階：起跳那一欄頭上要多一格空；下一階：人走過去時下去那一欄在人的高度要空
					if (dy > 0 && blocked(c[0], c[1] + 2, c[2], px, py, pz)) continue;
					if (dy < 0 && blocked(nx, c[1] + 1, nz, px, py, pz)) continue;
					seen.set(index(nx, ny, nz));
					queue.add(new int[]{nx, ny, nz});
				}
			}
		}
		return seen;
	}

	private boolean stand(int x, int y, int z, int px, int py, int pz) {
		return loaded.get(index(x, y, z))
			&& !blocked(x, y, z, px, py, pz) && !fluid.get(index(x, y, z))
			&& !blocked(x, y + 1, z, px, py, pz) && !fluid.get(index(x, y + 1, z))
			&& solid.get(index(x, y - 1, z));
	}

	/** 人過不去：放下去的那格，或有碰撞而不是門。 */
	private boolean blocked(int x, int y, int z, int px, int py, int pz) {
		int i = index(x, y, z);
		return x == px && y == py && z == pz || solid.get(i) && !door.get(i);
	}

	private boolean nodeInside(int x, int y, int z) {
		return Math.abs(x - sx) <= RADIUS && Math.abs(z - sz) <= RADIUS && Math.abs(y - sy) <= HEIGHT;
	}

	private int index(int x, int y, int z) {
		return ((x - x0) * tall + (y - y0)) * width + (z - z0);
	}
}
