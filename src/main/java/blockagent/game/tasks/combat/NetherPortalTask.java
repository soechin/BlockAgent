package blockagent.game.tasks.combat;


import blockagent.game.scan.Reach;
import blockagent.game.act.Moves;
import blockagent.game.tasks.Task;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import blockagent.core.items.ItemMatcher;
import blockagent.core.portal.PortalPlanner;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Fmt;
import blockagent.game.Inv;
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
	private static final int LIGHT_WAIT_TICKS = 40;
	private static final int LIGHT_TRIES = 3;
	/** 生存模式要在門裡站 4 秒(80 tick)；伺服器慢或剛好卡到怪也多等一點。 */
	private static final int STAND_TICKS = 20 * 15;
	private static final int IDLE_TICKS = 40;

	/** 下框架時暫時放寬的墜落高度(框高 5，站在框頂要能跳下來)。 */
	private static final int DESCEND_FALL = PortalPlanner.HEIGHT + 1;

	private enum Phase {BUILD, LIGHT, DESCEND, WALK_IN, STAND}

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
	// Baritone 尋路執行緒會透過 keeps()、inner() 讀(DEV_RULES §3)
	private volatile Phase phase;
	private int innerProgress;
	private int tries;
	private long litTick = -1;
	private long standSince = -1;
	private int idleTicks;
	private ResourceKey<Level> fromDim;
	private BlockPos fromPos;

	private NetherPortalTask(Agent agent, boolean entering, Task inner, BlockPos base, BlockPos inside, String axis,
							 java.util.Set<BlockPos> keep, java.util.List<Ignite> ignites) {
		super(agent, "portal");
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

	/** 施工階段內含的施工任務；其他階段回 null。Baritone 尋路執行緒會讀 {@code phase}(volatile，DEV_RULES §3)。 */
	private Task activeInner() {
		return phase == Phase.BUILD ? inner : null;
	}

	/** 點火、下框架期間，這格是框架或墊角(規矩不准尋路和脫困拆掉，S4.2k)。 */
	@Override
	public String protectedBlockReason(int x, int y, int z) {
		Task child = activeInner();
		if (child != null) return child.protectedBlockReason(x, y, z);
		return !entering && phase != Phase.BUILD && keep.contains(new BlockPos(x, y, z))
			? "kept by the portal being lit" : null;
	}

	@Override
	public boolean isClearingBlock(int x, int y, int z) {
		Task child = activeInner();
		return child != null && child.isClearingBlock(x, y, z);
	}

	@Override
	public boolean expectsBlockBreak(BlockState before) {
		Task child = activeInner();
		return child != null && child.expectsBlockBreak(before);
	}

	@Override
	public boolean permitsPlacement(Level level, BlockPos pos, Item item) {
		Task child = activeInner();
		return child == null || child.permitsPlacement(level, pos, item);
	}

	@Override
	public boolean forbidsScaffold(int x, int y, int z) {
		Task child = activeInner();
		return child != null && child.forbidsScaffold(x, y, z);
	}

	@Override
	public boolean isPlannedCell(BlockPos pos) {
		Task child = activeInner();
		return child != null && child.isPlannedCell(pos);
	}

	@Override
	public boolean crossesDimensions() {
		return entering;
	}

	@Override
	public boolean moves() {
		return true;
	}

	@Override
	public String describe() {
		if (entering) return "走進地獄傳送門";
		return phase == Phase.BUILD && inner != null ? "蓋地獄傳送門：" + inner.describe() : "點燃地獄傳送門";
	}

	@Override
	public Progress hudProgress() {
		return phase == Phase.BUILD && inner != null ? inner.hudProgress() : null;
	}

	@Override
	public String progress() {
		String state = switch (phase == null ? (entering ? Phase.WALK_IN : Phase.BUILD) : phase) {
			case BUILD -> "building";
			case LIGHT -> "lighting";
			case DESCEND -> "climbing_down";
			case WALK_IN -> "walking";
			case STAND -> "in_portal";
		};
		StringBuilder sb = new StringBuilder("state=").append(state);
		if (phase == Phase.BUILD && inner != null) sb.append(' ').append(inner.progress());
		if (!entering) sb.append(" portal=").append(Fmt.pos(inside)).append(" axis=").append(axis);
		else sb.append(" portal=").append(Fmt.pos(inside));
		return sb.toString();
	}

	@Override
	protected void start(Minecraft mc) {
		fromDim = mc.level.dimension();
		fromPos = mc.player.blockPosition();
		if (entering) {
			phase = Phase.WALK_IN;
			// 進門任務才准尋路穿過傳送門方塊(Bari.applySettings 依 crossesDimensions 決定)
			Bari.applySettings();
			path(new GoalBlock(inside));
			return;
		}
		if (inner == null) {
			phase = Phase.LIGHT;
			return;
		}
		phase = Phase.BUILD;
		Bari.applySettings();
		inner.startChild(mc, fromDim);
		afterInner(mc);
	}

	@Override
	protected void tick(Minecraft mc) {
		switch (phase) {
			case BUILD -> {
				inner.tickChild(mc);
				afterInner(mc);
			}
			case LIGHT -> light(mc);
			case DESCEND -> descend(mc);
			case WALK_IN, STAND -> walkIn(mc);
			default -> {
			}
		}
	}

	/** 內含施工任務的進展算到自己頭上；它結束時接著點火，失敗就照它的原因結束。 */
	private void afterInner(Minecraft mc) {
		if (inner.progressCount() != innerProgress) {
			innerProgress = inner.progressCount();
			markProgress();
		}
		if (inner.running()) return;
		if (inner.status() != Status.DONE) {
			fail(inner.failCode() == null ? ErrorCode.INTERRUPTED : inner.failCode(),
				"frame not finished: " + (inner.failReason() == null ? "stopped" : inner.failReason()), inner.failHint());
			return;
		}
		try {
			inner.stopChild(mc);
		} catch (RuntimeException ignored) {
			// 收尾失敗不影響接著點火
		}
		phase = Phase.LIGHT;
		markProgress();
		// 施工的設定(不准挖放、鷹架)換回一般設定
		Bari.applySettings();
	}

	private void light(Minecraft mc) {
		BlockState here = mc.level.getBlockState(inside);
		if (here.is(Blocks.NETHER_PORTAL)) {
			Bari.stopAll();
			if (mc.player.getY() > base.getY() + 1.5) {
				// 蓋上框時站到了框頂：放寬墜落高度走下來，免得困在 5 格高的框上
				phase = Phase.DESCEND;
				idleTicks = 0;
				markProgress();
				Bari.applySettings();
				path(new GoalNear(base, 3));
				return;
			}
			finishLit("");
			return;
		}
		if (litTick >= 0) {
			if (agent.tick() - litTick < LIGHT_WAIT_TICKS) return;
			if (++tries >= LIGHT_TRIES) {
				fail(ErrorCode.INVALID_ARGUMENT, "the frame did not light up (blocked interior or incomplete frame)",
					"inspect_area around " + Fmt.pos(base) + "; the 2x3 inside must be empty and all 10 obsidian in place");
				return;
			}
			litTick = -1;
		}
		var p = mc.player;
		Ignite at = null;
		for (Ignite i : ignites) {
			if (Reach.canReach(p, i.block())) {
				at = i;
				break;
			}
		}
		if (at == null) {
			if (!Bari.isWalking()) {
				if (++idleTicks > IDLE_TICKS) {
					fail(ErrorCode.PATH_BLOCKED, "cannot get within reach of the portal frame at " + Fmt.pos(base));
					return;
				}
				path(new GoalNear(base, 2));
			} else {
				idleTicks = 0;
			}
			return;
		}
		Bari.stopAll();
		Item igniter = Inv.countWithOffhand(p, Items.FLINT_AND_STEEL, ItemMatcher.ANY) > 0 ? Items.FLINT_AND_STEEL : Items.FIRE_CHARGE;
		if (Inv.countWithOffhand(p, igniter, ItemMatcher.ANY) == 0) {
			fail(ErrorCode.MISSING_TOOL, "no flint_and_steel or fire_charge to light the portal", "craft flint_and_steel (iron_ingot + flint)");
			return;
		}
		if (p.containerMenu != p.inventoryMenu) p.closeContainer();
		if (!Inv.selectBestInHand(mc, igniter, ItemMatcher.ANY)) {
			fail(ErrorCode.INVALID_ARGUMENT, "could not take " + Inv.id(igniter) + " into the hand");
			return;
		}
		long mark = agent.guard.blockMark();
		var r = Moves.useOnWithShieldBypass(mc, at.block(), at.face());
		var blocked = agent.guard.blockedAfter(mark);
		if (blocked != null) {
			fail(blocked.code(), blocked.reason(), blocked.hint());
			return;
		}
		if (!r.consumesAction()) {
			fail(ErrorCode.INVALID_ARGUMENT, "using " + Inv.id(igniter) + " on the frame had no effect");
			return;
		}
		litTick = agent.tick();
		markProgress();
	}

	private void descend(Minecraft mc) {
		var p = mc.player;
		if (p.onGround() && p.getY() <= base.getY() + 1.5) {
			finishLit("");
			return;
		}
		if (!Bari.isWalking()) {
			if (++idleTicks > IDLE_TICKS) {
				finishLit(" note=\"still on top of the frame; goto the ground nearby\"");
				return;
			}
			path(new GoalNear(base, 3));
		} else {
			idleTicks = 0;
		}
	}

	private void finishLit(String note) {
		done("portal=" + Fmt.pos(inside) + " axis=" + axis + " lit=true" + note);
	}

	private void walkIn(Minecraft mc) {
		if (!mc.level.dimension().equals(fromDim)) {
			Bari.stopAll();
			BlockPos now = mc.player.blockPosition();
			// 抵達點在原本維度的對應座標(地獄乘 8、主世界除以 8)，方便記下兩邊的門
			int[] linked = PortalPlanner.linkedXZ(now.getX(), now.getZ(), !mc.level.dimension().equals(Level.NETHER));
			done("from=" + fromDim.identifier().getPath() + " dim=" + mc.level.dimension().identifier().getPath()
				+ " arrived=" + Fmt.pos(now) + " left=" + Fmt.pos(fromPos) + " linked_xz=" + linked[0] + "," + linked[1]
				+ " hint=\"memory_write both portals with their dim into places; step out of the portal first\"");
			return;
		}
		if (mc.level.getBlockState(mc.player.blockPosition()).is(Blocks.NETHER_PORTAL)) {
			if (phase != Phase.STAND) {
				phase = Phase.STAND;
				standSince = agent.tick();
				Bari.stopAll();
				markProgress();
			}
			if (agent.tick() - standSince > STAND_TICKS) {
				fail(ErrorCode.TIMEOUT, "stood in the portal for " + STAND_TICKS / 20 + " s without changing dimension",
					"the server may disable the Nether; check portal_cooldown in get_self");
			}
			return;
		}
		if (phase == Phase.STAND) {
			// 被推出門外(怪物、朋友)：重新走回去
			phase = Phase.WALK_IN;
			path(new GoalBlock(inside));
			return;
		}
		if (!mc.level.getBlockState(inside).is(Blocks.NETHER_PORTAL)) {
			fail(ErrorCode.NOT_FOUND, "the portal at " + Fmt.pos(inside) + " is gone");
			return;
		}
		trackApproach(mc, inside);
		if (!Bari.isWalking()) {
			if (++idleTicks > IDLE_TICKS) fail(ErrorCode.PATH_BLOCKED, "no path into the portal at " + Fmt.pos(inside));
		} else {
			idleTicks = 0;
		}
	}

	@Override
	protected void onStop(Minecraft mc) {
		if (phase == Phase.BUILD && inner != null) inner.stopChild(mc);
		else Bari.stopAll();
	}

	@Override
	protected void onSuspend(Minecraft mc) {
		if (phase == Phase.BUILD && inner != null) {
			inner.suspendChild(mc);
		} else {
			Bari.stopAll();
		}
	}

	@Override
	protected void onResume(Minecraft mc) {
		if (phase == Phase.BUILD && inner != null) {
			inner.resumeChild(mc);
			return;
		}
		if (phase == Phase.STAND) phase = Phase.WALK_IN;
		super.onResume(mc);
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		if (litTick >= 0) litTick += pausedTicks;
		if (standSince >= 0) standSince += pausedTicks;
		if (inner != null) {
			inner.shiftChildTimers(pausedTicks);
		}
	}

	@Override
	public void adjustBaritone(baritone.api.Settings s) {
		if (phase == Phase.BUILD && inner != null) inner.adjustBaritone(s);
		else if (phase == Phase.DESCEND) s.maxFallHeightNoWater.value = Math.max(s.maxFallHeightNoWater.value, DESCEND_FALL);
	}

	@Override
	public void onSelfBroke(BlockPos pos, BlockState before) {
		if (phase == Phase.BUILD && inner != null) inner.onSelfBroke(pos, before);
	}

	@Override
	public void onSelfPlaced(BlockPos pos, BlockState state) {
		if (phase == Phase.BUILD && inner != null) inner.onSelfPlaced(pos, state);
	}
}
