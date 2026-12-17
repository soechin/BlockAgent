package blockagent.game.tasks.entity;

import blockagent.game.Fmt;
import blockagent.core.Event;
import blockagent.core.entity.HerdPlan;
import blockagent.game.tasks.FakeClient;
import blockagent.game.scan.Pens;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.minecraft.core.Direction;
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
 * 這裡驗剪毛時進出門的順序與停在門外、宰殺的跳劈節奏與留下的數量、門開著時溜出去的回報 {@code escaped}，
 * 以及繁殖以伺服器的愛心確認餵成(還在冷卻的沒有愛心就略過、第一隻沒了就不配)；
 * 開工就在欄裡時不碰門、收工從裡面關門，出了門後被接手不再進出，一隻都沒剪到照樣關門以失敗結案，
 * 羊毛飛出柵欄撿不到時回報 {@code drops_left}。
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
				if (edge) c.block(p, p.equals(GATE) ? Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.FACING, Direction.WEST)
					: Blocks.OAK_FENCE.defaultBlockState());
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
			start(action, wanted, keep, false);
		}

		/** {@code inside}：開工時玩家已經在畜欄裡。 */
		void start(LivestockTask.Action action, int wanted, int keep, boolean inside) {
			var located = Pens.locate(c.level, HerdPlan.Pen.between(4, 64, -1, 6, 64, 1));
			Pens.Pen pen = Pens.inspect(c.level, located.pen(), c.player.blockPosition());
			task = new LivestockTask(h.kit, c.level, "minecraft:sheep", pen, action, wanted, keep,
				null, null, inside, LivestockTask.animalsInside(c.mc, pen));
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
		// 貼上門板開門進去、關門、剪兩隻、貼上門板開門出來、關門(貼著門板點，射線落在門的頂面)
		assertEquals(List.of("t16 use shears on 3, 64, 0 up", "t26 use shears on 3, 64, 0 up", "t29 interact sheep with shears",
			"t50 interact sheep with shears", "t75 use shears on 3, 64, 0 up", "t85 use shears on 3, 64, 0 up"), y.c.sent);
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
	 * 出欄時門內那格一直有羊(劇本每 tick 把牠放回格子中央，代表不肯讓開的動物)：人看著門中央往前擠，擠進牠和門板之間才開門，
	 * 出門時人在牠前面，不會把牠推出門(R84，gametest 看過人從門側邊開門、把通道上的牛推出去)。
	 */
	@Test
	void aSheepSittingInTheInnerDoorwayCellIsPassedInFrontOfAndStaysInside() {
		Yard y = new Yard();
		Sheep sitter = y.flock.get(1);
		y.c.eachTick(() -> {
			if (y.flock.stream().allMatch(Sheep::isSheared)) y.c.move(sitter, 4.5, 64, 0.5);
		});
		y.start(LivestockTask.Action.SHEAR, 2, 0);

		Event done = y.finish(600);

		assertEquals("task_done", done.type(), done.text());
		assertFalse(done.text().contains("escaped="), done.text());
		assertTrue(sitter.getX() > 4, "羊應留在欄裡：" + sitter.position());
		assertEquals(new BlockPos(2, 64, 0), y.c.player.blockPosition());
		assertFalse(y.gateOpen());
	}

	/**
	 * 一塊羊毛彈到東邊柵欄的柱頂靠外側，只有站在旁邊那格中央附近撿得到：導航一進那格的西緣就停(導航以格子判斷到了)，
	 * 人自己對正那格中央才撿得到；伺服器撿起的結果晚 2 tick 才傳回來，等到了才算撿到，不在導航一停就記成 drops_left
	 * (R84，gametest 看過走到旁邊那格後柱頂的羊毛被記成漏撿)。
	 */
	@Test
	void woolOnAFencePostIsPickedFromTheMiddleOfTheCellBesideIt() {
		Yard y = new Yard();
		y.c.pickupDelay = 2;
		// 羊靠著東邊柵欄；人在門內那格(4, 0)就搆得到牠，站在那裡撿不到柵欄柱頂的羊毛，要走過去撿
		Sheep sheep = y.flock.get(0);
		y.c.move(sheep, 6.2, 64, 0.5);
		y.c.whenUsed(sheep, held -> {
			if (!held.is(Items.SHEARS) || sheep.isSheared()) return;
			sheep.setSheared(true);
			// 停在柱頂靠外側(柵欄高 1.5 格，柱子 x 7.375–7.625，掉落物寬 0.25)
			y.c.dropAt(new ItemStack(wool(), 1), new Vec3(7.7, 65.5, 0.5));
			// 去撿的那一趟停在 (6, 0) 那格的西緣：從這裡撿不到
			y.c.walkArrives(2, 6.02, 64, 0.5);
		});
		y.c.eachTick(() -> {
			if (y.c.count(wool()) == 2) y.c.walkAlongRoute();
		});
		y.start(LivestockTask.Action.SHEAR, 2, 0);

		Event done = y.finish(600);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" picked=white_wool:2 "), done.text());
		assertFalse(done.text().contains("drops_left="), done.text());
		assertEquals(2, y.c.count(wool()));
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
		assertTrue(done.text().contains(" escaped=1 escaped_animals=sheep@" + Fmt.pos(runner.blockPosition()) + " "), done.text());
		assertTrue(done.text().contains(" stopped=no_more_to_shear hint=") && done.text().contains("herd can bring them back"), done.text());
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
		assertEquals(List.of("t16 use wheat on 3, 64, 0 up", "t26 use wheat on 3, 64, 0 up", "t29 interact sheep with wheat", "t32 interact sheep with wheat",
			"t39 use wheat on 3, 64, 0 up", "t49 use wheat on 3, 64, 0 up"), y.c.sent);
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
		assertEquals(List.of("t16 use wheat on 3, 64, 0 up", "t26 use wheat on 3, 64, 0 up", "t29 interact sheep with wheat", "t32 interact sheep with wheat",
			"t56 use wheat on 3, 64, 0 up", "t66 use wheat on 3, 64, 0 up"), y.c.sent);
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
		assertEquals(List.of("t16 use wheat on 3, 64, 0 up", "t26 use wheat on 3, 64, 0 up", "t29 interact sheep with wheat",
			"t36 use wheat on 3, 64, 0 up", "t46 use wheat on 3, 64, 0 up"), y.c.sent);
		assertEquals(3, y.c.count(Items.WHEAT));
		assertTrue(second.isAlive());
	}
	/** 開工時人已經在畜欄裡、門開著：開工時不碰門，先剪完兩隻，收工時才從裡面把門關上，人留在欄裡。 */
	@Test
	void startingInsideThePenShearsFirstAndOnlyClosesTheGateFromInside() {
		Yard y = new Yard();
		y.c.block(GATE, y.c.serverBlock(GATE).setValue(FenceGateBlock.OPEN, true));
		y.c.standAt(4.5, 64, 0.5);
		y.start(LivestockTask.Action.SHEAR, 2, 0, true);

		Event done = y.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" sheared=2 requested=2 picked=white_wool:2 "), done.text());
		List<String> gate = y.c.sent.stream().filter(op -> op.contains("on 3, 64, 0")).toList();
		assertEquals(1, gate.size(), "只在收工時關一次門：" + y.c.sent);
		List<String> shears = y.c.sent.stream().filter(op -> op.contains("interact sheep")).toList();
		assertTrue(y.c.sent.indexOf(gate.getFirst()) > y.c.sent.indexOf(shears.getLast()), "剪完才關門：" + y.c.sent);
		assertFalse(y.gateOpen());
		BlockPos at = y.c.player.blockPosition();
		assertTrue(at.getX() >= 4 && at.getX() <= 6 && Math.abs(at.getZ()) <= 1, "人還在欄裡：" + at);
	}

	/**
	 * 剪完出了門、關門那一下剛送出就被反射接手，接手期間伺服器關好了門：交還後人在外面、門關著，不再進出，直接結案。
	 * 收工時「人在欄外、門關著就不出門」那個判斷拿掉也一樣過：{@code PenDoor.cross} 已經在那一側時只關門，門關著就什麼都不做。
	 */
	@Test
	void aTakeoverAfterLeavingDoesNotGoThroughTheGateAgain() {
		Yard y = new Yard();
		y.start(LivestockTask.Action.SHEAR, 2, 0);
		for (int i = 0; i < 400 && y.c.sent.stream().filter(op -> op.contains("on 3, 64, 0")).count() < 4; i++) y.h.tick();
		assertTrue(y.h.runner.hasActiveTask(), "關門那一下剛送出，還沒結案");
		y.h.reflexBegins(blockagent.core.body.Channel.ALL);
		y.h.ticks(20);
		assertFalse(y.gateOpen(), "伺服器在接手期間關好了門");
		int before = y.c.sent.size();
		y.h.reflexEnds();

		Event done = y.finish(100);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" sheared=2 requested=2 "), done.text());
		assertEquals(before, y.c.sent.size(), "交還後沒有再開門：" + y.c.sent);
		assertFalse(y.gateOpen());
	}

	/** 進了畜欄後兩隻羊都被別人剪掉了：一隻都沒剪到，照樣出來關門，以失敗結案。 */
	@Test
	void shearingNoneEndsAsAFailureAfterClosingTheGate() {
		Yard y = new Yard();
		y.c.eachTick(() -> {
			if (y.c.sent.stream().filter(op -> op.contains("on 3, 64, 0")).count() >= 2) y.flock.forEach(sheep -> sheep.setSheared(true));
		});
		y.start(LivestockTask.Action.SHEAR, 2, 0);

		Event failed = y.finish(400);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("code=PATH_BLOCKED"), failed.text());
		assertTrue(failed.text().contains("| sheared none; sheared=0 requested=2 "), failed.text());
		assertTrue(y.c.sent.stream().noneMatch(op -> op.contains("interact")), y.c.sent.toString());
		assertFalse(y.gateOpen());
		assertEquals(new BlockPos(2, 64, 0), y.c.player.blockPosition());
	}

	/** 一隻羊的羊毛噴過柵欄、落在欄外兩格處：從欄裡撿不到，不繞出去追，回報 {@code drops_left} 與那一格。 */
	@Test
	void woolThatFliesOverTheFenceIsReportedAsDropsLeft() {
		Yard y = new Yard();
		Sheep over = y.flock.get(1);
		y.c.whenUsed(over, held -> {
			if (!held.is(Items.SHEARS) || over.isSheared()) return;
			over.setSheared(true);
			y.c.dropAt(new ItemStack(wool(), 1), new BlockPos(5, 64, 3));
		});
		y.start(LivestockTask.Action.SHEAR, 2, 0);

		Event done = y.finish(600);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().contains(" sheared=2 requested=2 picked=white_wool:1 "), done.text());
		assertTrue(done.text().contains(" drops_left=5,64,3"), done.text());
		assertEquals(List.of(new BlockPos(5, 64, 3)), y.c.dropsOnGround());
		assertFalse(y.gateOpen());
	}

	/**
	 * 伺服器不理對羊按右鍵(領地插件)：兩隻羊都沒被剪、沒有羊毛。任務以客戶端接受這一下就算剪了，現在回報 {@code sheared=2/2}
	 * (同一行的 {@code unsheared=2} 才是對的)，是 docs/REVIEW.md R159，這裡不驗回報。
	 */
	@Test
	void sheepTheServerWillNotLetBeShornKeepTheirWool() {
		Yard y = new Yard();
		for (Sheep sheep : y.flock) y.c.refuseUses(sheep);
		y.start(LivestockTask.Action.SHEAR, 2, 0);

		y.finish(600);

		assertTrue(y.flock.stream().noneMatch(Sheep::isSheared));
		assertEquals(0, y.c.count(wool()));
	}
}
