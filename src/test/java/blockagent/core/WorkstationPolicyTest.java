package blockagent.core;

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
