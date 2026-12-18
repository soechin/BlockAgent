package blockagent.game.nav;

import blockagent.core.body.Channel;
import blockagent.core.nav.MoveKind;
import blockagent.core.nav.NavCosts;
import blockagent.core.nav.PathStep;
import blockagent.core.result.Outcome;
import blockagent.game.Inv;
import blockagent.game.act.Body;
import blockagent.game.act.BreakBlock;
import blockagent.game.act.Moves;
import blockagent.game.act.PlaceBlock;
import blockagent.game.scan.Reach;
import blockagent.game.world.OwnershipTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 尋路放方塊動作的執行器驅動：墊高({@link MoveKind#PILLAR_UP})、墊一格上高地({@link MoveKind#STEP_PILLAR_TO_LEDGE})、
 * 搭橋({@link MoveKind#BRIDGE})、補一格缺口再過({@link MoveKind#FILL_GAP_AND_CROSS})、鋪路面({@link MoveKind#PAVE})。
 * <p>
 * 全部透過 {@link PlaceBlock}(與 {@link BreakBlock})在 {@link Moves#asNavAim} 範圍內以明確座標出手、不讀準星；
 * 放置一律等待 {@link PlaceBlock} 收到伺服器確認並重查實心支撐才踏上或結束，被伺服器拒絕或逾時無回送絕不踏出。
 * 水平對齊與高度容差為依離線執行器測試調出的值，沒有逐一量過實機邊界(未驗證)；有原版或幾何依據的另外註明。
 */
final class PlaceDrivers {
	/** 墊高起跳前對齊起點格心的水平容差(格；須確保玩家碰撞箱落在支撐格正上方)。 */
	private static final double PILLAR_CENTER_TOL = 0.22;
	/** 墊高跳起後允許放置腳下方塊的高度餘裕(格；原版起跳第 3–8 tick 高於 +1.001，碰撞箱不重疊放置格)。 */
	private static final double PILLAR_CLEAR_EPS = 0.005;
	/** 搭橋蹲下探向支撐側邊的偏移量(格；蹲下防墜落並露出支撐側面)。 */
	private static final double BRIDGE_EDGE_OFFSET = 0.34;
	/** 搭橋準備放方塊時離邊緣目標點的水平容差(格)。 */
	private static final double BRIDGE_EDGE_TOL = 0.26;
	/** 搭橋站上新方塊後的收斂水平容差(格；須小於 {@code BlueprintPlanner.REACH_MARGIN = 0.25} 並確保穩站格心)。 */
	private static final double BRIDGE_ARRIVAL = 0.15;
	/** 墊高完成後判定穩站於目標高度的 Y 容差(格)。 */
	private static final double PILLAR_LAND_Y_SLACK = 0.08;

	private PlaceDrivers() {
	}

	static Map<MoveKind, StepDriver> drivers() {
		Map<MoveKind, StepDriver> map = new EnumMap<>(MoveKind.class);
		map.put(MoveKind.PILLAR_UP, new PillarDriver(false));
		map.put(MoveKind.STEP_PILLAR_TO_LEDGE, new PillarDriver(true));
		map.put(MoveKind.BRIDGE, new BridgeDriver());
		map.put(MoveKind.FILL_GAP_AND_CROSS, new BridgeDriver());
		map.put(MoveKind.PAVE, new PaveDriver());
		return map;
	}

	/** 尋路可拿來墊腳與搭橋的方塊(與 {@link Nav#SCAFFOLD_ITEMS} 共用同一份表)。 */
	static boolean isScaffold(ItemStack stack) {
		return !stack.isEmpty() && Nav.SCAFFOLD_ITEMS.contains(stack.getItem());
	}

	/** 這一次要拿哪一種方塊來放：照 {@link Nav#SCAFFOLD_ITEMS} 的先後，主背包裡有的第一種。 */
	static Predicate<ItemStack> scaffoldToUse(Player player) {
		for (Item item : Nav.SCAFFOLD_ITEMS) {
			if (Inv.count(player, item) > 0) return s -> s.is(item);
		}
		return PlaceDrivers::isScaffold;
	}

	/** 開路({@code PathRules.builds})放的是路面，記成正式放置；其餘是順手墊腳，之後尋路可以再拆。藍圖預計要蓋的格子一律不記成墊腳。 */
	private static PlaceBlock newScaffoldPlace(StepDriver.Context ctx, BlockPos spot, BlockPos support, Direction face) {
		PlaceBlock pb = new PlaceBlock(ctx.guard(), ctx.tracker(), ctx.hands(), spot, scaffoldToUse(ctx.mc().player))
			.against(support, face)
			.unlessAlready(st -> NavWindow.liveCell(ctx.mc().level, spot).solidSupport());
		return ctx.isPlannedCell(spot) || ctx.policy().rules().builds() ? pb : pb.asPathScaffold();
	}

	private static PathStep.BlockChange firstChange(PathStep step, PathStep.BlockChange.ChangeKind kind) {
		for (PathStep.BlockChange ch : step.changes()) {
			if (ch.kind() == kind) return ch;
		}
		return null;
	}

	private static Direction placementFace(PathStep.BlockChange ch) {
		if (ch.supportFaceY() > 0) return Direction.UP;
		if (ch.supportFaceY() < 0) return Direction.DOWN;
		if (ch.supportFaceHoriz() == null) return Direction.UP;
		return switch (ch.supportFaceHoriz()) {
			case NORTH -> Direction.NORTH;
			case SOUTH -> Direction.SOUTH;
			case EAST -> Direction.EAST;
			case WEST -> Direction.WEST;
		};
	}

	private static boolean confirmedSolidSupport(Level level, OwnershipTracker tracker, BlockPos pos) {
		if (!NavWindow.liveCell(level, pos).solidSupport()) return false;
		return tracker.pendingPlacement(pos) == null && !tracker.placementUnanswered(pos);
	}

	static boolean confirmedPassable(Level level, OwnershipTracker tracker, BlockPos pos) {
		return NavWindow.liveCell(level, pos).passable() && !tracker.breakUnanswered(pos);
	}

	// ---- 1. PILLAR_UP 與 STEP_PILLAR_TO_LEDGE ----

	private static final class PillarDriver implements StepDriver {
		private final boolean stepToLedge;
		private final BlockBreaker breaker = new BlockBreaker("pillar");
		private PlaceBlock placing;
		private boolean placedConfirmed;

		PillarDriver(boolean stepToLedge) {
			this.stepToLedge = stepToLedge;
		}

		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			if (placedConfirmed) return WalkDrivers.moveChannels(ctx);
			return Channel.ALL;
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			if (breaker.confirming() || placing != null) return false;
			LocalPlayer p = ctx.mc().player;
			return p == null || p.onGround();
		}

		@Override
		public void begin(Context ctx, PathStep step) {
			clearState();
		}

		@Override
		public void reset(Minecraft mc) {
			clearState();
		}

		private void clearState() {
			breaker.reset();
			if (placing != null) placing.reset();
			placing = null;
			placedConfirmed = false;
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			Minecraft mc = ctx.mc();
			LocalPlayer p = mc.player;
			Level level = mc.level;
			if (p == null || level == null) return StepOutcome.RUNNING;

			// 1) PILLAR_UP 若需先挖掉頭頂方塊 (x, y+2, z)，比照 DigDrivers 挖完並等伺服器確認清空
			PathStep.BlockChange digChange = firstChange(step, PathStep.BlockChange.ChangeKind.BREAK);
			if (digChange != null) {
				StepOutcome digging = breaker.tick(ctx, new BlockPos(digChange.x(), digChange.y(), digChange.z()));
				if (digging != null) return digging;
			}

			PathStep.BlockChange placeChange = firstChange(step, PathStep.BlockChange.ChangeKind.PLACE);
			if (placeChange == null) return StepOutcome.replan("pillar_no_place_target");
			BlockPos spot = new BlockPos(placeChange.x(), placeChange.y(), placeChange.z());
			BlockPos support = new BlockPos(placeChange.supportX(), placeChange.supportY(), placeChange.supportZ());

			// 2) 若尚未確認放妥，先推進已送出的 PlaceBlock 或起跳送出新放置
			if (!placedConfirmed) {
				if (placing != null) return pollPlace(ctx, spot);
				if (confirmedSolidSupport(level, ctx.tracker(), spot)) {
					placedConfirmed = true;
				} else {
					return jumpAndPlace(ctx, step, spot, support);
				}
			}

			// 3) 放置已由伺服器確認：PILLAR_UP 穩站於 (x, y+1, z)；STEP_PILLAR_TO_LEDGE 跨上相鄰高地 (toX, toY, toZ)
			if (!stepToLedge) {
				double cx = step.toX() + 0.5;
				double cz = step.toZ() + 0.5;
				double hDist = Math.hypot(cx - p.getX(), cz - p.getZ());
				if (p.onGround() && p.getY() >= step.toY() - PILLAR_LAND_Y_SLACK && hDist <= PILLAR_CENTER_TOL) {
					return StepOutcome.DONE;
				}
				if (hDist > PILLAR_CENTER_TOL) {
					WalkDrivers.steerHorizontal(ctx, cx, cz, false);
				} else {
					ctx.body().standStill();
				}
				return StepOutcome.running("pillar_land");
			}

			// STEP_PILLAR_TO_LEDGE：先等落到剛墊上的 y+1，再跨上 y+2 平台
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double destY = WalkDrivers.expectedDestY(ctx, step);
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());
			if (hDist <= WalkDrivers.TIGHT_ARRIVAL + WalkDrivers.STEP_UP_ARRIVAL_SLACK
				&& p.getY() >= destY - WalkDrivers.STEP_UP_Y_SLACK && p.onGround()) {
				return StepOutcome.DONE;
			}
			// 剛放完腳下方塊、人還沒落回墊塊頂面之前，先收在柱心避免飛歪
			if (!p.onGround() && p.getY() < spot.getY() + 1.0 - PILLAR_LAND_Y_SLACK) {
				WalkDrivers.steerHorizontal(ctx, step.fromX() + 0.5, step.fromZ() + 0.5, false);
				return StepOutcome.running("pillar_settle");
			}
			WalkDrivers.steerHorizontal(ctx, tx, tz, false);
			double rise = destY - p.getY();
			if (rise > NavCosts.MAX_AUTO_STEP_HEIGHT + WalkDrivers.AUTO_STEP_EPS
				&& p.onGround() && hDist <= WalkDrivers.STEP_UP_JUMP_DIST) {
				ctx.body().press(Body.Key.JUMP);
			}
			return StepOutcome.running("pillar_step_ledge");
		}

		private StepOutcome jumpAndPlace(Context ctx, PathStep step, BlockPos spot, BlockPos support) {
			Minecraft mc = ctx.mc();
			LocalPlayer p = mc.player;
			double cx = step.fromX() + 0.5;
			double cz = step.fromZ() + 0.5;
			double hDist = Math.hypot(cx - p.getX(), cz - p.getZ());

			// 若先前送出的放置還在等確認，直接接回來等
			if (ctx.tracker().pendingPlacement(spot) != null) {
				placing = newScaffoldPlace(ctx, spot, support, Direction.UP);
				return pollPlace(ctx, spot);
			}

			// 地面對齊格心再起跳，同時把墊腳方塊備到主手
			if (p.onGround()) {
				if (hDist > PILLAR_CENTER_TOL) {
					WalkDrivers.steerHorizontal(ctx, cx, cz, false);
					return StepOutcome.running("pillar_center");
				}
				if (!ctx.hands().hold(mc, scaffoldToUse(p))) {
					return StepOutcome.replan("missing_scaffold");
				}
				ctx.body().standStill();
				ctx.body().press(Body.Key.JUMP);
				return StepOutcome.running("pillar_jump");
			}

			// 空中：保持接近格心；腳底高於放置格頂面即刻送出放置
			if (hDist > PILLAR_CENTER_TOL) {
				WalkDrivers.steerHorizontal(ctx, cx, cz, false);
			} else {
				ctx.body().standStill();
			}
			if (p.getY() >= spot.getY() + 1.0 + PILLAR_CLEAR_EPS) {
				BlockState sample = mc.player.getMainHandItem().getItem() instanceof net.minecraft.world.item.BlockItem bi
					? bi.getBlock().defaultBlockState() : net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState();
				if (PlaceBlock.entityBlocksPlacement(mc, spot, sample)) {
					return StepOutcome.entityBlocked("entity_blocking_pillar");
				}
				placing = newScaffoldPlace(ctx, spot, support, Direction.UP);
				return pollPlace(ctx, spot);
			}
			return StepOutcome.running("pillar_rising");
		}

		private StepOutcome pollPlace(Context ctx, BlockPos spot) {
			Minecraft mc = ctx.mc();
			ctx.body().standStill();
			Outcome out = Moves.asNavAim(ctx.goalHolder(), ctx.goalVersion(), () -> placing.tick(mc), null);
			if (out == null) {
				placing.reset();
				placing = null;
				return StepOutcome.replan("stale_nav_aim");
			}
			if (out.pending()) return StepOutcome.running("pillar_place_confirm");
			placing = null;
			if (out.ok()) {
				if (!NavWindow.liveCell(mc.level, spot).solidSupport()) {
					return StepOutcome.failed("place_support_missing");
				}
				placedConfirmed = true;
				return StepOutcome.running("pillar_placed");
			}
			if (out.kind() == Outcome.Kind.UNMET) {
				return StepOutcome.replan("missing_scaffold");
			}
			return StepOutcome.failed("place_" + out.kind().name().toLowerCase(Locale.ROOT) + ":" + out.reason());
		}
	}

	// ---- 2. BRIDGE 與 FILL_GAP_AND_CROSS ----

	private static final class BridgeDriver implements StepDriver {
		private PlaceBlock placing;
		private boolean placedConfirmed;

		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			if (placedConfirmed) return WalkDrivers.moveChannels(ctx);
			return Channel.ALL;
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			if (placing != null) return false;
			LocalPlayer p = ctx.mc().player;
			return p == null || p.onGround();
		}

		@Override
		public void begin(Context ctx, PathStep step) {
			clearState();
		}

		@Override
		public void reset(Minecraft mc) {
			clearState();
		}

		private void clearState() {
			if (placing != null) placing.reset();
			placing = null;
			placedConfirmed = false;
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			Minecraft mc = ctx.mc();
			LocalPlayer p = mc.player;
			Level level = mc.level;
			if (p == null || level == null) return StepOutcome.RUNNING;

			PathStep.BlockChange placeChange = firstChange(step, PathStep.BlockChange.ChangeKind.PLACE);
			if (placeChange == null) return StepOutcome.replan("bridge_no_place_target");
			BlockPos spot = new BlockPos(placeChange.x(), placeChange.y(), placeChange.z());
			BlockPos support = new BlockPos(placeChange.supportX(), placeChange.supportY(), placeChange.supportZ());
			Direction face = placementFace(placeChange);

			// 1) 等待伺服器確認期間保持蹲下站定，絕不踏上未確認的橋格
			if (!placedConfirmed) {
				if (placing != null) return pollPlace(ctx, spot);
				if (confirmedSolidSupport(level, ctx.tracker(), spot)) {
					placedConfirmed = true;
				} else {
					return sneakAndPlace(ctx, step, spot, support, face);
				}
			}

			// 2) 伺服器已確認橋格到位：走到目標格
			double tx = step.toX() + 0.5;
			double tz = step.toZ() + 0.5;
			double destY = WalkDrivers.expectedDestY(ctx, step);
			double hDist = Math.hypot(tx - p.getX(), tz - p.getZ());
			if (hDist <= BRIDGE_ARRIVAL && Math.abs(p.getY() - destY) <= WalkDrivers.ARRIVAL_Y_TOL
				&& p.onGround() && !p.isCrouching()) {
				return StepOutcome.DONE;
			}
			// 走過去之前再次確保橋格仍在(避免剛確認完立刻被外力挖走)
			if (!NavWindow.liveCell(level, spot).solidSupport()) {
				ctx.body().press(Body.Key.SNEAK);
				ctx.body().standStill();
				return StepOutcome.replan("bridge_block_vanished");
			}
			if (hDist <= BRIDGE_ARRIVAL) {
				ctx.body().standStill();
			} else {
				WalkDrivers.steerHorizontal(ctx, tx, tz, false);
			}
			return StepOutcome.running("bridge_cross");
		}

		private StepOutcome sneakAndPlace(Context ctx, PathStep step, BlockPos spot, BlockPos support, Direction face) {
			Minecraft mc = ctx.mc();
			LocalPlayer p = mc.player;
			ctx.body().press(Body.Key.SNEAK);

			if (ctx.tracker().pendingPlacement(spot) != null) {
				placing = newScaffoldPlace(ctx, spot, support, face);
				return pollPlace(ctx, spot);
			}

			if (!p.onGround()) {
				ctx.body().standStill();
				return StepOutcome.running("bridge_wait_ground");
			}

			int dx = Integer.compare(spot.getX(), support.getX());
			int dz = Integer.compare(spot.getZ(), support.getZ());
			double edgeX = step.fromX() + 0.5 + dx * BRIDGE_EDGE_OFFSET;
			double edgeZ = step.fromZ() + 0.5 + dz * BRIDGE_EDGE_OFFSET;
			double dist = Math.hypot(edgeX - p.getX(), edgeZ - p.getZ());
			if (dist > BRIDGE_EDGE_TOL) {
				WalkDrivers.steerHorizontal(ctx, edgeX, edgeZ, false);
				ctx.body().press(Body.Key.SNEAK);
				return StepOutcome.running("bridge_edge");
			}

			if (!ctx.hands().hold(mc, scaffoldToUse(p))) {
				ctx.body().standStill();
				return StepOutcome.replan("missing_scaffold");
			}
			if (!Reach.canReach(p, support)) {
				ctx.body().standStill();
				return StepOutcome.replan("bridge_support_out_of_reach");
			}
			BlockState sample = p.getMainHandItem().getItem() instanceof net.minecraft.world.item.BlockItem bi
				? bi.getBlock().defaultBlockState() : net.minecraft.world.level.block.Blocks.DIRT.defaultBlockState();
			if (PlaceBlock.entityBlocksPlacement(mc, spot, sample)) {
				ctx.body().standStill();
				return StepOutcome.entityBlocked("entity_blocking_bridge");
			}

			placing = newScaffoldPlace(ctx, spot, support, face);
			return pollPlace(ctx, spot);
		}

		private StepOutcome pollPlace(Context ctx, BlockPos spot) {
			Minecraft mc = ctx.mc();
			ctx.body().press(Body.Key.SNEAK);
			ctx.body().standStill();
			Outcome out = Moves.asNavAim(ctx.goalHolder(), ctx.goalVersion(), () -> placing.tick(mc), null);
			if (out == null) {
				placing.reset();
				placing = null;
				return StepOutcome.replan("stale_nav_aim");
			}
			if (out.pending()) return StepOutcome.running("bridge_place_confirm");
			placing = null;
			if (out.ok()) {
				if (!NavWindow.liveCell(mc.level, spot).solidSupport()) {
					return StepOutcome.failed("place_support_missing");
				}
				placedConfirmed = true;
				return StepOutcome.running("bridge_placed");
			}
			if (out.kind() == Outcome.Kind.UNMET) {
				return StepOutcome.replan("missing_scaffold");
			}
			return StepOutcome.failed("place_" + out.kind().name().toLowerCase(Locale.ROOT) + ":" + out.reason());
		}
	}

	// ---- 3. PAVE ----

	/**
	 * 鋪路面：站在起點挖掉這一步要挖的格子(擋路的身體兩格、站上去會受傷的落腳面)，再照搭橋那樣蹲到邊緣放落腳面、
	 * 等伺服器確認後走上去；站穩之後才補兩側的岩漿，人不離開中線，貼著腳下那一格的側面放。
	 */
	private static final class PaveDriver implements StepDriver {
		private final BlockBreaker breaker = new BlockBreaker("pave");
		private final BridgeDriver floor = new BridgeDriver();
		private boolean onFloor;
		private PlaceBlock placing;

		@Override
		public Set<Channel> requiredChannels(Context ctx, PathStep step) {
			if (onFloor && firstOpenSide(ctx, step) == null) return WalkDrivers.moveChannels(ctx);
			return onFloor ? Channel.ALL : floor.requiredChannels(ctx, floorStep(step));
		}

		@Override
		public boolean canReroute(Context ctx, PathStep step) {
			if (breaker.confirming() || placing != null) return false;
			// 落腳面放好之後到兩側補完之前不換路：換了路，這一格就只剩 1 格寬
			if (!onFloor) return !floorPlaced(ctx, step) && floor.canReroute(ctx, floorStep(step));
			LocalPlayer p = ctx.mc().player;
			return firstOpenSide(ctx, step) == null && (p == null || p.onGround());
		}

		@Override
		public void begin(Context ctx, PathStep step) {
			clearState(ctx.mc());
		}

		@Override
		public void reset(Minecraft mc) {
			clearState(mc);
		}

		private void clearState(Minecraft mc) {
			breaker.reset();
			floor.reset(mc);
			onFloor = false;
			if (placing != null) placing.reset();
			placing = null;
		}

		@Override
		public StepOutcome tick(Context ctx, PathStep step) {
			Minecraft mc = ctx.mc();
			if (mc.player == null || mc.level == null) return StepOutcome.RUNNING;
			if (!onFloor) {
				for (PathStep.BlockChange ch : step.changes()) {
					if (ch.kind() != PathStep.BlockChange.ChangeKind.BREAK) continue;
					// 腳下那一格(岩漿塊)挖掉後馬上放回填料
					StepOutcome digging = breaker.tick(ctx, new BlockPos(ch.x(), ch.y(), ch.z()), ch.y() == step.toY() - 1);
					if (digging != null) return digging;
				}
				StepOutcome crossing = floor.tick(ctx, floorStep(step));
				if (crossing.kind() != OutcomeKind.DONE) return crossing;
				onFloor = true;
			}
			if (placing != null) return pollSide(ctx);
			PathStep.BlockChange side = firstOpenSide(ctx, step);
			if (side == null) return StepOutcome.DONE;
			ctx.body().press(Body.Key.SNEAK);
			ctx.body().standStill();
			if (!ctx.hands().hold(mc, scaffoldToUse(mc.player))) return StepOutcome.replan("missing_scaffold");
			BlockPos spot = new BlockPos(side.x(), side.y(), side.z());
			BlockPos support = new BlockPos(side.supportX(), side.supportY(), side.supportZ());
			if (!Reach.canReach(mc.player, support)) return StepOutcome.replan("pave_side_out_of_reach");
			placing = newScaffoldPlace(ctx, spot, support, placementFace(side));
			return pollSide(ctx);
		}

		/** 這一步的落腳面(終點正下方那一格)已經是實心方塊。 */
		private static boolean floorPlaced(Context ctx, PathStep step) {
			return confirmedSolidSupport(ctx.mc().level, ctx.tracker(), new BlockPos(step.toX(), step.toY() - 1, step.toZ()));
		}

		/**
		 * 交給搭橋驅動走上落腳面的那一步：只帶落腳面的放置。補自家墊腳橋兩側的步驟沒有這個放置(落腳面已經在了)，
		 * 這裡照樣帶上，搭橋驅動看到它已經是實心就直接走過去。
		 */
		private static PathStep floorStep(PathStep step) {
			PathStep.BlockChange put = PathStep.BlockChange.placeBlock(step.toX(), step.toY() - 1, step.toZ(), step.fromX(), step.fromY() - 1, step.fromZ());
			return new PathStep(MoveKind.BRIDGE, step.fromX(), step.fromY(), step.fromZ(), step.toX(), step.toY(), step.toZ(), List.of(put), 1,
				step.costTicks(), step.timeoutTicks(), true, false);
		}

		/** 這一步要補的兩側裡，第一格還沒有實心方塊的；都補好了回 null。終點正下方的落腳面不算。 */
		private static PathStep.BlockChange firstOpenSide(Context ctx, PathStep step) {
			for (PathStep.BlockChange ch : step.changes()) {
				if (ch.kind() != PathStep.BlockChange.ChangeKind.PLACE) continue;
				if (ch.x() == step.toX() && ch.y() == step.toY() - 1 && ch.z() == step.toZ()) continue;
				if (!confirmedSolidSupport(ctx.mc().level, ctx.tracker(), new BlockPos(ch.x(), ch.y(), ch.z()))) return ch;
			}
			return null;
		}

		private StepOutcome pollSide(Context ctx) {
			Minecraft mc = ctx.mc();
			ctx.body().press(Body.Key.SNEAK);
			ctx.body().standStill();
			Outcome out = Moves.asNavAim(ctx.goalHolder(), ctx.goalVersion(), () -> placing.tick(mc), null);
			if (out == null) {
				placing.reset();
				placing = null;
				return StepOutcome.replan("stale_nav_aim");
			}
			if (out.pending()) return StepOutcome.running("pave_side_confirm");
			placing = null;
			if (out.ok()) return StepOutcome.running("pave_side_placed");
			if (out.kind() == Outcome.Kind.UNMET) return StepOutcome.replan("missing_scaffold");
			return StepOutcome.failed("place_" + out.kind().name().toLowerCase(Locale.ROOT) + ":" + out.reason());
		}
	}
}
