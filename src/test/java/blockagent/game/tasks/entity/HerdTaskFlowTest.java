package blockagent.game.tasks.entity;

import blockagent.core.Event;
import blockagent.core.entity.HerdPlan;
import blockagent.game.scan.Pens;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceGateBlock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link HerdTask} 不進遊戲從開工跑到結案：草地上一個 5×5 的圍欄(柵欄圍一圈、西側一個柵欄門)，羊在圍欄外，玩家拿著小麥或拴繩。
 * 羊沒有原版的 AI：看到玩家手上的小麥就照給的速度跟過來({@link FakeClient#tempted})，被柵欄擋住會繞過門；
 * 被拴繩牽著時照原版跟著走與被拉(替身內建)。
 * 世界、玩家與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 * <p>
 * 這裡驗逐下開門、關門的順序、動物跟得慢時停下來等、不理食物的回報 {@code fell_behind}、牽進欄後解繩收回、綁柱、拴繩斷了再牽。
 * 引誘、拴繩與推擠是替身做的，tick 只代表替身；原版動物 AI、寵物與別的拴繩、被傳送走後走回來、工具層的開工前檢查由驗收題庫 {@code @herd} 守。
 * {@code aSheepThatWalksIntoTheStandingPlayerPushesItAside} 只驗替身的推擠，不跑任務。
 */
class HerdTaskFlowTest {
	private static final BlockPos GATE = new BlockPos(3, 64, 0);
	/** 被食物吸引的羊每 tick 走的格數(速度屬性 0.23 × 倍率 1.1 的平方 × 0.98 ÷ 0.454)。 */
	private static final double SHEEP_STEP = 0.138;

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static final class Yard {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		final List<Sheep> flock = new ArrayList<>();
		Pens.Pen pen;
		HerdTask task;

		/** 圍欄東西向的內部長度(門在西邊 x=3)。 */
		final int depth;

		Yard() {
			this(5);
		}

		Yard(int depth) {
			this.depth = depth;
			c.floor(-20, -8, 12 + depth, 8, 63, Blocks.GRASS_BLOCK);
			for (BlockPos p : BlockPos.betweenClosed(3, 64, -3, 4 + depth, 64, 3)) {
				boolean edge = p.getX() == 3 || p.getX() == 4 + depth || p.getZ() == -3 || p.getZ() == 3;
				if (edge) c.block(p, p.equals(GATE) ? Blocks.OAK_FENCE_GATE : Blocks.OAK_FENCE);
			}
			c.give(0, Items.WHEAT, 4);
			c.ticksPerBlock = 5;
		}

		/** 行動記錄裡每次停下等的 herd_wait 結果(要先 {@code h.kit.log.open}；Gson 會跳脫等號)。 */
		List<String> waits() {
			try {
				return java.nio.file.Files.readAllLines(h.kit.log.file()).stream().filter(l -> l.contains("\"herd_wait\"")).toList();
			} catch (java.io.IOException e) {
				throw new java.io.UncheckedIOException(e);
			}
		}

		/** 一隻羊；{@code step} 是牠跟著小麥每 tick 走的格數，0 是不理會食物。 */
		Sheep sheep(double x, double z, double step) {
			Sheep sheep = c.spawn(EntityTypes.SHEEP, x, 64, z);
			flock.add(sheep);
			if (step > 0) c.tempted(sheep, held -> held.is(Items.WHEAT), step);
			return sheep;
		}

		void start(int count) {
			start(count, HerdTask.Method.FOOD, false);
		}

		void start(int count, HerdTask.Method method, boolean tie) {
			var located = Pens.locate(c.level, HerdPlan.Pen.between(4, 64, -2, 3 + depth, 64, 2));
			pen = Pens.inspect(c.level, located.pen(), c.player.blockPosition());
			var survey = HerdTask.survey(c.mc, "minecraft:sheep", pen, Set.of());
			task = new HerdTask(h.kit, c.level, "minecraft:sheep", pen, method, HerdTask.lure(survey.candidates().getFirst()), count, tie,
				survey.penned());
			assertTrue(h.start(task).isOk());
		}

		/** 改拿拴繩(不拿小麥)。 */
		void leads(int count) {
			c.give(0, Items.LEAD, count);
		}

		long leashed() {
			return flock.stream().filter(Sheep::isLeashed).count();
		}

		boolean gateOpen() {
			return c.serverBlock(GATE).getValue(FenceGateBlock.OPEN);
		}

		long inside() {
			return flock.stream().filter(s -> HerdTask.penned(s, pen)).count();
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
	void luresBothSheepThroughTheGateAndClosesItBehind() {
		Yard y = new Yard();
		y.sheep(-4.5, 0.5, SHEEP_STEP);
		y.sheep(-5.5, 2.5, SHEEP_STEP);
		y.start(2);

		Event done = y.finish(600);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" brought=2 requested=2 inside=2 "), done.text());
		// 開門帶進去、羊都進來後從裡面關上、收起小麥開門出去、在外面關上
		assertEquals(List.of("t9 use wheat on 3, 64, 0 west", "t77 use wheat on 3, 64, 0 east", "t139 use air on 3, 64, 0 south", "t160 use air on 3, 64, 0 up"),
			y.c.sent);
		assertEquals(2, y.inside());
		assertFalse(y.gateOpen());
	}

	@Test
	void stopsAndWaitsForASheepThatWalksSlowly(@TempDir Path logs) {
		Yard y = new Yard();
		Sheep slow = y.sheep(-4.5, 0.5, 0.04);
		y.sheep(-5.5, 2.5, SHEEP_STEP);
		double[] farthest = {0};
		y.c.eachTick(() -> {
			if (y.task != null && y.task.progress().contains("phase=deliver")) farthest[0] = Math.max(farthest[0], slow.distanceTo(y.c.player));
		});
		y.h.kit.log.open(logs);
		y.start(2);

		Event done = y.finish(900);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" brought=2 requested=2 inside=2 "), done.text());
		// 玩家走得比牠快五倍：不等的話牠會落到食物吸引的範圍(10 格)外
		assertTrue(farthest[0] < 10, "帶隊時最遠離牠 " + farthest[0] + " 格");
		List<String> waits = y.waits();
		assertFalse(waits.isEmpty(), "停下等過要寫進行動記錄");
		assertTrue(waits.stream().allMatch(w -> w.contains("end\\u003dcaught_up")), waits.toString());
		assertEquals(2, y.inside());
		assertFalse(y.gateOpen());
	}

	@Test
	void aSheepThatIgnoresTheFoodIsReportedAsFallenBehind(@TempDir Path logs) {
		Yard y = new Yard();
		y.sheep(-4.5, 0.5, SHEEP_STEP);
		y.sheep(-5.5, 2.5, 0);
		y.h.kit.log.open(logs);
		y.start(2);

		Event done = y.finish(1500);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" brought=1 requested=2 inside=1 lost=fell_behind:1 stopped=no_more_animals "), done.text());
		assertTrue(y.waits().stream().anyMatch(w -> w.contains("end\\u003dexpired")), y.waits().toString());
		assertEquals(1, y.inside());
		assertFalse(y.gateOpen());
	}

	@Test
	void leadsBothSheepThroughTheGateAndTakesTheLeadsBack() {
		// 圍欄深一點：解開的羊停在離門遠的地方，出門時不會被推出去(門邊的情況見 REVIEW R133)
		Yard y = new Yard(10);
		y.leads(2);
		y.sheep(-4.5, 0.5, 0);
		y.sheep(-5.5, 2.5, 0);
		y.start(2, HerdTask.Method.LEAD, false);

		Event done = y.finish(1200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" brought=2 requested=2 inside=2 "), done.text());
		assertEquals(2, y.inside());
		assertEquals(0, y.leashed(), "解開了拴繩");
		assertEquals(2, y.c.count(Items.LEAD), "拴繩撿回來了：" + y.c.sent);
		assertFalse(y.gateOpen());
	}

	@Test
	void tiesBothSheepToTheFencePost() {
		Yard y = new Yard();
		y.leads(2);
		y.sheep(-4.5, 0.5, 0);
		y.sheep(-5.5, 2.5, 0);
		y.start(2, HerdTask.Method.LEAD, true);

		Event done = y.finish(1200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" tied=2 "), done.text());
		for (Sheep s : y.flock) {
			assertTrue(s.getLeashHolder() instanceof net.minecraft.world.entity.decoration.LeashFenceKnotEntity knot && knot.getPos().equals(y.pen.post()),
				"綁在柱子上：" + s.getLeashHolder());
		}
		assertEquals(0, y.c.count(Items.LEAD), "兩條拴繩都綁在柱子上");
		assertFalse(y.gateOpen());
	}

	@Test
	void fetchesASheepAgainAfterItsLeashSnaps() {
		Yard y = new Yard();
		y.leads(2);
		y.sheep(-4.5, 0.5, 0);
		Sheep carried = y.sheep(-5.5, 2.5, 0);
		// 帶隊途中牠一下子被帶到 12 格外(例如被水沖走)：拴繩斷掉、掉在牠腳下
		boolean[] moved = {false};
		y.c.eachTick(() -> {
			if (moved[0] || y.task == null || !y.task.progress().contains("phase=deliver")) return;
			moved[0] = true;
			y.c.move(carried, -15.5, 64, 0.5);
		});
		y.start(2, HerdTask.Method.LEAD, false);

		Event done = y.finish(2400);

		assertTrue(moved[0]);
		// 斷了之後回頭再牽一次；那一隻帶進去解開後，玩家出門時把牠推出門外(REVIEW R133)，又牽了一次
		assertEquals(4, y.c.sent.stream().filter(op -> op.endsWith("interact sheep with lead")).count(), y.c.sent.toString());
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" brought=2 requested=2 inside=2 "), done.text());
		assertEquals(0, y.leashed());
		// 解開的拴繩從圍欄裡撿回來；斷掉的那條留在斷掉的地方(只撿圍欄裡的)
		assertEquals(1, y.c.count(Items.LEAD), y.c.sent.toString());
		assertEquals(List.of(new BlockPos(-16, 64, 0)), y.c.dropsOnGround());
		assertFalse(y.gateOpen());
	}

	@Test
	void aSheepThatWalksIntoTheStandingPlayerPushesItAside() {
		Yard y = new Yard();
		Sheep sheep = y.sheep(-1.5, 0.3, 0);
		// 羊每 tick 往東走 0.05 格，穿過站在原地(0.5, 0.5)的玩家
		y.c.eachTick(() -> y.c.move(sheep, sheep.getX() + 0.05, 64, sheep.getZ()));

		y.h.ticks(40);

		// 碰在一起時玩家被往遠離羊的方向推(羊在西南邊，玩家往東北)，羊被推往反方向
		assertTrue(y.c.player.getX() > 0.6, "x=" + y.c.player.getX());
		assertTrue(y.c.player.getZ() > 0.5, "z=" + y.c.player.getZ());
		assertTrue(sheep.getZ() < 0.3, "z=" + sheep.getZ());
	}
}
