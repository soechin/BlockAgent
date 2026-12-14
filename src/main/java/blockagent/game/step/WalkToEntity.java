package blockagent.game.step;

import blockagent.core.nav.Goal;
import blockagent.core.result.Outcome;
import blockagent.game.nav.Goals;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;

/**
 * 走到一個會動的生物或載具旁邊：牠換了位置、或導航停下時重新設目標，一直跟到 {@code arrived} 成立。
 * 牠不見了(死掉、離開載入範圍)就以 {@code gone} 的結果失敗；走不到時不自己放棄，由任務的時限與脫困反射處理。
 */
public final class WalkToEntity implements Step {
	/** 重新設目標的最短間隔：生物每 tick 都在動，每 5 tick(四分之一秒)才重算一次路，免得導航一直重新起步。 */
	private static final int REPATH_INTERVAL = 5;
	/** 追擊會動的目標時，導航停下又沒到、持續這麼多 tick(2 秒)仍走不到才宣告失敗。 */
	private static final int UNREACHABLE_LIMIT_TICKS = 40;

	private final StepHost host;
	private final Entity target;
	private final Predicate<Minecraft> arrived;
	private final Function<Minecraft, Outcome> gone;
	private double tolerance;
	private int repathTicks = REPATH_INTERVAL;
	private Function<BlockPos, Goal> goal = at -> Goals.near(at, 1);
	private Function<Minecraft, Outcome> unreachable;
	private BlockPos destination;
	private int idle;
	private int sinceRepath = Integer.MAX_VALUE / 2;

	public WalkToEntity(StepHost host, Entity target, Predicate<Minecraft> arrived, Function<Minecraft, Outcome> gone) {
		this.host = host;
		this.target = target;
		this.arrived = arrived;
		this.gone = gone;
	}

	/** 目標離上次設的目的地超過 {@code blocks} 格才換目的地(一群會走動的動物：免得每次重設都打斷走路)。 */
	public WalkToEntity retargetBeyond(double blocks) {
		this.tolerance = blocks;
		return this;
	}

	/** 交給導航的目標怎麼從牠所在的那一格算出來(預設是牠旁邊 1 格內)；至少隔 {@code everyTicks} 才重設一次。 */
	public WalkToEntity goal(Function<BlockPos, Goal> goal, int everyTicks) {
		this.goal = goal;
		this.repathTicks = everyTicks;
		return this;
	}

	/** 導航停下又沒到、持續 {@link #UNREACHABLE_LIMIT_TICKS} 就以 {@code outcome} 失敗；沒指定就一直試。 */
	public WalkToEntity unreachable(Function<Minecraft, Outcome> outcome) {
		this.unreachable = outcome;
		return this;
	}

	/** 目標還在客戶端的世界裡而且活著。 */
	public static boolean present(Minecraft mc, Entity target) {
		return mc.level.getEntity(target.getId()) == target && target.isAlive();
	}

	@Override
	public Outcome tick(Minecraft mc) {
		if (!present(mc, target)) {
			halt();
			return gone.apply(mc);
		}
		if (arrived.test(mc)) {
			halt();
			return Outcome.OK;
		}
		BlockPos at = target.blockPosition();
		if (destination == null) host.resetApproach();
		else host.trackApproach(mc, at);
		if (host.walk().active()) {
			idle = 0;
		} else if (unreachable != null && ++idle > UNREACHABLE_LIMIT_TICKS) {
			halt();
			return unreachable.apply(mc);
		}
		boolean same = destination != null && at.distSqr(destination) <= tolerance * tolerance;
		if (++sinceRepath >= repathTicks && !(same && host.walk().active())) {
			destination = at;
			sinceRepath = 0;
			host.walk().to(goal.apply(at));
		}
		return Outcome.PENDING;
	}

	private void halt() {
		if (destination != null) host.walk().halt();
		destination = null;
		sinceRepath = Integer.MAX_VALUE / 2;
		idle = 0;
	}

	@Override
	public void release(Minecraft mc) {
		halt();
	}

	@Override
	public boolean moving() {
		return destination != null;
	}
}
