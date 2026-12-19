package blockagent.game.scan;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Predicate;

/** 在已載入的區塊裡找離自己最近的幾格指定方塊。 */
public final class BlockScan {
	private BlockScan() {
	}

	/** 一次掃描最多拿幾格(加大上限的天花板)。 */
	public static final int MAX_SCAN = 32_768;

	/** 計算本次要交給 Baritone 的掃描上限：絕不超過 {@code maxScan}。 */
	static int clampScanQuota(int quota, int maxScan) {
		return Math.min(Math.max(quota, 1), maxScan);
	}

	/** 計算下一輪放大後的掃描上限(×8，封頂 {@code maxScan})。 */
	static int nextScanQuota(int current, int maxScan) {
		long next = (long) current * 8L;
		return (int) Math.min(next, maxScan);
	}

	/**
	 * 在客戶端已載入的區塊內，以腳格為球心，找出球形半徑內最近的 {@code max} 格目標方塊；高度差計入距離。
	 * 不經由 Baritone 的 BlockOptionalMetaLookup，避免查詢戰利品表時在 26.3 觸發 ServerLevelStub NPE(如 tall_grass)。
	 */
	public static List<BlockPos> scan(Minecraft mc, List<Block> blocks, int radius, int max, Predicate<BlockPos> filter) {
		return scan(mc, blocks, radius, max, Integer.MIN_VALUE, Integer.MAX_VALUE, filter);
	}

	/** 以指定球心 {@code center} 掃描半徑 {@code radius} 內最多 {@code max} 格目標(結果依離玩家當下位置由近到遠排序)。 */
	public static List<BlockPos> scan(Minecraft mc, BlockPos center, List<Block> blocks, int radius, int max, Predicate<BlockPos> filter) {
		if (center == null || mc.player == null) return scan(mc, blocks, radius, max, filter);
		return scan(mc, center, blocks, radius, max, Integer.MIN_VALUE, Integer.MAX_VALUE, filter);
	}

	public static List<BlockPos> scan(Minecraft mc, List<Block> blocks, int radius, int max, int lowY, int highY, Predicate<BlockPos> filter) {
		if (mc.player == null) return List.of();
		return scan(mc, mc.player.blockPosition(), blocks, radius, max, lowY, highY, filter);
	}

	private static List<BlockPos> scan(Minecraft mc, BlockPos center, List<Block> blocks, int radius, int max, int lowY, int highY, Predicate<BlockPos> filter) {
		if (blocks.isEmpty() || max <= 0 || mc.level == null || mc.player == null || center == null) return List.of();
		int cap = clampScanQuota(max, MAX_SCAN);
		BlockPos me = mc.player.blockPosition();
		int mx = center.getX(), my = center.getY(), mz = center.getZ();
		int px = me.getX(), py = me.getY(), pz = me.getZ();
		int minX = mx - radius, maxX = mx + radius;
		int minY = Math.max(lowY, Math.max(mc.level.getMinY(), my - radius));
		int maxY = Math.min(highY, Math.min(mc.level.getMaxY() - 1, my + radius));
		int minZ = mz - radius, maxZ = mz + radius;
		if (minY > maxY) return List.of();
		long rSq = (long) radius * radius;
		Set<Block> wanted = Set.copyOf(blocks);
		Predicate<BlockState> hasWanted = st -> wanted.contains(st.getBlock());

		int minCx = minX >> 4, maxCx = maxX >> 4;
		int minCz = minZ >> 4, maxCz = maxZ >> 4;
		List<int[]> chunks = new ArrayList<>((maxCx - minCx + 1) * (maxCz - minCz + 1));
		for (int cx = minCx; cx <= maxCx; cx++) {
			int dx = axisDistToChunk(mx, cx);
			for (int cz = minCz; cz <= maxCz; cz++) {
				int dz = axisDistToChunk(mz, cz);
				long minChunkDistSq = (long) dx * dx + (long) dz * dz;
				if (minChunkDistSq <= rSq) chunks.add(new int[]{cx, cz, (int) Math.min(minChunkDistSq, Integer.MAX_VALUE)});
			}
		}
		chunks.sort(Comparator.comparingInt(c -> c[2]));

		PriorityQueue<BlockPos> best = new PriorityQueue<>(Comparator.<BlockPos>comparingLong(b -> distSq(b, px, py, pz)).reversed());
		long worstDistSq = Long.MAX_VALUE;
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		var chunkSource = mc.level.getChunkSource();

		for (int[] c : chunks) {
			if (best.size() >= cap && c[2] > worstDistSq && mx == px && mz == pz) break;
			int cx = c[0], cz = c[1];
			LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
			if (chunk == null) continue;
			int baseX = cx << 4, baseZ = cz << 4;
			int lx0 = Math.max(0, minX - baseX), lx1 = Math.min(15, maxX - baseX);
			int lz0 = Math.max(0, minZ - baseZ), lz1 = Math.min(15, maxZ - baseZ);
			int minSection = chunk.getMinSectionY();
			LevelChunkSection[] sections = chunk.getSections();
			int s0 = Math.max(0, (minY >> 4) - minSection);
			int s1 = Math.min(sections.length - 1, (maxY >> 4) - minSection);
			for (int si = s0; si <= s1; si++) {
				LevelChunkSection sec = sections[si];
				if (sec == null || sec.hasOnlyAir() || !sec.maybeHas(hasWanted)) continue;
				int baseY = (minSection + si) << 4;
				int ly0 = Math.max(0, minY - baseY), ly1 = Math.min(15, maxY - baseY);
				for (int ly = ly0; ly <= ly1; ly++) {
					int wy = baseY + ly;
					long dySq = (long) (wy - my) * (wy - my);
					if (dySq > rSq) continue;
					for (int lz = lz0; lz <= lz1; lz++) {
						int wz = baseZ + lz;
						long dyzSq = dySq + (long) (wz - mz) * (wz - mz);
						if (dyzSq > rSq) continue;
						for (int lx = lx0; lx <= lx1; lx++) {
							int wx = baseX + lx;
							if (dyzSq + (long) (wx - mx) * (wx - mx) > rSq) continue;
							long pDistSq = (long) (wx - px) * (wx - px) + (long) (wy - py) * (wy - py) + (long) (wz - pz) * (wz - pz);
							if (best.size() >= cap && pDistSq >= worstDistSq) continue;
							if (!wanted.contains(sec.getBlockState(lx, ly, lz).getBlock())) continue;
							cursor.set(wx, wy, wz);
							if (filter != null && !filter.test(cursor)) continue;
							best.add(cursor.immutable());
							if (best.size() > cap) {
								best.poll();
								worstDistSq = distSq(best.peek(), px, py, pz);
							} else if (best.size() == cap) {
								worstDistSq = distSq(best.peek(), px, py, pz);
							}
						}
					}
				}
			}
		}

		List<BlockPos> out = new ArrayList<>(best);
		out.sort(Comparator.comparingLong(b -> distSq(b, px, py, pz)));
		return out;
	}

	private static int axisDistToChunk(int coord, int chunkCoord) {
		int lo = chunkCoord << 4;
		int hi = lo + 15;
		return coord < lo ? lo - coord : coord > hi ? coord - hi : 0;
	}

	private static long distSq(BlockPos b, int mx, int my, int mz) {
		long dx = b.getX() - mx, dy = b.getY() - my, dz = b.getZ() - mz;
		return dx * dx + dy * dy + dz * dz;
	}
}
