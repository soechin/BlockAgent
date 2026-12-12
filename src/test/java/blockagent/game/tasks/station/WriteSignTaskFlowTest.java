package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StandingSignBlock;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignTextSlot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真正的 {@link WriteSignTask} 不進遊戲從開工跑到結案：石地上一塊自己的橡木告示牌，正面朝西(朝著玩家)。
 * 編輯畫面由伺服器開、文字由伺服器改(見 {@link FakeClient#sign})。
 */
class WriteSignTaskFlowTest {
	private static final BlockPos SIGN = new BlockPos(3, 64, 0);

	@BeforeAll
	static void boot() {
		blockagent.Vanilla.boot();
	}

	@AfterEach
	void release() {
		FakeClient.release();
	}

	@Test
	void writesTheFrontFromWhereItStandsWrappingALongLine() {
		Post p = new Post();

		Event done = p.write(SignTextSlot.FRONT, "Iron vein at 120,16,-40", 100);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=write_sign pos=3,64,0 side=front phase=confirm "), done.text());
		assertTrue(done.text().startsWith("task=write_sign pos=3,64,0 side=front phase=confirm lines=2 wrapped=true "),
			"一行寫不下，在字詞間折成兩行；位置與哪一面只寫一次：" + done.text());
		// 伺服器開正面的編輯畫面，填好關掉就送出(原版 AbstractSignEditScreen.removed)；伺服器收下後同步回來才結案
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t4 sign_update 3, 64, 0 front [Iron vein at, 120,16,-40, , ]"), p.c.sent);
		assertEquals(List.of("Iron vein at", "120,16,-40", "", ""), lines(p.sign, SignTextSlot.FRONT));
		assertEquals(lines(p.sign, SignTextSlot.FRONT), lines((SignBlockEntity) p.c.level.getBlockEntity(SIGN), SignTextSlot.FRONT), "客戶端看到同樣的字");
		assertNull(p.c.mc.gui.screen(), "編輯畫面關掉了");
	}

	@Test
	void walksAroundToTheBackBeforeWritingIt() {
		Post p = new Post();

		Event done = p.write(SignTextSlot.BACK, "Welcome", 100);

		assertEquals("task_done", done.type(), done.text());
		assertTrue(done.text().startsWith("task=write_sign pos=3,64,0 side=back phase=confirm "), done.text());
		assertEquals(1, p.h.nav.started, "先繞到背面");
		// 伺服器照玩家站在哪一面開背面(原版 getSlotPlayerIsFacing)
		assertEquals(List.of("t17 use air on 3, 64, 0 up", "t20 sign_update 3, 64, 0 back [Welcome, , , ]"), p.c.sent);
		assertEquals(List.of("Welcome", "", "", ""), lines(p.sign, SignTextSlot.BACK));
		assertEquals(List.of("", "", "", ""), lines(p.sign, SignTextSlot.FRONT), "正面不變");
	}

	@Test
	void aSignSomeoneElseIsEditingDoesNotOpen() {
		Post p = new Post();
		p.sign.setAllowedPlayerEditor(java.util.UUID.randomUUID());

		Event failed = p.write(SignTextSlot.FRONT, "Welcome", 100);

		// 原版 SignBlock.useWithoutItem：別人正在編輯時伺服器不開編輯畫面
		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("| the sign did not open for editing | hint=it may be waxed, or someone else is editing it"), failed.text());
		assertEquals(List.of("t1 use air on 3, 64, 0 west"), p.c.sent);
		assertEquals(List.of("", "", "", ""), lines(p.sign, SignTextSlot.FRONT));
	}

	private static List<String> lines(SignBlockEntity sign, SignTextSlot side) {
		return sign.getText(side).getMessages(false).stream().map(Component::getString).toList();
	}

	private static final class Post {
		final TaskHarness h = new TaskHarness();
		final FakeClient c = new FakeClient(h);
		final SignBlockEntity sign;

		Post() {
			c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
			// 轉向 4(90°)：正面朝西
			var state = Blocks.OAK_SIGN.defaultBlockState().setValue(StandingSignBlock.ROTATION, 4);
			sign = c.sign(SIGN, state);
			h.kit.tracker.markOwned(SIGN, state);
			c.ticksPerBlock = 5;
		}

		Event write(SignTextSlot side, String text, int limit) {
			assertTrue(WriteSignTask.start(h.kit, h.runner, c.mc, SIGN, side, text, false).isOk());
			for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), "sent=" + c.sent);
			return h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		}
	}
}
