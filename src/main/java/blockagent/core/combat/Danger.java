package blockagent.core.combat;

import blockagent.core.Survival;

import java.util.ArrayList;
import java.util.List;

/** 給 AI 看的危險程度與原因。 */
public record Danger(Danger.Level level, List<String> reasons) {
	public enum Level {LOW, MEDIUM, HIGH}

	/** 附近的威脅到這個數量算被圍(實測調校值)：兩隻還能擋一隻、打一隻，三隻就顧不過來。 */
	private static final int CROWD = 3;

	public String label() {
		return level.name().toLowerCase(java.util.Locale.ROOT);
	}

	/**
	 * 危險程度(給 AI 看，讓牠決定要不要收工)。
	 *
	 * @param dark     目前位置缺少照明
	 * @param outdoors 頭上看得到天空
	 * @param hostiles 24 格內的威脅數量
	 * @param hpLow    血還沒回到回來線({@link Survival#recoverHp})
	 */
	public static Danger of(boolean dark, boolean outdoors, int hostiles, boolean hpLow, Readiness.Gear gear) {
		List<String> reasons = new ArrayList<>();
		if (dark) reasons.add("dark");
		if (outdoors) reasons.add("outdoors");
		if (hostiles > 0) reasons.add("hostiles:" + hostiles);
		if (gear == Readiness.Gear.WEAK) reasons.add("gear_weak");
		if (hpLow) reasons.add("hp_low");
		Level level;
		if (hostiles >= CROWD || (hpLow && hostiles >= 1)) level = Level.HIGH;
		else if (dark || hostiles >= 1) level = Level.MEDIUM;
		else level = Level.LOW;
		return new Danger(level, List.copyOf(reasons));
	}
}
