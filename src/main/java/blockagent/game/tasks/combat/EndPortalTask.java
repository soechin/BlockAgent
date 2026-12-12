package blockagent.game.tasks.combat;


import blockagent.game.step.Kit;
import blockagent.game.world.TaskPolicy;
import blockagent.game.Inv;
import blockagent.core.result.Outcome;
import blockagent.game.act.UseBlock;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkTo;
import net.minecraft.resources.ResourceKey;
import blockagent.game.nav.Goals;
import blockagent.game.act.Body;
import blockagent.game.scan.Reach;
import blockagent.game.act.Moves;
import blockagent.game.tasks.Task;
import blockagent.core.portal.EndPortalPlanner;
import blockagent.game.Fmt;
import blockagent.core.result.ErrorCode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.WinScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EndPortalFrameBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;


/**
 * 終界傳送門：
 * <ul>
 *   <li>fill：一格一格把終界之眼嵌進空的門框，構不到就走近；12 顆都嵌好後等門亮起來。</li>
 *   <li>enter：Baritone 不會走進終界門方塊，所以走到門邊後放開 Baritone，面向門心按住前進加跳，掉進門裡換到終界。</li>
 * </ul>
 */
public final class EndPortalTask extends Task {
	/** 填終界傳送門框的終界之眼；工具的事前檢查讀同一個。 */
	public static final Item EYE = Items.ENDER_EYE;
	/** 12 顆都嵌好後，伺服器把門心換成傳送門方塊最多等這麼久(2 秒)。 */
	private static final int LIGHT_TICKS = 40;
	/** 按住前進多久還沒換維度就放棄。 */
	private static final int STEP_TICKS = 100;
	/** 離門心水平這麼近就開始自己走最後一步(門框在 2 格外，再外面一格是 3)。 */
	private static final double STEP_RANGE = 3.6;

	private final boolean entering;
	private final BlockPos center;
	private String state;
	private int filled;
	private ResourceKey<Level> fromDim;
	private BlockPos fromPos;

	private EndPortalTask(Kit kit, boolean entering, BlockPos center) {
		super(kit, "portal");
		this.entering = entering;
		this.center = center.immutable();
	}

	/** 把眼睛嵌進以 center 為門心的那一圈門框。 */
	public static EndPortalTask fill(Kit kit, BlockPos center) {
		return new EndPortalTask(kit, false, center);
	}

	/** 走進以 center 為門心的終界門。 */
	public static EndPortalTask enter(Kit kit, BlockPos center) {
		return new EndPortalTask(kit, true, center);
	}

	@Override
	protected TaskPolicy.Builder declare() {
		return super.declare().onFoot().crossesDimensions(entering);
	}

	@Override
	public String describe() {
		return entering ? "走進終界傳送門" : "嵌終界之眼";
	}

	@Override
	public String progress() {
		return "state=" + state + " portal=" + Fmt.pos(center) + (entering ? "" : " eyes=" + eyes() + "/" + EndPortalPlanner.FRAMES);
	}

	@Override
	protected void start(Minecraft mc) {
		fromDim = mc.level.dimension();
		fromPos = mc.player.blockPosition();
		state = entering ? "walking" : "filling";
	}

	@Override
	protected Step flow(Minecraft mc) {
		return entering ? enterFlow() : fillFlow();
	}

	@Override
	protected String result(Minecraft mc) {
		if (!entering) {
			return "portal=" + Fmt.pos(center) + " eyes=" + EndPortalPlanner.FRAMES + "/" + EndPortalPlanner.FRAMES + " filled=" + filled
				+ " lit=true hint=\"memory_write the end portal position into places; portal action=enter to go to the End\"";
		}
		String hint = fromDim.equals(Level.END)
			? "returned to the overworld through the exit portal"
			: "the only way back is the exit portal that appears after the ender dragon dies";
		return "from=" + fromDim.identifier().getPath() + " dim=" + mc.level.dimension().identifier().getPath()
			+ " arrived=" + Fmt.pos(mc.player.blockPosition()) + " left=" + Fmt.pos(fromPos) + " hint=\"" + hint + "\"";
	}

	private Step label(String name) {
		return Steps.run(_ -> {
			state = name;
			markProgress();
		});
	}

	private static boolean hasEye(BlockState st) {
		return st.is(Blocks.END_PORTAL_FRAME) && st.getValue(EndPortalFrameBlock.HAS_EYE);
	}

	/** 一格一格嵌：走到搆得到最近那個空門框的地方、嵌一顆；都嵌好後等門亮起來。 */
	private Step fillFlow() {
		Step light = Wait.until(m -> m.level.getBlockState(center).is(Blocks.END_PORTAL)).atMost(LIGHT_TICKS)
			.orFail(_ -> Outcome.timeout(ErrorCode.INVALID_ARGUMENT, "all 12 frames have eyes but the portal did not light")
				.hint("the frames must all face inward (placed from inside the ring)"));
		return Steps.seq(Steps.loop(this::nextFrame), label("lighting"), light);
	}

	private Step nextFrame() {
		Minecraft mc = Minecraft.getInstance();
		BlockPos next = nextEmpty(mc);
		if (next == null) return null;
		Step approach = WalkTo.toward(this, Goals.near(next, 2), next, m -> Reach.canReach(m.player, next),
			_ -> Outcome.unmet(ErrorCode.PATH_BLOCKED, "cannot get within reach of the frame at " + Fmt.pos(next))
				.hint("goto next to the portal frames, then portal action=fill again"));
		UseBlock insert = new UseBlock(kit.guard, kit.tracker, kit.hands, next, EndPortalTask::hasEye).holding(Inv.only(EYE)).face(Direction.UP);
		Step set = Steps.mapFailure(Steps.perform(insert), o -> switch (o.kind()) {
			case UNMET -> o.code() == ErrorCode.MISSING_MATERIALS
				? Outcome.unmet(ErrorCode.MISSING_MATERIALS, "ran out of ender eyes with " + eyes() + "/" + EndPortalPlanner.FRAMES + " frames filled")
					.hint("craft ender_eye (ender_pearl + blaze_powder)")
				: o;
			case REJECTED, TIMEOUT -> new Outcome(o.kind(), ErrorCode.INVALID_ARGUMENT, "the frame at " + Fmt.pos(next) + " did not take the eye", o.hint());
			default -> o;
		});
		return Steps.seq(approach, set, Steps.run(_ -> {
			filled++;
			markProgress();
		}));
	}

	/**
	 * Baritone 不會走進終界門方塊：走到門邊後面向門心按住前進加跳，從地上跳上門框、再往前掉進門裡。
	 * 被打斷後回來還沒換維度就重新走到門邊。
	 */
	private Step enterFlow() {
		Step walk = Steps.guard(
			m -> m.level.getBlockState(center).is(Blocks.END_PORTAL) ? Outcome.OK : Outcome.unmet(ErrorCode.NOT_FOUND, "the end portal at " + Fmt.pos(center) + " is gone"),
			WalkTo.toward(this, Goals.near(center.above(), 3), center, this::nearEdge,
				_ -> Outcome.unmet(ErrorCode.PATH_BLOCKED, "no path next to the end portal at " + Fmt.pos(center))));
		Step step = Steps.within(STEP_TICKS, this::stepIn,
			_ -> Outcome.timeout(ErrorCode.TIMEOUT, "stepped toward the end portal for " + STEP_TICKS / 20 + " s without changing dimension")
				.hint("goto next to the portal frames and try again"));
		return Steps.defer(() -> crossed(Minecraft.getInstance()) ? null : Steps.seq(label("walking"), walk, label("stepping_in"), step));
	}

	private boolean crossed(Minecraft mc) {
		return !mc.level.dimension().equals(fromDim);
	}

	/** 首次進終界出口出現通關畫面時自動關閉以返回主世界。 */
	private Outcome stepIn(Minecraft mc) {
		if (mc.gui.screen() instanceof WinScreen win) {
			win.onClose();
			return Outcome.PENDING;
		}
		if (crossed(mc)) return Outcome.OK;
		Moves.lookAtWithPitch(mc.player, Vec3.atCenterOf(center), 0f);
		kit.body.press(Body.Key.FORWARD);
		kit.body.press(Body.Key.JUMP);
		return Outcome.PENDING;
	}

	private int eyes() {
		var level = Minecraft.getInstance().level;
		if (level == null) return 0;
		int n = 0;
		for (var c : EndPortalPlanner.ring(center.getX(), center.getY(), center.getZ())) {
			BlockState st = level.getBlockState(new BlockPos(c.x(), c.y(), c.z()));
			if (hasEye(st)) n++;
		}
		return n;
	}

	/** 離自己最近、還沒有眼睛的門框；都有了回傳 null。 */
	private BlockPos nextEmpty(Minecraft mc) {
		BlockPos best = null;
		double bestDist = Double.MAX_VALUE;
		Vec3 eye = mc.player.getEyePosition();
		for (var c : EndPortalPlanner.ring(center.getX(), center.getY(), center.getZ())) {
			BlockPos q = new BlockPos(c.x(), c.y(), c.z());
			BlockState st = mc.level.getBlockState(q);
			if (!st.is(Blocks.END_PORTAL_FRAME) || hasEye(st)) continue;
			double d = Vec3.atCenterOf(q).distanceToSqr(eye);
			if (d < bestDist) {
				bestDist = d;
				best = q;
			}
		}
		return best;
	}

	private boolean nearEdge(Minecraft mc) {
		Vec3 me = mc.player.position();
		double h = Math.hypot(me.x - (center.getX() + 0.5), me.z - (center.getZ() + 0.5));
		return h <= STEP_RANGE && me.y >= center.getY() - 0.1 && me.y <= center.getY() + 1.5;
	}
}
