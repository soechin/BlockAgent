package blockagent.game;

import blockagent.core.DragonPolicy;
import blockagent.game.combat.DragonFight;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import java.util.HashSet;
import java.util.Set;

/**
 * 尋路別貼著岩漿或火走(docs/SPEC.md S1.5)：周圍 8 格(前後左右和斜角，腳或頭的高度)有岩漿或火的落腳格，
 * Baritone 走到那裡的成本乘 {@link #COEFFICIENT}，有離遠一點的路就走那條，只有貼著才過得去時才貼著。
 * Baritone 只避開岩漿和火那一格本身，貼著走時身體稍微偏一點、切角或被擊退就會碰到燒起來；
 * 斜角也要算，站在斜角格中央時身體的角離岩漿只有約 0.28 格，跟正旁邊的 0.2 格差不多近。
 * 龍息雲(S4.2o)範圍內的落腳格也算進來。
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
		// 每格只讀一次方塊狀態，記下三件事，再用陣列判斷落腳格；掃描範圍外擴一格，才看得到邊緣格子的鄰居、腳下和頭頂
		int w = 2 * RANGE + 3;
		int h = 2 * HEIGHT + 3;
		int x0 = f.getX() - RANGE - 1;
		int y0 = f.getY() - HEIGHT - 1;
		int z0 = f.getZ() - RANGE - 1;
		boolean[] burn = new boolean[w * h * w];
		boolean[] noFluid = new boolean[w * h * w];
		boolean[] solid = new boolean[w * h * w];
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int y = 0; y < h; y++) {
			for (int x = 0; x < w; x++) {
				for (int z = 0; z < w; z++) {
					int i = (y * w + x) * w + z;
					BlockState state = level.getBlockState(m.set(x0 + x, y0 + y, z0 + z));
					FluidState fluid = state.getFluidState();
					burn[i] = fluid.is(FluidTags.LAVA) || state.getBlock() instanceof BaseFireBlock;
					noFluid[i] = fluid.isEmpty();
					solid[i] = !state.getCollisionShape(level, m).isEmpty();
				}
			}
		}
		Set<BlockPos> out = new HashSet<>();
		for (int y = 1; y < h - 1; y++) {
			for (int x = 1; x < w - 1; x++) {
				for (int z = 1; z < w - 1; z++) {
					int i = (y * w + x) * w + z;
					if (!noFluid[i] || !solid[i - w * w]) continue;
					if (burnAround(burn, w, i) || burnAround(burn, w, i + w * w)) out.add(new BlockPos(x0 + x, y0 + y, z0 + z));
				}
			}
		}
		// 龍息雲裡的落腳格也一樣乘 10(S4.2o breath_avoid)
		for (DragonPolicy.Cloud c : DragonFight.breathClouds(level, mc.player.getBoundingBox().inflate(RANGE))) {
			int r = (int) Math.ceil(c.radius());
			int cx = (int) Math.floor(c.x()), cy = (int) Math.floor(c.y()), cz = (int) Math.floor(c.z());
			for (int dx = -r; dx <= r; dx++) {
				for (int dz = -r; dz <= r; dz++) {
					for (int dy = -1; dy <= 0; dy++) {
						int x = cx + dx - x0, y = cy + dy - y0, z = cz + dz - z0;
						if (x < 0 || z < 0 || y < 1 || x >= w || z >= w || y >= h) continue;
						int i = (y * w + x) * w + z;
						if (!noFluid[i] || solid[i] || !solid[i - w * w]) continue;
						if (DragonPolicy.inCloud(cx + dx + 0.5, cy + dy, cz + dz + 0.5, c, 0)) out.add(new BlockPos(cx + dx, cy + dy, cz + dz));
					}
				}
			}
		}
		if (!out.equals(snapshot)) snapshot = Set.copyOf(out);
	}

	/** 同一層周圍 8 格有沒有岩漿或火；{@code i} 是陣列索引，x 一格差 {@code w}、z 一格差 1。 */
	private static boolean burnAround(boolean[] burn, int w, int i) {
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if ((dx != 0 || dz != 0) && burn[i + dx * w + dz]) return true;
			}
		}
		return false;
	}
}
