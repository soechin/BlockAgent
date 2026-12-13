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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link HuntTask} 打一隻拿弓的骷髏，不進遊戲從開工跑到結案：玩家拿鐵劍、副手拿盾，骷髏在 12 格外照原版的節奏拉弓放箭
 * ({@link FakeClient#archer})，照原版邊射邊走近、後退、橫移，箭照原版飛行、帶著隨機偏差(固定種子)，舉盾滿 5 tick 而且面對它才擋得住。
 * 地板鋪得夠大，讓虛空在站位扣分的 24 格外。
 * <p>
 * 這裡驗開闊地閃開第一箭、走廊裡閃不開時舉盾擋箭的決策。箭的命中範圍、舉盾放盾的延遲、使用物品時不減速與骷髏碰牆後的走法
 * 和原版不同，時間線只代表替身；hunt 從沒在遊戲裡打過骷髏，自衛時的閃箭與舉盾由遊戲情境 {@code shield}、{@code bow_duel} 守，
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
	void sidestepsTheFirstArrowInTheOpenAndKillsTheSkeleton() {
		Field f = new Field();
		f.start();

		Event done = f.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=hunt target=Skeleton killed=true picked=bone:1 "), done.text());
		// 第一箭在第 21 tick 放：骷髏拉弓時邊衝刺邊往斜前方跑，箭射向放箭當下的位置，飛到時已經跑開，沒有舉盾
		long swing = f.firstSwing();
		assertTrue(f.c.hits.stream().noneMatch(hit -> Long.parseLong(hit.substring(1, hit.indexOf(' '))) < swing), f.c.hits + " sent=" + f.c.sent);
		assertTrue(f.c.sent.stream().noneMatch(s -> s.contains("use_item shield") && Long.parseLong(s.substring(1, s.indexOf(' '))) < 21), f.c.sent.toString());
		// 骷髏被追近時邊射邊往側邊繞開
		assertTrue(Math.abs(f.skeleton.getZ() - 0.5) > 1, "z=" + f.skeleton.getZ());
	}

	@Test
	void raisesTheShieldWhereItCannotSidestepAndBlocksEveryArrow() {
		Field f = new Field();
		f.corridor();
		f.start();

		Event done = f.finish(400);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=hunt target=Skeleton killed=true picked=bone:1 hp=20/20 "), done.text());
		// 閃不開：骷髏拉到一半(10 tick)就舉盾，放箭前已經舉滿 5 tick，兩箭都擋下(骷髏先走近了一點，第一箭 t26 就到)
		assertTrue(f.c.sent.getFirst().startsWith("t11 use_item shield OFF_HAND"), f.c.sent.toString());
		assertEquals(List.of("t26 arrow blocked", "t83 arrow blocked"), f.c.hits);
	}
}
