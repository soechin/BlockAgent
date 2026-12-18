package blockagent.game.tasks.build;

import blockagent.core.OwnershipLedger;
import blockagent.core.StuckPolicy;
import blockagent.core.items.ItemMatcher;
import blockagent.core.nav.PathRules;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.core.result.Outcome;
import blockagent.core.world.CorridorPlanner;
import blockagent.core.world.CorridorPlanner.Cell;
import blockagent.core.world.CorridorPlanner.Kind;
import blockagent.core.world.CorridorPlanner.Lane;
import blockagent.core.world.CorridorPlanner.Line;
import blockagent.core.world.CorridorPlanner.Plan;
import blockagent.core.world.CorridorPlanner.Stop;
import blockagent.core.world.CorridorPlanner.Work;
import blockagent.game.ActionLog;
import blockagent.game.Fmt;
import blockagent.game.Inv;
import blockagent.game.act.BreakBlock;
import blockagent.game.act.Facing;
import blockagent.game.act.PlaceBlock;
import blockagent.game.step.Kit;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.tasks.Task;
import blockagent.game.world.Creative;
import blockagent.game.world.OwnershipTracker.Confirmation;
import blockagent.game.world.RuleGuard;
import blockagent.game.world.TaskPolicy;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.phys.AABB;
import blockagent.game.scan.Sense;
import net.minecraft.world.level.block.MagmaBlock;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.portal.PortalShape;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 開一條通往目的地的路({@code make_path})：目的地只給方向，不算全程。每次用 {@link CorridorPlanner} 看眼前幾段、
 * 只做第一段：由上往下挖開淨空(每格等伺服器回送才算挖掉)，由下往上填溝、搭橋、蓋岩漿，每格等伺服器回送才算放好，再走進去，從新位置重算。
 * 目的是開出走得過去的路，不換路面、不放樓梯：原本的地面站得住就留著，高低差是一格一格的台階。
 * 遇到別人的方塊、受保護或挖不動的方塊、液體就由規劃就地繞開，繞過後以那一段為新起點重新朝目的地直走；繞不過才停下回報。
 *
 * <p>材料：填料(溝、橋、岩漿)沒有就走不過去，用完時規劃改走下溝再上來，真的沒路才以缺料停下；挖下來的方塊人走進那一格時撿到，
 * 是填料就接著拿來用。自己走路墊的腳在路線上當路面用或直接挖掉(規則見 {@code RuleGuard.canPathBreak})。
 */
public final class MakePathTask extends Task {
	/**
	 * 填溝、搭橋、蓋岩漿用的方塊，依序挑背包裡第一種有的(設計取捨)：都是挖地就會拿到的常見方塊，最不值錢、沒什麼別的用途的先用
	 * (地獄石、泥土、玄武岩、靈魂土)，圓石這類還要拿來做工具、熔爐的排後面，要燒過才有的石頭與終界石最後；
	 * 沙與礫石是 {@code FallingBlock}，搭橋時底下沒東西會掉下去，不收。
	 */
	static final List<Item> FILLERS = List.of(Items.NETHERRACK, Items.DIRT, Items.BASALT, Items.SMOOTH_BASALT, Items.SOUL_SOIL,
		Items.BLACKSTONE, Items.TUFF, Items.ANDESITE, Items.DIORITE, Items.GRANITE, Items.COBBLED_DEEPSLATE, Items.COBBLESTONE,
		Items.SANDSTONE, Items.STONE, Items.END_STONE);
	/**
	 * 下一段還沒載入時最多等 5 秒，再沒載入就停下回報(設計取捨，未驗證)：估計伺服器送 chunk 的速度跟得上人走路，
	 * 站著不動 5 秒仍沒載入多半是走到視野邊緣或伺服器不送；載入要多久沒有量過。
	 */
	private static final int UNLOADED_WAIT_TICKS = 100;
	/** 同一段規劃好又因世界變了做不成，最多重算 3 次再停下(設計取捨)：落沙、流體在兩次規劃之間變動時不會一直原地重算。 */
	private static final int MAX_REPLANS = 3;
	/** 挖開後上面還有落沙在掉，最多等 1 秒讓它落定，和 {@code DigTunnelTask.FALL_SETTLE_TICKS} 同一個依據(落沙每 tick 加速 0.04 格，1 秒掉 7 格以上)。 */
	private static final int FALL_SETTLE_TICKS = 20;
	/** 同一格被落沙、礫石補回來最多再挖 32 次，和 {@code DigTunnelTask.MAX_REFILLS} 同一個取捨。 */
	private static final int MAX_REFILLS = 32;
	/**
	 * 整趟期限照直線長度每段 30 秒算，至少 2 分鐘(估計，未驗證)：dig_tunnel 一步(挖 2–3 格)給 15 秒，
	 * 一段路最多 3 條車道，挖放約是兩倍；繞路的時間沒有量過。卡住另由施工類的卡住門檻(20 秒沒進展)收尾。
	 */
	private static final long TICKS_PER_STEP = 20L * 30;
	private static final Outcome STOP = Outcome.changed(ErrorCode.INTERRUPTED, "stopped");

	private final int tx;
	private final int tz;
	private final Integer ty;
	private final int width;
	private Line line;
	/** 目前站在線上第幾段(重新對準後從 0 算)。 */
	private int from;
	/** 目前腳下高度。 */
	private int h;
	private int lastDh;
	private int length;
	private int dug;
	private int placed;
	private int replans;
	/** 這一段每格挖了幾次(落沙補回來會重挖)。 */
	private final Map<BlockPos, Integer> swings = new HashMap<>();
	private String stopNote;
	private final Map<BlockPos, CompletableFuture<Confirmation>> digReplies = new HashMap<>();
	/** 走過的每一段中線站的那一格(含出發點)。 */
	private final List<BlockPos> route = new ArrayList<>();

	public MakePathTask(Kit kit, int tx, Integer ty, int tz, int width, int distance) {
		super(kit, "make_path");
		this.tx = tx;
		this.ty = ty;
		this.tz = tz;
		this.width = width;
		this.timeoutTicks = Math.max(20L * 120, distance * TICKS_PER_STEP);
		events.whenSelfBroke((pos, _) -> {
			if (digReplies.containsKey(pos) && digReplies.get(pos) == null) {
				digReplies.put(pos.immutable(), kit.tracker.confirmBlockUpdate(Minecraft.getInstance().level, pos));
			}
		});
	}

	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().stuck(StuckPolicy.Category.WORK).breaksAnything().path(PathRules.FREE.walkOnly());
	}

	@Override
	public String describe() {
		return "開路";
	}

	@Override
	public Progress hudProgress() {
		return new Progress(length, length + (line == null ? 0 : line.length() - from));
	}

	@Override
	public String progress() {
		Kv kv = Kv.of().put("length", length).put("dug", dug).put("placed", placed);
		Minecraft mc = Minecraft.getInstance();
		if (mc.player != null) kv.put("pos", Fmt.pos(mc.player.blockPosition())).put("blocks_left", blocksLeft(mc));
		return kv.toString();
	}

	@Override
	protected void start(Minecraft mc) {
		BlockPos at = mc.player.blockPosition();
		h = feetY(mc);
		line = Line.between(at.getX(), at.getZ(), tx, tz, width);
		route.add(new BlockPos(at.getX(), h, at.getZ()));
	}

	/** 走過的每一段中線站的那一格(含出發點)；測試用來沿路檢查。 */
	List<BlockPos> route() {
		return List.copyOf(route);
	}

	@Override
	protected Step flow(Minecraft mc) {
		return Steps.loop(() -> {
			if (stopNote != null) return null;
			return Steps.mapFailure(Steps.defer(this::nextStep), o -> stopNote != null ? Outcome.OK : o);
		});
	}

	@Override
	protected String result(Minecraft mc) {
		return stopNote;
	}

	/** 離目的地還有幾段：水平方向較長的那一軸的格數(每段在主軸上前進一格)。 */
	private int blocksLeft(Minecraft mc) {
		BlockPos p = mc.player.blockPosition();
		return Math.max(Math.abs(tx - p.getX()), Math.abs(tz - p.getZ()));
	}

	/** 站在半格高的方塊(台階、靈魂沙)上時人比格子低一點：四捨五入回到路面上的那一格。 */
	private static int feetY(Minecraft mc) {
		return (int) Math.floor(mc.player.getY() + 0.5);
	}

	/** 結案(回報時前面會接上 {@link #progress})。 */
	private Outcome stop(String note) {
		stopNote = note;
		return STOP;
	}

	private static Outcome failure(ErrorCode code, String reason) {
		return Outcome.unmet(code, reason);
	}

	// ---- 規劃 ----

	private Step nextStep() {
		Minecraft mc = Minecraft.getInstance();
		int[] here = line.column(from, 0, 0);
		BlockPos stand = new BlockPos(here[0], h, here[1]);
		if (!near(mc, stand)) return walkInto(stand);

		boolean filler = filler(mc) != null || Creative.isCreative(mc);
		Plan plan = CorridorPlanner.plan(query(filler));
		switch (plan.status()) {
			case DONE -> {
				boolean arrived = blocksLeft(mc) <= 1;
				return Steps.result(stop(Kv.of().put("arrived", arrived).toString()));
			}
			case UNLOADED -> {
				int[] next = line.column(from + 1, 0, 0);
				BlockPos ahead = new BlockPos(next[0], h, next[1]);
				return Steps.seq(Wait.until(m -> m.level.isLoaded(ahead)).atMost(UNLOADED_WAIT_TICKS),
					m -> m.level.isLoaded(ahead) ? Outcome.OK : stop(Kv.of().put("arrived", false).put("stopped", "unloaded").toString()));
			}
			case BLOCKED -> {
				int[] next = line.column(from + 1, 0, 0);
				String where = "at " + Fmt.pos(new BlockPos(next[0], h, next[1]));
				if (!filler && CorridorPlanner.plan(query(true)).status() != CorridorPlanner.Status.BLOCKED) {
					return Steps.result(failure(ErrorCode.MISSING_MATERIALS, "out of fill blocks (cobblestone, dirt…) to fill the gap " + where)
						.hint("bring cobblestone or dirt and call make_path again"));
				}
				return Steps.result(failure(ErrorCode.PATH_BLOCKED, "no way forward or around (protected/others' blocks, liquid, unbreakable, "
					+ "a gap wider than " + CorridorPlanner.MAX_BRIDGE + " to bridge, or a drop it cannot cut a ramp down to) " + where)
					.hint("pick a different destination or direction, or clear the obstacle"));
			}
			default -> {
			}
		}
		Stop prev = new Stop(from, h, 0);
		Stop cur = plan.first();
		Work work = CorridorPlanner.work(this::cell, line, prev, cur, filler);
		if (work == null) {
			if (++replans > MAX_REPLANS) return Steps.result(failure(ErrorCode.PATH_BLOCKED, "the ground ahead keeps changing"));
			return Steps.result(Outcome.OK);
		}
		replans = 0;
		return build(prev, cur, work);
	}

	private CorridorPlanner.Query query(boolean filler) {
		return new CorridorPlanner.Query(this::cell, line, from, h, lastDh, ty, filler);
	}

	/**
	 * 把世界上的一格分類給規劃用。火沒有碰撞、可以直接取代，但人走進去會著火：當成要先打掉的軟方塊(原版硬度 0，一碰就熄)。
	 * 岩漿塊站上去會受傷(原版 {@code MagmaBlock.stepOn})：當成站不住，當路面時挖掉換填料。
	 */
	private Cell cell(int x, int y, int z) {
		Minecraft mc = Minecraft.getInstance();
		Level level = mc.level;
		if (y < level.getMinY()) return Cell.OPEN;
		if (y >= level.getMaxY()) return new Cell(Kind.FIXED, false, false);
		BlockPos p = new BlockPos(x, y, z);
		if (!level.isLoaded(p)) return Cell.UNKNOWN;
		BlockState st = state(mc, p);
		if (st.getFluidState().is(FluidTags.LAVA)) return new Cell(Kind.LAVA, false, false);
		if (st.getFluidState().is(FluidTags.WATER)) return new Cell(Kind.WATER, false, false);
		if (burning(st)) return new Cell(Kind.SOFT, false, false);
		boolean collides = !st.getCollisionShape(level, p).isEmpty();
		if (!collides && (st.isAir() || st.canBeReplaced())) return Cell.OPEN;
		boolean sturdy = st.isFaceSturdy(level, p, Direction.UP) && !(st.getBlock() instanceof MagmaBlock);
		boolean falls = st.getBlock() instanceof FallingBlock;
		boolean tool = Creative.isCreative(mc) || !st.requiresCorrectToolForDrops()
			|| Inv.findBestMiningTool(mc.player, st, ItemMatcher.ANY, true) >= 0;
		boolean diggable = st.getDestroySpeed(level, p) >= 0 && tool && kit.guard.canPathBreak(x, y, z, st) && !portalFrame(mc, p, st);
		if (!diggable) return new Cell(Kind.FIXED, sturdy, falls);
		return new Cell(collides ? Kind.SOLID : Kind.SOFT, sturdy, falls);
	}

	// ---- 施工 ----

	private Step build(Stop prev, Stop cur, Work work) {
		List<BlockPos> digs = new ArrayList<>();
		for (int[] e : work.prevExtra()) digs.add(new BlockPos(e[0], e[1], e[2]));
		List<int[]> clear = new ArrayList<>();
		for (Lane l : work.lanes()) {
			for (int y : l.dig()) clear.add(new int[]{l.x(), y, l.z()});
			if (l.surfaceDig()) clear.add(new int[]{l.x(), l.surfaceY(), l.z()});
		}
		clear.sort(Comparator.comparingInt((int[] c) -> -c[1]));
		for (int[] c : clear) digs.add(new BlockPos(c[0], c[1], c[2]));

		List<Step> steps = new ArrayList<>();
		swings.clear();
		for (BlockPos p : digs) steps.add(Steps.defer(() -> dig(p)));
		if (!digs.isEmpty()) steps.add(settle(digs));
		for (Lane l : work.lanes()) {
			for (int y : l.below()) {
				BlockPos p = new BlockPos(l.x(), y, l.z());
				steps.add(Steps.defer(() -> placeFill(p)));
			}
		}
		for (Lane l : work.lanes()) {
			BlockPos p = new BlockPos(l.x(), l.surfaceY(), l.z());
			steps.add(Steps.defer(() -> placeFill(p)));
		}
		steps.add(Steps.run(m -> keepScaffoldSurfaces(m, work)));
		int[] c = line.column(cur.index(), cur.shift(), 0);
		BlockPos feet = new BlockPos(c[0], cur.h(), c[1]);
		steps.add(Steps.defer(() -> walkInto(feet)));
		// 站上中線之後才補兩側：人不離開中線，貼著中線的路面放
		for (int[] g : work.guards()) {
			BlockPos p = new BlockPos(g[0], g[1], g[2]);
			steps.add(Steps.defer(() -> placeFill(p)));
		}
		steps.add(Steps.run(_ -> advance(prev, cur, c)));
		return Steps.seq(steps.toArray(Step[]::new));
	}

	/** 留作路面的自家尋路墊腳改記成正式放置，之後尋路不會把路面當墊腳拆掉。 */
	private void keepScaffoldSurfaces(Minecraft mc, Work work) {
		for (Lane l : work.lanes()) {
			BlockPos pos = new BlockPos(l.x(), l.surfaceY(), l.z());
			if (kit.guard.isPathScaffold(pos.getX(), pos.getY(), pos.getZ(), state(mc, pos))) kit.tracker.keepAsFormal(pos);
		}
	}

	private void advance(Stop prev, Stop cur, int[] col) {
		lastDh = cur.h() - prev.h();
		h = cur.h();
		length++;
		route.add(new BlockPos(col[0], h, col[1]));
		if (cur.shift() != 0) {
			line = line.from(col[0], col[1]);
			from = 0;
		} else {
			from = cur.index();
		}
		markProgress();
	}

	/**
	 * 黑曜石是傳送門框的一部分(點燃或沒點燃)：照原版 {@code PortalShape.findAnyShape}(javap 26.3)從它旁邊的空格或傳送門格
	 * 找得到完整的框。黑曜石在天然方塊清單裡，守門員只保護貼著點燃傳送門的框({@code RuleGuard.isPortalFrame})，
	 * 帶鑽石鎬時沒點燃的框會被當成可以挖的路障；開路一律繞開。
	 */
	private static boolean portalFrame(Minecraft mc, BlockPos pos, BlockState st) {
		if (!PortalShape.FRAME.test(st)) return false;
		for (Direction d : Direction.values()) {
			BlockPos n = pos.relative(d);
			BlockState inside = state(mc, n);
			if (!inside.isAir() && !(inside.getBlock() instanceof NetherPortalBlock)) continue;
			for (Direction.Axis axis : new Direction.Axis[]{Direction.Axis.X, Direction.Axis.Z}) {
				if (PortalShape.findAnyShape(mc.level, n, axis).isValid()) return true;
			}
		}
		return false;
	}

	/** 這一格現在的方塊(客戶端世界)。 */
	private static BlockState state(Minecraft mc, BlockPos pos) {
		return mc.level.getBlockState(pos);
	}

	/** 空的：沒有液體、可以直接放東西進去，而且不是火(火要先打掉，見 {@link #cell})。 */
	private static boolean open(BlockState st) {
		return st.getFluidState().isEmpty() && (st.isAir() || st.canBeReplaced()) && !burning(st);
	}

	private static boolean burning(BlockState st) {
		return st.getBlock() instanceof BaseFireBlock;
	}

	/** 挖掉一格：等伺服器回送是空的才算挖掉；落沙補回來就再挖。 */
	private Step dig(BlockPos pos) {
		Minecraft mc = Minecraft.getInstance();
		BlockState st = state(mc, pos);
		if (open(st)) return null;
		Cell c = cell(pos.getX(), pos.getY(), pos.getZ());
		if (c.kind() != Kind.SOLID && c.kind() != Kind.SOFT) {
			return Steps.result(failure(ErrorCode.PATH_BLOCKED, RuleGuard.shortId(st) + " at " + Fmt.pos(pos) + " can no longer be dug"));
		}
		if (swings.merge(pos, 1, Integer::sum) > MAX_REFILLS + 1) return Steps.result(failure(ErrorCode.PATH_BLOCKED, "falling blocks keep refilling " + Fmt.pos(pos)));
		digReplies.put(pos, null);
		long start = mc.level.getGameTime();
		String block = RuleGuard.shortId(st);
		Step swing = Steps.seq(Steps.mapFailure(Steps.perform(new BreakBlock(kit.hands, pos).tool(ItemMatcher.ANY)),
			o -> new Outcome(o.kind(), o.code(), o.reason() + " at " + Fmt.pos(pos), o.hint())),
			// 每次挖：哪一格、什麼方塊、用什麼挖、花了幾 tick(事後查有沒有拿對工具)
			Steps.run(m -> kit.log.log(ActionLog.Source.system, "path_dig", Fmt.pos(pos) + " " + block + " held="
				+ (m.player.getMainHandItem().isEmpty() ? "hand" : BuiltInRegistries.ITEM.getKey(m.player.getMainHandItem().getItem()).getPath())
				+ " ticks=" + (m.level.getGameTime() - start))));
		Step settle = m -> {
			CompletableFuture<Confirmation> reply = digReplies.get(pos);
			if (reply == null) {
				digReplies.remove(pos);
				return Outcome.OK;
			}
			if (!reply.isDone()) return Outcome.PENDING;
			digReplies.remove(pos);
			if (reply.join().state() != null && open(reply.join().state())) dug++;
			markProgress();
			return Outcome.OK;
		};
		Step wait = Steps.within(OwnershipLedger.CONFIRM_TICKS + 1, settle, _ -> {
			digReplies.remove(pos);
			return Outcome.OK;
		});
		return Steps.seq(swing, wait, Steps.defer(() -> dig(pos)));
	}

	/**
	 * 挖開的格子上面有沙、礫石時，它們變成落下的實體，要過幾 tick 才落地；落地前那一格看起來是空的。等這幾欄沒有東西在掉
	 * (最多 {@link #FALL_SETTLE_TICKS})，再把被填回去的格子重挖，重挖又掉下來就再等。同一格重挖的次數由 {@link #dig} 的上限擋住。
	 */
	private Step settle(List<BlockPos> digs) {
		return Steps.seq(Wait.until(m -> !falling(m, digs)).atMost(FALL_SETTLE_TICKS), Steps.defer(() -> {
			Minecraft mc = Minecraft.getInstance();
			List<Step> again = new ArrayList<>();
			for (BlockPos p : digs) if (!open(state(mc, p))) again.add(Steps.defer(() -> dig(p)));
			if (again.isEmpty()) return null;
			again.add(Steps.defer(() -> settle(digs)));
			return Steps.seq(again.toArray(Step[]::new));
		}));
	}

	/** 挖開的這幾欄上方(到世界頂)有落下的方塊實體。 */
	private static boolean falling(Minecraft mc, List<BlockPos> digs) {
		for (BlockPos p : digs) {
			AABB column = new AABB(p.getX(), p.getY(), p.getZ(), p.getX() + 1.0, mc.level.getMaxY(), p.getZ() + 1.0);
			if (!Sense.now(mc).in(FallingBlockEntity.class, column, _ -> true).isEmpty()) return true;
		}
		return false;
	}

	/** 填一格：路面底下的格子與路面本身，空的或是液體就放填料。 */
	private Step placeFill(BlockPos pos) {
		Minecraft mc = Minecraft.getInstance();
		if (!open(state(mc, pos)) && mc.level.getFluidState(pos).isEmpty()) return null;
		Item item = filler(mc);
		if (item == null && !Creative.isCreative(mc)) return Steps.result(failure(ErrorCode.MISSING_MATERIALS, "ran out of fill blocks at " + Fmt.pos(pos)));
		return place(pos, item == null ? Items.COBBLESTONE : item);
	}

	/** 放一格：貼著下面或旁邊可以貼的方塊放(搭橋時中線貼著上一段，兩側貼著中線)；都沒有可貼的就停下。 */
	private Step place(BlockPos pos, Item item) {
		Minecraft mc = Minecraft.getInstance();
		if (!open(state(mc, pos)) && mc.level.getFluidState(pos).isEmpty()) return null;
		BlockPos support = null;
		Direction face = null;
		for (Direction d : new Direction[]{Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
			BlockPos n = pos.relative(d);
			if (Facing.canPlaceAgainst(mc.level, state(mc, n), n)) {
				support = n;
				face = d.getOpposite();
				break;
			}
		}
		if (support == null) {
			if (bottomless(mc, pos)) return Steps.result(stop(Kv.of().put("arrived", false).put("stopped", "void").put("at", Fmt.pos(pos)).toString()));
			return Steps.result(failure(ErrorCode.PATH_BLOCKED, "nothing to place " + Inv.id(item) + " against at " + Fmt.pos(pos)));
		}
		PlaceBlock put = new PlaceBlock(kit.guard, kit.tracker, kit.hands, pos, s -> s.is(item)).against(support, face).offhandToo()
			.failing(ErrorCode.MISSING_MATERIALS, "ran out of " + Inv.id(item) + " at " + Fmt.pos(pos), "could not place " + Inv.id(item) + " at " + Fmt.pos(pos));
		return Steps.seq(Steps.perform(put), Steps.run(_ -> {
			placed++;
			markProgress();
		}));
	}

	/** 這一格底下一路空到世界底(虛空邊緣)。 */
	private static boolean bottomless(Minecraft mc, BlockPos pos) {
		for (int y = pos.getY() - 1; y >= mc.level.getMinY(); y--) {
			if (!open(state(mc, new BlockPos(pos.getX(), y, pos.getZ())))) return false;
		}
		return true;
	}

	/**
	 * 人站在 {@code feet} 這一格：腳在這一格裡，或腳下撐著人的就是這一格的地面。後者是站在台階邊緣、身體已經伸到
	 * 下一格上空的時候(原版 {@code Entity.mainSupportingBlockPos}，導航也照撐著人的方塊判定到了沒)。
	 */
	private boolean near(Minecraft mc, BlockPos feet) {
		BlockPos at = mc.player.blockPosition();
		if (at.getX() == feet.getX() && at.getZ() == feet.getZ() && Math.abs(mc.player.getY() - feet.getY()) < 0.8) return true;
		return mc.player.mainSupportingBlockPos.filter(feet.below()::equals).isPresent();
	}

	/** 走到 {@code feet} 這格站好(只走，不挖不放)。 */
	private Step walkInto(BlockPos feet) {
		return WalkTo.onto(this, feet, m -> near(m, feet) && m.player.onGround(),
			_ -> failure(ErrorCode.PATH_BLOCKED, "could not step onto the path at " + Fmt.pos(feet)));
	}

	// ---- 材料 ----

	private static Item filler(Minecraft mc) {
		for (Item i : FILLERS) if (Inv.countWithOffhand(mc.player, i) > 0) return i;
		return null;
	}
}
