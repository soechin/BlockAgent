package blockagent.game.combat;

import net.minecraft.core.component.DataComponents;
import net.minecraft.client.player.LocalPlayer;

import java.util.LinkedHashSet;
import java.util.Set;

/** 一場戰鬥的紀錄：打了誰、出手幾次、挨了幾下、用過哪些戰術。收手時整理成 {@code fight_summary} 一行。 */
final class FightRecord {
	/** 打中後這麼多 tick 內死掉算自己打死的(箭還在飛、死亡動畫)。 */
	private static final int KILL_CREDIT_TICKS = 40;

	private long startTick = -1;
	private float hpStart;
	private int hits;
	private int swings;
	private int crits;
	private int kills;
	private int hitsTaken;
	private int shieldBlocks;
	private int lastHurtTime;
	private int lastShieldDamage = -1;
	/** 最後一次打中(揮劍或放箭)的目標和 tick：目標死了是不是自己打死的。 */
	private int lastHitId = -1;
	private long lastHitTick = -1000;
	/**
	 * 這場離目標最近幾格，和每個戰鬥 tick 看一次時搆得到目標、目標不在地上(跳起、飛著)的次數：分辨是走不近還是近了沒出手。
	 * 只是記數供 {@code fight_summary} 用，不拿來計時。
	 */
	private double closest = Double.MAX_VALUE;
	private int inReachCount;
	private int targetAirborneCount;
	private final Set<String> targets = new LinkedHashSet<>();
	private final Set<String> tactics = new LinkedHashSet<>();

	boolean started() {
		return startTick >= 0;
	}

	/** 這場戰鬥從哪個 tick 開始(還沒開始是 −1)；也當這場戰鬥的編號。 */
	long startTick() {
		return startTick;
	}

	void start(long tick, LocalPlayer p) {
		startTick = tick;
		hpStart = p.getHealth();
		lastHurtTime = p.hurtTime;
	}

	/** 每個 tick 記一次離目標多遠、搆不搆得到、目標在不在地上。 */
	void observe(double distance, boolean inReach, boolean targetAirborne) {
		closest = Math.min(closest, distance);
		if (inReach) inReachCount++;
		if (targetAirborne) targetAirborneCount++;
	}

	void met(String id) {
		targets.add(id);
	}

	void used(String tactic) {
		tactics.add(tactic);
	}

	/** 用過的戰術，例如 {@code hit_and_back,creeper_run}；沒出手是 none。 */
	String tactics() {
		return tactics.isEmpty() ? "none" : String.join(",", tactics);
	}

	/** 出手(揮劍或放箭)的次數。 */
	int hits() {
		return hits;
	}

	void swung(boolean crit) {
		hits++;
		swings++;
		if (crit) crits++;
	}

	void shot() {
		hits++;
	}

	/** 這一下打在現在的目標身上。 */
	void hit(int entityId, long tick) {
		lastHitId = entityId;
		lastHitTick = tick;
	}

	long lastHitTick() {
		return lastHitTick;
	}

	/** 只有剛出手的目標才算自己打死的，免得把自然死亡或別人的擊殺算進來。 */
	boolean creditsKill(int entityId, long tick) {
		return entityId == lastHitId && tick - lastHitTick <= KILL_CREDIT_TICKS;
	}

	void killed() {
		kills++;
	}

	/** 記下挨打次數和盾擋次數(盾牌耐久少了 = 擋下一次)。回傳這個 tick 是不是剛挨了一下。 */
	boolean trackDamage(LocalPlayer p) {
		boolean hurt = p.hurtTime > lastHurtTime;
		if (hurt) hitsTaken++;
		lastHurtTime = p.hurtTime;
		var off = p.getOffhandItem();
		int dmg = off.has(DataComponents.BLOCKS_ATTACKS) ? off.getDamageValue() : -1;
		if (dmg >= 0 && lastShieldDamage >= 0 && dmg > lastShieldDamage) shieldBlocks++;
		lastShieldDamage = dmg;
		return hurt;
	}

	/** 收手：整理成一行並結束這場紀錄。{@code killedNow} 是現在的目標剛被自己打死。 */
	String close(long tick, LocalPlayer p, boolean killedNow, CombatArchery archery, String result) {
		int shots = archery.shots();
		int arrowHits = archery.arrowHits();
		int arrowsEmbedded = archery.arrowsEmbedded();
		int arrowsUnconfirmed = archery.arrowsUnconfirmed();
		String line = "targets=" + String.join(",", targets) + " secs=" + Combat.fmt((tick - startTick) / 20.0)
			+ " tactics=" + tactics() + " swings=" + swings + " crits=" + crits + " shots=" + shots
			+ " kills=" + (kills + (killedNow ? 1 : 0)) + " hp=" + Math.round(hpStart) + "->" + Math.round(p.getHealth())
			+ " hits_taken=" + hitsTaken + " shield_blocks=" + shieldBlocks
			+ " closest=" + (closest == Double.MAX_VALUE ? "none" : Combat.fmt(closest)) + " in_reach_ticks=" + inReachCount
			+ " target_airborne_ticks=" + targetAirborneCount + " fight=" + startTick
			+ " arrow_hits=" + arrowHits + " arrow_embedded=" + arrowsEmbedded + " arrow_unconfirmed=" + arrowsUnconfirmed
			+ " arrow_pending=" + (shots - arrowHits - arrowsEmbedded - arrowsUnconfirmed) + " draw_cancelled=" + archery.drawCancels()
			+ " result=" + result;
		startTick = -1;
		closest = Double.MAX_VALUE;
		inReachCount = 0;
		targetAirborneCount = 0;
		return line;
	}
}
