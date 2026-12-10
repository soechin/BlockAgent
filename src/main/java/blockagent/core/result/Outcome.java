package blockagent.core.result;

/**
 * 一個動作或步驟在這個 tick 的結果。還沒有結果是 {@link Kind#PENDING}；有結果時不是成功，就是六種失敗之一，
 * 並帶著要回報給 AI 的錯誤碼、原因與建議的下一步。
 */
public record Outcome(Kind kind, ErrorCode code, String reason, String hint) {
	public enum Kind {
		/** 還在做。 */
		PENDING,
		OK,
		/** 動手前就知道做不了：缺材料、缺工具、沒有地方放。 */
		UNMET,
		/** 被規矩擋下。 */
		REFUSED,
		/** 送出了但對方不接受：客戶端這一下沒成，或伺服器把它改回去。 */
		REJECTED,
		/** 送出了但期限內沒等到伺服器確認。 */
		TIMEOUT,
		/** 目標被別人拿走或用掉。 */
		LOST,
		/** 做到一半世界變了：畫面被關掉、方塊不見。 */
		CHANGED
	}

	public static final Outcome PENDING = new Outcome(Kind.PENDING, null, null, null);
	public static final Outcome OK = new Outcome(Kind.OK, null, null, null);

	public static Outcome unmet(ErrorCode code, String reason) {
		return new Outcome(Kind.UNMET, code, reason, null);
	}

	public static Outcome refused(ErrorCode code, String reason) {
		return new Outcome(Kind.REFUSED, code, reason, null);
	}

	public static Outcome rejected(ErrorCode code, String reason) {
		return new Outcome(Kind.REJECTED, code, reason, null);
	}

	public static Outcome timeout(ErrorCode code, String reason) {
		return new Outcome(Kind.TIMEOUT, code, reason, null);
	}

	public static Outcome lost(ErrorCode code, String reason) {
		return new Outcome(Kind.LOST, code, reason, null);
	}

	public static Outcome changed(ErrorCode code, String reason) {
		return new Outcome(Kind.CHANGED, code, reason, null);
	}

	/** 同一個結果，換上比錯誤碼預設更具體的下一步。 */
	public Outcome hint(String next) {
		return new Outcome(kind, code, reason, next);
	}

	public boolean pending() {
		return kind == Kind.PENDING;
	}

	public boolean ok() {
		return kind == Kind.OK;
	}

	public boolean failed() {
		return kind != Kind.PENDING && kind != Kind.OK;
	}
}
