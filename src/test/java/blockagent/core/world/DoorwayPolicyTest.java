package blockagent.core.world;

import blockagent.core.world.DoorwayPolicy.Action;
import blockagent.core.world.DoorwayPolicy.Dir;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DoorwayPolicyTest {

	@Test
	void leafFaceMatchesVanillaDoorShapes() {
		// 26.3 DoorBlock.getShape：關門在 facing 對面；開門左鉸鏈在 clockwise 對面，右鉸鏈在 counterClockwise 對面
		assertEquals(Dir.WEST, DoorwayPolicy.doorLeafFace(Dir.EAST, false, false));
		assertEquals(Dir.WEST, DoorwayPolicy.doorLeafFace(Dir.EAST, true, false));
		assertEquals(Dir.NORTH, DoorwayPolicy.doorLeafFace(Dir.EAST, false, true));
		assertEquals(Dir.SOUTH, DoorwayPolicy.doorLeafFace(Dir.EAST, true, true));

		assertEquals(Dir.SOUTH, DoorwayPolicy.doorLeafFace(Dir.NORTH, false, false));
		assertEquals(Dir.WEST, DoorwayPolicy.doorLeafFace(Dir.NORTH, false, true));
		assertEquals(Dir.EAST, DoorwayPolicy.doorLeafFace(Dir.NORTH, true, true));
	}

	@Test
	void entryAndExitBlockingDistinguishFlushAndRecessedSides() {
		// 朝東的關閉門：門板落在西側邊界
		assertTrue(DoorwayPolicy.doorBlocksEntry(Dir.EAST, false, false, Dir.EAST));
		assertTrue(DoorwayPolicy.doorBlocksEntry(Dir.EAST, false, false, Dir.WEST));
		assertFalse(DoorwayPolicy.doorBlocksEntry(Dir.EAST, false, false, Dir.NORTH));

		// 站在門格裡往西走會撞上西側門板，往東走門板在身後不擋路
		assertTrue(DoorwayPolicy.doorBlocksExit(Dir.EAST, false, false, Dir.WEST));
		assertFalse(DoorwayPolicy.doorBlocksExit(Dir.EAST, false, false, Dir.EAST));
		assertFalse(DoorwayPolicy.doorBlocksExit(Dir.EAST, false, false, Dir.NORTH));

		// 開門後(左鉸鏈，門板貼北側)：東西進出不擋，往北離開才擋
		assertFalse(DoorwayPolicy.doorBlocksEntry(Dir.EAST, false, true, Dir.EAST));
		assertFalse(DoorwayPolicy.doorBlocksExit(Dir.EAST, false, true, Dir.WEST));
		assertTrue(DoorwayPolicy.doorBlocksExit(Dir.EAST, false, true, Dir.NORTH));
		assertFalse(DoorwayPolicy.doorBlocksExit(Dir.EAST, false, true, Dir.SOUTH));
	}

	@Test
	void waitsForPressurePlateInsteadOfClickingClosedUnpoweredDoor() {
		assertEquals(Action.WAIT_FOR_PLATE,
			DoorwayPolicy.decide(true, true, false, false, true, true, 0));
		assertEquals(Action.WAIT_FOR_PLATE,
			DoorwayPolicy.decide(true, true, false, false, true, false, DoorwayPolicy.PRESSURE_PLATE_WAIT_TICKS - 1));
	}

	@Test
	void fallsBackToManualOpenAfterWaitLimitOrWhenAlreadyPowered() {
		// 超過等待上限改手動開門(先對準再點)
		assertEquals(Action.AIM,
			DoorwayPolicy.decide(true, true, false, false, true, false, DoorwayPolicy.PRESSURE_PLATE_WAIT_TICKS));
		assertEquals(Action.CLICK,
			DoorwayPolicy.decide(true, true, false, false, true, true, DoorwayPolicy.PRESSURE_PLATE_WAIT_TICKS));

		// 紅石已供電卻仍關著(例如遭手動關門)：壓力板不會再觸發，直接手動開門
		assertEquals(Action.CLICK,
			DoorwayPolicy.decide(true, true, false, true, true, true, 0));
		assertEquals(Action.AIM,
			DoorwayPolicy.decide(true, true, false, true, true, false, 0));
	}

	@Test
	void passesWhenUnblockedOrAimsBeforeClicking() {
		assertEquals(Action.PASS, DoorwayPolicy.decide(false, true, true, true, true, true, 0));

		// 沒有壓力板時：先轉頭對準門再送右鍵，避免轉彎過程誤點牆壁或地板
		assertEquals(Action.AIM, DoorwayPolicy.decide(true, true, false, false, false, false, 0));
		assertEquals(Action.CLICK, DoorwayPolicy.decide(true, true, false, false, false, true, 0));

		// 側放的開著門擋路：壓力板開門無法清開，直接對準後點擊關上
		assertEquals(Action.CLICK, DoorwayPolicy.decide(true, true, true, false, true, true, 0));
	}

	@Test
	void ironDoorPrefersPlateAndNeverClicksDoorItself() {
		// 有壓力板時先踩板等紅石開門，不亂點鐵門本體
		assertEquals(Action.WAIT_FOR_PLATE,
			DoorwayPolicy.decide(true, false, false, false, true, false, false, true, false, 0, 0));
		// 沒有開關或只靠壓力板卻逾時時回 PASS，絕不能對鐵門送 CLICK
		assertEquals(Action.PASS,
			DoorwayPolicy.decide(true, false, false, false, true, false, false, true, false,
				DoorwayPolicy.PRESSURE_PLATE_WAIT_TICKS, 0));
		assertEquals(Action.PASS,
			DoorwayPolicy.decide(true, false, false, false, false, false, false, true, true, 0, 0));

		// 同時有壓力板與按鈕時優先踩壓力板；逾時才改按手動開關
		assertEquals(Action.WAIT_FOR_PLATE,
			DoorwayPolicy.decide(true, false, false, false, true, true, false, true, true, 0, 0));
		assertEquals(Action.CLICK,
			DoorwayPolicy.decide(true, false, false, false, true, true, false, true, true,
				DoorwayPolicy.PRESSURE_PLATE_WAIT_TICKS, 0));

		// 只有手動按鈕/拉桿時：先對準開關(即使已對準鐵門也不點)、對準後送 CLICK、點過冷卻或已按下期間只對準不連點
		assertEquals(Action.AIM,
			DoorwayPolicy.decide(true, false, false, false, false, true, false, true, false, 0, 0));
		assertEquals(Action.CLICK,
			DoorwayPolicy.decide(true, false, false, false, false, true, false, false, true, 0, 0));
		assertEquals(Action.AIM,
			DoorwayPolicy.decide(true, false, false, false, false, true, false, false, true, 0, 1));
		assertEquals(Action.AIM,
			DoorwayPolicy.decide(true, false, false, false, false, true, true, false, true, 0, 0));
	}

	@Test
	void switchReachableSideRejectsSwitchesBehindClosedDoor() {
		// 往北進門 (0, 0)：門前 (-z 在 +1 側) 可用、門後 (-1 側) 不可用
		assertTrue(DoorwayPolicy.isSwitchReachableSide(0, 0, 1, 1, Dir.NORTH, true, Dir.SOUTH));
		assertFalse(DoorwayPolicy.isSwitchReachableSide(0, 0, 1, -1, Dir.NORTH, true, Dir.NORTH));
		// 與門同排：貼在前側或側面可用，貼在背對玩家的北面不可用
		assertTrue(DoorwayPolicy.isSwitchReachableSide(0, 0, 1, 0, Dir.NORTH, true, Dir.SOUTH));
		assertFalse(DoorwayPolicy.isSwitchReachableSide(0, 0, 1, 0, Dir.NORTH, true, Dir.NORTH));
		assertTrue(DoorwayPolicy.isSwitchReachableSide(0, 0, 1, 0, Dir.NORTH, false, Dir.NORTH));
	}

	@Test
	void stepOntoPlateStopsNearCenterAndNeverTurnsAround() {
		// 往東走上 (1, 0) 的壓力板(中心 x=1.5)
		assertTrue(DoorwayPolicy.shouldStepOntoPlate(false, 1.0, 0.5, 1, 0, Dir.EAST));
		assertTrue(DoorwayPolicy.shouldStepOntoPlate(true, 1.2, 0.5, 1, 0, Dir.EAST));
		assertFalse(DoorwayPolicy.shouldStepOntoPlate(true, 1.4, 0.5, 1, 0, Dir.EAST));
		assertFalse(DoorwayPolicy.shouldStepOntoPlate(true, 1.8, 0.5, 1, 0, Dir.EAST));

		// 往西走上 (3, 0) 的壓力板(中心 x=3.5)
		assertTrue(DoorwayPolicy.shouldStepOntoPlate(true, 3.84, 0.5, 3, 0, Dir.WEST));
		assertFalse(DoorwayPolicy.shouldStepOntoPlate(true, 3.55, 0.5, 3, 0, Dir.WEST));
		assertFalse(DoorwayPolicy.shouldStepOntoPlate(true, 3.2, 0.5, 3, 0, Dir.WEST));
	}

	@Test
	void dirFromStepOnlyAcceptsCardinalSteps() {
		assertEquals(Dir.NORTH, Dir.fromStep(0, -1));
		assertEquals(Dir.EAST, Dir.fromStep(1, 0));
		assertEquals(Dir.SOUTH, Dir.fromStep(0, 1));
		assertEquals(Dir.WEST, Dir.fromStep(-1, 0));
		assertNull(Dir.fromStep(1, 1));
		assertNull(Dir.fromStep(0, 0));
	}
}
