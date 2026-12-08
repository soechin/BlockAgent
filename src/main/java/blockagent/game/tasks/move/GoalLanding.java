package blockagent.game.tasks.move;

import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalXZ;
import blockagent.core.world.Hazards;
import blockagent.game.scan.HazardScan;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * goto 省略 y、走近目標後的到達判定：只接受到達範圍內現有的落腳格(站得住或浮在水面，{@link Hazards})。
 * 範圍內離玩家高度最近的落腳格當參考層；其他欄只收跟參考層高低差不超過水平距離(至少 1 格)的格子，
 * 所以挖出來的洞、牆頂這種高出一截的位置都不算到。
 * 格子集合在主執行緒算好、建好後不再改，Baritone 背景執行緒只讀(docs/DEV_RULES.md §3)。
 */
public final class GoalLanding implements Goal {
	/**
	 * Baritone 判斷腳在哪一格時把玩家高度加這麼多(javap baritone IPlayerContext.playerFeet：y + 0.1251，
	 * 腳那格是半磚時再往上一格)。地板頂面低於 1 − 0.1251 的薄地板(地毯、床、樓梯低的那半)，Baritone 認定腳就在地板那格。
	 */
	public static final double BARITONE_FEET_OFFSET = 0.1251;

	private final int x;
	private final int z;
	private final int range;
	private final int layerY;
	/** 主執行緒建好就不變；Baritone 背景執行緒讀。 */
	private final Set<Long> cells;

	GoalLanding(int x, int z, int range, int layerY, Set<Long> cells) {
		this.x = x;
		this.z = z;
		this.range = range;
		this.layerY = layerY;
		this.cells = Set.copyOf(cells);
	}

	@Override
	public boolean isInGoal(int px, int py, int pz) {
		return cells.contains(BlockPos.asLong(px, py, pz));
	}

	@Override
	public double heuristic(int px, int py, int pz) {
		return GoalBlock.calculate(px - x, py - layerY, pz - z);
	}

	@Override
	public double heuristic() {
		return GoalXZ.calculate(range, 0);
	}

	/** 參考層的腳高度(回報給 AI)。 */
	public int layerY() {
		return layerY;
	}

	/** 範圍內沒有任何落腳格。 */
	public boolean isEmpty() {
		return cells.isEmpty();
	}

	/** 查世界：欄的狀態、欄頂、落腳格、薄地板。 */
	public interface Probe {
		GotoTask.Column column(int x, int z);

		/** 這一欄最高的方塊上方那格(WORLD_SURFACE 高度圖)；站得住的格子不會比它高。 */
		int top(int x, int z);

		/** 站得住或浮在水面。 */
		boolean landing(int x, int y, int z);

		/** 站在 (x,y,z) 這格地板上時，Baritone 認定腳在地板這格。 */
		boolean thinFloor(int x, int y, int z);
	}

	/** 客戶端世界的 {@link Probe}(主執行緒)。 */
	public static Probe probe(Level level) {
		GotoTask.ColumnProbe columns = GotoTask.columns(level);
		Hazards.Terrain terrain = HazardScan.terrain(level);
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		return new Probe() {
			@Override
			public GotoTask.Column column(int x, int z) {
				return columns.at(x, z);
			}

			@Override
			public int top(int x, int z) {
				return level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
			}

			@Override
			public boolean landing(int x, int y, int z) {
				return Hazards.standable(terrain, x, y, z) || Hazards.waterSurface(terrain, x, y, z);
			}

			@Override
			public boolean thinFloor(int x, int y, int z) {
				var state = level.getBlockState(m.set(x, y, z));
				if (state.getBlock() instanceof SlabBlock) return false;
				var shape = state.getCollisionShape(level, m);
				return !shape.isEmpty() && shape.max(Direction.Axis.Y) + BARITONE_FEET_OFFSET < 1;
			}
		};
	}

	/**
	 * 算出到達範圍內的落腳格。中心那欄還沒載入回 null(之後再試)；範圍內沒有落腳格回傳空的目標。
	 * 參考層挑離 playerY 最近的落腳格，同樣近時挑離中心近的、再挑高的。
	 */
	static GoalLanding resolve(int x, int z, int range, int playerY, int minY, Probe probe) {
		if (probe.column(x, z) == GotoTask.Column.UNLOADED) return null;
		List<int[]> columns = new ArrayList<>();
		for (int dx = -range; dx <= range; dx++) {
			for (int dz = -range; dz <= range; dz++) {
				if ((long) dx * dx + (long) dz * dz > (long) range * range) continue;
				if (probe.column(x + dx, z + dz) != GotoTask.Column.SOLID) continue;
				columns.add(new int[]{x + dx, z + dz});
			}
		}
		columns.sort(Comparator.comparingLong(c -> (long) (c[0] - x) * (c[0] - x) + (long) (c[1] - z) * (c[1] - z)));
		int bestDy = Integer.MAX_VALUE;
		int[] ref = null;
		for (int[] c : columns) {
			int lo = minY + 1, hi = probe.top(c[0], c[1]);
			int far = Math.max(hi - playerY, playerY - lo);
			for (int d = 0; d < bestDy && d <= far; d++) {
				int y = nearestAt(probe, c[0], c[1], playerY, d, lo, hi);
				if (y != Integer.MIN_VALUE) {
					bestDy = d;
					ref = new int[]{c[0], y, c[1]};
					break;
				}
			}
		}
		if (ref == null) return new GoalLanding(x, z, range, playerY, Set.of());
		Set<Long> cells = new HashSet<>();
		for (int[] c : columns) {
			int allow = Math.max(1, Math.max(Math.abs(c[0] - ref[0]), Math.abs(c[1] - ref[2])));
			int lo = Math.max(minY + 1, ref[1] - allow), hi = Math.min(probe.top(c[0], c[1]), ref[1] + allow);
			for (int y = lo; y <= hi; y++) {
				if (!probe.landing(c[0], y, c[1])) continue;
				cells.add(BlockPos.asLong(c[0], y, c[1]));
				if (probe.thinFloor(c[0], y - 1, c[1])) cells.add(BlockPos.asLong(c[0], y - 1, c[1]));
			}
		}
		return new GoalLanding(x, z, range, ref[1], cells);
	}

	/** 離 playerY 剛好 d 格的落腳格(先查上面)；沒有回 {@link Integer#MIN_VALUE}。 */
	private static int nearestAt(Probe probe, int cx, int cz, int playerY, int d, int lo, int hi) {
		int up = playerY + d;
		if (up >= lo && up <= hi && probe.landing(cx, up, cz)) return up;
		int down = playerY - d;
		if (d > 0 && down >= lo && down <= hi && probe.landing(cx, down, cz)) return down;
		return Integer.MIN_VALUE;
	}
}
