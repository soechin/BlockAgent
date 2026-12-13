package blockagent.game.tasks;

import net.minecraft.core.component.DataComponents;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.inventory.SimpleContainerData;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.BrewingInput;
import net.minecraft.world.item.crafting.BrewingRecipe;

import java.util.List;
import java.util.Optional;

/**
 * {@link FakeClient} 的一座釀造台：五格(0–2 瓶子、3 藥材、4 燃料)與畫面同步的四個值，伺服器那側每個 tick 照原版
 * {@code BrewingStandBlockEntity.serverTick}(javap 26.3)跑：燃料用完時吃一份燃料，釀著的倒數，倒數到 0 而且還釀得成就把每個瓶子換成配方的產物、
 * 藥材少一個；藥材換了或釀不成就停；沒在釀而釀得成、還有燃料就花一次燃料開始釀。
 * 原版的 {@code serverTick} 只收 {@code ServerLevel}，所以照它的步驟寫在這裡，配方比對用原版的 {@link BrewingRecipe}。
 * 這些是伺服器那份，客戶端的畫面每個 tick 由 {@link FakeChests} 同步。燃料的剩餘物(原版沒有燃料有)、瓶子的方塊外觀沒有做。
 */
final class FakeBrewing {
	/** 一份燃料能釀幾次(原版 {@code BrewingStandBlockEntity.DEFAULT_FUEL_USES}；烈焰粉的資料也是 20)。 */
	private static final int FUEL_USES = 20;
	/** 釀一次要幾個 tick(原版 {@code BREWING_TIME_SECONDS} 20 秒；烈焰粉的速度倍率是 1)。 */
	private static final int BREW_TICKS = 20 * 20;
	/** 畫面同步的四個值({@code DATA_BREW_TIME}、{@code DATA_FUEL_USES}、{@code DATA_TOTAL_BREW_TIME}、{@code DATA_TOTAL_FUEL_USES})。 */
	private static final int BREW_TIME = 0, FUEL = 1, TOTAL_BREW_TIME = 2, TOTAL_FUEL = 3;
	private static final int INGREDIENT = 3, FUEL_SLOT = 4;

	final SimpleContainer slots = new SimpleContainer(5);
	final SimpleContainerData data = new SimpleContainerData(4);
	private final List<BrewingRecipe> recipes;
	/** 開始釀時的藥材：中途換成別的就停。 */
	private Item ingredient;

	FakeBrewing(List<BrewingRecipe> recipes) {
		this.recipes = recipes;
	}

	void tick() {
		ItemStack fuel = slots.getItem(FUEL_SLOT);
		if (data.get(FUEL) <= 0 && fuel.has(DataComponents.BREWING_FUEL)) {
			data.set(FUEL, FUEL_USES);
			data.set(TOTAL_FUEL, FUEL_USES);
			fuel.shrink(1);
		}
		boolean brewable = brewable();
		ItemStack reagent = slots.getItem(INGREDIENT);
		if (data.get(BREW_TIME) > 0) {
			data.set(BREW_TIME, data.get(BREW_TIME) - 1);
			if (data.get(BREW_TIME) == 0 && brewable) brew();
			else if (!brewable || !reagent.is(ingredient)) data.set(BREW_TIME, 0);
		} else if (brewable && data.get(FUEL) > 0) {
			data.set(FUEL, data.get(FUEL) - 1);
			data.set(BREW_TIME, BREW_TICKS);
			data.set(TOTAL_BREW_TIME, BREW_TICKS);
			ingredient = reagent.getItem();
		}
	}

	private boolean brewable() {
		ItemStack reagent = slots.getItem(INGREDIENT);
		if (reagent.isEmpty()) return false;
		for (int i = 0; i < 3; i++) {
			if (!slots.getItem(i).isEmpty() && recipe(slots.getItem(i), reagent).isPresent()) return true;
		}
		return false;
	}

	private void brew() {
		ItemStack reagent = slots.getItem(INGREDIENT);
		for (int i = 0; i < 3; i++) {
			ItemStack bottle = slots.getItem(i);
			Optional<BrewingRecipe> recipe = recipe(bottle, reagent);
			if (recipe.isPresent()) slots.setItem(i, recipe.get().assemble(new BrewingInput(bottle, reagent)));
		}
		reagent.shrink(1);
	}

	private Optional<BrewingRecipe> recipe(ItemStack bottle, ItemStack reagent) {
		BrewingInput input = new BrewingInput(bottle, reagent);
		return recipes.stream().filter(r -> r.matches(input)).findFirst();
	}
}
