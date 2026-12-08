package blockagent.core.items;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WorkstationPolicyTest {
	@Test
	void enchantPreviewFormatsOffersAndTracksMaxLevel() {
		var preview = WorkstationPolicy.buildEnchantPreview(
			new int[]{7, 15, 30},
			new String[]{"efficiency", "unbreaking", "fortune"},
			new int[]{1, 2, 3});
		assertTrue(preview.hasAny());
		assertEquals(30, preview.maxLevel());
		assertEquals(3, preview.offers().size());
		assertEquals("1:lv7(lapis=1,clue=efficiency:1);2:lv15(lapis=2,clue=unbreaking:2);3:lv30(lapis=3,clue=fortune:3)",
			preview.summary());
	}

	@Test
	void enchantPreviewEmptyWhenAllCostsZero() {
		var preview = WorkstationPolicy.buildEnchantPreview(new int[]{0, 0, 0}, new String[3], new int[3]);
		assertFalse(preview.hasAny());
		assertEquals(0, preview.maxLevel());
		assertEquals("", preview.summary());
	}

	@Test
	void enchantOffersReadyRequiresPositiveCostAndSyncedClue() {
		assertFalse(WorkstationPolicy.enchantOffersReady(new int[]{0, 0, 0}, new int[]{-1, -1, -1}));
		assertFalse(WorkstationPolicy.enchantOffersReady(new int[]{5, 10, 30}, new int[]{1, -1, 3}));
		assertTrue(WorkstationPolicy.enchantOffersReady(new int[]{5, 10, 30}, new int[]{1, 2, 3}));
		assertTrue(WorkstationPolicy.enchantOffersReady(new int[]{0, 0, 30}, new int[]{-1, -1, 3}));
	}

	@Test
	void anvilTooExpensiveRespectsCreativeMode() {
		assertFalse(WorkstationPolicy.anvilTooExpensive(39, false));
		assertTrue(WorkstationPolicy.anvilTooExpensive(40, false));
		assertFalse(WorkstationPolicy.anvilTooExpensive(50, true));
	}

	@Test
	void hasDistinctInputsRejectsSingleSharedItem() {
		assertFalse(WorkstationPolicy.hasDistinctInputs(1, 1, 1));
		assertFalse(WorkstationPolicy.hasDistinctInputs(0, 2, 2));
		assertTrue(WorkstationPolicy.hasDistinctInputs(1, 1, 2));
		assertTrue(WorkstationPolicy.hasDistinctInputs(2, 2, 2));
	}

	@Test
	void smeltFallbackFuelAllowsSurplusCombustibleInput() {
		assertTrue(WorkstationPolicy.canUseInputAsFallbackFuel(true, 10, 4, 3));
		assertFalse(WorkstationPolicy.canUseInputAsFallbackFuel(true, 6, 4, 3));
		assertFalse(WorkstationPolicy.canUseInputAsFallbackFuel(false, 20, 4, 1));
		assertFalse(WorkstationPolicy.canUseInputAsFallbackFuel(true, 10, 4, 0));
	}

	@Test
	void smeltUnitBurnsWholeFuels() {
		assertEquals(8, WorkstationPolicy.smeltUnit(1600, 64), "煤一個燒 8 件");
		assertEquals(3, WorkstationPolicy.smeltUnit(300, 64), "木板 3 件剛好 2 個");
		assertEquals(1, WorkstationPolicy.smeltUnit(100, 64), "木棍 2 根燒 1 件");
		assertEquals(1, WorkstationPolicy.smeltUnit(50, 64), "竹子 4 根燒 1 件");
		assertEquals(64, WorkstationPolicy.smeltUnit(20000, 64), "岩漿桶一桶 100 件，不超過一格原料");
		assertEquals(64, WorkstationPolicy.itemsForFuel(8, 1600));
		assertEquals(16, WorkstationPolicy.itemsForFuel(64, 50), "竹子一格燃料只夠 16 件");
		assertEquals(0, WorkstationPolicy.itemsForFuel(0, 1600));
	}

	@Test
	void splitSmeltSpreadsWholeFuelBatchesOverFurnaces() {
		var furnace = new WorkstationPolicy.SmeltLane(WorkstationPolicy.FURNACE_COOK_TICKS, 64);
		var blast = new WorkstationPolicy.SmeltLane(WorkstationPolicy.FAST_COOK_TICKS, 64);
		assertArrayEquals(new int[]{20}, WorkstationPolicy.splitSmelt(20, 8, java.util.List.of(furnace)), "單爐全部放進去");
		assertArrayEquals(new int[]{8, 8, 4}, WorkstationPolicy.splitSmelt(20, 8, java.util.List.of(furnace, furnace, furnace)),
			"煤以 8 件一批分，零頭給最後");
		assertArrayEquals(new int[]{8, 0, 0}, WorkstationPolicy.splitSmelt(8, 8, java.util.List.of(furnace, furnace, furnace)),
			"一個煤的量不拆開");
		assertArrayEquals(new int[]{16, 8}, WorkstationPolicy.splitSmelt(24, 8, java.util.List.of(blast, furnace)),
			"高爐快一倍，分到的多一倍");
		assertArrayEquals(new int[]{16, 16}, WorkstationPolicy.splitSmelt(40, 8,
			java.util.List.of(new WorkstationPolicy.SmeltLane(200, 16), new WorkstationPolicy.SmeltLane(200, 16))),
			"容量都滿時剩下的不分");
	}

	@Test
	void smeltFuelNeverWastedWhenSplitByUnit() {
		int burn = 300;
		int unit = WorkstationPolicy.smeltUnit(burn, 64);
		int[] split = WorkstationPolicy.splitSmelt(31, unit, java.util.List.of(
			new WorkstationPolicy.SmeltLane(200, 64), new WorkstationPolicy.SmeltLane(200, 64), new WorkstationPolicy.SmeltLane(200, 64)));
		int fuels = 0;
		for (int n : split) if (n > 0) fuels += (n * 200 + burn - 1) / burn;
		assertEquals((31 * 200 + burn - 1) / burn, fuels, "分到三座的木板總數和單爐一樣");
	}

	@Test
	void furnaceBusyReasonNeverMixesOrTouchesOthersFurnaces() {
		assertNull(WorkstationPolicy.furnaceBusyReason(false, false, true, true, false, true), "別人的空爐熄火可用");
		assertEquals("input", WorkstationPolicy.furnaceBusyReason(true, false, false, true, false, true), "原料格有東西一律不放");
		assertEquals("lit", WorkstationPolicy.furnaceBusyReason(false, true, true, true, false, true), "別人的爐子在燒就是有人在用");
		assertNull(WorkstationPolicy.furnaceBusyReason(true, true, true, true, false, true), "自己的爐子餘火還在燒照樣可用");
		assertEquals("output", WorkstationPolicy.furnaceBusyReason(false, false, true, false, true, true), "別人的產物不拿");
		assertNull(WorkstationPolicy.furnaceBusyReason(true, false, true, false, true, true), "自己的產物先收走");
		assertEquals("output", WorkstationPolicy.furnaceBusyReason(true, false, true, false, false, true), "背包收不下就不動");
		assertEquals("fuel", WorkstationPolicy.furnaceBusyReason(false, false, true, true, false, false), "別種燃料不混放");
	}

	@Test
	void brewingStandPrefersEmptyOwnThenNearest() {
		var ownBusy = new WorkstationPolicy.StandCandidate<>("own_busy", true, true, 1);
		var otherNear = new WorkstationPolicy.StandCandidate<>("other_near", false, false, 4);
		var ownFar = new WorkstationPolicy.StandCandidate<>("own_far", false, true, 100);
		var otherFar = new WorkstationPolicy.StandCandidate<>("other_far", false, false, 50);
		assertEquals("own_far", WorkstationPolicy.selectBrewingStand(java.util.List.of(ownBusy, otherNear, ownFar)));
		assertEquals("other_near", WorkstationPolicy.selectBrewingStand(java.util.List.of(otherFar, ownBusy, otherNear)));
		assertNull(WorkstationPolicy.selectBrewingStand(java.util.List.of(ownBusy)));
	}

	@Test
	void brewStateWaitsFinishesAndDetectsStalls() {
		assertEquals(WorkstationPolicy.BrewState.WAITING, WorkstationPolicy.brewState(0, false, true, false, 5));
		assertEquals(WorkstationPolicy.BrewState.WAITING, WorkstationPolicy.brewState(300, true, true, false, 100));
		assertEquals(WorkstationPolicy.BrewState.DONE, WorkstationPolicy.brewState(0, true, true, true, 401));
		// 反射暫停回來時可能沒看到釀造中，瓶子已經變了也算完成
		assertEquals(WorkstationPolicy.BrewState.DONE, WorkstationPolicy.brewState(0, false, true, true, 3));
		assertEquals(WorkstationPolicy.BrewState.NOT_STARTED,
			WorkstationPolicy.brewState(0, false, true, false, WorkstationPolicy.BREW_START_TICKS + 1));
		assertEquals(WorkstationPolicy.BrewState.INTERRUPTED, WorkstationPolicy.brewState(0, true, true, false, 200));
		assertEquals(WorkstationPolicy.BrewState.INTERRUPTED, WorkstationPolicy.brewState(200, true, false, false, 200));
	}

	@Test
	void brewProgressPercentCountsDown() {
		assertEquals(0, WorkstationPolicy.brewProgressPercent(0, 400));
		assertEquals(25, WorkstationPolicy.brewProgressPercent(300, 400));
		assertEquals(100, WorkstationPolicy.brewProgressPercent(1, 400));
		assertEquals(0, WorkstationPolicy.brewProgressPercent(10, 0));
	}
}
