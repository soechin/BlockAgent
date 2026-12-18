package blockagent.testkit;

import blockagent.testkit.TestKit.Case;
import blockagent.testkit.TestKit.PoolKind;
import blockagent.testkit.TestKit.Setup;
import blockagent.testkit.TestKit.Step;
import blockagent.testkit.TestKit.WorldCase;
import blockagent.testkit.TestKit.WorldFactory;
import blockagent.testkit.TestKit.WorldPool;
import blockagent.core.Session;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;

import java.util.List;
import java.util.Set;

import static blockagent.testkit.TestKit.FAILURES;
import static blockagent.testkit.TestKit.STARTED;
import static blockagent.testkit.TestKit.optedIn;
import static blockagent.testkit.TestKit.repeatCount;
import static blockagent.testkit.TestKit.runCase;
import static blockagent.testkit.TestKit.skip;
import static blockagent.testkit.TestKit.suspendWorldPool;
import static blockagent.testkit.TestKit.wantedCases;

/**
 * 一個測試類別的情境：照順序跑，失敗就記下來、後面照跑，最後一起報。
 * 情境名稱給 -PtestCase 用，所有類別裡不重複。
 */
public final class Suite {
	private final ClientGameTestContext ctx;
	private final String name;
	private final boolean skipped;
	private final List<String> failures = new java.util.ArrayList<>();

	public Suite(ClientGameTestContext ctx, String name) {
		this.ctx = ctx;
		this.name = name;
		this.skipped = skip(name);
	}

	/** 共享超平坦世界。 */
	public Arena arena(Setup setup) {
		return new Arena(PoolKind.FLAT, null, setup, false);
	}

	/** 共享固定種子原版世界(含結構)。 */
	public Arena vanillaArena(Setup setup) {
		return new Arena(PoolKind.VANILLA, null, setup, false);
	}

	/** 獨立自訂世界(不進共享池)。 */
	public Arena arena(WorldFactory world, Setup setup) {
		return new Arena(null, world, setup, false);
	}

	/** 耗時的共享超平坦場地：要明講才跑(見 {@link TestKit#optedIn})。 */
	public Arena optInArena(Setup setup) {
		return new Arena(PoolKind.FLAT, null, setup, true);
	}

	/** 耗時的共享原版場地：要明講才跑(見 {@link TestKit#optedIn})。 */
	public Arena optInVanillaArena(Setup setup) {
		return new Arena(PoolKind.VANILLA, null, setup, true);
	}

	public Arena optInArena(WorldFactory world, Setup setup) {
		return new Arena(null, world, setup, true);
	}

	/** 耗時的戰鬥場地：共用 {@link TestKit#fightArena}，每個情境結束後由 {@link TestKit#fightCleanUp} 收拾。 */
	public Arena optInFightArena() {
		return optInArena(TestKit::fightArena).afterEach(TestKit::fightCleanUp);
	}

	public boolean willRun(String caseName) {
		return !skipped && runCase(caseName);
	}

	public boolean willRunAny(String... caseNames) {
		if (skipped) return false;
		Set<String> wanted = wantedCases();
		if (wanted == null) return true;
		for (String c : caseNames) if (wanted.contains(c)) return true;
		return false;
	}

	/**
	 * 自己開關世界或連線的情境。這裡沒有可以淘汰的世界，必審斷言不成立後不會換新世界：
	 * 用到 {@link TestKit#review} 的情境要登記在 {@link Arena}。
	 */
	public void run(String caseName, Step body) {
		if (skipped || !runCase(caseName)) return;
		STARTED.add(caseName);
		System.out.println("[case] " + caseName);
		TestKit.beginCase(caseName);
		CaseTimer timer = new CaseTimer();
		try {
			if (repeatCount() > 1) {
				throw new IllegalArgumentException(caseName + " 會改變世界或連線，不能在同一個環境重複跑，請分次執行");
			}
			body.run();
			System.out.println("[pass] " + caseName);
		} catch (AssertionError | Exception e) {
			fail(caseName, e);
		}
		timer.lap(CaseTimer.Part.BODY);
		System.out.println(timer.report(caseName));
	}

	public void test(String caseName, WorldCase body) {
		run(caseName, () -> {
			suspendWorldPool();
			body.run(ctx);
		});
	}

	private void fail(String caseName, Throwable e) {
		failures.add(caseName + "：" + e);
		System.out.println("[FAIL] " + caseName + "：" + e);
		e.printStackTrace(System.out);
	}

	/**
	 * 印出這個類別的結果，失敗記到 {@link TestKit#FAILURES}。不在這裡丟錯：丟錯會中止整個 runClientGameTest，後面的類別就不跑了；
	 * 最後由 {@link ReportGameTest} 一起報。
	 */
	public void finish() {
		if (failures.isEmpty()) return;
		System.out.println("[FAIL] " + name + " 有 " + failures.size() + " 個情境失敗");
		for (String f : failures) FAILURES.add(name + "/" + f);
	}

	/**
	 * 同一個世界和場地設定的一組情境。第一個要跑的情境才取得或建立世界；
	 * 情境失敗或有必審斷言不成立後立刻關閉並淘汰該世界，下一個情境從全新世界重開，不受留下的狀態影響。
	 * 通過的情境留下的狀態，在下一個情境開始前(或場地結束時)恢復到場地設定完的樣子；
	 * 收拾時任務或反射停不下來，印一行 {@code [settle-timeout]} 並淘汰世界，下一個情境同樣從全新世界重開。
	 * 用 {@link #continues} 登記的情境接著上一個情境的狀態做，開始前不恢復。
	 */
	public final class Arena implements AutoCloseable {
		private final PoolKind poolKind;
		private final WorldFactory world;
		private final Setup setup;
		private final boolean optIn;
		private boolean optInNoted;
		private boolean fresh;
		private Case after;
		private TestSingleplayerContext sp;
		private TestKit k;
		private BlockPos c;
		/** 場地設定完的狀態：通過的情境留下的東西恢復到這裡(失敗的情境整個世界淘汰，不必恢復)。 */
		private CaseState state;
		/** 通過了、留下的狀態還沒恢復的情境；沒有是 null。 */
		private String unclosed;
		/** 收拾時等任務與反射停下的上限；{@link #settleWithin} 改短來模擬停不下來。 */
		private int settleTicks = CaseState.SETTLE_TICKS;
		private boolean simulated;
		/** 最近一次收拾時停不下來的內容(同 {@code [settle-timeout]} 那行)；沒有是 null。 */
		public String lastSettleTimeout;

		Arena(PoolKind poolKind, WorldFactory world, Setup setup, boolean optIn) {
			this.poolKind = poolKind;
			this.world = world;
			this.setup = setup;
			this.optIn = optIn;
		}

		/** 每個情境通過後的收拾(失敗的情境會關掉並淘汰世界，下一個重開)。 */
		public Arena afterEach(Case after) {
			this.after = after;
			return this;
		}

		/**
		 * 自我測試用：收拾時只等 ticks 就當作停不下來，驗證清理逾時的處理。印出的 {@code [settle-timeout]} 標上
		 * {@code simulated=true}，{@code bin/verify} 不把它當成警告。
		 */
		public Arena settleWithin(int ticks) {
			settleTicks = ticks;
			simulated = true;
			return this;
		}

		/** 要驗證剛進世界的狀態時，重複前先關掉上一個世界。 */
		public Arena freshOnRepeat() {
			fresh = true;
			return this;
		}

		public void test(String caseName, Case body) {
			run(caseName, body, false);
		}

		/**
		 * 接著上一個情境的狀態做的情境：開始前不恢復上一個情境留下的狀態。單獨點名或上一個情境失敗(換了新世界)時，
		 * 它要自己把前面的步驟補做完。
		 */
		public void continues(String caseName, Case body) {
			run(caseName, body, true);
		}

		private void run(String caseName, Case body, boolean continues) {
			if (skipped || !runCase(caseName)) return;
			if (optIn && !optedIn()) {
				if (!optInNoted) System.out.println("[skip] " + name + " 的耗時情境(加 -PtestOnly=" + name + "、-PtestCase=... 或 -PcombatTest=true 才跑)");
				optInNoted = true;
				return;
			}
			STARTED.add(caseName);
			int repeat = repeatCount();
			int passed = 0;
			for (int i = 1; i <= repeat; i++) {
				String tag = repeat > 1 ? caseName + "#" + i + "/" + repeat : caseName;
				System.out.println("[case] " + tag);
				TestKit.beginCase(tag);
				CaseTimer timer = new CaseTimer();
				try {
					if (fresh && i > 1) discardWorld();
					if (unclosed != null && !(continues && i == 1)) {
						closeUnclosed();
						timer.lap(CaseTimer.Part.CLOSE);
					}
					if (k == null) {
						if (poolKind != null) {
							k = WorldPool.acquire(ctx, poolKind);
							sp = k.sp;
						} else {
							suspendWorldPool();
							sp = world.create(ctx);
							k = new TestKit(ctx, sp);
						}
						timer.lap(CaseTimer.Part.WORLD);
						c = setup.open(k);
						state = CaseState.take(k);
						timer.lap(CaseTimer.Part.SETUP);
					}
					timer.startBody(k);
					NavBaseline.beginCase(caseName, k);
					body.run(k, c);
					NavBaseline.endCase(caseName, k, true, null);
					timer.endBody(k);
					if (after != null) after.run(k, c);
					unclosed = tag;
					passed++;
					System.out.println("[pass] " + tag);
					// 必審斷言不成立時場上可能留著沒打完的殘局：和失敗一樣換新世界，不帶給下一個情境。
					if (TestKit.reviewFailures > 0) discardWorld();
					timer.lap(CaseTimer.Part.AFTER);
				} catch (AssertionError | Exception e) {
					NavBaseline.endCase(caseName, k, false, e.toString());
					timer.stop(k);
					fail(tag, e);
					discardWorld();
					timer.lap(CaseTimer.Part.AFTER);
				}
				System.out.println(timer.report(tag));
			}
			if (repeat > 1) {
				System.out.println("[repeat-summary] " + caseName + " 通過=" + passed + "/" + repeat);
			}
		}

		/**
		 * 恢復上一個通過的情境留下的狀態；恢復不了就記成那個情境失敗，淘汰世界。
		 * 任務或反射停不下來時不判失敗(還不知道多常發生)，印出警告並淘汰世界。
		 */
		private void closeUnclosed() {
			String tag = unclosed;
			unclosed = null;
			try {
				String stillRunning = state.restore(k, tag, settleTicks);
				if (stillRunning != null) {
					lastSettleTimeout = stillRunning;
					System.out.println("[settle-timeout] " + stillRunning + (simulated ? " simulated=true" : ""));
					discardWorld();
				}
			} catch (AssertionError | Exception e) {
				fail(tag, new AssertionError("恢復情境留下的狀態失敗：" + e, e));
				discardWorld();
			}
		}

		private void discardWorld() {
			unclosed = null;
			if (poolKind != null) {
				WorldPool.evict(poolKind);
				sp = null;
				k = null;
				return;
			}
			closeDedicated();
		}

		private void closeDedicated() {
			if (sp == null) return;
			try {
				if (k != null) k.removeSpawnedFriends(0);
				sp.close();
			} catch (Exception e) {
				System.out.println("[warn] 關閉世界失敗：" + e);
			}
			sp = null;
			k = null;
		}

		@Override
		public void close() {
			if (unclosed != null && k != null) closeUnclosed();
			if (k == null) return;
			if (poolKind != null) {
				if (k != null && k.agent().session.state() == Session.State.ENDED) {
					WorldPool.evict(poolKind);
				}
				sp = null;
				k = null;
				return;
			}
			closeDedicated();
		}
	}
}
