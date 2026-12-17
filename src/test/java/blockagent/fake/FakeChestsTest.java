package blockagent.fake;

import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapedRecipePattern;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FakeChests} 照原版的封包往來：客戶端與伺服器各一份畫面，狀態編號過期的點擊整包重送。
 * 流程測試裡的正式程式會刻意避開這些時序(例如 {@code MenuSettle})，所以在這裡直接點。
 */
class FakeChestsTest {
	private static final BlockPos TABLE = new BlockPos(1, 64, 0);
	private static final BlockPos CHEST = new BlockPos(-1, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static FakeClient room() {
		FakeClient c = new FakeClient(new TaskHarness());
		c.floor(-4, -4, 4, 4, 63, Blocks.STONE);
		return c;
	}

	@Test
	void aClickWithAStaleStateIdBringsBackTheWholeMenuAndHidesLaterClicksUntilTheyArrive() {
		FakeClient c = room();
		c.knows(sticks());
		c.give(0, Items.OAK_PLANKS, 4);
		var menu = c.player.inventoryMenu;

		// 第 0 tick：一塊木板放進 2×2 的左上格，其餘放回快捷列(背包畫面第 36 格)
		c.chests.click(36, 0, ContainerInput.PICKUP);
		c.chests.click(1, 1, ContainerInput.PICKUP);
		c.chests.click(36, 0, ContainerInput.PICKUP);
		c.harness.tick();
		// 第 1 tick：再一塊放進左下格
		c.chests.click(36, 0, ContainerInput.PICKUP);
		c.chests.click(3, 1, ContainerInput.PICKUP);
		c.chests.click(36, 0, ContainerInput.PICKUP);
		assertEquals(1, menu.getSlot(3).getItem().getCount());
		c.harness.ticks(2);

		// 第 3 tick 第 0 tick 的點擊到了：左上格一變伺服器就回送產物格(狀態編號加一)，後兩下帶的編號過期、整包重送，
		// 客戶端第 1 tick 的預測被蓋掉
		assertTrue(menu.getSlot(3).getItem().isEmpty());
		assertEquals(3, menu.getSlot(36).getItem().getCount());
		assertTrue(menu.getSlot(0).getItem().isEmpty());
		c.harness.tick();
		// 第 4 tick 後三下也到了：再整包重送一次，兩格木板做得出木棍
		assertEquals(1, menu.getSlot(3).getItem().getCount());
		assertEquals(2, menu.getSlot(36).getItem().getCount());
		assertEquals(new ItemStack(Items.STICK, 4).toString(), menu.getSlot(0).getItem().toString());
	}

	@Test
	void clicksTheServerAgreesWithLeaveTheStateIdAlone() {
		FakeClient c = room();
		var contents = c.chest(CHEST);
		contents.setItem(0, new ItemStack(Items.COBBLESTONE, 20));

		c.chests.open(CHEST);
		var menu = c.player.containerMenu;
		assertEquals(1, menu.getStateId());
		assertEquals(20, menu.getSlot(0).getItem().getCount());
		c.chests.click(0, 0, ContainerInput.QUICK_MOVE);
		c.harness.ticks(3);

		// 伺服器套用的結果和客戶端預測的一樣：沒有東西要送，狀態編號不變
		assertTrue(contents.getItem(0).isEmpty());
		assertEquals(1, menu.getStateId());
		assertEquals(20, c.count(Items.COBBLESTONE));
	}

	@Test
	void openingAnotherMenuClosesTheFirstAndPutsItsMaterialsBack() {
		FakeClient c = room();
		c.craftingTable(TABLE);
		c.chest(CHEST);
		c.give(0, Items.OAK_PLANKS, 4);

		c.chests.open(TABLE);
		var table = c.player.containerMenu;
		// 工作台畫面第 37 格是快捷列第一格：整疊放進合成格
		c.chests.click(37, 0, ContainerInput.PICKUP);
		c.chests.click(1, 0, ContainerInput.PICKUP);
		c.harness.ticks(3);
		c.chests.open(CHEST);

		// 伺服器先關工作台(合成格放回背包)再開箱子，箱子畫面的內容帶著放回來的木板
		assertTrue(c.player.containerMenu != table);
		assertEquals(4, c.inventory.getItem(0).getCount());
	}

	@Test
	void closingWithSomethingOnTheCursorPutsItBackInTheInventory() {
		FakeClient c = room();
		var contents = c.chest(CHEST);
		contents.setItem(0, new ItemStack(Items.COBBLESTONE, 20));

		c.chests.open(CHEST);
		c.chests.click(0, 0, ContainerInput.PICKUP);
		c.player.closeContainer();
		assertSame(c.player.inventoryMenu, c.player.containerMenu);
		assertEquals(0, c.count(Items.COBBLESTONE));
		c.harness.ticks(3);

		// 伺服器關畫面時把游標上的東西放回背包，同一個 tick 同步給客戶端
		assertTrue(contents.getItem(0).isEmpty());
		assertEquals(20, c.count(Items.COBBLESTONE));
	}

	/** 上下兩塊橡木板換四根木棍(原版的配方物件)。 */
	private static CraftingRecipe sticks() {
		return new ShapedRecipe(new Recipe.CommonInfo(true), new CraftingRecipe.CraftingBookInfo(CraftingBookCategory.MISC, "sticks"),
			ShapedRecipePattern.of(Map.of('#', Ingredient.of(Items.OAK_PLANKS)), "#", "#"), new ItemStackTemplate(Items.STICK, 4));
	}
}
