package blockagent.game.world;

import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Set;

/**
 * 任務這一刻標在世界上的格子與方塊：不准拆的、正要清掉的、不准拿來墊腳的，以及尋路可以順手開採的方塊與禁止當墊腳的目標物。
 * 不可變：任務的資料有變動就換一份新的，讀的人拿到的永遠是完整的一份，所以尋路執行緒也可以讀(docs/DEV_RULES.md §3)。
 *
 * @param kept           因施工或保留門框而不准破壞的格子
 * @param keptReason     不准破壞的原因(回給 AI 的說明)
 * @param clearing       任務正要清掉的格子：尋路可以順手清
 * @param pathBreaks     尋路可以順手開採的方塊(這次 mine 的目標)
 * @param noScaffold     尋路不准拿來墊腳的格子(門口、藍圖預留的空位、計畫要放的格子)
 * @param protectedItems 尋路不准拿來墊腳的物品(這次 mine 的目標物)
 */
public record WorkSite(Set<BlockPos> kept, String keptReason, Set<BlockPos> clearing, Set<Block> pathBreaks,
					   Set<BlockPos> noScaffold, Set<Item> protectedItems) {
	/** 沒有任務、或任務什麼都沒標。 */
	public static final WorkSite NONE = new WorkSite(Set.of(), null, Set.of(), Set.of(), Set.of(), Set.of());

	/** 相容既有五參數建構子(無保留物品)。 */
	public WorkSite(Set<BlockPos> kept, String keptReason, Set<BlockPos> clearing, Set<Block> pathBreaks,
					Set<BlockPos> noScaffold) {
		this(kept, keptReason, clearing, pathBreaks, noScaffold, Set.of());
	}

	public WorkSite {
		kept = Set.copyOf(kept);
		clearing = Set.copyOf(clearing);
		pathBreaks = Set.copyOf(pathBreaks);
		noScaffold = Set.copyOf(noScaffold);
		protectedItems = Set.copyOf(protectedItems);
	}

	/** 只標了尋路可以順手開採的方塊。 */
	public static WorkSite breakingOnPath(Set<Block> blocks) {
		return new WorkSite(Set.of(), null, Set.of(), blocks, Set.of(), Set.of());
	}

	/** 標了尋路可以順手開採的方塊，以及禁止當墊腳消耗的目標物。 */
	public static WorkSite breakingOnPath(Set<Block> blocks, Set<Item> protectedItems) {
		return new WorkSite(Set.of(), null, Set.of(), blocks, Set.of(), protectedItems);
	}

	/** 只標了不准破壞的格子。 */
	public static WorkSite keeping(Set<BlockPos> cells, String reason) {
		return new WorkSite(cells, reason, Set.of(), Set.of(), Set.of());
	}

	/** 這一格不准破壞的原因；沒有保護回 null。 */
	public String keptAt(int x, int y, int z) {
		return !kept.isEmpty() && kept.contains(new BlockPos(x, y, z)) ? keptReason : null;
	}

	public boolean clearingAt(int x, int y, int z) {
		return !clearing.isEmpty() && clearing.contains(new BlockPos(x, y, z));
	}

	public boolean noScaffoldAt(int x, int y, int z) {
		return !noScaffold.isEmpty() && noScaffold.contains(new BlockPos(x, y, z));
	}

	public boolean breaksOnPath(BlockState state) {
		return pathBreaks.contains(state.getBlock());
	}
}
