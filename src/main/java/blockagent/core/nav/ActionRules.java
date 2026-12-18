package blockagent.core.nav;

import blockagent.core.world.DoorwayPolicy;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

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
		/** 開路時做完走不回去的單向走法(見 {@code PathRules.builds})。 */
		public int oneWay;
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
		int first = out.size();
		expandAll(grid, rules, config, x, y, z, scaffoldUsed, availableScaffold, allowNewPassage, arrivedOnSolid, drivers, rej, out);
		// 開路：踩上自家一格寬的墊腳橋只能用 PAVE(補兩側)，其他動作(平走、斜走、上下台階)都不行
		if (rules.builds()) {
			for (int i = out.size() - 1; i >= first; i--) {
				PathStep st = out.get(i);
				if (st.kind() != MoveKind.PAVE && narrowOwnScaffold(grid, rules, st.toX(), st.toY() - 1, st.toZ())) {
					out.remove(i);
				}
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
		boolean inWater = feet.isWater() || (originallyStanding && head.isKnown() && head.isWater());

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
					if (rules.places() && drivers.contains(MoveKind.BRIDGE)) {
						tryBridge(grid, rules, x, y, z, nx, y, nz, scaffoldUsed, availableScaffold, rej, out);
					}
					if (rules.builds() && rules.places() && drivers.contains(MoveKind.PAVE)) {
						tryPave(grid, rules, x, y, z, dx, dz, scaffoldUsed, availableScaffold, rej, out);
					}
				}
			}

			// 4. 斜走(四角淨空 + 不擠縫)
			if (standingSolid && drivers.contains(MoveKind.DIAGONAL)) {
				for (int[] d : DIAGONALS) {
					tryDiagonal(grid, rules, x, y, z, baseY, x + d[0], y, z + d[1], d[0], d[1], flatTick, rej, out);
				}
			}

			// 5. 垂直開闢(准許開闢新通道時才展開：往下挖、原地墊高)
			if (allowNewPassage && standingSolid) {
				if (rules.breaks() && drivers.contains(MoveKind.DIG_DOWN)) {
					tryDigDown(grid, rules, x, y, z, maxFall, rej, out);
				}
				if (rules.places() && drivers.contains(MoveKind.PILLAR_UP)) {
					tryPillarUp(grid, rules, x, y, z, !originallyStanding, scaffoldUsed, availableScaffold, rej, out);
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
			return false;
		}
		if (c.isHarmful() || c.isLava() || portalBlocked(c, rules)) {
			rej.danger++;
			return false;
		}
		return c.passable();
	}

	private static boolean canStandDestination(NavGrid grid, PathRules rules, int x, int y, int z, Rejections rej) {
		Cell feet = grid.cell(x, y, z);
		Cell head = grid.cell(x, y + 1, z);
		Cell below = grid.cell(x, y - 1, z);
		if (!feet.isKnown() || !head.isKnown() || !below.isKnown()) {
			rej.unloaded++;
			return false;
		}
		if (portalBlocked(feet, rules) || portalBlocked(head, rules)
			|| feet.isHarmful() || head.isHarmful() || below.isHarmful()) {
			rej.danger++;
			return false;
		}
		return !Double.isNaN(standSurfaceY(grid, x, y, z));
	}

	private static boolean breathClear(NavGrid grid, int ax, int ay, int az, int bx, int by, int bz, Rejections rej) {
		if (grid.breathBlocked(ax, ay, az, bx, by, bz)) {
			rej.breath++;
			return false;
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
			return false;
		}
		if (!c.breakable() || !Double.isFinite(c.breakTicks())) {
			rej.protectedBlock++;
			return false;
		}
		if (!grid.canBreak(x, y, z)) {
			rej.protectedBlock++;
			return false;
		}
		// 避免挖開直接相鄰岩漿的方塊導致岩漿灌入，也絕不挖掉門的正下方支撐(26.3 DoorBlock.canSurvive 會讓門整扇掉落)。
		// 開路另外避開水：水流進來會把路淹成走不過去
		for (int[] d : CARDINALS) {
			if (!refilledAtOnce && floods(grid.cell(x + d[0], y, z + d[1]), rules)) {
				rej.danger++;
				return false;
			}
		}
		Cell above = grid.cell(x, y + 1, z);
		if (floods(above, rules)) {
			rej.danger++;
			return false;
		}
		if (above.isDoorLike()) {
			rej.protectedBlock++;
			return false;
		}
		return true;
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
		if (!canStandDestination(grid, rules, nx, ny, nz, rej)) return;
		double destY = standSurfaceY(grid, nx, ny, nz);
		double rise = destY - baseY;
		if (rise > NavCosts.MAX_JUMP_HEIGHT) return;
		if (rise > NavCosts.MAX_AUTO_STEP_HEIGHT && !hasHeadroom(grid, x, y, z, baseY + rise, true)) return;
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
		if (feet.isDoorLike() && (moveDir == null || isDoorEntryBlocked(feet, moveDir))) return false;
		if (head.isDoorLike() && (moveDir == null || isDoorEntryBlocked(head, moveDir))) return false;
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
		if (!canEnterNonDoorStep(grid, rules, nx, ny, nz, null, rej)) return;
		if (grid.cell(x, y, z).isDoorLike() || grid.cell(x, y + 1, z).isDoorLike()) return;
		double destY = standSurfaceY(grid, nx, ny, nz);
		// 斜走限平地或自動跨台階高度內，避免擦角跳躍
		if (Math.abs(destY - baseY) > NavCosts.MAX_AUTO_STEP_HEIGHT) return;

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
			return false;
		}
		if (feet.isHarmful() || head.isHarmful() || feet.isLava() || head.isLava()
			|| portalBlocked(feet, rules) || portalBlocked(head, rules)) {
			rej.danger++;
			return false;
		}
		if (feet.isDoorLike() || head.isDoorLike()) return false;
		if (feet.isWater() || head.isWater()) return false;
		double hw = NavCosts.PLAYER_HALF_WIDTH + NavCosts.SQUEEZE_MARGIN;
		double ax0 = cx + 0.5 - hw, ax1 = cx + 0.5 + hw;
		double az0 = cz + 0.5 - hw, az1 = cz + 0.5 + hw;
		double ay0 = baseY + NavCosts.MAX_AUTO_STEP_HEIGHT + 1e-4;
		double ay1 = baseY + NavCosts.PLAYER_HEIGHT - 1e-4;
		// 檢查轉角柱從地板到頭頂：若有超過自動跨高的碰撞箱擋住斜線即不走
		for (int yy = cy; yy <= cy + 1; yy++) {
			Cell c = yy == cy ? feet : head;
			for (Box3 box : c.boxes()) {
				if (box.intersectsShifted(cx, yy, cz, ax0, ay0, az0, ax1, ay1, az1)) return false;
				// 任何佔據 > 0.1 高度的低矮障礙(非薄地毯/裝飾)若擋在轉角腳下也排除
				if (yy == cy && box.maxY() > 0.1 && box.intersectsShifted(cx, yy, cz, ax0, baseY + 0.1, az0, ax1, ay1, az1)) {
					return false;
				}
			}
		}
		// 轉角下方不能是岩漿或碰了會受傷的方塊(岩漿塊)：斜走時碰撞箱掃過轉角，原版會把它當成腳下支撐的方塊
		// (遊戲測試：地獄開路的終點附近斜走擦過岩漿塊的角，扣 0.4 點血)
		Cell below = grid.cell(cx, cy - 1, cz);
		if (below.isKnown() && (below.isLava() || below.isHarmful())) {
			rej.danger++;
			return false;
		}
		return true;
	}

	private static void tryStepUp(NavGrid grid, PathRules rules, int x, int y, int z, double baseY,
								  boolean dugStart, int nx, int ny, int nz, double flatTick,
								  Rejections rej, List<PathStep> out) {
		DoorwayPolicy.Dir moveDir = DoorwayPolicy.Dir.fromStep(nx - x, nz - z);
		if (!canExitNonDoorStep(grid, x, y, z, moveDir)) return;
		if (!canEnterNonDoorStep(grid, rules, nx, ny, nz, moveDir, rej)) return;
		double destY = standSurfaceY(grid, nx, ny, nz);
		double rise = destY - baseY;
		if (rise <= 0.0 || rise > NavCosts.MAX_JUMP_HEIGHT) return;
		// 起跳頭頂淨空：起點上方需要容納起跳後高度(若剛挖進起點，起點腳/頭已清空，只需驗 y+2)
		if (dugStart) {
			Cell aboveHead = grid.cell(x, y + 2, z);
			if (!aboveHead.isKnown() || !aboveHead.passable() || aboveHead.isHarmful() || aboveHead.isLava()) return;
		} else if (!hasHeadroom(grid, x, y, z, destY, true)) {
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
		DoorwayPolicy.Dir moveDir = DoorwayPolicy.Dir.fromStep(nx - x, nz - z);
		if (!canExitNonDoorStep(grid, x, y, z, moveDir)) return;
		// 跨出去那一格(nx, y, nz)與頭(nx, y+1, nz)必須暢通
		if (!canEnterCell(grid, rules, nx, y, nz, rej) || !canEnterCell(grid, rules, nx, y + 1, nz, rej)) return;
		if (!canEnterNonDoorStep(grid, rules, nx, ny, nz, moveDir, rej)) return;
		double destY = standSurfaceY(grid, nx, ny, nz);
		if (baseY - destY > NavCosts.DEFAULT_MAX_FALL) return;
		if (!breathClear(grid, x, y, z, nx, ny, nz, rej)) return;

		double cost = applyCostModifiers(grid, nx, ny, nz, flatTick + NavCosts.STEP_DOWN_EXTRA_TICKS);
		out.add(new PathStep(MoveKind.STEP_DOWN, x, y, z, nx, ny, nz, List.of(), 0, cost,
			MoveKind.STEP_DOWN.defaultTimeoutTicks(), false, false));
	}

	private static void tryFall(NavGrid grid, PathRules rules, int x, int y, int z, int nx, int nz,
								int maxFall, double flatTick, Rejections rej, List<PathStep> out) {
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

	private static void tryClimbUp(NavGrid grid, PathRules rules, int x, int y, int z, Rejections rej, List<PathStep> out) {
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
		int gx = x + dx, gz = z + dz;
		int lx = x + 2 * dx, lz = z + 2 * dz;
		Cell gapFloor = grid.cell(gx, y - 1, gz);
		if (!gapFloor.isKnown()) {
			rej.unloaded++;
			return;
		}
		// 缺口下方原本不能站，且必須可替換
		if (gapFloor.solidSupport() || !gapFloor.replaceable() || gapFloor.isLava()) return;
		if (opensOntoLava(grid, rules, gx, y - 1, gz)) return; // 開路時岩漿上方的路面由 PAVE 鋪成 3 格寬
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
		Cell floor = grid.cell(nx, ny - 1, nz);
		if (!floor.isKnown()) {
			rej.unloaded++;
			return;
		}
		if (!floor.floorBelowFeet() || floor.isHarmful() || floor.isLava()) return;
		Cell nf = grid.cell(nx, ny, nz);
		Cell nh = grid.cell(nx, ny + 1, nz);
		if (!nf.isKnown() || !nh.isKnown()) {
			rej.unloaded++;
			return;
		}
		if (nf.isWater() || nh.isWater() || nf.door() == Cell.DoorKind.IRON_DOOR || nh.door() == Cell.DoorKind.IRON_DOOR
			|| portalBlocked(nf, rules) || portalBlocked(nh, rules)) return;
		if (nf.passable() && nh.passable()) return; // 不需挖，交給 WALK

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

	private static void tryDigAscend(NavGrid grid, PathRules rules, int x, int y, int z,
									 int nx, int ny, int nz, double flatTick,
									 Rejections rej, List<PathStep> out) {
		Cell floor = grid.cell(nx, ny - 1, nz);
		if (!floor.isKnown() || !floor.floorBelowFeet() || floor.isHarmful() || floor.isLava()) return;
		Cell jumpHead = grid.cell(x, y + 2, z);
		Cell nf = grid.cell(nx, ny, nz);
		Cell nh = grid.cell(nx, ny + 1, nz);
		if (!jumpHead.isKnown() || !nf.isKnown() || !nh.isKnown()) {
			rej.unloaded++;
			return;
		}
		if (jumpHead.isWater() || nf.isWater() || nh.isWater()
			|| jumpHead.door() == Cell.DoorKind.IRON_DOOR || nf.door() == Cell.DoorKind.IRON_DOOR || nh.door() == Cell.DoorKind.IRON_DOOR
			|| portalBlocked(nf, rules) || portalBlocked(nh, rules)) return;
		if (jumpHead.passable() && nf.passable() && nh.passable()) return; // 交給 STEP_UP

		List<PathStep.BlockChange> breaks = new ArrayList<>(3);
		double rawBreakTicks = 0.0;
		double breakTicks = 0.0;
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

	private static void tryDigDescend(NavGrid grid, PathRules rules, int x, int y, int z,
									  int nx, int ny, int nz, double flatTick,
									  Rejections rej, List<PathStep> out) {
		Cell floor = grid.cell(nx, ny - 1, nz);
		if (!floor.isKnown() || !floor.floorBelowFeet() || floor.isHarmful() || floor.isLava()) return;
		Cell top = grid.cell(nx, y + 1, nz);
		Cell mid = grid.cell(nx, y, nz);
		Cell bot = grid.cell(nx, ny, nz);
		if (!top.isKnown() || !mid.isKnown() || !bot.isKnown()) {
			rej.unloaded++;
			return;
		}
		if (top.isWater() || mid.isWater() || bot.isWater()
			|| top.door() == Cell.DoorKind.IRON_DOOR || mid.door() == Cell.DoorKind.IRON_DOOR || bot.door() == Cell.DoorKind.IRON_DOOR
			|| portalBlocked(mid, rules) || portalBlocked(bot, rules)) return;
		if (top.passable() && mid.passable() && bot.passable()) return; // 交給 STEP_DOWN

		List<PathStep.BlockChange> breaks = new ArrayList<>(3);
		double rawBreakTicks = 0.0;
		double breakTicks = 0.0;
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

	private static void tryPillarUp(NavGrid grid, PathRules rules, int x, int y, int z, boolean dugStart,
									int scaffoldUsed, int availableScaffold,
									Rejections rej, List<PathStep> out) {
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
		if (dugStart) {
			if (!grid.canPlace(x, y, z)) {
				rej.noScaffold++;
				return;
			}
			if (scaffoldUsed + 1 > availableScaffold) {
				rej.missingMaterial++;
				return;
			}
		} else if (!canPlaceScaffold(grid, x, y, z, scaffoldUsed, availableScaffold, rej)) {
			return;
		}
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
		Cell floor = grid.cell(nx, ny - 1, nz);
		if (!floor.isKnown()) {
			rej.unloaded++;
			return;
		}
		if (floor.solidSupport()) return; // 已有地板，不需搭橋
		if (opensOntoLava(grid, rules, nx, ny - 1, nz)) return; // 開路時岩漿上方的路面由 PAVE 鋪成 3 格寬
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
	 * 鋪路面({@link MoveKind#PAVE}，開路專用)：走到 (x+dx, y, z+dz)，它的落腳面是岩漿就放實心方塊，是站上去會受傷、
	 * 挖得掉的方塊(岩漿塊)就先挖掉再放；身體那兩格擋路就照平挖一樣挖開。站上去之後，左右兩側同一層是岩漿的也填實，
	 * 之後走這條路腳下兩側不貼著岩漿。材料不夠連兩側一起放時不鋪。
	 * 價錢只算時間：潛行到邊緣走一格、挖的時間、每放一格 {@link NavCosts#placeTicks}。危險倍數照站上去之後還貼著的危險算：
	 * 腳與頭那兩層周圍還有岩漿或火才乘(腳下那一層的岩漿這一步與下一步會填掉)。
	 */
	private static void tryPave(NavGrid grid, PathRules rules, int x, int y, int z, int dx, int dz,
								int scaffoldUsed, int availableScaffold, Rejections rej, List<PathStep> out) {
		int nx = x + dx, nz = z + dz;
		Cell floor = grid.cell(nx, y - 1, nz);
		if (!floor.isKnown()) {
			rej.unloaded++;
			return;
		}
		boolean lava = floor.isLava();
		boolean hurts = !lava && floor.isHarmful() && floor.hasCollision();
		boolean overLava = !lava && !hurts && opensOntoLava(grid, rules, nx, y - 1, nz);
		// 自家一格寬的墊腳橋：落腳面已經在了，只補兩側
		boolean widen = !lava && !hurts && !overLava && narrowOwnScaffold(grid, rules, nx, y - 1, nz);
		if (!lava && !hurts && !overLava && !widen) return;

		List<PathStep.BlockChange> changes = new ArrayList<>(6);
		double rawBreakTicks = 0.0;
		double breakTicks = 0.0;
		for (int by = y + 1; by >= y; by--) {
			Cell c = grid.cell(nx, by, nz);
			if (!c.isKnown()) {
				rej.unloaded++;
				return;
			}
			if (c.isLava() || c.isWater() || c.isDoorLike() || portalBlocked(c, rules)) return;
			if (c.passable()) continue;
			if (!rules.breaks() || !canBreakSafely(grid, rules, nx, by, nz, rej)) return;
			changes.add(PathStep.BlockChange.breakBlock(nx, by, nz));
			rawBreakTicks += c.breakTicks();
			breakTicks += c.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, by, nz));
		}
		if (hurts) {
			if (!rules.breaks() || !canBreakSafely(grid, rules, nx, y - 1, nz, true, rej)) return;
			changes.add(PathStep.BlockChange.breakBlock(nx, y - 1, nz));
			rawBreakTicks += floor.breakTicks();
			breakTicks += floor.breakTicks() + NavCosts.breakPenalty(rules, grid.breakPenaltyTicks(nx, y - 1, nz));
		}
		int places = 0;
		if (!widen) {
			if (!grid.canPlace(nx, y - 1, nz)) {
				rej.noScaffold++;
				return;
			}
			changes.add(PathStep.BlockChange.placeBlock(nx, y - 1, nz, x, y - 1, z));
			places++;
		}
		for (int side = -1; side <= 1; side += 2) {
			int sx = nx + side * dz, sz = nz + side * dx;
			Cell beside = grid.cell(sx, y - 1, sz);
			if (!beside.isKnown() || !(beside.isLava() || opensOntoLava(grid, rules, sx, y - 1, sz)) || !grid.canPlace(sx, y - 1, sz)) continue;
			changes.add(PathStep.BlockChange.placeBlock(sx, y - 1, sz, nx, y - 1, nz));
			places++;
		}
		if (places == 0) return;
		if (scaffoldUsed + places > availableScaffold) {
			rej.missingMaterial++;
			return;
		}
		if (!breathClear(grid, x, y, z, nx, y, nz, rej)) return;

		double cost = NavCosts.SNEAK_ONE_BLOCK_TICKS + breakTicks + places * NavCosts.placeTicks(rules);
		cost = burnsAround(grid, nx, y, nz) ? applyCostModifiers(grid, nx, y, nz, cost)
			: cost + Math.max(0.0, grid.transientPenalty(nx, y, nz));
		out.add(new PathStep(MoveKind.PAVE, x, y, z, nx, y, nz, changes, places, cost,
			digTimeoutTicks(MoveKind.PAVE, rawBreakTicks), true, false));
	}

	/**
	 * 開路時 (x, y, z) 是自家的尋路墊腳(實心)，而且東南西北至少一邊同一層是岩漿、或是底下會掉進岩漿的空格：
	 * 一格寬的墊腳橋。開路經過時用 {@code PAVE} 補成 3 格寬(落腳面留著，改記成正式方塊)，不平走過去。
	 */
	static boolean narrowOwnScaffold(NavGrid grid, PathRules rules, int x, int y, int z) {
		if (!rules.builds() || !grid.ownScaffold(x, y, z) || !grid.cell(x, y, z).solidSupport()) return false;
		for (int[] d : CARDINALS) {
			int sx = x + d[0], sz = z + d[1];
			if (grid.cell(sx, y, sz).isLava() || opensOntoLava(grid, rules, sx, y, sz)) return true;
		}
		return false;
	}

	/**
	 * 開路時 (x, y, z) 這一格是空的(不是水)，往下穿過空的格子先碰到岩漿：路面放在這裡或走在它旁邊，一腳踩空就落進岩漿，
	 * 多高都一樣(遊戲測試：地獄岩漿海上 15 格高的一格寬橋)。這種格子和岩漿面一樣用 {@code PAVE} 鋪成 3 格寬，
	 * 不用一格寬的搭橋或補缺口。往下看到還沒載入的格子、或看完 {@link #LAVA_BELOW_SCAN} 格都是空的(虛空)就當不是。
	 */
	static boolean opensOntoLava(NavGrid grid, PathRules rules, int x, int y, int z) {
		if (!rules.builds()) return false;
		Cell c = grid.cell(x, y, z);
		if (!c.isKnown() || !c.passable() || c.isWater() || c.isLava()) return false;
		for (int d = 1; d <= LAVA_BELOW_SCAN; d++) {
			Cell below = grid.cell(x, y - d, z);
			if (!below.isKnown()) return false;
			if (below.isLava()) return true;
			if (!below.passable() || below.isWater()) return false;
		}
		return false;
	}

	/** {@link #opensOntoLava} 往下最多看幾格(原版 26.3 主世界的高度範圍 -64 到 320，共 384 格；再往下就是虛空)。 */
	private static final int LAVA_BELOW_SCAN = 384;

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
