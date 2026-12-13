package blockagent.game.act;

import blockagent.core.result.Outcome;
import net.minecraft.client.Minecraft;

/**
 * 帶結果的動作。每個動作固定四段：事前檢查、送出、等伺服器確認、結果。
 * 每 tick 呼叫一次 {@link #tick}，回傳 {@link Outcome#PENDING} 表示還在等；計時由這裡負責，子類別只描述四段各做什麼。
 */
public abstract class Action {
	private boolean sent;
	private int waitedTicks;
	/** 確認期限用掉多少：每 tick 加上 {@link #pace}。 */
	private double windowUsed;

	/** 這個動作憑什麼算完成、最多等多久。 */
	protected abstract Confirm confirmation();

	/** 想要的結果是不是已經成立(畫面已經開著、方塊已經在那裡)；成立就不必再送。 */
	protected abstract boolean alreadyDone(Minecraft mc);

	/** 事前檢查；不是 {@link Outcome#OK} 就不送出，直接當成結果。 */
	protected abstract Outcome check(Minecraft mc);

	/** 送出；回傳 {@link Outcome#OK} 表示送出去了、接著等確認，其他結果表示當下就知道不成(例如客戶端這一下沒被接受)。 */
	protected abstract Outcome send(Minecraft mc);

	/** 送出後每 tick 看一次確認來源；還沒等到回傳 {@link Outcome#PENDING}。 */
	protected abstract Outcome confirm(Minecraft mc);

	/** 期限到了還沒等到確認時的結果。 */
	protected abstract Outcome expired(Minecraft mc);

	/**
	 * 這一 tick 算確認期限的幾個 tick。預設 1；要等的事當下照原版變慢時(例如泡在水裡挖)回傳小於 1 的比例，期限跟著放寬。
	 */
	protected double pace(Minecraft mc) {
		return 1;
	}

	/** 送出後過了幾個 tick。 */
	protected final int waitedTicks() {
		return waitedTicks;
	}

	/** 讓有診斷紀錄的動作在步驟改寫原因前記下失敗。 */
	protected void failed(Outcome outcome) {
	}

	public final Outcome tick(Minecraft mc) {
		Outcome result = advance(mc);
		if (result.failed()) failed(result);
		return result;
	}

	private Outcome advance(Minecraft mc) {
		if (!sent) {
			if (alreadyDone(mc)) return Outcome.OK;
			Outcome ready = check(mc);
			if (!ready.ok()) return ready;
			Outcome sending = send(mc);
			if (!sending.ok()) return sending;
			sent = true;
			waitedTicks = 0;
			windowUsed = 0;
			// 送出的這個 tick 看到的是客戶端自己的預測，不算伺服器確認
			return Outcome.PENDING;
		}
		waitedTicks++;
		windowUsed += pace(mc);
		Outcome seen = confirm(mc);
		if (!seen.pending()) return seen;
		return windowUsed >= confirmation().ticks() ? expired(mc) : Outcome.PENDING;
	}

	/** 送出以後不再繼續(有了結果，或被放棄)時收手，例如放開按住的左鍵。預設沒有要收的。 */
	protected void abandoned() {
	}

	/** 放棄這一次；之後再呼叫 {@link #tick} 會從事前檢查重新開始。 */
	public final void reset() {
		if (sent) abandoned();
		sent = false;
		waitedTicks = 0;
		windowUsed = 0;
	}
}
