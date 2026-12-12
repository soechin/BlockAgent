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

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link HerdTask} 不進遊戲從開工跑到結案：草地上一個 5×5 的圍欄(柵欄圍一圈、西側一個柵欄門)，羊在圍欄外，玩家拿著小麥。
 * 羊沒有原版的 AI：看到玩家手上的小麥就照給的速度跟過來({@link FakeClient#tempted})，被柵欄擋住會繞過門。
 * 世界、玩家與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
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

		Yard() {
			c.floor(-20, -8, 12, 8, 63, Blocks.GRASS_BLOCK);
			for (BlockPos p : BlockPos.betweenClosed(3, 64, -3, 9, 64, 3)) {
				boolean edge = p.getX() == 3 || p.getX() == 9 || p.getZ() == -3 || p.getZ() == 3;
				if (edge) c.block(p, p.equals(GATE) ? Blocks.OAK_FENCE_GATE : Blocks.OAK_FENCE);
			}
			c.give(0, Items.WHEAT, 4);
			c.ticksPerBlock = 5;
		}

		/** 一隻羊；{@code step} 是牠跟著小麥每 tick 走的格數，0 是不理會食物。 */
		Sheep sheep(double x, double z, double step) {
			Sheep sheep = c.spawn(EntityTypes.SHEEP, x, 64, z);
			flock.add(sheep);
			if (step > 0) c.tempted(sheep, held -> held.is(Items.WHEAT), step);
			return sheep;
		}

		void start(int count) {
			var located = Pens.locate(c.level, HerdPlan.Pen.between(4, 64, -2, 8, 64, 2));
			pen = Pens.inspect(c.level, located.pen(), c.player.blockPosition());
			var survey = HerdTask.survey(c.mc, "minecraft:sheep", pen, Set.of());
			task = new HerdTask(h.kit, c.level, "minecraft:sheep", pen, HerdTask.Method.FOOD, HerdTask.lure(survey.candidates().getFirst()), count, false,
				survey.penned());
			assertTrue(h.start(task).isOk());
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
		assertEquals(List.of("t9 use wheat on 3, 64, 0 west", "t71 use wheat on 3, 64, 0 east", "t143 use air on 3, 64, 0 up", "t158 use air on 3, 64, 0 up"),
			y.c.sent);
		assertEquals(2, y.inside());
		assertFalse(y.gateOpen());
	}

	@Test
	void stopsAndWaitsForASheepThatWalksSlowly() {
		Yard y = new Yard();
		Sheep slow = y.sheep(-4.5, 0.5, 0.04);
		y.sheep(-5.5, 2.5, SHEEP_STEP);
		double[] farthest = {0};
		y.c.eachTick(() -> {
			if (y.task != null && y.task.progress().contains("phase=deliver")) farthest[0] = Math.max(farthest[0], slow.distanceTo(y.c.player));
		});
		y.start(2);

		Event done = y.finish(900);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" brought=2 requested=2 inside=2 "), done.text());
		// 玩家走得比牠快五倍：不等的話牠會落到食物吸引的範圍(10 格)外
		assertTrue(farthest[0] < 10, "帶隊時最遠離牠 " + farthest[0] + " 格");
		assertEquals(2, y.inside());
		assertFalse(y.gateOpen());
	}

	@Test
	void aSheepThatIgnoresTheFoodIsReportedAsFallenBehind() {
		Yard y = new Yard();
		y.sheep(-4.5, 0.5, SHEEP_STEP);
		y.sheep(-5.5, 2.5, 0);
		y.start(2);

		Event done = y.finish(1500);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" brought=1 requested=2 inside=1 lost=fell_behind:1 stopped=no_more_animals "), done.text());
		assertEquals(1, y.inside());
		assertFalse(y.gateOpen());
	}
}
