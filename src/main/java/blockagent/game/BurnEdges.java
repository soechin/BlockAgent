package blockagent.game;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;

import java.util.HashSet;
import java.util.Set;

/**
 * 尋路別貼著岩漿或火走(docs/SPEC.md S1.5)：周圍 8 格(前後左右和斜角，腳或頭的高度)有岩漿或火的落腳格，
 * Baritone 走到那裡的成本乘 {@link #COEFFICIENT}，有離遠一點的路就走那條，只有貼著才過得去時才貼著。
 * Baritone 只避開岩漿和火那一格本身，貼著走時身體稍微偏一點、切角或被擊退就會碰到燒起來；
 * 斜角也要算，站在斜角格中央時身體的角離岩漿只有約 0.28 格，跟正旁邊的 0.2 格差不多近。
 * 主執行緒每 10 tick 掃一次玩家周圍，Baritone 在背景執行緒只讀快照(AvoidanceMixin)。
 */
public final class BurnEdges {
	public static final double COEFFICIENT = 10.0;
	static final int RANGE = 24;
	static final int HEIGHT = 6;
	/** 供客戶端與 Baritone 背景執行緒讀取。 */
	private volatile Set<BlockPos> snapshot = Set.of();

	public Set<BlockPos> snapshot() {
		return snapshot;
	}

	public void clear() {
		snapshot = Set.of();
	}

	public void refresh(Minecraft mc) {
		if (mc.player == null || mc.level == null) {
			clear();
			return;
		}
		Level level = mc.level;
		BlockPos f = mc.player.blockPosition();
		Set<BlockPos> out = new HashSet<>();
		for (BlockPos p : BlockPos.betweenClosed(f.offset(-RANGE, -HEIGHT, -RANGE), f.offset(RANGE, HEIGHT, RANGE))) {
			if (!level.getFluidState(p).isEmpty()) continue;
			BlockPos below = p.below();
			if (level.getBlockState(below).getCollisionShape(level, below).isEmpty()) continue;
			if (burnBeside(level, p) || burnBeside(level, p.above())) out.add(p.immutable());
		}
		if (!out.equals(snapshot)) snapshot = Set.copyOf(out);
	}

	private static boolean burnBeside(Level level, BlockPos p) {
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if (dx == 0 && dz == 0) continue;
				BlockPos n = p.offset(dx, 0, dz);
				if (level.getFluidState(n).is(FluidTags.LAVA) || level.getBlockState(n).getBlock() instanceof BaseFireBlock) return true;
			}
		}
		return false;
	}
}
