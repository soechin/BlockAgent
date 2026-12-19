package blockagent.game.world;

import blockagent.core.items.SmeltBatches;
import blockagent.core.portal.EyeTrack;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** 這個世界裡任務之間留下來的東西：一個任務記下，之後的任務或工具接著用；換世界時清掉。只在 client thread 讀寫。 */
public final class Carryover {
	/** 放進熔爐還沒收回的批次。 */
	public final SmeltBatches smelting = new SmeltBatches();
	/** 上一次丟終界之眼的起點與方向，跟下一次交叉估計要塞位置。 */
	public EyeTrack.Throw lastEyeThrow;
	/** 任務結束時沒拆完的鷹架，依維度記住，下一個建造任務一併拆除。 */
	private final Map<String, Set<BlockPos>> scaffolds = new HashMap<>();
	/** 最近一次採集任務取得的目標物品：緊接著的尋路墊腳預設排除，避免把剛採的成果消耗掉(R168)。 */
	private Set<Item> recentHarvest = Set.of();

	public void rememberScaffolds(String dim, Collection<BlockPos> cells) {
		if (dim == null || cells.isEmpty()) return;
		scaffolds.computeIfAbsent(dim, _ -> new LinkedHashSet<>()).addAll(cells);
	}

	public Set<BlockPos> takeScaffolds(String dim) {
		if (dim == null) return Set.of();
		Set<BlockPos> saved = scaffolds.remove(dim);
		return saved == null ? Set.of() : saved;
	}

	public void rememberHarvest(Collection<Item> items) {
		this.recentHarvest = items == null || items.isEmpty() ? Set.of() : Set.copyOf(items);
	}

	public Set<Item> recentHarvest() {
		return recentHarvest;
	}

	public void clearHarvest() {
		this.recentHarvest = Set.of();
	}

	public void clear() {
		smelting.clear();
		lastEyeThrow = null;
		scaffolds.clear();
		recentHarvest = Set.of();
	}
}
