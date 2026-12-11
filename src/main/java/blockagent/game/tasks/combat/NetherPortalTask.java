package blockagent.game.tasks.combat;


import blockagent.game.world.TaskPolicy;
import blockagent.game.Inv;
import blockagent.core.result.Outcome;
import blockagent.game.act.Confirm;
import blockagent.game.act.UseBlock;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import blockagent.game.nav.Goals;
import blockagent.core.nav.PathRules;
import blockagent.game.scan.Reach;
import blockagent.game.tasks.Task;
import blockagent.core.portal.PortalPlanner;
import blockagent.game.Agent;
import blockagent.game.Fmt;
import blockagent.core.result.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 地獄傳送門(docs/SPEC.md S4.2k)。
 * <ul>
 *   <li>build：先用內含的施工任務蓋黑曜石框(和藍圖同一套施工、鷹架與規矩)，蓋好後走近用打火石點底框，等門亮起來。</li>
 *   <li>enter：走進傳送門那一格，放開按鍵站著，等換到另一個維度。</li>
 * </ul>
 * 施工階段透過 {@link Task} 多型鈎子將規矩與尋路查詢轉交給內含的施工任務。
 */
public final class NetherPortalTask extends Task {
	private static final int LIGHT_TRIES = 3;
	/** 生存模式要在門裡站 4 秒(80 tick)；伺服器慢或剛好卡到怪也多等一點。 */
	private static final int STAND_TICKS = 20 * 15;

	/** 下框架時暫時放寬的墜落高度(框高 5，站在框頂要能跳下來)。 */
	private static final int DESCEND_FALL = PortalPlanner.HEIGHT + 1;

	/** 點火的位置：點 {@code block} 朝門裡的那一面，火出現在門裡(原版門框裡任何一格起火都會亮)。 */
	public record Ignite(BlockPos block, Direction face) {}

	private final boolean entering;
	private final Task inner;
	private final BlockPos base;
	private final BlockPos inside;
	private final String axis;
	/** 框架和墊角的格子：點火、下框架期間尋路和脫困不能拆。 */
	private final java.util.Set<BlockPos> keep;
	private final java.util.List<Ignite> ignites;
	// Baritone 尋路執行緒會透過 protectedBlockReason 等查詢讀這兩個(DEV_RULES §3)
	/** 內含的施工任務正在蓋框。 */
	private volatile boolean building;
	/** 門亮了，正從框頂走下來。 */
	private volatile boolean descending;
	private boolean built;
	private String state;
	private String note = "";
	private int innerProgress;
	private ResourceKey<Level> fromDim;
	private BlockPos fromPos;

	private NetherPortalTask(Agent agent, boolean entering, Task inner, BlockPos base, BlockPos inside, String axis,
							 java.util.Set<BlockPos> keep, java.util.List<Ignite> ignites) {
		super(agent, "portal");
		events.whenSelfBroke(this::onSelfBroke);
		events.whenSelfPlaced(this::onSelfPlaced);
		this.entering = entering;
		this.inner = inner;
		this.base = base;
		this.inside = inside;
		this.axis = axis;
		this.keep = java.util.Set.copyOf(keep);
		this.ignites = java.util.List.copyOf(ignites);
	}

	/**
	 * 蓋框並點火。{@code build} 是蓋框的施工任務；框已經蓋好時傳 null，直接點火。
	 * @param base    底框左邊那格(門裡最下面那格在它上面)
	 * @param keep    框架和墊角
	 * @param ignites 可以點火的框塊和朝門裡的面，依偏好排序
	 */
	public static NetherPortalTask build(Agent agent, Task build, BlockPos base, String axis, java.util.Set<BlockPos> keep,
										 java.util.List<Ignite> ignites) {
		return new NetherPortalTask(agent, false, build, base, base.above(), axis, keep, ignites);
	}

	/** 走進 {@code portal} 這一格傳送門。 */
	public static NetherPortalTask enter(Agent agent, BlockPos portal) {
		return new NetherPortalTask(agent, true, null, null, portal, null, java.util.Set.of(), java.util.List.of());
	}

	/** 施工階段內含的施工任務；其他階段回 null。Baritone 尋路執行緒會讀 {@code building}(volatile，DEV_RULES §3)。 */
	private Task activeInner() {
		return building ? inner : null;
	}

	/** 點火、下框架期間，這格是框架或墊角(規矩不准尋路和脫困拆掉，S4.2k)。 */
	private String protectedBlockReason(int x, int y, int z) {
		Task child = activeInner();
		if (child != null) return child.policy().keeps().at(x, y, z);
		return !entering && keep.contains(new BlockPos(x, y, z))
			? "kept by the portal being lit" : null;
	}

	private boolean isClearingBlock(int x, int y, int z) {
		Task child = activeInner();
		return child != null && child.policy().clearing().at(x, y, z);
	}

	private boolean expectsBlockBreak(BlockState before) {
		Task child = activeInner();
		return child != null && child.policy().breaks().test(before);
	}

	private boolean permitsPlacement(Level level, BlockPos pos, Item item) {
		Task child = activeInner();
		return child == null || child.policy().mayPlace().allows(level, pos, item);
	}

	private boolean forbidsScaffold(int x, int y, int z) {
		Task child = activeInner();
		return child != null && child.policy().noScaffold().at(x, y, z);
	}

	private boolean isPlannedCell(BlockPos pos) {
		Task child = activeInner();
		return child != null && child.policy().planned().test(pos);
	}

	/** 蓋框期間照內含施工任務的宣告；點火、下框架期間保護框架和墊角。 */
	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().onFoot().crossesDimensions(entering).path(this::pathRules).keeps(this::protectedBlockReason).clearing(this::isClearingBlock)
			.breaks(this::expectsBlockBreak).mayPlace(this::permitsPlacement).noScaffold(this::forbidsScaffold).planned(this::isPlannedCell);
	}

	@Override
	public String describe() {
		if (entering) return "走進地獄傳送門";
		return building ? "蓋地獄傳送門：" + inner.describe() : "點燃地獄傳送門";
	}

	@Override
	public Progress hudProgress() {
		return building ? inner.hudProgress() : null;
	}

	@Override
	public String progress() {
		StringBuilder sb = new StringBuilder("state=").append(state);
		if (building) sb.append(' ').append(inner.progress());
		sb.append(" portal=").append(Fmt.pos(inside));
		if (!entering) sb.append(" axis=").append(axis);
		return sb.toString();
	}

	@Override
	protected void start(Minecraft mc) {
		fromDim = mc.level.dimension();
		fromPos = mc.player.blockPosition();
		state = entering ? "walking" : inner != null ? "building" : "lighting";
	}

	@Override
	protected Step flow(Minecraft mc) {
		return entering ? enterFlow() : buildFlow();
	}

	@Override
	protected String result(Minecraft mc) {
		if (!entering) return "portal=" + Fmt.pos(inside) + " axis=" + axis + " lit=true" + note;
		BlockPos now = mc.player.blockPosition();
		// 抵達點在原本維度的對應座標(地獄乘 8、主世界除以 8)，方便記下兩邊的門
		int[] linked = PortalPlanner.linkedXZ(now.getX(), now.getZ(), !mc.level.dimension().equals(Level.NETHER));
		return "from=" + fromDim.identifier().getPath() + " dim=" + mc.level.dimension().identifier().getPath()
			+ " arrived=" + Fmt.pos(now) + " left=" + Fmt.pos(fromPos) + " linked_xz=" + linked[0] + "," + linked[1]
			+ " hint=\"memory_write both portals with their dim into places; step out of the portal first\"";
	}

	private Step label(String name) {
		return Steps.run(_ -> {
			state = name;
			markProgress();
		});
	}

	private boolean lit(Minecraft mc) {
		return mc.level.getBlockState(inside).is(Blocks.NETHER_PORTAL);
	}

	/** 蓋框(內含的施工任務) → 走到搆得到框的地方用打火石點 → 門亮了以後人還在框頂就走下來。 */
	private Step buildFlow() {
		Step frame = Steps.seq(Steps.run(_ -> building = true), label("building"), buildFrame(), Steps.run(_ -> {
			building = false;
			built = true;
		}));
		Step light = Steps.seq(label("lighting"), Steps.mapFailure(Steps.retry(LIGHT_TRIES, this::ignite), this::notLit));
		return Steps.seq(
			Steps.defer(() -> built || inner == null ? null : frame),
			Steps.defer(() -> lit(Minecraft.getInstance()) ? null : light),
			Steps.run(_ -> walk().halt()),
			Steps.defer(this::climbDown));
	}

	/** 內含施工任務的進展算到自己頭上；它失敗就照它的原因結束。 */
	private Step buildFrame() {
		Step mirror = _ -> {
			if (inner.progressCount() != innerProgress) {
				innerProgress = inner.progressCount();
				markProgress();
			}
			return Outcome.PENDING;
		};
		return Steps.mapFailure(Steps.during(inner.asStep(), mirror),
			o -> new Outcome(o.kind(), o.code(), "frame not finished: " + o.reason(), o.hint()));
	}

	private Ignite reachable(Minecraft mc) {
		for (Ignite i : ignites) {
			if (Reach.canReach(mc.player, i.block())) return i;
		}
		return null;
	}

	/** 點一次火：走到搆得到任何一個點火位置的地方，用打火石(沒有就用火焰彈)點框朝門裡的那一面，等門亮起來。 */
	private Step ignite() {
		Outcome far = Outcome.unmet(ErrorCode.PATH_BLOCKED, "cannot get within reach of the portal frame at " + Fmt.pos(base));
		Step approach = WalkTo.toward(this, Goals.near(base, 2), base, m -> reachable(m) != null, _ -> far);
		Step strike = Steps.defer(() -> {
			Minecraft mc = Minecraft.getInstance();
			Ignite at = reachable(mc);
			if (at == null) return Steps.result(far);
			if (mc.player.containerMenu != mc.player.inventoryMenu) mc.player.closeContainer();
			return Steps.perform(new UseBlock(agent.guard, agent.hands, at.block(), _ -> lit(Minecraft.getInstance()))
				.holding(Inv.only(Items.FLINT_AND_STEEL), Inv.only(Items.FIRE_CHARGE)).face(at.face()).confirmedWithin(Confirm.PORTAL_LIT));
		});
		return Steps.seq(approach, strike, Steps.run(_ -> markProgress()));
	}

	private Outcome notLit(Outcome o) {
		return switch (o.kind()) {
			case UNMET -> o.code() == ErrorCode.MISSING_MATERIALS
				? Outcome.unmet(ErrorCode.MISSING_TOOL, "no flint_and_steel or fire_charge to light the portal").hint("craft flint_and_steel (iron_ingot + flint)")
				: o;
			case REJECTED -> Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "using the igniter on the frame had no effect");
			case TIMEOUT -> Outcome.timeout(ErrorCode.INVALID_ARGUMENT, "the frame did not light up (blocked interior or incomplete frame)")
				.hint("inspect_area around " + Fmt.pos(base) + "; the 2x3 inside must be empty and all 10 obsidian in place");
			default -> o;
		};
	}

	/** 蓋上框時站到了框頂：放寬墜落高度走下來，免得困在 5 格高的框上。走不下來不算失敗，只在結果裡註明。 */
	private Step climbDown() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player.getY() <= base.getY() + 1.5) return null;
		Step walk = WalkTo.toward(this, Goals.near(base, 3), base, m -> m.player.onGround() && m.player.getY() <= base.getY() + 1.5, _ -> {
			note = " note=\"still on top of the frame; goto the ground nearby\"";
			return Outcome.OK;
		});
		return Steps.seq(Steps.run(_ -> descending = true), label("climbing_down"), walk, Steps.run(_ -> descending = false));
	}

	private boolean crossed(Minecraft mc) {
		return !mc.level.dimension().equals(fromDim);
	}

	private static boolean inPortal(Minecraft mc) {
		return mc.level.getBlockState(mc.player.blockPosition()).is(Blocks.NETHER_PORTAL);
	}

	/** 走進傳送門那一格，放開按鍵站著等換維度；被推出門外(怪物、朋友)就重新走回去。 */
	private Step enterFlow() {
		Step stand = Wait.until(m -> crossed(m) || !inPortal(m)).atMost(STAND_TICKS)
			.orFail(_ -> Outcome.timeout(ErrorCode.TIMEOUT, "stood in the portal for " + STAND_TICKS / 20 + " s without changing dimension")
				.hint("the server may disable the Nether; check portal_cooldown in get_self"));
		Step walk = Steps.guard(
			m -> crossed(m) || inPortal(m) || lit(m) ? Outcome.OK : Outcome.unmet(ErrorCode.NOT_FOUND, "the portal at " + Fmt.pos(inside) + " is gone"),
			WalkTo.toward(this, Goals.at(inside), inside, m -> crossed(m) || inPortal(m),
				_ -> Outcome.unmet(ErrorCode.PATH_BLOCKED, "no path into the portal at " + Fmt.pos(inside))));
		return Steps.loop(() -> {
			Minecraft mc = Minecraft.getInstance();
			if (crossed(mc)) return null;
			return inPortal(mc) ? Steps.seq(label("in_portal"), stand) : Steps.seq(label("walking"), walk);
		});
	}

	private PathRules pathRules() {
		Task child = activeInner();
		if (child != null) return child.policy().path().get();
		return descending ? PathRules.FREE.fallUpTo(DESCEND_FALL) : PathRules.FREE;
	}

	private void onSelfBroke(BlockPos pos, BlockState before) {
		if (building) inner.events().selfBroke(pos, before);
	}

	private void onSelfPlaced(BlockPos pos, BlockState state) {
		if (building) inner.events().selfPlaced(pos, state);
	}
}
