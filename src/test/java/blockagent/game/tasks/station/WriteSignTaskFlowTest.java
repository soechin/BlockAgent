package blockagent.game.tasks.station;

import blockagent.core.Event;
import blockagent.core.result.ToolResult;
import blockagent.game.tasks.FakeClient;
import blockagent.game.tasks.TaskHarness;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StandingSignBlock;
import net.minecraft.world.level.block.WallSignBlock;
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
 * <p>
 * 這裡驗站著就寫得到的那面不走路、背面要先繞過去、打不開編輯畫面時不重按(右鍵送出時剛好被上蠟)、開工前檢查(上了蠟、牆上告示牌的背面)，
 * 伺服器沒確認文字就逾時、途中告示牌被拆、那一面沒有站位或走不到、主手拿蜂巢先換到空格。
 * 別人正在編輯要有另一個在旁邊的玩家(原版 {@code SignBlockEntity.tick} 找不到編輯者就清掉)，替身只有一個玩家，不做。
 * 繞到背面的 tick 是替身的走法。放下時自動開的編輯畫面、去掉格式碼與別人的告示牌拒寫由遊戲情境 {@code write_sign_and_book} 守。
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
	void aSignWaxedJustAsItIsUsedDoesNotOpen() {
		Post p = new Post();
		assertTrue(WriteSignTask.start(p.h.kit, p.h.runner, p.c.mc, SIGN, SignTextSlot.FRONT, "Welcome", false).isOk());
		p.h.tick();
		// 右鍵送出的同一 tick 有人替它上了蠟：伺服器的方塊實體改了，同步給客戶端(原版 setWaxed 之後 sendBlockUpdated)
		p.sign.setWaxed(true);
		((SignBlockEntity) p.c.level.getBlockEntity(SIGN)).setWaxed(true);

		Event failed = p.finish(100);

		// 原版 SignBlock.useWithoutItem：上了蠟的伺服器不開編輯畫面；任務等不到畫面就失敗，不重按
		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().contains("| the sign did not open for editing | hint=it may be waxed, or someone else is editing it"), failed.text());
		assertEquals(List.of("t1 use air on 3, 64, 0 west"), p.c.sent);
		assertEquals(List.of("", "", "", ""), lines(p.sign, SignTextSlot.FRONT));
	}

	@Test
	void aWaxedSignIsRefusedBeforeStarting() {
		Post p = new Post();
		p.sign.setWaxed(true);
		((SignBlockEntity) p.c.level.getBlockEntity(SIGN)).setWaxed(true);

		ToolResult r = WriteSignTask.start(p.h.kit, p.h.runner, p.c.mc, SIGN, SignTextSlot.FRONT, "Welcome", false);

		// 客戶端看得到上了蠟(原版的方塊實體資料帶著 is_waxed)：開工前就擋下，不走路、不按
		assertTrue(r.text().startsWith("ERR INVALID_ARGUMENT pos=3,64,0 side=front block=oak_sign | this sign is waxed and can no longer be edited | "), r.text());
		assertFalse(p.h.runner.hasActiveTask());
		assertEquals(List.of(), p.c.sent);
	}

	/** 牆上的告示牌只有正面：要寫背面在開工前就回參數錯誤，不走路、什麼都不送。 */
	@Test
	void theBackOfAWallSignIsRefusedBeforeStarting() {
		TaskHarness h = new TaskHarness();
		FakeClient c = new FakeClient(h);
		c.floor(-6, -6, 8, 6, 63, Blocks.STONE);
		c.block(SIGN.east(), Blocks.STONE);
		// 掛在東邊那塊石頭的西面，正面朝西(朝著玩家)
		var state = Blocks.OAK_WALL_SIGN.defaultBlockState().setValue(WallSignBlock.FACING, Direction.WEST);
		SignBlockEntity sign = c.sign(SIGN, state);
		h.kit.tracker.markOwned(SIGN, state);

		ToolResult r = WriteSignTask.start(h.kit, h.runner, c.mc, SIGN, SignTextSlot.BACK, "Welcome", false);

		assertTrue(r.text().startsWith("ERR INVALID_ARGUMENT pos=3,64,0 side=back block=oak_wall_sign | a wall sign only shows its front | "), r.text());
		assertFalse(h.runner.hasActiveTask());
		assertEquals(0, h.nav.started);
		assertEquals(List.of(), c.sent);
		assertEquals(List.of("", "", "", ""), lines(sign, SignTextSlot.BACK));
	}

	/** 編輯畫面開了、文字送出後伺服器一直沒同步回來(來回超過 2 秒)：等滿 {@code TEXT_SAVED}(40 tick)以逾時結案，不重送。 */
	@Test
	void textTheServerNeverConfirmsTimesOut() {
		Post p = new Post();
		p.c.eachTick(() -> {
			if (p.c.mc.gui.screen() instanceof AbstractSignEditScreen) p.c.serverDelay = 100;
		});

		Event failed = p.write(SignTextSlot.FRONT, "Welcome", 200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=write_sign code=TIMEOUT pos=3,64,0 side=front phase=confirm "), failed.text());
		assertTrue(failed.text().contains("| the server did not confirm the new text | hint=inspect_area at the sign to check"), failed.text());
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t4 sign_update 3, 64, 0 front [Welcome, , , ]"), p.c.sent, "只送一次");
		assertEquals(44, p.h.tick, "第 4 tick 送出，等 40 tick");
	}

	/**
	 * 文字送出後、伺服器收到之前告示牌被拆掉(兩邊都已經是空氣)：伺服器那一格已經不是告示牌，不改字也不送內容回來，
	 * 任務照常結案。
	 */
	@Test
	void aSignBrokenAfterTheTextIsSentEndsTheTask() {
		Post p = new Post();
		p.c.eachTick(() -> {
			if (p.c.sent.stream().anyMatch(op -> op.contains("sign_update")) && p.c.serverBlock(SIGN).is(Blocks.OAK_SIGN)) {
				p.c.block(SIGN, Blocks.AIR);
			}
		});

		Event ended = p.write(SignTextSlot.FRONT, "Welcome", 200);

		assertEquals("task_failed", ended.type(), ended.text());
		assertTrue(ended.text().startsWith("task=write_sign code="), ended.text());
		assertEquals(1, p.c.sent.stream().filter(op -> op.contains("sign_update")).count(), "只送一次：" + p.c.sent);
		assertTrue(p.c.serverBlock(SIGN).isAir());
	}

	/** 繞去背面的路上告示牌被拆了：不再走、不再按，以告示牌不見了結案。 */
	@Test
	void aSignBrokenOnTheWayEndsTheTask() {
		Post p = new Post();
		p.c.eachTick(() -> {
			if (p.h.tick == 8) p.c.serverSets(SIGN, Blocks.AIR.defaultBlockState());
		});

		Event failed = p.write(SignTextSlot.BACK, "Welcome", 200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=write_sign code=NOT_FOUND pos=3,64,0 side=back phase=walk "), failed.text());
		assertTrue(failed.text().contains("| the sign is gone"), failed.text());
		assertEquals(8, p.h.tick, "拆掉的那一 tick 就停");
		assertEquals(List.of(), p.c.sent);
	}

	/** 背面那一側一圈都是牆，沒有站得住又碰得到的格子：不走路，直接回沒有站位。 */
	@Test
	void noSpotToStandOnThatSideIsReported() {
		Post p = new Post();
		for (BlockPos q : BlockPos.betweenClosed(4, 64, -4, 7, 66, 4)) p.c.block(q, Blocks.STONE);

		Event failed = p.write(SignTextSlot.BACK, "Welcome", 200);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=write_sign code=PATH_BLOCKED pos=3,64,0 side=back phase=start "), failed.text());
		assertTrue(failed.text().contains("| no spot to stand on the back side of the sign | hint=clear a standing spot in front of that side"), failed.text());
		assertEquals(0, p.h.nav.started);
		assertEquals(List.of(), p.c.sent);
	}

	/** 背面有站位但導航找不到路：走不到那一面就失敗，什麼都不按。 */
	@Test
	void aSideThatCannotBeReachedIsReported() {
		Post p = new Post();
		p.c.noPath = true;

		Event failed = p.write(SignTextSlot.BACK, "Welcome", 300);

		assertEquals("task_failed", failed.type(), failed.text());
		assertTrue(failed.text().startsWith("task=write_sign code=PATH_BLOCKED pos=3,64,0 side=back phase=walk "), failed.text());
		assertTrue(failed.text().contains("| could not reach the back side of the sign"), failed.text());
		assertEquals(1, p.h.nav.started);
		assertEquals(List.of(), p.c.sent);
	}

	/** 主手拿著蜂巢(原版會改成替告示牌上蠟)：先換到空格，空手按開編輯畫面。 */
	@Test
	void honeycombInTheMainHandIsPutAwayBeforeOpening() {
		Post p = new Post();
		p.c.give(0, Items.HONEYCOMB, 4);

		Event done = p.write(SignTextSlot.FRONT, "Welcome", 100);

		assertEquals("task_done", done.type(), done.text());
		assertEquals(List.of("t1 use air on 3, 64, 0 west", "t4 sign_update 3, 64, 0 front [Welcome, , , ]"), p.c.sent, "空手按");
		assertFalse(p.sign.isWaxed(), "沒有被蜂巢上蠟");
		assertEquals(4, p.c.player.getInventory().getItem(0).getCount(), "蜂巢留在原格");
		assertEquals(List.of("Welcome", "", "", ""), lines(p.sign, SignTextSlot.FRONT));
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
			return finish(limit);
		}

		Event finish(int limit) {
			for (int i = 0; i < limit && h.runner.hasActiveTask(); i++) h.tick();
			assertFalse(h.runner.hasActiveTask(), "sent=" + c.sent);
			return h.drain().stream().filter(e -> e.type().startsWith("task_") && !e.type().equals("task_progress")).findFirst().orElseThrow();
		}
	}
}
