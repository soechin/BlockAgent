package blockagent.game.scan;

import blockagent.core.entity.HerdPlan;
import blockagent.core.entity.PenScan;
import blockagent.core.world.Hazards;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.state.BlockState;

/** 讀世界裡的畜欄：圍起來的範圍、柵欄門與往外的方向、能綁拴繩的柱子。形狀的演算法在 {@link PenScan}。 */
public final class Pens {
	private Pens() {
	}

	/**
	 * 圍欄：內部範圍(長方形或從欄內往外找到的形狀)、柵欄門(可能沒有)與各門往外的方向、從哪個門進出與門外那格、進去後站哪、綁拴繩的柱子(可能沒有)，
	 * 以及圍欄裡站得住的格子(動物擠在門口時從中挑一格站過去打破僵局)。
	 */
	public record Pen(HerdPlan.Pen area, List<BlockPos> gates, Map<BlockPos, int[]> exits, BlockPos gate, BlockPos outside, BlockPos spot,
		BlockPos post, List<HerdPlan.Cell> standable) {
		/** 從欄內穿過柵欄門 {@code g} 往外的那一步 {@code {dx, dz}}。 */
		public int[] out(BlockPos g) {
			return exits.get(g);
		}
	}

	/** 實體的身體在圍欄 {@code area} 裡嗎(碰撞箱在柵欄哪一側，見 {@link HerdPlan.Pen#holds})。 */
	public static boolean holds(HerdPlan.Pen area, Entity e) {
		return area.holds(e.getX(), e.getY(), e.getZ(), e.getBbWidth() / 2.0);
	}

	/** 給 {@link PenScan} 查方塊：碰撞、液體，加上柵欄與圍牆(FENCE)、柵欄門(GATE)。 */
	public static PenScan.World penWorld(Level level) {
		Hazards.Terrain t = HazardScan.terrain(level);
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		return new PenScan.World() {
			@Override
			public PenScan.Wall wall(int x, int y, int z) {
				BlockState st = level.getBlockState(m.set(x, y, z));
				if (st.is(BlockTags.FENCE_GATES)) return PenScan.Wall.GATE;
				return st.is(BlockTags.FENCES) || st.is(BlockTags.WALLS) ? PenScan.Wall.FENCE : PenScan.Wall.NONE;
			}

			@Override
			public boolean loaded(int x, int y, int z) {
				return t.loaded(x, y, z);
			}

			@Override
			public boolean solid(int x, int y, int z) {
				return t.solid(x, y, z);
			}

			@Override
			public boolean fluid(int x, int y, int z) {
				return t.fluid(x, y, z);
			}

			@Override
			public boolean water(int x, int y, int z) {
				return t.water(x, y, z);
			}
		};
	}

	/** from/to 指的畜欄({@link PenScan#locate})：剛好一個就用它的形狀，沒有就用 from/to 這塊長方形，好幾個時 {@code pen} 為 null。 */
	public static PenScan.Located locate(Level level, HerdPlan.Pen box) {
		return PenScan.locate(penWorld(level), box);
	}

	/** {@code at}(動物腳下那格)所在的畜欄；不在圍起來的範圍裡回 null。 */
	public static HerdPlan.Pen penAround(Level level, BlockPos at) {
		PenScan.Result r = PenScan.around(penWorld(level), at.getX(), at.getY(), at.getZ());
		return r == null || !r.enclosed() ? null : HerdPlan.Pen.of(r.cells());
	}

	/**
	 * 看圍欄的邊：找柵欄門與柵欄柱，挑從哪個門進出、進去站哪。
	 * 門往外的方向要能從欄內直直穿過門走出去，兩個方向都行時照柵欄門的通行方向(FACING 的軸)。
	 * 挑門的順序：門外通到自己所在的另一個畜欄 → 門外是開放的 → 門外是別的畜欄(兩欄之間的隔間門)，同一類挑近的。
	 * 沒有能直直穿過的柵欄門時 {@code gate} 等為 null；沒有能綁的柱子時 {@code post} 為 null。
	 */
	public static Pen inspect(ClientLevel level, HerdPlan.Pen area, BlockPos from) {
		List<BlockPos> gates = new ArrayList<>();
		Map<BlockPos, int[]> exits = new HashMap<>();
		BlockPos post = null;
		for (BlockPos q : BlockPos.betweenClosed(area.minX() - 1, area.minY(), area.minZ() - 1, area.maxX() + 1, area.maxY(), area.maxZ() + 1)) {
			BlockState st = level.getBlockState(q);
			boolean edge = area.onEdge(q.getX(), q.getY(), q.getZ());
			if (edge && st.is(BlockTags.FENCE_GATES)) {
				boolean alongX = st.getValue(FenceGateBlock.FACING).getAxis() == Direction.Axis.X;
				int[] out = area.outward(q.getX(), q.getY(), q.getZ(), alongX);
				if (out != null) {
					gates.add(q.immutable());
					exits.put(q.immutable(), out);
				}
			}
			if (st.is(BlockTags.FENCES) && (edge || area.contains(q.getX(), q.getY(), q.getZ()))
				&& (post == null || q.distSqr(from) < post.distSqr(from))) {
				post = q.immutable();
			}
		}
		PenScan.World w = penWorld(level);
		Map<BlockPos, Integer> rank = new HashMap<>();
		for (BlockPos g : gates) rank.put(g, gateRank(w, g.offset(exits.get(g)[0], 0, exits.get(g)[1]), from));
		gates.sort(Comparator.comparingInt((BlockPos g) -> rank.get(g)).thenComparingDouble(g -> g.distSqr(from)));
		BlockPos gate = gates.isEmpty() ? null : gates.getFirst();
		BlockPos outside = null, spot = null;
		List<HerdPlan.Cell> standable = new ArrayList<>();
		if (gate != null) {
			int[] out = exits.get(gate);
			outside = gate.offset(out[0], 0, out[1]);
			for (BlockPos q : BlockPos.betweenClosed(area.minX(), area.minY(), area.minZ(), area.maxX(), area.maxY(), area.maxZ())) {
				if (area.contains(q.getX(), q.getY(), q.getZ()) && HazardScan.standable(level, q)) standable.add(new HerdPlan.Cell(q.getX(), q.getY(), q.getZ()));
			}
			HerdPlan.Cell c = HerdPlan.standSpot(standable, new HerdPlan.Cell(gate.getX(), gate.getY(), gate.getZ()), out, area.center());
			spot = c == null ? null : new BlockPos(c.x(), c.y(), c.z());
		}
		return new Pen(area, List.copyOf(gates), Map.copyOf(exits), gate, outside, spot, post, List.copyOf(standable));
	}

	/** 門外那格通到哪：0 = 自己所在的另一個畜欄，1 = 開放的地方(或站不住)，2 = 別的畜欄(隔間門)。 */
	private static int gateRank(PenScan.World w, BlockPos outside, BlockPos from) {
		PenScan.Result r = PenScan.around(w, outside.getX(), outside.getY(), outside.getZ());
		if (r == null || !r.enclosed()) return 1;
		return r.covers(from.getX(), from.getY(), from.getZ()) ? 0 : 2;
	}
}
