package blockagent.game.step;

import blockagent.core.result.Outcome;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import java.util.function.Function;
import java.util.function.Predicate;

/** 走到能對 {@code target} 動手的地方。已經在那裡就當場完成；尋路停下來還沒到，等一下仍沒動靜就算到不了。 */
public final class WalkTo implements Step {
	/** 尋路停下後再等幾個 tick 才判定到不了：Baritone 重新規劃路徑時會短暫停下，40 tick(2 秒)足夠它重新起步。 */
	static final int IDLE_LIMIT_TICKS = 40;

	private final StepHost host;
	private final BlockPos target;
	private final Predicate<Minecraft> arrived;
	private final Function<Minecraft, Outcome> unreachable;
	private final boolean onto;
	private Predicate<Minecraft> giveUp = _ -> false;
	private boolean walking;
	private int idleTicks;

	/**
	 * 走到 {@code target} 旁邊。
	 *
	 * @param arrived     到了沒(通常是搆得到而且看得到)
	 * @param unreachable 到不了時的結果
	 */
	public WalkTo(StepHost host, BlockPos target, Predicate<Minecraft> arrived, Function<Minecraft, Outcome> unreachable) {
		this(host, target, false, arrived, unreachable);
	}

	private WalkTo(StepHost host, BlockPos target, boolean onto, Predicate<Minecraft> arrived, Function<Minecraft, Outcome> unreachable) {
		this.host = host;
		this.target = target.immutable();
		this.onto = onto;
		this.arrived = arrived;
		this.unreachable = unreachable;
	}

	/** 走到站在 {@code feet} 這一格上(站位是挑過的，例如告示牌的某一面)。 */
	public static WalkTo onto(StepHost host, BlockPos feet, Predicate<Minecraft> arrived, Function<Minecraft, Outcome> unreachable) {
		return new WalkTo(host, feet, true, arrived, unreachable);
	}

	/** 還沒到而 {@code condition} 成立時就不走了，當成這一步做完，由下一步決定怎麼辦(例如太危險改成就地放一個)。 */
	public WalkTo giveUpWhen(Predicate<Minecraft> condition) {
		giveUp = condition;
		return this;
	}

	@Override
	public Outcome tick(Minecraft mc) {
		if (arrived.test(mc) || giveUp.test(mc)) {
			halt();
			return Outcome.OK;
		}
		if (!walking) {
			walking = true;
			idleTicks = 0;
			host.resetApproach();
			if (onto) host.walkOnto(target);
			else host.walkNextTo(target);
			return Outcome.PENDING;
		}
		host.trackApproach(mc, target);
		if (!host.walkActive() && idleTicks++ > IDLE_LIMIT_TICKS) {
			halt();
			return unreachable.apply(mc);
		}
		return Outcome.PENDING;
	}

	private void halt() {
		if (walking) host.haltWalk();
		walking = false;
		idleTicks = 0;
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
