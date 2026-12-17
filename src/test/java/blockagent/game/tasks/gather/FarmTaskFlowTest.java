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
 * 真正的 {@link FarmTask} 不進遊戲從開工跑到結案。世界、玩家與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 * <p>
 * 這裡驗決策與時序：鋤地與播種等哪一份回送、伺服器拒絕或不回應(鋤地、播種、裝水、倒水)、連續鋤不了就結案、
 * 被接管後交還時接回先前那一下、別人的作物、取消與逾時不收拾並回報開著的洞、材料用完、水洞放不成時填回或改種、
 * 開工前的整地檢查與背包滿時不裝水。
 * <p>
 * 遊戲情境(驗收題庫 {@code @farm})守這裡驗不到的：原版的水流與耕地保濕、伺服器真的拒絕、真的水桶、兩格高的草、
 * 柵欄門、被傳送走後用真的導航走回來。案例裡的 tick 與走法是替身的(直線走、不看腳下)，不代表遊戲裡的時間。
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
			start(CELL, CELL);
		}

		void start(BlockPos from, BlockPos to) {
			var survey = FarmTask.survey(h.kit, c.level, from, to);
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

	/** ack 比兩格的回送晚到：上方那格已經回送，地面仍是沒結算的預測，等到 ack 才播種。 */
	@Test
	void tillingWaitsForTheAckBeforeSowing() {
		Field f = new Field();
		f.c.ackDelay = 4;
		f.start();

		f.h.ticks(7);
		assertEquals(List.of("t1" + HOE), f.c.sent, "回送(t4)到了、ack(t8)還沒到，不播種");

		Event done = f.finish(40);
		assertTrue(done.text().startsWith("task=till_and_plant planted=1/1 "), done.text());
		assertEquals(List.of("t1" + HOE, "t8" + SEEDS), f.c.sent);
	}

	/** 伺服器拒絕鋤地：等 ack 把客戶端預測的耕地結算回泥土，重鋤一次仍被拒絕，這一格以鋤不了略過、不播種(ack 和回送同時到或晚到都一樣)。 */
	@Test
	void tillingTheServerRefusesIsSkippedAsUntillable() {
		for (int ackDelay : new int[]{0, 4}) {
			Field f = new Field();
			f.c.ackDelay = ackDelay;
			f.c.refuse(CELL);
			f.start();

			Event done = f.finish(200);

			assertEquals("task_done", done.type());
			assertTrue(done.text().contains("planted=0/1"), done.text());
			assertTrue(done.text().contains("untillable=2,63,0"), done.text());
			assertFalse(done.text().contains("not_planted"), done.text());
			assertEquals(List.of(HOE, HOE), f.c.sent.stream().map(op -> op.substring(op.indexOf(' '))).toList(), "ackDelay=" + ackDelay + " " + f.c.sent);
			assertTrue(f.c.clientBlock(CELL).is(Blocks.DIRT), "ack 把客戶端的預測結算回泥土");
			assertEquals(4, f.c.count(Items.WHEAT_SEEDS));
			FakeClient.release();
		}
	}

	/** 鋤好、伺服器確認之後耕地乾掉退回泥土(原版沒水的耕地會自己退回)：播種被拒絕後補鋤一次再播，照常算種下。 */
	@Test
	void farmlandThatDriesBackToDirtBeforeSowingIsTilledOnceMore() {
		Field f = new Field();
		f.start();
		f.h.ticks(4);
		assertEquals(List.of("t1" + HOE, "t4" + SEEDS), f.c.sent);
		f.c.serverSets(CELL, Blocks.DIRT.defaultBlockState());

		Event done = f.finish(200);

		assertEquals("task_done", done.type());
		assertTrue(done.text().startsWith("task=till_and_plant planted=1/1 "), done.text());
		assertEquals(4, f.c.sent.size(), f.c.sent.toString());
		assertEquals(List.of(HOE, SEEDS), f.c.sent.subList(2, 4).stream().map(s -> s.substring(s.indexOf(' '))).toList(),
			"播種被拒絕後補鋤一次、再播一次");
		assertTrue(f.c.serverBlock(CELL).is(Blocks.FARMLAND));
		assertTrue(f.c.serverBlock(CROP).is(Blocks.WHEAT));
	}

	/** 一排六格(0..5, 63, -1)，鋤頭搆得到的要走過去。 */
	private static final BlockPos ROW_FROM = new BlockPos(0, 63, -1), ROW_TO = new BlockPos(5, 63, -1);

	private static String hoeOn(int x) {
		return " use iron_hoe on " + x + ", 63, -1 up";
	}

	/** 整排都被伺服器拒絕鋤地(每格重鋤一次仍是泥土)：連續到門檻就當成這裡不准鋤地結案，不再走去鋤其餘的格子。 */
	@Test
	void tillingRefusedOnSeveralCellsInARowEndsTheTask() {
		Field f = new Field();
		f.c.ticksPerBlock = 5;
		for (int x = ROW_FROM.getX(); x <= ROW_TO.getX(); x++) f.c.refuse(new BlockPos(x, 63, -1));
		f.start(ROW_FROM, ROW_TO);

		Event failed = f.finish(400);

		assertEquals("task_failed", failed.type());
		assertTrue(failed.text().contains("code=INVALID_ARGUMENT"), failed.text());
		assertTrue(failed.text().contains("planted=0/6"), failed.text());
		assertTrue(failed.text().contains("untillable=0,63,-1;1,63,-1;2,63,-1"), failed.text());
		assertTrue(failed.text().contains(FarmTask.UNTILLABLE_IN_ROW + " cells in a row"), failed.text());
		assertTrue(failed.text().contains("hint=tilling is likely not allowed here"), failed.text());
		List<String> hoes = f.c.sent.stream().filter(s -> s.contains("iron_hoe")).toList();
		assertEquals(2 * FarmTask.UNTILLABLE_IN_ROW, hoes.size(), "每格重鋤一次，只鋤到門檻那一格：" + f.c.sent);
		assertEquals(f.c.sent.size(), hoes.size(), "沒有播種：" + f.c.sent);
	}

	/** 中間有一格鋤成就重新計數：拒絕、拒絕、成、拒絕、拒絕、成，做完整排。 */
	@Test
	void aSuccessfulTillingInBetweenRestartsTheRefusalCount() {
		Field f = new Field();
		f.c.ticksPerBlock = 5;
		for (int x : new int[]{0, 1, 3, 4}) f.c.refuse(new BlockPos(x, 63, -1));
		f.start(ROW_FROM, ROW_TO);

		Event done = f.finish(800);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=till_and_plant planted=2/6 "), done.text());
		assertTrue(done.text().contains("untillable=0,63,-1;1,63,-1;3,63,-1;4,63,-1"), done.text());
		for (int x = ROW_FROM.getX(); x <= ROW_TO.getX(); x++) {
			int at = x;
			assertTrue(f.c.sent.stream().anyMatch(s -> s.endsWith(hoeOn(at))), "每一格都鋤過：" + f.c.sent);
		}
	}

	/** 本來就是自己耕地的格子種下了也算這裡准動：拒絕、已是耕地種成、拒絕、拒絕、其餘正常，做完整排。 */
	@Test
	void sowingAnExistingFarmlandCellAlsoRestartsTheRefusalCount() {
		Field f = new Field();
		f.c.ticksPerBlock = 5;
		BlockPos farmland = new BlockPos(1, 63, -1);
		f.c.block(farmland, Blocks.FARMLAND);
		f.h.kit.tracker.markOwned(farmland, Blocks.FARMLAND.defaultBlockState());
		for (int x : new int[]{0, 2, 3}) f.c.refuse(new BlockPos(x, 63, -1));
		f.start(ROW_FROM, ROW_TO);

		Event done = f.finish(800);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=till_and_plant planted=3/6 "), done.text());
		assertTrue(done.text().contains("untillable=0,63,-1;2,63,-1;3,63,-1"), done.text());
		assertFalse(f.c.sent.stream().anyMatch(s -> s.endsWith(hoeOn(1))), "已是耕地的格子不鋤：" + f.c.sent);
		for (int x : new int[]{4, 5}) assertTrue(f.c.sent.stream().anyMatch(s -> s.endsWith(hoeOn(x))), "其餘格子照常鋤：" + f.c.sent);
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
		assertEquals(List.of(SEEDS, SEEDS), f.c.sent.stream().map(op -> op.substring(op.indexOf(' '))).toList(), "被拒後那格仍是空耕地，再播一次：" + f.c.sent);
		assertTrue(f.c.clientBlock(CROP).isAir(), "ack 把預測的作物結算掉");
		assertTrue(f.c.serverBlock(CROP).isAir());
	}

	/** 鋤地被接受、播種被伺服器拒絕(只擋播種的插件)：地面是耕地不補鋤，再播一次仍被拒絕，以 not_planted 略過。 */
	@Test
	void tilledButSowingRefusedIsReportedAsNotPlanted() {
		Field f = new Field();
		f.c.refuseUsing(s -> s.is(Items.WHEAT_SEEDS));
		f.start();

		Event done = f.finish(200);

		assertEquals("task_done", done.type());
		assertTrue(done.text().contains("planted=0/1"), done.text());
		assertTrue(done.text().contains("not_planted=2,63,0"), done.text());
		assertFalse(done.text().contains("untillable"), done.text());
		assertEquals(List.of(HOE, SEEDS, SEEDS), f.c.sent.stream().map(op -> op.substring(op.indexOf(' '))).toList(), "耕地沒退回泥土，不補鋤、再播一次：" + f.c.sent);
		assertTrue(f.c.serverBlock(CELL).is(Blocks.FARMLAND));
		assertTrue(f.c.serverBlock(CROP).isAir());
	}

	/** 格子上有一叢草：先打掉再鋤地播種，回報 cleared。 */
	@Test
	void grassOnTheCellIsClearedBeforeTilling() {
		Field f = new Field();
		f.c.block(CROP, Blocks.SHORT_GRASS);
		f.start();

		Event done = f.finish(200);

		assertEquals("task_done", done.type());
		assertTrue(done.text().startsWith("task=till_and_plant planted=1/1 cleared=1 "), done.text());
		assertTrue(f.c.sent.getFirst().contains("break 2, 64, 0"), "先打掉草：" + f.c.sent);
		assertTrue(f.c.serverBlock(CELL).is(Blocks.FARMLAND));
		assertTrue(f.c.serverBlock(CROP).is(Blocks.WHEAT));
	}

	/** 格子上是別人放的木板：開工前的整地檢查就以 blocked 略過(由工具在開工時回報)，那一格不碰；其餘照種。 */
	@Test
	void aBlockSomeoneElsePlacedAboveIsReportedBlockedAndLeftAlone() {
		Field f = new Field();
		f.c.block(CROP, Blocks.OAK_PLANKS);
		var survey = FarmTask.survey(f.h.kit, f.c.level, CELL.west(), CELL);
		assertEquals(List.of(new blockagent.core.world.PlantLayout.Cell(2, 63, 0, FarmTask.BLOCKED)), survey.skipped());
		f.start(CELL.west(), CELL);

		Event done = f.finish(200);

		assertEquals("task_done", done.type());
		assertTrue(done.text().startsWith("task=till_and_plant planted=1/1 "), done.text());
		assertTrue(f.c.sent.stream().noneMatch(s -> s.contains("2, 63, 0") || s.contains("2, 64, 0")), "那一格不碰：" + f.c.sent);
		assertTrue(f.c.serverBlock(CROP).is(Blocks.OAK_PLANKS));
		assertTrue(f.c.serverBlock(CELL).is(Blocks.DIRT));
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

	/**
	 * 鋤下去的下一個 tick 反射接手、再下一個 tick 交還，伺服器 8 tick 後拒絕：任務回來時 {@code till} 看到客戶端預測的耕地就不再等，
	 * 在伺服器回答前播種；拒絕到了以後把那片泥土當成乾掉退回，又鋤一次(也被拒絕，伺服器回泥土再重鋤一次)。現在回報 {@code not_planted=2,63,0}
	 * 而不是 {@code untillable}，是 docs/REVIEW.md R154，這裡不驗回報，只驗出手的順序與那一格在伺服器上仍是泥土、上面是空的。
	 */
	@Test
	void aTakeoverBeforeTheServerRefusesTheTillingSowsOnThePrediction() {
		Field f = new Field();
		f.c.serverDelay = 8;
		f.c.refuse(CELL);
		long[] hoed = {-1};
		f.c.eachTick(() -> {
			if (hoed[0] < 0 && !f.c.sent.isEmpty()) hoed[0] = f.h.tick;
			if (hoed[0] >= 0 && f.h.tick == hoed[0] + 1) f.h.reflexBegins(blockagent.core.body.Channel.ALL);
			if (hoed[0] >= 0 && f.h.tick == hoed[0] + 2) f.h.reflexEnds();
		});
		f.start();

		f.finish(400);
		f.h.ticks(f.c.serverDelay);

		assertEquals(List.of(HOE, SEEDS, HOE, HOE), f.c.sent.stream().map(op -> op.substring(op.indexOf(' '))).toList(), f.c.sent.toString());
		assertTrue(f.c.serverBlock(CELL).is(Blocks.DIRT));
		assertTrue(f.c.serverBlock(CROP).isAir());
		assertTrue(f.c.clientBlock(CROP).isAir());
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
		assertEquals(List.of(SEEDS, SEEDS), f.c.sent.stream().map(op -> op.substring(op.indexOf(' '))).toList(), "接回先前那一下等結果、不馬上再點；被拒後仍是空耕地再播一次：" + f.c.sent);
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
		assertEquals(List.of(SEEDS, SEEDS, SEEDS), f.c.sent.stream().map(op -> op.substring(op.indexOf(' '))).toList(), "交還後重播，被拒後仍是空耕地再播一次：" + f.c.sent);
	}

	/** 被接管期間別人在這一格種了同一種作物：不算自己種下，以 others 回報；不出手、作物不記成自己的。 */
	@Test
	void cropSomeoneElsePlantedWhileTakenOverIsReportedAsOthers() {
		Field f = new Field().ownFarmland();
		f.h.reflexBegins(blockagent.core.body.Channel.ALL);
		f.start();
		f.h.ticks(3);
		f.c.serverSets(CROP, Blocks.WHEAT.defaultBlockState());
		f.h.ticks(3);
		f.h.reflexEnds();

		Event done = f.finish(200);

		assertEquals("task_done", done.type());
		assertTrue(done.text().startsWith("task=till_and_plant planted=0/1 "), done.text());
		assertTrue(done.text().contains("others=2,63,0"), done.text());
		assertTrue(f.c.sent.isEmpty());
		assertEquals(4, f.c.count(Items.WHEAT_SEEDS));
		assertFalse(f.h.kit.guard.isOwned(f.c.level, CROP));
	}

	/** 反向：被接管期間伺服器確認了自己先前送出的播種(作物已在帳本名下)，交還後照常算種下、不再出手、不回 others。 */
	@Test
	void ownCropConfirmedWhileTakenOverIsCountedAsPlanted() {
		Field f = new Field().ownFarmland();
		f.start();
		f.h.ticks(1);
		f.h.reflexBegins(blockagent.core.body.Channel.ALL);
		f.h.ticks(20);
		assertTrue(f.h.kit.guard.isOwned(f.c.level, CROP), "被接管期間伺服器已確認，作物記在自己名下");
		f.h.reflexEnds();

		Event done = f.finish(200);

		assertTrue(done.text().startsWith("task=till_and_plant planted=1/1 "), done.text());
		assertFalse(done.text().contains("others"), done.text());
		assertEquals(List.of("t1" + SEEDS), f.c.sent);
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

	/** 開工後水洞底下那格被拿掉(同遊戲情境 till_skips_leaking_well)：洞留不住水就不挖，那一格改成照常種，回報 water_missed。 */
	@Test
	void aWellThatLosesItsFloorIsNotDugAndTheCellIsPlanted() {
		DryField f = new DryField();
		f.c.give(2, Items.WATER_BUCKET, 1);
		f.start();
		f.c.serverSets(DryField.WELL.below(), Blocks.AIR.defaultBlockState());

		Event done = f.finish(600);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=till_and_plant planted=9/9 water=0/1 water_missed=1 "), done.text());
		assertFalse(done.text().contains("water_placed"), done.text());
		assertTrue(f.c.sent.stream().noneMatch(s -> s.contains("break 3, 63, 0") || s.contains("water_bucket")), "不挖洞、不倒水：" + f.c.sent);
		assertTrue(f.c.serverBlock(DryField.WELL.above()).is(Blocks.WHEAT));
		assertEquals(1, f.c.count(Items.WATER_BUCKET));
	}

	/**
	 * 主背包滿了、空桶成疊(同遊戲情境 till_skips_refill_when_inventory_full)：裝好的水桶沒地方放
	 * (原版 ItemUtils.createFilledResult 成疊時要另一格)，開工前就判定缺水，不去裝水，田照常種。
	 */
	@Test
	void aFullInventoryWithStackedBucketsSkipsTheRefill() {
		DryField f = new DryField();
		f.c.give(2, Items.BUCKET, 2);
		for (int i = 3; i < blockagent.game.Inv.MAIN_SIZE; i++) f.c.give(i, Items.COBBLESTONE, 64);
		var survey = FarmTask.survey(f.h.kit, f.c.level, DryField.MIN, DryField.MAX);
		assertEquals(FarmTask.DRY_NO_BUCKET_SPACE, FarmTask.irrigation(f.h.kit, f.c.mc, survey).dryWhy());
		f.start();

		Event done = f.finish(600);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=till_and_plant planted=9/9 dry=9 "), done.text());
		assertTrue(f.c.sent.stream().noneMatch(s -> s.contains("bucket")), "不去裝水：" + f.c.sent);
		assertEquals(2, f.c.count(Items.BUCKET));
		assertTrue(f.c.serverBlock(DryField.SOURCE).is(Blocks.WATER), "水源沒被撈走");
	}

	@Test
	void aPourTheServerRefusesIsNotCountedAsWaterPlaced() {
		DryField f = new DryField();
		// 伺服器准裝水、不准倒水(挖洞照常)：倒出來的水只是客戶端的預測
		f.c.refusePours = true;
		f.start();

		Event done = f.finish(1500);

		// 客戶端預測出的水被伺服器改回空氣：不算放好，那一格的田記成缺水
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=till_and_plant planted=8/8 water=0/1 water_hole=3,63,0 water_missed=1 dry=8 "), done.text());
		assertFalse(done.text().contains("water_placed"), done.text());
		// 挖出來的土掉在洞底撿不到，身上沒有土可以填，洞留著並回報(只列一次)
		assertEquals(1, done.text().split("water_hole=", -1).length - 1, done.text());
		assertTrue(f.c.serverBlock(DryField.WELL).isAir());
		assertTrue(f.c.serverBlock(DryField.SOURCE).isAir(), "水裝起來了");
	}

	/** 連裝水都被伺服器拒絕：客戶端手上那桶水只是預測(原版不重送背包)，拿去倒一樣不成，結果同倒水被拒絕。 */
	@Test
	void aFillTheServerRefusesLeavesOnlyAPredictedBucketAndThePourFailsToo() {
		DryField f = new DryField();
		f.c.refuseBuckets = true;
		f.start();

		Event done = f.finish(1500);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=till_and_plant planted=8/8 water=0/1 water_hole=3,63,0 water_missed=1 dry=8 "), done.text());
		assertFalse(done.text().contains("water_placed"), done.text());
		assertTrue(f.c.serverBlock(DryField.WELL).isAir());
		assertTrue(f.c.serverBlock(DryField.SOURCE).is(Blocks.WATER), "伺服器上的水源沒被撈走");
	}

	/** 倒水送出後、伺服器回報前被反射接管，回報還沒到就交還：客戶端看到的水只是預測，等到伺服器拒絕才算，不記成放好。 */
	@Test
	void aRefusedPourIsNotCountedWhenTakenOverBeforeTheServerAnswers() {
		for (int ackDelay : new int[]{0, 4}) {
			DryField f = new DryField();
			f.c.refusePours = true;
			f.c.ackDelay = ackDelay;
			f.start();
			f.h.ticks(95);
			assertEquals("t94 use_item water_bucket MAIN_HAND", f.c.sent.getLast(), "倒水剛送出");
			f.h.reflexBegins(blockagent.core.body.Channel.ALL);
			f.h.ticks(1);
			f.h.reflexEnds();
			assertTrue(f.c.clientBlock(DryField.WELL).is(Blocks.WATER), "交還時客戶端還看得到預測的水");
			f.h.ticks(1);
			assertTrue(f.task.progress().contains("water=0/1"), "交還後的第一個 tick 不能憑預測記成放好：" + f.task.progress());

			Event done = f.finish(1500);

			assertEquals("task_done", done.type(), done.text());
			assertTrue(done.text().contains(" water=0/1 water_hole=3,63,0 water_missed=1 "), "ackDelay=" + ackDelay + " " + done.text());
			assertFalse(done.text().contains("water_placed"), done.text());
			assertTrue(f.c.serverBlock(DryField.WELL).isAir());
			assertEquals(1, f.c.sent.stream().filter(op -> op.contains("use_item water_bucket")).count(), "不再倒第二次：" + f.c.sent);
			FakeClient.release();
		}
	}

	/** 同樣被接管，伺服器接受了倒水：交還後等到回報才算放好，只算一次、不再倒。 */
	@Test
	void anAcceptedPourIsCountedOnceWhenTakenOverBeforeTheServerAnswers() {
		DryField f = new DryField();
		f.start();
		f.h.ticks(95);
		f.h.reflexBegins(blockagent.core.body.Channel.ALL);
		f.h.ticks(1);
		f.h.reflexEnds();

		Event done = f.finish(400);

		assertTrue(done.text().startsWith("task=till_and_plant planted=8/8 water=1/1 water_placed=1 "), done.text());
		assertEquals(1, f.c.sent.stream().filter(op -> op.contains("use_item water_bucket")).count(), f.c.sent.toString());
		assertTrue(f.c.serverBlock(DryField.WELL).is(Blocks.WATER));
	}

	/** 接管久到伺服器的回報在接管期間就到了：交還後照那個回報算，不必再等。 */
	@Test
	void aPourAnsweredDuringALongTakeoverIsSettledFromThatAnswer() {
		for (boolean refused : new boolean[]{false, true}) {
			DryField f = new DryField();
			f.c.refusePours = refused;
			f.start();
			f.h.ticks(95);
			f.h.reflexBegins(blockagent.core.body.Channel.ALL);
			f.h.ticks(20);
			f.h.reflexEnds();
			f.h.ticks(2);

			assertTrue(f.task.progress().contains(refused ? "water=0/1" : "water=1/1"), "refused=" + refused + " " + f.task.progress());
			Event done = f.finish(1500);
			assertEquals(!refused, done.text().contains("water_placed=1"), done.text());
			assertEquals(1, f.c.sent.stream().filter(op -> op.contains("use_item water_bucket")).count(), f.c.sent.toString());
			FakeClient.release();
		}
	}

	/** 洞挖好、倒水還沒等到伺服器回報時被取消：停在當下，不撿洞底的土、不補洞、不再出手；回報列出開著的洞。 */
	@Test
	void cancelledWhileThePourIsPendingLeavesTheHoleAndReportsIt() {
		DryField f = new DryField();
		f.c.refusePours = true;
		f.start();
		f.h.ticks(95);
		assertEquals("t94 use_item water_bucket MAIN_HAND", f.c.sent.getLast(), "倒水剛送出");

		f.h.runner.cancel("stopped by the user");
		List<String> before = List.copyOf(f.c.sent);
		Event ended = f.finish(1);
		f.h.ticks(SETTLE_TICKS);

		assertEquals("task_cancelled", ended.type());
		assertTrue(ended.text().contains(" water_hole=3,63,0 "), ended.text());
		assertTrue(ended.text().contains(" pos="), "人在哪裡看位置：" + ended.text());
		assertEquals(before, f.c.sent, "取消後不再出手");
		assertTrue(f.c.serverBlock(DryField.WELL).isAir(), "洞留著");
		assertEquals(List.of(DryField.WELL), f.c.dropsOnGround(), "挖出來的土(伺服器在取消後才處理到那一下)留在洞底，沒去撿");
	}

	/** 倒水被拒絕、洞填不回去之後逾時：一樣停在當下，回報列出開著的洞。 */
	@Test
	void timedOutAfterTheRefusedPourLeavesTheHoleAndReportsIt() {
		DryField f = new DryField();
		f.c.refusePours = true;
		f.start();
		f.h.ticks(100);
		assertTrue(f.task.progress().contains("water=0/1"), f.task.progress());

		f.h.expire(f.task);
		Event ended = f.finish(1);
		List<String> before = List.copyOf(f.c.sent);
		f.h.ticks(SETTLE_TICKS);

		assertEquals("task_failed", ended.type());
		assertTrue(ended.text().contains("code=TIMEOUT"), ended.text());
		assertTrue(ended.text().contains(" water_hole=3,63,0 "), ended.text());
		assertEquals(before, f.c.sent, "逾時後不再出手");
		assertTrue(f.c.serverBlock(DryField.WELL).isAir(), "洞留著");
		assertEquals(List.of(DryField.WELL), f.c.dropsOnGround(), "掉落物留著");
	}

	/** 結案後再看多久有沒有多餘的動作(比單次確認的期限長)。 */
	private static final int SETTLE_TICKS = blockagent.core.OwnershipLedger.CONFIRM_TICKS * 2;

	@Test
	void aPourTheServerRefusesIsFilledBackWithSpareDirtAndPlanted() {
		DryField f = new DryField();
		f.c.refusePours = true;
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
