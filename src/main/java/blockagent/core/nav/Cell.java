package blockagent.core.nav;

import blockagent.core.world.DoorwayPolicy;

import java.util.List;

/**
 * 尋路網格裡單一格子的分類屬性(純資料，不引用 Minecraft 類別)。
 * 未載入({@link StateKind#UNLOADED})與尚未確認的方塊變化({@link StateKind#UNCONFIRMED})各自獨立，絕不當成空氣。
 */
public record Cell(
	StateKind state,
	double minY,
	double maxY,
	List<Box3> boxes,
	boolean solidSupport,
	boolean passable,
	boolean replaceable,
	FluidKind fluid,
	ClimbKind climb,
	DoorKind door,
	DoorwayPolicy.Dir doorFacing,
	boolean doorRightHinge,
	boolean doorOpen,
	boolean doorPowered,
	HazardKind hazard,
	boolean fallingBlock,
	boolean breakable,
	boolean openSky,
	double breakTicks
) {
	public enum StateKind {
		KNOWN,
		UNLOADED,
		UNCONFIRMED
	}

	public enum FluidKind {
		NONE,
		WATER,
		LAVA
	}

	public enum ClimbKind {
		NONE,
		LADDER,
		VINE
	}

	public enum DoorKind {
		NONE,
		WOOD_DOOR,
		IRON_DOOR,
		FENCE_GATE
	}

	public enum HazardKind {
		NONE,
		FIRE,
		LAVA,
		CONTACT_DAMAGE,
		SNARE,
		PORTAL
	}

	public Cell {
		boxes = boxes == null ? List.of() : List.copyOf(boxes);
	}

	public static final Cell AIR = new Cell(
		StateKind.KNOWN, 0.0, 0.0, List.of(),
		false, true, true,
		FluidKind.NONE, ClimbKind.NONE, DoorKind.NONE, null, false, false, false,
		HazardKind.NONE, false, false, true, Double.POSITIVE_INFINITY);

	public static final Cell AIR_INDOOR = new Cell(
		StateKind.KNOWN, 0.0, 0.0, List.of(),
		false, true, true,
		FluidKind.NONE, ClimbKind.NONE, DoorKind.NONE, null, false, false, false,
		HazardKind.NONE, false, false, false, Double.POSITIVE_INFINITY);

	public static final Cell UNLOADED = new Cell(
		StateKind.UNLOADED, 0.0, 1.0, List.of(Box3.FULL),
		false, false, false,
		FluidKind.NONE, ClimbKind.NONE, DoorKind.NONE, null, false, false, false,
		HazardKind.NONE, false, false, false, Double.POSITIVE_INFINITY);

	public static final Cell UNCONFIRMED = new Cell(
		StateKind.UNCONFIRMED, 0.0, 1.0, List.of(Box3.FULL),
		false, false, false,
		FluidKind.NONE, ClimbKind.NONE, DoorKind.NONE, null, false, false, false,
		HazardKind.NONE, false, false, false, Double.POSITIVE_INFINITY);

	/** 建立完整方塊(供合成地形測試與模擬墊腳用)。 */
	public static Cell solid(double breakTicks, boolean breakable, boolean openSky) {
		return new Cell(
			StateKind.KNOWN, 0.0, 1.0, List.of(Box3.FULL),
			true, false, false,
			FluidKind.NONE, ClimbKind.NONE, DoorKind.NONE, null, false, false, false,
			HazardKind.NONE, false, breakable, openSky, breakTicks);
	}

	/** 尋路預期放下的暫時墊腳方塊(採用前重查的疊加層用)。 */
	public static Cell scaffold(boolean openSky) {
		return solid(15.0, true, openSky);
	}

	/**
	 * 低地板的頂面高度上限(原版機制：下半磚頂面 0.5 格；玩家站在上面時 {@code y + 0.5} 仍在這一格內，
	 * 而且高度不超過自動跨上的 0.6 格，可以直接踏進這一格)。
	 */
	public static final double LOW_FLOOR_MAX_Y = 0.5 + 1e-6;

	/** 低地板(半磚、地毯、薄雪)：站在它上面時，站位算在它自己這一格。 */
	public boolean lowFloor() {
		return solidSupport && !isDoorLike() && maxY <= LOW_FLOOR_MAX_Y;
	}

	/** 腳下的地板(頂面高於半格的可站方塊)：站在它上面時，站位算在它上面那一格。 */
	public boolean floorBelowFeet() {
		return solidSupport && !isDoorLike() && maxY > LOW_FLOOR_MAX_Y;
	}

	public boolean isKnown() {
		return state == StateKind.KNOWN;
	}

	public boolean isUnloaded() {
		return state == StateKind.UNLOADED;
	}

	public boolean isWater() {
		return fluid == FluidKind.WATER;
	}

	public boolean isLava() {
		return fluid == FluidKind.LAVA || hazard == HazardKind.LAVA;
	}

	public boolean isClimbable() {
		return climb != ClimbKind.NONE;
	}

	public boolean isDoorLike() {
		return door != DoorKind.NONE;
	}

	/**
	 * 關著的柵欄門。門板只占格子中間一條(javap 26.3 {@code FenceGateBlock} 的碰撞形狀 {@code Block.column(16, 4, 0, 24)}，厚 4 像素)，
	 * 人的碰撞箱進不了門板：人被擠進這格時一定也碰到門板同一側的鄰格，那才是不必開門就站得到的地方。
	 */
	public boolean closedGate() {
		return door == DoorKind.FENCE_GATE && !doorOpen;
	}

	/** 方塊本身是否帶會阻礙或傷害的危險(不含傳送門，傳送門依 PathRules.portals 另判)。 */
	public boolean isHarmful() {
		return hazard == HazardKind.FIRE
			|| hazard == HazardKind.LAVA
			|| hazard == HazardKind.CONTACT_DAMAGE
			|| hazard == HazardKind.SNARE
			|| fluid == FluidKind.LAVA;
	}

	/** 此格是否擋住玩家身體(含半格以上或非空碰撞箱且不屬可通行的門/梯/裝飾)。 */
	public boolean hasCollision() {
		return !boxes.isEmpty();
	}

	/** 供合成測試複製修改露天標記。 */
	public Cell withOpenSky(boolean sky) {
		if (openSky == sky) return this;
		return new Cell(state, minY, maxY, boxes, solidSupport, passable, replaceable,
			fluid, climb, door, doorFacing, doorRightHinge, doorOpen, doorPowered,
			hazard, fallingBlock, breakable, sky, breakTicks);
	}

	/** 供合成測試複製修改可否破壞與時間。 */
	public Cell withBreak(boolean canBreak, double ticks) {
		return new Cell(state, minY, maxY, boxes, solidSupport, passable, replaceable,
			fluid, climb, door, doorFacing, doorRightHinge, doorOpen, doorPowered,
			hazard, fallingBlock, canBreak, openSky, ticks);
	}
}
