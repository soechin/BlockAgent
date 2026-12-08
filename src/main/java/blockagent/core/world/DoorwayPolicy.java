package blockagent.core.world;

/**
 * 尋路進出門與柵欄門的開門決策(純邏輯，不碰 Minecraft 類別)。
 * <p>
 * 原版 26.3 壓力板只在伺服器端觸發({@code BasePressurePlateBlock.entityInside} 在客戶端直接返回)，
 * 踩上壓力板後客戶端短時間內仍看到門關著；此時搶先送右鍵會和伺服器的紅石開門疊加，反而把門關上。
 * 本類別統一判斷門板落在哪一面、是否真的擋住前進方向，以及應先等壓力板開門、先轉頭對準、還是送出右鍵。
 */
public final class DoorwayPolicy {
	private DoorwayPolicy() {
	}

	/** 水平四方位(順時針：NORTH → EAST → SOUTH → WEST)。 */
	public enum Dir {
		NORTH(0, -1),
		EAST(1, 0),
		SOUTH(0, 1),
		WEST(-1, 0);

		public final int dx;
		public final int dz;

		Dir(int dx, int dz) {
			this.dx = dx;
			this.dz = dz;
		}

		public Dir opposite() {
			return values()[(ordinal() + 2) & 3];
		}

		public Dir clockwise() {
			return values()[(ordinal() + 1) & 3];
		}

		public Dir counterClockwise() {
			return values()[(ordinal() + 3) & 3];
		}

		public boolean sameAxis(Dir other) {
			return (ordinal() & 1) == (other.ordinal() & 1);
		}

		public static Dir fromStep(int dx, int dz) {
			if (dx == 0 && dz == -1) return NORTH;
			if (dx == 1 && dz == 0) return EAST;
			if (dx == 0 && dz == 1) return SOUTH;
			if (dx == -1 && dz == 0) return WEST;
			return null;
		}
	}

	/** 門或柵欄門擋路時的單 tick 動作。 */
	public enum Action {
		/** 目標門板目前不擋路或無法手開，交由原本移動邏輯處理。 */
		PASS,
		/** 門口壓力板即將或正在以紅石開門，不送右鍵，先站上壓力板等伺服器更新。 */
		WAIT_FOR_PLATE,
		/** 需要手動開關門，但準星尚未對準門，先轉頭不送右鍵。 */
		AIM,
		/** 準星已對準門，送右鍵切換開關。 */
		CLICK
	}

	/**
	 * 等壓力板由紅石開門的上限(tick)。實測調校：單人內建伺服器同步需 1–2 tick，
	 * 區網或多人伺服器(100–300 ms 往返)加伺服器紅石更新約 4–8 tick；取 12 tick(0.6 秒)吸收延遲，
	 * 若紅石失效或遭外部限制仍可在 1 秒內退回手動右鍵。
	 */
	public static final int PRESSURE_PLATE_WAIT_TICKS = 12;

	/**
	 * 點過按鈕或拉桿後等待伺服器同步開門的冷卻(tick)。Baritone {@code BlockPlaceHelper.rightClickSpeed=4}
	 * 代表連點間隔約 3 tick，加上單機/區網 1–2 tick 紅石同步；取 6 tick 確保不會對拉桿連點兩下開了又關，
	 * 若那一下剛好被其他冷卻吞掉也能在 0.3 秒後重試。
	 */
	public static final int SWITCH_CLICK_COOLDOWN_TICKS = 6;

	/**
	 * 走上壓力板等待時，沿前進軸離壓力板中心這麼遠以內(或已過中心)且已踩中感應區，
	 * 就停在板上對準門口等開門，避免貼近凹入側門板時誤踏進門格或回頭轉身。
	 * 幾何推導：原版 {@code BasePressurePlateBlock.TOUCH_AABB} 為 14×4×14/16 格(內縮 1/16)，
	 * 玩家碰撞箱半寬 0.3 格；中心 ±0.15 格內玩家完全覆蓋感應區，且不會過早跨進下一格。
	 */
	public static final double PLATE_CENTER_MARGIN = 0.15;

	/** 原版 {@code BasePressurePlateBlock.TOUCH_AABB} 水平內縮(26.3 javap：{@code Block.column(14, 0, 4)})。 */
	public static final double PLATE_INSET = 1.0 / 16.0;
	/** 原版 {@code BasePressurePlateBlock.TOUCH_AABB} 感應高度(26.3 javap：{@code Block.column(14, 0, 4)})。 */
	public static final double PLATE_HEIGHT = 4.0 / 16.0;

	/**
	 * 門板實際占據該格的哪一面(26.3 javap {@code DoorBlock.getShape} 與 {@code SHAPES})：
	 * 關門時門板在 {@code facing.opposite()} 那側；開門時右鉸鏈轉向 {@code facing.counterClockwise()} 的對面，
	 * 左鉸鏈轉向 {@code facing.clockwise()} 的對面。
	 */
	public static Dir doorLeafFace(Dir facing, boolean rightHinge, boolean open) {
		Dir shapeDir = !open ? facing : (rightHinge ? facing.counterClockwise() : facing.clockwise());
		return shapeDir.opposite();
	}

	/** 進入門格({@code src → dest})時，{@code dest} 的門板是否與移動方向垂直而擋路。 */
	public static boolean doorBlocksEntry(Dir facing, boolean rightHinge, boolean open, Dir moveDir) {
		return doorLeafFace(facing, rightHinge, open).sameAxis(moveDir);
	}

	/** 離開門格({@code src → dest})時，{@code src} 的門板是否剛好卡在 {@code src} 與 {@code dest} 交界而擋住出去。 */
	public static boolean doorBlocksExit(Dir facing, boolean rightHinge, boolean open, Dir moveDir) {
		return doorLeafFace(facing, rightHinge, open) == moveDir;
	}

	/**
	 * 判斷按鈕/拉桿相對於門格與前進方向是否位在「進門這一側」且沒貼在背對玩家的牆背，
	 * 避免玩家站在關閉的鐵門前卻把對面牆背的開關當成可直接走過去的門(R90)。
	 */
	public static boolean isSwitchReachableSide(int doorX, int doorZ, int swX, int swZ,
												Dir moveDir, boolean wallAttached, Dir wallFacing) {
		int along = (swX - doorX) * moveDir.dx + (swZ - doorZ) * moveDir.dz;
		if (along < 0) return true;
		if (along > 0) return false;
		return !wallAttached || wallFacing != moveDir;
	}

	/** 簡化版決策(木門、柵欄門或沒有額外開關時用)。 */
	public static Action decide(boolean blocked, boolean canOpenByHand, boolean open, boolean powered,
								boolean plateWillPower, boolean lookingAtTarget, int plateWaitTicks) {
		return decide(blocked, canOpenByHand, open, powered, plateWillPower, false, false,
			lookingAtTarget, false, plateWaitTicks, 0);
	}

	/**
	 * 決定這 tick 對擋路的門或柵欄門要做什麼。
	 *
	 * @param blocked 門或柵欄門目前是否擋住前進
	 * @param canOpenByHand 是否可手動右鍵開關(鐵門為 false)
	 * @param open 目前是否為開啟狀態(柵欄門只有關著時擋路；側放的門可能開著擋路)
	 * @param powered 目前是否已受紅石供電({@code DoorBlock.neighborChanged}/{@code FenceGateBlock.neighborChanged}
	 *                在 {@code hasSignal == POWERED} 時不會重開，已供電卻仍關著時只能手動按右鍵)
	 * @param plateWillPower 門口是否有玩家會觸發並供電給這扇門的壓力板
	 * @param hasManualSwitch 附近是否有可直接觸發並供電給這扇鐵門的按鈕或拉桿
	 * @param switchPowered 該按鈕或拉桿目前是否已在 {@code POWERED=true} 狀態(等待伺服器開門)
	 * @param lookingAtDoor 目前準星是否指在這扇門上
	 * @param lookingAtSwitch 目前準星是否指在該手動開關上
	 * @param plateWaitTicks 本步已等壓力板開門的 tick 數
	 * @param switchWaitTicks 點過手動開關後剩餘的冷卻 tick 數
	 */
	public static Action decide(boolean blocked, boolean canOpenByHand, boolean open, boolean powered,
								boolean plateWillPower, boolean hasManualSwitch, boolean switchPowered,
								boolean lookingAtDoor, boolean lookingAtSwitch,
								int plateWaitTicks, int switchWaitTicks) {
		if (!blocked) return Action.PASS;
		if (!open && !powered && plateWillPower && plateWaitTicks < PRESSURE_PLATE_WAIT_TICKS) {
			return Action.WAIT_FOR_PLATE;
		}
		if (canOpenByHand) {
			return lookingAtDoor ? Action.CLICK : Action.AIM;
		}
		// 鐵門不能手開，絕不能對著鐵門本身送右鍵(否則拿著方塊時還會誤貼上去)；只能靠按鈕或拉桿開門(R90)
		if (!hasManualSwitch) return Action.PASS;
		if (switchWaitTicks > 0 || switchPowered) return Action.AIM;
		return lookingAtSwitch ? Action.CLICK : Action.AIM;
	}

	/**
	 * 等壓力板開門時，是否還需要往壓力板中心移動。
	 * 尚未踩中壓力板感應區，或沿前進方向還差超過 {@link #PLATE_CENTER_MARGIN} 才到中心時繼續往前走；
	 * 已穩穩踩在板上則原地等紅石開門，避免衝進門格或原地 180 度轉身。
	 */
	public static boolean shouldStepOntoPlate(boolean touchingPlate, double playerX, double playerZ,
											  int plateX, int plateZ, Dir moveDir) {
		if (!touchingPlate) return true;
		double progress = (playerX - (plateX + 0.5)) * moveDir.dx + (playerZ - (plateZ + 0.5)) * moveDir.dz;
		return progress < -PLATE_CENTER_MARGIN;
	}
}
