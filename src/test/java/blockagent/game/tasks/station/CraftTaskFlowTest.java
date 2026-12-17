package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.core.VanillaData;
import blockagent.core.items.Recipes;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapedRecipePattern;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link CraftTask} 不進遊戲從開工跑到結案：計畫照 jar 內建的原版配方排(與正式的 {@code craft} 工具相同)，
 * 伺服器那一側的產物格照測試給的原版配方物件算(見 {@link FakeClient#knows})。
 * <p>
 * 這裡驗背包 2×2 與工作台合成的點擊順序、伺服器不認得配方時合成格收回、補料不夠、合成格清不掉({@code GRID_STUCK})。畫面照原版同步(見 {@code FakeChests})：
 * {@code MenuSettle} 讓兩次放料隔兩個 tick，第一次的回應整包重送時暫時蓋掉第二次的預測，它等到重送停了才往下做。
 * 伺服器延遲比替身的 3 tick 長很多時產物格等不到(見 docs/KNOWN_ISSUES.md R138)。分批做、暫停與恢復、就地放工作台與副手合成由遊戲情境
 * ({@code craft_in_batches}、{@code craft_resume_after_pause}、{@code craft_in_place}、{@code offhand_craft_equip})守。
 */
class CraftTaskFlowTest {
	private static final BlockPos TABLE = new BlockPos(3, 64, 0);
	private static Recipes recipes;

	@BeforeAll
	static void boot() throws Exception {
		blockagent.Vanilla.boot();
		recipes = VanillaData.fromClasspath(CraftTaskFlowTest.class.getClassLoader()).recipes();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void sticksAreMadeOnTheInventoryGridAndOneShiftClickTakesBothCrafts() {
		Bench b = new Bench();
		b.c.give(0, Items.OAK_PLANKS, 4);

		Event done = b.craft("minecraft:stick", 8, Map.of("minecraft:oak_planks", 4), null);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=craft item=stick made=8/8 step=1/1 "), done.text());
		// 兩格各放兩塊木板(一批做兩次)，Shift 點產物格一下：客戶端只預測得到一份，其餘由伺服器接著做
		assertEquals(List.of("t1 click slot 36 button 0 PICKUP", "t1 click slot 1 button 1 PICKUP", "t1 click slot 1 button 1 PICKUP",
			"t1 click slot 36 button 0 PICKUP", "t3 click slot 36 button 0 PICKUP", "t3 click slot 3 button 0 PICKUP",
			"t8 click slot 0 button 0 QUICK_MOVE"), b.c.sent);
		assertEquals(8, b.c.count(Items.STICK));
		assertEquals(0, b.c.count(Items.OAK_PLANKS));
	}

	@Test
	void planksThatRunOutWhileFillingAreReportedAsShort() {
		Bench b = new Bench();
		// 排計畫時以為有四塊木板，背包其實只剩三塊
		b.c.give(0, Items.OAK_PLANKS, 3);

		Event done = b.craft("minecraft:stick", 8, Map.of("minecraft:oak_planks", 4), null);

		// 第一格放了兩塊，第二格只放得進一塊：缺一塊結案，放進去的收回背包
		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("code=MISSING_MATERIALS item=stick made=0/8 "), done.text());
		assertTrue(done.text().contains("| not enough #planks: short by 1 |"), done.text());
		assertEquals(List.of("t1 click slot 36 button 0 PICKUP", "t1 click slot 1 button 1 PICKUP", "t1 click slot 1 button 1 PICKUP",
			"t1 click slot 36 button 0 PICKUP", "t3 click slot 36 button 0 PICKUP", "t3 click slot 3 button 0 PICKUP", "t3 click slot 1 button 0 QUICK_MOVE",
			"t3 click slot 3 button 0 QUICK_MOVE"), b.c.sent);
		assertEquals(3, b.c.count(Items.OAK_PLANKS));
	}

	@Test
	void aGridItCannotClearIntoAFullInventoryStopsTheCraft() {
		Bench b = new Bench();
		b.c.give(0, Items.OAK_PLANKS, 4);
		for (int i = 1; i < 36; i++) b.c.give(i, Items.DIRT, 64);
		// 背包畫面的合成格裡留著一塊圓石，背包滿了收不回去
		b.c.player.inventoryMenu.getCraftSlots().setItem(0, new ItemStack(Items.COBBLESTONE));

		Event done = b.craft("minecraft:stick", 8, Map.of("minecraft:oak_planks", 4), null);

		// 開工前清合成格：Shift 點那一格收不回去，等伺服器對齊再試，到時限(MENU_QUIET)結案
		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("code=INTERRUPTED item=stick made=0/8 "), done.text());
		assertTrue(done.text().contains("| crafting grid is not empty and could not be cleared |"), done.text());
		assertTrue(b.c.sent.stream().allMatch(line -> line.endsWith("click slot 1 button 0 QUICK_MOVE")), b.c.sent.toString());
		assertEquals("t20 click slot 1 button 0 QUICK_MOVE", b.c.sent.getLast());
		assertTrue(b.c.player.inventoryMenu.getCraftSlots().getItem(0).is(Items.COBBLESTONE));
		assertEquals(4, b.c.count(Items.OAK_PLANKS));
	}

	@Test
	void aWoodenPickaxeIsMadeAtTheTableNearby() {
		Bench b = new Bench();
		b.c.craftingTable(TABLE);
		b.c.give(0, Items.OAK_PLANKS, 3);
		b.c.give(1, Items.STICK, 2);

		Event done = b.craft("minecraft:wooden_pickaxe", 1, Map.of("minecraft:oak_planks", 3, "minecraft:stick", 2), TABLE);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=craft item=wooden_pickaxe made=1/1 step=1/1 "), done.text());
		// 右鍵開工作台，上排三格各一塊木板、中間直排兩根木棍，取出產物，關上
		assertEquals("t1 use oak_planks on 3, 64, 0 west", b.c.sent.getFirst());
		assertEquals(List.of("t24 click slot 0 button 0 QUICK_MOVE", "t27 close"), b.c.sent.subList(b.c.sent.size() - 2, b.c.sent.size()));
		assertEquals(1, b.c.count(Items.WOODEN_PICKAXE));
		assertEquals(0, b.c.count(Items.OAK_PLANKS));
		assertEquals(0, b.c.count(Items.STICK));
	}

	@Test
	void aRecipeTheServerDoesNotKnowIsReportedAndTheGridComesBack() {
		Bench b = new Bench();
		b.c.craftingTable(TABLE);
		b.c.give(0, Items.OAK_PLANKS, 3);
		b.c.give(1, Items.STICK, 2);

		// 伺服器的配方跟本地資料不同(例如資料包改掉了木鎬)：材料都放上去了，產物格一直是空的
		Event done = b.craft("minecraft:wooden_pickaxe", 1, Map.of("minecraft:oak_planks", 3, "minecraft:stick", 2), TABLE, false);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("code=MISSING_MATERIALS item=wooden_pickaxe made=0/1 "), done.text());
		assertTrue(done.text().contains("grid did not produce wooden_pickaxe (result slot: empty); the server's recipes may differ"), done.text());
		// 等不到產物，把五格逐一 Shift 收回背包再關上
		assertEquals(List.of("t28 click slot 1 button 0 QUICK_MOVE", "t28 click slot 2 button 0 QUICK_MOVE", "t28 click slot 3 button 0 QUICK_MOVE",
			"t28 click slot 5 button 0 QUICK_MOVE", "t28 click slot 8 button 0 QUICK_MOVE", "t28 close"), b.c.sent.subList(b.c.sent.size() - 6, b.c.sent.size()));
		assertEquals(3, b.c.count(Items.OAK_PLANKS));
		assertEquals(2, b.c.count(Items.STICK));
	}

	/** 石地上的工作檯面。 */
	/**
	 * 在工作台一批做兩把木鎬，Shift 點產物格的下一個 tick 反射接手(關畫面)、十個 tick 後交還：伺服器做完兩把、材料用完。
	 * 任務收拾時照預測把合成格「剩下」的料搬回背包，伺服器的更正因畫面已關被丟掉，現在以「inventory is full: crafted 1 of 2」結案，
	 * 客戶端背包也停在預測(一把木鎬加上已用掉的料)，是 docs/KNOWN_ISSUES.md R158，這裡不驗回報與客戶端背包。
	 */
	@Test
	void aTakeoverRightAfterTheShiftClickAtTheTableLeavesBothPickaxesOnTheServer() {
		Bench b = new Bench();
		b.c.craftingTable(TABLE);
		b.c.give(0, Items.OAK_PLANKS, 6);
		b.c.give(1, Items.STICK, 4);
		long[] took = {-1};
		b.c.eachTick(() -> {
			if (took[0] < 0 && b.c.sent.stream().anyMatch(op -> op.endsWith("click slot 0 button 0 QUICK_MOVE"))) took[0] = b.h.tick;
			if (took[0] >= 0 && b.h.tick == took[0] + 1) b.h.reflexBegins(blockagent.core.body.Channel.ALL);
			if (took[0] >= 0 && b.h.tick == took[0] + 11) b.h.reflexEnds();
		});

		b.craft("minecraft:wooden_pickaxe", 2, Map.of("minecraft:oak_planks", 6, "minecraft:stick", 4), TABLE);
		b.h.ticks(b.c.serverDelay);

		assertEquals(2, b.c.serverCount(Items.WOODEN_PICKAXE));
		assertEquals(0, b.c.serverCount(Items.OAK_PLANKS));
		assertEquals(0, b.c.serverCount(Items.STICK));
	}

	private static final class Bench {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);

		Bench() {
			c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
			c.ticksPerBlock = 5;
		}

		Event craft(String item, int count, Map<String, Integer> inventory, BlockPos table) {
			return craft(item, count, inventory, table, true);
		}

		/** 照正式 {@code craft} 工具的做法排計畫(背包內容、附近有沒有工作台)，跑到結案；{@code serverKnows} 時伺服器認得做木鎬的配方。 */
		Event craft(String item, int count, Map<String, Integer> inventory, BlockPos table, boolean serverKnows) {
			if (serverKnows) c.knows(woodenPickaxeRecipes());
			Recipes.Plan plan = recipes.planCraft(item, count, inventory, table != null);
			assertTrue(plan.ok(), plan.toString());
			CraftTask task = new CraftTask(h.kit, plan, item, count, table);
			assertTrue(h.start(task).isOk());
			for (int i = 0; i < 400 && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
			return h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		}
	}

	/** 伺服器的原版配方(類別載入時還沒 bootstrap，所以在案例裡才建)：橡木板、木棍、木鎬。 */
	private static CraftingRecipe[] woodenPickaxeRecipes() {
		Recipe.CommonInfo show = new Recipe.CommonInfo(true);
		// oak_planks：一塊橡木原木換四塊橡木板(不限位置)
		CraftingRecipe planks = new ShapelessRecipe(show, new CraftingRecipe.CraftingBookInfo(CraftingBookCategory.BUILDING, "planks"),
			new ItemStackTemplate(Items.OAK_PLANKS, 4), List.of(Ingredient.of(Items.OAK_LOG)));
		// stick：上下兩塊木板換四根木棍
		CraftingRecipe sticks = new ShapedRecipe(show, new CraftingRecipe.CraftingBookInfo(CraftingBookCategory.MISC, "sticks"),
			ShapedRecipePattern.of(Map.of('#', Ingredient.of(Items.OAK_PLANKS)), "#", "#"), new ItemStackTemplate(Items.STICK, 4));
		// wooden_pickaxe：上排三塊木板，中間一直排兩根木棍
		CraftingRecipe pickaxe = new ShapedRecipe(show, new CraftingRecipe.CraftingBookInfo(CraftingBookCategory.EQUIPMENT, ""),
			ShapedRecipePattern.of(Map.of('X', Ingredient.of(Items.OAK_PLANKS), '#', Ingredient.of(Items.STICK)), "XXX", " # ", " # "),
			new ItemStackTemplate(Items.WOODEN_PICKAXE));
		return new CraftingRecipe[]{planks, sticks, pickaxe};
	}
}
