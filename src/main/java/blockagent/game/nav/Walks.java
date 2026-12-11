package blockagent.game.nav;

import blockagent.core.body.Channel;
import blockagent.core.body.Claims;
import blockagent.core.nav.Goal;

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
		return nav.busy();
	}

	/**
	 * 不管是誰設的：停下來、放掉目標。導航正在做的那一步不能安全中斷時(人在半空、被擠動)會把那一步走完才停，
	 * 這段沒人認領的殘路任何人都可以用 {@link Walk#halt} 再停一次。
	 */
	public void release() {
		holder = null;
		try {
			nav.stop();
		} catch (RuntimeException ignored) {
			// 斷線、離開世界或還沒進世界時導航不能用，也就沒有東西要停
		}
	}

	void go(Walk walk, Goal goal) {
		claims.need(Channel.MOVE);
		holder = walk;
		nav.go(goal);
	}

	boolean walking(Walk walk) {
		return holder == walk && nav.busy();
	}

	void halt(Walk walk) {
		if (holder == walk || (holder == null && nav.busy())) release();
	}

	long now() {
		return clock.getAsLong();
	}
}
