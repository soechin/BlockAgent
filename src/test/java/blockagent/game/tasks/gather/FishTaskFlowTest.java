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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link FishTask} 不進遊戲從開工跑到結案：一片泥土地中間有 3×3 的水池，玩家拿著釣竿站在池邊。
 * 世界、玩家、浮標與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 * <p>
 * 這裡驗拋竿與收竿的時機、時間到回報部分漁獲或沒釣到、漁獲還在空中時等它、被接管時到的漁獲照算、漁獲不來就重拋、
 * 缺釣竿或等咬鉤時釣竿不見、附近沒有水、有水但沒有拋得到的岸位、走到拋得到的岸邊、走不到或沒有路、取消與逾時不留浮標、連續落空三竿就放棄、
 * 等咬鉤時浮標被移除就重拋，以及漁獲沒飛回來時走過去撿、撿不到就放棄
 * (漁獲掉在哪一格由測試指定，見 {@link FakeClient#catchLandsAt})。浮標沒有隨機初速；原版的浮標落點、咬鉤與漁獲飛回背包由遊戲情境 {@code fish_reachable_shore} 守。
 */
class FishTaskFlowTest {
	private static final BlockPos POND = new BlockPos(4, 63, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static final class Shore {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		FishTask task;

		Shore() {
			c.floor(-8, -8, 12, 8, 63, Blocks.DIRT);
			for (BlockPos p : BlockPos.betweenClosed(POND.offset(-1, 0, -1), POND.offset(1, 0, 1))) c.block(p, Blocks.WATER);
			c.give(0, Items.FISHING_ROD, 1);
		}

		void start(int count, int maxSec) {
			task = new FishTask(h.kit, count, maxSec);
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

	@Test
	void castsOntoTheOpenWaterReelsOnTheBiteAndCountsTheCatch() {
		Shore s = new Shore();
		s.c.biteAfter = 40;
		s.start(2, 60);

		s.h.ticks(20);
		assertEquals(POND, s.c.bobber(), "俯仰角要讓浮標落在挑中的那格開闊水面");

		Event done = s.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=fish caught=2/2 water=4,63,0 inv_change=cod:+2 "), done.text());
		// 拋竿 3 tick 後浮標出現、再 4 tick 落水，40 tick 後咬鉤的那個 tick 收竿；收竿 3 tick 後到伺服器，漁獲再 9 tick 進背包才拋下一竿
		assertEquals(List.of("t1 use fishing_rod", "t48 use fishing_rod", "t60 use fishing_rod", "t107 use fishing_rod"), s.c.sent);
	}

	@Test
	void timeUpReportsThePartialCatchAndReelsTheBobberIn() {
		Shore s = new Shore();
		s.c.biteAfter = 200;
		s.start(16, 60);

		Event done = s.finish(1300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=fish caught=5/16 water=4,63,0 stopped=time_up inv_change=cod:+5 "), done.text());
		assertEquals(1201, s.h.tick, "60 秒一到就停");
		s.h.ticks(5);
		assertNull(s.c.bobber(), "收尾要把還在外面的浮標收回來");
	}

	@Test
	void timeUpWithNothingCaughtIsATimeout() {
		Shore s = new Shore();
		s.start(16, 10);

		Event failed = s.finish(300);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=fish code=TIMEOUT caught=0/16 "), failed.text());
		assertTrue(failed.text().contains("| time_up: caught nothing"), failed.text());
		s.h.ticks(5);
		assertNull(s.c.bobber());
	}

	@Test
	void aCatchStillInTheAirAtTimeUpIsWaitedForAndCounted() {
		Shore s = new Shore();
		s.c.biteAfter = 40;
		s.c.catchDelay = 30;
		s.start(16, 3);

		Event done = s.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=fish caught=1/16 water=4,63,0 stopped=time_up inv_change=cod:+1 "), done.text());
		assertEquals(List.of("t1 use fishing_rod", "t48 use fishing_rod"), s.c.sent, "時間到了不再拋下一竿");
	}

	@Test
	void aCatchThatArrivesWhileAReflexHoldsTheBodyIsCounted() {
		Shore s = new Shore();
		s.c.biteAfter = 40;
		s.start(1, 60);
		s.h.ticks(52);
		assertEquals(2, s.c.sent.size(), "已經收竿：" + s.c.sent);
		assertNull(s.c.bobber(), "伺服器已經把浮標收走");

		s.h.reflexBegins(blockagent.core.body.Channel.ALL);
		s.h.ticks(40);
		assertEquals(1, s.c.count(Items.COD), "漁獲在任務被暫停的期間進了背包");
		assertTrue(s.h.runner.hasActiveTask());
		s.h.reflexEnds();

		Event done = s.finish(20);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=fish caught=1/1 "), done.text());
		assertEquals(2, s.c.sent.size(), "恢復後不重拋：" + s.c.sent);
	}

	@Test
	void givesUpOnACatchThatNeverArrivesAndCastsAgain() {
		Shore s = new Shore();
		s.c.biteAfter = 40;
		// 漁獲浮在水上，走不過去撿
		s.c.ticksPerBlock = 5;
		s.c.catchLandsAt = new BlockPos(5, 64, 1);
		s.start(1, 60);
		s.h.ticks(260);
		assertEquals(List.of("t1 use fishing_rod", "t48 use fishing_rod", "t250 use fishing_rod"), s.c.sent, "等滿 200 tick 才放棄那一尾");

		s.c.catchLandsAt = null;
		Event done = s.finish(100);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=fish caught=1/1 "), done.text());
	}

	@Test
	void walksToAShoreBeforeCasting() {
		Shore s = new Shore();
		s.c.standAt(-6.5, 64, 0.5);
		s.c.biteAfter = 40;
		s.c.walkArrives(20, 0.5, 64, 0.5);
		s.start(1, 60);

		s.h.ticks(20);
		assertEquals(1, s.h.nav.started);
		assertTrue(s.h.nav.goal.reached(0, 64, 0), "目標包含拋得到開闊水面的岸位：" + s.h.nav.goal);
		assertTrue(s.c.sent.isEmpty(), "還沒走到不拋竿");

		Event done = s.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertEquals("t22 use fishing_rod", s.c.sent.get(0), "走到的那個 tick 就拋竿");
		assertEquals(1, s.h.nav.started, "到了以後不再叫導航");
	}

	/** 頭上 6 格有一座石頭圍起來的懸空水池(走不到)，東邊低一格有一片走得到的水：走到下層水池拋竿，60 秒到了回報已釣到的部分。 */
	@Test
	void walksToTheShoreItCanReachAndReportsThePartialCatchAtTimeUp() {
		Shore s = new Shore();
		for (BlockPos p : BlockPos.betweenClosed(POND.offset(-1, 0, -1), POND.offset(1, 0, 1))) s.c.block(p, Blocks.DIRT);
		BlockPos suspended = new BlockPos(0, 70, -2), lower = new BlockPos(11, 63, 0);
		for (BlockPos b : BlockPos.betweenClosed(suspended.offset(-2, -1, -2), suspended.offset(2, 0, 2))) {
			boolean pool = b.getY() == suspended.getY() && Math.abs(b.getX() - suspended.getX()) <= 1 && Math.abs(b.getZ() - suspended.getZ()) <= 1;
			s.c.block(b.immutable(), pool ? Blocks.WATER : Blocks.STONE);
		}
		for (BlockPos b : BlockPos.betweenClosed(lower.offset(-1, 0, -2), lower.offset(2, 0, 2))) s.c.block(b.immutable(), Blocks.WATER);
		s.c.standAt(0.5, 64, 0.5);
		s.c.ticksPerBlock = 5;
		s.c.biteAfter = 200;
		s.start(16, 60);
		s.h.ticks(2);
		assertTrue(s.h.nav.goal.reached(-2, 71, -2), "懸空水池的岸位也在目標裡，挑哪個由導航走不走得到決定：" + s.h.nav.goal);

		Event done = s.finish(1400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=fish caught=5/16 water=11,63,0 stopped=time_up inv_change=cod:+5 "), done.text());
		assertEquals(1201, s.h.tick, "60 秒一到就停");
		assertEquals(1, s.h.nav.started, "一次就走到下層水池");
		assertEquals("t30 use fishing_rod", s.c.sent.get(0), "走到才拋竿");
	}

	@Test
	void withoutARodItReportsTheMissingTool() {
		Shore s = new Shore();
		s.c.give(0, Items.AIR, 0);
		s.start(1, 60);

		Event failed = s.finish(20);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=fish code=MISSING_TOOL "), failed.text());
		assertTrue(s.c.sent.isEmpty());
	}

	@Test
	void whenNoPathLeadsToAnyShoreItSaysSo() {
		Shore s = new Shore();
		s.c.standAt(-6.5, 64, 0.5);
		s.c.noPath = true;
		s.start(1, 600);

		Event failed = s.finish(200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=fish code=PATH_BLOCKED caught=0/1 "), failed.text());
		assertTrue(failed.text().contains("| cannot reach a shore from which to cast"), failed.text());
		assertEquals(2, s.h.nav.started, "先試開闊水面的岸位，再試其他岸位");
	}

	@Test
	void aWalkThatNeverArrivesIsGivenUpAfterTheWalkLimit() {
		Shore s = new Shore();
		s.c.standAt(-6.5, 64, 0.5);
		s.start(1, 600);

		Event failed = s.finish(1300);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=fish code=PATH_BLOCKED caught=0/1 "), failed.text());
		assertEquals(1199, s.h.tick, "兩組岸位各走滿 30 秒");
	}

	@Test
	void afterGivingUpTheLastCatchAtTimeUpItDoesNotCastAgain() {
		Shore s = new Shore();
		s.c.biteAfter = 40;
		s.c.ticksPerBlock = 5;
		s.c.catchLandsAt = new BlockPos(5, 64, 1);
		s.start(16, 20);

		Event failed = s.finish(700);

		assertEquals("task_failed", failed.type(), failed.text());
		assertEquals(List.of("t1 use fishing_rod", "t48 use fishing_rod", "t250 use fishing_rod", "t297 use fishing_rod"), s.c.sent);
		s.h.ticks(10);
		assertNull(s.c.bobber());
	}

	@Test
	void aReflexWhileTheReelIsStillOnItsWayDoesNotPressAgain() {
		Shore s = new Shore();
		s.c.biteAfter = 40;
		s.start(1, 60);
		s.h.ticks(50);

		s.h.reflexBegins(blockagent.core.body.Channel.ALL);
		s.h.ticks(20);

		assertEquals(List.of("t1 use fishing_rod", "t48 use fishing_rod"), s.c.sent, "收竿還沒生效，再按一下會變成拋竿");
		assertNull(s.c.bobber());
	}

	/** 不論伺服器慢幾個 tick、任務在哪個 tick 被取消，取消後浮標都不會留在外面。 */
	@ParameterizedTest
	@ValueSource(ints = {0, 1, 2, 3, 5, 8})
	void cancellingAtAnyTickLeavesNoBobberOut(int delay) {
		for (int at = 1; at <= 120; at++) {
			Shore s = new Shore();
			s.c.serverDelay = delay;
			s.c.biteAfter = 40;
			s.start(16, 60);
			s.h.ticks(at);
			s.h.runner.cancel("test");
			s.h.ticks(2 * delay + 5);
			assertNull(s.c.bobber(), "serverDelay=" + delay + " 在第 " + at + " tick 取消：" + s.c.sent);
			FakeClient.release();
		}
	}

	/** 不論時間在一竿的哪個階段到，結案後浮標都不會留在外面。 */
	@ParameterizedTest
	@ValueSource(ints = {0, 3, 8})
	void timeUpAtAnyPhaseLeavesNoBobberOut(int delay) {
		for (int bite = 5; bite <= 65; bite += 3) {
			for (int arrive : new int[]{-1, 9, 30}) {
				Shore s = new Shore();
				s.c.serverDelay = delay;
				s.c.biteAfter = bite;
				s.c.catchDelay = arrive;
				s.start(16, 5);
				for (int i = 0; i < 1000 && s.h.runner.hasActiveTask(); i++) s.h.tick();
				assertFalse(s.h.runner.hasActiveTask());
				s.h.ticks(2 * delay + 5);
				assertNull(s.c.bobber(), "serverDelay=" + delay + " biteAfter=" + bite + " catchDelay=" + arrive + "：" + s.c.sent);
				FakeClient.release();
			}
		}
	}

	@Test
	void aBobberLeftOutBeforeTheTaskIsReeledInWhenCancelledBeforeTheFirstPress() {
		Shore s = new Shore();
		s.c.mc.gameMode.useItem(s.c.player, net.minecraft.world.InteractionHand.MAIN_HAND);
		s.h.ticks(10);
		assertTrue(s.c.player.fishing != null, "開工前浮標已經在外面");
		s.c.sent.clear();
		s.start(1, 60);
		s.h.runner.cancel("test");
		s.h.ticks(20);

		assertEquals(1, s.c.sent.size(), "只按一下收竿：" + s.c.sent);
		assertTrue(s.c.player.fishing == null, "取消後浮標要收回來：" + s.c.sent);
	}

	/** 16 格內沒有水面：一開工就回找不到水，不走路、不拋竿。 */
	@Test
	void withoutWaterNearbyItSaysSo() {
		Shore s = new Shore();
		for (BlockPos p : BlockPos.betweenClosed(POND.offset(-1, 0, -1), POND.offset(1, 0, 1))) s.c.block(p, Blocks.DIRT);
		s.start(1, 60);

		Event failed = s.finish(20);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=fish code=NOT_FOUND caught=0/1 "), failed.text());
		assertTrue(failed.text().contains("| no water surface within 16 blocks"), failed.text());
		assertEquals(0, s.h.nav.started);
		assertTrue(s.c.sent.isEmpty());
	}

	/** 拋竿後、咬鉤前釣竿從背包不見：伺服器照原版收掉浮標，任務回報釣竿沒了，不再拋竿。 */
	@Test
	void aRodThatIsGoneWhileWaitingForABiteIsReported() {
		Shore s = new Shore();
		s.c.biteAfter = 40;
		s.start(1, 60);
		s.h.ticks(20);
		assertEquals(POND, s.c.bobber(), "浮標已經落在水上");

		s.c.give(0, Items.AIR, 0);
		Event failed = s.finish(20);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=fish code=MISSING_TOOL caught=0/1 water=4,63,0 "), failed.text());
		assertTrue(failed.text().contains("| fishing rod is gone"), failed.text());
		assertEquals(List.of("t1 use fishing_rod"), s.c.sent, "沒有釣竿就不再按");
		assertNull(s.c.bobber());
	}

	@Test
	void aCatchThatLandsOnTheShoreIsWalkedToAndPickedUp() {
		Shore s = new Shore();
		s.c.biteAfter = 40;
		s.c.ticksPerBlock = 5;
		s.c.catchLandsAt = new BlockPos(6, 64, 2);
		s.start(1, 60);

		Event done = s.finish(400);

		// 收竿 3 tick 後到伺服器，漁獲掉在岸上(6, 64, 2)：先等 30 tick 看它會不會自己進來(FETCH_AFTER_TICKS)，再走過去撿，進了背包才結案
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=fish caught=1/1 water=4,63,0 inv_change=cod:+1 "), done.text());
		assertEquals(List.of("t1 use fishing_rod", "t48 use fishing_rod"), s.c.sent);
		assertTrue(s.c.dropsOnGround().isEmpty());
		assertTrue(s.h.nav.started > 0, "走過去撿");
	}

	@Test
	void aCatchLeftFloatingOnTheWaterIsGivenUpAndTheRodCastAgain() {
		Shore s = new Shore();
		s.c.biteAfter = 40;
		s.c.ticksPerBlock = 5;
		s.c.catchLandsAt = new BlockPos(5, 64, 1);
		s.start(1, 30);

		Event done = s.finish(800);

		// 漁獲浮在水上(5, 64, 1)走不過去：一直找路到收竿後 200 tick(CATCH_TICKS)就不等這一尾、重拋；
		// 時間到(600 tick)時還在等最後一尾，等滿才結案，三尾都留在水上
		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().startsWith("task=fish code=TIMEOUT caught=0/1 "), done.text());
		assertEquals(List.of("t1 use fishing_rod", "t48 use fishing_rod", "t250 use fishing_rod", "t297 use fishing_rod", "t499 use fishing_rod",
			"t546 use fishing_rod"), s.c.sent);
		assertEquals(749, s.h.tick);
		assertEquals(3, s.c.dropsOnGround().size());
	}
	/**
	 * 浮標在外面的期間池面都是冰(每次拋出去都落不到水上)：每一竿等 {@code LANDING_TICKS} 沒落水就收回重拋，
	 * 連續落空 {@code MAX_MISSES}(3)次就放棄，回報落在什麼上面並提示找開闊的水面，不留浮標。
	 */
	@Test
	void threeCastsInARowThatMissTheWaterGiveUp() {
		Shore s = new Shore();
		s.c.biteAfter = 10;
		s.c.eachTick(() -> {
			var surface = s.c.bobber() != null ? Blocks.ICE : Blocks.WATER;
			for (BlockPos p : BlockPos.betweenClosed(POND.offset(-1, 0, -1), POND.offset(1, 0, 1))) {
				if (!s.c.serverBlock(p).is(surface)) s.c.serverSets(p.immutable(), surface.defaultBlockState());
			}
		});
		s.start(1, 60);

		Event failed = s.finish(400);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=fish code=PATH_BLOCKED caught=0/1 "), failed.text());
		assertTrue(failed.text().contains("| bobber landed on ice at "), failed.text());
		assertTrue(failed.text().contains("(3 times in a row); try a more open water surface"), failed.text());
		// 拋、收各三次；最後收竿那一下 serverDelay 後到伺服器
		assertEquals(6, s.c.sent.stream().filter(x -> x.contains("use fishing_rod")).count(), s.c.sent.toString());
		s.h.ticks(s.c.serverDelay);
		assertNull(s.c.bobber());
	}

	/**
	 * 等咬鉤時浮標被伺服器移除(釣竿還在手上)：這一竿算落空，重拋一竿，咬鉤後照常釣起來。
	 * 移除在拋竿後 {@code Confirm.BOBBER_CAST}(20 tick)之後。
	 */
	@Test
	void aBobberRemovedWhileWaitingForABiteIsCastAgain() {
		Shore s = new Shore();
		s.c.biteAfter = 40;
		s.start(1, 60);
		s.h.ticks(30);
		assertEquals(POND, s.c.bobber(), "浮標已經落在水上");

		s.c.removeBobber();
		Event done = s.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=fish caught=1/1 "), done.text());
		assertEquals(3, s.c.sent.stream().filter(x -> x.contains("use fishing_rod")).count(), "拋、重拋、收竿：" + s.c.sent);
		assertEquals(1, s.c.count(Items.COD));
	}

	/**
	 * 拋竿後不到 {@code Confirm.BOBBER_CAST} 浮標就被移除(落進岩漿、被別的外掛清掉)：拋竿已經生效過，浮標消失不是拋竿還沒到，
	 * 重拋時不再多按一下去「收回」它(那一下到了伺服器會變成拋竿，再被重拋收回)，照常重拋一竿釣起來。
	 */
	@Test
	void aBobberRemovedRightAfterTheCastLandsIsCastAgainOnce() {
		for (int removeAt : new int[]{12, 20}) {
			Shore s = new Shore();
			s.c.biteAfter = 40;
			s.start(1, 60);
			s.h.ticks(removeAt);
			assertNotNull(s.c.bobber(), "拋竿已經生效：t" + removeAt);

			s.c.removeBobber();
			Event done = s.finish(200);

			assertEquals("task_done", done.type(), "t" + removeAt + " " + done.text());
			assertTrue(done.text().startsWith("task=fish caught=1/1 "), done.text());
			assertEquals(3, s.c.sent.stream().filter(x -> x.contains("use fishing_rod")).count(), "拋、重拋、收竿：t" + removeAt + " " + s.c.sent);
			assertEquals(1, s.c.count(Items.COD));
			FakeClient.release();
		}
	}

	/** 池子四周圍了兩格高的牆：有水面，但沒有一個站得住的岸位拋得到，開工就回報，不走也不拋。 */
	@Test
	void waterWithNoShoreThatCanCastOnItSaysSo() {
		Shore s = new Shore();
		for (int dx = -2; dx <= 2; dx++) {
			for (int dz = -2; dz <= 2; dz++) {
				if (Math.max(Math.abs(dx), Math.abs(dz)) != 2) continue;
				s.c.block(POND.offset(dx, 1, dz), Blocks.STONE);
				s.c.block(POND.offset(dx, 2, dz), Blocks.STONE);
			}
		}
		s.start(1, 60);

		Event failed = s.finish(20);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=fish code=PATH_BLOCKED caught=0/1 "), failed.text());
		assertTrue(failed.text().contains("| no shore with a clear cast to nearby water"), failed.text());
		assertEquals(0, s.h.nav.started);
		assertTrue(s.c.sent.isEmpty());
	}
}
