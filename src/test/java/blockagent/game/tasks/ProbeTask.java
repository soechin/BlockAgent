package blockagent.game.tasks;

import blockagent.core.result.Outcome;
import blockagent.game.step.Step;
import blockagent.game.world.TaskPolicy;
import net.minecraft.client.Minecraft;

import java.util.List;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * 只有一步的任務：那一步每個 tick 的結果由測試決定，自己不做任何判斷。
 * 被推進、放棄、收拾各記一筆到 {@link TaskHarness#calls}，用來看排程器呼叫的順序。
 */
final class ProbeTask extends Task {
	private final List<String> calls;
	private final String label;
	/** 那一步被推進第幾次(從 1 起算，被放棄後不歸零)時的結果。 */
	Function<Integer, Outcome> step = _ -> Outcome.PENDING;
	UnaryOperator<TaskPolicy.Builder> declare = b -> b;
	/** 快逾時的時候任務自己把期限延長幾個 tick；0 是不延長。 */
	long extendBy;
	/** 收拾畫面時要做的事(預設什麼都不做)。 */
	Runnable onTidy = () -> { };
	String result = "";
	int stepTicks;
	int flowsBuilt;

	ProbeTask(TaskHarness h, String label) {
		super(h.kit, label);
		this.calls = h.calls;
		this.label = label;
	}

	ProbeTask(TaskHarness h) {
		this(h, "probe");
	}

	/** 逾時的期限(tick)。 */
	ProbeTask timeout(long ticks) {
		timeoutTicks = ticks;
		return this;
	}

	@Override
	public String describe() {
		return label;
	}

	@Override
	public String progress() {
		return "ticks=" + stepTicks;
	}

	@Override
	protected TaskPolicy.Builder declare() {
		return declare.apply(super.declare());
	}

	@Override
	protected Step flow(Minecraft mc) {
		flowsBuilt++;
		return new Step() {
			@Override
			public Outcome tick(Minecraft m) {
				calls.add(label + ".tick");
				return step.apply(++stepTicks);
			}

			@Override
			public void release(Minecraft m) {
				calls.add(label + ".release");
			}
		};
	}

	@Override
	protected String result(Minecraft mc) {
		return result;
	}

	@Override
	protected boolean beforeTimeout(Minecraft mc) {
		calls.add(label + ".beforeTimeout");
		timeoutTicks += extendBy;
		return extendBy > 0;
	}

	@Override
	protected void tidy(Minecraft mc) {
		calls.add(label + ".tidy");
		onTidy.run();
	}
}
