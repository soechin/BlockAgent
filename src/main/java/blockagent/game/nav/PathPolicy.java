package blockagent.game.nav;

import blockagent.core.combat.DragonPolicy;
import blockagent.core.nav.Goal;
import blockagent.core.nav.PathRules;
import blockagent.game.scan.DangerZones;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 導航算路與走路時要照的規矩、要避開的地方。{@code Agent} 在 client thread 合成一份新的整份換掉；
 * 尋路執行緒只透過 {@link Nav#policy()} 讀這一份(docs/DEV_RULES.md §3)。
 * 清單與對照表都不可變；{@code noScaffold} 與 {@code breaks} 會在尋路執行緒被呼叫，任務的格子與方塊由合成時那一份不可變的
 * {@code WorkSite} 回答，{@code breaks} 另外讀的所有權帳本是執行緒安全的。
 *
 * @param rules              走路的一方的要求
 * @param noScaffold         不准拿來墊腳的格子(門口、藍圖預留的空位、預計要蓋方塊的格子)
 * @param breaks             開路時哪些方塊可以順手拆
 * @param threats            要繞開的威脅圈；正在保命、撤退或戰鬥時是空的(要立刻算出短路線)，交戰中的目標也不在裡面
 * @param burnCosts          貼著岩漿與火的落腳格，值是成本要乘的倍數
 * @param clouds             龍息雲與預測的噴火範圍，路線不能穿過
 * @param escapingBreath     正在逃出龍息：准許從雲裡往外走
 * @param excludedScaffolds  不准拿來當尋路墊腳的物品(目前與最近採集任務的目標物，避免消耗成果)
 */
public record PathPolicy(PathRules rules, Goal.Region noScaffold, BreakRule breaks, List<DangerZones.Zone> threats,
						 Map<BlockPos, Double> burnCosts, List<DragonPolicy.Cloud> clouds, boolean escapingBreath,
						 Set<Item> excludedScaffolds) {
	/** 相容既有七參數建構子(不排除任何墊腳物品)。 */
	public PathPolicy(PathRules rules, Goal.Region noScaffold, BreakRule breaks, List<DangerZones.Zone> threats,
					  Map<BlockPos, Double> burnCosts, List<DragonPolicy.Cloud> clouds, boolean escapingBreath) {
		this(rules, noScaffold, breaks, threats, burnCosts, clouds, escapingBreath, Set.of());
	}

	public PathPolicy {
		threats = List.copyOf(threats);
		burnCosts = Map.copyOf(burnCosts);
		clouds = List.copyOf(clouds);
		excludedScaffolds = Set.copyOf(excludedScaffolds);
	}

	/** 開路時 (x,y,z) 這格的方塊能不能順手拆。 */
	@FunctionalInterface
	public interface BreakRule {
		boolean allows(int x, int y, int z, BlockState state);

		/** (x,y,z) 這格是不是走路時自己墊腳放的方塊(拆它不照一般挖掘加價)；沒有所有權帳本的替身一律不是。 */
		default boolean ownScaffold(int x, int y, int z, BlockState state) {
			return false;
		}

		/**
		 * (x,y,z) 是不是開路自己走過的路面：{@link #allows} 照樣不准拆，但挖它旁邊的格子不因它照受保護的方塊加價
		 * (docs/ARCHITECTURE.md §4.7)。沒有任務標記的替身一律不是。
		 */
		default boolean ownRoad(int x, int y, int z) {
			return false;
		}

		/**
		 * {@link #allows} 不准時是哪一種保護(回報用，只在說明停下原因時問)：照守門員的分類，例如別人的方塊、傳送門框、
		 * 任務標的格子(開路走過的地板)。准拆或答不出回 null；沒有守門員的替身一律答不出。
		 */
		default String denial(int x, int y, int z, BlockState state) {
			return null;
		}
	}
}
