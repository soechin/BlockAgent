package blockagent.game.tasks.combat;

import blockagent.core.Event;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link HuntTask} 打一隻拿弓的骷髏，不進遊戲從開工跑到結案：玩家拿鐵劍、副手拿盾，骷髏在 12 格外照原版的節奏拉弓放箭
 * ({@link FakeClient#archer})，照原版邊射邊走近、後退、橫移，箭照原版飛行、帶著隨機偏差(固定種子)，舉盾滿 5 tick 而且面對它才擋得住。
 * 地板鋪得夠大，讓虛空在站位扣分的 24 格外。
 * 伺服器上的玩家位置、視角與舉盾都晚 {@link FakeClient#serverDelay} 到，骷髏瞄的、箭打的、盾擋的都是伺服器上的玩家。
 * <p>
 * 這裡驗開闊地閃開第一箭(戰術紀錄有 {@code dodge_arrow}、結案時滿血)、第二輪來不及閃時舉盾擋下，以及走廊裡閃不開時骷髏拉到一半就舉盾、
 * 一箭都沒挨。固定種子下走廊的第一箭自己射偏(箭剛射出時命中範圍不外擴)，所以走廊只驗得到舉盾的時機與第二箭被擋。
 * 骷髏沒有原版其餘的 AI(換目標、躲陽光)；hunt 從沒在遊戲裡打過骷髏，自衛時的閃箭與舉盾由遊戲情境 {@code shield}、{@code bow_duel} 守，
 * hunt 用弓與弩見 {@code RangedGameTest}。
 */
class RangedHuntFlowTest {
	/** 骷髏一般難度射完到再拉弓的 tick 數({@code AbstractSkeleton.getAttackInterval})。 */
	private static final int SKELETON_INTERVAL = 40;

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	private static final class Field {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		final Skeleton skeleton;
		HuntTask task;

		Field() {
			c.floor(-30, -30, 45, 30, 63, Blocks.STONE);
			c.give(0, Items.IRON_SWORD, 1);
			c.give(40, Items.SHIELD, 1);
			c.ticksPerBlock = 5;
			skeleton = c.spawn(EntityTypes.SKELETON, 12.5, 64, 0.5);
			skeleton.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BOW));
			c.archer(skeleton, SKELETON_INTERVAL);
			// 鐵劍一下 7 點，骷髏 20 點血
			c.whenAttacked(skeleton, held -> {
				skeleton.setHealth(skeleton.getHealth() - (held.is(Items.IRON_SWORD) ? 7 : 1));
				if (skeleton.getHealth() > 0) return;
				c.dropAt(new ItemStack(Items.BONE, 1), skeleton.blockPosition());
				c.remove(skeleton);
			});
		}

		/** 一格寬、兩格高的石牆走廊沿 x 軸把玩家和骷髏夾在中間：往側邊閃不開。 */
		void corridor() {
			for (int x = -3; x <= 16; x++) {
				for (int y = 64; y <= 65; y++) {
					c.block(new BlockPos(x, y, -1), Blocks.STONE);
					c.block(new BlockPos(x, y, 1), Blocks.STONE);
				}
			}
		}

		void start() {
			task = new HuntTask(h.kit, skeleton);
			assertTrue(h.start(task).isOk());
		}

		Event finish(int limit) {
			for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), "任務應在 " + limit + " tick 內結案：" + task.progress() + " sent=" + c.sent);
			List<Event> ended = h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).toList();
			assertEquals(1, ended.size(), "結案只回報一次");
			return ended.get(0);
		}

		/** 第一次揮劍的 tick。 */
		long firstSwing() {
			return c.sent.stream().filter(s -> s.contains(" attack skeleton ")).mapToLong(s -> Long.parseLong(s.substring(1, s.indexOf(' ')))).min()
				.orElseThrow();
		}
	}

	@Test
	void sidestepsTheFirstArrowInTheOpenAndKillsTheSkeleton(@TempDir Path logs) throws IOException {
		Field f = new Field();
		f.h.kit.log.open(logs);
		f.start();

		Event done = f.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=hunt target=Skeleton killed=true picked=bone:1 hp=20/20 "), done.text());
		// 第一箭在第 21 tick 放：骷髏拉弓時邊衝刺邊往斜前方跑，箭射向伺服器上的位置，飛到時已經跑開，沒有舉盾
		String log = Files.readString(f.h.kit.log.file());
		assertTrue(log.contains("skeleton：dodge_arrow"), log);
		assertTrue(f.c.sent.stream().noneMatch(s -> s.contains("use_item shield") && Long.parseLong(s.substring(1, s.indexOf(' '))) < 21), f.c.sent.toString());
		// 第二輪貼近了閃不開：拉到第 12 tick(t74)舉盾，伺服器 t77 收到、t82 舉滿 5 tick，正好是放箭的那一刻，t84 擋下
		assertTrue(f.c.sent.contains("t74 use_item shield OFF_HAND"), f.c.sent.toString());
		assertEquals(List.of("t84 skeleton arrow blocked"), f.c.hits);
		// 骷髏被追近時邊射邊往側邊繞開
		assertTrue(Math.abs(f.skeleton.getZ() - 0.5) > 1, "z=" + f.skeleton.getZ());
	}

	@Test
	void raisesTheShieldWhereItCannotSidestepAndTakesNoArrow() {
		Field f = new Field();
		f.corridor();
		f.start();

		Event done = f.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=hunt target=Skeleton killed=true picked=bone:1 hp=20/20 "), done.text());
		// 閃不開：骷髏拉到一半(10 tick)就舉盾，伺服器 t14 收到、t19 舉滿 5 tick，比 t21 放箭早；那一箭自己射偏，第二輪的 t84 擋下
		assertTrue(f.c.sent.getFirst().startsWith("t11 use_item shield OFF_HAND"), f.c.sent.toString());
		assertEquals(List.of("t84 skeleton arrow blocked"), f.c.hits);
	}
}
