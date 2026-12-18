package blockagent.core.nav;

/**
 * 尋路動作的契約清單：每種走法歸屬三類之一，並明確宣告是否要挖/放、是否用手、
 * 途中能否安全中斷、以及執行逾時上限(tick)。搜尋展開、採用前重查、執行器與 {@code handsFree}/{@code canReroute}
 * 全部讀這張表。
 *
 * <p>逾時上限是設計取捨：取這個動作正常耗時的好幾倍(平走一格約 4 tick 給 30；要挖的動作照最慢的可挖方塊加上換工具)，
 * 只用來發現卡住，超過就加短暫懲罰重算。各值沒有對照實際耗時分布量過(未驗證)。
 */
public enum MoveKind {
	// ---- 第一類：利用既有通道(一、二階段皆可用) ----
	WALK(Category.EXISTING, false, false, false, true, false, 30),
	DIAGONAL(Category.EXISTING, false, false, false, true, false, 35),
	STEP_UP(Category.EXISTING, false, false, false, false, false, 40),
	STEP_DOWN(Category.EXISTING, false, false, false, false, false, 40),
	FALL(Category.EXISTING, false, false, false, false, false, 80),
	SWIM(Category.EXISTING, false, false, false, true, false, 50),
	EXIT_WATER(Category.EXISTING, false, false, false, false, false, 60),
	CLIMB_UP(Category.EXISTING, false, false, false, true, false, 40),
	CLIMB_DOWN(Category.EXISTING, false, false, false, true, false, 40),
	PASS_DOOR(Category.EXISTING, false, false, true, true, false, 60),
	PASS_IRON_DOOR(Category.EXISTING, false, false, true, true, false, 80),

	// ---- 第二類：局部修整地形(固定複合動作，最多改 1 格，兩端立於未改方塊；一、二階段皆可用) ----
	/** 削掉擋在身體/頭頂位置的一格再走過去或跨上既有高地。 */
	SHAVE_AND_STEP(Category.LOCAL_SHAPING, true, false, true, false, false, 200),
	/** 腳下墊一格再跨上原有的 2 格高地。 */
	STEP_PILLAR_TO_LEDGE(Category.LOCAL_SHAPING, false, true, true, false, true, 120),
	/** 補一格缺口再走過去(兩端皆立於既有方塊)。 */
	FILL_GAP_AND_CROSS(Category.LOCAL_SHAPING, false, true, true, false, true, 120),

	// ---- 第三類：開闢新通道(規則與驅動准許時才用) ----
	DIG_HORIZONTAL(Category.NEW_PASSAGE, true, false, true, false, false, 320),
	DIG_ASCEND(Category.NEW_PASSAGE, true, false, true, false, false, 360),
	DIG_DESCEND(Category.NEW_PASSAGE, true, false, true, false, false, 320),
	DIG_DOWN(Category.NEW_PASSAGE, true, false, true, false, false, 260),
	PILLAR_UP(Category.NEW_PASSAGE, false, true, true, false, true, 140),
	BRIDGE(Category.NEW_PASSAGE, false, true, true, false, true, 140),
	/**
	 * 鋪路面(開路專用，見 {@code PathRules.builds})：前方的落腳面是岩漿，或是站上去會受傷的方塊(岩漿塊)，
	 * 挖掉擋路的格子、把落腳面換成實心方塊再走上去；兩側同一層的岩漿站上去之後一併填實。
	 */
	PAVE(Category.NEW_PASSAGE, false, true, true, false, true, 200);

	/** 三類動作分層。 */
	public enum Category {
		/** 利用既有通道：平走、斜走、上下台階、墜落、游泳、攀爬、過門。 */
		EXISTING,
		/** 局部修整地形：最多改 1 格的固定複合動作，和繞路直接比成本。 */
		LOCAL_SHAPING,
		/** 開闢新通道：穿牆、鑿地/頂、垂直開挖、連續墊高、長距離搭橋。 */
		NEW_PASSAGE
	}

	private final Category category;
	private final boolean requiresBreak;
	private final boolean requiresPlace;
	private final boolean usesHands;
	private final boolean safeToCancel;
	private final boolean scaffoldPlace;
	private final int defaultTimeoutTicks;

	MoveKind(Category category, boolean requiresBreak, boolean requiresPlace, boolean usesHands,
			 boolean safeToCancel, boolean scaffoldPlace, int defaultTimeoutTicks) {
		this.category = category;
		this.requiresBreak = requiresBreak;
		this.requiresPlace = requiresPlace;
		this.usesHands = usesHands;
		this.safeToCancel = safeToCancel;
		this.scaffoldPlace = scaffoldPlace;
		this.defaultTimeoutTicks = defaultTimeoutTicks;
	}

	public Category category() {
		return category;
	}

	public boolean requiresBreak() {
		return requiresBreak;
	}

	public boolean requiresPlace() {
		return requiresPlace;
	}

	public boolean usesHands() {
		return usesHands;
	}

	public boolean safeToCancel() {
		return safeToCancel;
	}

	public boolean isScaffoldPlace() {
		return scaffoldPlace;
	}

	public int defaultTimeoutTicks() {
		return defaultTimeoutTicks;
	}
}
