package blockagent.game.nav;

import blockagent.core.nav.ActionRules;
import blockagent.core.nav.Cell;
import blockagent.core.nav.Goal;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.NavCosts;
import blockagent.core.nav.NavGrid;
import blockagent.core.nav.PathStep;
import blockagent.core.nav.SearchDump;
import blockagent.core.world.DoorwayPolicy;
import blockagent.core.world.Hazards;
import blockagent.game.Fmt;
import blockagent.game.scan.DangerZones;
import blockagent.game.scan.Reach;
import blockagent.game.world.OwnershipTracker;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.Fallable;
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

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
	/** 一個 16³ 區段的格子數。 */
	private static final int SECTION_CELLS = 16 * 16 * 16;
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
	/** 這個視窗回答過「會穿過龍息雲」的移動(ax, ay, az, bx, by, bz)，傾印時一起寫出，離線才重播得出同樣的結果。 */
	private final Set<List<Integer>> breathBlockedSeen = new HashSet<>();
	/**
	 * 問過的格子挖掉要另外加多少成本({@link NavGrid#breakPenaltyTicks})；無限大表示挖了會讓受保護的方塊掉落，不能挖。
	 * 只有搜尋真的考慮要挖的格子才算，算過就不再變。
	 */
	private final Map<Long, Double> digPenalties = new HashMap<>();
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

	/** 這個視窗目前已分類快取的區段數(量記憶體與建立成本用)。 */
	public int cachedSectionCount() {
		return sections.size();
	}

	/** 這個視窗目前已分類快取的格子數(量記憶體與建立成本用)。 */
	public int cachedCellCount() {
		return cachedCellCount;
	}

	/**
	 * 這個視窗到目前為止讀過的格子與回答過的龍息阻擋(一次搜尋實際用到的輸入)。在主執行緒呼叫，只複製參考與查鐵門開關；
	 * 回傳的供給器不再碰世界，可以拿到別的執行緒轉成 {@link SearchDump.RecordedGrid}。
	 */
	Supplier<SearchDump.RecordedGrid> snapshotReadCells() {
		List<SectionCache> owners = new ArrayList<>(sections.size());
		List<Entry[]> copies = new ArrayList<>(sections.size());
		List<int[]> ironSwitches = new ArrayList<>();
		for (SectionCache sec : sections.values()) {
			if (sec.entries == null) continue;
			Entry[] copy = sec.entries.clone();
			owners.add(sec);
			copies.add(copy);
			for (int i = 0; i < copy.length; i++) {
				Entry e = copy[i];
				if (e == null || e.cell.door() != Cell.DoorKind.IRON_DOOR) continue;
				int x = (sec.sx << 4) | (i & 15), y = (sec.sy << 4) | (i >> 8), z = (sec.sz << 4) | ((i >> 4) & 15);
				for (int[] d : ActionRules.CARDINALS) {
					if (hasIronDoorSwitch(x + d[0], y, z + d[1], x, y, z)) {
						ironSwitches.add(new int[]{x + d[0], y, z + d[1], x, y, z});
					}
				}
			}
		}
		Map<Long, Double> penalties = transientPenalties;
		Map<Long, Double> digs = Map.copyOf(digPenalties);
		List<List<Integer>> breathEdges = List.copyOf(breathBlockedSeen);
		PathPolicy pol = policy;
		return () -> {
			SearchDump.RecordedGrid rec = new SearchDump.RecordedGrid();
			rec.worldHeight(minY, maxY);
			for (int s = 0; s < copies.size(); s++) {
				SectionCache sec = owners.get(s);
				Entry[] copy = copies.get(s);
				for (int i = 0; i < copy.length; i++) {
					Entry e = copy[i];
					if (e == null || e.cell.isUnloaded()) continue;
					int x = (sec.sx << 4) | (i & 15), y = (sec.sy << 4) | (i >> 8), z = (sec.sz << 4) | ((i >> 4) & 15);
					Double dig = digs.get(Goal.key(x, y, z));
					boolean holdsUp = dig != null && dig.isInfinite();
					rec.put(x, y, z, e.cell, e.canBreak && !holdsUp, e.canPlace, e.danger,
						penalties.getOrDefault(Goal.key(x, y, z), 0.0), dig == null || holdsUp ? NavCosts.BREAK_PENALTY_TICKS : dig);
					if (e.pressurePlate) rec.addPressurePlate(x, y, z);
					if (!partialStopAllowed(pol, x, y, z)) rec.forbidPartialStop(x, y, z);
				}
			}
			for (int[] sw : ironSwitches) rec.addIronSwitch(sw[0], sw[1], sw[2], sw[3], sw[4], sw[5]);
			for (List<Integer> b : breathEdges) {
				rec.addBreathBlocked(b.get(0), b.get(1), b.get(2), b.get(3), b.get(4), b.get(5));
			}
			return rec;
		};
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
		cache = new SectionCache(chunk, sx, sy, sz);
		sections.put(sk, cache);
		return cache;
	}

	private Entry entry(int x, int y, int z) {
		if (y < minY || y > maxY) return Entry.OUTSIDE_WORLD;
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
		// 只看規則：那一格現在是什麼(能不能直接放上去)由各動作看格子，同一步先挖掉再放的(開路把岩漿塊換成路面)也照樣准
		boolean canPlace = true;
		if (policy != null) {
			canBreak = cell.breakable() && policy.breaks().allows(x, y, z, state);
			canPlace = !policy.noScaffold().contains(x, y, z);
		} else {
			canBreak = cell.breakable();
		}

		double danger = dangerOf(policy, x, y, z);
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

	/** (x, y, z) 這個落腳格照 {@code policy} 的危險成本倍數(貼著火與岩漿、威脅圈、逃出龍息時還在雲裡)；沒有危險是 1。 */
	static double dangerOf(PathPolicy policy, int x, int y, int z) {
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
		return entry(x, y, z).canBreak && Double.isFinite(digPenalty(x, y, z));
	}

	@Override
	public double breakPenaltyTicks(int x, int y, int z) {
		return digPenalty(x, y, z);
	}

	private double digPenalty(int x, int y, int z) {
		if (policy == null || !entry(x, y, z).canBreak) return NavCosts.BREAK_PENALTY_TICKS;
		return digPenalties.computeIfAbsent(Goal.key(x, y, z), _ -> {
			BlockPos pos = new BlockPos(x, y, z);
			if (holdsUpProtected(level, policy.breaks(), pos)) return Double.POSITIVE_INFINITY;
			if (policy.breaks().ownScaffold(x, y, z, level.getBlockState(pos))) return NavCosts.OWN_SCAFFOLD_BREAK_PENALTY_TICKS;
			return penaltyNearProtected(x, y, z);
		});
	}

	/**
	 * 照 (x,y,z) 周圍一圈 26 格裡有沒有尋路不能拆的方塊(別人的建材與傢俱、自己正式放的方塊)決定挖它的加價：
	 * 直接貼著的最貴，只在斜角碰到的次之，都沒有就是一般的。基岩這類本來就敲不掉的不算，開路自己走過的路面也不算
	 * ({@link PathPolicy.BreakRule#ownRoad})。
	 */
	private double penaltyNearProtected(int x, int y, int z) {
		double penalty = NavCosts.BREAK_PENALTY_TICKS;
		for (int dx = -1; dx <= 1; dx++) {
			for (int dy = -1; dy <= 1; dy++) {
				for (int dz = -1; dz <= 1; dz++) {
					if (dx == 0 && dy == 0 && dz == 0) continue;
					Entry near = entry(x + dx, y + dy, z + dz);
					if (near.canBreak || near.cell.isUnloaded()) continue;
					BlockPos at = new BlockPos(x + dx, y + dy, z + dz);
					BlockState state = level.getBlockState(at);
					if (state.isAir() || state.getDestroySpeed(level, at) < 0.0f) continue;
					if (policy.breaks().ownRoad(x + dx, y + dy, z + dz)) continue;
					if (Math.abs(dx) + Math.abs(dy) + Math.abs(dz) == 1) return NavCosts.TOUCHING_PROTECTED_BREAK_PENALTY_TICKS;
					penalty = NavCosts.BESIDE_PROTECTED_BREAK_PENALTY_TICKS;
				}
			}
		}
		return penalty;
	}

	/**
	 * 挖掉 {@code pos} 會不會讓緊貼它(六個共面的鄰格)、尋路不能拆的方塊掉落：照原版的規則待不住({@link SupportCheck})，
	 * 或上面那一格是會掉下來的方塊(26.3 {@code Fallable}：沙、礫石、混凝土粉末、鐵砧，這一類不走 {@code canSurvive})。
	 * 照即時的世界算：搜尋時問一次，實際開挖前與挖掘途中再問({@code DigDrivers.checkBreakAllowed})。
	 */
	public static boolean holdsUpProtected(Level level, PathPolicy.BreakRule breaks, BlockPos pos) {
		return protectedHeldUp(level, breaks, pos) != null;
	}

	/** {@link #holdsUpProtected} 成立時，挖掉 {@code pos} 會掉下來的那一格受保護的方塊(第一個找到的)；不會回 null。 */
	static BlockPos protectedHeldUp(Level level, PathPolicy.BreakRule breaks, BlockPos pos) {
		for (Direction side : Direction.values()) {
			BlockPos near = pos.relative(side);
			BlockState state = level.getBlockState(near);
			if (state.isAir()) continue;
			boolean falls = side == Direction.UP && state.getBlock() instanceof Fallable;
			// 完整的方塊不靠鄰格撐著：先用這個便宜的條件篩掉地形裡絕大多數的鄰格，再問守門員
			if (!falls && state.isCollisionShapeFullBlock(level, near)) continue;
			if (breaks.allows(near.getX(), near.getY(), near.getZ(), state)) continue;
			if (falls || SupportCheck.restsOn(level, near, state, pos)) return near;
		}
		return null;
	}

	@Override
	public boolean canPlace(int x, int y, int z) {
		return entry(x, y, z).canPlace;
	}

	/**
	 * 不准挖的格子是哪一種保護：守門員不准拆的照它的分類({@link PathPolicy.BreakRule#denial})；守門員准、但挖了會讓緊貼它的受保護方塊掉下來的
	 * ({@link #holdsUpProtected})說是哪一格、什麼方塊。根本挖不動的(基岩、鐵門)與准挖的回 null。
	 */
	@Override
	public String breakDenial(int x, int y, int z) {
		Entry e = entry(x, y, z);
		if (policy == null || !e.cell.isKnown() || !e.cell.breakable()) return null;
		BlockPos pos = new BlockPos(x, y, z);
		if (!e.canBreak) return policy.breaks().denial(x, y, z, level.getBlockState(pos));
		if (Double.isFinite(digPenalty(x, y, z))) return null;
		BlockPos held = protectedHeldUp(level, policy.breaks(), pos);
		return held == null ? null : "breaking it would drop the protected " + blockText(level, held) + " resting on it, on " + Fmt.pos(held);
	}

	/** 這一格現在是什麼方塊({@link #blockText})；沒載入、等伺服器確認的照那樣說。 */
	@Override
	public String describe(int x, int y, int z) {
		Entry e = entry(x, y, z);
		if (e == Entry.UNLOADED) return "not loaded";
		if (e == Entry.UNCONFIRMED) return "a block change not yet confirmed by the server";
		if (e == Entry.OUTSIDE_WORLD) return "outside the world height";
		return blockText(level, new BlockPos(x, y, z));
	}

	/**
	 * 回報用的方塊名稱：註冊名稱去掉 {@code minecraft:}；液體方塊說是源頭、往下流還是平流與它的高度
	 * (26.3 javap：{@code FlowingFluid.FALLING}、{@code FluidState.isSource}、{@code getAmount})；含水的方塊加 {@code waterlogged}。
	 * 例：{@code nether_bricks}、{@code lava (falling)}、{@code lava (source)}、{@code water (flowing, level 5)}。
	 */
	public static String blockText(Level level, BlockPos pos) {
		BlockState st = level.getBlockState(pos);
		String name = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
		FluidState fluid = st.getFluidState();
		if (fluid.isEmpty()) return name;
		if (!(st.getBlock() instanceof LiquidBlock)) return name + " (waterlogged)";
		if (fluid.isSource()) return name + " (source)";
		if (fluid.hasProperty(FlowingFluid.FALLING) && fluid.getValue(FlowingFluid.FALLING)) return name + " (falling)";
		return name + " (flowing, level " + fluid.getAmount() + ")";
	}

	@Override
	public double dangerMultiplier(int x, int y, int z) {
		return entry(x, y, z).danger;
	}

	@Override
	public boolean breathBlocked(int ax, int ay, int az, int bx, int by, int bz) {
		if (policy == null || policy.clouds().isEmpty()) return false;
		boolean blocked = Hazards.breathPathBlocked(ax + 0.5, ay, az + 0.5, bx + 0.5, by, bz + 0.5,
			policy.clouds(), policy.escapingBreath());
		if (blocked) breathBlockedSeen.add(List.of(ax, ay, az, bx, by, bz));
		return blocked;
	}

	/** 部分路徑不停在龍息雲邊(離雲邊不到落腳的距離)，也不停在貼著火與岩漿的格子。 */
	@Override
	public boolean partialStopAllowed(int x, int y, int z) {
		return partialStopAllowed(policy, x, y, z);
	}

	private static boolean partialStopAllowed(PathPolicy policy, int x, int y, int z) {
		if (policy == null) return true;
		return Hazards.breathFoothold(x + 0.5, y, z + 0.5, policy.clouds())
			&& !policy.burnCosts().containsKey(new BlockPos(x, y, z));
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

	/** 執行期找到的可觸發鐵門手動開關(按鈕或拉桿)。 */
	record ManualSwitch(BlockPos pos, boolean powered, Direction face) {
	}

	/** 檢查按鈕或拉桿當下是否已處於供電狀態。 */
	static boolean isSwitchPowered(BlockState state) {
		Block b = state.getBlock();
		if (b instanceof ButtonBlock) return state.getValue(ButtonBlock.POWERED);
		if (b instanceof LeverBlock) return state.getValue(LeverBlock.POWERED);
		return false;
	}

	/** 執行期尋找玩家觸及範圍內、位於正確一側且會供電給鐵門的手動開關(按鈕優先於拉桿)。 */
	static ManualSwitch findReachableManualSwitch(Level level, LocalPlayer player, BlockPos doorPos,
												  DoorwayPolicy.Dir moveDir, boolean exiting) {
		if (level == null || player == null || doorPos == null || moveDir == null) return null;
		BlockState doorState = level.getBlockState(doorPos);
		BlockPos doorLower = (doorState.hasProperty(DoorBlock.HALF) && doorState.getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER)
			? doorPos.below() : doorPos;
		BlockPos doorUpper = doorLower.above();
		Vec3 eye = player.getEyePosition();

		ManualSwitch best = null;
		double bestScore = Double.MAX_VALUE;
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
					BlockState swState = level.getBlockState(sw);
					Block b = swState.getBlock();
					boolean isButton = b instanceof ButtonBlock;
					boolean isLever = b instanceof LeverBlock;
					if (!isButton && !isLever) continue;
					boolean powered = isSwitchPowered(swState);
					// 拉桿已開著卻仍未開門多半接錯或反向，不亂扳開著的拉桿；按鈕已按下時可回傳等待門同步
					if (isLever && powered) continue;
					AttachFace attach = swState.getValue(FaceAttachedHorizontalDirectionalBlock.FACE);
					DoorwayPolicy.Dir wallFacing = CellClassifier.toDir(swState.getValue(HorizontalDirectionalBlock.FACING));
					if (!exiting && !DoorwayPolicy.isSwitchReachableSide(doorLower.getX(), doorLower.getZ(), sx, sz,
						moveDir, attach == AttachFace.WALL, wallFacing)) {
						continue;
					}
					if (!manualSwitchPowersDoor(level, sw, swState, doorLower, doorUpper)) continue;
					if (!Reach.canReach(player, sw)) continue;
					BlockHitResult hit = Reach.sightLine(level, player, eye, sw);
					if (hit == null) continue;
					double score = eye.distanceToSqr(hit.getLocation()) + (isButton ? 0.0 : 1.0);
					if (score < bestScore) {
						bestScore = score;
						best = new ManualSwitch(sw.immutable(), powered, hit.getDirection());
					}
				}
			}
		}
		return best;
	}

	static boolean platePowersDoor(BlockGetter access, BlockPos platePos, BlockPos doorLower) {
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

	/** 即時世界裡 {@code pos} 這一格的分類(不看露天、挖掘時間用空手估)。 */
	static Cell liveCell(Level level, BlockPos pos) {
		return CellClassifier.classify(level, pos, level.getBlockState(pos), false, CellClassifier::handBreakTicks);
	}

	/** 紀錄用：即時世界裡這一格的方塊狀態，連同屬性(例如水的 {@code level}、含不含水)。 */
	static String stateText(Level level, BlockPos pos) {
		return BlockStateParser.serialize(level.getBlockState(pos));
	}

	/** 站在 {@code floor} 這格地板上時，導航是不是認定腳就在地板這格(半磚、地毯這類低地板)。 */
	public static boolean isLowFloor(Level level, BlockPos floor) {
		return level != null && floor != null && liveCell(level, floor).lowFloor();
	}

	/** 直接讀即時世界的格子(不經視窗、不套政策；不准挖也不准放)：導航外判斷站位用。 */
	public static NavGrid liveGrid(Level level) {
		return new NavGrid() {
			@Override
			public Cell cell(int x, int y, int z) {
				return liveCell(level, new BlockPos(x, y, z));
			}

			@Override
			public boolean canBreak(int x, int y, int z) {
				return false;
			}

			@Override
			public boolean canPlace(int x, int y, int z) {
				return false;
			}
		};
	}

	/** 讀取 (x, y, z) 在即時世界的實際站面 Y(站位的定義同 {@link ActionRules#standSurfaceY}，不看頭頂淨空)；若無支撐回傳 NaN。 */
	static double liveStandSurfaceY(Level level, int x, int y, int z) {
		BlockPos feetPos = new BlockPos(x, y, z);
		Cell feet = liveCell(level, feetPos);
		if (feet.lowFloor()) {
			return y + feet.maxY();
		}
		Cell below = liveCell(level, feetPos.below());
		if (below.floorBelowFeet()) {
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

	/** 這一格現在的方塊(記下導航點開的是哪一扇門)。 */
	static Block blockAt(Level level, BlockPos pos) {
		return level.getBlockState(pos).getBlock();
	}

	/** 這一格還是 {@code block} 這種門或柵欄門，而且開著。 */
	static boolean doorOpen(Level level, BlockPos pos, Block block) {
		return doorOpen(level.getBlockState(pos), block);
	}

	static boolean doorOpen(BlockState state, Block block) {
		if (!state.is(block)) return false;
		if (state.getBlock() instanceof FenceGateBlock) return state.getValue(FenceGateBlock.OPEN);
		if (state.getBlock() instanceof DoorBlock) return state.getValue(DoorBlock.OPEN);
		return false;
	}

	/** 把 {@code pos} 的門或柵欄門關上的話，門板(關著時的碰撞箱；門是上下兩格)會不會碰到 {@code body}。 */
	static boolean shutDoorHits(Level level, BlockPos pos, AABB body) {
		BlockState state = level.getBlockState(pos);
		BlockState shut;
		int halves;
		if (state.getBlock() instanceof FenceGateBlock) {
			shut = state.setValue(FenceGateBlock.OPEN, false);
			halves = 1;
		} else if (state.getBlock() instanceof DoorBlock) {
			shut = state.setValue(DoorBlock.OPEN, false);
			halves = 2;
		} else {
			return false;
		}
		for (AABB part : shut.getCollisionShape(level, pos).toAabbs()) {
			for (int i = 0; i < halves; i++) {
				if (part.move(pos.above(i)).intersects(body)) return true;
			}
		}
		return false;
	}

	/** 檢查路徑上未來某一步的關鍵方塊(落腳支撐、腳格、頭格)是否仍與規劃當時相容(偵測方塊更新重算)。 */
	static boolean isUpcomingStepValid(Level level, PathStep step, NavWindow planWindow) {
		if (!level.getChunkSource().hasChunk(step.toX() >> 4, step.toZ() >> 4)) return false;
		// 若此步本身要改方塊，留給執行器或完整驗證處理；這裡專抓純通行步的新增障礙/地板消失/致命危險
		if (!step.changes().isEmpty()) return true;
		BlockPos toFeet = new BlockPos(step.toX(), step.toY(), step.toZ());
		BlockPos toHead = toFeet.above();
		BlockPos toBelow = toFeet.below();
		Cell feetNow = liveCell(level, toFeet);
		Cell headNow = liveCell(level, toHead);
		Cell belowNow = liveCell(level, toBelow);
		// 規劃當下即為岩漿內保命逃生的 SWIM 步：仍需在岩漿且無碰撞障礙，不能被誤判成新增岩漿而觸發無限重算
		boolean plannedLavaSwim = step.kind() == MoveKind.SWIM
			&& planWindow != null && planWindow.cell(step.toX(), step.toY(), step.toZ()).isLava();
		if (plannedLavaSwim) {
			return feetNow.isLava() && !feetNow.hasCollision() && !headNow.hasCollision();
		}
		if (feetNow.isHarmful() || feetNow.isLava() || headNow.isHarmful() || headNow.isLava()
			|| belowNow.isHarmful() || belowNow.isLava()) {
			return false;
		}
		// 目的地原本可通行/門格，現在突然變成無法通過的實心方塊
		if (!feetNow.passable() && !feetNow.isDoorLike() && !feetNow.isWater() && !feetNow.lowFloor()) {
			return false;
		}
		if (!headNow.passable() && !headNow.isDoorLike() && !headNow.isWater()) {
			return false;
		}
		// 原本要站立的步，腳下支撐消失(終點是梯子或藤蔓時人掛在上面，本來就不需要地板)
		switch (step.kind()) {
			case WALK, DIAGONAL, STEP_UP, STEP_DOWN, FALL, PASS_DOOR, PASS_IRON_DOOR -> {
				if (!feetNow.lowFloor() && !belowNow.solidSupport() && !feetNow.isWater() && !feetNow.isClimbable()) return false;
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
		final int sx, sy, sz;
		final Entry[] entries;

		SectionCache(LevelChunk chunk, int sx, int sy, int sz) {
			this.chunk = chunk;
			this.sx = sx;
			this.sy = sy;
			this.sz = sz;
			this.entries = chunk != null ? new Entry[SECTION_CELLS] : null;
		}
	}

	private record Entry(Cell cell, boolean canBreak, boolean canPlace, double danger, boolean pressurePlate) {
		static final Entry UNLOADED = new Entry(Cell.UNLOADED, false, false, 1.0, false);
		/**
		 * 世界高度範圍外：確定是空的，不能挖也不能放。不當成未載入，
		 * 否則貼著世界底層或頂層走的每一步都會被算成碰到未載入邊界。
		 */
		static final Entry OUTSIDE_WORLD = new Entry(AIR_COVERED, false, false, 1.0, false);
		static final Entry UNCONFIRMED = new Entry(Cell.UNCONFIRMED, false, false, 1.0, false);
	}
}
