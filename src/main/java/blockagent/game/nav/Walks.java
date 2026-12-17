package blockagent.game.nav;

import blockagent.core.body.Channel;
import blockagent.core.body.Claims;
import blockagent.core.nav.Goal;
import blockagent.core.nav.NavOutcome;

import java.util.function.LongSupplier;

/**
 * 導航的目標現在歸誰。反射、戰鬥與任務各拿一個 {@link Walk} 來走路，只問得到、也只停得掉自己設的目標；
 * 換人接手(任務被反射暫停、任務結束、反射結束)與停下一切時，由 {@link #release} 不分是誰一次放掉。
 */
public final class Walks {
	private final Nav nav;
	private final LongSupplier clock;
	private final Claims claims;
	private Walk holder;
	private long goalVersion;

	/** @param claims 通道現在讓給誰；任務在反射拿著腳的時候設目標會被擋下 */
	public Walks(Nav nav, LongSupplier clock, Claims claims) {
		this.nav = nav;
		this.clock = clock;
		this.claims = claims;
	}

	/** 給一個決策者一個走路的把手。 */
	public Walk open() {
		return new Walk(this);
	}

	/** 不管是誰設的：導航有目標還沒放掉，或正在照路徑走。 */
	public boolean any() {
		return nav.state().active();
	}

	/** 檢查 (holder, version) 是否仍是目前有效的導航目標(供 {@code Moves} 導航瞄準驗證)。 */
	public boolean isCurrent(Object candidate, long version) {
		return candidate != null && holder == candidate && goalVersion == version && nav.state().active();
	}

	/**
	 * 不管是誰設的：停下來、放掉目標。導航正在做的那一步不能安全中斷時(人在半空、被擠動)會把那一步走完才停，
	 * 這段沒人認領的殘路任何人都可以用 {@link Walk#halt} 再停一次。
	 */
	public void release() {
		holder = null;
		goalVersion++;
		try {
			nav.stop();
		} catch (RuntimeException ignored) {
			// 斷線、離開世界或還沒進世界時導航不能用，也就沒有東西要停
		}
	}

	long go(Walk walk, Goal goal) {
		claims.need(Channel.MOVE);
		holder = walk;
		long v = ++goalVersion;
		nav.prepareGoal(walk, v, claims.isTaskTurn());
		nav.go(goal);
		return v;
	}

	boolean walking(Walk walk) {
		return holder == walk && nav.state().active();
	}

	/** 回傳 {@code walk} 最近這趟目標的結案結果；換目標、被接手或還沒結案時回 null。 */
	NavOutcome outcome(Walk walk, long expectedVersion) {
		if (holder != walk || expectedVersion <= 0 || goalVersion != expectedVersion) return null;
		NavOutcome out = nav.state().outcome();
		return out != null && out.goalVersion() == expectedVersion ? out : null;
	}

	boolean arrive(Walk walk) {
		return holder == walk && nav.arrive();
	}

	void halt(Walk walk) {
		if (holder == walk || (holder == null && nav.state().active())) release();
	}

	long now() {
		return clock.getAsLong();
	}
}
