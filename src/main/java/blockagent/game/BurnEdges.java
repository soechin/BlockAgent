package blockagent.game;

import blockagent.core.DragonPolicy;
import blockagent.core.Hazards;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 尋路成本(docs/SPEC.md S1.5、ARCHITECTURE §4.2)：成本倍數照 {@link Hazards#pathCost}。
 * <ul>
 *   <li>碰到岩漿或火的落腳格({@link Hazards#burnTouches}：在裡面或相鄰 1 格，含斜角，腳下、腳、頭三層)×10：
 *       有離遠一點的路就走那條，只有貼著才過得去時才貼著。Baritone 只避開岩漿和火那一格本身，貼著走時身體稍微偏一點、
 *       切角或被擊退就會碰到燒起來。</li>
 *   <li>碰到 Baritone 沒擋的碰到才傷人方塊({@link Hazards#pathContact}：凋零玫瑰、點著的營火相鄰 1 格，仙人掌前後左右)×10，跟岩漿、火一樣。
 *       甜莓叢、細雪、岩漿塊、走進仙人掌 Baritone 本來就不走。</li>
 *   <li>龍息雲裡的落腳格(格子中央碰到雲，{@link Hazards#breathTouches})不能走({@link Hazards#COST_INF})：雲最多 30 秒就散，擋路時繞路或等。
 *       Baritone 先檢查動作成本是不是 COST_INF 再乘這個倍數(baritone 1.20.0 javap AStarPathFinder.calculate0)，
 *       所以乘上去後一步至少 10⁶，有別的路一定走別的路；完全沒有別的路時 Baritone 仍可能算出穿過去的路線，由 breath_avoid 反射兜底。</li>
 * </ul>
 * 主執行緒每 10 tick 掃一次玩家周圍，Baritone 在背景執行緒只讀快照(AvoidanceMixin)。
 */
public final class BurnEdges {
	public static final int RANGE = 24;
	static final int HEIGHT = 6;
	/** 供客戶端與 Baritone 背景執行緒讀取：落腳格 → 成本倍數。 */
	private volatile Map<BlockPos, Double> costs = Map.of();
	private volatile Set<BlockPos> snapshot = Set.of();

	/** 成本不是 1 的落腳格(換新快照時是新的物件，可以用 == 比較有沒有變)。 */
	public Set<BlockPos> snapshot() {
		return snapshot;
	}

	/** 落腳格 → 成本倍數({@link Hazards#pathCost})。 */
	public Map<BlockPos, Double> costs() {
		return costs;
	}

	public void clear() {
		costs = Map.of();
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
					burn[i] = HazardScan.burns(state);
					noFluid[i] = fluid.isEmpty();
					solid[i] = !state.getCollisionShape(level, m).isEmpty();
				}
			}
		}
		// 只在掃過的範圍裡查；範圍外當成沒有(邊緣格子的鄰居都在外擴的那一格裡)
		Hazards.Burning burning = (x, y, z) -> {
			int ix = x - x0, iy = y - y0, iz = z - z0;
			return ix >= 0 && iy >= 0 && iz >= 0 && ix < w && iy < h && iz < w && burn[(iy * w + ix) * w + iz];
		};
		Hazards.Blocks ids = HazardScan.blocks(level);
		List<DragonPolicy.Cloud> clouds = HazardScan.breathClouds(level, mc.player.getBoundingBox().inflate(RANGE));
		Map<BlockPos, Double> out = new HashMap<>();
		for (int y = 1; y < h - 1; y++) {
			for (int x = 1; x < w - 1; x++) {
				for (int z = 1; z < w - 1; z++) {
					int i = (y * w + x) * w + z;
					if (!noFluid[i] || !solid[i - w * w]) continue;
					int bx = x0 + x, by = y0 + y, bz = z0 + z;
					boolean inBreath = !clouds.isEmpty() && !solid[i] && Hazards.breathTouches(bx + 0.5, by, bz + 0.5, clouds);
					double cost = Hazards.pathCost(inBreath, Hazards.burnTouches(burning, bx, by, bz), Hazards.pathContact(ids, bx, by, bz));
					if (cost != 1) out.put(new BlockPos(bx, by, bz), cost);
				}
			}
		}
		if (!out.equals(costs)) {
			costs = Map.copyOf(out);
			snapshot = Set.copyOf(out.keySet());
		}
	}
}
