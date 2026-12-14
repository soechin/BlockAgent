package blockagent.game.nav;

import blockagent.core.nav.Cell;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavGrid;
import blockagent.core.nav.PathStep;
import blockagent.core.world.DoorwayPolicy;
import blockagent.core.world.Hazards;
import blockagent.game.scan.DangerZones;
import blockagent.game.world.OwnershipTracker;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.HashMap;
import java.util.Map;

/**
 * 單次搜尋專用的分區快取視窗：實作 {@link NavGrid}，第一次讀到某個 16×16×16 區段內的格子時
 * 透過 {@link CellClassifier} 分類並凍結結果(含守門員破放規則與危險倍數)，整趟搜尋中不再變動。
 * 遊戲內與離線替身({@code FakeWorld})共用這份實作。
 */
public final class NavWindow implements NavGrid {
	/** 鐵門開關互動距離平方(26.3 生存模式方塊互動距離 4.5 格)。 */
	private static final double SWITCH_REACH_SQ = 4.5 * 4.5;
	/** 玩家站立眼高(26.3 {@code EntityDimensions} 1.62)。 */
	private static final double PLAYER_EYE_HEIGHT = 1.62;
	/** 逃出龍息雲時雲內落腳格的成本倍數(SPEC §7.1)。 */
	private static final double ESCAPING_BREATH_MULT = 10.0;
	/** 頭頂有遮蔽的純空氣快取實例(避免重複配置)。 */
	private static final Cell AIR_COVERED = Cell.AIR.withOpenSky(false);

	private final Level level;
	private final PathPolicy policy;
	private final OwnershipTracker tracker;
	private final CellClassifier.BreakEstimator breakEstimator;
	private final Map<Long, Double> transientPenalties;
	private final boolean trackOpenSky;
	private final int minY;
	private final int maxY;
	private final Map<Long, SectionCache> sections = new HashMap<>();
	private final Map<Long, Integer> columnSurfaceY = new HashMap<>();
	private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
	private int cachedCellCount;

	public NavWindow(Level level, PathPolicy policy, OwnershipTracker tracker,
					 CellClassifier.BreakEstimator breakEstimator, Map<Long, Double> transientPenalties) {
		this.level = level;
		this.policy = policy;
		this.tracker = tracker;
		this.breakEstimator = breakEstimator == null ? CellClassifier::handBreakTicks : breakEstimator;
		this.transientPenalties = transientPenalties == null ? Map.of() : Map.copyOf(transientPenalties);
		this.trackOpenSky = policy == null || policy.rules().breaks() || policy.rules().places();
		this.minY = level.getMinY();
		this.maxY = level.getMaxY();
	}

	/** 這個視窗目前已分類快取的區段數(供第 3 期記憶體與建立成本量測)。 */
	public int cachedSectionCount() {
		return sections.size();
	}

	/** 這個視窗目前已分類快取的格子數(供第 3 期量測)。 */
	public int cachedCellCount() {
		return cachedCellCount;
	}

	private static long sectionKey(int sx, int sy, int sz) {
		return (((long) sx & 0x3FFFFFL) << 42) | (((long) sz & 0x3FFFFFL) << 20) | ((long) sy & 0xFFFFFL);
	}

	private static int localIndex(int x, int y, int z) {
		return ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
	}

	private SectionCache section(int x, int y, int z) {
		int sx = x >> 4, sy = y >> 4, sz = z >> 4;
		long sk = sectionKey(sx, sy, sz);
		SectionCache cache = sections.get(sk);
		if (cache != null) return cache;
		LevelChunk chunk = level.getChunkSource().getChunkNow(sx, sz);
		cache = new SectionCache(chunk);
		sections.put(sk, cache);
		return cache;
	}

	private Entry entry(int x, int y, int z) {
		if (y < minY || y > maxY) return Entry.UNLOADED;
		SectionCache sec = section(x, y, z);
		if (sec.chunk == null) return Entry.UNLOADED;
		int idx = localIndex(x, y, z);
		Entry e = sec.entries[idx];
		if (e != null) return e;
		e = computeEntry(sec.chunk, x, y, z);
		sec.entries[idx] = e;
		cachedCellCount++;
		return e;
	}

	private Entry computeEntry(LevelChunk chunk, int x, int y, int z) {
		cursor.set(x, y, z);
		if (tracker != null && (tracker.pendingPlacement(cursor) != null || tracker.breakUnanswered(cursor))) {
			return Entry.UNCONFIRMED;
		}
		BlockState state = chunk.getBlockState(cursor);
		boolean openSky = trackOpenSky && y >= surfaceY(chunk, x, z) - 1;
		Cell cell;
		if (state.isAir() && state.getFluidState().isEmpty()) {
			cell = openSky ? Cell.AIR : AIR_COVERED;
		} else {
			cell = CellClassifier.classify(level, cursor, state, openSky, breakEstimator);
		}

		boolean canBreak;
		boolean canPlace;
		if (policy != null) {
			canBreak = cell.breakable() && policy.breaks().allows(x, y, z, state);
			canPlace = cell.replaceable() && !policy.noScaffold().contains(x, y, z);
		} else {
			canBreak = cell.breakable();
			canPlace = cell.replaceable();
		}

		double danger = computeDanger(x, y, z);
		boolean plate = !state.isAir() && state.is(BlockTags.PRESSURE_PLATES);
		return new Entry(cell, canBreak, canPlace, danger, plate);
	}

	private int surfaceY(LevelChunk chunk, int x, int z) {
		long colKey = (((long) x) << 32) | (z & 0xFFFFFFFFL);
		Integer cached = columnSurfaceY.get(colKey);
		if (cached != null) return cached;
		int h = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1;
		columnSurfaceY.put(colKey, h);
		return h;
	}

	private double computeDanger(int x, int y, int z) {
		if (policy == null) return 1.0;
		double mult = 1.0;
		Double burn = policy.burnCosts().get(new BlockPos(x, y, z));
		if (burn != null && burn > mult) mult = burn;

		for (DangerZones.Zone zone : policy.threats()) {
			double dx = x - zone.center().getX();
			double dz = z - zone.center().getZ();
			double r = zone.radius();
			if (dx * dx + dz * dz <= r * r && DangerZones.AVOID_COEFFICIENT > mult) {
				mult = DangerZones.AVOID_COEFFICIENT;
			}
		}

		if (policy.escapingBreath() && !policy.clouds().isEmpty()
			&& Hazards.breathTouches(x + 0.5, y, z + 0.5, policy.clouds())) {
			if (ESCAPING_BREATH_MULT > mult) mult = ESCAPING_BREATH_MULT;
		}
		return mult;
	}

	@Override
	public Cell cell(int x, int y, int z) {
		return entry(x, y, z).cell;
	}

	@Override
	public boolean canBreak(int x, int y, int z) {
		return entry(x, y, z).canBreak;
	}

	@Override
	public boolean canPlace(int x, int y, int z) {
		return entry(x, y, z).canPlace;
	}

	@Override
	public double dangerMultiplier(int x, int y, int z) {
		return entry(x, y, z).danger;
	}

	@Override
	public boolean breathBlocked(int ax, int ay, int az, int bx, int by, int bz) {
		if (policy == null || policy.clouds().isEmpty()) return false;
		return Hazards.breathPathBlocked(ax + 0.5, ay, az + 0.5, bx + 0.5, by, bz + 0.5,
			policy.clouds(), policy.escapingBreath());
	}

	@Override
	public double transientPenalty(int x, int y, int z) {
		return transientPenalties.getOrDefault(Goal.key(x, y, z), 0.0);
	}

	@Override
	public boolean hasPressurePlate(int x, int y, int z) {
		return entry(x, y, z).pressurePlate;
	}

	@Override
	public boolean hasIronDoorSwitch(int fromX, int fromY, int fromZ, int doorX, int doorY, int doorZ) {
		DoorwayPolicy.Dir moveDir = DoorwayPolicy.Dir.fromStep(doorX - fromX, doorZ - fromZ);
		if (moveDir == null) return false;
		BlockPos doorPos = new BlockPos(doorX, doorY, doorZ);
		BlockState doorState = level.getBlockState(doorPos);
		BlockPos lower = (doorState.hasProperty(DoorBlock.HALF) && doorState.getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER)
			? doorPos.below() : doorPos;
		return hasAccessibleSwitch(level, fromX, fromY, fromZ, lower, moveDir);
	}

	/** 判斷從 (srcX, srcY, srcZ) 走向位於 {@code doorLower} 的鐵門時，這一側是否有可觸發且供電給門的壓力板、按鈕或拉桿。 */
	static boolean hasAccessibleSwitch(BlockGetter access, int srcX, int srcY, int srcZ,
									   BlockPos doorLower, DoorwayPolicy.Dir moveDir) {
		BlockPos srcPos = new BlockPos(srcX, srcY, srcZ);
		if (platePowersDoor(access, srcPos, doorLower)) return true;

		BlockPos doorUpper = doorLower.above();
		double eyeX = srcX + 0.5;
		double eyeY = srcY + PLAYER_EYE_HEIGHT;
		double eyeZ = srcZ + 0.5;
		BlockPos.MutableBlockPos sw = new BlockPos.MutableBlockPos();
		for (int dx = -2; dx <= 2; dx++) {
			for (int dy = -1; dy <= 3; dy++) {
				for (int dz = -2; dz <= 2; dz++) {
					int sx = doorLower.getX() + dx;
					int sy = doorLower.getY() + dy;
					int sz = doorLower.getZ() + dz;
					if (sx == doorLower.getX() && sz == doorLower.getZ()
						&& (sy == doorLower.getY() || sy == doorUpper.getY())) {
						continue;
					}
					sw.set(sx, sy, sz);
					BlockState swState = access.getBlockState(sw);
					Block b = swState.getBlock();
					boolean isButton = b instanceof ButtonBlock;
					boolean isLever = b instanceof LeverBlock;
					if (!isButton && !isLever) continue;
					if (isLever && swState.getValue(LeverBlock.POWERED)) continue;
					AttachFace face = swState.getValue(FaceAttachedHorizontalDirectionalBlock.FACE);
					DoorwayPolicy.Dir wallFacing = CellClassifier.toDir(swState.getValue(HorizontalDirectionalBlock.FACING));
					if (!DoorwayPolicy.isSwitchReachableSide(doorLower.getX(), doorLower.getZ(), sx, sz,
						moveDir, face == AttachFace.WALL, wallFacing)) {
						continue;
					}
					double ddx = eyeX - (sx + 0.5), ddy = eyeY - (sy + 0.5), ddz = eyeZ - (sz + 0.5);
					if (ddx * ddx + ddy * ddy + ddz * ddz > SWITCH_REACH_SQ) continue;
					if (manualSwitchPowersDoor(access, sw, swState, doorLower, doorUpper)) return true;
				}
			}
		}
		return false;
	}

	private static boolean platePowersDoor(BlockGetter access, BlockPos platePos, BlockPos doorLower) {
		BlockState plate = access.getBlockState(platePos);
		if (!(plate.getBlock() instanceof BasePressurePlateBlock)) return false;
		BlockPos doorUpper = doorLower.above();
		if (isSixNeighbor(platePos, doorLower) || isSixNeighbor(platePos, doorUpper)) return true;
		BlockPos support = platePos.below();
		return access.getBlockState(support).isRedstoneConductor(access, support)
			&& (isSixNeighbor(support, doorLower) || isSixNeighbor(support, doorUpper));
	}

	private static boolean manualSwitchPowersDoor(BlockGetter access, BlockPos sw, BlockState swState,
												  BlockPos doorLower, BlockPos doorUpper) {
		if (isSixNeighbor(sw, doorLower) || isSixNeighbor(sw, doorUpper)) return true;
		Direction outward = switch (swState.getValue(FaceAttachedHorizontalDirectionalBlock.FACE)) {
			case CEILING -> Direction.DOWN;
			case FLOOR -> Direction.UP;
			case WALL -> swState.getValue(HorizontalDirectionalBlock.FACING);
		};
		BlockPos support = sw.relative(outward.getOpposite());
		return (isSixNeighbor(support, doorLower) || isSixNeighbor(support, doorUpper))
			&& access.getBlockState(support).isRedstoneConductor(access, support);
	}

	private static boolean isSixNeighbor(BlockPos a, BlockPos b) {
		return Math.abs(a.getX() - b.getX()) + Math.abs(a.getY() - b.getY()) + Math.abs(a.getZ() - b.getZ()) == 1;
	}

	// ---- 執行期即時世界檢查(集中於 NavWindow，讓執行器不直接呼叫 level.getBlockState) ----

	/** 讀取目前即時世界方塊狀態(供執行器與門控檢查使用)。 */
	static BlockState liveState(Level level, BlockPos pos) {
		return level.getBlockState(pos);
	}

	/** 讀取 (x, y, z) 在即時世界的實際站面 Y；若無支撐回傳 NaN。 */
	static double liveStandSurfaceY(Level level, int x, int y, int z) {
		BlockPos feetPos = new BlockPos(x, y, z);
		Cell feet = CellClassifier.classify(level, feetPos, level.getBlockState(feetPos), false, CellClassifier::handBreakTicks);
		if (feet.solidSupport() && !feet.isDoorLike() && feet.maxY() <= 0.5 + 1e-6) {
			return y + feet.maxY();
		}
		BlockPos belowPos = feetPos.below();
		Cell below = CellClassifier.classify(level, belowPos, level.getBlockState(belowPos), false, CellClassifier::handBreakTicks);
		if (below.solidSupport() && !below.isDoorLike()) {
			return (y - 1) + below.maxY();
		}
		return Double.NaN;
	}

	/** 檢查 (x, y, z) 即時方塊是否為門或柵欄門(即使已開也要對齊門口中線)。 */
	static boolean isDoorOrGate(Level level, int x, int y, int z) {
		Block b = level.getBlockState(new BlockPos(x, y, z)).getBlock();
		return b instanceof DoorBlock || b instanceof FenceGateBlock;
	}

	/** 門或柵欄門當下是否擋路的快照。 */
	record DoorInfo(BlockPos pos, boolean exitDoor, DoorwayPolicy.Dir moveDir, boolean blocked,
					boolean canOpenByHand, boolean open, boolean powered, boolean plateWillPower) {
		static final DoorInfo NONE = new DoorInfo(null, false, null, false, false, true, false, false);
	}

	/** 檢查從 (from) 走到 (to) 的過程中，出口門或入口門是否擋路與是否有壓力板。 */
	static DoorInfo inspectDoorway(Level level, int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {
		DoorwayPolicy.Dir moveDir = DoorwayPolicy.Dir.fromStep(toX - fromX, toZ - fromZ);
		if (moveDir == null) return DoorInfo.NONE;

		BlockPos fromPos = new BlockPos(fromX, fromY, fromZ);
		BlockState fromState = level.getBlockState(fromPos);
		DoorInfo exit = doorInfoAt(level, fromPos, fromState, fromPos, true, moveDir);
		if (exit.blocked()) return exit;

		BlockPos toPos = new BlockPos(toX, toY, toZ);
		BlockState toState = level.getBlockState(toPos);
		DoorInfo entry = doorInfoAt(level, toPos, toState, fromPos, false, moveDir);
		if (entry.pos() != null) return entry;

		BlockPos toHead = toPos.above();
		BlockState headState = level.getBlockState(toHead);
		DoorInfo headEntry = doorInfoAt(level, toHead, headState, fromPos, false, moveDir);
		if (headEntry.pos() != null) return headEntry;

		return exit;
	}

	private static DoorInfo doorInfoAt(Level level, BlockPos pos, BlockState state, BlockPos platePos,
									   boolean isExit, DoorwayPolicy.Dir moveDir) {
		Block b = state.getBlock();
		if (b instanceof FenceGateBlock) {
			boolean open = state.getValue(FenceGateBlock.OPEN);
			boolean powered = state.getValue(FenceGateBlock.POWERED);
			boolean plate = !isExit && platePowersDoor(level, platePos, pos);
			return new DoorInfo(pos, isExit, moveDir, !open, true, open, powered, plate);
		}
		if (b instanceof DoorBlock door) {
			BlockPos lower = state.getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER ? pos.below() : pos;
			BlockState ls = lower.equals(pos) ? state : level.getBlockState(lower);
			if (!(ls.getBlock() instanceof DoorBlock)) return DoorInfo.NONE;
			boolean open = ls.getValue(DoorBlock.OPEN);
			boolean powered = ls.getValue(DoorBlock.POWERED);
			DoorwayPolicy.Dir facing = CellClassifier.toDir(ls.getValue(DoorBlock.FACING));
			boolean rightHinge = ls.getValue(DoorBlock.HINGE) == DoorHingeSide.RIGHT;
			boolean blocked = isExit
				? DoorwayPolicy.doorBlocksExit(facing, rightHinge, open, moveDir)
				: DoorwayPolicy.doorBlocksEntry(facing, rightHinge, open, moveDir);
			boolean plate = !isExit && platePowersDoor(level, platePos, lower);
			return new DoorInfo(lower, isExit, moveDir, blocked, door.type().canOpenByHand(), open, powered, plate);
		}
		return DoorInfo.NONE;
	}

	/** 供 {@code UseBlock} 確認門或柵欄門是否已經不再擋路。 */
	static boolean isDoorCleared(BlockState state, boolean isExit, DoorwayPolicy.Dir moveDir) {
		Block b = state.getBlock();
		if (b instanceof FenceGateBlock) {
			return state.getValue(FenceGateBlock.OPEN);
		}
		if (b instanceof DoorBlock) {
			boolean open = state.getValue(DoorBlock.OPEN);
			DoorwayPolicy.Dir facing = CellClassifier.toDir(state.getValue(DoorBlock.FACING));
			boolean rightHinge = state.getValue(DoorBlock.HINGE) == DoorHingeSide.RIGHT;
			return isExit
				? !DoorwayPolicy.doorBlocksExit(facing, rightHinge, open, moveDir)
				: !DoorwayPolicy.doorBlocksEntry(facing, rightHinge, open, moveDir);
		}
		return true;
	}

	/** 檢查路徑上未來某一步的關鍵方塊(落腳支撐、腳格、頭格)是否仍與規劃當時相容(偵測方塊更新重算)。 */
	static boolean isUpcomingStepValid(Level level, PathStep step, NavWindow planWindow) {
		if (!level.getChunkSource().hasChunk(step.toX() >> 4, step.toZ() >> 4)) return false;
		// 若此步本身要改方塊，留給執行器或完整驗證處理；這裡專抓純通行步的新增障礙/地板消失/致命危險
		if (!step.changes().isEmpty()) return true;
		BlockPos toFeet = new BlockPos(step.toX(), step.toY(), step.toZ());
		BlockPos toHead = toFeet.above();
		BlockPos toBelow = toFeet.below();
		Cell feetNow = CellClassifier.classify(level, toFeet, level.getBlockState(toFeet), false, CellClassifier::handBreakTicks);
		Cell headNow = CellClassifier.classify(level, toHead, level.getBlockState(toHead), false, CellClassifier::handBreakTicks);
		Cell belowNow = CellClassifier.classify(level, toBelow, level.getBlockState(toBelow), false, CellClassifier::handBreakTicks);
		if (feetNow.isHarmful() || feetNow.isLava() || headNow.isHarmful() || headNow.isLava()
			|| belowNow.isHarmful() || belowNow.isLava()) {
			return false;
		}
		// 目的地原本可通行/門格，現在突然變成無法通過的實心方塊
		if (!feetNow.passable() && !feetNow.isDoorLike() && !feetNow.isWater()
			&& !(feetNow.solidSupport() && feetNow.maxY() <= 0.5 + 1e-6)) {
			return false;
		}
		if (!headNow.passable() && !headNow.isDoorLike() && !headNow.isWater()) {
			return false;
		}
		// 原本要站立的步，腳下支撐消失
		switch (step.kind()) {
			case WALK, DIAGONAL, STEP_UP, STEP_DOWN, FALL, PASS_DOOR, PASS_IRON_DOOR -> {
				boolean lowFloor = feetNow.solidSupport() && !feetNow.isDoorLike() && feetNow.maxY() <= 0.5 + 1e-6;
				if (!lowFloor && !belowNow.solidSupport() && !feetNow.isWater()) return false;
			}
			default -> {
			}
		}
		// 原本沒擋路的門如果後來被關成無法手開的鐵門，也要重算
		if (planWindow != null) {
			Cell plannedFeet = planWindow.cell(step.toX(), step.toY(), step.toZ());
			if (plannedFeet.isKnown() && !plannedFeet.isDoorLike() && feetNow.door() == Cell.DoorKind.IRON_DOOR) {
				return false;
			}
		}
		return true;
	}

	private static final class SectionCache {
		final LevelChunk chunk;
		final Entry[] entries;

		SectionCache(LevelChunk chunk) {
			this.chunk = chunk;
			this.entries = chunk != null ? new Entry[4096] : null;
		}
	}

	private record Entry(Cell cell, boolean canBreak, boolean canPlace, double danger, boolean pressurePlate) {
		static final Entry UNLOADED = new Entry(Cell.UNLOADED, false, false, 1.0, false);
		static final Entry UNCONFIRMED = new Entry(Cell.UNCONFIRMED, false, false, 1.0, false);
	}
}
