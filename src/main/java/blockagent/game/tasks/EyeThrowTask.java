package blockagent.game.tasks;

import baritone.api.pathing.goals.GoalNear;
import blockagent.core.EyeTrack;
import blockagent.core.PortalPlanner;
import blockagent.game.Agent;
import blockagent.game.Bari;
import blockagent.game.Fmt;
import blockagent.mcp.ErrorCode;
import blockagent.mcp.Kv;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.EyeOfEnder;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.Set;

/**
 * 丟出終界之眼並跟著它飛(docs/SPEC.md S4.2m)：記下生成點與最後的位置，回報水平方向、有沒有往下鑽、
 * 落地後是掉在地上還是碎掉，掉在附近就走過去撿回來；跟上一次丟擲交叉估計要塞位置。
 * 原版在找不到要塞的維度(地獄、終界)不會丟出去，也不扣眼睛。
 */
public final class EyeThrowTask extends Task {
	/** 丟出後多久還沒看到眼睛就當成這個維度沒有要塞。 */
	private static final int SPAWN_TICKS = 20;
	/** 眼睛原版飛 80 tick；多留一點給封包延遲。 */
	private static final int FLIGHT_TICKS = 120;
	/** 眼睛消失後多久內看掉落物。 */
	private static final int LAND_TICKS = 10;
	/** 掉落物在這麼近(水平)、高低差這麼小才去撿。 */
	private static final double PICKUP_RANGE = 16;
	private static final double PICKUP_DY = 4;
	private static final int PICKUP_TICKS = 200;

	private enum Phase {SPAWN, FLIGHT, LAND, SETTLE, PICKUP}

	private Phase phase = Phase.SPAWN;
	private final Set<Integer> existing = new HashSet<>();
	private EyeOfEnder eye;
	private Vec3 from;
	private Vec3 last;
	private long phaseTick;
	private ItemEntity drop;
	private int eyesBefore;

	public EyeThrowTask(Agent agent) {
		super(agent, "use_item");
		this.timeoutTicks = 20 * 20;
	}

	@Override
	public String describe() {
		return "丟終界之眼";
	}

	@Override
	public String progress() {
		return "state=" + phase.name().toLowerCase(java.util.Locale.ROOT);
	}

	@Override
	public boolean moves() {
		return phase == Phase.PICKUP;
	}

	@Override
	protected void start(Minecraft mc) {
		for (EyeOfEnder e : mc.level.getEntitiesOfClass(EyeOfEnder.class, mc.player.getBoundingBox().inflate(64))) existing.add(e.getId());
		eyesBefore = blockagent.game.Inv.countWithOffhand(mc.player, Items.ENDER_EYE);
		long mark = agent.guard.blockMark();
		var r = mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
		var blocked = agent.guard.blockedAfter(mark);
		if (blocked != null) {
			fail(blocked.code(), blocked.reason(), blocked.hint());
			return;
		}
		if (!r.consumesAction()) {
			// 原版視線正對終界門框時不丟，留給嵌眼睛
			fail(ErrorCode.INVALID_ARGUMENT, "looking at an end portal frame; the eye was not thrown",
				"pass the frame's x,y,z to insert the eye, or portal action=fill");
			return;
		}
		mc.player.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, true);
		phaseTick = agent.tick();
	}

	@Override
	protected void tick(Minecraft mc) {
		switch (phase) {
			case SPAWN -> spawn(mc);
			case FLIGHT -> flight();
			case LAND -> land(mc);
			case SETTLE -> settle(mc);
			case PICKUP -> pickup(mc);
		}
	}

	private void spawn(Minecraft mc) {
		for (EyeOfEnder e : mc.level.getEntitiesOfClass(EyeOfEnder.class, mc.player.getBoundingBox().inflate(3))) {
			if (existing.contains(e.getId())) continue;
			eye = e;
			from = e.position();
			last = from;
			enter(Phase.FLIGHT);
			return;
		}
		if (agent.tick() - phaseTick > SPAWN_TICKS) {
			fail(ErrorCode.NOT_FOUND, "no stronghold for the eye to fly to in this dimension; the eye was not used",
				"throw ender eyes in the overworld");
		}
	}

	private void flight() {
		if (!eye.isRemoved()) {
			last = eye.position();
			if (agent.tick() - phaseTick <= FLIGHT_TICKS) return;
		}
		enter(Phase.LAND);
	}

	private void land(Minecraft mc) {
		ItemEntity it = nearbyEye(mc, last, 2.5);
		if (it != null) {
			drop = it;
			enter(Phase.SETTLE);
			return;
		}
		if (agent.tick() - phaseTick > LAND_TICKS) finish(mc, "shattered");
	}

	/** 掉落物從半空中掉下來，等它落地(最多 2 秒)再決定撿不撿。 */
	private void settle(Minecraft mc) {
		if (drop.isRemoved()) {
			finish(mc, pickedUp(mc) ? "picked_up" : "dropped");
			return;
		}
		if (!drop.onGround() && agent.tick() - phaseTick < 40) return;
		Vec3 me = mc.player.position();
		Vec3 at = drop.position();
		double h = Math.hypot(at.x - me.x, at.z - me.z);
		if (h > PICKUP_RANGE || Math.abs(at.y - me.y) > PICKUP_DY) {
			finish(mc, "dropped");
			return;
		}
		enter(Phase.PICKUP);
		path(new GoalNear(drop.blockPosition(), 0));
	}

	private void pickup(Minecraft mc) {
		if (drop.isRemoved()) {
			Bari.stopAll();
			finish(mc, pickedUp(mc) ? "picked_up" : "dropped");
			return;
		}
		if (agent.tick() - phaseTick > PICKUP_TICKS) {
			Bari.stopAll();
			finish(mc, "dropped");
			return;
		}
		var b = Bari.b();
		if (!b.getCustomGoalProcess().isActive() && !b.getPathingBehavior().isPathing()) path(new GoalNear(drop.blockPosition(), 0));
	}

	private boolean pickedUp(Minecraft mc) {
		return blockagent.game.Inv.countWithOffhand(mc.player, Items.ENDER_EYE) >= eyesBefore;
	}

	private ItemEntity nearbyEye(Minecraft mc, Vec3 at, double r) {
		for (ItemEntity it : mc.level.getEntitiesOfClass(ItemEntity.class, new AABB(at, at).inflate(r))) {
			if (it.getItem().is(Items.ENDER_EYE)) return it;
		}
		return null;
	}

	private void enter(Phase next) {
		phase = next;
		phaseTick = agent.tick();
		markProgress();
	}

	/** 結果：方向、終點、有沒有往下鑽、眼睛下場，以及第二次丟擲的建議點或要塞估計位置。 */
	private void finish(Minecraft mc, String outcome) {
		Kv kv = Kv.of().put("item", "ender_eye").put("from", Fmt.pos(BlockPos.containing(from))).put("end", Fmt.pos(BlockPos.containing(last)));
		boolean dove = EyeTrack.dove(from.y, last.y);
		double bearing = EyeTrack.bearing(from.x, from.z, last.x, last.z);
		if (!Double.isNaN(bearing)) kv.put("dir", EyeTrack.compass(bearing)).put("bearing", (int) Math.round(bearing) % 360);
		kv.put("dove", dove).put("outcome", outcome);
		boolean overworld = mc.level.dimension().equals(Level.OVERWORLD);
		String hint;
		if (dove) {
			hint = "the stronghold is right here; find_blocks type=end_portal_frame, then goto the frames";
		} else if (Double.isNaN(bearing)) {
			hint = "the eye barely moved; throw again a few blocks away";
		} else {
			var now = new EyeTrack.Throw(from.x, from.z, bearing);
			var prev = overworld ? agent.lastEyeThrow : null;
			var crossing = prev == null ? null : EyeTrack.intersect(prev, now);
			var rejection = crossing == null ? null : crossing.rejection();
			if (crossing != null && rejection == null) {
				int[] nether = PortalPlanner.linkedXZ(crossing.x(), crossing.z(), true);
				kv.put("est", crossing.x() + "," + crossing.z()).put("est_nether", nether[0] + "," + nether[1]);
				hint = "memory_write est and est_nether into places, travel takes a while; goto est (or via the nether to est_nether) and throw again there";
			} else if (rejection == EyeTrack.Rejection.BEHIND_START) {
				kv.put("no_est", "behind_start");
				hint = "the readings may point to different strongholds; advance along the latest bearing and throw again for a fresh baseline";
			} else {
				boolean smallAngle = rejection == EyeTrack.Rejection.SMALL_ANGLE;
				int[] side = smallAngle ? EyeTrack.longerSide(prev, now) : EyeTrack.side(now, EyeTrack.SIDE_DIST);
				if (rejection != null) kv.put("no_est", smallAngle ? "angle_under_1_deg" : "baseline_under_64");
				kv.put("side", side[0] + "," + side[1]);
				hint = smallAngle
					? "use the longer side baseline, or first travel toward the latest bearing if the stronghold is far"
					: "goto side and throw again to try triangulating the stronghold";
			}
			if (overworld) agent.lastEyeThrow = rejection == EyeTrack.Rejection.BEHIND_START ? null : now;
		}
		done(kv.quoted("hint", hint).toString());
	}

	@Override
	protected void onStop(Minecraft mc) {
		Bari.stopAll();
	}

	@Override
	protected void onResume(Minecraft mc) {
		if (phase == Phase.PICKUP && drop != null && !drop.isRemoved()) path(new GoalNear(drop.blockPosition(), 0));
	}

	@Override
	protected void onShiftTimers(long pausedTicks) {
		phaseTick += pausedTicks;
	}
}
