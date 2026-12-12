package blockagent.game.tasks.gather;

import blockagent.core.Event;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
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
 * 真正的 {@link FarmTask} 不進遊戲從開工跑到結案：一格搆得到的田，旁邊有水。
 * 世界、玩家與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 */
class FarmTaskFlowTest {
	private static final BlockPos CELL = new BlockPos(2, 63, 0);
	private static final BlockPos CROP = CELL.above();

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** 一片泥土，田的旁邊有一格水，玩家站在搆得到田的地方，快捷列有鐵鋤與 4 顆小麥種子。 */
	private static final class Field {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		FarmTask task;

		Field() {
			c.floor(-3, -3, 6, 3, 63, Blocks.DIRT);
			c.block(new BlockPos(3, 63, 0), Blocks.WATER);
			c.give(0, Items.IRON_HOE, 1);
			c.give(1, Items.WHEAT_SEEDS, 4);
		}

		/** 田已經是自己的耕地(重種)。 */
		Field ownFarmland() {
			c.block(CELL, Blocks.FARMLAND);
			h.kit.tracker.markOwned(CELL, Blocks.FARMLAND.defaultBlockState());
			return this;
		}

		/** 照工具的做法：整地檢查、灌溉規劃、找圍欄，再開始任務。 */
		void start() {
			var survey = FarmTask.survey(h.kit, c.level, CELL, CELL);
			var irrigation = FarmTask.irrigation(h.kit, c.mc, survey);
			var fences = FarmTask.fences(c.level, survey, c.player.blockPosition());
			task = new FarmTask(h.kit, c.level, survey, irrigation, Items.WHEAT_SEEDS, fences);
			assertTrue(h.start(task).isOk());
		}

		/** 跑到任務結案(最多 {@code limit} 個 tick)，回傳結案事件。 */
		Event finish(int limit) {
			for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), "任務應在 " + limit + " tick 內結案：" + task.progress() + " sent=" + c.sent);
			List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
			assertEquals(1, ended.size(), "結案只回報一次");
			return ended.get(0);
		}
	}

	private static final String HOE = " use iron_hoe on 2, 63, 0 up";
	private static final String SEEDS = " use wheat_seeds on 2, 63, 0 up";

	@Test
	void tillsWaitsForTheServerThenSowsAndWaitsAgain() {
		Field f = new Field();
		f.start();

		f.h.ticks(5);
		assertEquals(List.of("t1" + HOE, "t4" + SEEDS), f.c.sent, "鋤地後要等伺服器回送(3 tick)才播種");
		assertTrue(f.h.runner.hasActiveTask());
		assertEquals("planted=0/1", f.task.progress(), "播種還沒被伺服器確認，不算種下");
		assertTrue(f.c.clientBlock(CROP).is(Blocks.WHEAT), "客戶端已經預測出作物");
		assertTrue(f.c.serverBlock(CROP).isAir());

		Event done = f.finish(40);

		assertEquals("task_done", done.type());
		assertTrue(done.text().startsWith("task=till_and_plant planted=1/1 "), done.text());
		assertEquals(2, f.c.sent.size(), f.c.sent.toString());
		assertTrue(f.c.serverBlock(CELL).is(Blocks.FARMLAND));
		assertTrue(f.c.serverBlock(CROP).is(Blocks.WHEAT));
		assertEquals(3, f.c.count(Items.WHEAT_SEEDS));
		assertTrue(f.h.kit.guard.isOwned(f.c.level, CROP), "自己種的作物記在帳本上");
	}

	@Test
	void doesNotSowOnTheClientPredictionBeforeTheServerAnswersTheTilling() {
		Field f = new Field();
		f.c.serverDelay = 10;
		f.start();

		f.h.ticks(9);

		assertTrue(f.c.clientBlock(CELL).is(Blocks.FARMLAND), "客戶端已經預測出耕地");
		assertEquals(List.of("t1" + HOE), f.c.sent, "伺服器還沒回送鋤地的結果，不搶先播種");

		Event done = f.finish(40);
		assertTrue(done.text().startsWith("task=till_and_plant planted=1/1 "), done.text());
		assertEquals(List.of("t1" + HOE, "t11" + SEEDS), f.c.sent);
	}

	@Test
	void ownFarmlandIsSownWithoutTilling() {
		Field f = new Field().ownFarmland();
		f.start();

		Event done = f.finish(40);

		assertEquals("task_done", done.type());
		assertTrue(done.text().startsWith("task=till_and_plant planted=1/1 "), done.text());
		assertEquals(List.of("t1" + SEEDS), f.c.sent);
		assertTrue(f.c.serverBlock(CROP).is(Blocks.WHEAT));
		assertTrue(f.h.kit.guard.isOwned(f.c.level, CROP));
	}

	@Test
	void tillingTheServerNeverAnswersIsSkippedOnlyAfterTheConfirmationWindow() {
		Field f = new Field();
		f.c.ignore(CELL);
		f.start();

		f.h.ticks(95);
		assertTrue(f.h.runner.hasActiveTask(), "確認的期限(100 tick)還沒過，繼續等");

		Event done = f.finish(60);

		assertEquals("task_done", done.type());
		assertTrue(done.text().contains("planted=0/1"), done.text());
		assertTrue(done.text().contains("untillable=2,63,0"), done.text());
		assertEquals(List.of("t1" + HOE), f.c.sent, "沒等到回應不重送、也不播種");
	}

	/**
	 * 伺服器拒絕鋤地、兩格的回送與 ack 在同一個 tick 到：鋤地的等待只看上方那格的回送有沒有到，
	 * 地面被改回泥土要到播種前才發現，於是補鋤一次、試著播種，最後以播不下去回報。
	 */
	@Test
	void tillingTheServerRefusesIsTriedOnceMoreThenTheCellIsSkipped() {
		Field f = new Field();
		f.c.refuse(CELL);
		f.start();

		Event done = f.finish(200);

		assertEquals("task_done", done.type());
		assertTrue(done.text().contains("planted=0/1"), done.text());
		assertTrue(done.text().contains("not_planted=2,63,0"), done.text());
		assertEquals(List.of("t1" + HOE, "t4" + HOE, "t7" + SEEDS), f.c.sent);
		assertTrue(f.c.clientBlock(CELL).is(Blocks.DIRT), "ack 把客戶端的預測結算回泥土");
		assertTrue(f.c.serverBlock(CROP).isAir());
	}

	@Test
	void sowingTheServerRefusesIsReportedAsNotPlanted() {
		Field f = new Field().ownFarmland();
		f.c.refuse(CELL);
		f.start();

		f.h.ticks(2);
		assertEquals(List.of("t1" + SEEDS), f.c.sent, "確實送出了播種");
		assertTrue(f.c.clientBlock(CROP).is(Blocks.WHEAT), "客戶端預測出作物");
		assertEquals(3, f.c.count(Items.WHEAT_SEEDS), "客戶端預測消耗了一顆種子");
		assertTrue(f.h.runner.hasActiveTask(), "等伺服器確認");

		Event done = f.finish(200);

		assertEquals("task_done", done.type());
		assertTrue(done.text().contains("planted=0/1"), done.text());
		assertTrue(done.text().contains("not_planted=2,63,0"), done.text());
		assertEquals(1, f.c.sent.size(), "被拒後不重送：" + f.c.sent);
		assertTrue(f.c.clientBlock(CROP).isAir(), "ack 把預測的作物結算掉");
		assertTrue(f.c.serverBlock(CROP).isAir());
	}

	@Test
	void sowingTheServerNeverAnswersIsReportedAsNotPlanted() {
		Field f = new Field().ownFarmland();
		f.c.ignore(CELL);
		f.start();

		f.h.ticks(10);
		assertTrue(f.h.runner.hasActiveTask(), "還在等確認");
		assertEquals("planted=0/1", f.task.progress(), "只有客戶端的預測，不算種下");

		Event done = f.finish(200);

		assertTrue(done.text().contains("planted=0/1"), done.text());
		assertTrue(done.text().contains("not_planted=2,63,0"), done.text());
		assertEquals(List.of("t1" + SEEDS), f.c.sent);
	}

	@Test
	void withoutSeedsTheTaskFailsAsMissingMaterials() {
		Field f = new Field();
		f.c.give(1, Items.WHEAT_SEEDS, 0);
		f.start();

		Event failed = f.finish(40);

		assertEquals("task_failed", failed.type());
		assertTrue(failed.text().contains("code=MISSING_MATERIALS"), failed.text());
		assertTrue(failed.text().contains("ran out of wheat_seeds"), failed.text());
		assertEquals(List.of("t1" + HOE), f.c.sent);
	}

	@Test
	void withoutAHoeTheTaskFailsAsMissingTool() {
		Field f = new Field();
		f.c.give(0, Items.IRON_HOE, 0);
		f.start();

		Event failed = f.finish(40);

		assertEquals("task_failed", failed.type());
		assertTrue(failed.text().contains("code=MISSING_TOOL"), failed.text());
		assertTrue(f.c.sent.isEmpty());
	}

	@Test
	void takenOverWhileWaitingForTheTillingResumesWithoutTillingTwice() {
		Field f = new Field();
		f.start();
		f.h.ticks(2);

		f.h.reflexBegins(blockagent.core.body.Channel.ALL);
		f.h.ticks(20);
		assertTrue(f.h.runner.hasActiveTask());
		assertFalse(f.h.runner.hasRunningTask(), "被接管的期間任務停著");
		assertEquals(List.of("t1" + HOE), f.c.sent, "被接管的期間不出手");
		assertTrue(f.c.serverBlock(CELL).is(Blocks.FARMLAND), "鋤地的結果在這期間已經確認");

		f.h.reflexEnds();
		Event done = f.finish(40);

		assertEquals("task_done", done.type());
		assertTrue(done.text().startsWith("task=till_and_plant planted=1/1 "), done.text());
		assertEquals(List.of("t1" + HOE, "t23" + SEEDS), f.c.sent, "交還後不重鋤，只播種");
	}

	@Test
	void cancelWhileWaitingConcludesOnce() {
		Field f = new Field();
		f.start();
		f.h.ticks(2);

		f.h.runner.cancel("stopped by the user");
		Event ended = f.finish(1);

		assertEquals("task_cancelled", ended.type());
		f.h.ticks(20);
		assertTrue(f.h.drain().stream().noneMatch(e -> e.type().startsWith("task_")));
		assertEquals(List.of("t1" + HOE), f.c.sent, "取消後不再出手");
	}

	/** 播種送出後、伺服器回報前被接管一個 tick。 */
	private static Field sownThenTakenOverBriefly(Field f) {
		f.start();
		f.h.ticks(1);
		f.h.reflexBegins(blockagent.core.body.Channel.ALL);
		f.h.ticks(1);
		f.h.reflexEnds();
		return f;
	}

	@Test
	void ownUnconfirmedCropAfterHandbackIsNotCountedWhenTheServerRefuses() {
		Field f = sownThenTakenOverBriefly(new Field().ownFarmland());
		f.c.refuse(CELL);

		assertTrue(f.c.clientBlock(CROP).is(Blocks.WHEAT), "交還時客戶端看到的是自己還沒確認的預測");
		Event done = f.finish(200);

		assertTrue(done.text().contains("planted=0/1"), done.text());
		assertTrue(done.text().contains("not_planted=2,63,0"), done.text());
		assertEquals(List.of("t1" + SEEDS), f.c.sent, "接回先前那一下等結果，不再點一次");
	}

	@Test
	void ownUnconfirmedCropAfterHandbackIsNotCountedWhenTheServerNeverAnswers() {
		Field f = sownThenTakenOverBriefly(new Field().ownFarmland());
		f.c.ignore(CELL);

		f.h.ticks(10);
		assertTrue(f.h.runner.hasActiveTask(), "還在等伺服器回報");
		Event done = f.finish(300);

		assertTrue(done.text().contains("planted=0/1"), done.text());
		assertEquals(List.of("t1" + SEEDS), f.c.sent);
	}

	@Test
	void ownUnconfirmedCropAfterHandbackIsCountedOnceTheServerConfirms() {
		Field f = sownThenTakenOverBriefly(new Field().ownFarmland());

		assertEquals("planted=0/1", f.task.progress(), "確認前不算");
		Event done = f.finish(200);

		assertTrue(done.text().startsWith("task=till_and_plant planted=1/1 "), done.text());
		assertEquals(List.of("t1" + SEEDS), f.c.sent);
		assertTrue(f.h.kit.guard.isOwned(f.c.level, CROP));
	}

	@Test
	void sowingRefusedWhileTakenOverIsTriedAgainAfterHandback() {
		Field f = new Field().ownFarmland();
		f.c.refuse(CELL);
		f.start();
		f.h.ticks(1);
		f.h.reflexBegins(blockagent.core.body.Channel.ALL);
		f.h.ticks(20);
		assertTrue(f.c.clientBlock(CROP).isAir(), "被接管的期間伺服器已經拒絕");
		f.h.reflexEnds();

		Event done = f.finish(200);

		assertTrue(done.text().contains("planted=0/1"), done.text());
		assertEquals(List.of("t1" + SEEDS, "t22" + SEEDS), f.c.sent);
	}

	/** 現有行為：格子上已經有要種的作物就算這一格完成，不分是誰種的；作物不記成自己的。 */
	@Test
	void cropSomeoneElsePlantedWhileTakenOverCountsAsDoneButIsNotOwned() {
		Field f = new Field().ownFarmland();
		f.h.reflexBegins(blockagent.core.body.Channel.ALL);
		f.start();
		f.h.ticks(3);
		f.c.serverSets(CROP, Blocks.WHEAT.defaultBlockState());
		f.h.ticks(3);
		f.h.reflexEnds();

		Event done = f.finish(200);

		assertTrue(done.text().startsWith("task=till_and_plant planted=1/1 "), done.text());
		assertTrue(f.c.sent.isEmpty());
		assertEquals(4, f.c.count(Items.WHEAT_SEEDS));
		assertFalse(f.h.kit.guard.isOwned(f.c.level, CROP));
	}

	@Test
	void ownCropTheServerNeverAnsweredIsNotCountedAfterALongTakeover() {
		Field f = new Field().ownFarmland();
		f.c.ignore(CELL);
		f.start();
		f.h.ticks(1);
		f.h.reflexBegins(blockagent.core.body.Channel.ALL);
		f.h.ticks(150);
		assertTrue(f.c.clientBlock(CROP).is(Blocks.WHEAT), "伺服器沒回應，客戶端的預測一直留著");
		f.h.reflexEnds();

		Event done = f.finish(200);

		assertTrue(done.text().contains("planted=0/1"), done.text());
		assertTrue(done.text().contains("not_planted=2,63,0"), done.text());
		assertEquals(List.of("t1" + SEEDS), f.c.sent);
	}

	/** 3×3 的乾泥土田(2..4, -1..1)，保濕範圍外西邊有一格水源，玩家身上只有一個空桶。 */
	private static final class DryField {
		static final BlockPos MIN = new BlockPos(2, 63, -1), MAX = new BlockPos(4, 63, 1), SOURCE = new BlockPos(-8, 63, 0), WELL = new BlockPos(3, 63, 0);
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		FarmTask task;

		DryField() {
			c.floor(-14, -6, 10, 6, 62, Blocks.DIRT);
			c.floor(-14, -6, 10, 6, 63, Blocks.DIRT);
			c.block(SOURCE, Blocks.WATER);
			c.give(0, Items.IRON_HOE, 1);
			c.give(1, Items.WHEAT_SEEDS, 9);
			c.give(2, Items.BUCKET, 1);
			c.ticksPerBlock = 5;
		}

		void start() {
			var survey = FarmTask.survey(h.kit, c.level, MIN, MAX);
			var irrigation = FarmTask.irrigation(h.kit, c.mc, survey);
			var fences = FarmTask.fences(c.level, survey, c.player.blockPosition());
			task = new FarmTask(h.kit, c.level, survey, irrigation, Items.WHEAT_SEEDS, fences);
			assertTrue(h.start(task).isOk());
		}

		Event finish(int limit) {
			for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), "任務應在 " + limit + " tick 內結案：" + task.progress() + " sent=" + c.sent);
			return h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		}
	}

	@Test
	void fetchesWaterDigsAWellPoursItAndPlantsTheRest() {
		DryField f = new DryField();
		f.start();
		f.h.ticks(96);
		// 倒水那一下(t94)客戶端已經預測出水，伺服器還沒處理到，不算放好
		assertTrue(f.c.clientBlock(DryField.WELL).is(Blocks.WATER));
		assertTrue(f.task.progress().contains("water=0/1"), f.task.progress());
		f.h.ticks(1);
		assertTrue(f.task.progress().contains("water=1/1"), f.task.progress());

		Event done = f.finish(400);

		assertTrue(done.text().startsWith("task=till_and_plant planted=8/8 water=1/1 water_placed=1 "), done.text());
		// 走到西邊的水源裝一桶，回來在田中央挖洞倒水，再鋤地播種其餘八格
		assertEquals(List.of("t35 use_item bucket MAIN_HAND", "t78 start_break 3, 63, 0", "t93 stop_break 3, 63, 0", "t94 use_item water_bucket MAIN_HAND"),
			f.c.sent.subList(0, 4));
		assertTrue(f.c.serverBlock(DryField.WELL).is(Blocks.WATER));
		assertTrue(f.c.serverBlock(DryField.SOURCE).isAir(), "裝水把水源撈走了");
		assertEquals(1, f.c.count(Items.BUCKET));
		assertEquals(0, f.c.count(Items.WATER_BUCKET));
	}

	@Test
	void aPourTheServerRefusesIsNotCountedAsWaterPlaced() {
		DryField f = new DryField();
		// 伺服器不准用桶子(挖洞照常)：裝水與倒水都只是客戶端的預測
		f.c.refuseBuckets = true;
		f.start();

		Event done = f.finish(1500);

		// 客戶端預測出的水被伺服器改回空氣：不算放好，那一格的田記成缺水
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=till_and_plant planted=8/8 water=0/1 water_missed=1 dry=8 "), done.text());
		assertFalse(done.text().contains("water_placed"), done.text());
		// 挖出來的土掉在洞底撿不到，身上沒有土可以填，洞留著並回報
		assertTrue(done.text().contains(" water_hole=3,63,0 "), done.text());
		assertTrue(f.c.serverBlock(DryField.WELL).isAir());
		assertTrue(f.c.serverBlock(DryField.SOURCE).is(Blocks.WATER), "伺服器上的水源沒被撈走");
	}

	@Test
	void aPourTheServerRefusesIsFilledBackWithSpareDirtAndPlanted() {
		DryField f = new DryField();
		f.c.refuseBuckets = true;
		f.c.give(3, Items.DIRT, 1);
		f.start();

		Event done = f.finish(2000);

		// 身上帶著土：把水洞填回去、鋤好、種下，那一格也算進田裡(同遊戲情境 till_restores_well_after_rejected_water)
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=till_and_plant planted=9/9 water=0/1 water_missed=1 dry=9 "), done.text());
		assertFalse(done.text().contains("water_hole"), done.text());
		assertTrue(f.c.serverBlock(DryField.WELL).is(Blocks.FARMLAND));
		assertTrue(f.c.serverBlock(DryField.WELL.above()).is(Blocks.WHEAT));
		assertEquals(0, f.c.count(Items.DIRT));
	}
}
