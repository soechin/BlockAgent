package blockagent.game.nav;

import blockagent.core.nav.Box3;
import blockagent.core.nav.Cell;
import blockagent.core.world.DoorwayPolicy;
import blockagent.core.world.Hazards;
import blockagent.game.Inv;
import blockagent.game.scan.HazardScan;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.List;

/**
 * 將原版 {@link BlockState} 推導成尋路器用的 {@link Cell} 屬性。
 * 全部由碰撞形狀({@link VoxelShape#toAabbs()})、流體、標籤與 {@link HazardScan}/{@link Hazards} 推導，
 * 不維護逐方塊的手寫表；遊戲與離線替身({@code FakeWorld})共用同一段分類程式。
 */
public final class CellClassifier {
	/** 原版挖掘完成後到開始挖下一格的固定冷卻(26.3 javap {@code MultiPlayerGameMode.destroyDelay = 5})。 */
	public static final double DESTROY_COOLDOWN_TICKS = 5.0;
	/** 玩家站立於單格頂面時，方塊頂面中央至少要覆蓋的最小半寬(排除柵欄/鐵欄杆/玻璃片等窄條)。 */
	private static final double SUPPORT_CENTER_MIN = 0.25;
	private static final double SUPPORT_CENTER_MAX = 0.75;
	/** 單格支撐面容許的最高高度(排除柵欄/石牆 1.5 格高)。 */
	private static final double SUPPORT_MAX_Y = 1.0 + 1e-6;
	/**
	 * 沒有正確工具時平常還肯挖的單格時間上限(tick，不含冷卻)。設計取捨：有路可繞時不徒手去鑿石頭牆。
	 * 26.3 原版 {@code BlockBehaviour.getDestroyProgress} 無正確工具除數為 100：地獄岩(硬度 0.4)40 tick 在上限內，
	 * 石頭(硬度 1.5)150 tick、圓石 200 tick、深板岩 300 tick 都超過；上限落在 40 與 150 之間哪裡結果都一樣。
	 * 人被關住時不套這個上限(見 {@link #snapshotTools(Player, boolean)})。
	 */
	private static final double MAX_WRONG_TOOL_BREAK_TICKS = 60.0;

	private CellClassifier() {
	}

	/** 挖掘時間估算器(搜尋開始時自背包快照一份，搜尋期間不再觸碰可變背包)。 */
	@FunctionalInterface
	public interface BreakEstimator {
		/** 回傳破壞 {@code state} 所需的預估 tick(含冷卻)；無法破壞回傳正無限大。 */
		double estimateTicks(BlockGetter level, BlockPos pos, BlockState state);
	}

	/** 建立以目前玩家背包最佳預設工具(不拿珍貴/附魔工具、不拿劍)為基準的不可變估算器。 */
	public static BreakEstimator snapshotTools(Player player) {
		return snapshotTools(player, false);
	}

	/**
	 * 同 {@link #snapshotTools(Player)}；{@code slowDig} 為 true 時沒有正確工具的方塊不管要挖多久都照實估，
	 * 只在人被關住、不挖就哪裡都去不了時用。
	 */
	public static BreakEstimator snapshotTools(Player player, boolean slowDig) {
		List<ItemStack> tools = new ArrayList<>();
		if (player != null) {
			for (int i = 0; i < Inv.MAIN_SIZE; i++) {
				ItemStack s = player.getInventory().getItem(i);
				if (!s.isEmpty()) tools.add(s.copy());
			}
		}
		return (level, pos, state) -> estimateWithStacks(level, pos, state, tools, slowDig);
	}

	/** 只用徒手的預設估算器(供離線快照與無玩家測試用)。 */
	public static double handBreakTicks(BlockGetter level, BlockPos pos, BlockState state) {
		return estimateWithStacks(level, pos, state, List.of(), false);
	}

	private static double estimateWithStacks(BlockGetter level, BlockPos pos, BlockState state, List<ItemStack> stacks,
											 boolean slowDig) {
		float hardness = state.getDestroySpeed(level, pos);
		if (hardness < 0.0f) return Double.POSITIVE_INFINITY;
		if (hardness == 0.0f) return 1.0;

		float bestSpeed = 1.0f;
		boolean bestCorrect = !state.requiresCorrectToolForDrops();
		for (ItemStack s : stacks) {
			if (!Inv.worthDigging(s, state)) continue;
			float sp = s.getDestroySpeed(state);
			boolean corr = !state.requiresCorrectToolForDrops() || s.isCorrectToolForDrops(state);
			if ((corr && !bestCorrect) || (corr == bestCorrect && sp > bestSpeed)) {
				bestSpeed = sp;
				bestCorrect = corr;
			}
		}
		// 26.3 javap BlockBehaviour.getDestroyProgress: speed / hardness / (correctTool ? 30 : 100)
		double divisor = bestCorrect ? 30.0 : 100.0;
		double progressPerTick = bestSpeed / (hardness * divisor);
		if (progressPerTick <= 0.0) return Double.POSITIVE_INFINITY;
		double rawTicks = Math.ceil(1.0 / progressPerTick);
		if (!slowDig && state.requiresCorrectToolForDrops() && !bestCorrect && rawTicks > MAX_WRONG_TOOL_BREAK_TICKS) {
			return Double.POSITIVE_INFINITY;
		}
		return rawTicks + DESTROY_COOLDOWN_TICKS;
	}

	/** 依原版碰撞形狀、流體、標籤與危險規則分類單一方塊。 */
	public static Cell classify(BlockGetter level, BlockPos pos, BlockState state,
								boolean openSky, BreakEstimator breakEstimator) {
		FluidState fs = state.getFluidState();
		Cell.FluidKind fluid = fs.is(FluidTags.LAVA) ? Cell.FluidKind.LAVA
			: (fs.is(FluidTags.WATER) ? Cell.FluidKind.WATER : Cell.FluidKind.NONE);

		Cell.ClimbKind climb = Cell.ClimbKind.NONE;
		if (state.is(BlockTags.CLIMBABLE)) {
			climb = state.getBlock() instanceof LadderBlock ? Cell.ClimbKind.LADDER : Cell.ClimbKind.VINE;
		}

		Cell.DoorKind door = Cell.DoorKind.NONE;
		DoorwayPolicy.Dir doorFacing = null;
		boolean doorRightHinge = false;
		boolean doorOpen = false;
		boolean doorPowered = false;
		Block block = state.getBlock();
		if (block instanceof DoorBlock db) {
			door = db.type().canOpenByHand() ? Cell.DoorKind.WOOD_DOOR : Cell.DoorKind.IRON_DOOR;
			doorFacing = toDir(state.getValue(DoorBlock.FACING));
			doorRightHinge = state.getValue(DoorBlock.HINGE) == DoorHingeSide.RIGHT;
			doorOpen = state.getValue(DoorBlock.OPEN);
			doorPowered = state.getValue(DoorBlock.POWERED);
		} else if (block instanceof FenceGateBlock) {
			door = Cell.DoorKind.FENCE_GATE;
			doorFacing = toDir(state.getValue(FenceGateBlock.FACING));
			doorOpen = state.getValue(FenceGateBlock.OPEN);
			doorPowered = state.getValue(FenceGateBlock.POWERED);
		}

		Cell.HazardKind hazard = classifyHazard(state, fluid);

		VoxelShape shape = state.getCollisionShape(level, pos);
		List<Box3> boxes;
		double minY;
		double maxY;
		if (shape.isEmpty()) {
			boxes = List.of();
			minY = 0.0;
			maxY = 0.0;
		} else {
			List<AABB> aabbs = shape.toAabbs();
			boxes = new ArrayList<>(aabbs.size());
			for (AABB b : aabbs) {
				boxes.add(new Box3(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ));
			}
			minY = shape.min(Direction.Axis.Y);
			maxY = shape.max(Direction.Axis.Y);
		}

		boolean harmful = hazard == Cell.HazardKind.LAVA || hazard == Cell.HazardKind.FIRE
			|| hazard == Cell.HazardKind.CONTACT_DAMAGE || hazard == Cell.HazardKind.SNARE;

		boolean solidSupport = false;
		if (!boxes.isEmpty() && door == Cell.DoorKind.NONE && !harmful && fluid != Cell.FluidKind.LAVA
			&& maxY <= SUPPORT_MAX_Y && hasStableTopSurface(boxes)) {
			solidSupport = true;
		}

		boolean passable;
		if (harmful || fluid == Cell.FluidKind.LAVA) {
			passable = false;
		} else if (door != Cell.DoorKind.NONE) {
			passable = doorOpen;
		} else if (climb == Cell.ClimbKind.LADDER) {
			// 梯子貼在單側牆面(厚 3/16 = 0.1875)，格心 [0.2, 0.8] 完全可容納玩家碰撞箱(寬 0.6)
			passable = true;
		} else if (boxes.isEmpty()) {
			passable = true;
		} else {
			// 半磚、地毯、2–5 層雪等低方塊(maxY <= 0.5 且有穩定頂面)可踏入並在格內站立
			passable = solidSupport && maxY <= Cell.LOW_FLOOR_MAX_Y;
		}

		boolean replaceable = state.canBeReplaced() && fluid != Cell.FluidKind.LAVA;
		boolean falling = block instanceof FallingBlock;
		float hardness = state.getDestroySpeed(level, pos);
		boolean breakable = hardness >= 0.0f && door != Cell.DoorKind.IRON_DOOR;
		double breakTicks = breakable ? breakEstimator.estimateTicks(level, pos, state) : Double.POSITIVE_INFINITY;

		return new Cell(Cell.StateKind.KNOWN, minY, maxY, boxes, solidSupport, passable, replaceable,
			fluid, climb, door, doorFacing, doorRightHinge, doorOpen, doorPowered,
			hazard, falling, breakable, openSky, breakTicks);
	}

	private static Cell.HazardKind classifyHazard(BlockState state, Cell.FluidKind fluid) {
		if (fluid == Cell.FluidKind.LAVA || HazardScan.isLava(state)) return Cell.HazardKind.LAVA;
		if (HazardScan.isFire(state)) return Cell.HazardKind.FIRE;
		if (HazardScan.snares(state)) return Cell.HazardKind.SNARE;
		if (state.getBlock() instanceof NetherPortalBlock) return Cell.HazardKind.PORTAL;
		if (state.getBlock() instanceof CampfireBlock && state.hasProperty(CampfireBlock.LIT) && !state.getValue(CampfireBlock.LIT)) {
			return Cell.HazardKind.NONE;
		}
		String path = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
		if (Hazards.HURT_INSIDE.contains(path) || Hazards.HURT_ON.contains(path) || Hazards.CACTUS.equals(path)) {
			return Cell.HazardKind.CONTACT_DAMAGE;
		}
		return Cell.HazardKind.NONE;
	}

	/** 檢查碰撞箱集合是否覆蓋格子中心 [0.25, 0.75]^2 的穩定落腳區域(排除柵欄、石牆、鐵欄杆、玻璃片等窄條)。 */
	private static boolean hasStableTopSurface(List<Box3> boxes) {
		// 單一箱子直接覆蓋中心區(絕大多數方塊：整格、半磚、地毯、雪層、耕地、箱子、靈魂沙、床、附魔台)
		for (Box3 b : boxes) {
			if (b.minX() <= SUPPORT_CENTER_MIN && b.maxX() >= SUPPORT_CENTER_MAX
				&& b.minZ() <= SUPPORT_CENTER_MIN && b.maxZ() >= SUPPORT_CENTER_MAX) {
				return true;
			}
		}
		// 複合形狀(如樓梯內角/外角)：檢查中心四角取樣點是否皆落在某個碰撞箱內
		double[] pts = {SUPPORT_CENTER_MIN, SUPPORT_CENTER_MAX};
		for (double px : pts) {
			for (double pz : pts) {
				boolean covered = false;
				for (Box3 b : boxes) {
					if (px >= b.minX() && px <= b.maxX() && pz >= b.minZ() && pz <= b.maxZ()) {
						covered = true;
						break;
					}
				}
				if (!covered) return false;
			}
		}
		return true;
	}

	public static DoorwayPolicy.Dir toDir(Direction d) {
		return switch (d) {
			case NORTH -> DoorwayPolicy.Dir.NORTH;
			case EAST -> DoorwayPolicy.Dir.EAST;
			case SOUTH -> DoorwayPolicy.Dir.SOUTH;
			case WEST -> DoorwayPolicy.Dir.WEST;
			default -> null;
		};
	}
}
