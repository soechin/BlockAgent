package blockagent.game.tasks.combat;


import blockagent.game.step.Kit;
import blockagent.core.result.Outcome;
import blockagent.game.Inv;
import blockagent.game.act.Confirm;
import blockagent.game.act.UseItem;
import blockagent.game.step.Step;
import blockagent.game.step.Steps;
import blockagent.game.step.Wait;
import blockagent.game.step.WalkToEntity;
import blockagent.game.nav.Goals;
import blockagent.game.tasks.Task;
import blockagent.core.portal.EyeTrack;
import blockagent.core.portal.PortalPlanner;
import blockagent.game.Fmt;
import blockagent.core.result.ErrorCode;
import blockagent.core.result.Kv;
import blockagent.game.scan.Sense;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.EyeOfEnder;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.Set;

/**
 * 丟出終界之眼並跟著它飛：記下生成點與最後的位置，回報水平方向、有沒有往下鑽、
 * 落地後是掉在地上還是碎掉，掉在附近就走過去撿回來；跟上一次丟擲交叉估計要塞位置。
 * 原版在找不到要塞的維度(地獄、終界)不會丟出去，也不扣眼睛。
 */
public final class EyeThrowTask extends Task {
	/** 丟出去找要塞的終界之眼；工具的事前檢查讀同一個。 */
	public static final Item EYE = Items.ENDER_EYE;
	/** 眼睛原版飛 80 tick；多留一點給封包延遲。 */
	private static final int FLIGHT_TICKS = 120;
	/** 眼睛消失後多久內看掉落物。 */
	private static final int LAND_TICKS = 10;
	/** 掉落物在這麼近(水平)、高低差這麼小才去撿。 */
	private static final double PICKUP_RANGE = 16;
	private static final double PICKUP_DY = 4;
	private static final int PICKUP_TICKS = 200;
	/** 掉落物從半空中掉下來，最多等這麼久(2 秒)讓它落地再決定撿不撿。 */
	private static final int SETTLE_TICKS = 40;

	private String state = "throw";
	private final Set<Integer> existing = new HashSet<>();
	private EyeOfEnder eye;
	private Vec3 from;
	private Vec3 last;
	private ItemEntity drop;
	private int eyesBefore;
	/** 眼睛的下場(shattered / dropped / picked_up)；還沒有結果是 null。 */
	private String fate;

	public EyeThrowTask(Kit kit) {
		super(kit, "use_item");
		this.timeoutTicks = 20 * 20;
	}

	@Override
	public String describe() {
		return "丟終界之眼";
	}

	@Override
	public String progress() {
		return "state=" + state;
	}

	@Override
	protected void start(Minecraft mc) {
		for (EyeOfEnder e : Sense.now(mc).around(EyeOfEnder.class, 64, _ -> true)) existing.add(e.getId());
		eyesBefore = Inv.countWithOffhand(mc.player, EYE);
	}

	/**
	 * 丟出去 → 跟著它飛到消失 → 看它掉在地上還是碎掉 → 掉在附近就走過去撿。
	 * 被打斷後回來：已經丟出去就不再丟，照眼睛與掉落物當下的狀態接著做。
	 */
	@Override
	protected Step flow(Minecraft mc) {
		UseItem toss = new UseItem(kit.hands, Inv.only(EYE), Confirm.EYE_THROWN, this::spotted).guardedBy(kit.guard);
		Step thrown = Steps.defer(() -> from != null ? null : Steps.mapFailure(Steps.perform(toss), EyeThrowTask::notThrown));
		Step flight = Wait.until(_ -> {
			if (!eye.isRemoved()) last = eye.position();
			return eye.isRemoved();
		}).atMost(FLIGHT_TICKS);
		Step land = Wait.until(m -> {
			drop = nearbyEye(m, last, 2.5);
			return drop != null;
		}).atMost(LAND_TICKS);
		Step rest = Steps.seq(label("flight"), flight, label("land"), land, Steps.defer(this::afterLanding));
		return Steps.seq(thrown, Steps.defer(() -> fate != null ? null : rest));
	}

	private Step label(String name) {
		return Steps.run(_ -> {
			state = name;
			markProgress();
		});
	}

	/** 這次丟出來的眼睛出現了沒(出現時記下起點)。 */
	private boolean spotted(Minecraft mc) {
		for (EyeOfEnder e : Sense.now(mc).around(EyeOfEnder.class, 3, _ -> true)) {
			if (existing.contains(e.getId())) continue;
			eye = e;
			from = e.position();
			last = from;
			return true;
		}
		return false;
	}

	private static Outcome notThrown(Outcome o) {
		return switch (o.kind()) {
			// 原版視線正對終界門框時不丟，留給嵌眼睛
			case REJECTED -> Outcome.rejected(ErrorCode.INVALID_ARGUMENT, "looking at an end portal frame; the eye was not thrown")
				.hint("pass the frame's x,y,z to insert the eye, or portal action=fill");
			case TIMEOUT -> Outcome.timeout(ErrorCode.NOT_FOUND, "no stronghold for the eye to fly to in this dimension; the eye was not used")
				.hint("throw ender eyes in the overworld");
			default -> o;
		};
	}

	/** 眼睛消失後：沒有掉落物就是碎了；有就等它落地，掉在附近才走過去撿。 */
	private Step afterLanding() {
		if (drop == null) return Steps.run(_ -> fate = "shattered");
		Step settle = Wait.until(_ -> drop.isRemoved() || drop.onGround()).atMost(SETTLE_TICKS);
		Step fetch = Steps.defer(() -> {
			Minecraft mc = Minecraft.getInstance();
			Vec3 me = mc.player.position();
			Vec3 at = drop.position();
			boolean near = Math.hypot(at.x - me.x, at.z - me.z) <= PICKUP_RANGE && Math.abs(at.y - me.y) <= PICKUP_DY;
			if (drop.isRemoved() || !near) return null;
			Step walk = new WalkToEntity(this, drop, _ -> false, _ -> Outcome.OK).goal(at0 -> Goals.near(at0, 0), 1);
			return Steps.seq(label("pickup"), Steps.within(PICKUP_TICKS, walk, _ -> Outcome.OK));
		});
		return Steps.seq(label("settle"), settle, fetch, Steps.run(m -> fate = drop.isRemoved() && pickedUp(m) ? "picked_up" : "dropped"));
	}

	private boolean pickedUp(Minecraft mc) {
		return Inv.countWithOffhand(mc.player, EYE) >= eyesBefore;
	}

	private ItemEntity nearbyEye(Minecraft mc, Vec3 at, double r) {
		for (ItemEntity it : Sense.now(mc).in(ItemEntity.class, new AABB(at, at).inflate(r), _ -> true)) {
			if (it.getItem().is(EYE)) return it;
		}
		return null;
	}

	/** 結果：方向、終點、有沒有往下鑽、眼睛下場，以及第二次丟擲的建議點或要塞估計位置。 */
	@Override
	protected String result(Minecraft mc) {
		Kv kv = Kv.of().put("item", "ender_eye").put("from", Fmt.pos(BlockPos.containing(from))).put("end", Fmt.pos(BlockPos.containing(last)));
		boolean dove = EyeTrack.dove(from.y, last.y);
		double bearing = EyeTrack.bearing(from.x, from.z, last.x, last.z);
		if (!Double.isNaN(bearing)) kv.put("dir", EyeTrack.compass(bearing)).put("bearing", (int) Math.round(bearing) % 360);
		kv.put("dove", dove).put("outcome", fate);
		boolean overworld = mc.level.dimension().equals(Level.OVERWORLD);
		String hint;
		if (dove) {
			hint = "the stronghold is right here; find_blocks type=end_portal_frame, then goto the frames";
		} else if (Double.isNaN(bearing)) {
			hint = "the eye barely moved; throw again a few blocks away";
		} else {
			var now = new EyeTrack.Throw(from.x, from.z, bearing);
			var prev = overworld ? kit.carry.lastEyeThrow : null;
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
			if (overworld) kit.carry.lastEyeThrow = rejection == EyeTrack.Rejection.BEHIND_START ? null : now;
		}
		return kv.quoted("hint", hint).toString();
	}
}
