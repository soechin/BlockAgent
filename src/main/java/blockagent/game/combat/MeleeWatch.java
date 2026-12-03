package blockagent.game.combat;

import blockagent.game.ActionLog;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * 記住每隻生物上一次揮手的時間(敵對生物，加上鐵傀儡、狼這類被惹毛會打人的)(docs/SPEC.md S9.1b)。原版 26.3 的近戰攻擊(MeleeAttackGoal)是
 * 揮手、打、把冷卻設成 20 tick，所以牠揮完之後 20 tick 內不會再出手：這段時間放盾去砍最安全。
 * 客戶端看得到揮手(isSwinging 從 false 變 true)。只在 client thread 使用。
 */
public final class MeleeWatch {
	static final int COOLDOWN = 20;
	static final double RANGE = 16;
	/** 客戶端連線往返與遊戲 tick 排程留半秒；超過時保留為未確認。 */
	private static final int ATTACK_CONFIRM_TICKS = 10;
	private record OurAttack(int target, long tick, ActionLog.Source source) {}

	private final ArrayDeque<OurAttack> unconfirmed = new ArrayDeque<>();
	private final Map<Integer, Long> lastSwing = new HashMap<>();
	private final Map<Integer, Boolean> swinging = new HashMap<>();

	public void tick(Minecraft mc, long now) {
		LocalPlayer p = mc.player;
		if (p == null || mc.level == null) {
			clear();
			return;
		}
		expireAttacks(now);
		Map<Integer, Boolean> seen = new HashMap<>();
		for (Mob m : mc.level.getEntitiesOfClass(Mob.class, p.getBoundingBox().inflate(RANGE), Mob::isAlive)) {
			boolean s = m.isSwinging();
			if (s && !swinging.getOrDefault(m.getId(), false)) lastSwing.put(m.getId(), now);
			seen.put(m.getId(), s);
		}
		swinging.clear();
		swinging.putAll(seen);
		lastSwing.keySet().retainAll(seen.keySet());
	}

	public void clear() {
		lastSwing.clear();
		swinging.clear();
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

	/** 這隻怪還要幾 tick 才能再出手；還沒看過牠揮手回傳 -1。 */
	public int readyIn(Entity e, long now) {
		Long t = lastSwing.get(e.getId());
		if (t == null) return -1;
		return (int) Math.max(0, COOLDOWN - (now - t));
	}
}
