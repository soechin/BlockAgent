package blockagent.game.world;

import blockagent.core.result.Outcome;
import blockagent.core.StuckPolicy;
import blockagent.core.nav.PathRules;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 任務的政策宣告：任務執行期間，導航、守門員、反射與 Mixin 各自要知道的事。任務只宣告一次，
 * 之後別處只讀這份宣告，不回頭問任務；會隨進度改變的項目宣告成判斷式，由任務的資料回答，只在 client thread 呼叫。
 * 尋路執行緒要讀的格子與方塊另外放在不可變的 {@link WorkSite}，由 {@code site} 交出當下那一份。
 *
 * @param path              走路時對導航的要求(每次套用導航設定時讀一次)
 * @param crossesDimensions 任務本身就是要換維度(進傳送門)：尋路可以穿過傳送門，換維度後也不會被結束
 * @param onFoot            全程要用腳走動：不能坐在載具上開始
 * @param stuck             卡住門檻的類別(走路 10 秒；施工與挖掘 20 秒)
 * @param site              任務這一刻標在世界上的格子與方塊(不准拆、正要清、不准墊腳、尋路可順手開採)
 * @param breaks            任務本來就會主動破壞的方塊(用來分辨正常作業與尋路意外拆屋)
 * @param mayBreak          這次破壞任務准不准；不准時靜默拒絕
 * @param neverPlaces       任務期間不准放任何方塊；有人要放時靜默拒絕
 * @param mayPlace          施工放置時，這一格准不准放這種物品
 * @param planned           這一格是正式建造計畫的一部分(用來分辨正式建築與尋路墊腳)
 * @param hotbarKeep        要留在快捷列的物品(指定的工具、正要蓋的建材)；沒有要留的回 null
 * @param ignoredThreat     自衛反射挑威脅時要略過的實體(第二個參數是最近打自己的那一隻)
 * @param eatsByItself      任務會依停手線自己停手進食：血少時進食反射不插進來
 * @param dodgesDragon      任務正在自己處理終界龍龍身的走位
 * @param endsOnInterrupt   被反射打斷就以這個結果結束，不在反射之後接著做；null 是暫停後接著做
 */
public record TaskPolicy(
	Supplier<PathRules> path,
	boolean crossesDimensions,
	boolean onFoot,
	StuckPolicy.Category stuck,
	Supplier<WorkSite> site,
	Predicate<BlockState> breaks,
	Predicate<BlockPos> mayBreak,
	boolean neverPlaces,
	PlaceTest mayPlace,
	Predicate<BlockPos> planned,
	Supplier<Predicate<ItemStack>> hotbarKeep,
	BiPredicate<Entity, Entity> ignoredThreat,
	boolean eatsByItself,
	BooleanSupplier dodgesDragon,
	Supplier<Outcome> endsOnInterrupt) {

	/** 沒有任務時的宣告：什麼都不限制、什麼都不保護。 */
	public static final TaskPolicy NONE = declare().build();

	@FunctionalInterface
	public interface PlaceTest {
		boolean allows(Level level, BlockPos pos, Item item);
	}

	public static Builder declare() {
		return new Builder();
	}

	/** 逐項宣告；沒宣告的項目就是不限制、不保護。 */
	public static final class Builder {
		private Supplier<PathRules> path = () -> PathRules.FREE;
		private boolean crossesDimensions;
		private boolean onFoot;
		private StuckPolicy.Category stuck = StuckPolicy.Category.WALK;
		private Supplier<WorkSite> site = () -> WorkSite.NONE;
		private Predicate<BlockState> breaks = _ -> false;
		private Predicate<BlockPos> mayBreak = _ -> true;
		private boolean neverPlaces;
		private PlaceTest mayPlace = (_, _, _) -> true;
		private Predicate<BlockPos> planned = _ -> false;
		private Supplier<Predicate<ItemStack>> hotbarKeep = () -> null;
		private BiPredicate<Entity, Entity> ignoredThreat = (_, _) -> false;
		private boolean eatsByItself;
		private BooleanSupplier dodgesDragon = () -> false;
		private Supplier<Outcome> endsOnInterrupt;

		private Builder() {
		}

		public Builder path(PathRules rules) {
			return path(() -> rules);
		}

		public Builder path(Supplier<PathRules> rules) {
			this.path = rules;
			return this;
		}

		public Builder crossesDimensions(boolean crosses) {
			this.crossesDimensions = crosses;
			return this;
		}

		public Builder onFoot() {
			this.onFoot = true;
			return this;
		}

		public Builder stuck(StuckPolicy.Category category) {
			this.stuck = category;
			return this;
		}

		/** 標的格子不會變的任務。 */
		public Builder site(WorkSite fixed) {
			return site(() -> fixed);
		}

		/** 標的格子會隨進度變的任務：每次變動換一份新的，這裡交出當下那一份。 */
		public Builder site(Supplier<WorkSite> current) {
			this.site = current;
			return this;
		}

		public Builder breaks(Predicate<BlockState> blocks) {
			this.breaks = blocks;
			return this;
		}

		/** 任務本來就會破壞任何方塊(挖掘、清場、施工)。 */
		public Builder breaksAnything() {
			return breaks(_ -> true);
		}

		public Builder mayBreak(Predicate<BlockPos> cells) {
			this.mayBreak = cells;
			return this;
		}

		public Builder neverPlaces() {
			this.neverPlaces = true;
			return this;
		}

		public Builder mayPlace(PlaceTest test) {
			this.mayPlace = test;
			return this;
		}

		public Builder planned(Predicate<BlockPos> cells) {
			this.planned = cells;
			return this;
		}

		public Builder hotbarKeep(Supplier<Predicate<ItemStack>> items) {
			this.hotbarKeep = items;
			return this;
		}

		public Builder ignoresThreat(BiPredicate<Entity, Entity> entities) {
			this.ignoredThreat = entities;
			return this;
		}

		public Builder eatsByItself() {
			this.eatsByItself = true;
			return this;
		}

		public Builder dodgesDragon(BooleanSupplier active) {
			this.dodgesDragon = active;
			return this;
		}

		public Builder endsWhenInterrupted(Supplier<Outcome> failure) {
			this.endsOnInterrupt = failure;
			return this;
		}

		public TaskPolicy build() {
			return new TaskPolicy(path, crossesDimensions, onFoot, stuck, site, breaks, mayBreak, neverPlaces, mayPlace, planned,
				 hotbarKeep, ignoredThreat, eatsByItself, dodgesDragon, endsOnInterrupt);
		}
	}
}
