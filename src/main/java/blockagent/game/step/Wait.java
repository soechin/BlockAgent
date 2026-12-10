package blockagent.game.step;

import blockagent.core.result.Outcome;
import net.minecraft.client.Minecraft;

import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 等某個條件成立，帶下限與期限。tick 數從開始等的那個 tick 起算(那個 tick 是第 0 個)。
 * 沒有指定 {@link #orFail} 時，期限到了就當成等到了，由下一步照實際狀態處理。
 */
public final class Wait implements Step {
	private final Predicate<Minecraft> ready;
	private int least;
	private int most = Integer.MAX_VALUE;
	private Function<Minecraft, Outcome> late;
	private Predicate<Minecraft> paused = _ -> false;
	private int elapsed;

	private Wait(Predicate<Minecraft> ready) {
		this.ready = ready;
	}

	public static Wait until(Predicate<Minecraft> ready) {
		return new Wait(ready);
	}

	/** 至少過了這麼多個 tick 才看條件(給伺服器的封包一點時間到)。 */
	public Wait atLeast(int ticks) {
		least = ticks;
		return this;
	}

	public Wait atMost(int ticks) {
		most = ticks;
		return this;
	}

	/** 期限到了條件還不成立時算失敗。 */
	public Wait orFail(Function<Minecraft, Outcome> outcome) {
		late = outcome;
		return this;
	}

	/** {@code busy} 成立的 tick 不算時間也不看條件(例如正在穿過柵欄門，還沒辦法做這件事)。 */
	public Wait pausedWhile(Predicate<Minecraft> busy) {
		paused = busy;
		return this;
	}

	@Override
	public Outcome tick(Minecraft mc) {
		if (paused.test(mc)) return Outcome.PENDING;
		if (elapsed >= least && ready.test(mc)) return finish(Outcome.OK);
		if (elapsed >= most) return finish(late == null ? Outcome.OK : late.apply(mc));
		elapsed++;
		return Outcome.PENDING;
	}

	private Outcome finish(Outcome o) {
		elapsed = 0;
		return o;
	}

	@Override
	public void release(Minecraft mc) {
		elapsed = 0;
	}
}
