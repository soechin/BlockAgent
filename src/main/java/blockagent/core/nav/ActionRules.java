package blockagent.core.nav;

import blockagent.core.world.DoorwayPolicy;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * 動作展開與驗證規則(純邏輯)：依固定方向與順序產生合法的 {@link PathStep}，
 * 並供 {@link Pathfinder} 與採用前重查共用同一套前提與成本計算。
 */
public final class ActionRules {
	/** 固定水平四方位順序：北、東、南、西(保證決定性)。 */
	public static final int[][] CARDINALS = {
		{0, -1}, {1, 0}, {0, 1}, {-1, 0}
	};
	/** 固定斜向四方位順序：東北、東南、西南、西北。 */
	/**
	 * 往下找落腳面時至少掃幾格(設計取捨：落進水裡不受摔落上限限制，掃得比上限深才找得到水；
	 * 20 格以內的落水點夠用，更深的當成沒有落點)。
	 */
	public static final int WATER_LANDING_SCAN_BLOCKS = 20;

	public static final int[][] DIAGONALS = {
		{1, -1}, {1, 1}, {-1, 1}, {-1, -1}
	};

	/** 搜尋中的各類拒絕計數(單次搜尋執行緒本地累加)。 */
	public static final class Rejections {
		public int protectedBlock;
		public int noScaffold;
		public int danger;
		/** 被龍息擋下的移動(分開記：龍息幾十秒內會散，失敗時要讓走路的一方知道附近有它)。 */
		public int breath;
		public int unloaded;
		public int fallLimit;
		public int missingMaterial;
		/**
		 * 挖得動、但身上沒有對的工具而徒手太慢的方塊({@code CellClassifier} 把挖掘時間記成無限大)：缺工具，
		 * 分開記，不算進 {@link #protectedBlock}(那是規則不准挖、或根本挖不動的方塊)。
		 */
		public int missingTool;
		/**
		 * 排不下去時才開的明細：每個候選走法被哪一條規則、在哪一格擋下。平常是 null，不收集；開路排路在擋住的那一欄
		 * 重跑一次展開時才給它一個清單({@code RoadPlanner})。
		 */
		public List<Why> why;
		/**
		 * 開著明細時，擋下那一格是什麼方塊從這個網格問({@link NavGrid#describe})：展開時看的那一份(疊上這條路最近幾步的挖放)，
		 * 所以這條路前面幾步剛放、剛挖的格子照放了、挖了說。沒給就照格子的分類說個大概。
		 */
		NavGrid names;
		private MoveKind move;
		private int toX;
		private int toY;
		private int toZ;
		private boolean muted = true;

		/** 開明細(擋下的走法一筆一筆記進 {@link #why})；{@code grid} 回答擋下那一格是什麼方塊。 */
		public void detail(NavGrid grid) {
			why = new ArrayList<>();
			names = grid;
		}

		/** 有沒有開明細(開著才值得組出細的規則文字)。 */
		boolean detailed() {
			return why != null && !muted;
		}

		/** 接下來的擋下記在這個走法(終點 to)名下；{@code kind} 是 null 時記成和走法無關的前提(站不穩這類)。 */
		void trying(MoveKind kind, int x, int y, int z) {
			if (why == null) return;
			move = kind;
			toX = x;
			toY = y;
			toZ = z;
			muted = false;
		}

		/** 接下來的擋下不記(和開路無關的走法：游泳、攀爬、墜落、墊高、搭橋)。 */
		void mute() {
			muted = true;
		}

		/** 記一筆：目前的走法被 {@code rule} 在 (x, y, z) 擋下。回 false，給判斷式直接回傳。 */
		boolean no(String rule, int x, int y, int z) {
			if (detailed()) why.add(new Why(move, toX, toY, toZ, rule, x, y, z, names == null ? null : names.describe(x, y, z)));
			return false;
		}

		/**
		 * 記一筆：(x, y, z) 這一格的東西({@link #thing}：岩漿、水、傳送門、門…)在 {@code where}(例 {@code "in the body cell"})擋下。
		 * 規則文字只在開著明細時組。回 false。
		 */
		boolean noThing(Cell c, String where, int x, int y, int z) {
			if (detailed()) no(thing(c) + " " + where, x, y, z);
			return false;
		}
	}

	/**
	 * 一格裡擋路的東西叫什麼(明細的規則文字用，一格只說一種)：岩漿、水、火、傳送門、會傷人或纏住人的方塊、門、實心方塊。
	 * 方塊確切是什麼另外寫在明細的方塊欄({@link Why#block})。
	 */
	static String thing(Cell c) {
		if (!c.isKnown()) return c.isUnloaded() ? "a part not loaded" : "a block change the server has not confirmed";
		if (c.isLava()) return "lava";
		if (c.isWater()) return "water";
		return switch (c.hazard()) {
			case FIRE -> "fire";
			case PORTAL -> "a portal";
			case CONTACT_DAMAGE -> "a block that hurts on contact";
			case SNARE -> "a block that traps you (cobweb, berry bush)";
			default -> switch (c.door()) {
				case IRON_DOOR -> "an iron door";
				case WOOD_DOOR -> "a door";
				case FENCE_GATE -> "a fence gate";
				default -> c.passable() ? "an open space" : "a solid block";
			};
		};
	}

	/** 格子的分類說得出的方塊(網格答不出確切方塊時用，{@link NavGrid#describe} 的預設)。 */
	static String describeCell(Cell c) {
		if (!c.isKnown()) return c.isUnloaded() ? "not loaded" : "not confirmed by the server";
		if (c.isLava()) return "lava";
		if (c.isWater()) return "water";
		if (c.passable() && c.hazard() == Cell.HazardKind.NONE && c.door() == Cell.DoorKind.NONE && c.boxes().isEmpty()) return "air";
		String t = thing(c);
		return t.startsWith("a ") ? t.substring(2) : t.startsWith("an ") ? t.substring(3) : t;
	}

	/** 明細裡的規則：這一格挖得動，但身上沒有對的工具、徒手挖太慢({@link Rejections#missingTool})。 */
	public static final String RULE_NEEDS_TOOL = "needs a tool you do not have (too slow by hand)";

	/**
	 * 明細裡的規則字頭：規則不准挖這一格({@link NavGrid#canBreak} 是 false)。後面接 {@code ": "} 與網格答得出的原因
	 * ({@link NavGrid#breakDenial}：哪一種保護)；答不出時只有字頭。
	 */
	public static final String RULE_NOT_ALLOWED_TO_BREAK = "not allowed to break";

	/** 明細裡的規則：這一格根本挖不動(原版硬度是負的，例如基岩；或鐵門)。是哪一種看方塊欄。 */
	public static final String RULE_UNBREAKABLE = "cannot be broken at all";

	/** 明細裡的規則片段：要放的方塊四周沒有實心的面可以貼({@link #orderPlacements})；前面接要放的是什麼。 */
	public static final String RULE_NOTHING_TO_ATTACH = "has nothing to attach to";

	/** 明細裡的規則字頭：任務標了這一格不准放方塊({@link NavGrid#canPlace} 是 false：門口、藍圖預留的空位)；後面括號寫要放的是什麼。 */
	public static final String RULE_NO_PLACE = "the task forbids placing a block here";

	/** 明細裡流下來的岩漿那一欄，從擋下那一格往上、往下各最多報幾格(設計取捨：回報長度；說得出流的範圍就夠，再遠照「或更高」「或更低」寫)。 */
	private static final int LAVA_COLUMN_REPORT = 32;

	/** 挖這一格的走法(挖開身體那幾格)不處理的東西：水(挖開會流進來)、鐵門(手開不了)、不准進的傳送門。 */
	private static boolean blocksDigging(Cell c, PathRules rules) {
		return c.isWater() || c.door() == Cell.DoorKind.IRON_DOOR || portalBlocked(c, rules);
	}

	/** 明細：規則不准挖 (x, y, z)，網格答得出是哪一種保護就接在字頭後面。 */
	private static String notAllowedToBreak(NavGrid grid, int x, int y, int z) {
		String d = grid.breakDenial(x, y, z);
		return d == null ? RULE_NOT_ALLOWED_TO_BREAK : RULE_NOT_ALLOWED_TO_BREAK + ": " + d;
	}

	/** 明細裡 {@link Rejections#no} 的規則字頭：這個走法在這裡本來就不適用(例如沒有要挖的，交給一般的走)，不是被擋下。 */
	public static final String NOT_APPLICABLE = "n/a: ";

	/**
	 * 一個候選走法(終點 to)被哪一條規則、在哪一格擋下；{@code move} 是 null 時是和走法無關的前提。
	 * {@code block} 是擋下那一格是什麼方塊({@link NavGrid#describe}；沒開明細時是 null)。
	 */
	public record Why(MoveKind move, int toX, int toY, int toZ, String rule, int x, int y, int z, String block) {
		public Why(MoveKind move, int toX, int toY, int toZ, String rule, int x, int y, int z) {
			this(move, toX, toY, toZ, rule, x, y, z, null);
		}

		public boolean notApplicable() {
			return rule.startsWith(NOT_APPLICABLE);
		}

		@Override
		public String toString() {
			return (move == null ? "start" : move.name()) + " to " + toX + "," + toY + "," + toZ + ": " + rule + " at " + x + "," + y + "," + z
				+ (block == null ? "" : " = " + block);
		}
	}

	private ActionRules() {
	}

	/**
	 * 從 (x, y, z) 展開所有合法鄰居步驟，依固定順序加入 {@code out}。
	 *
	 * @param allowNewPassage 是否允許第三類動作(准許開闢新通道的搜尋為 true，只用既有通道的搜尋為 false)
	 */
	public static void expand(NavGrid grid, PathRules rules, SearchConfig config,
							  int x, int y, int z, int scaffoldUsed, int availableScaffold,
							  boolean allowNewPassage, boolean arrivedOnSolid, Set<MoveKind> drivers,
							  Rejections rej, List<PathStep> out) {
		expand(grid, rules, config, x, y, z, scaffoldUsed, availableScaffold, allowNewPassage, arrivedOnSolid, drivers, false, null, rej, out);
	}

	/**
	 * 同上；開路時另外補路的兩頭的落腳處(見 {@link #withRoadSides})：{@code padHere} 時每一步連 (x, y, z) 這一格一起補(這條路的起點)，
	 * {@code padGoal} 不是 null 時走到它的那一步連落腳那一格一起補(這條路的終點)。
	 */
	public static void expand(NavGrid grid, PathRules rules, SearchConfig config,
							  int x, int y, int z, int scaffoldUsed, int availableScaffold,
							  boolean allowNewPassage, boolean arrivedOnSolid, Set<MoveKind> drivers,
							  boolean padHere, Goal padGoal, Rejections rej, List<PathStep> out) {
		int first = out.size();
		expandAll(grid, rules, config, x, y, z, scaffoldUsed, availableScaffold, allowNewPassage, arrivedOnSolid, drivers, rej, out);
		// 開路：每一步落腳那一格的四邊，掉下去會出事的一起補上(見 withRoadSides)
		if (rules.builds()) {
			for (int i = out.size() - 1; i >= first; i--) {
				PathStep st = out.get(i);
				List<int[]> pads = new ArrayList<>(2);
				if (padHere) pads.add(new int[] {x, y, z});
				if (padGoal != null && reaches(padGoal, grid.cell(st.toX(), st.toY(), st.toZ()), st.toX(), st.toY(), st.toZ())) {
					pads.add(new int[] {st.toX(), st.toY(), st.toZ()});
				}
				rej.trying(st.kind(), st.toX(), st.toY(), st.toZ());
				PathStep wide = withRoadSides(grid, rules, st, pads, scaffoldUsed, availableScaffold, rej);
				if (wide == null) out.remove(i);
				else out.set(i, wide);
			}
		}
	}

	private static void expandAll(NavGrid grid, PathRules rules, SearchConfig config,
								  int x, int y, int z, int scaffoldUsed, int availableScaffold,
								  boolean allowNewPassage, boolean arrivedOnSolid, Set<MoveKind> drivers,
								  Rejections rej, List<PathStep> out) {
		Cell feet = grid.cell(x, y, z);
		if (!feet.isKnown()) {
			rej.unloaded++;
			return;
		}
		int maxFall = maxFall(rules);
		boolean sprint = rules.sprints();
		double flatTick = NavCosts.flatOneBlockTicks(sprint);
		Cell head = grid.cell(x, y + 1, z);
		boolean onClimb = feet.isClimbable();
		double startSurfaceY = standSurfaceY(grid, x, y, z);
		boolean originallyStanding = !Double.isNaN(startSurfaceY);
		boolean standingSolid = originallyStanding || arrivedOnSolid;
		// 明細：起點站不住時記下是哪一格的什麼(腳那一格的水、腳下沒有地板…)，只在收集明細時查
		if (!standingSolid && rej.why != null) {
			rej.trying(null, x, y, z);
			cannotStand(grid, x, y, z, rej);
		}
		boolean inWater = feet.isWater() || (originallyStanding && head.isKnown() && head.isWater());
		boolean inLava = feet.isLava();

		// 1. 攀爬(梯子/藤蔓)
		if (onClimb) {
			if (drivers.contains(MoveKind.CLIMB_UP)) {
				tryClimbUp(grid, rules, x, y, z, rej, out);
			}
			if (drivers.contains(MoveKind.CLIMB_DOWN)) {
				tryClimbDown(grid, rules, x, y, z, rej, out);
			}
		}

		// 2. 水中移動與上岸
		if (inWater) {
			if (drivers.contains(MoveKind.SWIM)) {
				trySwim(grid, rules, x, y, z, rej, out);
			}
			if (drivers.contains(MoveKind.EXIT_WATER)) {
				tryExitWater(grid, rules, x, y, z, rej, out);
			}
		}

		// 2b. 身處岩漿中時的保命逃生：僅當當前節點已在岩漿裡才展開岩漿內游動與上岸(絕不從乾地或水裡踏進岩漿)
		if (inLava) {
			if (drivers.contains(MoveKind.SWIM)) {
				trySwimInLava(grid, rules, x, y, z, rej, out);
			}
			if (drivers.contains(MoveKind.EXIT_WATER)) {
				tryExitLava(grid, rules, x, y, z, rej, out);
			}
		}

		// 3. 水平四向：平走、過門、上台階、下台階、墜落、局部修整、開闢新通道
		if (standingSolid || onClimb) {
			double baseY = originallyStanding ? startSurfaceY : y;
			for (int[] d : CARDINALS) {
				int dx = d[0], dz = d[1];
				int nx = x + dx, nz = z + dz;
				// 先檢查進/出門
				boolean doorHandled = tryDoorStep(grid, rules, drivers, x, y, z, nx, y, nz, dx, dz, flatTick, rej, out);
				if (!doorHandled) {
					if (drivers.contains(MoveKind.WALK)) {
						tryWalk(grid, rules, x, y, z, baseY, nx, y, nz, flatTick, rej, out);
					}
				}
				if (drivers.contains(MoveKind.STEP_UP)) {
					tryStepUp(grid, rules, x, y, z, baseY, !originallyStanding, nx, y + 1, nz, flatTick, rej, out);
				}
				if (drivers.contains(MoveKind.STEP_DOWN)) {
					tryStepDown(grid, rules, x, y, z, baseY, nx, y - 1, nz, flatTick, rej, out);
				}
				if (drivers.contains(MoveKind.FALL)) {
					tryFall(grid, rules, x, y, z, nx, nz, maxFall, flatTick, rej, out);
				}
				// 走進相鄰水域
				if (drivers.contains(MoveKind.SWIM)) {
					tryEnterWater(grid, rules, x, y, z, nx, y, nz, rej, out);
					tryEnterWater(grid, rules, x, y, z, nx, y - 1, nz, rej, out);
				}
				// 走上相鄰懸空梯子/藤蔓，或從平台跨進往下延伸的梯井
				if (drivers.contains(MoveKind.CLIMB_UP) || drivers.contains(MoveKind.CLIMB_DOWN)) {
					tryEnterClimb(grid, rules, drivers, x, y, z, nx, nz, flatTick, rej, out);
				}
				// 第二類：局部修整地形(一、二階段皆可用，walkOnly 時自動關閉；兩端必須立於未改過的既有方塊)
				if (originallyStanding) {
					if (rules.breaks() && drivers.contains(MoveKind.SHAVE_AND_STEP)) {
						tryShaveAndStep(grid, rules, config, x, y, z, baseY, nx, nz, flatTick, rej, out);
					}
					if (rules.places() && drivers.contains(MoveKind.STEP_PILLAR_TO_LEDGE)) {
						tryStepPillarToLedge(grid, rules, config, x, y, z, nx, nz, scaffoldUsed, availableScaffold, flatTick, rej, out);
					}
					if (rules.places() && drivers.contains(MoveKind.FILL_GAP_AND_CROSS)) {
						tryFillGapAndCross(grid, rules, config, x, y, z, dx, dz, scaffoldUsed, availableScaffold, flatTick, rej, out);
					}
				}
				// 第三類：開闢新通道(准許時才展開)
				if (allowNewPassage && standingSolid) {
					if (rules.breaks() && drivers.contains(MoveKind.DIG_HORIZONTAL)) {
						tryDigHorizontal(grid, rules, x, y, z, nx, y, nz, flatTick, rej, out);
					}
					if (rules.breaks() && drivers.contains(MoveKind.DIG_ASCEND)) {
						tryDigAscend(grid, rules, x, y, z, nx, y + 1, nz, flatTick, rej, out);
					}
					if (rules.breaks() && drivers.contains(MoveKind.DIG_DESCEND)) {
						tryDigDescend(grid, rules, x, y, z, nx, y - 1, nz, flatTick, rej, out);
					}
					// 開路站在鋪好的路上往前鋪，不必蹲著搭橋(鋪路涵蓋搭橋)
					boolean paves = rules.builds() && rules.places() && drivers.contains(MoveKind.PAVE);
					if (rules.places() && !paves && drivers.contains(MoveKind.BRIDGE)) {
						tryBridge(grid, rules, x, y, z, nx, y, nz, scaffoldUsed, availableScaffold, rej, out);
					}
					if (paves) {
						tryPave(grid, rules, x, y, z, dx, 0, dz, scaffoldUsed, availableScaffold, rej, out);
						tryPave(grid, rules, x, y, z, dx, -1, dz, scaffoldUsed, availableScaffold, rej, out);
					}
				}
			}

			// 4. 斜走(四角淨空 + 不擠縫)；開路還可以斜著鋪
			if (standingSolid && drivers.contains(MoveKind.DIAGONAL)) {
				for (int[] d : DIAGONALS) {
					tryDiagonal(grid, rules, x, y, z, baseY, x + d[0], y, z + d[1], d[0], d[1], flatTick, rej, out);
				}
			}
			if (allowNewPassage && standingSolid && rules.builds() && rules.places() && drivers.contains(MoveKind.PAVE)) {
				for (int[] d : DIAGONALS) {
					tryPave(grid, rules, x, y, z, d[0], 0, d[1], scaffoldUsed, availableScaffold, rej, out);
				}
			}
			// 開路斜著穿岩石：兩個轉角一起挖開，人沿對角線直走，不開成東一格、北一格的鋸齒
			if (allowNewPassage && standingSolid && rules.builds() && rules.breaks() && drivers.contains(MoveKind.DIG_HORIZONTAL)) {
				for (int[] d : DIAGONALS) {
					for (int dy = -1; dy <= 1; dy++) tryDigDiagonal(grid, rules, x, y, z, d[0], dy, d[1], flatTick, rej, out);
				}
			}

			// 5. 垂直開闢(准許開闢新通道時才展開：往下挖、原地墊高)
			if (allowNewPassage && standingSolid) {
				if (rules.breaks() && drivers.contains(MoveKind.DIG_DOWN)) {
					tryDigDown(grid, rules, x, y, z, maxFall, rej, out);
				}
				if (rules.places() && drivers.contains(MoveKind.PILLAR_UP)) {
					tryPillarUp(grid, rules, x, y, z, scaffoldUsed, availableScaffold, rej, out);
				}
			}
		}
	}

	/**
	 * 驗證單一步驟在目前(可能帶疊加層的) {@code grid}、{@code rules} 與剩餘材料下是否仍然合法。
	 * 供採用前重查呼叫，確保與展開使用完全同一套規則。
	 */
	public static boolean validateStep(NavGrid grid, PathRules rules, SearchConfig config,
									   PathStep step, int availableScaffold) {
		if (step.scaffoldUsed() > availableScaffold) return false;
		if (step.kind().requiresBreak() && !rules.breaks()) return false;
		if (step.kind().requiresPlace() && !rules.places()) return false;
		if (step.kind().category() == MoveKind.Category.LOCAL_SHAPING && !rules.breaks() && !rules.places()) return false;
		List<PathStep> candidates = new ArrayList<>(16);
		Rejections rej = new Rejections();
		boolean allowNew = step.kind().category() == MoveKind.Category.NEW_PASSAGE;
		// 用搜尋時同一份驅動清單展開：有些動作要別種驅動也在才會出現(踏上懸空的梯子要有攀爬驅動)
		expand(grid, rules, config, step.fromX(), step.fromY(), step.fromZ(), 0, availableScaffold,
			allowNew, false, config.enabledDrivers(), rej, candidates);
		// 開路的兩頭多補的落腳處(見 withRoadSides)：搜尋時這一步可能連起點、終點的落腳處一起補，照同樣的補法再展開比對
		if (rules.builds()) {
			Goal here = new Goal.Block(step.toX(), step.toY(), step.toZ());
			expand(grid, rules, config, step.fromX(), step.fromY(), step.fromZ(), 0, availableScaffold,
				allowNew, false, config.enabledDrivers(), true, null, rej, candidates);
			expand(grid, rules, config, step.fromX(), step.fromY(), step.fromZ(), 0, availableScaffold,
				allowNew, false, config.enabledDrivers(), false, here, rej, candidates);
			expand(grid, rules, config, step.fromX(), step.fromY(), step.fromZ(), 0, availableScaffold,
				allowNew, false, config.enabledDrivers(), true, here, rej, candidates);
		}
		for (PathStep c : candidates) {
			if (c.kind() == step.kind()
				&& c.toX() == step.toX() && c.toY() == step.toY() && c.toZ() == step.toZ()
				&& c.changes().equals(step.changes())) {
				return true;
			}
		}
		return false;
	}

	// ---- 站立與淨空判斷 ----

	/**
	 * 腳在 (x, y, z) 站立時的實際站面世界 Y 座標；站不住(空氣下無支撐、撞頭、浸水、危險、未載入)回傳 NaN。
	 * 同一個站位只對應一格：踩在半磚、地毯這類可踏入的低方塊上時，腳算在低方塊那一格，它上面那格不是站位。
	 */
	public static double standSurfaceY(NavGrid grid, int x, int y, int z) {
		Cell feet = grid.cell(x, y, z);
		Cell head = grid.cell(x, y + 1, z);
		Cell below = grid.cell(x, y - 1, z);
		if (!feet.isKnown() || !head.isKnown() || !below.isKnown()) return Double.NaN;
		if (feet.isWater() || feet.isLava() || head.isWater() || head.isLava()) return Double.NaN;
		if (feet.isHarmful() || head.isHarmful()) return Double.NaN;
		if (below.isHarmful() || below.isLava()) return Double.NaN;

		double surfaceY;
		if (feet.lowFloor()) {
			surfaceY = y + feet.maxY();
		} else if ((feet.passable() || feet.isDoorLike()) && below.floorBelowFeet()) {
			surfaceY = (y - 1) + below.maxY();
		} else {
			return Double.NaN;
		}
		return hasHeadroom(grid, x, y, z, surfaceY, true) ? surfaceY : Double.NaN;
	}

	/** 碰撞箱踩著的站位格。 */
	public record Stand(int x, int y, int z) {}

	/** 判斷碰撞箱踩在哪一格站面上的高度容許誤差(格；站在地上時玩家的 y 就是站面高度，只留浮點誤差)。 */
	private static final double STAND_SURFACE_TOLERANCE = 1e-3;

	/**
	 * 玩家中心在 (px, py, pz)、腳位算在第 {@code feetY} 層時，碰撞箱(寬 {@link NavCosts#PLAYER_HALF_WIDTH} 的兩倍)踩著、
	 * 站面高度就是 {@code py} 的格子裡離中心最近的一格；都沒有回 null。看上下各一層(腳位算錯一格的薄地板、半磚)。
	 * 關著的柵欄門格({@link Cell#closedGate})不算：算成門格的話往外第一步要穿過門板，尋路就會把門打開
	 * (遊戲測試：宰殺時牛把人擠向門，下一趟從門格出發開了門，牛走出欄)。碰撞箱進不了門板，只碰得到門板同一側的鄰格，
	 * 不必看門的朝向。導航的起點與到了沒都用這一份。
	 */
	public static Stand standUnderBox(NavGrid grid, double px, double py, double pz, int feetY) {
		int x0 = (int) Math.floor(px - NavCosts.PLAYER_HALF_WIDTH), x1 = (int) Math.floor(px + NavCosts.PLAYER_HALF_WIDTH);
		int z0 = (int) Math.floor(pz - NavCosts.PLAYER_HALF_WIDTH), z1 = (int) Math.floor(pz + NavCosts.PLAYER_HALF_WIDTH);
		Stand best = null;
		double bestDistSq = Double.POSITIVE_INFINITY;
		for (int x = x0; x <= x1; x++) {
			for (int z = z0; z <= z1; z++) {
				for (int y = feetY - 1; y <= feetY + 1; y++) {
					if (grid.cell(x, y, z).closedGate()) continue;
					double surface = standSurfaceY(grid, x, y, z);
					if (Double.isNaN(surface) || Math.abs(surface - py) > STAND_SURFACE_TOLERANCE) continue;
					double dx = x + 0.5 - px, dz = z + 0.5 - pz;
					double distSq = dx * dx + dz * dz;
					if (distSq < bestDistSq) {
						bestDistSq = distSq;
						best = new Stand(x, y, z);
					}
				}
			}
		}
		return best;
	}

	/**
	 * 腳在 (x, y, z)、腳那格是 {@code feet} 時算不算到了 {@code goal}。
	 * 踩在低地板上時身體同時佔著上面那格，目標寫的是低地板這格或它上面那格都算到了
	 * (呼叫端挑落腳格時常用「實心方塊的上面那格」，半磚與地毯上面那格本身不是站位)。
	 */
	public static boolean reaches(Goal goal, Cell feet, int x, int y, int z) {
		return goal.reached(x, y, z) || (feet.lowFloor() && goal.reached(x, y + 1, z));
	}

	/** 檢查站面 {@code surfaceY} 上方 1.8 格玩家碰撞箱是否不撞到 (x, y..y+2, z) 的碰撞箱(門格由門規則另判)。 */
	public static boolean hasHeadroom(NavGrid grid, int x, int y, int z, double surfaceY, boolean allowOpenDoor) {
		double ax0 = x + 0.5 - NavCosts.PLAYER_HALF_WIDTH;
		double ax1 = x + 0.5 + NavCosts.PLAYER_HALF_WIDTH;
		double az0 = z + 0.5 - NavCosts.PLAYER_HALF_WIDTH;
		double az1 = z + 0.5 + NavCosts.PLAYER_HALF_WIDTH;
		double ay0 = surfaceY + 1e-4;
		double ay1 = surfaceY + NavCosts.PLAYER_HEIGHT - 1e-4;
		int maxYCell = (int) Math.floor(ay1);
		for (int cy = y; cy <= maxYCell; cy++) {
			Cell c = grid.cell(x, cy, z);
			if (!c.isKnown()) return false;
			if (c.isHarmful() || c.isLava()) return false;
			if (allowOpenDoor && c.isDoorLike()) continue;
			for (Box3 box : c.boxes()) {
				if (box.intersectsShifted(x, cy, z, ax0, ay0, az0, ax1, ay1, az1)) return false;
			}
		}
		return true;
	}

	/** 依走路規則算出實際允許的無水摔落上限(格)；規則為 {@link PathRules#DEFAULT_FALL} 時改用導航預設上限。 */
	public static int maxFall(PathRules rules) {
		return rules.maxFall() > 0 ? rules.maxFall() : NavCosts.DEFAULT_MAX_FALL;
	}

	/** 規則不允許進傳送門且目標格是傳送門方塊時回 {@code true}。 */
	public static boolean portalBlocked(Cell c, PathRules rules) {
		return !rules.portals() && c.hazard() == Cell.HazardKind.PORTAL;
	}

	private static boolean canEnterCell(NavGrid grid, PathRules rules, int x, int y, int z, Rejections rej) {
		Cell c = grid.cell(x, y, z);
		if (!c.isKnown()) {
			rej.unloaded++;
			return rej.no("not loaded", x, y, z);
		}
		if (c.isHarmful() || c.isLava() || portalBlocked(c, rules)) {
			rej.danger++;
			return rej.noThing(c, "in the body cell", x, y, z);
		}
		return c.passable() || rej.no("body cell is solid", x, y, z);
	}

	private static boolean canStandDestination(NavGrid grid, PathRules rules, int x, int y, int z, Rejections rej) {
		Cell feet = grid.cell(x, y, z);
		Cell head = grid.cell(x, y + 1, z);
		Cell below = grid.cell(x, y - 1, z);
		if (!feet.isKnown() || !head.isKnown() || !below.isKnown()) {
			rej.unloaded++;
			return rej.no("not loaded", x, y, z);
		}
		if (portalBlocked(feet, rules) || feet.isHarmful()) {
			rej.danger++;
			return rej.noThing(feet, "at the feet", x, y, z);
		}
		if (portalBlocked(head, rules) || head.isHarmful()) {
			rej.danger++;
			return rej.noThing(head, "at the head", x, y + 1, z);
		}
		if (below.isHarmful()) {
			rej.danger++;
			return rej.noThing(below, "in the floor", x, y - 1, z);
		}
		return !Double.isNaN(standSurfaceY(grid, x, y, z)) || rej.why != null && cannotStand(grid, x, y, z, rej);
	}

	/** 明細：(x, y, z) 為什麼站不住(照 {@link #standSurfaceY} 的檢查順序)。回 false。 */
	private static boolean cannotStand(NavGrid grid, int x, int y, int z, Rejections rej) {
		Cell feet = grid.cell(x, y, z);
		Cell head = grid.cell(x, y + 1, z);
		Cell below = grid.cell(x, y - 1, z);
		if (!feet.isKnown() || !head.isKnown() || !below.isKnown()) return rej.no("not loaded", x, y, z);
		if (feet.isWater()) return rej.no("water at the feet", x, y, z);
		if (head.isWater()) return rej.no("water at the head", x, y + 1, z);
		if (feet.isLava() || feet.isHarmful()) return rej.noThing(feet, "at the feet", x, y, z);
		if (head.isLava() || head.isHarmful()) return rej.noThing(head, "at the head", x, y + 1, z);
		if (below.isLava() || below.isHarmful()) return rej.noThing(below, "in the floor", x, y - 1, z);
		if (!feet.lowFloor() && !feet.passable() && !feet.isDoorLike()) return rej.no("feet cell is solid", x, y, z);
		if (!feet.lowFloor() && !below.floorBelowFeet()) return rej.no("no floor to stand on", x, y - 1, z);
		return rej.no("no headroom", x, y + 1, z);
	}

	private static boolean breathClear(NavGrid grid, int ax, int ay, int az, int bx, int by, int bz, Rejections rej) {
		if (grid.breathBlocked(ax, ay, az, bx, by, bz)) {
			rej.breath++;
			return rej.no("dragon breath", bx, by, bz);
		}
		return true;
	}

	private static double applyCostModifiers(NavGrid grid, int toX, int toY, int toZ, double baseCost) {
		double mult = Math.max(1.0, grid.dangerMultiplier(toX, toY, toZ));
		return baseCost * mult + Math.max(0.0, grid.transientPenalty(toX, toY, toZ));
	}

	private static boolean canBreakSafely(NavGrid grid, PathRules rules, int x, int y, int z, Rejections rej) {
		return canBreakSafely(grid, rules, x, y, z, false, rej);
	}

	/**
	 * {@code refilledAtOnce}：這一格挖掉之後同一步馬上放回實心方塊(鋪路面時換掉岩漿塊地面)，旁邊的岩漿流進來也只會流進這一格、
	 * 再被放下的方塊取代，所以不看旁邊；上面有岩漿照樣不挖。執行時 {@code DigDrivers.checkBreakAllowed} 照同一個規則重查。
	 */
	private static boolean canBreakSafely(NavGrid grid, PathRules rules, int x, int y, int z, boolean refilledAtOnce, Rejections rej) {
		Cell c = grid.cell(x, y, z);
		if (!c.isKnown()) {
			rej.unloaded++;
			return rej.no("not loaded", x, y, z);
		}
		if (!c.breakable()) {
			rej.protectedBlock++;
			return rej.no(RULE_UNBREAKABLE, x, y, z);
		}
		if (!Double.isFinite(c.breakTicks())) {
			rej.missingTool++;
			return rej.no(RULE_NEEDS_TOOL, x, y, z);
		}
		if (!grid.canBreak(x, y, z)) {
			rej.protectedBlock++;
			return rej.no(rej.detailed() ? notAllowedToBreak(grid, x, y, z) : RULE_NOT_ALLOWED_TO_BREAK, x, y, z);
		}
		// 避免挖開直接相鄰岩漿的方塊導致岩漿灌入，也絕不挖掉門的正下方支撐(26.3 DoorBlock.canSurvive 會讓門整扇掉落)。
		// 開路另外避開水：水流進來會把路淹成走不過去
		int[] source = floodSource(grid, rules, x, y, z, refilledAtOnce);
		if (source != null) {
			rej.danger++;
			if (rej.detailed()) {
				rej.no("digging " + x + "," + y + "," + z + " would let " + thing(grid.cell(source[0], source[1], source[2]))
					+ (source[1] > y ? " above it" : " beside it") + " flow in", source[0], source[1], source[2]);
			}
			return false;
		}
		Cell above = grid.cell(x, y + 1, z);
		if (above.isDoorLike()) {
			rej.protectedBlock++;
			return rej.no("a door stands on it", x, y + 1, z);
		}
		return true;
	}

	/**
	 * 挖掉 (x, y, z) 時會流進來的液體在哪一格：先看東南西北四格，再看上面一格；沒有是 null。{@code refilledAtOnce} 時只看上面
	 * (見 {@link #canBreakSafely(NavGrid, PathRules, int, int, int, boolean, Rejections)})。搜尋展開時與目標預檢都照它判斷。
	 */
	static int[] floodSource(NavGrid grid, PathRules rules, int x, int y, int z, boolean refilledAtOnce) {
		if (!refilledAtOnce) {
			for (int[] d : CARDINALS) {
				if (floods(grid.cell(x + d[0], y, z + d[1]), rules)) return new int[]{x + d[0], y, z + d[1]};
			}
		}
		return floods(grid.cell(x, y + 1, z), rules) ? new int[]{x, y + 1, z} : null;
	}

	/** 挖開旁邊那一格時這一格的液體會流進來：岩漿一律算，水只在開路時算。 */
	public static boolean floods(Cell c, PathRules rules) {
		return c.isLava() || rules.builds() && c.isWater();
	}

	private static boolean canPlaceScaffold(NavGrid grid, int x, int y, int z,
											int scaffoldUsed, int availableScaffold, Rejections rej) {
		Cell c = grid.cell(x, y, z);
		if (!c.isKnown()) {
			rej.unloaded++;
			return false;
		}
		if (!c.replaceable() || c.isLava()) {
			rej.danger++;
			return false;
		}
		if (!grid.canPlace(x, y, z)) {
			rej.noScaffold++;
			return false;
		}
		if (scaffoldUsed + 1 > availableScaffold) {
			rej.missingMaterial++;
			return false;
		}
		return true;
	}

	// ---- 第一類：既有通道 ----

	private static void tryWalk(NavGrid grid, PathRules rules, int x, int y, int z, double baseY,
								int nx, int ny, int nz, double flatTick, Rejections rej, List<PathStep> out) {
		rej.trying(MoveKind.WALK, nx, ny, nz);
		if (!canStandDestination(grid, rules, nx, ny, nz, rej)) return;
		double destY = standSurfaceY(grid, nx, ny, nz);
		double rise = destY - baseY;
		if (rise > NavCosts.MAX_JUMP_HEIGHT) {
			rej.no("the floor ahead is too high to step onto", nx, ny - 1, nz);
			return;
		}
		if (rise > NavCosts.MAX_AUTO_STEP_HEIGHT && !hasHeadroom(grid, x, y, z, baseY + rise, true)) {
			rej.no("no headroom to jump", x, y + 2, z);
			return;
		}
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;
		double extra = rise > NavCosts.MAX_AUTO_STEP_HEIGHT ? NavCosts.JUMP_UP_EXTRA_TICKS
			: (rise > 1e-3 ? NavCosts.AUTO_STEP_EXTRA_TICKS : 0.0);
		double cost = applyCostModifiers(grid, nx, ny, nz, flatTick + extra);
		out.add(new PathStep(MoveKind.WALK, x, y, z, nx, ny, nz, List.of(), 0, cost,
			MoveKind.WALK.defaultTimeoutTicks(), false, true));
	}

	private static boolean tryDoorStep(NavGrid grid, PathRules rules, Set<MoveKind> drivers,
									   int x, int y, int z, int nx, int ny, int nz, int dx, int dz,
									   double flatTick, Rejections rej, List<PathStep> out) {
		rej.mute();
		Cell srcFeet = grid.cell(x, y, z);
		Cell destFeet = grid.cell(nx, ny, nz);
		Cell destHead = grid.cell(nx, ny + 1, nz);
		Cell destBelow = grid.cell(nx, ny - 1, nz);
		boolean involvesDoor = srcFeet.isDoorLike() || destFeet.isDoorLike() || destHead.isDoorLike();
		if (!involvesDoor) return false;
		if (!destFeet.isKnown() || !destHead.isKnown() || !destBelow.isKnown()) {
			rej.unloaded++;
			return true;
		}
		if (!destBelow.solidSupport() || destBelow.isHarmful() || destFeet.isHarmful() || destHead.isHarmful()) {
			rej.danger++;
			return true;
		}
		if (portalBlocked(destFeet, rules) || portalBlocked(destHead, rules)) {
			rej.danger++;
			return true;
		}
		DoorwayPolicy.Dir moveDir = DoorwayPolicy.Dir.fromStep(dx, dz);
		if (moveDir == null) return true;

		boolean needsWoodAction = false;
		boolean needsIronAction = false;

		// 檢查離開目前門格是否被門板擋住
		if (srcFeet.isDoorLike()) {
			if (!checkDoorExit(grid, x, y, z, srcFeet, moveDir)) return true;
			if (isDoorExitBlocked(srcFeet, moveDir)) {
				if (srcFeet.door() == Cell.DoorKind.IRON_DOOR) needsIronAction = true;
				else needsWoodAction = true;
			}
		}

		// 檢查進入目標門格
		if (destFeet.isDoorLike()) {
			if (!checkDoorEntry(grid, x, y, z, nx, ny, nz, destFeet, moveDir)) return true;
			if (isDoorEntryBlocked(destFeet, moveDir)) {
				if (destFeet.door() == Cell.DoorKind.IRON_DOOR) needsIronAction = true;
				else needsWoodAction = true;
			} else if (destFeet.door() == Cell.DoorKind.IRON_DOOR && !destFeet.doorOpen()
				&& grid.hasIronDoorSwitch(x, y, z, nx, ny, nz)) {
				// 從門板背側進關著的鐵門時，若這一側有壓力板/按鈕/拉桿就先在此處開門再進門洞
				needsIronAction = true;
			}
			// 若下格是雙格門，上格也必須是門或可通過
			if (destFeet.door() != Cell.DoorKind.FENCE_GATE && !destHead.isDoorLike() && !destHead.passable()) {
				return true;
			}
			if (destFeet.door() == Cell.DoorKind.FENCE_GATE && !destHead.passable()) {
				return true;
			}
		} else if (!destFeet.passable()) {
			return true;
		} else if (destHead.isDoorLike()) {
			if (!checkDoorEntry(grid, x, y, z, nx, ny + 1, nz, destHead, moveDir)) return true;
			if (isDoorEntryBlocked(destHead, moveDir)) {
				if (destHead.door() == Cell.DoorKind.IRON_DOOR) needsIronAction = true;
				else needsWoodAction = true;
			}
		} else if (!destHead.passable()) {
			return true;
		}

		MoveKind kind = needsIronAction ? MoveKind.PASS_IRON_DOOR
			: (needsWoodAction ? MoveKind.PASS_DOOR : MoveKind.WALK);
		if (!drivers.contains(kind)) return true;
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return true;

		double extra = switch (kind) {
			case PASS_IRON_DOOR -> NavCosts.IRON_DOOR_SWITCH_EXTRA_TICKS;
			case PASS_DOOR -> grid.hasPressurePlate(x, y, z) ? 2.0 : NavCosts.WOOD_DOOR_OPEN_EXTRA_TICKS;
			default -> 0.0;
		};
		double cost = applyCostModifiers(grid, nx, ny, nz, flatTick + extra);
		boolean hands = kind == MoveKind.PASS_IRON_DOOR
			|| (kind == MoveKind.PASS_DOOR && !grid.hasPressurePlate(x, y, z));
		out.add(new PathStep(kind, x, y, z, nx, ny, nz, List.of(), 0, cost,
			kind.defaultTimeoutTicks(), hands, true));
		return true;
	}

	private static boolean isDoorEntryBlocked(Cell door, DoorwayPolicy.Dir moveDir) {
		if (door.door() == Cell.DoorKind.FENCE_GATE) return !door.doorOpen();
		if (door.doorFacing() == null) return !door.doorOpen();
		return DoorwayPolicy.doorBlocksEntry(door.doorFacing(), door.doorRightHinge(), door.doorOpen(), moveDir);
	}

	private static boolean isDoorExitBlocked(Cell door, DoorwayPolicy.Dir moveDir) {
		if (door.door() == Cell.DoorKind.FENCE_GATE) return !door.doorOpen();
		if (door.doorFacing() == null) return !door.doorOpen();
		return DoorwayPolicy.doorBlocksExit(door.doorFacing(), door.doorRightHinge(), door.doorOpen(), moveDir);
	}

	private static boolean checkDoorEntry(NavGrid grid, int fromX, int fromY, int fromZ,
										  int doorX, int doorY, int doorZ, Cell door, DoorwayPolicy.Dir moveDir) {
		if (!isDoorEntryBlocked(door, moveDir)) return true;
		if (door.door() == Cell.DoorKind.WOOD_DOOR || door.door() == Cell.DoorKind.FENCE_GATE) return true;
		// 鐵門只有在這一側有可觸發的紅石開關時才可通行
		return door.door() == Cell.DoorKind.IRON_DOOR
			&& grid.hasIronDoorSwitch(fromX, fromY, fromZ, doorX, doorY, doorZ);
	}

	private static boolean checkDoorExit(NavGrid grid, int x, int y, int z, Cell door, DoorwayPolicy.Dir moveDir) {
		if (!isDoorExitBlocked(door, moveDir)) return true;
		if (door.door() == Cell.DoorKind.WOOD_DOOR || door.door() == Cell.DoorKind.FENCE_GATE) return true;
		// 離開門格往 moveDir 走時，來處的開關位於門格反方向那一側
		return door.door() == Cell.DoorKind.IRON_DOOR
			&& grid.hasIronDoorSwitch(x - moveDir.dx, y, z - moveDir.dz, x, y, z);
	}

	/**
	 * 非開門動作(斜走、上下台階、墜落、上岸、局部修整)能否以 (x, y, z) 當落腳終點：
	 * 絕不允許直接穿進關著的門、柵欄門或鐵門；若目標格是已開的門，也須確認門板不擋此前進方向。
	 */
	private static boolean canEnterNonDoorStep(NavGrid grid, PathRules rules, int x, int y, int z,
											   DoorwayPolicy.Dir moveDir, Rejections rej) {
		if (!canStandDestination(grid, rules, x, y, z, rej)) return false;
		Cell feet = grid.cell(x, y, z);
		Cell head = grid.cell(x, y + 1, z);
		if (feet.isDoorLike() && (moveDir == null || isDoorEntryBlocked(feet, moveDir))) return rej.no("door in the way", x, y, z);
		if (head.isDoorLike() && (moveDir == null || isDoorEntryBlocked(head, moveDir))) return rej.no("door in the way", x, y + 1, z);
		return true;
	}

	/** 離開目前格進行非開門動作(上下台階、墜落)時，若起點是門格，確認門板沒擋住這個離開方向。 */
	private static boolean canExitNonDoorStep(NavGrid grid, int x, int y, int z, DoorwayPolicy.Dir moveDir) {
		Cell srcFeet = grid.cell(x, y, z);
		Cell srcHead = grid.cell(x, y + 1, z);
		if (srcFeet.isDoorLike() && (moveDir == null || isDoorExitBlocked(srcFeet, moveDir))) return false;
		if (srcHead.isDoorLike() && (moveDir == null || isDoorExitBlocked(srcHead, moveDir))) return false;
		return true;
	}

	private static void tryDiagonal(NavGrid grid, PathRules rules, int x, int y, int z, double baseY,
									int nx, int ny, int nz, int dx, int dz, double flatTick,
									Rejections rej, List<PathStep> out) {
		rej.trying(MoveKind.DIAGONAL, nx, ny, nz);
		if (!canEnterNonDoorStep(grid, rules, nx, ny, nz, null, rej)) return;
		if (grid.cell(x, y, z).isDoorLike() || grid.cell(x, y + 1, z).isDoorLike()) {
			rej.no("standing in a door", x, y, z);
			return;
		}
		double destY = standSurfaceY(grid, nx, ny, nz);
		// 斜走限平地或自動跨台階高度內，避免擦角跳躍
		if (Math.abs(destY - baseY) > NavCosts.MAX_AUTO_STEP_HEIGHT) {
			rej.no("the floor ahead differs by more than a half step", nx, ny - 1, nz);
			return;
		}

		// 兩個轉角格都必須完全暢通且符合不擠縫餘裕(排除斜角穿門與擦牆縫)
		if (!isDiagonalCornerClear(grid, rules, x + dx, y, z, baseY, rej)) return;
		if (!isDiagonalCornerClear(grid, rules, x, y, z + dz, baseY, rej)) return;
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;

		double extra = destY > baseY + 1e-3 ? NavCosts.AUTO_STEP_EXTRA_TICKS : 0.0;
		double cost = applyCostModifiers(grid, nx, ny, nz, flatTick * NavCosts.DIAGONAL_FACTOR + extra);
		out.add(new PathStep(MoveKind.DIAGONAL, x, y, z, nx, ny, nz, List.of(), 0, cost,
			MoveKind.DIAGONAL.defaultTimeoutTicks(), false, true));
	}

	/** 斜走轉角淨空檢查：不允許任何門、危險方塊，且在擴張 {@link NavCosts#SQUEEZE_MARGIN} 後無碰撞箱突入。 */
	private static boolean isDiagonalCornerClear(NavGrid grid, PathRules rules, int cx, int cy, int cz,
												 double baseY, Rejections rej) {
		Cell feet = grid.cell(cx, cy, cz);
		Cell head = grid.cell(cx, cy + 1, cz);
		if (!feet.isKnown() || !head.isKnown()) {
			rej.unloaded++;
			return rej.no("corner not loaded", cx, cy, cz);
		}
		if (feet.isHarmful() || feet.isLava() || portalBlocked(feet, rules)) {
			rej.danger++;
			return rej.noThing(feet, "in the corner", cx, cy, cz);
		}
		if (head.isHarmful() || head.isLava() || portalBlocked(head, rules)) {
			rej.danger++;
			return rej.noThing(head, "in the corner", cx, cy + 1, cz);
		}
		if (feet.isDoorLike() || feet.isWater()) return rej.noThing(feet, "in the corner", cx, cy, cz);
		if (head.isDoorLike() || head.isWater()) return rej.noThing(head, "in the corner", cx, cy + 1, cz);
		double hw = NavCosts.PLAYER_HALF_WIDTH + NavCosts.SQUEEZE_MARGIN;
		double ax0 = cx + 0.5 - hw, ax1 = cx + 0.5 + hw;
		double az0 = cz + 0.5 - hw, az1 = cz + 0.5 + hw;
		double ay0 = baseY + NavCosts.MAX_AUTO_STEP_HEIGHT + 1e-4;
		double ay1 = baseY + NavCosts.PLAYER_HEIGHT - 1e-4;
		// 檢查轉角柱從地板到頭頂：若有超過自動跨高的碰撞箱擋住斜線即不走
		for (int yy = cy; yy <= cy + 1; yy++) {
			Cell c = yy == cy ? feet : head;
			for (Box3 box : c.boxes()) {
				if (box.intersectsShifted(cx, yy, cz, ax0, ay0, az0, ax1, ay1, az1)) return rej.no("corner is blocked (solid)", cx, yy, cz);
				// 任何佔據 > 0.1 高度的低矮障礙(非薄地毯/裝飾)若擋在轉角腳下也排除
				if (yy == cy && box.maxY() > 0.1 && box.intersectsShifted(cx, yy, cz, ax0, baseY + 0.1, az0, ax1, ay1, az1)) {
					return rej.no("low obstacle in the corner", cx, yy, cz);
				}
			}
		}
		// 轉角下方不能是岩漿：斜走時碰撞箱掃過轉角，原版會把它當成腳下支撐的方塊。開路時轉角的岩漿會先補成路面(見 withRoadSides)。
		// 岩漿塊 goto 不在這裡擋：旁邊有岩漿塊的落腳格照危險倍數加價(Hazards.pathContact)，有別的路就不貼著走；開路的路不准踩到(見 hotCornerFloor)
		Cell below = grid.cell(cx, cy - 1, cz);
		if (below.isKnown() && below.isLava() && !rules.builds()) {
			rej.danger++;
			return rej.no("lava under the corner", cx, cy - 1, cz);
		}
		if (rules.builds() && hotCornerFloor(grid, cx, cy - 1, cz)) {
			rej.danger++;
			return rej.no("magma under the corner", cx, cy - 1, cz);
		}
		return true;
	}

	private static void tryStepUp(NavGrid grid, PathRules rules, int x, int y, int z, double baseY,
								  boolean dugStart, int nx, int ny, int nz, double flatTick,
								  Rejections rej, List<PathStep> out) {
		rej.trying(MoveKind.STEP_UP, nx, ny, nz);
		DoorwayPolicy.Dir moveDir = DoorwayPolicy.Dir.fromStep(nx - x, nz - z);
		if (!canExitNonDoorStep(grid, x, y, z, moveDir)) {
			rej.no("door at the start", x, y, z);
			return;
		}
		if (!canEnterNonDoorStep(grid, rules, nx, ny, nz, moveDir, rej)) return;
		double destY = standSurfaceY(grid, nx, ny, nz);
		double rise = destY - baseY;
		if (rise <= 0.0 || rise > NavCosts.MAX_JUMP_HEIGHT) {
			rej.no("the floor ahead is not a step up", nx, ny - 1, nz);
			return;
		}
		// 起跳頭頂淨空：起點上方需要容納起跳後高度(若剛挖進起點，起點腳/頭已清空，只需驗 y+2)
		if (dugStart) {
			Cell aboveHead = grid.cell(x, y + 2, z);
			if (!aboveHead.isKnown() || !aboveHead.passable() || aboveHead.isHarmful() || aboveHead.isLava()) {
				rej.no("no headroom to jump", x, y + 2, z);
				return;
			}
		} else if (!hasHeadroom(grid, x, y, z, destY, true)) {
			rej.no("no headroom to jump", x, y + 2, z);
			return;
		}
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;

		boolean autoStep = rise <= NavCosts.MAX_AUTO_STEP_HEIGHT;
		double extra = autoStep ? NavCosts.AUTO_STEP_EXTRA_TICKS : NavCosts.JUMP_UP_EXTRA_TICKS;
		double cost = applyCostModifiers(grid, nx, ny, nz, flatTick + extra);
		out.add(new PathStep(MoveKind.STEP_UP, x, y, z, nx, ny, nz, List.of(), 0, cost,
			MoveKind.STEP_UP.defaultTimeoutTicks(), false, autoStep));
	}

	private static void tryStepDown(NavGrid grid, PathRules rules, int x, int y, int z, double baseY,
									int nx, int ny, int nz, double flatTick, Rejections rej, List<PathStep> out) {
		rej.trying(MoveKind.STEP_DOWN, nx, ny, nz);
		DoorwayPolicy.Dir moveDir = DoorwayPolicy.Dir.fromStep(nx - x, nz - z);
		if (!canExitNonDoorStep(grid, x, y, z, moveDir)) {
			rej.no("door at the start", x, y, z);
			return;
		}
		// 跨出去那一格(nx, y, nz)與頭(nx, y+1, nz)必須暢通
		if (!canEnterCell(grid, rules, nx, y, nz, rej) || !canEnterCell(grid, rules, nx, y + 1, nz, rej)) return;
		if (!canEnterNonDoorStep(grid, rules, nx, ny, nz, moveDir, rej)) return;
		double destY = standSurfaceY(grid, nx, ny, nz);
		if (baseY - destY > NavCosts.DEFAULT_MAX_FALL) {
			rej.no("drop too far", nx, ny - 1, nz);
			return;
		}
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;

		double cost = applyCostModifiers(grid, nx, ny, nz, flatTick + NavCosts.STEP_DOWN_EXTRA_TICKS);
		out.add(new PathStep(MoveKind.STEP_DOWN, x, y, z, nx, ny, nz, List.of(), 0, cost,
			MoveKind.STEP_DOWN.defaultTimeoutTicks(), false, false));
	}

	private static void tryFall(NavGrid grid, PathRules rules, int x, int y, int z, int nx, int nz,
								int maxFall, double flatTick, Rejections rej, List<PathStep> out) {
		rej.mute();
		if (maxFall < 2) return;
		DoorwayPolicy.Dir moveDir = DoorwayPolicy.Dir.fromStep(nx - x, nz - z);
		if (!canExitNonDoorStep(grid, x, y, z, moveDir)) return;
		// 水平跨入柱子頂端 (nx, y, nz) 與 (nx, y+1, nz) 必須暢通
		if (!canEnterCell(grid, rules, nx, y, nz, rej) || !canEnterCell(grid, rules, nx, y + 1, nz, rej)) return;
		// 檢查 (nx, y-1, nz) 必須為空(若為實心則是 STEP_DOWN/WALK)
		Cell firstDrop = grid.cell(nx, y - 1, nz);
		if (!firstDrop.isKnown()) {
			rej.unloaded++;
			return;
		}
		if (!firstDrop.passable() || firstDrop.isHarmful() || firstDrop.isLava() || firstDrop.isWater()) return;

		// 往下掃到第一個落腳面(掃得比摔落上限深，才看得到底下有水接著)
		int scanLimit = Math.max(maxFall, WATER_LANDING_SCAN_BLOCKS);
		for (int drop = 2; drop <= scanLimit; drop++) {
			int ly = y - drop;
			Cell feet = grid.cell(nx, ly, nz);
			if (!feet.isKnown()) {
				rej.unloaded++;
				return;
			}
			if (feet.isLava() || feet.isHarmful() || portalBlocked(feet, rules)) {
				rej.danger++;
				return;
			}
			if (feet.isWater()) {
				// 落進安全水域不計摔落傷害
				if (!breathClear(grid, x, y, z, nx, ly, nz, rej)) return;
				double cost = applyCostModifiers(grid, nx, ly, nz,
					flatTick + NavCosts.fallTicks(drop) + NavCosts.WATER_ENTRY_EXTRA_TICKS);
				out.add(new PathStep(MoveKind.FALL, x, y, z, nx, ly, nz, List.of(), 0, cost,
					MoveKind.FALL.defaultTimeoutTicks(), false, false));
				return;
			}
			if (!feet.passable()) {
				// 柵欄、石牆這類站不上去的碰撞箱擋在落下的路上
				return;
			}
			Cell below = grid.cell(nx, ly - 1, nz);
			if (!below.isKnown()) {
				rej.unloaded++;
				return;
			}
			// 落在低地板上時站位就是這一格；否則要等腳下那格是地板
			if (feet.lowFloor() || below.floorBelowFeet()) {
				if (below.isHarmful() || below.isLava()) {
					rej.danger++;
					return;
				}
				if (drop > maxFall) {
					rej.fallLimit++;
					return;
				}
				if (!canEnterNonDoorStep(grid, rules, nx, ly, nz, moveDir, rej)) return;
				if (!breathClear(grid, x, y, z, nx, ly, nz, rej)) return;
				double cost = applyCostModifiers(grid, nx, ly, nz, flatTick + NavCosts.fallTicks(drop));
				out.add(new PathStep(MoveKind.FALL, x, y, z, nx, ly, nz, List.of(), 0, cost,
					MoveKind.FALL.defaultTimeoutTicks(), false, false));
				return;
			}
		}
		rej.fallLimit++;
	}

	private static void trySwim(NavGrid grid, PathRules rules, int x, int y, int z, Rejections rej, List<PathStep> out) {
		rej.mute();
		for (int[] d : CARDINALS) {
			trySwimTo(grid, rules, x, y, z, x + d[0], y, z + d[1], NavCosts.SWIM_ONE_BLOCK_TICKS, rej, out);
		}
		// 水中上浮一格
		trySwimTo(grid, rules, x, y, z, x, y + 1, z, NavCosts.SWIM_ONE_BLOCK_TICKS, rej, out);
		// 水中下潛一格
		trySwimTo(grid, rules, x, y, z, x, y - 1, z, NavCosts.SWIM_ONE_BLOCK_TICKS, rej, out);
	}

	private static void trySwimTo(NavGrid grid, PathRules rules, int x, int y, int z,
								  int nx, int ny, int nz, double baseTicks, Rejections rej, List<PathStep> out) {
		rej.mute();
		Cell nf = grid.cell(nx, ny, nz);
		Cell nh = grid.cell(nx, ny + 1, nz);
		if (!nf.isKnown() || !nh.isKnown()) {
			rej.unloaded++;
			return;
		}
		boolean dropIntoSeafloorPocket = nx == x && nz == z && ny == y - 1
			&& nf.passable() && !nf.isLava() && nh.isWater()
			&& grid.cell(nx, ny - 1, nz).floorBelowFeet();
		if ((!nf.isWater() && !dropIntoSeafloorPocket) || nf.hasCollision() || nh.hasCollision()) return;
		if (nf.isHarmful() || nh.isHarmful() || nh.isLava() || portalBlocked(nf, rules) || portalBlocked(nh, rules)) {
			rej.danger++;
			return;
		}
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;
		double cost = applyCostModifiers(grid, nx, ny, nz, baseTicks);
		out.add(new PathStep(MoveKind.SWIM, x, y, z, nx, ny, nz, List.of(), 0, cost,
			MoveKind.SWIM.defaultTimeoutTicks(), false, true));
	}

	private static void tryEnterWater(NavGrid grid, PathRules rules, int x, int y, int z,
									  int nx, int ny, int nz, Rejections rej, List<PathStep> out) {
		rej.mute();
		Cell nf = grid.cell(nx, ny, nz);
		Cell nh = grid.cell(nx, ny + 1, nz);
		if (!nf.isKnown() || !nh.isKnown()) return;
		if (!nf.isWater() || nf.hasCollision() || nh.hasCollision()) return;
		if (ny < y && (!canEnterCell(grid, rules, nx, y, nz, rej) || !canEnterCell(grid, rules, nx, y + 1, nz, rej))) return;
		if (nf.isHarmful() || nh.isHarmful() || nh.isLava() || portalBlocked(nf, rules) || portalBlocked(nh, rules)) {
			rej.danger++;
			return;
		}
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;
		double cost = applyCostModifiers(grid, nx, ny, nz, NavCosts.SWIM_ONE_BLOCK_TICKS);
		out.add(new PathStep(MoveKind.SWIM, x, y, z, nx, ny, nz, List.of(), 0, cost,
			MoveKind.SWIM.defaultTimeoutTicks(), false, true));
	}

	private static void tryExitWater(NavGrid grid, PathRules rules, int x, int y, int z, Rejections rej, List<PathStep> out) {
		rej.mute();
		Cell head = grid.cell(x, y + 1, z);
		if (!head.isKnown() || head.hasCollision()) return;
		for (int[] d : CARDINALS) {
			int nx = x + d[0], nz = z + d[1];
			DoorwayPolicy.Dir moveDir = DoorwayPolicy.Dir.fromStep(d[0], d[1]);
			// 同高度上岸
			if (canEnterNonDoorStep(grid, rules, nx, y, nz, moveDir, rej) && breathClear(grid, x, y, z, nx, y, nz, rej)) {
				double cost = applyCostModifiers(grid, nx, y, nz, NavCosts.EXIT_WATER_TICKS);
				out.add(new PathStep(MoveKind.EXIT_WATER, x, y, z, nx, y, nz, List.of(), 0, cost,
					MoveKind.EXIT_WATER.defaultTimeoutTicks(), false, false));
			}
			// 向上跳一格上岸(需頭頂暢通，且目標站面不超過水面上一格：1.5 格高的下層半磚從水裡跳不上去)
			Cell aboveHead = grid.cell(x, y + 2, z);
			if (aboveHead.isKnown() && aboveHead.passable() && !aboveHead.isWater()
				&& canEnterNonDoorStep(grid, rules, nx, y + 1, nz, moveDir, rej)
				&& standSurfaceY(grid, nx, y + 1, nz) <= y + 1.0 + 1e-6
				&& breathClear(grid, x, y, z, nx, y + 1, nz, rej)) {
				double cost = applyCostModifiers(grid, nx, y + 1, nz, NavCosts.EXIT_WATER_TICKS + NavCosts.EXIT_WATER_JUMP_EXTRA_TICKS);
				out.add(new PathStep(MoveKind.EXIT_WATER, x, y, z, nx, y + 1, nz, List.of(), 0, cost,
					MoveKind.EXIT_WATER.defaultTimeoutTicks(), false, false));
			}
		}
	}

	/**
	 * 身處岩漿裡時的逃生游動(四水平方向與上浮一格)。
	 * 僅在起點節點已在岩漿中時呼叫，確保尋路仍絕不會從乾地或水中主動走進岩漿。
	 */
	private static void trySwimInLava(NavGrid grid, PathRules rules, int x, int y, int z, Rejections rej, List<PathStep> out) {
		rej.mute();
		for (int[] d : CARDINALS) {
			trySwimLavaTo(grid, rules, x, y, z, x + d[0], y, z + d[1], rej, out);
		}
		trySwimLavaTo(grid, rules, x, y, z, x, y + 1, z, rej, out);
	}

	private static void trySwimLavaTo(NavGrid grid, PathRules rules, int x, int y, int z,
									  int nx, int ny, int nz, Rejections rej, List<PathStep> out) {
		Cell nf = grid.cell(nx, ny, nz);
		Cell nh = grid.cell(nx, ny + 1, nz);
		if (!nf.isKnown() || !nh.isKnown()) {
			rej.unloaded++;
			return;
		}
		if (!nf.isLava() || nf.hasCollision() || nh.hasCollision()) return;
		if (portalBlocked(nf, rules) || portalBlocked(nh, rules)) return;
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;
		double cost = NavCosts.LAVA_SWIM_TICKS + Math.max(0.0, grid.transientPenalty(nx, ny, nz));
		out.add(new PathStep(MoveKind.SWIM, x, y, z, nx, ny, nz, List.of(), 0, cost,
			MoveKind.SWIM.defaultTimeoutTicks(), false, true));
	}

	/**
	 * 從岩漿裡爬上相鄰同高或高一格的安全乾地岸邊。
	 * 與 {@link #tryExitWater} 相同，但起點本身在岩漿中且終點必須是安全乾地站位。
	 */
	private static void tryExitLava(NavGrid grid, PathRules rules, int x, int y, int z, Rejections rej, List<PathStep> out) {
		rej.mute();
		Cell head = grid.cell(x, y + 1, z);
		if (!head.isKnown() || head.hasCollision()) return;
		for (int[] d : CARDINALS) {
			int nx = x + d[0], nz = z + d[1];
			DoorwayPolicy.Dir moveDir = DoorwayPolicy.Dir.fromStep(d[0], d[1]);
			if (canEnterNonDoorStep(grid, rules, nx, y, nz, moveDir, rej) && breathClear(grid, x, y, z, nx, y, nz, rej)) {
				double cost = NavCosts.EXIT_WATER_TICKS + Math.max(0.0, grid.transientPenalty(nx, y, nz));
				out.add(new PathStep(MoveKind.EXIT_WATER, x, y, z, nx, y, nz, List.of(), 0, cost,
					MoveKind.EXIT_WATER.defaultTimeoutTicks(), false, false));
			}
			Cell aboveHead = grid.cell(x, y + 2, z);
			if (aboveHead.isKnown() && aboveHead.passable() && !aboveHead.isLava()
				&& canEnterNonDoorStep(grid, rules, nx, y + 1, nz, moveDir, rej)
				&& standSurfaceY(grid, nx, y + 1, nz) <= y + 1.0 + 1e-6
				&& breathClear(grid, x, y, z, nx, y + 1, nz, rej)) {
				double cost = NavCosts.EXIT_WATER_TICKS + NavCosts.EXIT_WATER_JUMP_EXTRA_TICKS + Math.max(0.0, grid.transientPenalty(nx, y + 1, nz));
				out.add(new PathStep(MoveKind.EXIT_WATER, x, y, z, nx, y + 1, nz, List.of(), 0, cost,
					MoveKind.EXIT_WATER.defaultTimeoutTicks(), false, false));
			}
		}
	}

	private static void tryClimbUp(NavGrid grid, PathRules rules, int x, int y, int z, Rejections rej, List<PathStep> out) {
		rej.mute();
		Cell upFeet = grid.cell(x, y + 1, z);
		Cell upHead = grid.cell(x, y + 2, z);
		if (!upFeet.isKnown() || !upHead.isKnown()) {
			rej.unloaded++;
			return;
		}
		if (upFeet.isHarmful() || upHead.isHarmful() || portalBlocked(upFeet, rules) || portalBlocked(upHead, rules)) {
			rej.danger++;
			return;
		}
		if (!upFeet.passable() || !upHead.passable()) return;
		if (!upFeet.isClimbable()) return;
		if (!breathClear(grid, x, y, z, x, y + 1, z, rej)) return;
		double cost = applyCostModifiers(grid, x, y + 1, z, NavCosts.CLIMB_UP_TICKS);
		out.add(new PathStep(MoveKind.CLIMB_UP, x, y, z, x, y + 1, z, List.of(), 0, cost,
			MoveKind.CLIMB_UP.defaultTimeoutTicks(), false, true));
	}

	private static void tryClimbDown(NavGrid grid, PathRules rules, int x, int y, int z, Rejections rej, List<PathStep> out) {
		rej.mute();
		Cell downFeet = grid.cell(x, y - 1, z);
		if (!downFeet.isKnown()) {
			rej.unloaded++;
			return;
		}
		if (downFeet.isHarmful() || downFeet.isLava() || portalBlocked(downFeet, rules)) {
			rej.danger++;
			return;
		}
		if (!downFeet.passable()) return;
		if (!downFeet.isClimbable() && Double.isNaN(standSurfaceY(grid, x, y - 1, z))) return;
		if (!breathClear(grid, x, y, z, x, y - 1, z, rej)) return;
		double cost = applyCostModifiers(grid, x, y - 1, z, NavCosts.CLIMB_DOWN_TICKS);
		out.add(new PathStep(MoveKind.CLIMB_DOWN, x, y, z, x, y - 1, z, List.of(), 0, cost,
			MoveKind.CLIMB_DOWN.defaultTimeoutTicks(), false, true));
	}

	/** 從陸地或平台水平踏上懸空梯子/藤蔓，或跨入下方梯子/藤蔓井頂。 */
	private static void tryEnterClimb(NavGrid grid, PathRules rules, Set<MoveKind> drivers,
									  int x, int y, int z, int nx, int nz, double flatTick,
									  Rejections rej, List<PathStep> out) {
		rej.mute();
		// 1. 水平踏入沒有地板的梯子/藤蔓(有地板的已由 tryWalk 展開)
		Cell nf = grid.cell(nx, y, nz);
		Cell nh = grid.cell(nx, y + 1, nz);
		if (nf.isKnown() && nh.isKnown() && nf.isClimbable() && nf.passable() && nh.passable()
			&& !nf.isHarmful() && !nh.isHarmful() && !portalBlocked(nf, rules) && !portalBlocked(nh, rules)
			&& Double.isNaN(standSurfaceY(grid, nx, y, nz))
			&& breathClear(grid, x, y, z, nx, y, nz, rej)
			&& drivers.contains(MoveKind.WALK)) {
			double cost = applyCostModifiers(grid, nx, y, nz, flatTick + NavCosts.GRAB_CLIMB_EXTRA_TICKS);
			out.add(new PathStep(MoveKind.WALK, x, y, z, nx, y, nz, List.of(), 0, cost,
				MoveKind.WALK.defaultTimeoutTicks(), false, true));
		}
		// 2. 從平台跨入下方為梯子/藤蔓的井頂 (nx, y-1, nz)
		if (!drivers.contains(MoveKind.CLIMB_DOWN)) return;
		if (!canEnterCell(grid, rules, nx, y, nz, rej) || !canEnterCell(grid, rules, nx, y + 1, nz, rej)) return;
		Cell down = grid.cell(nx, y - 1, nz);
		if (!down.isKnown() || !down.isClimbable() || !down.passable()
			|| down.isHarmful() || down.isLava() || portalBlocked(down, rules)) {
			return;
		}
		if (!Double.isNaN(standSurfaceY(grid, nx, y - 1, nz))) return; // 已由 tryStepDown 處理
		if (!breathClear(grid, x, y, z, nx, y - 1, nz, rej)) return;
		double cost = applyCostModifiers(grid, nx, y - 1, nz, flatTick + NavCosts.CLIMB_DOWN_TICKS);
		out.add(new PathStep(MoveKind.CLIMB_DOWN, x, y, z, nx, y - 1, nz, List.of(), 0, cost,
			MoveKind.CLIMB_DOWN.defaultTimeoutTicks(), false, false));
	}

	// ---- 第二類：局部修整地形(每條邊最多改 1 格、不動腳下支撐、兩端立於既有方塊) ----

	/** 挖掘動作的單步逾時餘裕(tick；涵蓋對位、移動與 OwnershipLedger.CONFIRM_TICKS 100 tick 確認視窗)。 */
	private static final int DIG_TIMEOUT_SLACK_TICKS = 140;
	/** 挖掘動作將預期挖掘時間乘以此倍數當單步逾時下限，涵蓋短暫離地降速與網路延遲。 */
	private static final double DIG_TIMEOUT_MULTIPLIER = 2.0;

	private static int digTimeoutTicks(MoveKind kind, double rawBreakTicks) {
		int estimated = (int) Math.ceil(rawBreakTicks * DIG_TIMEOUT_MULTIPLIER) + DIG_TIMEOUT_SLACK_TICKS;
		return Math.max(kind.defaultTimeoutTicks(), estimated);
	}

	/**
	 * 同分打破常數(tick)：平走削一格(樣板 1A)與削頭頂上台階(樣板 1B)總成本相同時，優先削頭頂直接上高地，
	 * 保留坡面地板不挖出凹槽，也避免 1A 的平走削格被誤判成還回高度而改走超長繞路。
	 */
	private static final double SHAVE_FLAT_TIEBREAK_TICKS = 0.01;

	private static void tryShaveAndStep(NavGrid grid, PathRules rules, SearchConfig config,
										int x, int y, int z, double baseY, int nx, int nz,
										double flatTick, Rejections rej, List<PathStep> out) {
		// 樣板 1A：平走但目標格只有腳或頭其中一格被單塊擋住(目標地板已是既有實心)
		rej.trying(MoveKind.SHAVE_AND_STEP, nx, y, nz);
		Cell floor = grid.cell(nx, y - 1, nz);
		Cell nf = grid.cell(nx, y, nz);
		Cell nh = grid.cell(nx, y + 1, nz);
		if (floor.isKnown() && floor.floorBelowFeet() && !floor.isHarmful()
			&& nf.isKnown() && nh.isKnown()
			&& !nf.isWater() && !nh.isWater() && !nf.isDoorLike() && !nh.isDoorLike()
			&& !portalBlocked(nf, rules) && !portalBlocked(nh, rules)) {
			boolean feetBlocked = !nf.passable();
			boolean headBlocked = !nh.passable();
			if (feetBlocked ^ headBlocked) {
				int by = feetBlocked ? y : y + 1;
				Cell target = feetBlocked ? nf : nh;
				if ((!config.localShapingRequiresOpenSky() || target.openSky())
					&& canBreakSafely(grid, rules, nx, by, nz, rej)
					&& breathClear(grid, x, y, z, nx, y, nz, rej)) {
					double cost = applyCostModifiers(grid, nx, y, nz,
						flatTick + target.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, by, nz)) + SHAVE_FLAT_TIEBREAK_TICKS);
					out.add(new PathStep(MoveKind.SHAVE_AND_STEP, x, y, z, nx, y, nz,
						List.of(PathStep.BlockChange.breakBlock(nx, by, nz)), 0, cost,
						digTimeoutTicks(MoveKind.SHAVE_AND_STEP, target.breakTicks()), true, false));
				}
			}
		}

		// 樣板 1B：上台階至 (nx, y+1, nz)，目標地板 (nx, y, nz) 已是既有實心、目標腳 (nx, y+1, nz) 已空，
		// 僅頭頂 (x, y+2, z) 或目標頭 (nx, y+2, nz) 其中一格被單塊突出擋住
		rej.trying(MoveKind.SHAVE_AND_STEP, nx, y + 1, nz);
		Cell stepFloor = grid.cell(nx, y, nz);
		Cell stepFeet = grid.cell(nx, y + 1, nz);
		Cell stepHead = grid.cell(nx, y + 2, nz);
		Cell jumpHead = grid.cell(x, y + 2, z);
		if (stepFloor.isKnown() && stepFloor.floorBelowFeet() && !stepFloor.isHarmful()
			&& stepFeet.isKnown() && stepFeet.passable() && !stepFeet.isWater() && !stepFeet.isHarmful() && !portalBlocked(stepFeet, rules)
			&& stepHead.isKnown() && jumpHead.isKnown()
			&& !stepHead.isWater() && !jumpHead.isWater() && !stepHead.isDoorLike() && !jumpHead.isDoorLike()
			&& !portalBlocked(stepHead, rules)) {
			double destY = y + stepFloor.maxY();
			if (destY - baseY <= NavCosts.MAX_JUMP_HEIGHT) {
				boolean jumpBlocked = !jumpHead.passable();
				boolean topBlocked = !stepHead.passable();
				if (jumpBlocked ^ topBlocked) {
					int bx = jumpBlocked ? x : nx;
					int bz = jumpBlocked ? z : nz;
					Cell target = jumpBlocked ? jumpHead : stepHead;
					if ((!config.localShapingRequiresOpenSky() || target.openSky())
						&& canBreakSafely(grid, rules, bx, y + 2, bz, rej)
						&& breathClear(grid, x, y, z, nx, y + 1, nz, rej)) {
						double cost = applyCostModifiers(grid, nx, y + 1, nz,
							flatTick + NavCosts.JUMP_UP_EXTRA_TICKS + target.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(bx, y + 2, bz)));
						out.add(new PathStep(MoveKind.SHAVE_AND_STEP, x, y, z, nx, y + 1, nz,
							List.of(PathStep.BlockChange.breakBlock(bx, y + 2, bz)), 0, cost,
							digTimeoutTicks(MoveKind.SHAVE_AND_STEP, target.breakTicks()), true, false));
					}
				}
			}
		}
	}

	/** 樣板 2：在腳下墊 1 格 (x, y, z) 再跨上相鄰既有 2 格高地 (nx, y+2, nz)。 */
	private static void tryStepPillarToLedge(NavGrid grid, PathRules rules, SearchConfig config,
											 int x, int y, int z, int nx, int nz,
											 int scaffoldUsed, int availableScaffold, double flatTick,
											 Rejections rej, List<PathStep> out) {
		rej.mute();
		// 終點必須是原本就站得住的 2 格高地(未改過的地板 (nx, y+1, nz))
		if (!canEnterNonDoorStep(grid, rules, nx, y + 2, nz, null, rej)) return;
		// 墊高一步時起點頭頂 (x, y+2, z) 必須暢通(起跳上升到 y+1 後頭在 y+2，並從 y+1 跨到 y+2 需 y+3 淨空)
		if (!canEnterCell(grid, rules, x, y + 2, z, rej) || !canEnterCell(grid, rules, x, y + 3, z, rej)) return;
		Cell placeAt = grid.cell(x, y, z);
		if (config.localShapingRequiresOpenSky() && !placeAt.openSky()) return;
		if (!canPlaceScaffold(grid, x, y, z, scaffoldUsed, availableScaffold, rej)) return;
		if (!breathClear(grid, x, y, z, nx, y + 2, nz, rej)) return;

		double cost = applyCostModifiers(grid, nx, y + 2, nz,
			flatTick + NavCosts.JUMP_UP_EXTRA_TICKS * 2.0 + NavCosts.placeTicks(rules));
		out.add(new PathStep(MoveKind.STEP_PILLAR_TO_LEDGE, x, y, z, nx, y + 2, nz,
			List.of(PathStep.BlockChange.placeBlock(x, y, z, x, y - 1, z)), 1, cost,
			MoveKind.STEP_PILLAR_TO_LEDGE.defaultTimeoutTicks(), true, false));
	}

	/** 樣板 3：補起前方 1 格缺口 (x+dx, y-1, z+dz) 並直接走過至對岸既有平地 (x+2*dx, y, z+2*dz)。 */
	private static void tryFillGapAndCross(NavGrid grid, PathRules rules, SearchConfig config,
										   int x, int y, int z, int dx, int dz,
										   int scaffoldUsed, int availableScaffold, double flatTick,
										   Rejections rej, List<PathStep> out) {
		rej.mute();
		int gx = x + dx, gz = z + dz;
		int lx = x + 2 * dx, lz = z + 2 * dz;
		Cell gapFloor = grid.cell(gx, y - 1, gz);
		if (!gapFloor.isKnown()) {
			rej.unloaded++;
			return;
		}
		// 缺口下方原本不能站，且必須可替換
		if (gapFloor.solidSupport() || !gapFloor.replaceable() || gapFloor.isLava()) return;
		// 開路時缺口旁邊掉下去會出事的，改用搭橋或鋪路一格一格補成 3 格寬
		if (rules.builds() && besideDangerousEdge(grid, rules, gx, y - 1, gz)) return;
		if (config.localShapingRequiresOpenSky() && !gapFloor.openSky()) return;
		// 缺口上方通道暢通、對岸已是既有可站平地
		if (!canEnterCell(grid, rules, gx, y, gz, rej) || !canEnterCell(grid, rules, gx, y + 1, gz, rej)) return;
		if (!canEnterNonDoorStep(grid, rules, lx, y, lz, null, rej)) return;
		if (!canPlaceScaffold(grid, gx, y - 1, gz, scaffoldUsed, availableScaffold, rej)) return;
		if (!breathClear(grid, x, y, z, lx, y, lz, rej)) return;

		double cost = applyCostModifiers(grid, lx, y, lz,
			NavCosts.SNEAK_ONE_BLOCK_TICKS + flatTick + NavCosts.placeTicks(rules));
		out.add(new PathStep(MoveKind.FILL_GAP_AND_CROSS, x, y, z, lx, y, lz,
			List.of(PathStep.BlockChange.placeBlock(gx, y - 1, gz, x, y - 1, z)), 1, cost,
			MoveKind.FILL_GAP_AND_CROSS.defaultTimeoutTicks(), true, false));
	}

	// ---- 第三類：開闢新通道(准許時才展開) ----

	private static void tryDigHorizontal(NavGrid grid, PathRules rules, int x, int y, int z,
										 int nx, int ny, int nz, double flatTick,
										 Rejections rej, List<PathStep> out) {
		rej.trying(MoveKind.DIG_HORIZONTAL, nx, ny, nz);
		Cell floor = grid.cell(nx, ny - 1, nz);
		if (!floor.isKnown()) {
			rej.unloaded++;
			rej.no("not loaded", nx, ny - 1, nz);
			return;
		}
		if (!floor.floorBelowFeet() || floor.isHarmful() || floor.isLava()) {
			rej.no(NOT_APPLICABLE + "no floor to stand on, or the floor hurts (PAVE)", nx, ny - 1, nz);
			return;
		}
		Cell nf = grid.cell(nx, ny, nz);
		Cell nh = grid.cell(nx, ny + 1, nz);
		if (!nf.isKnown() || !nh.isKnown()) {
			rej.unloaded++;
			rej.no("not loaded", nx, ny, nz);
			return;
		}
		if (blocksDigging(nf, rules)) {
			rej.noThing(nf, "in a cell to clear", nx, ny, nz);
			return;
		}
		if (blocksDigging(nh, rules)) {
			rej.noThing(nh, "in a cell to clear", nx, ny + 1, nz);
			return;
		}
		if (nf.passable() && nh.passable()) {
			rej.no(NOT_APPLICABLE + "nothing to dig (WALK)", nx, ny, nz);
			return;
		}

		List<PathStep.BlockChange> breaks = new ArrayList<>(2);
		double rawBreakTicks = 0.0;
		double breakTicks = 0.0;
		if (!nh.passable()) {
			if (!canBreakSafely(grid, rules, nx, ny + 1, nz, rej)) return;
			breaks.add(PathStep.BlockChange.breakBlock(nx, ny + 1, nz));
			rawBreakTicks += nh.breakTicks();
			breakTicks += nh.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, ny + 1, nz));
		}
		if (!nf.passable()) {
			if (!canBreakSafely(grid, rules, nx, ny, nz, rej)) return;
			breaks.add(PathStep.BlockChange.breakBlock(nx, ny, nz));
			rawBreakTicks += nf.breakTicks();
			breakTicks += nf.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, ny, nz));
		}
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;
		double cost = applyCostModifiers(grid, nx, ny, nz, flatTick + breakTicks);
		out.add(new PathStep(MoveKind.DIG_HORIZONTAL, x, y, z, nx, ny, nz, breaks, 0, cost,
			digTimeoutTicks(MoveKind.DIG_HORIZONTAL, rawBreakTicks), true, false));
	}

	/**
	 * 開路斜著挖一格，平的或上下一階(記成 {@link MoveKind#DIG_HORIZONTAL}、{@link MoveKind#DIG_ASCEND}、{@link MoveKind#DIG_DESCEND}，
	 * 終點在斜對角)：身體掃過的兩個轉角與終點那一欄擋路的都挖開，人沿對角線直走過去(路是給玩家走的，不能一直轉彎)。只給開路；
	 * goto 自己臨時挖照東南西北一格一格挖。
	 * <ul>
	 *   <li>平的：兩個轉角與終點，腳與頭那兩層。</li>
	 *   <li>往下一階：兩個轉角與終點，從下一階的腳到上面第 4 格(階梯頭上多留一格，見 {@link #stairHeadroom})。</li>
	 *   <li>往上一階：起點跳起來的頭上與再上一格，兩個轉角從起點的腳到上面第 4 格(和往下一階一樣)，終點的腳與頭。</li>
	 * </ul>
	 * 每一欄先挖上面再挖下面；終點腳下要是站得住的地板(平的而腳下是空的，由斜著鋪照同樣的挖法挖開再放，見 {@link #tryPave})，
	 * 轉角下方會出事的由 {@link #withRoadSides} 補上。
	 * 平的沒有要挖的不走這一步(交給斜走或斜著鋪)；上下一階都挖開了照樣走這一步(之前開好的斜台階)。價錢是斜走一格(上下一階另加跳或下的時間)加上挖的時間：石頭硬只是這段比較貴。
	 */
	private static void tryDigDiagonal(NavGrid grid, PathRules rules, int x, int y, int z, int dx, int dy, int dz, double flatTick,
									   Rejections rej, List<PathStep> out) {
		int nx = x + dx, ny = y + dy, nz = z + dz;
		rej.trying(dy > 0 ? MoveKind.DIG_ASCEND : dy < 0 ? MoveKind.DIG_DESCEND : MoveKind.DIG_HORIZONTAL, nx, ny, nz);
		Cell floor = grid.cell(nx, ny - 1, nz);
		if (!floor.isKnown()) {
			rej.unloaded++;
			rej.no("not loaded", nx, ny - 1, nz);
			return;
		}
		if (!floor.floorBelowFeet() || floor.isHarmful() || floor.isLava()) {
			rej.no(NOT_APPLICABLE + "no floor to stand on, or the floor hurts (PAVE)", nx, ny - 1, nz);
			return;
		}
		int cornerFloor = Math.min(y, ny) - 1;
		if (hotCornerFloor(grid, x + dx, cornerFloor, z) || hotCornerFloor(grid, x, cornerFloor, z + dz)) {
			rej.danger++;
			rej.no("magma under a corner", x + dx, cornerFloor, z);
			return;
		}
		// 每一欄要清空的高度範圍 {x, z, 最低, 最高}
		List<int[]> columns = new ArrayList<>(4);
		if (dy > 0) columns.add(new int[] {x, z, y + 2, y + 3});
		// 上下一階的轉角兩個方向挖一樣高(從低的那一階的腳到上面第 4 格)：回程沿開好的斜台階走，不必再挖
		int cornerLow = Math.min(y, ny), cornerHigh = dy == 0 ? y + 1 : cornerLow + 3;
		columns.add(new int[] {x + dx, z, cornerLow, cornerHigh});
		columns.add(new int[] {x, z + dz, cornerLow, cornerHigh});
		columns.add(new int[] {nx, nz, ny, dy < 0 ? y + 2 : ny + 1});
		List<PathStep.BlockChange> breaks = new ArrayList<>(12);
		double rawBreakTicks = 0.0;
		double breakTicks = 0.0;
		for (int[] c : columns) {
			for (int by = c[3]; by >= c[2]; by--) {
				Cell body = grid.cell(c[0], by, c[1]);
				if (!body.isKnown()) {
					rej.unloaded++;
					rej.no("not loaded", c[0], by, c[1]);
					return;
				}
				if (body.isLava() || body.isWater() || body.isDoorLike() || portalBlocked(body, rules)) {
					rej.noThing(body, "in a cell to clear", c[0], by, c[1]);
					return;
				}
				if (body.passable()) continue;
				if (!canBreakSafely(grid, rules, c[0], by, c[1], rej)) return;
				breaks.add(PathStep.BlockChange.breakBlock(c[0], by, c[1]));
				rawBreakTicks += body.breakTicks();
				breakTicks += body.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(c[0], by, c[1]));
			}
		}
		// 平的斜走已經挖開就是一般的斜走；斜著上下一階沒有一般的走法，已經挖開(之前開過的路)照樣走這一步，回程才走得上開好的斜台階
		if (breaks.isEmpty() && dy == 0) {
			rej.no(NOT_APPLICABLE + "nothing to dig (DIAGONAL)", nx, ny, nz);
			return;
		}
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;
		MoveKind kind = dy > 0 ? MoveKind.DIG_ASCEND : dy < 0 ? MoveKind.DIG_DESCEND : MoveKind.DIG_HORIZONTAL;
		double climb = dy > 0 ? NavCosts.JUMP_UP_EXTRA_TICKS : dy < 0 ? NavCosts.STEP_DOWN_EXTRA_TICKS : 0.0;
		double cost = applyCostModifiers(grid, nx, ny, nz, flatTick * NavCosts.DIAGONAL_FACTOR + climb + breakTicks);
		out.add(new PathStep(kind, x, y, z, nx, ny, nz, breaks, 0, cost, digTimeoutTicks(kind, rawBreakTicks), true, false));
	}

	private static void tryDigAscend(NavGrid grid, PathRules rules, int x, int y, int z,
									 int nx, int ny, int nz, double flatTick,
									 Rejections rej, List<PathStep> out) {
		rej.trying(MoveKind.DIG_ASCEND, nx, ny, nz);
		Cell floor = grid.cell(nx, ny - 1, nz);
		if (!floor.isKnown() || !floor.floorBelowFeet() || floor.isHarmful() || floor.isLava()) {
			rej.no(NOT_APPLICABLE + "no floor to stand on, or the floor hurts", nx, ny - 1, nz);
			return;
		}
		Cell jumpHead = grid.cell(x, y + 2, z);
		Cell nf = grid.cell(nx, ny, nz);
		Cell nh = grid.cell(nx, ny + 1, nz);
		if (!jumpHead.isKnown() || !nf.isKnown() || !nh.isKnown()) {
			rej.unloaded++;
			rej.no("not loaded", nx, ny, nz);
			return;
		}
		if (jumpHead.isWater() || jumpHead.door() == Cell.DoorKind.IRON_DOOR) {
			rej.noThing(jumpHead, "in a cell to clear", x, y + 2, z);
			return;
		}
		if (blocksDigging(nf, rules)) {
			rej.noThing(nf, "in a cell to clear", nx, ny, nz);
			return;
		}
		if (blocksDigging(nh, rules)) {
			rej.noThing(nh, "in a cell to clear", nx, ny + 1, nz);
			return;
		}
		if (jumpHead.passable() && nf.passable() && nh.passable()) {
			rej.no(NOT_APPLICABLE + "nothing to dig (STEP_UP)", nx, ny, nz);
			return;
		}
		// 開路的階梯頭上多留一格(見 stairHeadroom)：起點那一欄跳起來的頭上再一格
		Cell headroom = rules.builds() ? stairHeadroom(grid, x, y + 3, z, rej) : Cell.AIR;
		if (headroom == null) return;

		List<PathStep.BlockChange> breaks = new ArrayList<>(4);
		double rawBreakTicks = 0.0;
		double breakTicks = 0.0;
		if (!headroom.passable()) {
			if (!canBreakSafely(grid, rules, x, y + 3, z, rej)) return;
			breaks.add(PathStep.BlockChange.breakBlock(x, y + 3, z));
			rawBreakTicks += headroom.breakTicks();
			breakTicks += headroom.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(x, y + 3, z));
		}
		if (!jumpHead.passable()) {
			if (!canBreakSafely(grid, rules, x, y + 2, z, rej)) return;
			breaks.add(PathStep.BlockChange.breakBlock(x, y + 2, z));
			rawBreakTicks += jumpHead.breakTicks();
			breakTicks += jumpHead.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(x, y + 2, z));
		}
		if (!nh.passable()) {
			if (!canBreakSafely(grid, rules, nx, ny + 1, nz, rej)) return;
			breaks.add(PathStep.BlockChange.breakBlock(nx, ny + 1, nz));
			rawBreakTicks += nh.breakTicks();
			breakTicks += nh.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, ny + 1, nz));
		}
		if (!nf.passable()) {
			if (!canBreakSafely(grid, rules, nx, ny, nz, rej)) return;
			breaks.add(PathStep.BlockChange.breakBlock(nx, ny, nz));
			rawBreakTicks += nf.breakTicks();
			breakTicks += nf.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, ny, nz));
		}
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;
		double cost = applyCostModifiers(grid, nx, ny, nz, flatTick + NavCosts.JUMP_UP_EXTRA_TICKS + breakTicks);
		out.add(new PathStep(MoveKind.DIG_ASCEND, x, y, z, nx, ny, nz, breaks, 0, cost,
			digTimeoutTicks(MoveKind.DIG_ASCEND, rawBreakTicks), true, false));
	}

	/**
	 * 開路挖的階梯(挖著上下一階、往下鋪又要挖開身體那幾格的)，每一階頭上比剛好過得去多留一格，共 4 格高(使用者定的路的規格，不交給比價：往下走時上一階的天花板會擋住視線，
	 * 看不到下面的路)。只多這一格；goto 自己臨時挖的不留。回傳那一格(要挖或本來就空)；還沒載入、是水或岩漿時回 null，這一步不走。
	 */
	private static Cell stairHeadroom(NavGrid grid, int x, int y, int z, Rejections rej) {
		Cell c = grid.cell(x, y, z);
		if (!c.isKnown()) {
			rej.unloaded++;
			rej.no("stair headroom not loaded", x, y, z);
			return null;
		}
		if (c.isWater() || c.isLava()) {
			rej.noThing(c, "in the stair headroom", x, y, z);
			return null;
		}
		return c;
	}

	private static void tryDigDescend(NavGrid grid, PathRules rules, int x, int y, int z,
									  int nx, int ny, int nz, double flatTick,
									  Rejections rej, List<PathStep> out) {
		rej.trying(MoveKind.DIG_DESCEND, nx, ny, nz);
		Cell floor = grid.cell(nx, ny - 1, nz);
		if (!floor.isKnown() || !floor.floorBelowFeet() || floor.isHarmful() || floor.isLava()) {
			rej.no(NOT_APPLICABLE + "no floor to stand on, or the floor hurts (PAVE)", nx, ny - 1, nz);
			return;
		}
		Cell top = grid.cell(nx, y + 1, nz);
		Cell mid = grid.cell(nx, y, nz);
		Cell bot = grid.cell(nx, ny, nz);
		if (!top.isKnown() || !mid.isKnown() || !bot.isKnown()) {
			rej.unloaded++;
			rej.no("not loaded", nx, ny, nz);
			return;
		}
		if (top.isWater() || top.door() == Cell.DoorKind.IRON_DOOR) {
			rej.noThing(top, "in a cell to clear", nx, y + 1, nz);
			return;
		}
		if (blocksDigging(mid, rules)) {
			rej.noThing(mid, "in a cell to clear", nx, y, nz);
			return;
		}
		if (blocksDigging(bot, rules)) {
			rej.noThing(bot, "in a cell to clear", nx, ny, nz);
			return;
		}
		if (top.passable() && mid.passable() && bot.passable()) {
			rej.no(NOT_APPLICABLE + "nothing to dig (STEP_DOWN)", nx, ny, nz);
			return;
		}
		// 開路的階梯頭上多留一格(見 stairHeadroom)：下一階那一欄共 4 格高
		Cell headroom = rules.builds() ? stairHeadroom(grid, nx, y + 2, nz, rej) : Cell.AIR;
		if (headroom == null) return;

		List<PathStep.BlockChange> breaks = new ArrayList<>(4);
		double rawBreakTicks = 0.0;
		double breakTicks = 0.0;
		if (!headroom.passable()) {
			if (!canBreakSafely(grid, rules, nx, y + 2, nz, rej)) return;
			breaks.add(PathStep.BlockChange.breakBlock(nx, y + 2, nz));
			rawBreakTicks += headroom.breakTicks();
			breakTicks += headroom.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, y + 2, nz));
		}
		if (!top.passable()) {
			if (!canBreakSafely(grid, rules, nx, y + 1, nz, rej)) return;
			breaks.add(PathStep.BlockChange.breakBlock(nx, y + 1, nz));
			rawBreakTicks += top.breakTicks();
			breakTicks += top.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, y + 1, nz));
		}
		if (!mid.passable()) {
			if (!canBreakSafely(grid, rules, nx, y, nz, rej)) return;
			breaks.add(PathStep.BlockChange.breakBlock(nx, y, nz));
			rawBreakTicks += mid.breakTicks();
			breakTicks += mid.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, y, nz));
		}
		if (!bot.passable()) {
			if (!canBreakSafely(grid, rules, nx, ny, nz, rej)) return;
			breaks.add(PathStep.BlockChange.breakBlock(nx, ny, nz));
			rawBreakTicks += bot.breakTicks();
			breakTicks += bot.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, ny, nz));
		}
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;
		double cost = applyCostModifiers(grid, nx, ny, nz, flatTick + NavCosts.STEP_DOWN_EXTRA_TICKS + breakTicks);
		out.add(new PathStep(MoveKind.DIG_DESCEND, x, y, z, nx, ny, nz, breaks, 0, cost,
			digTimeoutTicks(MoveKind.DIG_DESCEND, rawBreakTicks), true, false));
	}

	/**
	 * 挖掉腳下那格往下走。終點是挖完之後實際停下來的那一格：下面緊接著地板就停在 y-1，
	 * 下面是空的就沿著豎井落到第一個落腳面(低地板、地板的上一格或水)，落差受 {@code maxFall} 限制。
	 */
	private static void tryDigDown(NavGrid grid, PathRules rules, int x, int y, int z,
								   int maxFall, Rejections rej, List<PathStep> out) {
		rej.mute();
		Cell floor = grid.cell(x, y - 1, z);
		// 站在低地板上時，挖掉下面那格人不會往下
		if (!floor.isKnown() || !floor.floorBelowFeet() || grid.cell(x, y, z).lowFloor()) return;
		if (!canBreakSafely(grid, rules, x, y - 1, z, rej)) return;
		int scanLimit = Math.max(maxFall, WATER_LANDING_SCAN_BLOCKS);
		for (int drop = 1; drop <= scanLimit; drop++) {
			int ly = y - drop;
			boolean water = false;
			boolean lowFloor = false;
			// drop 1 是剛挖空的那一格，往下才是世界上原有的格子
			if (drop > 1) {
				Cell feet = grid.cell(x, ly, z);
				if (!feet.isKnown()) {
					rej.unloaded++;
					return;
				}
				if (feet.isLava() || feet.isHarmful() || portalBlocked(feet, rules)) {
					rej.danger++;
					return;
				}
				water = feet.isWater();
				lowFloor = feet.lowFloor();
				if (!water && !feet.passable()) return;
			}
			if (!water && !lowFloor) {
				Cell below = grid.cell(x, ly - 1, z);
				if (!below.isKnown()) {
					rej.unloaded++;
					return;
				}
				if (!below.floorBelowFeet()) continue;
				if (below.isHarmful() || below.isLava()) {
					rej.danger++;
					return;
				}
			}
			if (!water && drop > maxFall) {
				rej.fallLimit++;
				return;
			}
			if (!breathClear(grid, x, y, z, x, ly, z, rej)) return;
			double descend = drop == 1 ? NavCosts.STEP_DOWN_EXTRA_TICKS : NavCosts.fallTicks(drop);
			if (water) descend += NavCosts.WATER_ENTRY_EXTRA_TICKS;
			double cost = applyCostModifiers(grid, x, ly, z,
				descend + floor.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(x, y - 1, z)));
			out.add(new PathStep(MoveKind.DIG_DOWN, x, y, z, x, ly, z,
				List.of(PathStep.BlockChange.breakBlock(x, y - 1, z)), 0, cost,
				digTimeoutTicks(MoveKind.DIG_DOWN, floor.breakTicks()), true, false));
			return;
		}
		rej.fallLimit++;
	}

	private static void tryPillarUp(NavGrid grid, PathRules rules, int x, int y, int z,
									int scaffoldUsed, int availableScaffold,
									Rejections rej, List<PathStep> out) {
		rej.mute();
		Cell aboveHead = grid.cell(x, y + 2, z);
		if (!aboveHead.isKnown()) {
			rej.unloaded++;
			return;
		}
		if (aboveHead.isWater() || aboveHead.isLava() || portalBlocked(aboveHead, rules)) {
			rej.danger++;
			return;
		}
		List<PathStep.BlockChange> changes = new ArrayList<>(2);
		double extraBreak = 0.0;
		if (!aboveHead.passable()) {
			if (!rules.breaks() || !canBreakSafely(grid, rules, x, y + 2, z, rej)) return;
			changes.add(PathStep.BlockChange.breakBlock(x, y + 2, z));
			extraBreak = aboveHead.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(x, y + 2, z));
		}
		if (!canPlaceScaffold(grid, x, y, z, scaffoldUsed, availableScaffold, rej)) return;
		if (!breathClear(grid, x, y, z, x, y + 1, z, rej)) return;
		changes.add(PathStep.BlockChange.placeBlock(x, y, z, x, y - 1, z));
		double cost = applyCostModifiers(grid, x, y + 1, z,
			NavCosts.JUMP_UP_EXTRA_TICKS + NavCosts.placeTicks(rules) + extraBreak);
		out.add(new PathStep(MoveKind.PILLAR_UP, x, y, z, x, y + 1, z, changes, 1, cost,
			MoveKind.PILLAR_UP.defaultTimeoutTicks(), true, false));
	}

	private static void tryBridge(NavGrid grid, PathRules rules, int x, int y, int z,
								  int nx, int ny, int nz, int scaffoldUsed, int availableScaffold,
								  Rejections rej, List<PathStep> out) {
		rej.mute();
		Cell floor = grid.cell(nx, ny - 1, nz);
		if (!floor.isKnown()) {
			rej.unloaded++;
			return;
		}
		if (floor.solidSupport()) return; // 已有地板，不需搭橋
		if (!canEnterCell(grid, rules, nx, ny, nz, rej) || !canEnterCell(grid, rules, nx, ny + 1, nz, rej)) return;
		if (!canPlaceScaffold(grid, nx, ny - 1, nz, scaffoldUsed, availableScaffold, rej)) return;
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;

		double cost = applyCostModifiers(grid, nx, ny, nz,
			NavCosts.SNEAK_ONE_BLOCK_TICKS + NavCosts.placeTicks(rules));
		out.add(new PathStep(MoveKind.BRIDGE, x, y, z, nx, ny, nz,
			List.of(PathStep.BlockChange.placeBlock(nx, ny - 1, nz, x, y - 1, z)), 1, cost,
			MoveKind.BRIDGE.defaultTimeoutTicks(), true, false));
	}

	/**
	 * 鋪路面({@link MoveKind#PAVE}，開路專用)：走到 (x+dx, y+dy, z+dz)，往東南西北或斜著走一格，往東南西北時也可以往下一階
	 * ({@code dy} = -1：空中的路沒有地可以走下去，只能一階一階鋪下去)。落腳面是岩漿就放實心方塊；是站上去會受傷、挖得掉的方塊(岩漿塊)
	 * 就先挖掉再放；落腳面是空的也放(站在路上把前面那格放好再走過去，不像搭橋要蹲到邊上)。身體經過的格子擋路就挖開：
	 * 往東南西北照平挖，斜著鋪照斜著平挖({@link #tryDigDiagonal})挖開兩個轉角與終點的腳與頭，人沿對角線走過去，岩石裡腳下是空的那一欄
	 * 不會因為斜著挖要有地板、斜著鋪又不挖而改走兩步正向繞過轉角。落腳那一格四邊掉下去會出事的格子由 {@link #withRoadSides} 補上，放的先後也在那裡排好：
	 * 人站在起點，把前面一整排放好再走上去(往下鋪時先貼著腳下那一格的底面在它下面放一格，下一階的路面才有地方貼)。
	 * 價錢只算時間：走一格、挖的時間、每放一格 {@link NavCosts#placeTicks}。危險倍數照站上去之後還貼著的危險算：
	 * 腳與頭那兩層周圍還有岩漿或火才乘(腳下那一層的岩漿這一步會填掉)。
	 */
	private static void tryPave(NavGrid grid, PathRules rules, int x, int y, int z, int dx, int dy, int dz,
								int scaffoldUsed, int availableScaffold, Rejections rej, List<PathStep> out) {
		int nx = x + dx, nz = z + dz, ny = y + dy;
		rej.trying(MoveKind.PAVE, nx, ny, nz);
		boolean diagonal = dx != 0 && dz != 0;
		Cell floor = grid.cell(nx, ny - 1, nz);
		if (!floor.isKnown()) {
			rej.unloaded++;
			rej.no("not loaded", nx, ny - 1, nz);
			return;
		}
		boolean lava = floor.isLava();
		boolean hurts = !diagonal && !lava && floor.isHarmful() && floor.hasCollision();
		boolean open = !lava && floor.replaceable() && !floor.isWater() && !floor.solidSupport();
		if (!lava && !hurts && !open) {
			rej.no(NOT_APPLICABLE + "the floor is already there (or is water, or magma on a diagonal)", nx, ny - 1, nz);
			return;
		}

		List<PathStep.BlockChange> changes = new ArrayList<>(6);
		double rawBreakTicks = 0.0;
		double breakTicks = 0.0;
		if (diagonal) {
			if (hotCornerFloor(grid, x + dx, y - 1, z) || hotCornerFloor(grid, x, y - 1, z + dz)) {
				rej.danger++;
				rej.no("magma under a corner", x + dx, y - 1, z);
				return;
			}
			// 斜著鋪：身體掃過的兩個轉角與終點，擋路的照斜著平挖一樣挖開，每一欄先挖上面再挖下面
			for (int[] c : new int[][] {{x + dx, z}, {x, z + dz}, {nx, nz}}) {
				for (int by = y + 1; by >= y; by--) {
					Cell body = grid.cell(c[0], by, c[1]);
					if (!body.isKnown()) {
						rej.unloaded++;
						rej.no("not loaded", c[0], by, c[1]);
						return;
					}
					if (body.isLava() || body.isWater() || body.isDoorLike() || portalBlocked(body, rules) || body.passable() && body.isHarmful()) {
						rej.noThing(body, "in a body cell", c[0], by, c[1]);
						return;
					}
					if (body.passable()) continue;
					if (!rules.breaks()) {
						rej.no("a solid block in a body cell, and this move may not dig", c[0], by, c[1]);
						return;
					}
					if (!canBreakSafely(grid, rules, c[0], by, c[1], rej)) return;
					changes.add(PathStep.BlockChange.breakBlock(c[0], by, c[1]));
					rawBreakTicks += body.breakTicks();
					breakTicks += body.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(c[0], by, c[1]));
				}
			}
		} else {
			// 往下鋪又要挖開身體那幾格的是挖出來的階梯：頭上同樣留 4 格高(見 stairHeadroom)
			if (dy < 0 && !(grid.cell(nx, y + 1, nz).passable() && grid.cell(nx, y, nz).passable() && grid.cell(nx, ny, nz).passable())) {
				Cell headroom = stairHeadroom(grid, nx, y + 2, nz, rej);
				if (headroom == null) return;
				if (!headroom.passable()) {
					if (!rules.breaks() || !canBreakSafely(grid, rules, nx, y + 2, nz, rej)) return;
					changes.add(PathStep.BlockChange.breakBlock(nx, y + 2, nz));
					rawBreakTicks += headroom.breakTicks();
					breakTicks += headroom.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, y + 2, nz));
				}
			}
			for (int by = y + 1; by >= ny; by--) {
				Cell c = grid.cell(nx, by, nz);
				if (!c.isKnown()) {
					rej.unloaded++;
					rej.no("not loaded", nx, by, nz);
					return;
				}
				if (c.isLava() || c.isWater() || c.isDoorLike() || portalBlocked(c, rules)) {
					rej.noThing(c, "in a body cell", nx, by, nz);
					return;
				}
				if (c.passable()) continue;
				if (!rules.breaks() || !canBreakSafely(grid, rules, nx, by, nz, rej)) return;
				changes.add(PathStep.BlockChange.breakBlock(nx, by, nz));
				rawBreakTicks += c.breakTicks();
				breakTicks += c.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, by, nz));
			}
		}
		if (hurts) {
			if (!rules.breaks() || !canBreakSafely(grid, rules, nx, ny - 1, nz, true, rej)) return;
			changes.add(PathStep.BlockChange.breakBlock(nx, ny - 1, nz));
			rawBreakTicks += floor.breakTicks();
			breakTicks += floor.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, ny - 1, nz));
		}
		if (!grid.canPlace(nx, ny - 1, nz)) {
			rej.noScaffold++;
			rej.no(RULE_NO_PLACE + " (the road floor)", nx, ny - 1, nz);
			return;
		}
		// 支撐面在 withRoadSides 照放的先後重排
		changes.add(PathStep.BlockChange.placeBlock(nx, ny - 1, nz, x, y - 1, z));
		int places = 1;
		// 往下鋪：腳下那一格的下面也放一格，下一階的路面貼著它
		if (dy < 0) {
			Cell under = grid.cell(x, y - 2, z);
			if (!under.isKnown()) {
				rej.unloaded++;
				rej.no("not loaded", x, y - 2, z);
				return;
			}
			if (!under.solidSupport()) {
				if (!grid.canPlace(x, y - 2, z)) {
					rej.no(RULE_NO_PLACE + " (the block under the step that the next floor attaches to)", x, y - 2, z);
					return;
				}
				if (!under.replaceable() || under.isWater()) {
					rej.noThing(under, "where the block under the step (that the next floor attaches to) goes", x, y - 2, z);
					return;
				}
				changes.add(PathStep.BlockChange.placeBlock(x, y - 2, z, x, y - 1, z));
				places++;
			}
		}
		if (scaffoldUsed + places > availableScaffold) {
			rej.missingMaterial++;
			rej.no("not enough fill", nx, ny - 1, nz);
			return;
		}
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;

		double walk = NavCosts.flatOneBlockTicks(false) * (diagonal ? NavCosts.DIAGONAL_FACTOR : 1.0) + (dy < 0 ? NavCosts.STEP_DOWN_EXTRA_TICKS : 0.0);
		double cost = walk + breakTicks + NavCosts.placeTicks(rules);
		cost = burnsAround(grid, nx, ny, nz) ? applyCostModifiers(grid, nx, ny, nz, cost)
			: cost + Math.max(0.0, grid.transientPenalty(nx, ny, nz));
		cost += (places - 1) * NavCosts.placeTicks(rules);
		out.add(new PathStep(MoveKind.PAVE, x, y, z, nx, ny, nz, changes, places, cost,
			digTimeoutTicks(MoveKind.PAVE, rawBreakTicks), true, false));
	}

	/**
	 * 開路的路面要多寬照「掉下去的後果」決定：這一步落腳那一格的東南西北四格(路面那一層)，掉下去會出事的({@link #dangerousEdge})
	 * 都補成實心，人站在路上任何一格，四邊不是路面就是掉下去沒事的地方。高空或岩漿上方因此是 3 格寬，矮的缺口照樣 1 格寬，
	 * 天然的一格寬岩脊兩側會出事也照補。懸空的一段路(路面底下是空的)一旦是 3 格寬，就一直 3 格寬到踩上實地為止：
	 * 高橋中間經過底下較淺的地方不會縮成 1 格寬再變回 3 格(寬度在一段懸空的路裡最多變一次)。補的格子接在這一步原有的放置後面，一起排出放的先後({@link #orderPlacements})：
	 * 人站在起點就放得到、每一格都貼著已經在的方塊。自己就要放方塊的動作(墊高、搭橋、補缺口)要補兩側就不走這一步(旁邊另外鋪)。
	 * 落腳那一格不會是實心地板(落進水裡、攀爬)時照原樣。
	 * 補不了(不准放、材料不夠、沒有地方貼)就不走這一步。
	 * <p>
	 * 路的兩頭({@code pads}：腳站的格子)另外補成落腳處：周圍八格(路面那一層)裡掉下去會出事的，也一起補成實心，人站在起點或終點往哪個方向動一下都不會掉下去。
	 * 周圍本來就是實地、牆、掉下去沒事的不補；不准放的(門框、傳送門、別人的方塊)、沒有地方貼的、料不夠的跳過，不因此不走這一步。
	 * 這一步自己要挖開、要站進去的格子不補。
	 */
	private static PathStep withRoadSides(NavGrid grid, PathRules rules, PathStep st, List<int[]> pads,
										  int scaffoldUsed, int availableScaffold, Rejections rej) {
		int tx = st.toX(), fy = st.toY() - 1, tz = st.toZ();
		Set<Long> places = new HashSet<>(), breaks = new HashSet<>();
		for (PathStep.BlockChange c : st.changes()) {
			(c.kind() == PathStep.BlockChange.ChangeKind.PLACE ? places : breaks).add(Goal.key(c.x(), c.y(), c.z()));
		}
		long floorKey = Goal.key(tx, fy, tz);
		boolean floorSolid = places.contains(floorKey) || !breaks.contains(floorKey) && grid.cell(tx, fy, tz).solidSupport();
		if (!floorSolid) return st;
		if (!places.contains(floorKey) && hotBesideLowFloor(grid, tx, fy, tz, breaks)) {
			rej.danger++;
			rej.no("low floor beside magma", tx, fy, tz);
			return null;
		}
		boolean keepWide = suspended(grid, tx, fy, tz) && suspended(grid, st.fromX(), st.fromY() - 1, st.fromZ())
			&& wide(grid, st.fromX(), st.fromY() - 1, st.fromZ(), floorKey, places);
		List<int[]> sides = new ArrayList<>(4);
		for (int[] d : CARDINALS) {
			int sx = tx + d[0], sz = tz + d[1];
			if (places.contains(Goal.key(sx, fy, sz))) continue;
			if (!dangerousEdge(grid, rules, sx, fy, sz) && !(keepWide && open(grid, sx, fy, sz))) continue;
			if (!placeable(grid, sx, fy, sz)) {
				rej.noScaffold++;
				if (!grid.canPlace(sx, fy, sz)) rej.no(RULE_NO_PLACE + " (the guard rail where stepping off would hurt)", sx, fy, sz);
				else rej.noThing(grid.cell(sx, fy, sz), "where a guard rail must go (stepping off there would hurt), and it cannot be replaced", sx, fy, sz);
				return null;
			}
			sides.add(new int[] {sx, fy, sz});
		}
		List<int[]> seals = lavaToSeal(grid, st, sides, rej);
		if (seals == null) {
			rej.noScaffold++;
			return null;
		}
		List<int[]> padCells = new ArrayList<>();
		for (int[] pad : pads) {
			for (int[][] dirs : new int[][][] {CARDINALS, DIAGONALS}) {
				for (int[] d : dirs) {
					int px = pad[0] + d[0], py = pad[1] - 1, pz = pad[2] + d[1];
					long key = Goal.key(px, py, pz);
					if (places.contains(key) || breaks.contains(key) || inBody(st, px, py, pz) || contains(sides, px, py, pz) || contains(padCells, px, py, pz)) continue;
					if (!dangerousEdge(grid, rules, px, py, pz) || !placeable(grid, px, py, pz)) continue;
					padCells.add(new int[] {px, py, pz});
				}
			}
		}
		// 鋪路的放置一律重排(斜著鋪、往下鋪的落腳面要貼著這一步先放的方塊)
		if (sides.isEmpty() && seals.isEmpty() && padCells.isEmpty() && st.kind() != MoveKind.PAVE) return st;
		// 自己就要放方塊的動作(墊高、搭橋、補缺口)不補兩側：那裡掉下去會出事，交給鋪路
		if (st.kind() != MoveKind.PAVE && !places.isEmpty()) {
			rej.no("a step that places its own blocks also needs guard rails", tx, fy, tz);
			return null;
		}
		int used = st.scaffoldUsed() + sides.size() + seals.size();
		if (scaffoldUsed + used > availableScaffold) {
			rej.missingMaterial++;
			int[] first = sides.isEmpty() ? new int[] {tx, fy, tz} : sides.getFirst();
			rej.no("not enough fill for the guard rails and lava seals", first[0], first[1], first[2]);
			return null;
		}
		List<PathStep.BlockChange> changes = new ArrayList<>(st.changes().size() + sides.size());
		List<int[]> toPlace = new ArrayList<>();
		for (PathStep.BlockChange c : st.changes()) {
			if (c.kind() == PathStep.BlockChange.ChangeKind.BREAK) changes.add(c);
			else toPlace.add(new int[] {c.x(), c.y(), c.z()});
		}
		toPlace.addAll(sides);
		toPlace.addAll(seals);
		int required = toPlace.size();
		List<PathStep.BlockChange> ordered = orderPlacements(grid, toPlace, padCells, availableScaffold - scaffoldUsed - used, breaks, rej,
			p -> placePurpose(grid, st, sides, seals, p));
		if (ordered == null) {
			rej.noScaffold++;
			return null;
		}
		int padded = ordered.size() - required;
		if (sides.isEmpty() && seals.isEmpty() && padded == 0 && st.kind() != MoveKind.PAVE) return st;
		changes.addAll(ordered);
		int added = sides.size() + seals.size() + padded;
		double cost = st.costTicks() + added * NavCosts.placeTicks(rules);
		int timeout = st.timeoutTicks() + added * ROAD_SIDE_TIMEOUT_TICKS;
		return new PathStep(st.kind(), st.fromX(), st.fromY(), st.fromZ(), tx, st.toY(), tz, changes, used + padded, cost, timeout, true, false);
	}

	/**
	 * 這一步要堵掉的岩漿：落腳那一格周圍八格、補的路面上方與它四邊，腳與頭那兩層的岩漿。人寬 0.6 格，靠邊站時身體伸進隔壁那一格，
	 * 隔壁腳那麼高的岩漿會燒到人；補的路面旁邊腳那麼高的岩漿(從崖邊流下來的)會流上新補的路面。這些格子放實心方塊，堵成路的一部分。
	 * <p>
	 * 會從上方流到人身上的岩漿也堵：落腳那一欄與周圍八欄，從頭上一格往上一路是空的、碰到岩漿({@link #lavaFallsTo})，
	 * 那一欄在頭上一格放實心方塊，人的頭上也一起封住(岩漿落在旁邊的封口上會往旁邊流，再從人頭上掉下來；
	 * 遊戲測試：地獄回程把旁邊流下來的岩漿堵在腳與頭那兩層，上一層的岩漿往旁邊流、掉進人的頭那一格)。
	 * 有一格不准放就回 null(這一步不走)。
	 */
	private static List<int[]> lavaToSeal(NavGrid grid, PathStep st, List<int[]> sides, Rejections rej) {
		int tx = st.toX(), ty = st.toY(), tz = st.toZ();
		List<int[]> seals = new ArrayList<>();
		Set<Long> places = new HashSet<>(), breaks = new HashSet<>();
		for (PathStep.BlockChange c : st.changes()) {
			(c.kind() == PathStep.BlockChange.ChangeKind.PLACE ? places : breaks).add(Goal.key(c.x(), c.y(), c.z()));
		}
		boolean overhead = lavaFallsTo(grid, tx, ty + 2, tz, places, breaks);
		for (int[][] dirs : new int[][][] {CARDINALS, DIAGONALS}) {
			for (int[] d : dirs) {
				int cx = tx + d[0], cz = tz + d[1];
				if (!lavaFallsTo(grid, cx, ty + 2, cz, places, breaks)) continue;
				overhead = true;
				if (!contains(seals, cx, ty + 2, cz)) seals.add(new int[] {cx, ty + 2, cz});
			}
		}
		if (overhead && !places.contains(Goal.key(tx, ty + 2, tz)) && !grid.cell(tx, ty + 2, tz).solidSupport()) {
			seals.add(new int[] {tx, ty + 2, tz});
		}
		for (int y = ty; y <= ty + 1; y++) {
			for (int[][] dirs : new int[][][] {CARDINALS, DIAGONALS}) {
				for (int[] d : dirs) addLava(grid, st, seals, tx + d[0], y, tz + d[1]);
			}
			for (int[] side : sides) {
				addLava(grid, st, seals, side[0], y, side[2]);
				for (int[] d : CARDINALS) addLava(grid, st, seals, side[0] + d[0], y, side[2] + d[1]);
			}
		}
		for (int[] c : seals) {
			if (!grid.canPlace(c[0], c[1], c[2])) {
				rej.no(RULE_NO_PLACE + " (" + (rej.detailed() ? sealPurpose(grid, st, c) : "a block sealing lava") + ")", c[0], c[1], c[2]);
				return null;
			}
		}
		return seals;
	}

	/**
	 * 明細：這一步要放的 {@code p} 是做什麼的：補的路邊({@code sides})、堵岩漿({@code seals}，見 {@link #sealPurpose})，
	 * 或這一步本身的放置(鋪路的路面、墊腳、補缺口)。那一格在一道流下來的岩漿裡、或上面有岩漿流下來({@link #lavaFall})時，
	 * 接著說是哪一欄、岩漿從多高到多高(頭上一層的封口在 {@link #sealPurpose} 已經說了)。
	 */
	private static String placePurpose(NavGrid grid, PathStep st, List<int[]> sides, List<int[]> seals, int[] p) {
		String what;
		if (contains(sides, p[0], p[1], p[2])) what = "the guard rail where stepping off would hurt";
		else if (contains(seals, p[0], p[1], p[2])) what = sealPurpose(grid, st, p);
		else if (p[0] == st.toX() && p[1] == st.toY() - 1 && p[2] == st.toZ()) what = "the road floor";
		else what = "a block this " + st.kind().name() + " step places";
		if (what.contains(LAVA_FALL_WORDS)) return what;
		String fall = lavaFall(grid, p[0], p[1], p[2]);
		return fall == null ? what : what + ", in " + fall + ",";
	}

	/**
	 * 明細：堵岩漿的這一格是哪一種({@link #lavaToSeal})：頭上一層的是封住從上面流下來的岩漿(說出是哪一欄、岩漿從多高到多高)，
	 * 或人頭上那一格的蓋子(旁邊封住的岩漿會往旁邊流、從人頭上掉下來)；腳與頭那兩層的是堵住旁邊的岩漿。
	 */
	private static String sealPurpose(NavGrid grid, PathStep st, int[] c) {
		if (c[1] != st.toY() + 2) return "the block filling lava beside the road";
		String column = lavaColumn(grid, c[0], c[1], c[2]);
		if (column != null) return "the seal over head height against " + column;
		return "the cover over the head (lava comes down a column next to it)";
	}

	/** 明細裡說一道流下來的岩漿的字頭(後面接欄位與高度範圍，見 {@link #lavaRun})。 */
	private static final String LAVA_FALL_WORDS = "lava coming down the column ";

	/**
	 * 要放方塊的 (x, y, z) 跟一道流下來的岩漿有關時，那一道岩漿({@link #lavaRun})：這一格是岩漿、上面一格也是(在瀑布裡)，
	 * 或這一格不是岩漿、往上幾格內有岩漿會流下來({@link #lavaColumn})。這一格是岩漿、上面不是(岩漿池的表面)回 null。
	 * 方塊狀態網格答不出(源頭或往下流)，往下流與否照上下疊著的岩漿判斷；遊戲端的方塊欄另外寫出狀態。
	 */
	private static String lavaFall(NavGrid grid, int x, int y, int z) {
		if (!grid.cell(x, y, z).isLava()) return lavaColumn(grid, x, y, z);
		return grid.cell(x, y + 1, z).isLava() ? lavaRun(grid, x, y, z) : null;
	}

	/**
	 * 從 (x, y, z) 往上照 {@link #lavaFallsTo} 找到的那一段岩漿({@link #lavaRun})；沒有會流下來的岩漿回 null。
	 */
	private static String lavaColumn(NavGrid grid, int x, int y, int z) {
		for (int cy = y; cy < y + LAVA_FALL_LOOKUP; cy++) {
			Cell c = grid.cell(x, cy, z);
			if (c.isLava()) return lavaRun(grid, x, cy, z);
			if (!c.isKnown() || !c.passable() || c.isWater()) return null;
		}
		return null;
	}

	/**
	 * (x, y, z) 這一格岩漿所在、上下連著的那一段，寫成「從哪一欄、哪個高度到哪個高度」：
	 * {@code lava coming down the column x,z (lava from y=a up to y=b)}；往上或往下看到 {@link #LAVA_COLUMN_REPORT} 格還是岩漿，
	 * 寫「或更高」「或更低」。
	 */
	private static String lavaRun(NavGrid grid, int x, int y, int z) {
		int bottom = y;
		while (bottom > y - LAVA_COLUMN_REPORT && grid.cell(x, bottom - 1, z).isLava()) bottom--;
		int top = y;
		while (top < y + LAVA_COLUMN_REPORT && grid.cell(x, top + 1, z).isLava()) top++;
		return LAVA_FALL_WORDS + x + "," + z + " (lava from y=" + bottom + (bottom == y - LAVA_COLUMN_REPORT ? " or lower" : "")
			+ " up to y=" + top + (top == y + LAVA_COLUMN_REPORT ? " or higher" : "") + ")";
	}

	/**
	 * 斜著走的轉角腳下是會傷人的實心方塊(岩漿塊)：身體寬 0.6 格，斜走時碰撞箱的中心掃過四欄交界，原版挑離中心最近的那塊當踩著的方塊，
	 * 可能挑到轉角(遊戲測試：地獄開路踩到岩漿塊)。開路的路不這樣走；goto 照危險倍數加價。
	 */
	private static boolean hotCornerFloor(NavGrid grid, int x, int y, int z) {
		Cell c = grid.cell(x, y, z);
		return c.isKnown() && c.isHarmful() && c.hasCollision() && !c.isLava();
	}

	/**
	 * 落腳那一格的地板比整格矮(靈魂沙這類)，周圍八格同一層有比它高的會傷人的實心方塊(岩漿塊)、這一步沒挖掉：人靠邊站時身體架在比較高的
	 * 岩漿塊上，原版把它當成踩著的方塊(遊戲測試：地獄開路下一階落在靈魂沙上、旁邊是岩漿塊，被燙到)。開路的路不站這裡；
	 * 地板是整格的，原版挑離中心最近的那塊，一定是自己的地板。
	 */
	private static boolean hotBesideLowFloor(NavGrid grid, int x, int y, int z, Set<Long> breaks) {
		Cell floor = grid.cell(x, y, z);
		if (floor.maxY() >= FULL_BLOCK_TOP) return false;
		for (int[][] dirs : new int[][][] {CARDINALS, DIAGONALS}) {
			for (int[] d : dirs) {
				int nx = x + d[0], nz = z + d[1];
				Cell c = grid.cell(nx, y, nz);
				if (hotCornerFloor(grid, nx, y, nz) && c.maxY() > floor.maxY() && !breaks.contains(Goal.key(nx, y, nz))) return true;
			}
		}
		return false;
	}

	/** 整格方塊的頂(碰撞箱高到這裡以上算整格)。 */
	private static final double FULL_BLOCK_TOP = 1.0 - 1e-6;

	/** (x, y, z) 可以直接放方塊上去(可替換的方塊或岩漿)，規則也准。 */
	static boolean placeable(NavGrid grid, int x, int y, int z) {
		Cell c = grid.cell(x, y, z);
		return (c.replaceable() || c.isLava()) && grid.canPlace(x, y, z);
	}

	/**
	 * 從 (x, y, z) 往上一路是空的(這一步挖開的算空，這一步放的算實心)，在 {@link #LAVA_FALL_LOOKUP} 格內碰到岩漿：岩漿會往下流到 y 這一層。
	 * 碰到實心、水或沒載入的格子就停。
	 */
	private static boolean lavaFallsTo(NavGrid grid, int x, int y, int z, Set<Long> places, Set<Long> breaks) {
		for (int cy = y; cy < y + LAVA_FALL_LOOKUP; cy++) {
			long key = Goal.key(x, cy, z);
			if (places.contains(key)) return false;
			Cell c = grid.cell(x, cy, z);
			if (breaks.contains(key)) continue;
			if (c.isLava()) return true;
			if (!c.isKnown() || !c.passable() || c.isWater()) return false;
		}
		return false;
	}

	/**
	 * 往頭上看幾格有沒有會流下來的岩漿(設計取捨：岩漿一格一格往下流，地獄每 10 tick 一格、主世界每 30 tick 一格，8 格至少 80 tick，
	 * 比開路一步長；更高的岩漿下一步重算時已經流近了，照樣堵得到。不往上看到世界頂，開闊的地方每一步要看九欄幾百格)。
	 */
	private static final int LAVA_FALL_LOOKUP = 8;

	private static void addLava(NavGrid grid, PathStep st, List<int[]> seals, int x, int y, int z) {
		if (grid.cell(x, y, z).isLava() && !inBody(st, x, y, z) && !contains(seals, x, y, z)) seals.add(new int[] {x, y, z});
	}

	/** (x, y, z) 是這一步起點或終點人身體佔的格子(腳或頭)。 */
	private static boolean inBody(PathStep st, int x, int y, int z) {
		return x == st.fromX() && z == st.fromZ() && (y == st.fromY() || y == st.fromY() + 1)
			|| x == st.toX() && z == st.toZ() && (y == st.toY() || y == st.toY() + 1);
	}

	private static boolean contains(List<int[]> cells, int x, int y, int z) {
		for (int[] c : cells) {
			if (c[0] == x && c[1] == y && c[2] == z) return true;
		}
		return false;
	}

	/** 路面 (x, y, z) 底下是空的(懸空的路：橋、鋪在岩漿上)。 */
	private static boolean suspended(NavGrid grid, int x, int y, int z) {
		Cell below = grid.cell(x, y - 1, z);
		return below.isKnown() && !below.solidSupport();
	}

	/** 路面那一層的 (x, y, z) 是空的(走得過去、不是水)：站在旁邊的路面，這一邊沒有路。 */
	private static boolean open(NavGrid grid, int x, int y, int z) {
		Cell c = grid.cell(x, y, z);
		return c.isKnown() && c.passable() && !c.isWater();
	}

	/** 路面 (x, y, z) 四邊都是路面(或水)：3 格寬。{@code landing} 是這一步的落腳面，算在 {@code places} 裡放。 */
	private static boolean wide(NavGrid grid, int x, int y, int z, long landing, Set<Long> places) {
		for (int[] d : CARDINALS) {
			long key = Goal.key(x + d[0], y, z + d[1]);
			if (key == landing && places.contains(key)) continue;
			if (open(grid, x + d[0], y, z + d[1])) return false;
		}
		return true;
	}

	/** 補一格路面兩側多給的逾時(設計取捨：同搭橋放一格等伺服器確認的時間)。 */
	private static final int ROAD_SIDE_TIMEOUT_TICKS = 40;

	/**
	 * 排出 {@code cells} 的放置先後與各自貼的方塊：每一格貼著下面或東南西北已經是實心(而且這一步沒挖掉)、或先放好的方塊，
	 * 照清單的順序能放就放，放不了的等前面的放好再試。有一格怎麼排都沒地方貼就回 null。{@code optional} 排在後面、盡力而為：
	 * 最多放 {@code spare} 格，沒地方貼的略過，不因此回 null。
	 */
	private static List<PathStep.BlockChange> orderPlacements(NavGrid grid, List<int[]> cells, List<int[]> optional, int spare,
															  Set<Long> breaks, Rejections rej, Function<int[], String> purpose) {
		List<PathStep.BlockChange> ordered = new ArrayList<>(cells.size());
		Set<Long> placed = new HashSet<>();
		List<int[]> pending = new ArrayList<>(cells);
		while (!pending.isEmpty()) {
			boolean progress = false;
			for (int i = 0; i < pending.size(); i++) {
				int[] p = pending.get(i);
				int[] support = supportFor(grid, p, breaks, placed);
				if (support == null) continue;
				ordered.add(PathStep.BlockChange.placeBlock(p[0], p[1], p[2], support[0], support[1], support[2]));
				placed.add(Goal.key(p[0], p[1], p[2]));
				pending.remove(i);
				progress = true;
				break;
			}
			if (!progress) {
				int[] p = pending.getFirst();
				if (rej.detailed()) rej.no(purpose.apply(p) + " " + RULE_NOTHING_TO_ATTACH, p[0], p[1], p[2]);
				return null;
			}
		}
		// 盡力而為的格子(路兩頭的落腳處)：照清單的順序放得上去、料還夠的才放，其餘略過
		List<int[]> extra = new ArrayList<>(optional);
		boolean progress = true;
		while (progress && spare > 0) {
			progress = false;
			for (int i = 0; i < extra.size(); i++) {
				int[] p = extra.get(i);
				int[] support = supportFor(grid, p, breaks, placed);
				if (support == null) continue;
				ordered.add(PathStep.BlockChange.placeBlock(p[0], p[1], p[2], support[0], support[1], support[2]));
				placed.add(Goal.key(p[0], p[1], p[2]));
				extra.remove(i);
				spare--;
				progress = true;
				break;
			}
		}
		return ordered;
	}

	/** (p) 可以貼著放的方塊：東南西北同一層先看，再看下面一格，最後看上面一格(貼著它的底面)。 */
	private static int[] supportFor(NavGrid grid, int[] p, Set<Long> breaks, Set<Long> placed) {
		for (int[] d : CARDINALS) {
			int sx = p[0] + d[0], sz = p[2] + d[1];
			if (solidAfter(grid, sx, p[1], sz, breaks, placed)) return new int[] {sx, p[1], sz};
		}
		if (solidAfter(grid, p[0], p[1] - 1, p[2], breaks, placed)) return new int[] {p[0], p[1] - 1, p[2]};
		return solidAfter(grid, p[0], p[1] + 1, p[2], breaks, placed) ? new int[] {p[0], p[1] + 1, p[2]} : null;
	}

	private static boolean solidAfter(NavGrid grid, int x, int y, int z, Set<Long> breaks, Set<Long> placed) {
		long k = Goal.key(x, y, z);
		return placed.contains(k) || !breaks.contains(k) && grid.cell(x, y, z).solidSupport();
	}

	/**
	 * 開路時 (x, y, z) 這一格(路面那一層)是會出事的邊：人從旁邊的路面一腳踩進來會受傷或死。是岩漿、火這類碰了會受傷的格子；
	 * 或是空的(不是水)，往下掉超過原版不扣血的高度({@link NavCosts#DEFAULT_MAX_FALL} 格)、落點是岩漿或碰了會受傷的方塊。
	 * 實心、是水、掉下去沒事的矮缺口都不算。往下看到還沒載入的格子當成不是(看不到就不補)。
	 */
	public static boolean dangerousEdge(NavGrid grid, PathRules rules, int x, int y, int z) {
		if (!rules.builds()) return false;
		Cell c = grid.cell(x, y, z);
		if (!c.isKnown() || c.isWater()) return false;
		if (c.isLava() || c.passable() && c.isHarmful()) return true;
		if (!c.passable()) return false;
		// 腳原本在 y+1，掉到第 d 格下面的方塊上，落差 d 格
		for (int d = 1; d <= NavCosts.DEFAULT_MAX_FALL; d++) {
			Cell below = grid.cell(x, y - d, z);
			if (!below.isKnown() || below.isWater()) return false;
			if (below.isLava() || below.isHarmful()) return true;
			if (!below.passable()) return false;
		}
		return true;
	}

	/** (x, y, z) 東南西北有沒有會出事的邊。 */
	private static boolean besideDangerousEdge(NavGrid grid, PathRules rules, int x, int y, int z) {
		for (int[] d : CARDINALS) {
			if (dangerousEdge(grid, rules, x + d[0], y, z + d[1])) return true;
		}
		return false;
	}

	/** 腳在 (x, y, z) 時，腳與頭那兩層的周圍一圈(含斜角)有沒有岩漿或火。 */
	private static boolean burnsAround(NavGrid grid, int x, int y, int z) {
		for (int yy = y; yy <= y + 1; yy++) {
			for (int ddx = -1; ddx <= 1; ddx++) {
				for (int ddz = -1; ddz <= 1; ddz++) {
					Cell c = grid.cell(x + ddx, yy, z + ddz);
					if (c.isLava() || c.hazard() == Cell.HazardKind.FIRE) return true;
				}
			}
		}
		return false;
	}
}
