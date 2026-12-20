package blockagent.game.scan;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 觀察摘要的共用格式(docs/SPEC.md S3.1)。時間的切點和倒數在 CoreLogicTest(DayClock)。 */
class ObservationTest {
	@Test
	void formatsMobPositionsWithBabyFlag() {
		String out = Observation.formatMobPositions(List.of(
			new Observation.MobEntry(55, 28, 110, -89, false),
			new Observation.MobEntry(57, 28, 110, -90, true)
		));
		assertEquals("55@28,110,-89;57@28,110,-90:baby", out);
	}

	@Test
	void formatsVillagerJobsWithLevelOnlyForRealJobs() {
		String out = Observation.formatVillagerJobs(List.of(
			new Observation.VillagerJob(131, "nitwit", 1),
			new Observation.VillagerJob(134, "farmer", 2),
			new Observation.VillagerJob(135, "none", 1)
		));
		assertEquals("131:nitwit,134:farmer/2,135:none", out);
	}

	@Test
	void shortTextIsUnchanged() {
		assertEquals("a=1\nb=2", Observation.truncate(new StringBuilder("a=1\nb=2"), 0, "hint"));
	}

	@Test
	void hiddenEntriesAreReported() {
		assertEquals("a=1\ntruncated=true hidden=3 | hint=detail=true lists more",
			Observation.truncate(new StringBuilder("a=1"), 3, "detail=true lists more"));
	}

	@Test
	void longTextIsCutAtALineBoundary() {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; sb.length() <= Observation.MAX_CHARS + 200; i++) sb.append("- line=").append(i).append('\n');
		String out = Observation.truncate(sb, 0, "a smaller radius is shorter");
		String[] lines = out.split("\n");
		assertEquals("truncated=true | hint=a smaller radius is shorter", lines[lines.length - 1]);
		assertTrue(out.length() <= Observation.MAX_CHARS, "摘要含截斷提示不能超過上限：" + out.length());
		for (int i = 0; i < lines.length - 1; i++) assertTrue(lines[i].matches("- line=\\d+"), "不能切在一行中間：" + lines[i]);
	}

	@Test
	void inventoryFullTriggersOncePerDropToZero() {
		// 初始已是 0 格(prevFree=-1)不應誤觸發
		var init = Observation.checkInventoryFull(-1, 0, false);
		assertFalse(init.fire());
		// 從 > 0 降至 0：觸發一次並標記已回報
		var drop = Observation.checkInventoryFull(1, 0, false);
		assertTrue(drop.fire());
		assertTrue(drop.reported());
		// 持續維持 0 格：不重發
		var stillFull = Observation.checkInventoryFull(0, 0, drop.reported());
		assertFalse(stillFull.fire());
		assertTrue(stillFull.reported());
		// 騰出空格後重置
		var freed = Observation.checkInventoryFull(0, 2, stillFull.reported());
		assertFalse(freed.fire());
		assertFalse(freed.reported());
		// 再次滿格時重新觸發一次
		var dropAgain = Observation.checkInventoryFull(2, 0, freed.reported());
		assertTrue(dropAgain.fire());
		assertTrue(dropAgain.reported());
	}

	@Test
	void sleepEventsAdaptWhenOtherPlayersAreOnline() {
		// 只給事實，不教玩法(ARCHITECTURE §2)
		assertEquals("time=night weather=clear", Observation.canSleepEventText("time=night", "clear", 0));
		assertEquals("time=night weather=clear other_players=2", Observation.canSleepEventText("time=night", "clear", 2));
	}

	@Test
	void canSleepByDayNamesTheThunderstorm() {
		// 雷雨的白天也能睡：事件要帶天氣，AI 才看得出白天為什麼能睡
		assertEquals("time=day dusk_in=4min weather=thunder", Observation.canSleepEventText("time=day dusk_in=4min", "thunder", 0));
	}

	@Test
	void healthRecoveryFiresOnceAfterDropAndFullHeal() {
		// 輕微扣 2 血不進入待通知狀態
		var minor = Observation.checkHealthRecovery(18f, 20f, false);
		assertFalse(minor.fire());
		assertFalse(minor.pending());
		// 掉到 16/20 以下進入待通知
		var hurt = Observation.checkHealthRecovery(15f, 20f, false);
		assertFalse(hurt.fire());
		assertTrue(hurt.pending());
		// 回血途中(18/20)先不發
		var healing = Observation.checkHealthRecovery(18f, 20f, hurt.pending());
		assertFalse(healing.fire());
		assertTrue(healing.pending());
		// 回到滿血(20/20)：發一次並清除 pending
		var full = Observation.checkHealthRecovery(20f, 20f, healing.pending());
		assertTrue(full.fire());
		assertFalse(full.pending());
		// 維持滿血不重發
		var stillFull = Observation.checkHealthRecovery(20f, 20f, full.pending());
		assertFalse(stillFull.fire());
		assertFalse(stillFull.pending());
	}

	@Test
	void ownDamageSourceIsNotAnAttacker() {
		Observation obs = new Observation(() -> 100, null, null, null, () -> "", () -> 0);
		obs.onSelfDamaged(7, 7);
		assertEquals(-1, obs.lastAttackerId(), "打爆水晶時原版把自己當來源，不該記成攻擊者");
		obs.onSelfDamaged(42, 7);
		assertEquals(42, obs.lastAttackerId());
	}
}
