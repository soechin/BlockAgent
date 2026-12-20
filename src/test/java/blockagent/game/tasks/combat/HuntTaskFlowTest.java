package blockagent.game.tasks.combat;

import blockagent.core.Event;
import blockagent.core.combat.Posture;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.fake.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link HuntTask} 不進遊戲從開工跑到結案：石地上一隻殭屍(撤退的案例是困難難度三隻；另有一個在深水裡游去打浮在水面的羊)，玩家拿著鐵劍。玩家照正式程式按的移動鍵、依原版的公式走動；
 * 殭屍沒有原版的 AI：追人、打人由 {@link FakeClient#chases} 照給的速度與距離做，被打中會照原版的力道擊退。世界、玩家與伺服器的回應由 {@link FakeClient} 提供，其餘都是正式程式。
 * <p>
 * 這裡驗走近與出劍的節奏、撿掉落物、被追時先出手、背後的第二隻只在撿東西時打到、困難難度撤退後甩開才結案、
 * 在深水裡游去打水面上的羊、驚慌亂跑的羊追上去補刀、目標在途中不見、牆與半磚擋路時的走法、看不到目標時走到牠旁邊一格、
 * 導航一趟趟沒到就停下時照有沒有走近決定繼續或結案，
 * 以及只收目標身旁、倒下後生成期限內的掉落物，看到掉落物卻一個都沒撿到、撿不到時到期結案。殭屍與羊沒有原版 AI，
 * 挖牆的代價是替身自訂的，tick 只代表替身。原版的怪、跳劈暴擊、岩漿與深水旁的地形、只打指定的目標由遊戲情境守
 * ({@code MeleeGameTest}、{@code MobCombatGameTest}、驗收題庫 {@code @combat})。
 */
class HuntTaskFlowTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	/** 殭屍每 tick 走的格數(速度屬性 0.23 的平方 × 0.98 ÷ 0.454)與打得到的水平距離(兩個包圍盒半寬 0.3 + 0.3 再加原版近戰的餘裕)。 */
	private static final double ZOMBIE_STEP = 0.114, ZOMBIE_REACH = 1.4;

	private static final class Field {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		final Zombie zombie;
		HuntTask task;
		/** 殭屍在伺服器上倒下的 tick 與位置；還沒倒下是 -1。 */
		long diedAt = -1;
		BlockPos diedPos;

		Field() {
			c.floor(-8, -8, 14, 8, 63, Blocks.STONE);
			c.give(0, Items.IRON_SWORD, 1);
			c.ticksPerBlock = 5;
			zombie = c.spawn(EntityTypes.ZOMBIE, 6.5, 64, 0.5);
			// 鐵劍一下 6 點加蓄滿的基礎 1 點，空手只有 1 點；殭屍 20 點血
			c.whenAttacked(zombie, held -> {
				zombie.setHealth(zombie.getHealth() - (held.is(Items.IRON_SWORD) ? 7 : 1));
				if (zombie.getHealth() > 0) return;
				diedAt = h.tick;
				diedPos = zombie.blockPosition();
				c.dropAt(new ItemStack(Items.ROTTEN_FLESH, 1), zombie.blockPosition());
				c.remove(zombie);
			});
		}

		void start() {
			task = new HuntTask(h.kit, zombie);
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

	@Test
	void walksUpStrikesAtTheSwordsPaceAndPicksUpTheDrop() {
		Field f = new Field();
		f.start();

		Event done = f.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=hunt target=Zombie killed=true picked=rotten_flesh:1 "), done.text());
		// 走到搆得到才出手；鐵劍攻擊速度 1.6，蓄滿約 12 tick 一下
		assertEquals(List.of("t18 attack zombie with iron_sword", "t30 attack zombie with iron_sword", "t42 attack zombie with iron_sword"), f.c.sent);
	}

	@Test
	void walkingTowardTheTargetFollowsTheVanillaWalkingSpeed() {
		Field f = new Field();
		f.start();

		f.h.ticks(11);

		// 原版走路：每 tick 加速 0.098、摩擦 0.546，速度趨近 0.098 × 0.546 / (1 − 0.546) = 0.1179(每 tick 走 0.2159 格)
		Vec3 v = f.c.player.getDeltaMovement();
		assertEquals(0.1179, v.x, 0.003);
		assertEquals(0.5, f.c.player.getZ(), 1e-9);
		assertTrue(f.c.player.getX() > 1.5 && f.c.player.getX() < 2.6, "x=" + f.c.player.getX());
		assertTrue(f.c.player.onGround());
	}

	@Test
	void aZombieThatComesAtThePlayerIsKilledBeforeItGetsAHitIn() {
		Field f = new Field();
		f.c.chases(f.zombie, ZOMBIE_STEP, ZOMBIE_REACH, 3, 20);
		f.start();

		Event done = f.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=hunt target=Zombie killed=true picked=rotten_flesh:1 hp=20/20 "), done.text());
		// 劍搆得比殭屍遠，每一下又把牠擊退：三下都在牠貼上來之前
		assertEquals(3, f.c.sent.size(), f.c.sent.toString());
		assertEquals(List.of(), f.c.hits);
	}

	@Test
	void aSecondZombieBehindOnlyLandsAHitWhileTheDropIsPickedUp() {
		Field f = new Field();
		f.c.chases(f.zombie, ZOMBIE_STEP, ZOMBIE_REACH, 3, 20);
		Zombie other = f.c.spawn(EntityTypes.ZOMBIE, -3.5, 64, 0.5);
		f.c.chases(other, ZOMBIE_STEP, ZOMBIE_REACH, 3, 20);
		f.start();

		Event done = f.finish(300);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=hunt target=Zombie killed=true picked=rotten_flesh:1 hp=17/20 "), done.text());
		assertEquals(List.of("t17 attack zombie with iron_sword", "t29 attack zombie with iron_sword", "t41 attack zombie with iron_sword"), f.c.sent);
		// 打的時候站位把兩隻都留在前方；目標死後走去撿掉落物，背後那隻追上來打到一下(牠追的是伺服器上晚兩 tick 的位置)
		assertEquals(List.of("t64 zombie hits 3.0"), f.c.hits);
		assertEquals(20, other.getHealth());
	}

	@Test
	void aWallInTheWayStopsTheWalk() {
		Field f = new Field();
		for (int z = -8; z <= 8; z++) {
			f.c.block(new net.minecraft.core.BlockPos(3, 64, z), Blocks.STONE);
			f.c.block(new net.minecraft.core.BlockPos(3, 65, z), Blocks.STONE);
		}
		f.start();

		f.h.ticks(60);

		// 玩家的包圍盒半寬 0.3，貼到牆(x=3)就停；沒有鎬子不會拿鐵劍硬鑿石牆，隔著牆也沒有出手
		assertTrue(f.c.player.getX() <= 2.7 + 1e-6, "x=" + f.c.player.getX());
		assertTrue(f.c.sent.isEmpty(), "隔著牆搆不到：" + f.c.sent);
	}

	@Test
	void aRowOfSlabsOnTheWayIsSteppedUpOntoWithoutJumping() {
		Field f = new Field();
		for (int z = -8; z <= 8; z++) {
			for (int x = 2; x <= 4; x++) f.c.block(new net.minecraft.core.BlockPos(x, 64, z), Blocks.STONE_SLAB);
		}
		f.start();
		boolean jumped = false;
		for (int i = 0; i < 20; i++) {
			f.h.tick();
			jumped |= f.c.mc.options.keyJump.isDown();
		}

		// 半格高的台階不用跳：原版站在地上撞到 0.6 格以內的高度就直接墊上去。站上去之後站位不再往前(docs/KNOWN_ISSUES.md R132)，這裡只看墊上去
		assertEquals(64.5, f.c.player.getY(), 1e-9);
		assertTrue(f.c.player.getX() > 1.4, "x=" + f.c.player.getX());
		assertTrue(f.c.player.onGround());
		assertFalse(jumped);
	}

	@Test
	void onHardItWithdrawsFromThreeZombiesAndEndsOnceItHasShakenThemOff() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		((ClientLevel.ClientLevelData) c.level.getLevelData()).setDifficulty(Difficulty.HARD);
		// 往後跑要 20 格以上才算甩掉：地板鋪大，虛空也在站位扣分的範圍外
		c.floor(-60, -30, 30, 30, 63, Blocks.STONE);
		c.give(0, Items.IRON_SWORD, 1);
		c.ticksPerBlock = 5;
		List<Zombie> zombies = new ArrayList<>();
		for (double z : new double[]{0.5, 2.5, -1.5}) {
			Zombie zombie = c.spawn(EntityTypes.ZOMBIE, 6.5, 64, z);
			c.chases(zombie, ZOMBIE_STEP, ZOMBIE_REACH, 3, 20);
			zombies.add(zombie);
		}
		HuntTask task = new HuntTask(h.kit, zombies.getFirst());
		assertTrue(h.start(task).isOk());

		for (int i = 0; i < 400 && h.runner.hasActiveTask(); i++) h.tick();

		assertFalse(h.runner.hasActiveTask(), task.progress());
		List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
		assertEquals(1, ended.size(), ended.toString());
		Event done = ended.getFirst();
		// 困難難度滿血也看勝算：三隻殭屍打不過，一刀都不砍就往後跑，甩開 20 格、好一陣子沒被看到才結案
		assertEquals("task_failed", done.type(), done.text());
		assertTrue(done.text().contains(" code=INTERRUPTED ") && done.text().contains("withdrew from an unsafe fight"), done.text());
		assertEquals(List.of(), c.sent);
		assertEquals(List.of(), c.hits);
		for (Zombie zombie : zombies) assertTrue(zombie.distanceTo(c.player) > Posture.HARD_CLEAR_RANGE, zombie.distanceTo(c.player) + " " + done.text());
	}

	@Test
	void inDeepWaterItSwimsToASheepOnTheSurfaceAndPicksUpTheMutton() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		// 四格深的池子，玩家浮在西邊的水裡，羊浮在東邊的水面上
		c.floor(-30, -30, 30, 30, 59, Blocks.STONE);
		for (int y = 60; y <= 63; y++) c.floor(-8, -4, 8, 4, y, Blocks.WATER);
		c.floor(-30, -30, 30, -5, 63, Blocks.STONE);
		c.floor(-30, 5, 30, 30, 63, Blocks.STONE);
		c.standAt(-3.5, 62.6, 0.5);
		c.give(0, Items.IRON_SWORD, 1);
		var sheep = c.spawn(EntityTypes.SHEEP, 3.5, 64, 0.5);
		c.whenAttacked(sheep, _ -> {
			sheep.setHealth(0);
			c.dropAt(new ItemStack(Items.MUTTON, 1), sheep.blockPosition());
			c.remove(sheep);
		});
		HuntTask task = new HuntTask(h.kit, sheep);
		assertTrue(h.start(task).isOk());
		double lowest = c.player.getY();
		for (int i = 0; i < 400 && h.runner.hasActiveTask(); i++) {
			h.tick();
			lowest = Math.min(lowest, c.player.getY());
		}

		assertFalse(h.runner.hasActiveTask());
		Event done = h.drain().stream().filter(e -> e.type().equals("task_done")).findFirst().orElseThrow();
		assertTrue(done.text().startsWith("task=hunt target=Sheep killed=true picked=mutton:1 "), done.text());
		assertEquals(List.of("t47 attack sheep with iron_sword"), c.sent);
		// 一路按著跳躍鍵踩水，沒有沉下去(水面在 63.89，池底在 60)
		assertTrue(lowest > 62.4, "lowest=" + lowest);
	}

	@Test
	void aSheepThatPanicsAfterTheFirstHitIsChasedDownAndFinished() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-30, -30, 30, 30, 63, Blocks.STONE);
		c.give(0, Items.IRON_SWORD, 1);
		c.ticksPerBlock = 5;
		var sheep = c.spawn(EntityTypes.SHEEP, 5.5, 64, 0.5);
		// 羊 8 點血，鐵劍一下 7 點：第一下之後驚慌亂跑(速度屬性 0.23 × 1.25，每 tick 0.178 格)
		c.panics(sheep, 0.2875 * 0.2875 * 0.98 / 0.454);
		List<Vec3> hitAt = new ArrayList<>();
		c.whenAttacked(sheep, held -> {
			hitAt.add(sheep.position());
			sheep.setHealth(sheep.getHealth() - 7);
			if (sheep.getHealth() > 0) return;
			c.dropAt(new ItemStack(Items.MUTTON, 1), sheep.blockPosition());
			c.remove(sheep);
		});
		HuntTask task = new HuntTask(h.kit, sheep);
		assertTrue(h.start(task).isOk());
		for (int i = 0; i < 400 && h.runner.hasActiveTask(); i++) h.tick();

		assertFalse(h.runner.hasActiveTask(), task.progress() + " sent=" + c.sent);
		Event done = h.drain().stream().filter(e -> e.type().equals("task_done")).findFirst().orElseThrow();
		assertTrue(done.text().startsWith("task=hunt target=Sheep killed=true picked=mutton:1 "), done.text());
		// 第二下是追上亂跑的羊之後才打到的
		assertEquals(2, hitAt.size(), c.sent.toString());
		assertTrue(hitAt.get(1).distanceTo(hitAt.get(0)) > 1, hitAt.toString());
	}

	/** 在 {@code x} 砌一道兩格高、整片場地寬的石牆。 */
	private static void wallAt(Field f, int x) {
		for (int z = -8; z <= 8; z++) {
			f.c.block(new BlockPos(x, 64, z), Blocks.STONE);
			f.c.block(new BlockPos(x, 65, z), Blocks.STONE);
		}
	}

	/** 看不到目標(中間隔著牆)時走到牠旁邊那一格就好，不要求站進牠那一格：那一格頭上常有樹葉，要挖才進得去。 */
	@Test
	void aHiddenTargetIsApproachedToTheCellBesideIt() {
		Field f = new Field();
		wallAt(f, 3);
		f.c.ticksPerBlock = -1;
		f.c.noPath = true;
		f.start();

		f.h.ticks(3);

		assertEquals(new Goal.Near(6, 64, 0, 1), f.h.nav.goal);
	}

	/**
	 * 目標在牆後看不到，導航每一趟都是搜尋預算用完、人沒有走近：連續 {@link HuntTask#MAX_STALLED_TRIPS} 趟沒有走近
	 * {@link HuntTask#MIN_TRIP_GAIN} 格就結案，回報導航交代的原因，不再每隔一下原地重算。
	 */
	@Test
	void walksThatNeverGetCloserEndTheHuntWithTheReason() {
		Field f = new Field();
		wallAt(f, 3);
		f.c.ticksPerBlock = -1;
		f.c.noPath = true;
		f.c.noPathBecause = NavOutcome.Reason.BUDGET_EXHAUSTED;
		f.start();

		Event failed = f.finish(200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=hunt code=PATH_BLOCKED target=Zombie "), failed.text());
		assertTrue(failed.text().contains("cannot get closer to Zombie at 6,64,0"), failed.text());
		assertTrue(failed.text().contains("budget_exhausted"), failed.text());
		assertEquals(HuntTask.MAX_STALLED_TRIPS, f.h.nav.started, "每一趟都沒走近");
		assertTrue(f.c.sent.isEmpty(), f.c.sent.toString());
	}

	/**
	 * 目標在牆後看不到，每一趟都用完預算，但前三趟各走近 2.5 格(像先安全靠近的部分路徑)：走近的那幾趟不算數，
	 * 之後原地不動的兩趟才結案。
	 */
	@Test
	void walksThatGetCloserKeepTheHuntGoing() {
		Field f = new Field();
		f.c.move(f.zombie, 13.5, 64, 0.5);
		wallAt(f, 12);
		f.c.ticksPerBlock = -1;
		f.c.noPath = true;
		f.c.noPathBecause = NavOutcome.Reason.BUDGET_EXHAUSTED;
		int[] seen = {0};
		f.c.eachTick(() -> {
			if (f.h.nav.started == seen[0]) return;
			seen[0] = f.h.nav.started;
			if (seen[0] <= 3) f.c.standAt(f.c.player.getX() + 2.5, 64, 0.5);
		});
		f.start();

		Event failed = f.finish(300);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("cannot get closer to Zombie at 13,64,0"), failed.text());
		assertEquals(3 + HuntTask.MAX_STALLED_TRIPS, f.h.nav.started, "走近的三趟加上沒走近的兩趟");
		assertTrue(f.c.sent.isEmpty(), f.c.sent.toString());
	}

	/** 走過去的途中目標從世界消失：回報目標不見了，沒有出手。 */
	@Test
	void aTargetThatDisappearsOnTheWayIsReportedAsGone() {
		Field f = new Field();
		f.start();
		f.h.ticks(10);
		f.c.remove(f.zombie);

		Event failed = f.finish(20);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=hunt code=NOT_FOUND target=Zombie "), failed.text());
		assertTrue(failed.text().contains("| target left view or died without a confirmed kill"), failed.text());
		assertTrue(f.c.sent.isEmpty(), "沒有出手：" + f.c.sent);
	}
	/** 地上這些掉落物裡，離玩家水平 2 格內的移到 {@code x} 那一側的另一頭(像被水流或別的玩家撥走)。 */
	private static void keepAway(Field f, Item item) {
		for (ItemEntity drop : f.c.level.getEntitiesOfClass(ItemEntity.class, new AABB(-8, 60, -8, 14, 70, 8), e -> e.getItem().is(item))) {
			if (Math.abs(drop.getX() - f.c.player.getX()) < 2 && Math.abs(drop.getZ() - f.c.player.getZ()) < 2) {
				f.c.move(drop, f.c.player.getX() < 6.5 ? 10.5 : 2.5, 64, drop.getZ());
			}
		}
	}

	/**
	 * 殭屍倒下的同時 4 格外多了一根骨頭(太遠，不是牠掉的)，倒下 25 tick 後牠身旁又多了一支箭(過了生成的期限 {@code Loot.SPAWN_TICKS})；
	 * 腐肉一開始撿不到、倒下 40 tick 後才撿得到。只撿腐肉，骨頭與箭都不去撿。
	 */
	@Test
	void onlyDropsBesideTheTargetRightAfterItDiesAreCollected() {
		Field f = new Field();
		f.c.eachTick(() -> {
			if (f.diedAt < 0) return;
			long since = f.h.tick - f.diedAt;
			if (since == 0) f.c.dropAt(new ItemStack(Items.BONE), f.diedPos.offset(0, 0, -4));
			if (since == 25) f.c.dropAt(new ItemStack(Items.ARROW), f.diedPos.offset(0, 0, 2));
			if (since < 40) keepAway(f, Items.ROTTEN_FLESH);
		});
		f.start();

		Event done = f.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=hunt target=Zombie killed=true picked=rotten_flesh:1 "), done.text());
		assertEquals(1, f.c.count(Items.ROTTEN_FLESH));
		assertEquals(0, f.c.count(Items.BONE) + f.c.count(Items.ARROW));
		assertEquals(2, f.c.dropsOnGround().size(), "骨頭與箭留在地上");
	}

	/** 殭屍掉的腐肉在玩家撿到前被別的東西拿走(別的玩家、漏斗)：看到了掉落物卻一個都沒撿到，照實回報。 */
	@Test
	void dropsSeenButNoneCollectedAreReported() {
		Field f = new Field();
		f.c.eachTick(() -> {
			if (f.diedAt < 0 || f.h.tick - f.diedAt != 3) return;
			for (ItemEntity drop : f.c.level.getEntitiesOfClass(ItemEntity.class, new AABB(-8, 60, -8, 14, 70, 8))) f.c.remove(drop);
		});
		f.start();

		Event failed = f.finish(400);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=hunt code=NOT_FOUND target=Zombie killed=true "), failed.text());
		assertTrue(failed.text().contains("| killed the target but picked up no keepable drops"), failed.text());
		assertEquals(0, f.c.count(Items.ROTTEN_FLESH));
	}

	/** 腐肉一直撿不到：倒下後 {@code PICKUP_TIMEOUT_TICKS}(160 tick)還有沒撿到的就結案，回報有掉落物撿不到。 */
	@Test
	void aDropThatCannotBePickedUpTimesOut() {
		Field f = new Field();
		f.c.eachTick(() -> {
			if (f.diedAt >= 0) keepAway(f, Items.ROTTEN_FLESH);
		});
		f.start();

		Event failed = f.finish(600);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=hunt code=PATH_BLOCKED target=Zombie killed=true "), failed.text());
		assertTrue(failed.text().contains("| killed the target but some drops could not be picked up"), failed.text());
		long since = f.h.tick - f.diedAt;
		assertTrue(since >= 160 && since <= 165, "倒下後 " + since + " tick 結案");
		assertEquals(1, f.c.dropsOnGround().size());
	}
}
