package blockagent.game.combat;

/**
 * 一場戰鬥裡，各個動作要互相知道的出手狀態。動作只經這裡讀寫，不各自留旗標。
 * 換目標或收手時由 {@link Combat} 清掉出手到一半的部分({@link #clearWindups})。
 */
final class FightState {
	private boolean jumpedForCrit;
	private boolean sprintWindup;
	private boolean guarding;
	private boolean blockingSwing;
	private boolean outmatched;
	private long shieldRaisedAt = Long.MIN_VALUE / 2;

	/** 為了跳劈起跳了，還沒出手。 */
	boolean jumpedForCrit() {
		return jumpedForCrit;
	}

	void jumped() {
		jumpedForCrit = true;
	}

	/** 這一跳結束了(砍了、落地了，或不打了)。 */
	void landed() {
		jumpedForCrit = false;
	}

	/** 打苦力怕前先按前進加衝刺一 tick，讓這一下帶衝刺擊退：正在蓄勢。 */
	boolean windingUp() {
		return sprintWindup;
	}

	void windUp() {
		sprintWindup = true;
	}

	void windUpDone() {
		sprintWindup = false;
	}

	/** 出手到一半的都不算了(跳劈的起跳與衝刺蓄勢)。 */
	void clearWindups() {
		jumpedForCrit = false;
		sprintWindup = false;
	}

	/** 這個 tick 有遠程攻擊需要戒備(擋箭空檔可平砍但不跳劈)。 */
	boolean guarding() {
		return guarding;
	}

	void guarding(boolean now) {
		guarding = now;
	}

	/** 這個 tick 舉盾等目標出手(先擋再砍)：站位不要再放下盾。 */
	boolean blockingSwing() {
		return blockingSwing;
	}

	void blockSwing() {
		blockingSwing = true;
	}

	/** 每個 tick 開頭：只管一個 tick 的狀態歸零。 */
	void tickBegins() {
		blockingSwing = false;
	}

	/**
	 * 打不贏，正在脫身(一旦決定就不再改主意，換目標也一樣，免得一下打一下跑)：借掩護擋住射手、
	 * 往遠離整群怪的方向跑，甩掉整群才收手。
	 */
	boolean outmatched() {
		return outmatched;
	}

	void outmatched(boolean now) {
		outmatched = now;
	}

	/** 盾是哪個 tick 舉起來的(舉起後有最短要舉多久)。 */
	long shieldRaisedAt() {
		return shieldRaisedAt;
	}

	void shieldRaised(long tick) {
		shieldRaisedAt = tick;
	}
}
