package blockagent.game.tasks.move;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import blockagent.core.Event;
import blockagent.core.nav.Goal;
import blockagent.core.result.ToolResult;
import blockagent.game.nav.Goals;
import blockagent.game.nav.NavTrace;
import blockagent.game.nav.OwnNav;
import blockagent.game.nav.PathPolicy;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import blockagent.Vanilla;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 省略 y 的 goto 用正式導航跑完整段流程：先照只看水平的目標走，走近後由 {@link LandingSpots} 選層、換成落腳格再走。
 * 同一張地圖(地表下面有一間走得進去的地下室)另給指定 y 的對照。
 */
class GotoColumnFlowTest {
	private static final int SURFACE = 64;
	private static final int CELLAR = 58;

	@BeforeAll
	static void boot() {
		Vanilla.boot();
	}

	/** 接上正式導航的任務骨架。 */
	private static final class Rig implements AutoCloseable {
		final TaskHarness h;
		final FakeClient fc;
		OwnNav nav;

		Rig() {
			h = new TaskHarness((claims, body, hands, guard, tracker, log) -> {
				nav = new OwnNav(this::policy, () -> false, () -> tickNow(), claims, body, hands, guard, tracker, log,
					_ -> false, _ -> { }, new NavTrace(null));
				return nav;
			});
			fc = new FakeClient(h);
			h.afterTasks = () -> {
				nav.sync();
				nav.tick(fc.mc);
				h.kit.hands.commit(fc.mc);
			};
		}

		private long tickNow() {
			return h.tick;
		}

		/** 與正式程式相同：導航照執行中的任務宣告的要求走；這張地圖沒有不准墊腳的格子，也不准順手拆方塊。 */
		private PathPolicy policy() {
			return new PathPolicy(h.runner.runningPolicy().path().get(), (_, _, _) -> false, (_, _, _, _) -> false,
				List.of(), Map.of(), List.of(), false);
		}

		/** 跑到任務結案，回傳結案事件的類型與內容。 */
		String runToEnd(int maxTicks) {
			for (int i = 0; i < maxTicks && h.runner.current() != null; i++) h.tick();
			if (h.runner.current() != null) return "still running at " + fc.player.blockPosition().toShortString();
			List<Event> ended = h.drain().stream().filter(e -> e.type().equals("task_done") || e.type().equals("task_failed")).toList();
			return ended.isEmpty() ? "no end event" : ended.get(0).type() + " " + ended.get(0).text();
		}

		@Override
		public void close() {
			FakeClient.release();
		}
	}

	/** 地表(腳在 y=64)下面一間地下室(腳在 y=58)，起點旁有階梯下去，地下室在目標正下方。 */
	private static void surfaceOverCellar(FakeClient fc) {
		fc.floor(-4, -6, 40, 6, 63, Blocks.STONE);
		fc.floor(2, -2, 36, 2, 57, Blocks.STONE);
		// 階梯：x=3..8 每格降一階，z=0 那一排
		for (int i = 0; i <= 5; i++) {
			int x = 3 + i;
			fc.block(new BlockPos(x, 63, 0), Blocks.AIR);
			fc.block(new BlockPos(x, 62 - i, 0), Blocks.STONE);
		}
	}

	@Test
	void columnGoalLandsOnTheLayerThePlayerIsOn() {
		try (Rig r = new Rig()) {
			surfaceOverCellar(r.fc);
			r.fc.standAt(0.5, SURFACE, 2.5);
			ToolResult started = r.h.start(new GotoTask(r.h.kit, "goto", new Goal.NearColumn(30, 0, 1), "30,~,0", 30, null, 0));
			assertTrue(started.isOk(), started.text());
			String end = r.runToEnd(1200);

			assertTrue(end.contains("arrived=30,~,0") && end.contains("layer_y=" + SURFACE), end);
			assertEquals(SURFACE, r.fc.player.blockPosition().getY(), "留在地表，不鑽進地下室");
			assertTrue(Math.abs(r.fc.player.getX() - 30.5) <= 2.0, "x=" + r.fc.player.getX());
		}
	}

	@Test
	void givenHeightGoesDownTheStairs() {
		try (Rig r = new Rig()) {
			surfaceOverCellar(r.fc);
			r.fc.standAt(0.5, SURFACE, 2.5);
			BlockPos target = new BlockPos(30, CELLAR, 0);
			ToolResult started = r.h.start(new GotoTask(r.h.kit, "goto", Goals.near(target, 1), "30,58,0", target));
			assertTrue(started.isOk(), started.text());
			String end = r.runToEnd(1200);

			assertTrue(end.contains("arrived=30,58,0"), end);
			assertEquals(CELLAR, r.fc.player.blockPosition().getY(), "指定高度要走到地下室那一層");
			assertEquals(Blocks.STONE, r.fc.level.getBlockState(new BlockPos(30, 63, 0)).getBlock(), "有階梯就不鑿穿地板");
		}
	}

	/** 從地下室出發、省略 y：選的是地下室這一層，不爬上地表。 */
	@Test
	void columnGoalFromTheCellarStaysInTheCellar() {
		try (Rig r = new Rig()) {
			surfaceOverCellar(r.fc);
			r.fc.standAt(12.5, CELLAR, 0.5);
			ToolResult started = r.h.start(new GotoTask(r.h.kit, "goto", new Goal.NearColumn(30, 0, 1), "30,~,0", 30, null, 0));
			assertTrue(started.isOk(), started.text());
			String end = r.runToEnd(1200);

			assertTrue(end.contains("arrived=30,~,0") && end.contains("layer_y=" + CELLAR), end);
			assertEquals(CELLAR, r.fc.player.blockPosition().getY());
		}
	}

	/** 目標那幾欄整欄沒有方塊(確認是虛空)：回報到不了，人留在地上，不往外走也不猜落點。 */
	@Test
	void columnOverTheVoidIsRefusedWithoutGuessingASpot() {
		try (Rig r = new Rig()) {
			r.fc.floor(-4, -6, 20, 6, 63, Blocks.STONE);
			r.fc.standAt(0.5, SURFACE, 0.5);
			Goal.NearColumn goal = new Goal.NearColumn(30, 0, 1);
			assertTrue(GotoTask.overVoid(goal, GotoTask.columns(r.fc.level)), "工具層會先擋下這種目標");
			ToolResult started = r.h.start(new GotoTask(r.h.kit, "goto", goal, "30,~,0", 30, null, 0));
			assertTrue(started.isOk(), started.text());
			String end = r.runToEnd(1200);

			assertTrue(end.startsWith("task_failed") && end.contains("PATH_BLOCKED"), end);
			assertEquals(SURFACE, r.fc.player.blockPosition().getY(), "人還在地上");
			assertTrue(r.fc.player.getX() <= 20.9, "沒有走出地面：x=" + r.fc.player.getX());
		}
	}
}
