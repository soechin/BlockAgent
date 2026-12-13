package blockagent.game.tasks.gather;

import blockagent.game.step.Kit;
import blockagent.core.StuckPolicy;
import blockagent.game.world.TaskPolicy;
import blockagent.core.items.ItemMatcher;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.Outcome;
import blockagent.core.world.TunnelPlanner;
import blockagent.core.world.TunnelPlanner.Dir;
import blockagent.core.world.TunnelPlanner.Mode;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.act.Body;
import blockagent.game.act.BreakBlock;
import blockagent.game.act.Moves;
import blockagent.game.act.PlaceBlock;
import blockagent.game.scan.Sense;
import blockagent.game.scan.TaggedBlocks;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.tasks.Task;
import blockagent.game.world.Creative;
import blockagent.game.world.RuleGuard;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 系統性地下挖礦任務：
 * 以逐格步進方式開 {@code stairs_down}(1×3 階梯下挖)、{@code stairs_up}(1×3 階梯上挖)或 {@code flat}(1×2 水平礦道)，
 * 每步動鎬前檢查岩漿、水流、深坑、受保護方塊與 {@code stop_on} 礦脈，依 {@code torch_every} 自動插火把，
 * 並一律記錄沿途露出的礦脈清單。
 *
 * <p>每一步依序是：離開隧道位置就先走回來 → 該插火把就插 → 檢查下一步要挖的格子與四周 → 把擋路的格子挖掉(落沙回填就再挖)
 * → 走進去。被反射打斷後從「走回來」重新開始，照當下的世界再檢查一次。
 */
public final class DigTunnelTask extends Task {
	/** 沿路插的火把；工具回報帶了幾支時讀同一個。 */
	public static final Item TORCH = Items.TORCH;
	/**
	 * 直接往前走進挖好的下一格最多 2 秒，走不進去改交給導航。量測(4 個挖隧道情境各 20 次，含上下階梯，10 倍速)：
	 * 399 步中位數 5 tick、最久 9 tick，沒有一次到期；期限約是最久的 4 倍。
	 */
	private static final int DIRECT_ENTER_TICKS = 40;
	/**
	 * 導航最多走 6 秒，到不了就停下，改回直接往前頂。照走路每 tick 約 0.22 格({@code Survival.WALK_SPEED})夠走 26 格，
	 * 下一格就在面前，這是留給繞路、挖開擋路的方塊與算路的。離線量測({@code DigTunnelTaskFlowTest}，替身沒有 Baritone 算路的時間)：
	 * 規劃後掉進頭部那格的礫石，導航挖開(18 tick)再走進去共 22 tick。遊戲裡(dig_tunnel_gravel_after_planning，礫石規劃後落進腳下那格，
	 * 真的 Baritone 算路、鑽石鎬挖開再走進去)原速 5 次 25–29 tick、10 倍速 10 次 24–29 tick，沒有一次到期；期限約是最久的 4 倍，
	 * 和 {@link #DIRECT_ENTER_TICKS} 一樣，留給要繞路或挖較硬方塊的情形，不調。
	 */
	private static final int NAV_ENTER_TICKS = 120;
	/**
	 * 導航停下、再頂一次之後人還在半空中就最多再等 1 秒落地，超過就交還控制。原版物理(跳躍初速 0.42、每 tick 先移動再減重力 0.08 乘阻力 0.98)：
	 * 原地跳一下 12 tick 落地，從靜止掉 1、2 格要 6、8 tick(礦道的落差最多 {@code TunnelPlanner.MAX_SAFE_DROP} 格)，留到 20。
	 * 離線案例(替身照原版公式算跳躍與碰撞)量到：往前頂的最後一 tick 起跳，2 格高的礦道頭撞到頂，用了 2 tick；頭上有空間的完整一跳用了 11 tick；
	 * 人站在地上時用 0 tick。最久的實測約是期限的一半，照物理掉 2 格的 8 tick 也在期限內，不調。
	 */
	private static final int LANDING_TICKS = 20;
	/** 這一步的格子清空後，上面還有落沙在掉就最多等 1 秒讓它落定(落沙每 tick 加速 0.04 格，1 秒掉 7 格以上)。 */
	private static final int FALL_SETTLE_TICKS = 20;
	/** 同一步被落沙、礫石回填最多再挖 32 次。設計取捨：容得下一整柱 32 格高的礫石；更高的柱子會被當成有東西一直補進來而停下。 */
	private static final int MAX_REFILLS = 32;
	/** 決定停下時用來中斷這一輪的結果；{@link #flow} 看到 {@link #stopNote} 有值就不當成失敗。 */
	private static final Outcome STOP = Outcome.changed(ErrorCode.INTERRUPTED, "stopped");

	private final Mode mode;
	private final Dir dir;
	private final int targetSteps;
	private final int torchEvery;
	private final Set<Block> stopOnBlocks;
	private final ItemMatcher toolMatcher;

	private BlockPos startPos;
	/** 隧道挖到哪裡：人該站的那一格。 */
	private BlockPos anchor;
	private BlockPos nextStand;
	/** 這一步要挖開的格子。 */
	private List<BlockPos> sliceCells = List.of();
	/** 這一步已經挖了幾格(含回填後重挖的)。 */
	private int digs;
	/** 這一步直接往前走不進去，已經改交給導航。 */
	private boolean viaNav;
	private int dugSteps;
	private int untorchedSteps;
	private int torchesPlaced;
	/** 已經送出、還在等伺服器回報的火把位置；被打斷後回來那一格有火把就算插好了。 */
	private BlockPos torchSentAt;
	/** 停下時要回報的結果(挖完、遇到危險、礦脈或落差)；有值就不再挖。 */
	private String stopNote;
	private final Set<BlockPos> missedTorches = new LinkedHashSet<>();

	/** 沿途露出礦脈紀錄：key=礦種短名，value=已記錄的礦脈座標集合(去重並保留順序)。 */
	private final Map<String, Set<BlockPos>> seenOres = new LinkedHashMap<>();

	public DigTunnelTask(Kit kit, Mode mode, Dir dir, int targetSteps, int torchEvery,
						 Set<Block> stopOnBlocks, ItemMatcher toolMatcher) {
		super(kit, "dig_tunnel");
		this.mode = mode;
		this.dir = dir;
		this.targetSteps = targetSteps;
		this.torchEvery = torchEvery;
		this.stopOnBlocks = stopOnBlocks == null ? Set.of() : Set.copyOf(stopOnBlocks);
		this.toolMatcher = toolMatcher == null ? ItemMatcher.ANY : toolMatcher;
		this.timeoutTicks = Math.max(20 * 120L, targetSteps * 20L * 15L);
	}

	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().stuck(StuckPolicy.Category.WORK).breaksAnything();
	}

	@Override
	public String describe() {
		return switch (mode) {
			case STAIRS_DOWN -> "階梯下挖";
			case STAIRS_UP -> "階梯上挖";
			case FLAT -> "水平挖礦道";
		};
	}

	@Override
	public Progress hudProgress() {
		return new Progress(dugSteps, targetSteps);
	}

	@Override
	public String progress() {
		Kv kv = Kv.of()
			.put("mode", mode.wireName())
			.put("dug", dugSteps + "/" + targetSteps)
			.put("torches_placed", torchesPlaced);
		if (anchor != null) kv.put("pos", Fmt.pos(anchor));
		if (!missedTorches.isEmpty()) kv.put("torch_missing", missedTorches.stream().map(Fmt::pos).collect(Collectors.joining(";")));
		if (torchSentAt != null) kv.put("torch_unconfirmed", Fmt.pos(torchSentAt));
		String ores = formatSeenOres();
		if (!ores.isEmpty()) kv.put("ores", ores);
		return kv.toString();
	}

	private static BlockPos standPos(net.minecraft.world.entity.player.Player p) {
		return new BlockPos(p.getBlockX(), TunnelPlanner.standY(p.getY()), p.getBlockZ());
	}

	@Override
	protected void start(Minecraft mc) {
		startPos = standPos(mc.player);
		anchor = startPos;
	}

	@Override
	protected Step flow(Minecraft mc) {
		return Steps.loop(() -> {
			if (stopNote != null) return null;
			Step round = Steps.seq(Steps.defer(this::backToAnchor), Steps.defer(this::torchIfDue), Steps.defer(this::digOneStep));
			return Steps.mapFailure(round, o -> stopNote != null ? Outcome.OK : o);
		});
	}

	@Override
	protected String result(Minecraft mc) {
		return stopNote;
	}

	/** 該停了(挖完、遇到危險或礦脈)：不是失敗，記下要回報的結果並中斷這一輪。 */
	private Outcome stop(String why, String extraRaw) {
		Kv kv = Kv.of().put("stopped", why);
		if (extraRaw != null) kv.raw(extraRaw);
		if (torchEvery == 0 && dugSteps > 0) kv.put("unlit", Fmt.pos(startPos) + ".." + Fmt.pos(anchor));
		stopNote = kv.toString();
		return STOP;
	}

	/** 被反射帶離隧道位置(超過 1 格)就先走回來；走不回原位但已經在旁邊一格，就從那裡接著挖。 */
	private Step backToAnchor() {
		Minecraft mc = Minecraft.getInstance();
		if (standPos(mc.player).distManhattan(anchor) <= 1) return null;
		return WalkTo.onto(this, anchor, m -> standPos(m.player).equals(anchor), m -> {
			BlockPos cur = standPos(m.player);
			if (cur.distManhattan(anchor) > 1) {
				return Outcome.unmet(ErrorCode.PATH_BLOCKED, "could not return to tunnel position " + Fmt.pos(anchor) + "; " + progress());
			}
			anchor = cur;
			return Outcome.OK;
		});
	}

	/** 走滿間距而且腳下夠暗就在站的那一格插火把；插不了(地面不平、被規矩擋下、伺服器沒收)記下位置繼續挖，沒火把了才失敗。 */
	private Step torchIfDue() {
		Minecraft mc = Minecraft.getInstance();
		BlockState cur = mc.level.getBlockState(anchor);
		boolean torchHere = cur.is(Blocks.TORCH) || cur.is(Blocks.WALL_TORCH);
		boolean sentHere = anchor.equals(torchSentAt);
		torchSentAt = null;
		if (sentHere && torchHere) {
			torchPlaced();
			return null;
		}
		if (!TunnelPlanner.shouldPlaceTorch(torchEvery, untorchedSteps, mc.level.getBrightness(LightLayer.BLOCK, anchor))) return null;
		if (torchHere) {
			untorchedSteps = 0;
			return null;
		}
		BlockPos at = anchor;
		BlockPos floor = at.below();
		if (!cur.isAir() && !cur.canBeReplaced() || !mc.level.getBlockState(floor).isFaceSturdy(mc.level, floor, Direction.UP)
			|| !kit.guard.canPlaceInto(mc.level, at).allowed()) {
			missedTorches.add(at);
			return null;
		}
		PlaceBlock torch = new PlaceBlock(kit.guard, kit.tracker, kit.hands, at, s -> s.is(TORCH)).offhandToo()
			.failing(ErrorCode.MISSING_MATERIALS, "out of torches after " + dugSteps + "/" + targetSteps + " steps at " + Fmt.pos(at),
				"could not place a torch at " + Fmt.pos(at));
		Step place = Steps.seq(Steps.run(_ -> torchSentAt = at), Steps.perform(torch), Steps.run(_ -> {
			torchSentAt = null;
			torchPlaced();
		}));
		return Steps.mapFailure(place, o -> {
			torchSentAt = null;
			missedTorches.add(at);
			if (o.kind() != Outcome.Kind.UNMET) return Outcome.OK;
			return o.hint("craft torches (coal or charcoal from smelting logs), or pass torch_every=0 for a short tunnel (max 12)");
		});
	}

	private void torchPlaced() {
		torchesPlaced++;
		untorchedSteps = 0;
	}

	private Step digOneStep() {
		if (dugSteps >= targetSteps) return Steps.result(stop("completed", null));
		return Steps.seq(this::plan, Steps.loop(this::clearOrEnter), Steps.run(_ -> {
			anchor = nextStand;
			dugSteps++;
			untorchedSteps++;
			markProgress();
		}));
	}

	/** 動鎬前檢查下一步：要挖的格子、相鄰的格子、落腳處底下。有危險或挖到指定的礦就停下回報，挖不了的就失敗。 */
	private Outcome plan(Minecraft mc) {
		if (!Creative.isCreative(mc) && Inv.freeSlots(mc.player) == 0) {
			return Outcome.unmet(ErrorCode.MISSING_MATERIALS, "inventory is full at " + Fmt.pos(anchor))
				.hint("store items with deposit (sorts them into your chests), or drop junk");
		}
		TunnelPlanner.Pos curP = new TunnelPlanner.Pos(anchor.getX(), anchor.getY(), anchor.getZ());
		TunnelPlanner.Pos nextP = TunnelPlanner.nextStand(curP, mode, dir);
		nextStand = toBlockPos(nextP);
		List<TunnelPlanner.Pos> slice = TunnelPlanner.mineSlice(curP, nextP, mode);

		// 1. 待挖格本身：世界邊界、岩漿/水、stop_on 礦、不可破壞、守門員保護、工具
		List<BlockPos> toDig = new ArrayList<>(slice.size());
		for (TunnelPlanner.Pos p : slice) {
			BlockPos bp = toBlockPos(p);
			if (!mc.level.isLoaded(bp) || bp.getY() < mc.level.getMinY() || bp.getY() >= mc.level.getMaxY()) {
				return Outcome.unmet(ErrorCode.PATH_BLOCKED, "reached world limit or unloaded chunk at " + Fmt.pos(bp));
			}
			BlockState st = mc.level.getBlockState(bp);
			Outcome flooded = fluidStop(bp, st, true);
			if (flooded != null) return flooded;
			Outcome ore = oreStop(bp, st);
			if (ore != null) return ore;
			if (st.isAir() || st.canBeReplaced()) continue;
			Outcome breakable = breakable(mc, bp, st);
			if (breakable.failed()) return breakable;
			if (!Creative.isCreative(mc) && !hasMiningTool(mc, st)) {
				String matchMsg = toolMatcher.isAny() ? "" : " matching " + toolMatcher.raw();
				return Outcome.unmet(ErrorCode.MISSING_TOOL, "no suitable tool" + matchMsg + " for " + RuleGuard.shortId(st) + " at " + Fmt.pos(bp))
					.hint("craft or equip a suitable pickaxe");
			}
			toDig.add(bp);
		}

		// 2. 相鄰格：岩漿、沿途礦脈、stop_on 礦；會流進來的水另外看一圈
		for (TunnelPlanner.Pos p : TunnelPlanner.adjacentCells(slice, curP)) {
			BlockPos bp = toBlockPos(p);
			if (!mc.level.isLoaded(bp)) continue;
			BlockState st = mc.level.getBlockState(bp);
			Outcome lava = fluidStop(bp, st, false);
			if (lava != null) return lava;
			Outcome ore = oreStop(bp, st);
			if (ore != null) return ore;
		}
		for (TunnelPlanner.Pos p : TunnelPlanner.waterWatchCells(slice, curP)) {
			BlockPos bp = toBlockPos(p);
			if (mc.level.isLoaded(bp) && isWater(mc.level.getBlockState(bp))) return stop("hazard", "hazard=water at=" + Fmt.pos(bp));
		}

		// 3. 落腳處底下：岩漿、空洞或深坑(落差 > 2 格)
		boolean[] solidBelow = new boolean[TunnelPlanner.MAX_SAFE_DROP + 1];
		for (int d = 0; d < solidBelow.length; d++) {
			BlockPos under = nextStand.below(d + 1);
			BlockState ust = mc.level.getBlockState(under);
			if (isLava(ust)) return stop("hazard", "hazard=lava at=" + Fmt.pos(under));
			solidBelow[d] = !ust.getCollisionShape(mc.level, under).isEmpty();
		}
		if (TunnelPlanner.isUnsafeDrop(TunnelPlanner.dropDepth(solidBelow))) return stop("drop", "drop_at=" + Fmt.pos(nextStand.below()));
		// 落腳處正下方 1 格是空的(落差 1–2 格)：不盲目踩空偏離隧道高度，停下交由 AI 補地或改向
		if (!solidBelow[0]) return stop("drop", "gap_at=" + Fmt.pos(nextStand.below()));

		sliceCells = toDig;
		digs = 0;
		viaNav = false;
		return Outcome.OK;
	}

	/** 這一格是岩漿({@code water} 時也看水)就停下回報；不是回 null。 */
	private Outcome fluidStop(BlockPos bp, BlockState st, boolean water) {
		if (isLava(st)) return stop("hazard", "hazard=lava at=" + Fmt.pos(bp));
		if (water && isWater(st)) return stop("hazard", "hazard=water at=" + Fmt.pos(bp));
		return null;
	}

	/** 記下露出的礦脈；是 {@code stop_on} 指定的礦就停下回報，不是回 null。 */
	private Outcome oreStop(BlockPos bp, BlockState st) {
		recordIfOre(bp, st);
		if (!stopOnBlocks.contains(st.getBlock())) return null;
		return stop("ore", "ore=" + RuleGuard.shortId(st) + " at=" + Fmt.pos(bp));
	}

	/** 這一格挖不挖得了：基岩這類不可破壞的、守門員不准拆的都失敗。 */
	private Outcome breakable(Minecraft mc, BlockPos bp, BlockState st) {
		if (st.getDestroySpeed(mc.level, bp) < 0) {
			return Outcome.unmet(ErrorCode.PATH_BLOCKED, "hit unbreakable block " + RuleGuard.shortId(st) + " at " + Fmt.pos(bp));
		}
		RuleGuard.Verdict v = kit.guard.canBreak(mc.level, bp);
		return v.allowed() ? Outcome.OK : Outcome.refused(v.code(), v.reason()).hint(v.hint());
	}

	/** 走進下一格之前的每一輪：有格子擋著(還沒挖，或落沙、流體補進來了)先處理，都空了就走進去；人到了就結束。 */
	private Step clearOrEnter() {
		Minecraft mc = Minecraft.getInstance();
		if (arrived(mc)) return null;
		if (viaNav) return Steps.until(this::arrived, enterByNav());
		BlockPos blocked = obstruction(mc);
		if (blocked != null) return dig(blocked);
		Step enter = Steps.within(DIRECT_ENTER_TICKS, new Push(true), _ -> {
			viaNav = true;
			return Outcome.OK;
		});
		return Steps.seq(Wait.until(m -> !fallingIntoSlice(m)).atMost(FALL_SETTLE_TICKS), Steps.until(m -> arrived(m) || obstruction(m) != null, enter));
	}

	private boolean arrived(Minecraft mc) {
		return TunnelPlanner.arrivedAtStep(mc.player.getX(), mc.player.getY(), mc.player.getZ(), nextStand.getX(), nextStand.getY(), nextStand.getZ());
	}

	/** 這一步要挖開的格子裡第一格還擋著的(方塊或流體)；都空了回 null。 */
	private BlockPos obstruction(Minecraft mc) {
		for (BlockPos bp : sliceCells) {
			BlockState st = mc.level.getBlockState(bp);
			if (isLava(st) || isWater(st) || !st.isAir() && !st.canBeReplaced()) return bp;
		}
		return null;
	}

	/** 挖掉擋路的一格。流進來的岩漿或水停下回報；回填太多次、挖不了、搆不到、工具沒了都失敗。 */
	private Step dig(BlockPos bp) {
		Step check = mc -> {
			BlockState st = mc.level.getBlockState(bp);
			Outcome flooded = fluidStop(bp, st, true);
			if (flooded != null) return flooded;
			if (++digs > sliceCells.size() + MAX_REFILLS) return Outcome.unmet(ErrorCode.PATH_BLOCKED, "falling blocks keep refilling " + Fmt.pos(bp));
			return breakable(mc, bp, st);
		};
		Step dig = Steps.mapFailure(Steps.perform(new BreakBlock(kit.hands, bp).tool(toolMatcher).forDrops()), o -> {
			if (o.code() != ErrorCode.PATH_BLOCKED) return new Outcome(o.kind(), o.code(), o.reason() + " at " + Fmt.pos(bp), o.hint());
			return Outcome.unmet(ErrorCode.PATH_BLOCKED, "block " + Fmt.pos(bp) + " out of reach from " + Fmt.pos(Minecraft.getInstance().player.blockPosition()));
		});
		return Steps.seq(check, dig, Steps.run(_ -> markProgress()));
	}

	private boolean fallingIntoSlice(Minecraft mc) {
		AABB box = new AABB(nextStand.getX(), nextStand.getY(), nextStand.getZ(),
			nextStand.getX() + 1.0, nextStand.getY() + 4.0, nextStand.getZ() + 1.0);
		return !Sense.now(mc).in(FallingBlockEntity.class, box, _ -> true).isEmpty();
	}

	/** 直接走不進去時：交給導航走，到不了再往前頂一下(人還在半空中多等落地)，還是進不去就失敗。 */
	private Step enterByNav() {
		return Steps.seq(
			Steps.within(NAV_ENTER_TICKS, WalkTo.onto(this, nextStand, this::arrived, _ -> Outcome.OK), _ -> Outcome.OK),
			Steps.within(DIRECT_ENTER_TICKS, new Push(false), _ -> Outcome.OK),
			Steps.until(mc -> mc.player.onGround(), Steps.within(LANDING_TICKS, new Push(false), _ -> Outcome.OK)),
			Steps.result(Outcome.unmet(ErrorCode.PATH_BLOCKED, "could not step into " + Fmt.pos(nextStand))));
	}

	/** 面向下一格的中心往前走，{@code jump} 時遇到要上的階梯就跳。自己不會結束，由外面的條件與期限收尾。 */
	private final class Push implements Step {
		private final boolean jump;

		Push(boolean jump) {
			this.jump = jump;
		}

		@Override
		public Outcome tick(Minecraft mc) {
			Vec3 center = Vec3.atBottomCenterOf(nextStand);
			Moves.lookAt(mc.player, new Vec3(center.x, mc.player.getEyeY(), center.z));
			kit.body.press(Body.Key.FORWARD);
			boolean climbing = mode == Mode.STAIRS_UP && nextStand.getY() > TunnelPlanner.standY(mc.player.getY());
			kit.body.press(Body.Key.JUMP, jump && climbing && mc.player.onGround());
			return Outcome.PENDING;
		}

		@Override
		public boolean moving() {
			return true;
		}
	}

	private boolean hasMiningTool(Minecraft mc, BlockState st) {
		if (!toolMatcher.isAny()) return Inv.findBestMiningTool(mc.player, st, toolMatcher, true) >= 0;
		if (!st.requiresCorrectToolForDrops()) return true;
		return Inv.findBestMiningTool(mc.player, st, ItemMatcher.ANY, true) >= 0;
	}

	private void recordIfOre(BlockPos pos, BlockState st) {
		if (!TaggedBlocks.isOre(st)) return;
		seenOres.computeIfAbsent(RuleGuard.shortId(st), _ -> new LinkedHashSet<>()).add(pos.immutable());
	}

	private String formatSeenOres() {
		if (seenOres.isEmpty()) return "";
		List<String> parts = new ArrayList<>();
		for (var e : seenOres.entrySet()) {
			BlockPos nearest = null;
			double best = Double.MAX_VALUE;
			for (BlockPos p : e.getValue()) {
				double d = anchor == null ? 0 : p.distSqr(anchor);
				if (d < best) {
					best = d;
					nearest = p;
				}
			}
			parts.add(e.getKey() + ":" + e.getValue().size() + (nearest == null ? "" : "@" + Fmt.pos(nearest)));
		}
		return String.join(";", parts);
	}

	private static BlockPos toBlockPos(TunnelPlanner.Pos p) {
		return new BlockPos(p.x(), p.y(), p.z());
	}

	private static boolean isLava(BlockState st) {
		return st.getFluidState().is(Fluids.LAVA) || st.getFluidState().is(Fluids.FLOWING_LAVA);
	}

	private static boolean isWater(BlockState st) {
		return st.getFluidState().is(Fluids.WATER) || st.getFluidState().is(Fluids.FLOWING_WATER);
	}
}
