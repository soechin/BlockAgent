package blockagent.game.reflex;

import blockagent.core.Event;
import blockagent.core.Session;
import blockagent.core.combat.Posture;
import blockagent.fake.FakeClient;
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

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 撤退反射對上一直跟著射的骷髏：接上正式的 {@link Reflexes} 與 {@link FakeClient}(骷髏照原版節奏拉弓放箭、吃飽會回血)。
 * 骷髏被一道牆擋住時看不到自己，可是牠還拉著弓、往自己走，一重新看到就放箭。
 */
class RetreatFlowTest {
	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void aBlockedSkeletonDoesNotEndTheRetreat() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-40, -40, 40, 40, 63, Blocks.STONE);
		// 骷髏與玩家之間一道牆，玩家往旁邊跑幾步就躲到牆後
		for (int x = -6; x <= 6; x++) for (int y = 64; y <= 66; y++) c.block(new BlockPos(x, y, 2), Blocks.STONE);
		c.ticksPerBlock = 4;
		c.player.setHealth(9);
		c.player.getFoodData().setFoodLevel(20);
		c.player.getFoodData().setSaturation(20);
		Skeleton skeleton = c.spawn(EntityTypes.SKELETON, 0.5, 64, -9.5);
		skeleton.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.BOW));
		c.archer(skeleton, 40);
		Reflexes reflexes = new Reflexes(h.kit, h.runner, new Session(), () -> false, List.of());
		h.afterTasks = () -> reflexes.tick(c.mc);

		long lastSeen = Long.MIN_VALUE;
		List<Long> handbacks = new ArrayList<>();
		List<String> trace = new ArrayList<>();
		for (int i = 0; i < 600 && c.player.getHealth() > 0; i++) {
			h.tick();
			boolean sees = skeleton.hasLineOfSight(c.player);
			if (sees) lastSeen = h.tick;
			trace.add("t" + h.tick + " " + reflexes.active() + " hp=" + c.player.getHealth() + " d=" + Math.round(skeleton.distanceTo(c.player))
				+ (sees ? " seen" : ""));
			for (Event e : h.drain()) {
				if (!e.text().contains("reflex=retreat") || !e.text().contains("result=recovered")) continue;
				trace.add("  " + e.text());
				assertTrue(h.tick - lastSeen > Posture.SHOOTER_CLEAR_TICKS,
					"骷髏 " + (h.tick - lastSeen) + " tick 前還看得到自己(還拉著弓)就以 recovered 交回：\n" + String.join("\n", trace));
				handbacks.add(h.tick);
			}
		}
		for (String hit : c.hits) {
			long at = Long.parseLong(hit.substring(1, hit.indexOf(' ')));
			assertTrue(handbacks.stream().noneMatch(t -> t <= at && at - t <= Posture.SHOOTER_CLEAR_TICKS),
				"撤退交回後 " + Posture.SHOOTER_CLEAR_TICKS + " tick 內就中箭：" + hit + " 交回於 " + handbacks + "\n" + String.join("\n", trace));
		}
	}
}
