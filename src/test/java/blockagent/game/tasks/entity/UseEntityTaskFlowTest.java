package blockagent.game.tasks.entity;

import blockagent.core.Event;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link UseEntityTask} 不進遊戲從開工跑到結案：草地上一隻羊，玩家拿著剪刀站在幾格外。
 * 世界、玩家、羊、掉落物與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 * <p>
 * 這裡驗走近後只按一下、被接管後不重按只接著撿、羊在途中不見、缺剪刀、要空手卻騰不出空格、已剪過的不按、客戶端算出沒作用時回報且不重按、
 * 羊毛撿不到時回報 {@code drops_left}。羊毛落在測試指定的格子(噴到羊另一側與側邊也撿得回來)，
 * 不彈不滾，伺服器的反應由測試給；玩家不會被羊擋住。原版的剪毛與噴出的羊毛由遊戲情境 {@code shear_collects_wool} 守，欄內的動物改請 AI 用 livestock
 * 由 {@code redirect_penned_to_livestock} 守。
 */
class UseEntityTaskFlowTest {
	/** 白羊毛；要等原版註冊完才能問，不能放在靜態欄位。 */
	private static Item wool() {
		return Items.WOOL.white();
	}

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static final class Meadow {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		final Sheep sheep;
		UseEntityTask task;

		Meadow() {
			c.floor(-8, -8, 12, 8, 63, Blocks.GRASS_BLOCK);
			c.give(0, Items.SHEARS, 1);
			c.ticksPerBlock = 5;
			sheep = c.spawn(EntityTypes.SHEEP, 6.5, 64, 0.5);
		}

		/** 伺服器照原版剪羊毛：還有毛就剪掉，在羊那一格掉 {@code wool} 塊羊毛。 */
		void shearable(int wool) {
			c.whenUsed(sheep, held -> {
				if (!held.is(Items.SHEARS) || sheep.isSheared()) return;
				sheep.setSheared(true);
				c.dropAt(new ItemStack(wool(), wool), sheep.blockPosition());
			});
		}

		void start() {
			task = new UseEntityTask(h.kit, sheep, Items.SHEARS);
			assertTrue(h.start(task).isOk());
		}

		Event finish(int limit) {
			for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), "任務應在 " + limit + " tick 內結案：" + task.progress() + " sent=" + c.sent);
			List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
			assertEquals(1, ended.size(), "結案只回報一次");
			return ended.get(0);
		}
	}

	@Test
	void walksUpShearsTheSheepAndCollectsTheWool() {
		Meadow m = new Meadow();
		m.shearable(2);
		m.start();

		Event done = m.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=use_on_entity target=sheep id=2 state=collecting inv_change=white_wool:+2 "), done.text());
		assertEquals(List.of("t15 interact sheep with shears"), m.c.sent);
		assertTrue(m.sheep.isSheared());
		assertTrue(m.c.dropsOnGround().isEmpty());
	}

	@Test
	void woolThatFliesPastTheSheepIsCollectedFromEachCell() {
		Meadow m = new Meadow();
		// 原版剪下的羊毛帶著隨機速度噴出去(Sheep.shear → spawnAtLocation 再加隨機速度)：一塊落在羊的另一側、一塊落在側邊
		m.c.whenUsed(m.sheep, held -> {
			if (!held.is(Items.SHEARS) || m.sheep.isSheared()) return;
			m.sheep.setSheared(true);
			m.c.dropAt(new ItemStack(wool(), 1), new BlockPos(8, 64, 0));
			m.c.dropAt(new ItemStack(wool(), 1), new BlockPos(6, 64, 2));
		});
		m.start();

		Event done = m.finish(300);

		// 兩塊都在撿拾範圍外：照最近的一塊一塊走過去撿(玩家穿過羊是替身的走法，原版要繞過推不動的羊)
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=use_on_entity target=sheep id=2 state=collecting inv_change=white_wool:+2 "), done.text());
		assertEquals(List.of("t15 interact sheep with shears"), m.c.sent);
		assertTrue(m.c.dropsOnGround().isEmpty());
	}

	@Test
	void aReflexRightAfterTheClickDoesNotMakeItClickAgain() {
		Meadow m = new Meadow();
		m.shearable(2);
		m.start();
		m.h.ticks(28);
		assertEquals(1, m.c.sent.size(), "已經按下去：" + m.c.sent);

		m.h.reflexBegins(blockagent.core.body.Channel.ALL);
		m.h.ticks(40);
		m.h.reflexEnds();
		Event done = m.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" inv_change=white_wool:+2 "), done.text());
		assertEquals(1, m.c.sent.size(), "恢復後只接著撿：" + m.c.sent);
	}

	@Test
	void aSheepThatDisappearsOnTheWayIsReportedAsGone() {
		Meadow m = new Meadow();
		m.shearable(2);
		m.start();
		m.h.ticks(10);
		m.c.remove(m.sheep);

		Event failed = m.finish(20);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=use_on_entity code=NOT_FOUND target=sheep id=2 "), failed.text());
		assertTrue(m.c.sent.isEmpty());
	}

	@Test
	void withoutShearsItSaysWhatIsMissing() {
		Meadow m = new Meadow();
		m.c.give(0, Items.AIR, 0);
		m.shearable(2);
		m.start();

		Event failed = m.finish(100);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=use_on_entity code=MISSING_MATERIALS target=sheep id=2 "), failed.text());
		assertTrue(m.c.sent.isEmpty());
	}

	@Test
	void aSheepAlreadyShearedIsReportedAsNoEffectWithoutClicking() {
		Meadow m = new Meadow();
		m.sheep.setSheared(true);
		m.shearable(2);
		m.start();

		Event failed = m.finish(100);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=use_on_entity code=INVALID_ARGUMENT target=sheep id=2 "), failed.text());
		assertTrue(failed.text().contains("had no effect (already sheared, or a baby)"), failed.text());
		assertTrue(m.c.sent.isEmpty(), "不必按下去：" + m.c.sent);
	}

	/** 拿羊不吃的胡蘿蔔點羊：客戶端照原版算出這一下沒作用，回報沒有效果，只按一下不重按。 */
	@Test
	void aClickTheClientRejectsIsReportedAsNoEffectAndNotRepeated() {
		Meadow m = new Meadow();
		m.c.give(0, Items.CARROT, 1);
		m.task = new UseEntityTask(m.h.kit, m.sheep, Items.CARROT);
		assertTrue(m.h.start(m.task).isOk());

		Event failed = m.finish(100);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=use_on_entity code=INVALID_ARGUMENT target=sheep id=2 "), failed.text());
		assertTrue(failed.text().contains("| using carrot on sheep id=2 had no effect (already sheared, wrong food, cooldown, or a baby)"), failed.text());
		assertEquals(List.of("t15 interact sheep with carrot"), m.c.sent);
		assertEquals(1, m.c.count(Items.CARROT));
	}
	/** 要空手對羊按右鍵，但背包每一格都有東西、騰不出空手：回報背包沒空格，不走過去按。 */
	@Test
	void anEmptyHandWithNoFreeSlotIsReportedWithoutClicking() {
		Meadow s = new Meadow();
		for (int slot = 0; slot < net.minecraft.world.entity.player.Inventory.INVENTORY_SIZE; slot++) s.c.give(slot, Items.COBBLESTONE, 64);
		s.task = new UseEntityTask(s.h.kit, s.sheep, null);
		assertTrue(s.h.start(s.task).isOk());

		Event failed = s.finish(100);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("code=INVALID_ARGUMENT"), failed.text());
		assertTrue(failed.text().contains("| need an empty hand but the inventory has no free slot"), failed.text());
		assertTrue(s.c.sent.stream().noneMatch(x -> x.contains("interact")), s.c.sent.toString());
	}

	/**
	 * 剪下的羊毛一直撿不到(玩家走近就被撥到另一邊)：撿東西連續 {@code COLLECT_TICKS} 沒有進展就結案，
	 * 回報剪過了但有東西沒撿到，附上 {@code drops_left} 的位置與提示。
	 */
	@Test
	void woolThatCannotBePickedUpIsReportedAsDropsLeft() {
		Meadow s = new Meadow();
		s.shearable(2);
		s.c.eachTick(() -> {
			for (ItemEntity drop : s.c.level.getEntitiesOfClass(ItemEntity.class, new net.minecraft.world.phys.AABB(-8, 60, -8, 12, 70, 8))) {
				if (Math.abs(drop.getX() - s.c.player.getX()) < 2.5) s.c.move(drop, s.c.player.getX() < 6.5 ? 10.5 : 2.5, 64, 0.5);
			}
		});
		s.start();

		Event failed = s.finish(400);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("code=PATH_BLOCKED"), failed.text());
		assertTrue(failed.text().contains("| used shears on "), failed.text());
		assertTrue(failed.text().contains(" but some drops could not be picked up; drops_left="), failed.text());
		assertTrue(failed.text().contains("walk to drops_left"), failed.text());
		assertTrue(s.sheep.isSheared());
		assertEquals(0, s.c.count(wool()));
		assertEquals(1, s.c.dropsOnGround().size());
	}

	/**
	 * 拿拴繩對羊按右鍵，伺服器不理(領地插件)：羊沒被牽上，拴繩還在手上。任務以客戶端接受這一下就算成功，現在以 {@code task_done} 結案，
	 * 是 docs/KNOWN_ISSUES.md R159(剪刀的同一件事是 R136)，這裡不驗回報。
	 */
	@Test
	void aLeadTheServerIgnoresLeavesTheSheepFree() {
		Meadow m = new Meadow();
		m.c.give(1, Items.LEAD, 1);
		m.c.refuseUses(m.sheep);
		m.task = new UseEntityTask(m.h.kit, m.sheep, Items.LEAD);
		assertTrue(m.h.start(m.task).isOk());

		m.finish(300);

		assertEquals(1, m.c.sent.size(), m.c.sent.toString());
		assertFalse(m.sheep.isLeashed());
		assertEquals(1, m.c.count(Items.LEAD));
	}
}
