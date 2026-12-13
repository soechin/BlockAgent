package blockagent.game.step;

import blockagent.core.body.Channel;
import blockagent.core.result.Outcome;
import blockagent.game.act.Action;
import net.minecraft.client.Minecraft;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;
import java.util.function.UnaryOperator;

/** 把步驟組起來的方法。 */
public final class Steps {
	/** {@link #loop} 在同一個 tick 內最多連做幾輪；超過就留到下一個 tick，免得每輪都瞬間完成時卡死客戶端執行緒。 */
	static final int MAX_ROUNDS_PER_TICK = 32;

	private Steps() {
	}

	/** 做一件當下就做完的事。 */
	public static Step run(Consumer<Minecraft> action) {
		return mc -> {
			action.accept(mc);
			return Outcome.OK;
		};
	}

	/** 直接以 {@code outcome} 作為結果。 */
	public static Step result(Outcome outcome) {
		return _ -> outcome;
	}

	/** 依序做完每一步；前一步做完的同一個 tick 就接著做下一步，任何一步失敗就整個失敗。 */
	public static Step seq(Step... steps) {
		return new Sequence(List.of(steps));
	}

	/** 輪到它時才決定要做什麼(那時才知道世界的狀態)；回傳 null 表示沒事要做。 */
	public static Step defer(Supplier<Step> make) {
		return new Deferred(make);
	}

	/** 一輪一輪做：每輪開始時問 {@code next} 這一輪要做什麼，回傳 null 表示全部做完。 */
	public static Step loop(Supplier<Step> next) {
		return new Loop(next);
	}

	/** 執行一個動作並等它的結果。 */
	public static Step perform(Action action) {
		return new Step() {
			@Override
			public Outcome tick(Minecraft mc) {
				Outcome o = action.tick(mc);
				if (!o.pending()) action.reset();
				return o;
			}

			@Override
			public void release(Minecraft mc) {
				action.reset();
			}
		};
	}

	/** 逾時就重做，最多做 {@code attempts} 次；其他失敗(被規矩擋下、前提不成立)不重試。 */
	public static Step retry(int attempts, Supplier<Step> make) {
		return new Retry(attempts, make);
	}

	/** {@code body} 進行期間每 tick 先確認 {@code holds} 仍然成立(例如畫面還開著)；不成立就以它回傳的結果失敗。 */
	public static Step guard(Function<Minecraft, Outcome> holds, Step body) {
		return new Step() {
			@Override
			public Outcome tick(Minecraft mc) {
				Outcome o = holds.apply(mc);
				return o.ok() ? body.tick(mc) : o;
			}

			@Override
			public void release(Minecraft mc) {
				body.release(mc);
			}

			@Override
			public boolean moving() {
				return body.moving();
			}

			@Override
			public Set<Channel> uses() {
				return body.uses();
			}
		};
	}

	/** {@code enough} 成立就不做了，當成做完(數量夠了、時間到)；每 tick 先問 {@code enough} 再做 {@code body}。 */
	public static Step until(Predicate<Minecraft> enough, Step body) {
		return new Step() {
			@Override
			public Outcome tick(Minecraft mc) {
				if (!enough.test(mc)) return body.tick(mc);
				body.release(mc);
				return Outcome.OK;
			}

			@Override
			public void release(Minecraft mc) {
				body.release(mc);
			}

			@Override
			public boolean moving() {
				return body.moving();
			}

			@Override
			public Set<Channel> uses() {
				return body.uses();
			}
		};
	}

	/**
	 * {@code main} 進行期間同時推進 {@code side}(邊等邊走)：每 tick 先做 {@code side} 再做 {@code main}。
	 * {@code main} 有結果就放掉還沒做完的 {@code side}；{@code side} 失敗則整個失敗，做完了就只剩 {@code main}。
	 */
	public static Step during(Step main, Step side) {
		return new During(main, side);
	}

	/** {@code body} 必須在 {@code ticks} 個 tick 內做完，否則以 {@code late} 的結果失敗。 */
	public static Step within(int ticks, Step body, Function<Minecraft, Outcome> late) {
		return new Deadline(ticks, _ -> 1, body, late);
	}

	/**
	 * 同 {@link #within(int, Step, Function)}，但每 tick 只算 {@code pace} 個 tick：要等的事當下照原版變慢時(例如泡在水裡挖)，
	 * {@code pace} 回傳小於 1 的比例，期限跟著放寬。
	 */
	public static Step within(int ticks, ToDoubleFunction<Minecraft> pace, Step body, Function<Minecraft, Outcome> late) {
		return new Deadline(ticks, pace, body, late);
	}

	/**
	 * {@code body} 進行期間要一直有進展：{@code measure} 連續 {@code ticks} 個 tick 沒有比先前的最大值多出 {@code gain} 以上，
	 * 就以 {@code stuck} 的結果失敗(放了幾格、離目標多近)。
	 */
	public static Step progressing(int ticks, ToDoubleFunction<Minecraft> measure, double gain, Step body, Function<Minecraft, Outcome> stuck) {
		return new Progressing(ticks, measure, gain, body, stuck);
	}

	/** 失敗時改寫結果(換成這個任務要回報的錯誤碼與原因)。 */
	public static Step mapFailure(Step body, UnaryOperator<Outcome> rewrite) {
		return new Step() {
			@Override
			public Outcome tick(Minecraft mc) {
				Outcome o = body.tick(mc);
				return o.failed() ? rewrite.apply(o) : o;
			}

			@Override
			public void release(Minecraft mc) {
				body.release(mc);
			}

			@Override
			public boolean moving() {
				return body.moving();
			}

			@Override
			public Set<Channel> uses() {
				return body.uses();
			}
		};
	}

	/** {@code body} 被放棄時多做一件事(例如把已經到手的東西先記帳)。 */
	public static Step onRelease(Step body, Consumer<Minecraft> hook) {
		return new Step() {
			@Override
			public Outcome tick(Minecraft mc) {
				return body.tick(mc);
			}

			@Override
			public void release(Minecraft mc) {
				hook.accept(mc);
				body.release(mc);
			}

			@Override
			public boolean moving() {
				return body.moving();
			}

			@Override
			public Set<Channel> uses() {
				return body.uses();
			}
		};
	}

	/** {@code body} 進行期間只用 {@code channels} 這些通道(每 tick 問一次)；反射拿走其餘的通道時它照常進行。 */
	public static Step using(Supplier<Set<Channel>> channels, Step body) {
		return new Step() {
			@Override
			public Outcome tick(Minecraft mc) {
				return body.tick(mc);
			}

			@Override
			public void release(Minecraft mc) {
				body.release(mc);
			}

			@Override
			public boolean moving() {
				return body.moving();
			}

			@Override
			public Set<Channel> uses() {
				return channels.get();
			}
		};
	}

	private static Set<Channel> union(Set<Channel> a, Set<Channel> b) {
		if (a.containsAll(b)) return a;
		Set<Channel> both = EnumSet.copyOf(a.isEmpty() ? b : a);
		both.addAll(b);
		return both;
	}

	private static final class Sequence implements Step {
		private final List<Step> steps;
		private int index;

		Sequence(List<Step> steps) {
			this.steps = steps;
		}

		@Override
		public Outcome tick(Minecraft mc) {
			while (index < steps.size()) {
				Outcome o = steps.get(index).tick(mc);
				if (o.pending()) return o;
				if (!o.ok()) {
					index = 0;
					return o;
				}
				index++;
			}
			index = 0;
			return Outcome.OK;
		}

		@Override
		public void release(Minecraft mc) {
			if (index < steps.size()) steps.get(index).release(mc);
			index = 0;
		}

		@Override
		public boolean moving() {
			return index < steps.size() && steps.get(index).moving();
		}

		@Override
		public Set<Channel> uses() {
			return index < steps.size() ? steps.get(index).uses() : Channel.ALL;
		}
	}

	private static final class Deferred implements Step {
		private final Supplier<Step> make;
		private Step made;

		Deferred(Supplier<Step> make) {
			this.make = make;
		}

		@Override
		public Outcome tick(Minecraft mc) {
			if (made == null) made = make.get();
			if (made == null) return Outcome.OK;
			Outcome o = made.tick(mc);
			if (!o.pending()) made = null;
			return o;
		}

		@Override
		public void release(Minecraft mc) {
			if (made != null) made.release(mc);
			made = null;
		}

		@Override
		public boolean moving() {
			return made != null && made.moving();
		}

		@Override
		public Set<Channel> uses() {
			return made != null ? made.uses() : Channel.ALL;
		}
	}

	private static final class Loop implements Step {
		private final Supplier<Step> next;
		private Step round;

		Loop(Supplier<Step> next) {
			this.next = next;
		}

		@Override
		public Outcome tick(Minecraft mc) {
			for (int rounds = 0; rounds < MAX_ROUNDS_PER_TICK; rounds++) {
				if (round == null) round = next.get();
				if (round == null) return Outcome.OK;
				Outcome o = round.tick(mc);
				if (o.pending()) return o;
				round = null;
				if (!o.ok()) return o;
			}
			return Outcome.PENDING;
		}

		@Override
		public void release(Minecraft mc) {
			if (round != null) round.release(mc);
			round = null;
		}

		@Override
		public boolean moving() {
			return round != null && round.moving();
		}

		@Override
		public Set<Channel> uses() {
			return round != null ? round.uses() : Channel.ALL;
		}
	}

	private static final class Retry implements Step {
		private final int attempts;
		private final Supplier<Step> make;
		private Step attempt;
		private int used;

		Retry(int attempts, Supplier<Step> make) {
			this.attempts = attempts;
			this.make = make;
		}

		@Override
		public Outcome tick(Minecraft mc) {
			while (true) {
				if (attempt == null) {
					attempt = make.get();
					used++;
				}
				Outcome o = attempt.tick(mc);
				if (o.pending()) return o;
				attempt = null;
				if (o.kind() != Outcome.Kind.TIMEOUT || used >= attempts) {
					used = 0;
					return o;
				}
			}
		}

		@Override
		public void release(Minecraft mc) {
			if (attempt != null) attempt.release(mc);
			attempt = null;
			used = 0;
		}

		@Override
		public boolean moving() {
			return attempt != null && attempt.moving();
		}

		@Override
		public Set<Channel> uses() {
			return attempt != null ? attempt.uses() : Channel.ALL;
		}
	}

	private static final class During implements Step {
		private final Step main;
		private final Step side;
		private boolean sideDone;

		During(Step main, Step side) {
			this.main = main;
			this.side = side;
		}

		@Override
		public Outcome tick(Minecraft mc) {
			if (!sideDone) {
				Outcome s = side.tick(mc);
				if (s.failed()) {
					main.release(mc);
					return s;
				}
				sideDone = !s.pending();
			}
			Outcome o = main.tick(mc);
			if (!o.pending()) {
				if (!sideDone) side.release(mc);
				sideDone = false;
			}
			return o;
		}

		@Override
		public void release(Minecraft mc) {
			main.release(mc);
			if (!sideDone) side.release(mc);
			sideDone = false;
		}

		@Override
		public boolean moving() {
			return main.moving() || !sideDone && side.moving();
		}

		@Override
		public Set<Channel> uses() {
			return sideDone ? main.uses() : union(main.uses(), side.uses());
		}
	}

	private static final class Progressing implements Step {
		private final int limit;
		private final ToDoubleFunction<Minecraft> measure;
		private final double gain;
		private final Step body;
		private final Function<Minecraft, Outcome> stuck;
		private double best = Double.NEGATIVE_INFINITY;
		private int idle;

		Progressing(int limit, ToDoubleFunction<Minecraft> measure, double gain, Step body, Function<Minecraft, Outcome> stuck) {
			this.limit = limit;
			this.measure = measure;
			this.gain = gain;
			this.body = body;
			this.stuck = stuck;
		}

		@Override
		public Outcome tick(Minecraft mc) {
			Outcome o = body.tick(mc);
			if (!o.pending()) {
				reset();
				return o;
			}
			double now = measure.applyAsDouble(mc);
			if (now > best + gain || best == Double.NEGATIVE_INFINITY) {
				best = now;
				idle = 0;
				return o;
			}
			if (++idle < limit) return o;
			reset();
			body.release(mc);
			return stuck.apply(mc);
		}

		private void reset() {
			best = Double.NEGATIVE_INFINITY;
			idle = 0;
		}

		@Override
		public void release(Minecraft mc) {
			body.release(mc);
			reset();
		}

		@Override
		public boolean moving() {
			return body.moving();
		}

		@Override
		public Set<Channel> uses() {
			return body.uses();
		}
	}

	private static final class Deadline implements Step {
		private final int limit;
		private final ToDoubleFunction<Minecraft> pace;
		private final Step body;
		private final Function<Minecraft, Outcome> late;
		private double elapsed;

		Deadline(int limit, ToDoubleFunction<Minecraft> pace, Step body, Function<Minecraft, Outcome> late) {
			this.limit = limit;
			this.pace = pace;
			this.body = body;
			this.late = late;
		}

		@Override
		public Outcome tick(Minecraft mc) {
			Outcome o = body.tick(mc);
			if (!o.pending()) {
				elapsed = 0;
				return o;
			}
			elapsed += pace.applyAsDouble(mc);
			if (elapsed < limit) return o;
			elapsed = 0;
			body.release(mc);
			return late.apply(mc);
		}

		@Override
		public void release(Minecraft mc) {
			body.release(mc);
			elapsed = 0;
		}

		@Override
		public boolean moving() {
			return body.moving();
		}

		@Override
		public Set<Channel> uses() {
			return body.uses();
		}
	}
}
