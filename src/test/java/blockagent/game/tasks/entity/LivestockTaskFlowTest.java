package blockagent.game.tasks.entity;

import blockagent.core.Event;
import blockagent.core.entity.HerdPlan;
import blockagent.game.tasks.FakeClient;
import blockagent.game.scan.Pens;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceGateBlock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link LivestockTask} 不進遊戲從開工跑到結案：草地上一圈柵欄圍出 3×3 的畜欄，西側中間是柵欄門，裡面兩隻羊，
 * 玩家拿著剪刀站在欄外。世界、玩家、羊、掉落物與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 * <p>
 * 這裡驗剪毛時進出門的順序與停在門外、宰殺的跳劈節奏與留下的數量、門開著時溜出去的回報 {@code escaped}。
 * 羊不會自己動、沒有繁殖與橫掃，剪毛與受傷的反應由測試給，tick 只代表替身；原版動物 AI、繁殖、橫掃不傷留下的動物、L 形畜欄、
 * 被傳送走後走回來由驗收題庫 {@code @livestock} 守。
 */
class LivestockTaskFlowTest {
	private static final BlockPos GATE = new BlockPos(3, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static Item wool() {
		return Items.WOOL.white();
	}

	private static final class Yard {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		final List<Sheep> flock = new ArrayList<>();
		LivestockTask task;

		Yard() {
			c.floor(-8, -8, 12, 8, 63, Blocks.GRASS_BLOCK);
			for (BlockPos p : BlockPos.betweenClosed(3, 64, -2, 7, 64, 2)) {
				boolean edge = p.getX() == 3 || p.getX() == 7 || p.getZ() == -2 || p.getZ() == 2;
				if (edge) c.block(p, p.equals(GATE) ? Blocks.OAK_FENCE_GATE : Blocks.OAK_FENCE);
			}
			c.give(0, Items.SHEARS, 1);
			c.ticksPerBlock = 5;
			sheep(5.5, -0.5);
			sheep(5.5, 1.5);
		}

		/** 一隻照原版規則被剪的羊：還有毛就剪掉，在牠那一格掉一塊羊毛。 */
		void sheep(double x, double z) {
			Sheep sheep = c.spawn(EntityTypes.SHEEP, x, 64, z);
			flock.add(sheep);
			c.whenUsed(sheep, held -> {
				if (!held.is(Items.SHEARS) || sheep.isSheared()) return;
				sheep.setSheared(true);
				c.dropAt(new ItemStack(wool(), 1), sheep.blockPosition());
			});
		}

		void start(LivestockTask.Action action, int wanted, int keep) {
			var located = Pens.locate(c.level, HerdPlan.Pen.between(4, 64, -1, 6, 64, 1));
			Pens.Pen pen = Pens.inspect(c.level, located.pen(), c.player.blockPosition());
			task = new LivestockTask(h.kit, c.level, "minecraft:sheep", pen, action, wanted, keep,
				null, null, false, LivestockTask.animalsInside(c.mc, pen));
			assertTrue(h.start(task).isOk());
		}

		boolean gateOpen() {
			return c.serverBlock(GATE).getValue(FenceGateBlock.OPEN);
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
	void entersThroughTheGateShearsBothSheepAndClosesTheGateBehind() {
		Yard y = new Yard();
		y.start(LivestockTask.Action.SHEAR, 2, 0);

		Event done = y.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=livestock action=shear target=sheep sheared=2/2 phase=exit sheared=2 requested=2 picked=white_wool:2 "), done.text());
		// 開門進去、關門、剪兩隻、開門出來、關門
		assertEquals(List.of("t10 use shears on 3, 64, 0 west", "t26 use shears on 3, 64, 0 up", "t29 interact sheep with shears",
			"t50 interact sheep with shears", "t71 use shears on 3, 64, 0 east", "t86 use shears on 3, 64, 0 up"), y.c.sent);
		assertFalse(y.gateOpen());
		assertEquals(2, y.c.count(wool()));
		assertEquals(new BlockPos(2, 64, 0), y.c.player.blockPosition());
	}

	@Test
	void cullJumpsForACriticalHitAndKeepsTheRest() {
		Yard y = new Yard();
		y.c.give(0, Items.STONE_SWORD, 1);
		for (Sheep sheep : y.flock) {
			y.c.whenAttacked(sheep, _ -> {
				sheep.setHealth(sheep.getHealth() - 5);
				if (sheep.getHealth() > 0) return;
				y.c.dropAt(new ItemStack(Items.MUTTON, 1), sheep.blockPosition());
				y.c.remove(sheep);
			});
		}
		y.start(LivestockTask.Action.CULL, 1, 1);

		Event done = y.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=livestock action=cull target=sheep killed=1/1 phase=exit killed=1 requested=1 picked=mutton:1 adults_left=1 "), done.text());
		List<String> hits = y.c.sent.stream().filter(line -> line.contains(" attack ")).toList();
		// 兩下之間隔著落地、等石劍的蓄力(攻擊速度 1.6，約 12 tick)、再起跳到開始下墜
		assertEquals(List.of("t36 attack sheep with stone_sword", "t55 attack sheep with stone_sword"), hits);
		assertFalse(y.gateOpen());
		assertEquals(1, y.flock.stream().filter(Sheep::isAlive).count());
	}

	@Test
	void aSheepThatSlipsOutWhileTheGateIsOpenIsReportedAsEscaped() {
		Yard y = new Yard();
		Sheep runner = y.flock.get(1);
		y.c.eachTick(() -> {
			if (y.gateOpen() && runner.getX() > 3) y.c.move(runner, runner.getX() - 0.5, 64, 0.5);
		});
		y.start(LivestockTask.Action.SHEAR, 2, 0);

		Event done = y.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=livestock action=shear target=sheep sheared=1/2 "), done.text());
		assertTrue(done.text().contains(" escaped=1 stopped=no_more_to_shear "), done.text());
		assertFalse(runner.isSheared());
		assertFalse(y.gateOpen());
	}
}
