package blockagent.game.combat;

import blockagent.game.ActionLog;

import java.util.ArrayDeque;

/**
 * 自己揮出去的近戰攻擊有沒有被伺服器確認(受傷封包回來)：出手時記一筆，確認或逾時就移除，兩者都寫進行動記錄。
 * 只在 client thread 使用。
 */
public final class AttackConfirm {
	/** 客戶端連線往返與遊戲 tick 排程留半秒；超過時保留為未確認。 */
	private static final int ATTACK_CONFIRM_TICKS = 10;

	private record OurAttack(int target, long tick, ActionLog.Source source) {
	}

	private final ArrayDeque<OurAttack> unconfirmed = new ArrayDeque<>();

	public void clear() {
		unconfirmed.clear();
	}

	void recordAttack(int target, long now, ActionLog.Source source, ActionLog log) {
		expireAttacks(now);
		unconfirmed.addLast(new OurAttack(target, now, source));
		log.log(source, "melee_attempt", "target_id=" + target);
	}

	public void confirmAttack(int target, long now, ActionLog log) {
		expireAttacks(now);
		for (var it = unconfirmed.iterator(); it.hasNext();) {
			OurAttack attack = it.next();
			if (attack.target() != target) continue;
			it.remove();
			log.log(attack.source(), "melee_confirmed", "target_id=" + target + " ack_ticks=" + (now - attack.tick()));
			break;
		}
	}

	private void expireAttacks(long now) {
		while (!unconfirmed.isEmpty() && now - unconfirmed.getFirst().tick() > ATTACK_CONFIRM_TICKS) unconfirmed.removeFirst();
	}
}
