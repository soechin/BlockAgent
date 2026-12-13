package blockagent.game.tasks.gather;

import blockagent.core.Event;
import blockagent.core.items.ItemMatcher;
import blockagent.core.world.TunnelPlanner;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link DigTunnelTask} 不進遊戲跑：實心石頭裡，玩家拿著石鎬站在挖好的一格裡往東挖水平礦道。
 * 世界、玩家、導航與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 * <p>
 * 這裡驗直接走不進下一格時改交給導航的後備：導航挖開走進去，或導航到不了、再頂一次仍進不去就失敗；頂完時人在半空就先等落地再結案。
 * 擋住的是規劃後才出現在原本空著的格子裡的方塊(要挖的清單裡沒有它)；落差走不到這段：落腳處下面是空的在規劃時就停下回報 {@code gap_at}，
 * 下半磚這種矮一點的地板在人還有一半踩在原地時就算走到了。
 * 導航走到的 tick 只代表替身(沒有 Baritone 算路的時間)，真的導航接手由 {@code dig_tunnel_gravel_after_planning} 守；挖掘、落沙回填、岩漿與水、火把、礦脈與被接管由 {@code TaskGameTest} 的 {@code dig_tunnel_*} 情境守。
 */
class DigTunnelTaskFlowTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static final class Mine {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		DigTunnelTask task;

		Mine() {
			for (int y = 60; y <= 67; y++) c.floor(-4, -4, 12, 4, y, Blocks.STONE);
			open(0);
			c.give(0, Items.STONE_PICKAXE, 1);
			c.ticksPerBlock = 5;
		}

		/** 挖開 x 那一格的腳與頭(礦道高 2 格)。 */
		void open(int x) {
			c.block(new BlockPos(x, 64, 0), Blocks.AIR);
			c.block(new BlockPos(x, 65, 0), Blocks.AIR);
		}

		void start(int steps) {
			task = new DigTunnelTask(h.kit, TunnelPlanner.Mode.FLAT, TunnelPlanner.Dir.EAST, steps, 0, Set.of(), ItemMatcher.ANY);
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

	/**
	 * 下一格開工前就挖開了(接著挖舊礦道)，規劃完後上面的礫石掉進頭部那格：這一步要挖的清單是空的，直接往前頂被擋住，
	 * 頂滿 {@code DIRECT_ENTER_TICKS}(40)改交給導航；導航照路徑規則挖開礫石(石鎬不是礫石的工具，空手速度 1 / 0.6 / 30，18 下)再走進去。
	 */
	@Test
	void gravelThatFallsIntoTheOpenedCellAfterPlanningIsHandedToTheNavigation() {
		Mine m = new Mine();
		m.open(1);
		m.start(1);
		m.h.tick();
		m.c.block(new BlockPos(1, 65, 0), Blocks.GRAVEL);

		Event done = m.finish(200);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=dig_tunnel mode=flat dug=1/1 "), done.text());
		assertEquals(1, m.h.nav.started, "改交給導航一次");
		assertEquals(List.of("t42 start_break 1, 65, 0", "t60 stop_break 1, 65, 0"), m.c.sent, "直接頂滿 40 tick 才交給導航");
		assertEquals(64, m.h.tick, "導航挖開、走進去用了 22 tick，在 NAV_ENTER_TICKS(120)內");
	}

	/**
	 * 同上，但擋住的是別人放的方塊：導航照規矩不拆，找不到路就停下，{@code WalkTo} 再等 40 tick 判定到不了；
	 * 再直接往前頂 40 tick，人在地上不必等落地({@code LANDING_TICKS} 用 0)，第 120 tick 以 {@code PATH_BLOCKED} 結案。
	 */
	@Test
	void aBlockSomeoneElsePutInTheOpenedCellEndsTheStepAfterTheNavigationGivesUp() {
		Mine m = new Mine();
		m.open(1);
		m.start(1);
		m.h.tick();
		m.c.serverSets(new BlockPos(1, 65, 0), Blocks.COBBLESTONE.defaultBlockState());

		Event done = m.finish(300);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().startsWith("task=dig_tunnel code=PATH_BLOCKED mode=flat dug=0/1 "), done.text());
		assertTrue(done.text().contains("| could not step into 1,64,0 "), done.text());
		assertEquals(1, m.h.nav.started);
		assertTrue(m.c.sent.isEmpty(), "別人的方塊不挖：" + m.c.sent);
		assertEquals(120, m.h.tick);
	}

	/** 同上，往前頂的最後一 tick(第 119 tick)人跳了起來：礦道只有 2 格高，頭撞到頂，第 122 tick 落地，等落地用了 2 tick 才結案。 */
	@Test
	void aJumpInTheTunnelAsThePushEndsIsWaitedOutBeforeGivingUp() {
		Mine m = new Mine();
		jumpAsThePushEnds(m);

		Event done = m.finish(300);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("| could not step into 1,64,0 "), done.text());
		assertTrue(m.c.player.onGround());
		assertEquals(122, m.h.tick, "跳起來的那 3 tick 裡有 2 tick 落在等落地這一段");
	}

	/** 同上，但人頭上還有 2 格空間：整個跳躍 12 tick，第 131 tick 落地才結案，等落地用了 11 tick，在 {@code LANDING_TICKS}(20)內。 */
	@Test
	void aFullJumpAsThePushEndsIsWaitedOutBeforeGivingUp() {
		Mine m = new Mine();
		m.c.block(new BlockPos(0, 66, 0), Blocks.AIR);
		m.c.block(new BlockPos(0, 67, 0), Blocks.AIR);
		jumpAsThePushEnds(m);

		Event done = m.finish(300);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("| could not step into 1,64,0 "), done.text());
		assertTrue(m.c.player.onGround());
		assertEquals(131, m.h.tick);
	}

	/** 別人在挖開的下一格放了方塊(導航放棄、再往前頂 40 tick)，頂到最後一 tick 時玩家起跳。 */
	private static void jumpAsThePushEnds(Mine m) {
		m.open(1);
		m.start(1);
		m.h.tick();
		m.c.serverSets(new BlockPos(1, 65, 0), Blocks.COBBLESTONE.defaultBlockState());
		m.c.eachTick(() -> {
			if (m.h.tick == 119) m.c.player.jumpFromGround();
		});
	}

	/**
	 * 伺服器 8 tick 才回、而且不讓挖腳那一格：玩家在 ack 到之前就走進去了，石頭被放回來。任務現在照預測以 {@code dug=1/1} 結案，
	 * 是 docs/REVIEW.md R156，這裡不驗回報，只驗那一格在兩邊最後都是石頭。
	 */
	@Test
	void aStepTheServerPutsBackAfterThePlayerWalkedInIsStillStone() {
		Mine m = new Mine();
		m.c.serverDelay = 8;
		BlockPos feet = new BlockPos(1, 64, 0);
		m.c.refuse(feet);
		m.start(1);

		m.finish(300);
		m.h.ticks(m.c.serverDelay);

		assertTrue(m.c.serverBlock(feet).is(Blocks.STONE));
		assertTrue(m.c.clientBlock(feet).is(Blocks.STONE));
	}

	/**
	 * 每一步插一支火把，第一支點下去的下一個 tick 反射接手、再下一個 tick 交還，伺服器 8 tick 後拒絕：任務回來時
	 * {@code torchIfDue} 看到客戶端預測的火把就算插好，現在回報 {@code torches_placed=2}，是 docs/REVIEW.md R154，
	 * 這裡不驗回報，只驗兩支火把各點一次、第一格在兩邊最後都沒有火把、第二格在伺服器上有。
	 * 替身沒有光照引擎(亮度一律 0)，所以每一步都夠暗。
	 */
	@Test
	void aTorchTheServerRefusesDuringATakeoverIsNotOnTheServer() {
		Mine m = new Mine();
		m.c.give(1, Items.TORCH, 8);
		m.c.serverDelay = 8;
		BlockPos first = new BlockPos(1, 64, 0), second = new BlockPos(2, 64, 0);
		m.c.refuse(first.below());
		long[] lit = {-1};
		m.c.eachTick(() -> {
			if (lit[0] < 0 && m.c.sent.stream().anyMatch(op -> op.contains("use torch"))) lit[0] = m.h.tick;
			if (lit[0] >= 0 && m.h.tick == lit[0] + 1) m.h.reflexBegins(blockagent.core.body.Channel.ALL);
			if (lit[0] >= 0 && m.h.tick == lit[0] + 2) m.h.reflexEnds();
		});
		m.task = new DigTunnelTask(m.h.kit, TunnelPlanner.Mode.FLAT, TunnelPlanner.Dir.EAST, 2, 1, Set.of(), ItemMatcher.ANY);
		assertTrue(m.h.start(m.task).isOk());

		m.finish(600);
		m.h.ticks(m.c.serverDelay);

		assertEquals(2, m.c.sent.stream().filter(op -> op.contains("use torch")).count(), m.c.sent.toString());
		assertTrue(m.c.serverBlock(first).isAir());
		assertTrue(m.c.clientBlock(first).isAir());
		assertTrue(m.c.serverBlock(second).is(Blocks.TORCH));
	}
}
