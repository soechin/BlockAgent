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
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link LivestockTask} 不進遊戲從開工跑到結案：草地上一圈柵欄圍出 3×3 的畜欄，西側中間是柵欄門，裡面兩隻羊，
 * 玩家拿著剪刀站在欄外。世界、玩家、羊、掉落物與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 * <p>
 * 這裡驗剪毛時進出門的順序與停在門外、宰殺的跳劈節奏與留下的數量、門開著時溜出去的回報 {@code escaped}，
 * 以及繁殖以伺服器的愛心確認餵成(還在冷卻的沒有愛心就略過、第一隻沒了就不配)。
 * 羊不會自己動、沒有求偶，剪毛、受傷與餵食的反應(愛心見 {@link FakeClient#loveHearts})由測試給，tick 只代表替身；
 * 沒有生出幼崽(只影響回報的 {@code babies_left})。原版動物 AI、求偶生出幼崽、L 形畜欄、被傳送走後走回來由驗收題庫 {@code @livestock} 守。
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

		/** 拿小麥餵還在求偶冷卻外的羊：伺服器吃掉一個小麥、廣播愛心；{@code cooling} 裡的羊吃不下(原版 {@code canFallInLove} 不成立，小麥不扣、沒有愛心)。 */
		void breedable(java.util.Set<Sheep> cooling) {
			for (Sheep sheep : flock) {
				c.whenUsed(sheep, held -> {
					if (!held.is(Items.WHEAT) || cooling.contains(sheep)) return;
					c.player.getMainHandItem().shrink(1);
					c.loveHearts(sheep);
				});
			}
		}

		void startBreeding(int pairs) {
			var located = Pens.locate(c.level, HerdPlan.Pen.between(4, 64, -1, 6, 64, 1));
			Pens.Pen pen = Pens.inspect(c.level, located.pen(), c.player.blockPosition());
			task = new LivestockTask(h.kit, c.level, "minecraft:sheep", pen, LivestockTask.Action.BREED, pairs, 0,
				null, s -> s.is(Items.WHEAT), false, LivestockTask.animalsInside(c.mc, pen));
			assertTrue(h.start(task).isOk());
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
		// 每一下都是跳起來往下掉時的暴擊，原版不橫掃：留下的那隻沒受傷
		assertTrue(y.c.swept.isEmpty(), y.c.swept.toString());
		assertTrue(y.flock.stream().filter(Sheep::isAlive).allMatch(s -> s.getHealth() == s.getMaxHealth()));
		assertFalse(y.gateOpen());
		assertEquals(1, y.flock.stream().filter(Sheep::isAlive).count());
	}

	/**
	 * 出欄時門內那格一直有羊(劇本每 tick 把牠放回去，代表不肯讓開的動物)：人被牠頂到門旁的柵欄上，往前擠滿期限後以 PATH_BLOCKED 結案。
	 * 羊不在門格裡，行動記錄的 gate_blocked 靠 animals_touching 才看得出是動物擋住，而不是單純卡在柵欄。
	 */
	@Test
	void aSheepThatWillNotLeaveTheInnerDoorwayCellIsLoggedAsTouching(@TempDir Path logs) throws IOException {
		Yard y = new Yard();
		Sheep blocker = y.flock.get(1);
		y.c.eachTick(() -> {
			if (y.flock.stream().allMatch(Sheep::isSheared)) y.c.move(blocker, 4.5, 64, 0.5);
		});
		y.h.kit.log.open(logs);
		y.start(LivestockTask.Action.SHEAR, 2, 0);

		Event done = y.finish(600);

		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("code=PATH_BLOCKED") && done.text().contains("phase=exit"), done.text());
		List<String> blocked = Files.readAllLines(y.h.kit.log.file()).stream().filter(l -> l.contains("\"gate_blocked\"")).toList();
		assertEquals(1, blocked.size(), blocked.toString());
		assertTrue(blocked.get(0).contains("stage\\u003dpush") && blocked.get(0).contains("animals_in_gate\\u003d0")
			&& blocked.get(0).contains("animals_touching\\u003d1"), blocked.get(0));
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

	@Test
	void feedsBothSheepAndCountsThePairOnTheLoveHearts() {
		Yard y = new Yard();
		y.c.give(0, Items.WHEAT, 4);
		y.breedable(java.util.Set.of());
		y.startBreeding(1);

		Event done = y.finish(400);

		// 伺服器回了愛心才算餵成；兩隻都餵成就是一對，出欄關門
		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=livestock action=breed target=sheep pairs=1/1 phase=exit pairs=1 requested=1 adults_left=2 babies_left=0 "), done.text());
		assertEquals(List.of("t10 use wheat on 3, 64, 0 west", "t26 use wheat on 3, 64, 0 up", "t29 interact sheep with wheat", "t32 interact sheep with wheat",
			"t35 use wheat on 3, 64, 0 east", "t50 use wheat on 3, 64, 0 up"), y.c.sent);
		assertEquals(2, y.c.count(Items.WHEAT));
		assertFalse(y.gateOpen());
	}

	@Test
	void aSheepStillCoolingDownGivesNoHeartsAndIsSkipped() {
		Yard y = new Yard();
		y.c.give(0, Items.WHEAT, 4);
		y.breedable(java.util.Set.of(y.flock.get(1)));
		y.startBreeding(1);

		Event done = y.finish(600);

		// 第二隻吃不下：客戶端照樣回報這一下被接受，但等了 20 tick 沒有愛心就算 not_ready；找不到別的配偶，這一對作罷
		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().startsWith("task=livestock code=PATH_BLOCKED action=breed target=sheep pairs=0/1 phase=exit "), done.text());
		assertTrue(done.text().contains("| bred no pairs; pairs=0 requested=1 fed=1 adults_left=2 babies_left=0 skipped=not_ready:1 stopped=no_mate_ready | "), done.text());
		assertEquals(List.of("t10 use wheat on 3, 64, 0 west", "t26 use wheat on 3, 64, 0 up", "t29 interact sheep with wheat", "t32 interact sheep with wheat",
			"t52 use wheat on 3, 64, 0 east", "t67 use wheat on 3, 64, 0 up"), y.c.sent);
		assertEquals(3, y.c.count(Items.WHEAT));
	}

	@Test
	void whenTheFirstMateIsGoneBeforeTheSecondIsFedThePairIsDropped() {
		Yard y = new Yard();
		y.c.give(0, Items.WHEAT, 4);
		Sheep first = y.flock.get(0), second = y.flock.get(1);
		y.breedable(java.util.Set.of());
		// 第一隻吃下小麥、冒出愛心之後馬上被別人殺掉
		y.c.whenUsed(first, held -> {
			if (!held.is(Items.WHEAT)) return;
			y.c.player.getMainHandItem().shrink(1);
			y.c.loveHearts(first);
			y.c.remove(first);
		});
		y.startBreeding(1);

		Event done = y.finish(600);

		// 剩一隻成年的配不成對：不再餵第二隻，出欄
		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains("| bred no pairs; pairs=0 requested=1 fed=1 adults_left=1 babies_left=0 stopped=no_more_adults | "), done.text());
		assertEquals(List.of("t10 use wheat on 3, 64, 0 west", "t26 use wheat on 3, 64, 0 up", "t29 interact sheep with wheat",
			"t32 use wheat on 3, 64, 0 east", "t47 use wheat on 3, 64, 0 up"), y.c.sent);
		assertEquals(3, y.c.count(Items.WHEAT));
		assertTrue(second.isAlive());
	}
}
