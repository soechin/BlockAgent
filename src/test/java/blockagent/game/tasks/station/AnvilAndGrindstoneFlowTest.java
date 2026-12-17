package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.item.enchantment.Enchantments;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link AnvilTask} 與 {@link GrindstoneTask} 不進遊戲從開工跑到結案：石地上一座鐵砧與一座砂輪，
 * 產物與花費照原版畫面在客戶端算(見 {@link FakeClient#anvil}、{@link FakeClient#grindstone})。
 * <p>
 * 這裡驗放料、取產物、關畫面的順序，等級不夠時材料收回，鐵砧在伺服器取產物時照原版擲碎裂({@link FakeClient#seed} 挑結果)，
 * 砂輪等經驗球吸收完才算經驗(經驗球由案例注入)。不能頂替遊戲情境 {@code anvil}、{@code grindstone}(合書、太貴拒絕、拆附魔得經驗)。
 */
class AnvilAndGrindstoneFlowTest {
	private static final BlockPos ANVIL = new BlockPos(3, 64, 0);
	private static final BlockPos GRINDSTONE = new BlockPos(3, 64, 2);
	/** 取產物那一下在路上的 tick 數：在延遲預算(SPEC §4，10 tick)以內，任務要等得到伺服器的結果。 */
	private static final int SLOW_TAKE_TICKS = 8;

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void repairsAndRenamesASwordWithIronAtTheAnvil() {
		Shop s = new Shop();
		s.c.give(0, worn(Items.IRON_SWORD, 200));
		s.c.give(1, Items.IRON_INGOT, 4);
		s.c.player.experienceLevel = 5;

		Event done = s.run(new AnvilTask(s.h.kit, AnvilTask.Mode.APPLY, ANVIL, Items.IRON_SWORD, null, Items.IRON_INGOT, null, "Edge", null));

		// 一個鐵錠補四分之一耐久(原版 AnvilMenu.createResult)：200 點磨損要四個，花費 4 級加改名 1 級
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=anvil action=apply pos=3,64,0 result=\"iron_sword[dur=250/250;name=\\\"Edge\\\"]\" cost=5 level=0 "), done.text());
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t7 click slot 30 button 0 PICKUP", "t7 click slot 0 button 0 PICKUP",
			"t7 click slot 31 button 0 PICKUP", "t7 click slot 1 button 0 PICKUP", "t10 click slot 2 button 0 QUICK_MOVE", "t22 close"), s.c.sent);
		assertEquals(0, s.c.count(Items.IRON_INGOT));
		assertEquals(0, s.c.player.experienceLevel);
	}

	@Test
	void aChippedAnvilThatBreaksOnTheTakeIsGoneOnBothSides() {
		Shop s = new Shop();
		s.c.block(ANVIL, Blocks.DAMAGED_ANVIL.defaultBlockState().setValue(AnvilBlock.FACING, Direction.NORTH));
		// 這個種子讓伺服器取產物時那 12% 擲中(AnvilMenu.onTake)；受損的鐵砧再壞一級就碎掉
		s.c.seed(15 * 1_000_003L);
		s.c.give(0, worn(Items.IRON_SWORD, 200));
		s.c.give(1, Items.IRON_INGOT, 4);
		s.c.player.experienceLevel = 5;

		Event done = s.run(new AnvilTask(s.h.kit, AnvilTask.Mode.APPLY, ANVIL, Items.IRON_SWORD, null, Items.IRON_INGOT, null, "Edge", null));

		// 產物照樣拿到；取產物後等一個來回才看鐵砧，看得到伺服器把它弄碎了
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" anvil_broken=true"), done.text());
		assertEquals(1, s.c.count(Items.IRON_SWORD));
		assertTrue(s.c.serverBlock(ANVIL).isAir());
		assertTrue(s.c.level.getBlockState(ANVIL).isAir());
	}

	@Test
	void aRepairItCannotAffordIsReportedAndTheSwordComesBack() {
		Shop s = new Shop();
		s.c.give(0, worn(Items.IRON_SWORD, 200));
		s.c.give(1, Items.IRON_INGOT, 4);
		s.c.player.experienceLevel = 3;

		Event done = s.run(new AnvilTask(s.h.kit, AnvilTask.Mode.APPLY, ANVIL, Items.IRON_SWORD, null, Items.IRON_INGOT, null, null, null));

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("code=MISSING_MATERIALS "), done.text());
		assertTrue(done.text().contains("need_level=4 have_level=3 | not enough experience levels"), done.text());
		// 放進去的劍與鐵錠收回背包
		assertEquals(1, s.c.count(Items.IRON_SWORD));
		assertEquals(4, s.c.count(Items.IRON_INGOT));
		assertEquals(3, s.c.player.experienceLevel);
	}

	@Test
	void mergesTwoWornSwordsAtTheGrindstone() {
		Shop s = new Shop();
		s.c.give(0, worn(Items.IRON_SWORD, 200));
		s.c.give(1, worn(Items.IRON_SWORD, 150));

		Event done = s.run(new GrindstoneTask(s.h.kit, GRINDSTONE, Items.IRON_SWORD, null, Items.IRON_SWORD, null, null));

		// 兩把的剩餘耐久相加再加上限的 5%(原版 GrindstoneMenu.mergeItems)：50 + 100 + 12
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=grindstone pos=3,64,2 item=iron_sword result=\"iron_sword[dur=162/250]\" level=0 xp_gained=0 "), done.text());
		assertEquals(List.of("t1 use air on 3, 64, 2 west", "t7 click slot 30 button 0 PICKUP", "t7 click slot 0 button 0 PICKUP",
			"t7 click slot 31 button 0 PICKUP", "t7 click slot 1 button 0 PICKUP", "t9 click slot 2 button 0 QUICK_MOVE", "t10 close"), s.c.sent);
		assertEquals(1, s.c.count(Items.IRON_SWORD));
	}

	@Test
	void waitsForTheExperienceOrbBeforeCountingWhatTheGrindstoneGave() {
		Shop s = new Shop();
		ItemStack sword = new ItemStack(Items.IRON_SWORD);
		sword.enchant(s.c.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.SHARPNESS), 1);
		s.c.give(0, sword);
		// 伺服器取產物時在砂輪上生成經驗球(GrindstoneMenu 的產物格 onTake → ExperienceOrb.award)，八個 tick 後飛到身上被吸收：
		// 鋒利 I 的最低花費 1，經驗 ceil(1 / 2) + nextInt(1) = 1 點
		long[] orbAt = {-1};
		ExperienceOrb[] orb = {null};
		s.c.eachTick(() -> {
			if (orbAt[0] < 0) {
				String take = s.c.sent.stream().filter(line -> line.endsWith("QUICK_MOVE")).findFirst().orElse(null);
				if (take == null || s.h.tick != Long.parseLong(take.substring(1, take.indexOf(' '))) + s.c.serverDelay) return;
				orbAt[0] = s.h.tick;
				orb[0] = s.c.spawn(EntityTypes.EXPERIENCE_ORB, 3.5, 64.2, 2.5);
			} else if (orb[0].isAlive() && s.h.tick == orbAt[0] + 8) {
				s.c.remove(orb[0]);
				s.c.awardXp(1);
			}
		});

		Event done = s.run(new GrindstoneTask(s.h.kit, GRINDSTONE, Items.IRON_SWORD, null, null, null, null));

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" xp_gained=1 "), done.text());
	}

	private static ItemStack worn(net.minecraft.world.item.Item item, int damage) {
		ItemStack stack = new ItemStack(item);
		stack.setDamageValue(damage);
		return stack;
	}

	/** 石地上一座鐵砧、一座砂輪，玩家站在西邊。 */
	/**
	 * 放料照常，伺服器把取產物那一下彈回：伺服器那份背包還是兩把磨損的劍(關畫面時從砂輪退回)，沒有合成的那把。
	 * 任務取完只等客戶端預測的產物格變空就關畫面，現在照預測回報 {@code result=iron_sword[dur=162/250]}，客戶端背包也留著那把預測的劍，
	 * 是 docs/REVIEW.md R157，這裡不驗回報與客戶端背包。
	 */
	@Test
	void aTakeTheServerBouncesLeavesBothWornSwordsOnTheServer() {
		Shop s = new Shop();
		s.c.give(0, worn(Items.IRON_SWORD, 200));
		s.c.give(1, worn(Items.IRON_SWORD, 150));
		// 前四下是放料，之後的點擊(取產物)伺服器不接受
		s.c.eachTick(() -> s.c.bounceClicks = s.c.sent.size() >= 5);

		s.run(new GrindstoneTask(s.h.kit, GRINDSTONE, Items.IRON_SWORD, null, Items.IRON_SWORD, null, null));
		s.h.ticks(s.c.serverDelay);

		assertEquals(2, s.c.serverCount(Items.IRON_SWORD));
	}

	/**
	 * 取產物的那一下在路上走 8 tick(延遲預算 10 tick 以內)：受損的鐵砧在伺服器取產物時碎掉，要等到伺服器處理完才看鐵砧，
	 * 回報 {@code anvil_broken=true}。
	 */
	@Test
	void aChippedAnvilThatBreaksOnASlowTakeIsReportedBroken() {
		Shop s = new Shop();
		s.c.block(ANVIL, Blocks.DAMAGED_ANVIL.defaultBlockState().setValue(AnvilBlock.FACING, Direction.NORTH));
		s.c.seed(15 * 1_000_003L);
		s.c.give(0, worn(Items.IRON_SWORD, 200));
		s.c.give(1, Items.IRON_INGOT, 4);
		s.c.player.experienceLevel = 5;
		// 前四下是放料，之後的點擊(取產物)慢 8 tick 才到伺服器
		s.c.eachTick(() -> s.c.serverDelay = s.c.sent.size() >= 5 ? SLOW_TAKE_TICKS : 3);

		Event done = s.run(new AnvilTask(s.h.kit, AnvilTask.Mode.APPLY, ANVIL, Items.IRON_SWORD, null, Items.IRON_INGOT, null, "Edge", null));

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" anvil_broken=true"), done.text());
		assertTrue(s.c.serverBlock(ANVIL).isAir());
	}

	/** 伺服器不接受取產物、更正慢 8 tick 才到：不回報修好，伺服器的鐵錠與磨損的劍都還在。 */
	@Test
	void aSlowTakeTheServerBouncesIsNotReportedDone() {
		Shop s = new Shop();
		s.c.give(0, worn(Items.IRON_SWORD, 200));
		s.c.give(1, Items.IRON_INGOT, 4);
		s.c.player.experienceLevel = 5;
		s.c.eachTick(() -> {
			s.c.bounceClicks = s.c.sent.size() >= 5;
			s.c.serverDelay = s.c.sent.size() >= 5 ? SLOW_TAKE_TICKS : 3;
		});

		Event ended = s.run(new AnvilTask(s.h.kit, AnvilTask.Mode.APPLY, ANVIL, Items.IRON_SWORD, null, Items.IRON_INGOT, null, "Edge", null));

		assertEquals("task_failed", ended.type(), ended.text());
		assertEquals(4, s.c.serverCount(Items.IRON_INGOT));
		assertEquals(1, s.c.serverCount(Items.IRON_SWORD));
	}

	private static final class Shop {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);

		Shop() {
			c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
			c.anvil(ANVIL);
			c.grindstone(GRINDSTONE);
			c.ticksPerBlock = 5;
		}

		Event run(blockagent.game.tasks.Task task) {
			assertTrue(h.start(task).isOk());
			for (int i = 0; i < 300 && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
			// 結案時最後幾下點擊還在路上：等伺服器收到
			for (int i = 0; i < c.serverDelay; i++) h.tick();
			return h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		}
	}
}
