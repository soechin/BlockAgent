package blockagent.game.step;

import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;
import blockagent.game.nav.Goals;
import blockagent.core.result.Outcome;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 走到定點。已經在那裡就當場完成；尋路結案或停下來還沒到就立即判定到不了。
 * 到了而導航還要收尾(關剛穿過的門)時，等導航做完才算完成。
 */
public final class WalkTo implements Step {
	private final StepHost host;
	private final Goal goal;
	private final BlockPos target;
	private final Predicate<Minecraft> arrived;
	private final Function<Minecraft, Outcome> unreachable;
	private Predicate<Minecraft> giveUp = _ -> false;
	private boolean walking;
	/** 到了，等導航收尾(關剛穿過的門)自己結案。 */
	private boolean finishing;
	private NavOutcome failure;

	/**
	 * 走到能對 {@code target} 動手的地方(它旁邊)。
	 *
	 * @param arrived     到了沒(通常是搆得到而且看得到)
	 * @param unreachable 到不了時的結果
	 */
	public WalkTo(StepHost host, BlockPos target, Predicate<Minecraft> arrived, Function<Minecraft, Outcome> unreachable) {
		this(host, Goals.beside(target), target, arrived, unreachable);
	}

	private WalkTo(StepHost host, Goal goal, BlockPos target, Predicate<Minecraft> arrived, Function<Minecraft, Outcome> unreachable) {
		this.host = host;
		this.goal = goal;
		this.target = target.immutable();
		this.arrived = arrived;
		this.unreachable = unreachable;
	}

	/** 走到站在 {@code feet} 這一格上(站位是挑過的，例如告示牌的某一面)。 */
	public static WalkTo onto(StepHost host, BlockPos feet, Predicate<Minecraft> arrived, Function<Minecraft, Outcome> unreachable) {
		return new WalkTo(host, Goals.at(feet), feet, arrived, unreachable);
	}

	/**
	 * 往 {@code goal} 走(離某格幾格內、離開某格…)。
	 *
	 * @param toward 用來看有沒有越走越近的那一格
	 */
	public static WalkTo toward(StepHost host, Goal goal, BlockPos toward, Predicate<Minecraft> arrived, Function<Minecraft, Outcome> unreachable) {
		return new WalkTo(host, goal, toward, arrived, unreachable);
	}

	/** 導航回報走不到的原因；還沒失敗，或導航只是停下、沒有交代原因時是 null。 */
	public NavOutcome failure() {
		return failure;
	}

	/** 還沒到而 {@code condition} 成立時就不走了，當成這一步做完，由下一步決定怎麼辦(例如太危險改成就地放一個)。 */
	public WalkTo giveUpWhen(Predicate<Minecraft> condition) {
		giveUp = condition;
		return this;
	}

	@Override
	public Outcome tick(Minecraft mc) {
		if (finishing) {
			if (host.walk().active()) return Outcome.PENDING;
			halt();
			return Outcome.OK;
		}
		boolean done = arrived.test(mc);
		if (done || giveUp.test(mc)) {
			if (done && walking && host.walk().arrive()) {
				finishing = true;
				return Outcome.PENDING;
			}
			halt();
			return Outcome.OK;
		}
		if (!walking) {
			walking = true;
			failure = null;
			host.resetApproach();
			host.walk().to(goal);
			return Outcome.PENDING;
		}
		host.trackApproach(mc, target);
		if (!host.walk().active()) {
			NavOutcome outcome = host.walk().outcome();
			if (outcome != null && outcome.isFailure()) failure = outcome;
			halt();
			return unreachable.apply(mc);
		}
		return Outcome.PENDING;
	}

	private void halt() {
		if (walking) host.walk().halt();
		walking = false;
		finishing = false;
	}

	@Override
	public void release(Minecraft mc) {
		halt();
	}

	@Override
	public boolean moving() {
		return walking;
	}
}
