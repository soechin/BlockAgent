package blockagent.game;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;

import java.util.ArrayList;
import java.util.List;

/**
 * 尋路別貼著岩漿或火走(docs/SPEC.md S1.5)：旁邊(前後左右，腳或頭的高度)是岩漿或火的落腳格，
 * Baritone 走到那裡的成本乘 {@link #COEFFICIENT}，有離遠一點的路就走那條，只有貼著才過得去時才貼著。
 * Baritone 只避開岩漿和火那一格本身，貼著走時身體稍微偏一點、切角或被擊退就會碰到燒起來。
 * 主執行緒每 10 tick 掃一次玩家周圍，Baritone 在背景執行緒只讀快照(AvoidanceMixin)。
 */
public final class BurnEdges {
	public static final double COEFFICIENT = 10.0;
	static final int RANGE = 24;
	static final int HEIGHT = 6;
	private static final Direction[] SIDES = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};
	private volatile List<BlockPos> snapshot = List.of();

	public List<BlockPos> snapshot() {
		return snapshot;
	}

	public void clear() {
		snapshot = List.of();
	}

	public void refresh(Minecraft mc) {
		if (mc.player == null || mc.level == null) {
			snapshot = List.of();
			return;
		}
		Level level = mc.level;
		BlockPos f = mc.player.blockPosition();
		List<BlockPos> out = new ArrayList<>();
		for (BlockPos p : BlockPos.betweenClosed(f.offset(-RANGE, -HEIGHT, -RANGE), f.offset(RANGE, HEIGHT, RANGE))) {
			if (!level.getFluidState(p).isEmpty()) continue;
			BlockPos below = p.below();
			if (level.getBlockState(below).getCollisionShape(level, below).isEmpty()) continue;
			if (burnBeside(level, p) || burnBeside(level, p.above())) out.add(p.immutable());
		}
		snapshot = List.copyOf(out);
	}

	private static boolean burnBeside(Level level, BlockPos p) {
		for (Direction d : SIDES) {
			BlockPos n = p.relative(d);
			if (level.getFluidState(n).is(FluidTags.LAVA) || level.getBlockState(n).getBlock() instanceof BaseFireBlock) return true;
		}
		return false;
	}
}
