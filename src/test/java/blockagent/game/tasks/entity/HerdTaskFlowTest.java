package blockagent.game.tasks.entity;

import blockagent.core.Event;
import blockagent.core.entity.HerdPlan;
import blockagent.game.scan.Pens;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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
 * 這裡驗逐下開門、關門的順序、動物跟得慢時停下來等、不理食物的回報 {@code fell_behind}、牽進欄後解繩收回、綁柱、拴繩斷了再牽，
 * 以及食物或拴繩用完、輪數用完、走近逾時({@code not_following}、{@code unreachable})、上拴繩失敗的分類({@code cannot_leash}、{@code blocked}、拿不出拴繩不算)、
 * 一隻都沒帶進去時以失敗結案。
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
				if (edge) c.block(p, p.equals(GATE) ? Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.FACING, Direction.WEST)
					: Blocks.OAK_FENCE.defaultBlockState());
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
		// 開門帶進去、羊都進來後從裡面關上、收起小麥貼上門板開門出去、在外面關上
		assertEquals(List.of("t9 use wheat on 3, 64, 0 west", "t77 use wheat on 3, 64, 0 east", "t148 use air on 3, 64, 0 up", "t159 use air on 3, 64, 0 up"),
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
		// 斷了之後回頭再牽一次；解開後牠留在門內，玩家出門前先貼上門板、擠到牠前面才開門，不會把牠推出門外(REVIEW R133)
		assertEquals(3, y.c.sent.stream().filter(op -> op.endsWith("interact sheep with lead")).count(), y.c.sent.toString());
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" brought=2 requested=2 inside=2 "), done.text());
		assertEquals(0, y.leashed());
		// 解開的拴繩從圍欄裡撿回來；斷掉的那條留在斷掉的地方(只撿圍欄裡的)
		assertEquals(1, y.c.count(Items.LEAD), y.c.sent.toString());
		assertEquals(List.of(new BlockPos(-16, 64, 0)), y.c.dropsOnGround());
		assertFalse(y.gateOpen());
	}

	/** 帶羊走向圍欄的途中小麥沒了(被吃掉、被拿走)：不再帶，一隻都沒帶進去就以失敗結案，說明停在食物用完。 */
	@Test
	void runningOutOfFoodOnTheWayBringsNoneAndSaysWhy() {
		Yard y = new Yard();
		y.sheep(-4.5, 0.5, SHEEP_STEP);
		boolean[] eaten = {false};
		y.c.eachTick(() -> {
			if (eaten[0] || y.task == null || !y.task.progress().contains("phase=deliver")) return;
			eaten[0] = true;
			y.c.give(0, Items.AIR, 0);
		});
		y.start(1);

		Event failed = y.finish(600);

		assertTrue(eaten[0]);
		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("code=PATH_BLOCKED"), failed.text());
		assertTrue(failed.text().contains("| brought none into the pen; brought=0 requested=1 inside=0 stopped=out_of_food"), failed.text());
		assertEquals(0, y.inside());
	}

	/** 一條拴繩、要綁兩隻：第一隻綁上柱子後拴繩用完，第二輪不再去牽，回報綁了一隻、停在拴繩用完。 */
	@Test
	void tyingUpTheOnlyLeadStopsAsOutOfLeads() {
		Yard y = new Yard();
		y.leads(1);
		y.sheep(-4.5, 0.5, 0);
		y.sheep(-5.5, 2.5, 0);
		y.start(2, HerdTask.Method.LEAD, true);

		Event done = y.finish(1200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" tied=1 ") && done.text().contains(" stopped=out_of_leads"), done.text());
		assertEquals(1, y.c.sent.stream().filter(op -> op.endsWith("interact sheep with lead")).count(), y.c.sent.toString());
	}

	/** 羊每次被帶進去、人出來關上門後又跑出圍欄(例如柵欄有缺口)：一輪一輪重帶，到 count + 3 輪就停在 {@code max_rounds}，最後一隻都不在裡面。 */
	@Test
	void aSheepThatKeepsGettingOutStopsAtTheRoundLimit() {
		Yard y = new Yard();
		Sheep sheep = y.sheep(-4.5, 0.5, SHEEP_STEP);
		int[] escapes = {0};
		y.c.eachTick(() -> {
			if (y.pen == null || !HerdTask.penned(sheep, y.pen) || y.gateOpen()) return;
			if (y.pen.area().contains(y.c.player.getBlockX(), y.c.player.getBlockY(), y.c.player.getBlockZ())) return;
			escapes[0]++;
			y.c.move(sheep, -4.5, 64, 0.5);
		});
		y.start(1);

		Event failed = y.finish(3000);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("| brought none into the pen; ") && failed.text().contains(" stopped=max_rounds"), failed.text());
		assertEquals(4, escapes[0], "帶進去四次");
	}

	/** 羊一看到玩家走近就跑到另一頭(不跟著食物)：每次走近 {@code ACQUIRE_MAX_TICKS} 都沒跟上算 {@code not_following}，第二次就放棄牠。 */
	@Test
	void aSheepThatKeepsRunningOffIsReportedAsNotFollowing() {
		Yard y = new Yard();
		Sheep sheep = y.sheep(-4.5, 0.5, 0);
		y.c.eachTick(() -> {
			if (sheep.distanceTo(y.c.player) < 6) y.c.move(sheep, y.c.player.getX() < -8 ? -2.5 : -17.5, 64, 0.5);
		});
		y.start(1);

		Event failed = y.finish(2000);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("| brought none into the pen; ") && failed.text().contains(" lost=not_following:1 stopped=no_more_animals"),
			failed.text());
		assertTrue(failed.text().contains("not_following = hold a food it likes"), failed.text());
	}

	/** 用拴繩牽，但導航找不到路走到羊旁邊：算 {@code unreachable}，兩次後放棄，一隻都沒牽到。 */
	@Test
	void aSheepWithNoPathToItIsReportedAsUnreachable() {
		Yard y = new Yard();
		y.leads(1);
		y.sheep(-4.5, 0.5, 0);
		y.c.ticksPerBlock = -1;
		y.c.noPath = true;
		y.start(1, HerdTask.Method.LEAD, false);

		Event failed = y.finish(1200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("| brought none into the pen; ") && failed.text().contains(" lost=unreachable:1 stopped=no_more_animals"),
			failed.text());
		assertTrue(y.c.sent.stream().noneMatch(op -> op.contains("interact")), y.c.sent.toString());
	}

	/** 伺服器不接受對這隻羊上拴繩(領地插件擋下)：等不到牠被牽著，算 {@code cannot_leash}，兩次後放棄；拴繩沒有用掉。 */
	@Test
	void aLeadTheServerNeverAttachesIsReportedAsCannotLeash() {
		Yard y = new Yard();
		y.leads(1);
		Sheep sheep = y.sheep(-4.5, 0.5, 0);
		y.c.refuseUses(sheep);
		y.start(1, HerdTask.Method.LEAD, false);

		Event failed = y.finish(1200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("| brought none into the pen; ") && failed.text().contains(" lost=cannot_leash:1 stopped=no_more_animals"),
			failed.text());
		assertEquals(2, y.c.sent.stream().filter(op -> op.endsWith("interact sheep with lead")).count(), y.c.sent.toString());
		assertEquals(0, y.leashed());
		assertEquals(1, y.c.count(Items.LEAD));
	}

	/** 走去牽羊的途中拴繩不見了：拿不出拴繩不算跟丟那隻羊，下一輪因為拴繩用完而停下，回報裡沒有 {@code lost}。 */
	@Test
	void aLeadGoneBeforeTheClickIsNotCountedAgainstTheSheep() {
		Yard y = new Yard();
		y.leads(1);
		Sheep sheep = y.sheep(-6.5, 0.5, 0);
		boolean[] gone = {false};
		y.c.eachTick(() -> {
			if (gone[0] || sheep.distanceTo(y.c.player) > 5) return;
			gone[0] = true;
			y.c.give(0, Items.AIR, 0);
		});
		y.start(1, HerdTask.Method.LEAD, false);

		Event failed = y.finish(1200);

		assertTrue(gone[0]);
		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("| brought none into the pen; brought=0 requested=1 inside=0 stopped=out_of_leads"), failed.text());
		assertTrue(y.c.sent.stream().noneMatch(op -> op.contains("interact")), y.c.sent.toString());
	}

	/** 走去牽一匹馬的途中牠被別的玩家馴服了(成了寵物)：規矩擋下這一下拴繩，算 {@code blocked}，之後不再碰牠。 */
	@Test
	void aHorseTamedByAnotherPlayerOnTheWayIsReportedAsBlocked() {
		Yard y = new Yard();
		y.leads(1);
		var horse = y.c.spawn(EntityTypes.HORSE, -6.5, 64, 0.5);
		y.c.eachTick(() -> {
			if (!horse.isTamed() && horse.distanceTo(y.c.player) < 4) horse.setTamed(true);
		});
		var located = Pens.locate(y.c.level, HerdPlan.Pen.between(4, 64, -2, 3 + y.depth, 64, 2));
		y.pen = Pens.inspect(y.c.level, located.pen(), y.c.player.blockPosition());
		y.task = new HerdTask(y.h.kit, y.c.level, "minecraft:horse", y.pen, HerdTask.Method.LEAD, HerdTask.lure(horse), 1, false, Set.of());
		assertTrue(y.h.start(y.task).isOk());

		Event failed = y.finish(1200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("| brought none into the pen; ") && failed.text().contains(" lost=blocked:1 stopped=no_more_animals"),
			failed.text());
		assertTrue(y.c.sent.stream().noneMatch(op -> op.contains("interact")), "被擋下的不送出：" + y.c.sent);
		assertFalse(horse.isLeashed());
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

	/**
	 * 伺服器 6 tick 才回，送出牽繩的下一個 tick 反射接手、2 tick 後交還：回來時拴繩還沒同步，任務再按一下，
	 * 伺服器收到時羊已經牽上就變成解開(原版對牽著的動物按右鍵是解繩)。這是 docs/REVIEW.md R158；任務現在以
	 * {@code brought=0 lost=leash_broke:1} 失敗結案。這裡不驗回報，驗伺服器那邊的實況：拴繩按了 4 下(替身固定，不代表遊戲裡的次數)、
	 * 羊最後沒被牽著也不在欄裡、兩條拴繩只剩一條。
	 */
	@Test
	void aTakeoverBeforeTheLeashSyncsStillEndsTheTask() {
		Yard y = new Yard(10);
		y.leads(2);
		y.sheep(-4.5, 0.5, 0);
		y.c.serverDelay = 6;
		long[] leashed = {-1};
		y.c.eachTick(() -> {
			if (leashed[0] < 0 && y.c.sent.stream().anyMatch(op -> op.endsWith("interact sheep with lead"))) leashed[0] = y.h.tick;
			if (leashed[0] >= 0 && y.h.tick == leashed[0] + 1) y.h.reflexBegins(blockagent.core.body.Channel.ALL);
			if (leashed[0] >= 0 && y.h.tick == leashed[0] + 3) y.h.reflexEnds();
		});
		y.start(1, HerdTask.Method.LEAD, false);

		y.finish(2000);
		y.h.ticks(y.c.serverDelay);

		assertEquals(4, y.c.sent.stream().filter(op -> op.endsWith("interact sheep with lead")).count(), y.c.sent.toString());
		assertEquals(0, y.leashed());
		assertEquals(0, y.inside());
		assertEquals(1, y.c.count(Items.LEAD));
	}

	/**
	 * 羊都進欄後從裡面關門，伺服器 8 tick 才回而且拒絕這一下，點下去的下一個 tick 反射接手、再下一個 tick 交還：
	 * {@code PenDoor.shut} 回來時看到客戶端預測的「已關」就往下做，伺服器把門留著開，這段時間有一隻羊走出欄外(劇本讓離門最近的那隻往外走)，
	 * 任務要再帶一輪。這是 docs/REVIEW.md R154；最後兩隻都在欄裡、門關著，回報 {@code brought=2}。
	 * 這裡驗伺服器那邊的實況：接手交還後、下一次點門之前，伺服器的門開著，欄裡的羊少了一隻；收工時兩隻在欄裡、門關著。
	 */
	@Test
	void aGateCloseTheServerRefusesDuringATakeoverLetsASheepOut() {
		Yard y = new Yard();
		y.sheep(-4.5, 0.5, SHEEP_STEP);
		y.sheep(-5.5, 2.5, SHEEP_STEP);
		y.c.serverDelay = 8;
		long[] closed = {-1};
		boolean[] escaped = {false};
		y.c.eachTick(() -> {
			if (closed[0] < 0 && y.c.sent.size() == 2) {
				closed[0] = y.h.tick;
				y.c.refuse(GATE);
			}
			if (closed[0] < 0) return;
			if (y.h.tick == closed[0] + 1) y.h.reflexBegins(blockagent.core.body.Channel.ALL);
			if (y.h.tick == closed[0] + 2) y.h.reflexEnds();
			if (y.h.tick == closed[0] + y.c.serverDelay + 1) y.c.allow(GATE);
			if (y.c.sent.size() != 2 || !y.gateOpen()) return;
			// 伺服器的門還開著：離門最近的那隻羊往外走出去
			Sheep runner = y.flock.stream().min(java.util.Comparator.comparingDouble(Sheep::getX)).orElseThrow();
			if (runner.getX() > 2) y.c.move(runner, runner.getX() - 0.3, 64, 0.5);
			if (y.inside() < 2) escaped[0] = true;
		});
		y.start(2);

		y.finish(900);
		y.h.ticks(y.c.serverDelay);

		assertTrue(escaped[0], "關門被拒後、下一次點門前有羊走出去：" + y.c.sent);
		assertEquals(2, y.inside());
		assertFalse(y.gateOpen());
	}
}
